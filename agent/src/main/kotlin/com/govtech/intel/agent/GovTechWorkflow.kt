package com.govtech.intel.agent

import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.apps.App
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.workflow.JoinNode
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeConfig
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.emit
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.requestInput
import com.google.adk.kt.workflow.workflow
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.dossier.CitationVerifier
import com.govtech.intel.dossier.DeterministicFallbackRenderer
import com.govtech.intel.dossier.DossierAssembler
import com.govtech.intel.dossier.VerifiedCitationRegistryBuilder
import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.model.CitationAudit
import com.govtech.intel.model.DossierSynthesisOutput
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.SbirSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorEvidence
import com.govtech.intel.model.VerificationStatus
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.observability.CacheStats
import com.govtech.intel.observability.CacheStatsTracker
import com.govtech.intel.observability.CitationAuditSummary
import com.govtech.intel.observability.DataCompletenessAudit
import com.govtech.intel.observability.McpCallSummary
import com.govtech.intel.observability.NodeCompletionEvent
import com.govtech.intel.observability.RunAuditRecord
import com.govtech.intel.observability.TokenUsage
import com.govtech.intel.resolution.CompanyNameNormalizer
import com.govtech.intel.scoring.LandscapeScorer
import com.govtech.intel.security.SecretRedactor
import com.govtech.intel.storage.SbirSearchPort
import com.govtech.intel.storage.SbirVendorMatch
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

fun interface IntakeLlmPort {
    suspend fun scope(userPrompt: String): ScopeSpec
}

fun interface SynthesizerLlmPort {
    suspend fun synthesize(
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
        correctionFeedback: String?,
    ): DossierSynthesisOutput

    companion object {
        fun fromMarkdown(
            block: suspend (ScopeSpec, ScoredLandscape, VerifiedCitationRegistry, String?) -> String,
        ): SynthesizerLlmPort = SynthesizerLlmPort { scope, landscape, registry, feedback ->
            DossierSynthesisOutput.fromPlainMarkdown(block(scope, landscape, registry, feedback))
        }
    }
}

data class WorkflowDependencies(
    val intakeLlm: IntakeLlmPort,
    val sbirSearch: SbirSearchPort,
    val embeddingClient: EmbeddingClient?,
    val usptoLookup: UsptoLookupPort,
    val usaSpendingLookup: UsaSpendingLookupPort,
    val synthesizerLlm: SynthesizerLlmPort,
    val hitlReplyParser: HitlReplyParser = HitlReplyParser(),
    val today: LocalDate = LocalDate.now(),
    val skipHitl: Boolean = false,
    val includeInlineJson: Boolean = false,
    val auditLogger: AuditLogger? = null,
    val cacheStatsTracker: CacheStatsTracker? = null,
    val tokenUsageProvider: () -> TokenUsage = { TokenUsage() },
    val knownSecrets: Collection<String> = emptyList(),
)

@Serializable
data class SbirIntel(val vendors: List<SbirVendorMatch>)

@Serializable
data class IpIntel(val byVendorKey: Map<String, UsptoLookupResult>)

@Serializable
data class SpendIntel(
    val byVendorKey: Map<String, UsaSpendingLookupResult>,
    val nonSbirIncumbents: List<NonSbirIncumbent>,
)

object SessionKeys {
    const val USER_PROMPT = "_user_prompt"
    const val SCOPE_SPEC = "scope_spec"
    const val SBIR_INTEL = "sbir_intel"
    const val IP_INTEL = "ip_intel"
    const val SPEND_INTEL = "spend_intel"
    const val SCORING_WEIGHTS = "scoring_weights"
    const val SCORED_LANDSCAPE = "scored_landscape"
    const val VERIFIED_CITATIONS = "verified_citations"
    const val DOSSIER_JSON = "dossier_json"

    // Internal workflow control keys
    const val HITL_ITERATIONS = "_hitl_iterations"
    const val HITL_PENDING_PREVIEW = "_hitl_pending_preview"
    const val SYNTH_ATTEMPTS = "_synth_attempts"
    const val SYNTH_DRAFT = "_synth_draft"
    const val SYNTH_PROJECTION = "_synth_projection"
    const val SYNTH_FEEDBACK = "_synth_feedback"
    const val REJECTED_BY_ATTEMPT = "_rejected_by_attempt"
    const val CITATION_AUDIT = "_citation_audit"
    const val NODE_LATENCIES = "_node_latencies"
    const val MCP_CALLS = "_mcp_calls"
}

object GovTechWorkflowFactory {
    const val MAX_PROMPT_CHARS = 20_000
    private const val MAX_HITL_ITERATIONS = 5
    private const val MAX_SYNTH_ATTEMPTS = 3

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun createApp(deps: WorkflowDependencies, appName: String = "govtech-market-gap"): App =
        App(
            appName = appName,
            rootNode = create(deps),
            resumabilityConfig = ResumabilityConfig(isResumable = true),
        )

    fun create(deps: WorkflowDependencies): Workflow {
        val localTools = GovTechLocalTools(
            sbirSearch = deps.sbirSearch,
            embeddingClient = deps.embeddingClient,
            usaSpendingLookup = deps.usaSpendingLookup,
            today = deps.today,
            knownSecrets = deps.knownSecrets,
        )
        val registeredToolsByName: Map<String, BaseTool> = localTools.generatedTools().associateBy { it.name }
        val errorCallback = GovTechToolErrorCallback(deps.knownSecrets)

        val intakeNode = buildIntakeNode(deps)
        val refusalNode = buildRefusalNode(deps)
        val sbirDiscoveryNode = buildSbirDiscoveryNode(deps, registeredToolsByName.getValue(GovTechLocalTools.TOOL_SEARCH_SBIR), errorCallback)
        val usptoEnrichmentNode = buildUsptoEnrichmentNode(deps)
        val usaSpendingEnrichmentNode = buildUsaSpendingEnrichmentNode(deps, registeredToolsByName.getValue(GovTechLocalTools.TOOL_LOOKUP_USASPENDING), errorCallback)
        val enrichmentJoin = JoinNode("enrichment_join")
        val scoringNode = buildScoringNode(deps, registeredToolsByName.getValue(GovTechLocalTools.TOOL_SCORE_LANDSCAPE), errorCallback)
        val hitlReviewNode = buildHitlReviewNode(deps)
        val rescoreNode = buildRescoreNode(deps)
        val synthesizerNode = buildSynthesizerNode(deps)
        val citationVerificationNode = buildCitationVerificationNode(deps)
        val fallbackRendererNode = buildFallbackRendererNode(deps)
        val dossierAssemblerNode = buildDossierAssemblerNode(deps)

        return workflow("govtech-market-gap") {
            Start.then(intakeNode)

            intakeNode.on("out_of_scope").then(refusalNode)
            intakeNode.on("in_scope").then(sbirDiscoveryNode)

            sbirDiscoveryNode.then(usptoEnrichmentNode, usaSpendingEnrichmentNode).joinTo(enrichmentJoin)
            enrichmentJoin.then(scoringNode)

            scoringNode.on("skip_hitl").then(synthesizerNode)
            scoringNode.on("hitl").then(hitlReviewNode)

            hitlReviewNode.on("approved").then(synthesizerNode)
            hitlReviewNode.on("rescore").then(rescoreNode)
            rescoreNode.then(hitlReviewNode)

            synthesizerNode.then(citationVerificationNode)
            citationVerificationNode.on("retry").then(synthesizerNode)
            citationVerificationNode.on("fallback").then(fallbackRendererNode)
            fallbackRendererNode.then(dossierAssemblerNode)
            citationVerificationNode.on("verified").then(dossierAssemblerNode)
        }
    }

    private fun buildIntakeNode(deps: WorkflowDependencies): Node =
        node<Any?, ScopeSpec>("intake_agent") { context, _ ->
            timedNode(context, "intake_agent", deps.auditLogger) {
                val rawPrompt = context.userContent?.text().orEmpty().take(MAX_PROMPT_CHARS)
                context.updateState(SessionKeys.USER_PROMPT, rawPrompt)

                val spec = deps.intakeLlm.scope(rawPrompt)
                context.updateState(SessionKeys.SCOPE_SPEC, json.encodeToString(spec))

                context.routes = if (spec.inScope) {
                    listOf(Route.Tag("in_scope"))
                } else {
                    listOf(Route.Tag("out_of_scope"))
                }
                spec
            }
        }

    private fun buildRefusalNode(deps: WorkflowDependencies): Node =
        node<ScopeSpec, String>("refusal_node") { context, spec ->
            timedNode(context, "refusal_node", deps.auditLogger) {
                val rawPrompt = context.state[SessionKeys.USER_PROMPT]?.toString().orEmpty()
                val reason = spec.rejectionReason ?: "Request is outside the DoD / GovTech market-gap intelligence scope."
                val traceId = context.invocationId
                val sessionId = context.session.key.id ?: "unknown"

                deps.auditLogger?.logSecurityRefusal(
                    traceId = traceId,
                    sessionId = sessionId,
                    rawPrompt = rawPrompt,
                    rejectionReason = reason,
                )
                deps.auditLogger?.logRunAudit(
                    RunAuditRecord(
                        sessionId = sessionId,
                        traceId = traceId,
                        scopeSpecHash = SecretRedactor.sha256Hex(json.encodeToString(spec)),
                        capabilityAreaSummary = spec.capabilityAreaSummary,
                        inScope = false,
                        rejectionReason = reason,
                        cacheStats = deps.cacheStatsTracker?.snapshot() ?: CacheStats(),
                        nodeLatenciesMs = readNodeLatencies(context),
                        tokenUsage = deps.tokenUsageProvider(),
                    ),
                )

                val message = "Request declined: $reason"
                emit(Content.fromText("model", message))
                message
            }
        }

    private fun buildSbirDiscoveryNode(
        deps: WorkflowDependencies,
        searchTool: BaseTool,
        errorCallback: GovTechToolErrorCallback,
    ): Node =
        node<ScopeSpec, SbirIntel>("sbir_discovery") { context, spec ->
            timedNode(context, "sbir_discovery", deps.auditLogger) {
                val response = DeterministicToolExecutor.execute(
                    context = context,
                    tool = searchTool,
                    args = mapOf(
                        "scopeJson" to json.encodeToString(spec),
                        "limit" to 20,
                    ),
                    onToolError = errorCallback,
                )
                val intel = response["result"]?.toString()?.let {
                    runCatching { json.decodeFromString<SbirIntel>(it) }.getOrNull()
                } ?: SbirIntel(emptyList())

                deps.cacheStatsTracker?.recordSbir(hit = intel.vendors.isNotEmpty())
                context.updateState(SessionKeys.SBIR_INTEL, json.encodeToString(intel))
                intel
            }
        }

    private fun buildUsptoEnrichmentNode(deps: WorkflowDependencies): Node =
        node<SbirIntel, IpIntel>(
            name = "uspto_enrichment",
            config = NodeConfig(timeout = 60.seconds),
        ) { context, sbirIntel ->
            timedNode(context, "uspto_enrichment", deps.auditLogger) {
                val results = linkedMapOf<String, UsptoLookupResult>()
                val mcpCalls = mutableListOf<McpCallSummary>()
                for (vendor in sbirIntel.vendors) {
                    val normalized = CompanyNameNormalizer.normalize(vendor.canonicalName)
                    val lookup = lookupUsptoForVendor(deps.usptoLookup, normalized.legalName, normalized.dbaAlias, context, mcpCalls)
                    results[vendor.vendorKey] = lookup
                }
                if (mcpCalls.isNotEmpty()) {
                    appendMcpCalls(context, mcpCalls)
                }
                val intel = IpIntel(byVendorKey = results)
                context.updateState(SessionKeys.IP_INTEL, json.encodeToString(intel))
                intel
            }
        }

    private fun buildUsaSpendingEnrichmentNode(
        deps: WorkflowDependencies,
        usaSpendingTool: BaseTool,
        errorCallback: GovTechToolErrorCallback,
    ): Node =
        node<SbirIntel, SpendIntel>(
            name = "usaspending_enrichment",
            config = NodeConfig(timeout = 60.seconds),
        ) { context, sbirIntel ->
            timedNode(context, "usaspending_enrichment", deps.auditLogger) {
                val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
                val response = DeterministicToolExecutor.execute(
                    context = context,
                    tool = usaSpendingTool,
                    args = mapOf(
                        "scopeJson" to json.encodeToString(scope),
                        "sbirIntelJson" to json.encodeToString(sbirIntel),
                        "incumbentLimit" to 5,
                    ),
                    onToolError = errorCallback,
                )
                val intel = response["result"]?.toString()?.let {
                    runCatching { json.decodeFromString<SpendIntel>(it) }.getOrNull()
                } ?: SpendIntel(emptyMap(), emptyList())

                context.updateState(SessionKeys.SPEND_INTEL, json.encodeToString(intel))
                intel
            }
        }

    private fun buildScoringNode(
        deps: WorkflowDependencies,
        scoreTool: BaseTool,
        errorCallback: GovTechToolErrorCallback,
    ): Node =
        node<Any?, ScoredLandscape>("entity_resolution_and_scoring") { context, _ ->
            timedNode(context, "entity_resolution_and_scoring", deps.auditLogger) {
                val sbirIntel = readJsonState<SbirIntel>(context, SessionKeys.SBIR_INTEL)
                val ipIntel = readJsonState<IpIntel>(context, SessionKeys.IP_INTEL)
                val spendIntel = readJsonState<SpendIntel>(context, SessionKeys.SPEND_INTEL)
                val userPrompt = context.state[SessionKeys.USER_PROMPT]?.toString().orEmpty()

                val evidences = mutableListOf<VendorEvidence>()
                for (vendor in sbirIntel.vendors) {
                    val ip = ipIntel.byVendorKey[vendor.vendorKey]
                        ?: UsptoLookupResult(IpSummary(sourceStatus = SourceStatus.SOURCE_UNAVAILABLE, matchConfidence = MatchConfidence.UNRESOLVED), emptyList())
                    val spend = spendIntel.byVendorKey[vendor.vendorKey]
                        ?: UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.SOURCE_UNAVAILABLE, matchConfidence = MatchConfidence.UNRESOLVED), emptyList())

                    evidences.add(
                        VendorEvidence(
                            vendorId = vendor.vendorKey,
                            canonicalName = vendor.canonicalName,
                            aliases = vendor.aliases,
                            duns = vendor.dunsClean,
                            uei = spend.canonicalUei,
                            isNonSbirIncumbent = false,
                            sbirSummary = vendor.toSbirSummary(),
                            ipSummary = ip.ipSummary,
                            spendSummary = spend.spendSummary,
                            citations = (vendor.citations + ip.citations + spend.citations).distinctBy { "${it.source}:${it.identifier}" },
                        ),
                    )
                }

                // Post-join USPTO lookup for up to 5 non-SBIR incumbents so BUY / INTEGRATE applies uniformly
                val updatedIpMap = ipIntel.byVendorKey.toMutableMap()
                val incumbentMcpCalls = mutableListOf<McpCallSummary>()
                for (incumbent in spendIntel.nonSbirIncumbents) {
                    val ip = lookupUsptoForVendor(deps.usptoLookup, incumbent.normalizedName, null, context, incumbentMcpCalls)
                    updatedIpMap[incumbent.vendorId] = ip
                    evidences.add(
                        VendorEvidence(
                            vendorId = incumbent.vendorId,
                            canonicalName = incumbent.canonicalName,
                            aliases = listOf(incumbent.normalizedName),
                            duns = null,
                            uei = incumbent.uei,
                            isNonSbirIncumbent = true,
                            sbirSummary = SbirSummary(totalSbirAwards = 0, phase1Count = 0, phase2Count = 0, totalSbirDollars = 0.0),
                            ipSummary = ip.ipSummary,
                            spendSummary = incumbent.spendSummary,
                            citations = (incumbent.citations + ip.citations).distinctBy { "${it.source}:${it.identifier}" },
                        ),
                    )
                }
                if (incumbentMcpCalls.isNotEmpty()) {
                    appendMcpCalls(context, incumbentMcpCalls)
                }
                context.updateState(SessionKeys.IP_INTEL, json.encodeToString(IpIntel(updatedIpMap)))

                val weights = ScoringWeights.DEFAULT
                val scoreResponse = DeterministicToolExecutor.execute(
                    context = context,
                    tool = scoreTool,
                    args = mapOf(
                        "evidencesJson" to json.encodeToString(evidences),
                        "weightsJson" to json.encodeToString(weights),
                        "hitlIterations" to 0,
                    ),
                    onToolError = errorCallback,
                )
                val landscape = scoreResponse["result"]?.toString()?.let {
                    runCatching { json.decodeFromString<ScoredLandscape>(it) }.getOrNull()
                } ?: LandscapeScorer.score(evidences, weights, deps.today, hitlIterations = 0)

                val registry = VerifiedCitationRegistryBuilder.build(landscape, userPrompt)

                context.updateState(SessionKeys.SCORING_WEIGHTS, json.encodeToString(weights))
                context.updateState(SessionKeys.SCORED_LANDSCAPE, json.encodeToString(landscape))
                context.updateState(SessionKeys.VERIFIED_CITATIONS, json.encodeToString(registry))
                context.updateState(SessionKeys.HITL_ITERATIONS, 0)
                context.updateState(SessionKeys.HITL_PENDING_PREVIEW, false)
                context.updateState(SessionKeys.SYNTH_ATTEMPTS, 0)
                context.updateState(SessionKeys.REJECTED_BY_ATTEMPT, json.encodeToString(emptyList<List<String>>()))

                context.routes = if (deps.skipHitl || landscape.vendors.isEmpty()) {
                    listOf(Route.Tag("skip_hitl"))
                } else {
                    listOf(Route.Tag("hitl"))
                }
                landscape
            }
        }

    private fun buildHitlReviewNode(deps: WorkflowDependencies): Node =
        node<Any?, ScoredLandscape>(
            name = "hitl_review",
            rerunOnResume = true,
        ) { context, _ ->
            val landscape = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
            val iterations = (context.state[SessionKeys.HITL_ITERATIONS] as? Number)?.toInt() ?: 0
            if (iterations >= MAX_HITL_ITERATIONS) {
                context.routes = listOf(Route.Tag("approved"))
                return@node landscape
            }

            val interruptId = "hitl_weights_$iterations"
            val resumedValue = context.resumeInputs[interruptId]
            if (resumedValue == null) {
                requestInput(
                    interruptId = interruptId,
                    message = renderHitlPreview(landscape, iterations),
                )
            }

            val userReply = extractReplyText(resumedValue)
            when (val decision = deps.hitlReplyParser.parse(userReply, landscape.appliedWeights)) {
                is HitlDecision.Approve -> {
                    context.routes = listOf(Route.Tag("approved"))
                    landscape
                }
                is HitlDecision.UpdateWeights -> {
                    context.updateState(SessionKeys.SCORING_WEIGHTS, json.encodeToString(decision.weights))
                    context.updateState(SessionKeys.HITL_ITERATIONS, iterations + 1)
                    context.routes = listOf(Route.Tag("rescore"))
                    landscape
                }
                is HitlDecision.Reprompt -> {
                    val repromptId = "hitl_reprompt_$iterations"
                    val repromptValue = context.resumeInputs[repromptId]
                    if (repromptValue == null) {
                        requestInput(
                            interruptId = repromptId,
                            message = decision.message,
                        )
                    }
                    when (val retryDecision = deps.hitlReplyParser.parse(extractReplyText(repromptValue), landscape.appliedWeights)) {
                        is HitlDecision.UpdateWeights -> {
                            context.updateState(SessionKeys.SCORING_WEIGHTS, json.encodeToString(retryDecision.weights))
                            context.updateState(SessionKeys.HITL_ITERATIONS, iterations + 1)
                            context.routes = listOf(Route.Tag("rescore"))
                        }
                        else -> context.routes = listOf(Route.Tag("approved"))
                    }
                    landscape
                }
            }
        }

    private fun extractReplyText(resumedValue: Any?): String = when (resumedValue) {
        is String -> resumedValue
        is Map<*, *> -> (resumedValue["response"] ?: resumedValue["text"] ?: resumedValue["value"] ?: resumedValue.values.firstOrNull()).toString()
        else -> resumedValue?.toString().orEmpty()
    }

    private fun buildRescoreNode(deps: WorkflowDependencies): Node =
        node<Any?, ScoredLandscape>("deterministic_rescore") { context, _ ->
            timedNode(context, "deterministic_rescore", deps.auditLogger) {
                val current = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
                val newWeights = readJsonState<ScoringWeights>(context, SessionKeys.SCORING_WEIGHTS)
                val iterations = (context.state[SessionKeys.HITL_ITERATIONS] as? Number)?.toInt() ?: (current.hitlIterations + 1)

                val reranked = LandscapeScorer.rerank(current, newWeights, hitlIterations = iterations)
                context.updateState(SessionKeys.SCORED_LANDSCAPE, json.encodeToString(reranked))
                reranked
            }
        }

    private fun buildSynthesizerNode(deps: WorkflowDependencies): Node =
        node<Any?, DossierSynthesisOutput>("synthesizer_agent") { context, _ ->
            timedNode(context, "synthesizer_agent", deps.auditLogger) {
                val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
                val landscape = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
                val registry = readJsonState<VerifiedCitationRegistry>(context, SessionKeys.VERIFIED_CITATIONS)
                val feedback = context.state[SessionKeys.SYNTH_FEEDBACK]?.toString()?.takeIf { it.isNotBlank() }

                val synthesis = deps.synthesizerLlm.synthesize(scope, landscape, registry, feedback)
                context.updateState(SessionKeys.SYNTH_PROJECTION, json.encodeToString(synthesis))
                context.updateState(SessionKeys.SYNTH_DRAFT, synthesis.fullMarkdownNarrative)
                synthesis
            }
        }

    private fun buildCitationVerificationNode(deps: WorkflowDependencies): Node =
        node<DossierSynthesisOutput, String>("citation_verification") { context, synthesis ->
            timedNode(context, "citation_verification", deps.auditLogger) {
                val registry = readJsonState<VerifiedCitationRegistry>(context, SessionKeys.VERIFIED_CITATIONS)
                val attempt = ((context.state[SessionKeys.SYNTH_ATTEMPTS] as? Number)?.toInt() ?: 0) + 1
                context.updateState(SessionKeys.SYNTH_ATTEMPTS, attempt)

                val rejectedHistory = readJsonState<List<List<String>>>(context, SessionKeys.REJECTED_BY_ATTEMPT).toMutableList()

                // Verify every prose field in the schema-enforced DossierSynthesisOutput projection
                val offendingAcrossFields = linkedSetOf<String>()
                for (proseField in synthesis.allProseFields()) {
                    if (proseField.isBlank()) continue
                    val check = CitationVerifier.verify(proseField, registry)
                    if (!check.passed) {
                        offendingAcrossFields.addAll(check.offendingTokens)
                    }
                }
                val primaryResult = CitationVerifier.verify(synthesis.fullMarkdownNarrative, registry)

                if (offendingAcrossFields.isEmpty()) {
                    val status = if (attempt == 1) VerificationStatus.VERIFIED else VerificationStatus.VERIFIED_AFTER_RETRY
                    val audit = CitationAudit(
                        verificationStatus = status,
                        attempts = attempt,
                        verifiedIdentifierCount = primaryResult.verifiedIdentifierCount,
                        verifiedDollarCount = primaryResult.verifiedDollarCount,
                        rejectedTokensByAttempt = rejectedHistory,
                    )
                    context.updateState(SessionKeys.CITATION_AUDIT, json.encodeToString(audit))
                    context.routes = listOf(Route.Tag("verified"))
                    return@timedNode synthesis.fullMarkdownNarrative
                }

                val offending = offendingAcrossFields.toList()
                rejectedHistory.add(offending)
                context.updateState(SessionKeys.REJECTED_BY_ATTEMPT, json.encodeToString(rejectedHistory))

                if (attempt < MAX_SYNTH_ATTEMPTS) {
                    context.updateState(SessionKeys.SYNTH_FEEDBACK, buildCorrectionFeedback(offending, registry))
                    context.routes = listOf(Route.Tag("retry"))
                    return@timedNode synthesis.fullMarkdownNarrative
                }

                val fallbackAudit = CitationAudit(
                    verificationStatus = VerificationStatus.FALLBACK_TEMPLATE,
                    attempts = attempt,
                    verifiedIdentifierCount = 0,
                    verifiedDollarCount = 0,
                    rejectedTokensByAttempt = rejectedHistory,
                )
                context.updateState(SessionKeys.CITATION_AUDIT, json.encodeToString(fallbackAudit))
                context.routes = listOf(Route.Tag("fallback"))
                synthesis.fullMarkdownNarrative
            }
        }

    private fun buildFallbackRendererNode(deps: WorkflowDependencies): Node =
        node<String, String>("deterministic_fallback_renderer") { context, _ ->
            timedNode(context, "deterministic_fallback_renderer", deps.auditLogger) {
                val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
                val landscape = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
                val registry = readJsonState<VerifiedCitationRegistry>(context, SessionKeys.VERIFIED_CITATIONS)

                val rendered = DeterministicFallbackRenderer.render(
                    scope = scope,
                    landscape = landscape,
                    registry = registry,
                    isGuardrailFallback = true,
                )
                val verification = CitationVerifier.verify(rendered, registry)
                val existingAudit = readJsonState<CitationAudit>(context, SessionKeys.CITATION_AUDIT)
                context.updateState(
                    SessionKeys.CITATION_AUDIT,
                    json.encodeToString(
                        existingAudit.copy(
                            verifiedIdentifierCount = verification.verifiedIdentifierCount,
                            verifiedDollarCount = verification.verifiedDollarCount,
                        ),
                    ),
                )
                context.updateState(SessionKeys.SYNTH_PROJECTION, "")
                context.updateState(SessionKeys.SYNTH_DRAFT, rendered)
                rendered
            }
        }

    private fun buildDossierAssemblerNode(deps: WorkflowDependencies): Node =
        node<String, String>("dossier_assembler") { context, markdown ->
            timedNode(context, "dossier_assembler", deps.auditLogger) {
                val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
                val landscape = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
                val audit = readJsonState<CitationAudit>(context, SessionKeys.CITATION_AUDIT)
                val projection = context.state[SessionKeys.SYNTH_PROJECTION]?.toString()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { runCatching { json.decodeFromString<DossierSynthesisOutput>(it) }.getOrNull() }

                val assembled = DossierAssembler.assemble(
                    scope = scope,
                    landscape = landscape,
                    citationAudit = audit,
                    markdownNarrative = markdown,
                    includeInlineJson = deps.includeInlineJson,
                    synthesisProjection = projection,
                )
                context.updateState(SessionKeys.DOSSIER_JSON, assembled.dossierJson)

                emitRunAudit(context, deps, scope, landscape, audit)
                emit(Content.fromText("model", assembled.chatOutput))
                assembled.chatOutput
            }
        }

    private suspend fun lookupUsptoForVendor(
        usptoLookup: UsptoLookupPort,
        normalizedName: String,
        dbaAlias: String?,
        context: Context,
        mcpCalls: MutableList<McpCallSummary>,
    ): UsptoLookupResult {
        if (usptoLookup is McpPatentClient) {
            val outcome = usptoLookup.lookupVendorDetailed(
                normalizedName = normalizedName,
                dbaAlias = dbaAlias,
                toolContext = ToolContext(context.invocationContext),
            )
            mcpCalls.add(outcome.summary)
            return outcome.result
        }
        return runCatching {
            usptoLookup.lookupVendor(normalizedName, dbaAlias)
        }.onFailure { if (it is CancellationException) throw it }.getOrElse {
            UsptoLookupResult(
                ipSummary = IpSummary(sourceStatus = SourceStatus.SOURCE_UNAVAILABLE, matchConfidence = MatchConfidence.UNRESOLVED),
                citations = emptyList(),
            )
        }
    }

    private suspend inline fun <T> timedNode(
        context: Context,
        nodeName: String,
        auditLogger: AuditLogger?,
        block: suspend () -> T,
    ): T {
        val startNanos = System.nanoTime()
        return try {
            block()
        } finally {
            val latencyMs = (System.nanoTime() - startNanos) / 1_000_000
            val latencies = readNodeLatencies(context).toMutableMap()
            latencies[nodeName] = (latencies[nodeName] ?: 0L) + latencyMs
            context.updateState(SessionKeys.NODE_LATENCIES, json.encodeToString(latencies))
            auditLogger?.logNodeCompletion(
                NodeCompletionEvent(
                    traceId = context.invocationId,
                    sessionId = context.session.key.id ?: "unknown",
                    nodeName = nodeName,
                    latencyMs = latencyMs,
                ),
            )
        }
    }

    private fun emitRunAudit(
        context: Context,
        deps: WorkflowDependencies,
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        audit: CitationAudit,
    ) {
        val logger = deps.auditLogger ?: return
        val dc = landscape.dataCompletenessSummary
        logger.logRunAudit(
            RunAuditRecord(
                sessionId = context.session.key.id ?: "unknown",
                traceId = context.invocationId,
                scopeSpecHash = SecretRedactor.sha256Hex(json.encodeToString(scope)),
                capabilityAreaSummary = scope.capabilityAreaSummary,
                inScope = true,
                cacheStats = deps.cacheStatsTracker?.snapshot() ?: CacheStats(),
                nodeLatenciesMs = readNodeLatencies(context),
                tokenUsage = deps.tokenUsageProvider(),
                hitlIterations = landscape.hitlIterations,
                appliedWeights = landscape.appliedWeights,
                citationAudit = CitationAuditSummary(
                    verificationStatus = audit.verificationStatus,
                    retryCount = (audit.attempts - 1).coerceAtLeast(0),
                    rejectedTokens = audit.rejectedTokensByAttempt.flatten(),
                ),
                dataCompleteness = DataCompletenessAudit(
                    overallStatus = dc.overallStatus,
                    usptoStatus = dc.usptoStatus,
                    usaSpendingStatus = dc.usaSpendingStatus,
                    affectedVendorCount = dc.affectedVendorCount,
                ),
                mcpCallSummary = readMcpCalls(context),
            ),
        )
    }

    private fun readNodeLatencies(context: Context): Map<String, Long> =
        context.state[SessionKeys.NODE_LATENCIES]?.toString()
            ?.let { runCatching { json.decodeFromString<Map<String, Long>>(it) }.getOrNull() }
            ?: emptyMap()

    private fun readMcpCalls(context: Context): List<McpCallSummary> =
        context.state[SessionKeys.MCP_CALLS]?.toString()
            ?.let { runCatching { json.decodeFromString<List<McpCallSummary>>(it) }.getOrNull() }
            ?: emptyList()

    private fun appendMcpCalls(context: Context, newCalls: List<McpCallSummary>) {
        val merged = readMcpCalls(context) + newCalls
        context.updateState(SessionKeys.MCP_CALLS, json.encodeToString(merged))
    }

    private fun renderHitlPreview(landscape: ScoredLandscape, iteration: Int): String {
        val w = landscape.appliedWeights
        val sb = StringBuilder()
        sb.appendLine("### HITL Weight Review (Iteration $iteration / $MAX_HITL_ITERATIONS)")
        sb.appendLine("**Current Landscape Verdict:** ${landscape.landscapeVerdict}")
        sb.appendLine(
            "**Active Weights:** mill_risk_avoidance=${"%.2f".format(Locale.US, w.millRiskAvoidance)}, " +
                "ip_strength=${"%.2f".format(Locale.US, w.ipStrength)}, " +
                "phase2_readiness=${"%.2f".format(Locale.US, w.phase2Readiness)}, " +
                "production_maturity=${"%.2f".format(Locale.US, w.productionMaturity)}",
        )
        sb.appendLine()
        sb.appendLine("| Rank | Vendor | Classification | Composite | Mill Risk |")
        sb.appendLine("|---:|---|---|---:|---|")
        for (v in landscape.vendors.filter { it.inTopK }) {
            val mill = v.millRiskScore?.toString() ?: "N/A — Non-SBIR"
            sb.appendLine("| ${v.rank} | ${v.canonicalName} | ${v.classification} | ${"%.1f".format(Locale.US, v.compositeRankScore)} | $mill |")
        }
        sb.appendLine()
        sb.appendLine("Reply `approve` to generate the final Dossier, or provide updated weights (e.g. `phase2_readiness=0.50, ip_strength=0.30`).")
        return sb.toString()
    }

    private fun buildCorrectionFeedback(offending: List<String>, registry: VerifiedCitationRegistry): String =
        "Your previous draft contained unverified identifiers or dollar figures: ${offending.joinToString(", ")}. " +
            "Remove or replace them using ONLY verified citations: " +
            "SBIR=${registry.sbirIds.take(15)}, USPTO=${registry.usptoNumbers.take(15)}, USASpending=${registry.usaSpendingAwardIds.take(15)}."

    private inline fun <reified T> readJsonState(context: Context, key: String): T {
        val raw = context.state[key]?.toString()
            ?: throw IllegalStateException("Expected session state key '$key' to be present")
        return json.decodeFromString(raw)
    }
}
