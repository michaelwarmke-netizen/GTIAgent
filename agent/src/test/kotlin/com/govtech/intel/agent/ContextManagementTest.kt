package com.govtech.intel.agent

import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.summarizer.EventsCompactionConfig
import com.google.adk.kt.summarizer.TokenThresholdEventCompactor
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.UsageMetadata
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.context.ContextManagementConfig
import com.govtech.intel.context.PromptBudgeter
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
import com.govtech.intel.storage.SbirSearchPort
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ContextManagementTest {
    private val scope = ScopeSpec("Autonomous sonar", "autonomous sonar", listOf("sonar"))

    @Test
    fun `synthesis budgeter drops lowest-scoring chunks first, compacts ranks 11+, and pins Tier 1 invariants`() = runTest {
        val vendors = (1..14).map { rank ->
            DossierVendor(
                rank = rank,
                inTopK = rank <= 10,
                vendorId = "v-$rank",
                canonicalName = "Vendor $rank Corp",
                aliases = listOf("vendor $rank"),
                duns = "00000000$rank".takeLast(9),
                uei = null,
                isNonSbirIncumbent = false,
                classification = VendorClassification.BUILD,
                classificationRationale = ClassificationRationale.EARLY_STAGE_UNPROVEN,
                compositeRankScore = 90.0 - rank,
                millRiskScore = 20,
                millRiskBand = null,
                insufficientHistory = false,
                subScores = VendorSubScores(50, 50, 50, 80),
                phase2Window = Phase2Window.ACTIVE,
                expiringSoon = false,
                sbirSummary = SbirSummary(1, 0, 1, 500_000.0),
                ipSummary = IpSummary(sourceStatus = SourceStatus.VERIFIED_ZERO),
                spendSummary = SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO),
                dataCompleteness = DataCompleteness.COMPLETE,
                citations = emptyList(),
            )
        }
        val landscape = ScoredLandscape(
            landscapeVerdict = LandscapeVerdict.BUILD,
            verdictRationale = "White space",
            appliedWeights = ScoringWeights.DEFAULT,
            dataCompletenessSummary = DataCompletenessSummary(OverallDataStatus.COMPLETE, SourceStatus.VERIFIED_ZERO, SourceStatus.VERIFIED_ZERO, 0),
            vendors = vendors,
        )
        val registry = VerifiedCitationRegistry(sbirIds = setOf("PINNED-SBIR-999"), documentIds = setOf("doc-pinned"))
        val docs = listOf(
            DocumentChunkMatch("doc-hi", "c1", 0, "High", "/a", "txt", "recursive:1000:150", "HIGH_SCORE " + "a".repeat(800), 0.95),
            DocumentChunkMatch("doc-lo", "c2", 0, "Low", "/b", "txt", "recursive:1000:150", "LOW_SCORE " + "b".repeat(800), 0.10),
        )
        val feedback = "PINNED_FEEDBACK_FIX_CITATIONS"

        // Set a tight budget so both docs are dropped and ranks 11-14 are compacted.
        val unbudgeted = PromptBudgeter.budgetSynthesis("PINNED_INST", scope, landscape, registry, feedback, docs, maxTokens = 100_000)
        val tightBudget = unbudgeted.auditEvent.estimatedTokensBefore - 500
        val budgeted = PromptBudgeter.budgetSynthesis("PINNED_INST", scope, landscape, registry, feedback, docs, maxTokens = tightBudget)

        assertTrue(budgeted.auditEvent.chunksDropped >= 1)
        assertEquals(4, budgeted.auditEvent.vendorsCompacted)
        assertTrue(budgeted.auditEvent.estimatedTokensAfter < budgeted.auditEvent.estimatedTokensBefore)
        assertTrue("ADDITIONAL SCREENED VENDORS (COMPACTED):" in budgeted.prompt)
        // Tier 1 invariants always survive intact.
        assertTrue("PINNED_INST" in budgeted.prompt)
        assertTrue("PINNED-SBIR-999" in budgeted.prompt)
        assertTrue("doc-pinned" in budgeted.prompt)
        assertTrue("PINNED_FEEDBACK_FIX_CITATIONS" in budgeted.prompt)
        assertTrue("Autonomous sonar" in budgeted.prompt)
        // Lower-scoring doc was dropped before higher-scoring doc.
        assertFalse("LOW_SCORE" in budgeted.prompt)
    }

    @Test
    fun `intake budgeter keeps only the sliding window of recent turns and pins summary and current prompt`() = runTest {
        val turns = (1..6).map { "user: turn number $it" }
        val res = PromptBudgeter.budgetIntake(
            compactedSummary = "Prior summary about coastal buoys.",
            priorTurns = turns,
            currentPrompt = "Now focus on endurance.",
            turnWindow = 3,
            maxTokens = 10_000,
        )
        assertEquals(3, res.auditEvent.turnsKept)
        assertEquals(3, res.auditEvent.turnsDropped)
        assertTrue(res.auditEvent.hadCompactedSummary)
        assertFalse("turn number 1" in res.prompt)
        assertFalse("turn number 3" in res.prompt)
        assertTrue("turn number 4" in res.prompt)
        assertTrue("turn number 6" in res.prompt)
        assertTrue("Prior summary about coastal buoys." in res.prompt)
        assertTrue("Now focus on endurance." in res.prompt)
    }

    @Test
    fun `ADK TokenThresholdEventCompactor triggers DeterministicEventSummarizer and extracts summary`() = runTest {
        var summarizedCount = 0
        val summarizer = DeterministicEventSummarizer(onSummarized = { summarizedCount += it })
        val config = EventsCompactionConfig(summarizer = summarizer, tokenThreshold = 100, eventRetentionSize = 1)
        val sessionService = InMemorySessionService()
        val key = SessionKey("compact-app", "u1", "s1")
        var session = sessionService.createSession(key)

        val baseTs = 1_000_000L
        for (i in 1..4) {
            val ev = Event(
                id = "ev-$i",
                invocationId = "inv-$i",
                author = if (i % 2 == 1) "user" else "model",
                content = Content.fromText(if (i % 2 == 1) "user" else "model", "Message $i " + "detail ".repeat(30)),
                usageMetadata = if (i % 2 == 0) UsageMetadata(promptTokenCount = 250, candidatesTokenCount = 50, totalTokenCount = 300) else null,
                timestamp = baseTs + i * 1000L,
            )
            sessionService.appendEvent(session, ev)
        }
        session = sessionService.getSession(key)!!

        val compactor = TokenThresholdEventCompactor(config, key.appName, key.userId)
        compactor.compact(session, sessionService)
        assertTrue(summarizedCount >= 2, "Expected compactor to summarize earlier events, got $summarizedCount")

        val updated = sessionService.getSession(key)!!
        val extracted = SessionContextExtractor.extract(updated, currentInvocationId = "inv-new")
        assertNotNull(extracted.compactedSummary)
        assertTrue(extracted.compactedSummary!!.contains("Summary of"))
        assertTrue(extracted.priorTurns.size <= 2)
    }

    @Test
    fun `GovTechWorkflowFactory wires EventsCompactionConfig onto App`() {
        val deps = WorkflowDependencies(
            intakeLlm = IntakeLlmPort { scope },
            sbirSearch = SbirSearchPort { _, _, _ -> emptyList() },
            embeddingClient = null,
            usptoLookup = UsptoLookupPort { _, _ -> UsptoLookupResult(IpSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList()) },
            usaSpendingLookup = object : UsaSpendingLookupPort {
                override suspend fun lookupVendor(dunsClean: String?, normalizedName: String, dbaAlias: String?, knownSbirContracts: Set<String>) =
                    UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
                override suspend fun searchNonSbirIncumbents(scope: ScopeSpec, excludeNormalizedNames: Set<String>, limit: Int) =
                    emptyList<NonSbirIncumbent>()
            },
            synthesizerLlm = SynthesizerLlmPort { _, _, _, _ -> com.govtech.intel.model.DossierSynthesisOutput.fromPlainMarkdown("ok") },
            contextConfig = ContextManagementConfig(compactionTokenThreshold = 4_000, compactionRetentionSize = 4, intakeTurnWindow = 2, maxPromptTokens = 12_000),
        )
        val app = GovTechWorkflowFactory.createApp(deps)
        assertEquals(4_000, app.eventsCompactionConfig?.tokenThreshold)
        assertEquals(4, app.eventsCompactionConfig?.eventRetentionSize)
        assertNotNull(app.eventsCompactionConfig?.summarizer)
    }
}
