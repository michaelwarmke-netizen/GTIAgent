/**
 * ADK workflow nodes for dossier prose synthesis, citation guardrail verification,
 * deterministic fallback rendering, and final dossier assembly.
 */
package com.govtech.intel.agent

import com.google.adk.kt.types.Content
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.emit
import com.google.adk.kt.workflow.node
import com.govtech.intel.agent.WorkflowStateHelpers.emitRunAudit
import com.govtech.intel.agent.WorkflowStateHelpers.readJsonState
import com.govtech.intel.agent.WorkflowStateHelpers.readOptionalJsonState
import com.govtech.intel.agent.WorkflowStateHelpers.timedNode
import com.govtech.intel.context.PromptBudgeter
import com.govtech.intel.dossier.CitationVerifier
import com.govtech.intel.dossier.DeterministicFallbackRenderer
import com.govtech.intel.dossier.DossierAssembler
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.CitationAudit
import com.govtech.intel.model.DossierSynthesisOutput
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.VerificationStatus
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.observability.ModelFailureEvent
import com.govtech.intel.resilience.LlmCallException
import com.govtech.intel.resilience.RetryClassifier
import com.govtech.intel.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString

internal object SynthesisNodes {
    private const val MAX_SYNTH_ATTEMPTS = 3

    fun buildSynthesizerNode(deps: WorkflowDependencies): Node =
        node<Any?, DossierSynthesisOutput>("synthesizer_agent") { context, _ ->
            timedNode(context, "synthesizer_agent", deps.auditLogger) {
                val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
                val landscape = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
                val registry = readJsonState<VerifiedCitationRegistry>(context, SessionKeys.VERIFIED_CITATIONS)
                val feedback = context.state[SessionKeys.SYNTH_FEEDBACK]?.toString()?.takeIf { it.isNotBlank() }
                val docIntel = readOptionalJsonState<DocumentIntel>(context, SessionKeys.DOCUMENT_INTEL)
                val budgeted = PromptBudgeter.budgetSynthesis(
                    instructions = GeminiSynthesizerLlmPort.SYSTEM_INSTRUCTIONS,
                    scope = scope,
                    landscape = landscape,
                    registry = registry,
                    correctionFeedback = feedback,
                    supportingDocuments = docIntel?.chunks.orEmpty(),
                    maxTokens = deps.contextConfig.maxPromptTokens,
                    traceId = context.invocationId,
                    sessionId = context.session.key.id ?: "unknown",
                    modelName = deps.synthesizerLlm.modelName,
                    tokenCounter = deps.tokenCounter,
                )
                deps.auditLogger?.logContextBudget(budgeted.auditEvent)

                val synthesis = try {
                    deps.synthesizerLlm.synthesizeWithDocuments(
                        scope, landscape, registry, feedback, budgeted.keptDocuments,
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    val msg = if (ex is LlmCallException) ex.redactedUserMessage else {
                        val reason = SecretRedactor.sanitizeSummary(RetryClassifier.describe(ex), deps.knownSecrets)
                        deps.auditLogger?.logModelFailure(
                            ModelFailureEvent(
                                traceId = context.invocationId,
                                sessionId = context.session.key.id ?: "unknown",
                                operation = "synthesizer_agent",
                                primaryModel = "synthesizer",
                                fallbackModel = null,
                                attempts = 1,
                                retriable = RetryClassifier.isRetriable(ex),
                                reason = reason,
                            ),
                        )
                        SecretRedactor.redact("**Error — Language Model Call Failed (synthesizer_agent):** $reason", deps.knownSecrets)
                    }
                    context.updateState(SessionKeys.WORKFLOW_ERROR, msg)
                    context.routes = listOf(Route.Tag("llm_error"))
                    return@timedNode DossierSynthesisOutput.fromPlainMarkdown(msg)
                }
                context.updateState(SessionKeys.SYNTH_PROJECTION, AppJson.withDefaults.encodeToString(synthesis))
                context.updateState(SessionKeys.SYNTH_DRAFT, synthesis.fullMarkdownNarrative)
                context.routes = listOf(Route.Tag("ok"))
                synthesis
            }
        }

    fun buildCitationVerificationNode(deps: WorkflowDependencies): Node =
        node<DossierSynthesisOutput, String>("citation_verification") { context, synthesis ->
            timedNode(context, "citation_verification", deps.auditLogger) {
                val registry = readJsonState<VerifiedCitationRegistry>(context, SessionKeys.VERIFIED_CITATIONS)
                val attempt = ((context.state[SessionKeys.SYNTH_ATTEMPTS] as? Number)?.toInt() ?: 0) + 1
                context.updateState(SessionKeys.SYNTH_ATTEMPTS, attempt)
                val rejectedHistory = readJsonState<List<List<String>>>(context, SessionKeys.REJECTED_BY_ATTEMPT).toMutableList()

                // Verify every prose field in the schema-enforced DossierSynthesisOutput projection.
                val offendingAcrossFields = linkedSetOf<String>()
                for (proseField in synthesis.allProseFields()) {
                    if (proseField.isBlank()) continue
                    val check = CitationVerifier.verify(proseField, registry)
                    if (!check.passed) offendingAcrossFields.addAll(check.offendingTokens)
                }
                val primary = CitationVerifier.verify(synthesis.fullMarkdownNarrative, registry)

                if (offendingAcrossFields.isEmpty()) {
                    val status = if (attempt == 1) VerificationStatus.VERIFIED else VerificationStatus.VERIFIED_AFTER_RETRY
                    val audit = CitationAudit(status, attempt, primary.verifiedIdentifierCount, primary.verifiedDollarCount, rejectedHistory)
                    context.updateState(SessionKeys.CITATION_AUDIT, AppJson.withDefaults.encodeToString(audit))
                    context.routes = listOf(Route.Tag("verified"))
                    return@timedNode synthesis.fullMarkdownNarrative
                }

                val offending = offendingAcrossFields.toList()
                rejectedHistory.add(offending)
                context.updateState(SessionKeys.REJECTED_BY_ATTEMPT, AppJson.withDefaults.encodeToString(rejectedHistory))

                if (attempt < MAX_SYNTH_ATTEMPTS) {
                    context.updateState(SessionKeys.SYNTH_FEEDBACK, buildCorrectionFeedback(offending, registry))
                    context.routes = listOf(Route.Tag("retry"))
                    return@timedNode synthesis.fullMarkdownNarrative
                }

                val fallbackAudit = CitationAudit(VerificationStatus.FALLBACK_TEMPLATE, attempt, 0, 0, rejectedHistory)
                context.updateState(SessionKeys.CITATION_AUDIT, AppJson.withDefaults.encodeToString(fallbackAudit))
                context.routes = listOf(Route.Tag("fallback"))
                synthesis.fullMarkdownNarrative
            }
        }

    fun buildFallbackRendererNode(deps: WorkflowDependencies): Node =
        node<String, String>("deterministic_fallback_renderer") { context, _ ->
            timedNode(context, "deterministic_fallback_renderer", deps.auditLogger) {
                val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
                val landscape = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
                val registry = readJsonState<VerifiedCitationRegistry>(context, SessionKeys.VERIFIED_CITATIONS)

                val rendered = DeterministicFallbackRenderer.render(scope, landscape, registry, isGuardrailFallback = true)
                val verification = CitationVerifier.verify(rendered, registry)
                val updatedAudit = readJsonState<CitationAudit>(context, SessionKeys.CITATION_AUDIT).copy(
                    verifiedIdentifierCount = verification.verifiedIdentifierCount,
                    verifiedDollarCount = verification.verifiedDollarCount,
                )
                context.updateState(SessionKeys.CITATION_AUDIT, AppJson.withDefaults.encodeToString(updatedAudit))
                context.updateState(SessionKeys.SYNTH_PROJECTION, "")
                context.updateState(SessionKeys.SYNTH_DRAFT, rendered)
                rendered
            }
        }

    fun buildDossierAssemblerNode(deps: WorkflowDependencies): Node =
        node<String, String>("dossier_assembler") { context, markdown ->
            timedNode(context, "dossier_assembler", deps.auditLogger) {
                val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
                val landscape = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
                val audit = readJsonState<CitationAudit>(context, SessionKeys.CITATION_AUDIT)
                val projection = readOptionalJsonState<DossierSynthesisOutput>(context, SessionKeys.SYNTH_PROJECTION)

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

    /** Terminal node emitting the prominent, secret-redacted LLM error message without running fallback rendering. */
    fun buildLlmErrorNode(deps: WorkflowDependencies): Node =
        node<Any?, String>("llm_error_terminal") { context, _ ->
            val raw = context.state[SessionKeys.WORKFLOW_ERROR]?.toString()
                ?: "**Error — Language Model Call Failed:** Unable to complete the request."
            val redacted = SecretRedactor.redact(raw, deps.knownSecrets)
            emit(Content.fromText("model", redacted))
            redacted
        }

    private fun buildCorrectionFeedback(offending: List<String>, registry: VerifiedCitationRegistry): String =
        "Your previous draft contained unverified identifiers or dollar figures: ${offending.joinToString(", ")}. " +
            "Remove or replace them using ONLY verified citations: " +
            "SBIR=${registry.sbirIds.take(15)}, USPTO=${registry.usptoNumbers.take(15)}, " +
                "USASpending=${registry.usaSpendingAwardIds.take(15)}, DOC=${registry.documentIds.take(15)}."
}
