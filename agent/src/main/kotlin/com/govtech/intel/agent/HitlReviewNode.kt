/**
 * Human-in-the-loop (HITL) weight review node that pauses execution for user
 * approval or weight adjustments before final dossier synthesis.
 */
package com.govtech.intel.agent

import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.requestInput
import com.govtech.intel.agent.WorkflowStateHelpers.readJsonState
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.ScoredLandscape
import kotlinx.serialization.encodeToString
import java.util.Locale

internal object HitlReviewNode {
    private const val MAX_HITL_ITERATIONS = 5

    fun build(deps: WorkflowDependencies): Node =
        node<Any?, ScoredLandscape>("hitl_review", rerunOnResume = true) { context, _ ->
            val landscape = readJsonState<ScoredLandscape>(context, SessionKeys.SCORED_LANDSCAPE)
            val iterations = (context.state[SessionKeys.HITL_ITERATIONS] as? Number)?.toInt() ?: 0
            if (iterations >= MAX_HITL_ITERATIONS) {
                context.routes = listOf(Route.Tag("approved"))
                return@node landscape
            }

            val interruptId = "hitl_weights_$iterations"
            val resumedValue = context.resumeInputs[interruptId]
            if (resumedValue == null) {
                requestInput(interruptId = interruptId, message = renderPreview(landscape, iterations))
            }

            when (val decision = deps.hitlReplyParser.parse(extractReplyText(resumedValue), landscape.appliedWeights)) {
                is HitlDecision.Approve -> context.routes = listOf(Route.Tag("approved"))
                is HitlDecision.UpdateWeights -> applyWeights(context, decision, iterations)
                is HitlDecision.Reprompt -> {
                    val repromptId = "hitl_reprompt_$iterations"
                    val repromptValue = context.resumeInputs[repromptId]
                    if (repromptValue == null) {
                        requestInput(interruptId = repromptId, message = decision.message)
                    }
                    val retryDecision = deps.hitlReplyParser.parse(extractReplyText(repromptValue), landscape.appliedWeights)
                    if (retryDecision is HitlDecision.UpdateWeights) {
                        applyWeights(context, retryDecision, iterations)
                    } else {
                        context.routes = listOf(Route.Tag("approved"))
                    }
                }
            }
            landscape
        }

    private fun applyWeights(context: com.google.adk.kt.agents.Context, decision: HitlDecision.UpdateWeights, iterations: Int) {
        context.updateState(SessionKeys.SCORING_WEIGHTS, AppJson.withDefaults.encodeToString(decision.weights))
        context.updateState(SessionKeys.HITL_ITERATIONS, iterations + 1)
        context.routes = listOf(Route.Tag("rescore"))
    }

    private fun extractReplyText(resumedValue: Any?): String = when (resumedValue) {
        is String -> resumedValue
        is Map<*, *> -> (resumedValue["response"] ?: resumedValue["text"] ?: resumedValue["value"] ?: resumedValue.values.firstOrNull()).toString()
        else -> resumedValue?.toString().orEmpty()
    }

    private fun renderPreview(landscape: ScoredLandscape, iteration: Int): String {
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
}
