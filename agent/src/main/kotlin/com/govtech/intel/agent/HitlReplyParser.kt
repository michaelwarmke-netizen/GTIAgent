/**
 * Parses human-in-the-loop (HITL) replies during weight review into approval,
 * normalized weight updates, or a reprompt request.
 */
package com.govtech.intel.agent

import com.govtech.intel.model.AppJson
import com.govtech.intel.model.ScoringWeights
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

sealed interface HitlDecision {
    data object Approve : HitlDecision
    data class UpdateWeights(val weights: ScoringWeights) : HitlDecision
    data class Reprompt(val message: String) : HitlDecision
}

class HitlReplyParser(
    private val nlFallback: suspend (String) -> ScoringWeights? = { null },
) {
    private val approveTokens = setOf("approve", "approved", "ok", "okay", "continue", "lgtm", "yes", "proceed")
    private val kvRegex = Regex("""([a-zA-Z0-9_]+)\s*[:=]\s*([0-9]+(?:\.[0-9]+)?)""")

    suspend fun parse(reply: String, currentWeights: ScoringWeights): HitlDecision {
        val trimmed = reply.trim()
        if (trimmed.isEmpty()) {
            return HitlDecision.Reprompt("Please reply 'approve' to generate the Dossier, or provide updated weights (e.g. phase2_readiness=0.50, ip_strength=0.30).")
        }
        if (trimmed.lowercase() in approveTokens) return HitlDecision.Approve

        parseJsonWeights(trimmed, currentWeights)?.let { return HitlDecision.UpdateWeights(it) }
        parseKeyValueWeights(trimmed, currentWeights)?.let { return HitlDecision.UpdateWeights(it) }

        val nlWeights = runCatching { nlFallback(trimmed)?.normalized() }.getOrNull()
        if (nlWeights != null) return HitlDecision.UpdateWeights(nlWeights)

        return HitlDecision.Reprompt(
            "Could not parse weight adjustments from '$trimmed'. Reply 'approve' or specify weights as JSON or key=value pairs " +
                "(mill_risk_avoidance, ip_strength, phase2_readiness, production_maturity).",
        )
    }

    private fun parseJsonWeights(trimmed: String, current: ScoringWeights): ScoringWeights? {
        if (!trimmed.startsWith("{")) return null
        val obj = runCatching { AppJson.default.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        return applyOverrides(
            entries = obj.mapValues { it.value.jsonPrimitive.doubleOrNull },
            current = current,
        )
    }

    private fun parseKeyValueWeights(trimmed: String, current: ScoringWeights): ScoringWeights? {
        val matches = kvRegex.findAll(trimmed).toList()
        if (matches.isEmpty()) return null
        val entries = matches.associate { match ->
            match.groupValues[1] to match.groupValues[2].toDoubleOrNull()
        }
        return applyOverrides(entries, current)
    }

    private fun applyOverrides(entries: Map<String, Double?>, current: ScoringWeights): ScoringWeights? {
        var mill = current.millRiskAvoidance
        var ip = current.ipStrength
        var p2 = current.phase2Readiness
        var prod = current.productionMaturity
        var matchedAny = false

        for ((rawKey, value) in entries) {
            if (value == null || value < 0.0) continue
            when (rawKey.lowercase().replace("_", "")) {
                "millriskavoidance", "millrisk", "mill" -> { mill = value; matchedAny = true }
                "ipstrength", "ip", "patents" -> { ip = value; matchedAny = true }
                "phase2readiness", "phase2", "p2" -> { p2 = value; matchedAny = true }
                "productionmaturity", "production", "spend" -> { prod = value; matchedAny = true }
            }
        }
        if (!matchedAny) return null
        return runCatching {
            ScoringWeights(
                millRiskAvoidance = mill,
                ipStrength = ip,
                phase2Readiness = p2,
                productionMaturity = prod,
            ).normalized()
        }.getOrNull()
    }
}
