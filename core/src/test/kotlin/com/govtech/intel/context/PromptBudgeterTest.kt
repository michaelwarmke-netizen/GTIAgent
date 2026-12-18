package com.govtech.intel.context

import com.govtech.intel.model.ClassificationRationale
import com.govtech.intel.model.DataCompleteness
import com.govtech.intel.model.DataCompletenessSummary
import com.govtech.intel.model.DossierVendor
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.LandscapeVerdict
import com.govtech.intel.model.OverallDataStatus
import com.govtech.intel.model.Phase2Window
import com.govtech.intel.model.SbirSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorClassification
import com.govtech.intel.model.VendorSubScores
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.storage.DocumentChunkMatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PromptBudgeterTest {
    @Test
    fun `countTokens returns zero for empty text without calling tokenCounter`() = runTest {
        var calls = 0
        val counter = object : TokenCounter {
            override fun supportsModel(modelName: String): Boolean = true
            override suspend fun countTokens(text: String, modelName: String): Int {
                calls++
                return 42
            }
        }
        assertEquals(0, PromptBudgeter.countTokens("", "gemini-2.5-flash", counter))
        assertEquals(0, calls)
    }

    @Test
    fun `countTokens uses model counter when supported and falls back to heuristic otherwise`() = runTest {
        var calls = 0
        val counter = object : TokenCounter {
            override fun supportsModel(modelName: String): Boolean = modelName.startsWith("gemini-")
            override suspend fun countTokens(text: String, modelName: String): Int {
                calls++
                return 77
            }
        }
        val sample = "a".repeat(40) // heuristic = 10

        assertEquals(77, PromptBudgeter.countTokens(sample, "gemini-3.5-flash-lite", counter))
        assertEquals(1, calls)

        assertEquals(10, PromptBudgeter.countTokens(sample, "local-mock", counter))
        assertEquals(10, PromptBudgeter.countTokens(sample, null, counter))
        assertEquals(10, PromptBudgeter.countTokens(sample, "   ", counter))
        assertEquals(10, PromptBudgeter.countTokens(sample, "gemini-3.5-flash-lite", null))
        assertEquals(1, calls)
    }

    @Test
    fun `countTokens falls back to heuristic when tokenCounter returns null or negative`() = runTest {
        val sample = "abcd".repeat(5) // heuristic = 5
        val nullCounter = GeminiTokenCounter(countFn = { _, _ -> null })
        val negCounter = GeminiTokenCounter(countFn = { _, _ -> -1 })

        assertEquals(5, PromptBudgeter.countTokens(sample, "gemini-2.5-flash", nullCounter))
        assertEquals(5, PromptBudgeter.countTokens(sample, "gemini-2.5-flash", negCounter))
    }

    @Test
    fun `GeminiTokenCounter identifies Gemini models, catches errors, and rethrows cancellation`() = runTest {
        var calls = 0
        val okCounter = GeminiTokenCounter(countFn = { _, _ -> calls++; 123 })

        assertTrue(okCounter.supportsModel("gemini-3.5-flash-lite"))
        assertTrue(okCounter.supportsModel("models/gemini-2.5-flash"))
        assertTrue(okCounter.supportsModel("  GEMINI-2.0-FLASH  "))
        assertFalse(okCounter.supportsModel("local-mock"))
        assertFalse(okCounter.supportsModel("gpt-4o"))
        assertFalse(okCounter.supportsModel(""))

        assertEquals(123, okCounter.countTokens("hello", "gemini-2.5-flash"))
        assertNull(okCounter.countTokens("hello", "local-mock"))
        assertEquals(1, calls)

        val failingCounter = GeminiTokenCounter(countFn = { _, _ -> throw RuntimeException("transient network error") })
        assertNull(failingCounter.countTokens("hello", "gemini-2.5-flash"))
        assertEquals(2, PromptBudgeter.countTokens("hello", "gemini-2.5-flash", failingCounter))

        val cancelledCounter = GeminiTokenCounter(countFn = { _, _ -> throw CancellationException("cancelled") })
        assertFailsWith<CancellationException> {
            PromptBudgeter.countTokens("hello", "gemini-2.5-flash", cancelledCounter)
        }
    }

    @Test
    fun `budgetSynthesis uses model token counts and does not recount unchanged candidates`() = runTest {
        val scope = ScopeSpec("Sonar", "sonar", listOf("sonar"))
        val vendors = (1..12).map { sampleVendor(it) }
        val landscape = ScoredLandscape(
            landscapeVerdict = LandscapeVerdict.BUILD,
            verdictRationale = "White space",
            appliedWeights = ScoringWeights.DEFAULT,
            dataCompletenessSummary = DataCompletenessSummary(OverallDataStatus.COMPLETE, SourceStatus.VERIFIED_ZERO, SourceStatus.VERIFIED_ZERO, 0),
            vendors = vendors,
        )
        val registry = VerifiedCitationRegistry()
        val docs = listOf(
            DocumentChunkMatch("d1", "c1", 0, "Hi", "/a", "txt", "s", "DOC_HI", 0.9),
            DocumentChunkMatch("d2", "c2", 0, "Lo", "/b", "txt", "s", "DOC_LO", 0.2),
        )

        val seenPrompts = mutableListOf<String>()
        val counter = GeminiTokenCounter(countFn = { _, text ->
            seenPrompts += text
            when {
                "DOC_LO" in text -> 300
                "DOC_HI" in text -> 200
                "ADDITIONAL SCREENED VENDORS (COMPACTED):" !in text -> 150
                else -> 90
            }
        })

        // Tight budget forces dropping DOC_LO, DOC_HI, then compacting ranks 11-12.
        val result = PromptBudgeter.budgetSynthesis(
            instructions = "INST",
            scope = scope,
            landscape = landscape,
            registry = registry,
            correctionFeedback = null,
            supportingDocuments = docs,
            maxTokens = 100,
            modelName = "gemini-2.5-flash",
            tokenCounter = counter,
        )

        assertEquals(300, result.auditEvent.estimatedTokensBefore)
        assertEquals(90, result.auditEvent.estimatedTokensAfter)
        assertEquals(2, result.auditEvent.chunksDropped)
        assertEquals(2, result.auditEvent.vendorsCompacted)
        // Exactly 4 distinct prompts counted (initial, drop DOC_LO, drop DOC_HI, compact tail) — zero duplicates.
        assertEquals(4, seenPrompts.size)
        assertEquals(4, seenPrompts.distinct().size)
    }

    @Test
    fun `budgetIntake skips duplicate count when within turn window and trims using model counter`() = runTest {
        var calls = 0
        val counter = GeminiTokenCounter(countFn = { _, text ->
            calls++
            when {
                "turn 1" in text -> 250
                "turn 2" in text -> 150
                else -> 80
            }
        })

        val withinBudget = PromptBudgeter.budgetIntake(
            compactedSummary = null,
            priorTurns = listOf("turn 1", "turn 2"),
            currentPrompt = "now",
            turnWindow = 3,
            maxTokens = 500,
            modelName = "gemini-2.5-flash",
            tokenCounter = counter,
        )
        assertEquals(1, calls)
        assertEquals(250, withinBudget.auditEvent.estimatedTokensBefore)
        assertEquals(250, withinBudget.auditEvent.estimatedTokensAfter)

        calls = 0
        val overBudget = PromptBudgeter.budgetIntake(
            compactedSummary = null,
            priorTurns = listOf("turn 1", "turn 2"),
            currentPrompt = "now",
            turnWindow = 3,
            maxTokens = 100,
            modelName = "gemini-2.5-flash",
            tokenCounter = counter,
        )
        assertEquals(3, calls)
        assertEquals(0, overBudget.auditEvent.turnsKept)
        assertEquals(2, overBudget.auditEvent.turnsDropped)
        assertEquals(80, overBudget.auditEvent.estimatedTokensAfter)
    }

    private fun sampleVendor(rank: Int) = DossierVendor(
        rank = rank,
        inTopK = rank <= 10,
        vendorId = "v-$rank",
        canonicalName = "Vendor $rank",
        aliases = emptyList(),
        duns = "00000000$rank".takeLast(9),
        uei = null,
        isNonSbirIncumbent = false,
        classification = VendorClassification.BUILD,
        classificationRationale = ClassificationRationale.EARLY_STAGE_UNPROVEN,
        compositeRankScore = 50.0,
        millRiskScore = 10,
        millRiskBand = null,
        insufficientHistory = false,
        subScores = VendorSubScores(50, 50, 50, 50),
        phase2Window = Phase2Window.ACTIVE,
        expiringSoon = false,
        sbirSummary = SbirSummary(1, 0, 1, 100_000.0),
        ipSummary = IpSummary(sourceStatus = SourceStatus.VERIFIED_ZERO),
        spendSummary = SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO),
        dataCompleteness = DataCompleteness.COMPLETE,
        citations = emptyList(),
    )
}
