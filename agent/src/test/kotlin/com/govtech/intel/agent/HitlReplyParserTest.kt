package com.govtech.intel.agent

import com.govtech.intel.model.ScoringWeights
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class HitlReplyParserTest {

    @Test
    fun `parses deterministic approval keywords without invoking LLM`() = runTest {
        var llmCalled = false
        val parser = HitlReplyParser(nlFallback = { llmCalled = true; null })

        assertIs<HitlDecision.Approve>(parser.parse("approve", ScoringWeights.DEFAULT))
        assertIs<HitlDecision.Approve>(parser.parse("OK", ScoringWeights.DEFAULT))
        assertIs<HitlDecision.Approve>(parser.parse("continue", ScoringWeights.DEFAULT))
        assertEquals(false, llmCalled)
    }

    @Test
    fun `parses JSON weight overrides and auto-normalizes to sum 1 0`() = runTest {
        val parser = HitlReplyParser(nlFallback = { null })

        val decision = parser.parse(
            """{"millRiskAvoidance": 10, "ipStrength": 20, "phase2Readiness": 50, "productionMaturity": 20}""",
            ScoringWeights.DEFAULT,
        )

        val update = assertIs<HitlDecision.UpdateWeights>(decision)
        assertEquals(0.10, update.weights.millRiskAvoidance, 1e-6)
        assertEquals(0.20, update.weights.ipStrength, 1e-6)
        assertEquals(0.50, update.weights.phase2Readiness, 1e-6)
        assertEquals(0.20, update.weights.productionMaturity, 1e-6)
    }

    @Test
    fun `parses key=value overrides and preserves unspecified defaults before normalizing`() = runTest {
        val parser = HitlReplyParser(nlFallback = { null })

        val decision = parser.parse("phase2_readiness=0.70, ip_strength=0.10", ScoringWeights.DEFAULT)
        val update = assertIs<HitlDecision.UpdateWeights>(decision)
        val sum = update.weights.millRiskAvoidance + update.weights.ipStrength +
            update.weights.phase2Readiness + update.weights.productionMaturity
        assertEquals(1.0, sum, 1e-6)
        assertEquals(0.70 / 1.30, update.weights.phase2Readiness, 1e-6)
    }

    @Test
    fun `falls back to NL parser for free-form text and returns Reprompt when unparseable`() = runTest {
        val parserWithFallback = HitlReplyParser(
            nlFallback = { ScoringWeights(0.1, 0.1, 0.7, 0.1) },
        )
        val parsed = parserWithFallback.parse("prioritize expiring phase 2 companies", ScoringWeights.DEFAULT)
        assertIs<HitlDecision.UpdateWeights>(parsed)

        val parserFailing = HitlReplyParser(nlFallback = { null })
        val reprompt = parserFailing.parse("gibberish reply ???", ScoringWeights.DEFAULT)
        assertIs<HitlDecision.Reprompt>(reprompt)
    }
}
