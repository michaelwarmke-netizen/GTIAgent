/**
 * ADK workflow nodes for parallel USPTO/USASpending enrichment, cross-dataset
 * vendor evidence joining, initial scoring, and human-triggered rescoring.
 */
package com.govtech.intel.agent

import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeConfig
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.node
import com.govtech.intel.agent.WorkflowStateHelpers.appendMcpCalls
import com.govtech.intel.agent.WorkflowStateHelpers.lookupUsptoForVendor
import com.govtech.intel.agent.WorkflowStateHelpers.readJsonState
import com.govtech.intel.agent.WorkflowStateHelpers.readOptionalJsonState
import com.govtech.intel.agent.WorkflowStateHelpers.timedNode
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.dossier.VerifiedCitationRegistryBuilder
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.SbirSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.VendorEvidence
import com.govtech.intel.observability.McpCallSummary
import com.govtech.intel.resolution.CompanyNameNormalizer
import com.govtech.intel.scoring.LandscapeScorer
import kotlinx.serialization.encodeToString
import kotlin.time.Duration.Companion.seconds

internal object EnrichmentAndScoringNodes {
    fun buildUsptoEnrichmentNode(deps: WorkflowDependencies): Node =
        node<SbirIntel, IpIntel>(name = "uspto_enrichment", config = NodeConfig(timeout = 60.seconds)) { context, sbirIntel ->
            timedNode(context, "uspto_enrichment", deps.auditLogger) {
                val results = linkedMapOf<String, UsptoLookupResult>()
                val mcpCalls = mutableListOf<McpCallSummary>()
                for (vendor in sbirIntel.vendors) {
                    val normalized = CompanyNameNormalizer.normalize(vendor.canonicalName)
                    results[vendor.vendorKey] =
                        lookupUsptoForVendor(deps.usptoLookup, normalized.legalName, normalized.dbaAlias, context, mcpCalls)
                }
                appendMcpCalls(context, mcpCalls)
                val intel = IpIntel(byVendorKey = results)
                context.updateState(SessionKeys.IP_INTEL, AppJson.withDefaults.encodeToString(intel))
                intel
            }
        }

    fun buildUsaSpendingEnrichmentNode(
        deps: WorkflowDependencies,
        usaSpendingTool: BaseTool,
        errorCallback: GovTechToolErrorCallback,
    ): Node =
        node<SbirIntel, SpendIntel>(name = "usaspending_enrichment", config = NodeConfig(timeout = 60.seconds)) { context, sbirIntel ->
            timedNode(context, "usaspending_enrichment", deps.auditLogger) {
                val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
                val response = DeterministicToolExecutor.execute(
                    context = context,
                    tool = usaSpendingTool,
                    args = mapOf(
                        "scopeJson" to AppJson.withDefaults.encodeToString(scope),
                        "sbirIntelJson" to AppJson.withDefaults.encodeToString(sbirIntel),
                        "incumbentLimit" to 5,
                    ),
                    onToolError = errorCallback,
                )
                val intel = response["result"]?.toString()
                    ?.let { runCatching { AppJson.withDefaults.decodeFromString<SpendIntel>(it) }.getOrNull() }
                    ?: SpendIntel(emptyMap(), emptyList())

                context.updateState(SessionKeys.SPEND_INTEL, AppJson.withDefaults.encodeToString(intel))
                intel
            }
        }

    fun buildScoringNode(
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

                val evidences = buildSbirEvidences(sbirIntel, ipIntel, spendIntel).toMutableList()
                val updatedIpMap = ipIntel.byVendorKey.toMutableMap()
                val incumbentMcpCalls = mutableListOf<McpCallSummary>()

                // Post-join USPTO lookup for up to 5 non-SBIR incumbents so BUY / INTEGRATE applies uniformly.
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
                            sbirSummary = SbirSummary(0, 0, 0, 0.0),
                            ipSummary = ip.ipSummary,
                            spendSummary = incumbent.spendSummary,
                            citations = (incumbent.citations + ip.citations).distinctBy { "${it.source}:${it.identifier}" },
                        ),
                    )
                }
                appendMcpCalls(context, incumbentMcpCalls)
                context.updateState(SessionKeys.IP_INTEL, AppJson.withDefaults.encodeToString(IpIntel(updatedIpMap)))

                val weights = ScoringWeights.DEFAULT
                val scoreResponse = DeterministicToolExecutor.execute(
                    context = context,
                    tool = scoreTool,
                    args = mapOf(
                        "evidencesJson" to AppJson.withDefaults.encodeToString(evidences),
                        "weightsJson" to AppJson.withDefaults.encodeToString(weights),
                        "hitlIterations" to 0,
                    ),
                    onToolError = errorCallback,
                )
                val landscape = scoreResponse["result"]?.toString()
                    ?.let { runCatching { AppJson.withDefaults.decodeFromString<ScoredLandscape>(it) }.getOrNull() }
                    ?: LandscapeScorer.score(evidences, weights, deps.today, hitlIterations = 0)

                val documentIntel = readOptionalJsonState<DocumentIntel>(context, SessionKeys.DOCUMENT_INTEL)
                val registry = VerifiedCitationRegistryBuilder.build(landscape, userPrompt, documentIntel?.chunks.orEmpty())
                context.updateState(SessionKeys.SCORING_WEIGHTS, AppJson.withDefaults.encodeToString(weights))
                context.updateState(SessionKeys.SCORED_LANDSCAPE, AppJson.withDefaults.encodeToString(landscape))
                context.updateState(SessionKeys.VERIFIED_CITATIONS, AppJson.withDefaults.encodeToString(registry))
                context.updateState(SessionKeys.HITL_ITERATIONS, 0)
                context.updateState(SessionKeys.HITL_PENDING_PREVIEW, false)
                context.updateState(SessionKeys.SYNTH_ATTEMPTS, 0)
                context.updateState(SessionKeys.REJECTED_BY_ATTEMPT, AppJson.withDefaults.encodeToString(emptyList<List<String>>()))
                context.routes = listOf(Route.Tag(if (deps.skipHitl || landscape.vendors.isEmpty()) "skip_hitl" else "hitl"))
                landscape
            }
        }

    fun buildRescoreNode(deps: WorkflowDependencies): Node =
        node<Any?, ScoredLandscape>("deterministic_rescore") { context, _ ->
            timedNode(context, "deterministic_rescore", deps.auditLogger) {
                val current = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
                val newWeights = readJsonState<ScoringWeights>(context, SessionKeys.SCORING_WEIGHTS)
                val iterations = (context.state[SessionKeys.HITL_ITERATIONS] as? Number)?.toInt() ?: (current.hitlIterations + 1)
                val reranked = LandscapeScorer.rerank(current, newWeights, hitlIterations = iterations)
                context.updateState(SessionKeys.SCORED_LANDSCAPE, AppJson.withDefaults.encodeToString(reranked))
                reranked
            }
        }

    private fun buildSbirEvidences(sbirIntel: SbirIntel, ipIntel: IpIntel, spendIntel: SpendIntel): List<VendorEvidence> =
        sbirIntel.vendors.map { vendor ->
            val ip = ipIntel.byVendorKey[vendor.vendorKey] ?: UsptoLookupResult.unavailable()
            val spend = spendIntel.byVendorKey[vendor.vendorKey] ?: UsaSpendingLookupResult.unavailable()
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
            )
        }
}
