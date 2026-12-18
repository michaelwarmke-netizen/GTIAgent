/**
 * ADK workflow nodes for prompt intake/scoping, out-of-scope refusal, and
 * initial SBIR/STTR vendor discovery.
 */
package com.govtech.intel.agent

import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.types.Content
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.emit
import com.google.adk.kt.workflow.node
import com.govtech.intel.agent.WorkflowStateHelpers.readNodeLatencies
import com.govtech.intel.agent.WorkflowStateHelpers.timedNode
import com.govtech.intel.context.PromptBudgeter
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.observability.CacheStats
import com.govtech.intel.observability.ModelFailureEvent
import com.govtech.intel.observability.RunAuditRecord
import com.govtech.intel.resilience.LlmCallException
import com.govtech.intel.resilience.RetryClassifier
import com.govtech.intel.security.Hashing
import com.govtech.intel.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString

internal object IntakeAndDiscoveryNodes {
    fun buildIntakeNode(deps: WorkflowDependencies, maxPromptChars: Int): Node =
        node<Any?, ScopeSpec>("intake_agent") { context, _ ->
            timedNode(context, "intake_agent", deps.auditLogger) {
                val rawPrompt = context.userContent?.text().orEmpty().take(maxPromptChars)
                context.updateState(SessionKeys.USER_PROMPT, rawPrompt)
                val sessionCtx = SessionContextExtractor.extract(context.session, context.invocationId)
                val budgeted = PromptBudgeter.budgetIntake(
                    compactedSummary = sessionCtx.compactedSummary,
                    priorTurns = sessionCtx.priorTurns,
                    currentPrompt = rawPrompt,
                    turnWindow = deps.contextConfig.intakeTurnWindow,
                    maxTokens = deps.contextConfig.maxPromptTokens,
                    traceId = context.invocationId,
                    sessionId = context.session.key.id ?: "unknown",
                    modelName = deps.intakeLlm.modelName,
                    tokenCounter = deps.tokenCounter,
                )
                deps.auditLogger?.logContextBudget(budgeted.auditEvent)

                val spec = try {
                    deps.intakeLlm.scope(budgeted.prompt)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    val msg = if (ex is LlmCallException) ex.redactedUserMessage else {
                        val reason = SecretRedactor.sanitizeSummary(RetryClassifier.describe(ex), deps.knownSecrets)
                        deps.auditLogger?.logModelFailure(
                            ModelFailureEvent(
                                traceId = context.invocationId,
                                sessionId = context.session.key.id ?: "unknown",
                                operation = "intake_agent",
                                primaryModel = "intake",
                                fallbackModel = null,
                                attempts = 1,
                                retriable = RetryClassifier.isRetriable(ex),
                                reason = reason,
                            ),
                        )
                        SecretRedactor.redact("**Error — Language Model Call Failed (intake_agent):** $reason", deps.knownSecrets)
                    }
                    context.updateState(SessionKeys.WORKFLOW_ERROR, msg)
                    context.routes = listOf(Route.Tag("llm_error"))
                    return@timedNode ScopeSpec("", "", emptyList(), inScope = false, rejectionReason = msg)
                }
                context.updateState(SessionKeys.SCOPE_SPEC, AppJson.withDefaults.encodeToString(spec))
                context.routes = listOf(Route.Tag(if (spec.inScope) "in_scope" else "out_of_scope"))
                spec
            }
        }

    fun buildRefusalNode(deps: WorkflowDependencies): Node =
        node<ScopeSpec, String>("refusal_node") { context, spec ->
            timedNode(context, "refusal_node", deps.auditLogger) {
                val rawPrompt = context.state[SessionKeys.USER_PROMPT]?.toString().orEmpty()
                val reason = spec.rejectionReason ?: "Request is outside the DoD / GovTech market-gap intelligence scope."
                val traceId = context.invocationId
                val sessionId = context.session.key.id ?: "unknown"

                deps.auditLogger?.logSecurityRefusal(traceId, sessionId, rawPrompt, reason)
                deps.auditLogger?.logRunAudit(
                    RunAuditRecord(
                        sessionId = sessionId,
                        traceId = traceId,
                        scopeSpecHash = Hashing.sha256Hex(AppJson.withDefaults.encodeToString(spec)),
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

    fun buildSbirDiscoveryNode(
        deps: WorkflowDependencies,
        searchTool: BaseTool,
        errorCallback: GovTechToolErrorCallback,
    ): Node =
        node<ScopeSpec, SbirIntel>("sbir_discovery") { context, spec ->
            timedNode(context, "sbir_discovery", deps.auditLogger) {
                val response = DeterministicToolExecutor.execute(
                    context = context,
                    tool = searchTool,
                    args = mapOf("scopeJson" to AppJson.withDefaults.encodeToString(spec), "limit" to 20),
                    onToolError = errorCallback,
                )
                val intel = response["result"]?.toString()
                    ?.let { runCatching { AppJson.withDefaults.decodeFromString<SbirIntel>(it) }.getOrNull() }
                    ?: SbirIntel(emptyList())

                deps.cacheStatsTracker?.recordSbir(hit = intel.vendors.isNotEmpty())
                context.updateState(SessionKeys.SBIR_INTEL, AppJson.withDefaults.encodeToString(intel))
                intel
            }
        }
}
