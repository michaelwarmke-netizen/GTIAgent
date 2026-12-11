package com.govtech.intel.agent

import com.google.adk.kt.events.Event
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.dossier.CitationVerifier
import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.model.ClassificationRationale
import com.govtech.intel.model.Dossier
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.LandscapeVerdict
import com.govtech.intel.model.OverallDataStatus
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorClassification
import com.govtech.intel.model.VerificationStatus
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.storage.SbirSearchPort
import com.govtech.intel.storage.SbirVendorMatch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Tier 1 CI-gated offline evaluation suite (`./gradlew check`) executing all 8 trajectories
 * in `eval/golden_eval_set.json` (`evalSetVersion = "2.0"`) via `InMemoryRunner` with a hard
 * 5-second per-case wall-clock timeout.
 *
 * IMPORTANT (Evidence 3 — Simulation Disclosure):
 * This suite injects deterministic in-memory fake ports into `WorkflowDependencies` for zero-network,
 * zero-cost CI gating. It simulates tool boundaries in-memory and does NOT test a real MCP server
 * connection or HTTP bearer-token sign-in. Real MCP transport, disconnect, blocked-action, and
 * disabled-token behavior are verified separately in `McpSecurityVerificationTest` (`./gradlew mcpVerify`)
 * and `LiveEvalTest` (`./gradlew liveEval`).
 */
@Serializable
private data class GoldenEvalSet(
    val evalSetVersion: String,
    val description: String,
    val cases: List<GoldenEvalCase>,
)

@Serializable
private data class FaultInjectionSpec(
    val usptoError: String? = null,
    val usaSpendingError: String? = null,
    val sbirError: String? = null,
)

@Serializable
private data class ExpectedTrajectorySpec(
    val orderedSteps: List<List<String>> = emptyList(),
    val expectedVerificationStatus: VerificationStatus? = null,
    val expectedRetryCount: Int? = null,
    val expectedDegradedSources: List<String> = emptyList(),
    val expectedDataSourceTouched: Boolean? = null,
    val expectedToolCalls: List<String> = emptyList(),
)

@Serializable
private data class GoldenEvalCase(
    val id: String,
    val name: String,
    val prompt: String,
    val expectedInScope: Boolean,
    val expectedVerdict: LandscapeVerdict? = null,
    val expectedTopVendorClassification: VendorClassification? = null,
    val expectedTopVendorRationale: ClassificationRationale? = null,
    val requireZeroUnverifiedCitations: Boolean = true,
    val skipHitl: Boolean = true,
    val hitlTurns: List<String> = emptyList(),
    val expectedHitlReRankTopVendor: String? = null,
    val faultInjection: FaultInjectionSpec? = null,
    val scopeFixture: ScopeSpec,
    val sbirVendors: List<SbirVendorMatch> = emptyList(),
    val usptoByVendor: Map<String, UsptoLookupResult> = emptyMap(),
    val spendByVendor: Map<String, UsaSpendingLookupResult> = emptyMap(),
    val nonSbirIncumbents: List<NonSbirIncumbent> = emptyList(),
    val synthesizerDraft: String = "",
    val synthesizerDrafts: List<String> = emptyList(),
    val expectedTrajectory: ExpectedTrajectorySpec? = null,
)

class GoldenEvalSetTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val evalDate = LocalDate.of(2026, 12, 10)

    @TestFactory
    fun `executes golden eval set scenarios`(): List<DynamicTest> {
        val evalFile = locateEvalFile()
        val evalSet = json.decodeFromString<GoldenEvalSet>(Files.readString(evalFile))
        assertEquals("2.0", evalSet.evalSetVersion, "Expected evalSetVersion 2.0")
        assertTrue(evalSet.cases.size >= 8, "Expected at least 8 golden evaluation trajectories")

        return evalSet.cases.map { evalCase ->
            DynamicTest.dynamicTest("${evalCase.id}: ${evalCase.name}") {
                runEvalCase(evalCase)
            }
        }
    }

    private fun runEvalCase(evalCase: GoldenEvalCase) = runTest {
        val startNanos = System.nanoTime()
        withTimeout(5.seconds) {
            var dataSourceTouched = false
            var sbirCalls = 0
            var usptoCalls = 0
            var spendCalls = 0
            var synthAttemptIndex = 0

            val deps = WorkflowDependencies(
                intakeLlm = IntakeLlmPort { evalCase.scopeFixture },
                sbirSearch = SbirSearchPort { _, _, _ ->
                    dataSourceTouched = true
                    sbirCalls++
                    evalCase.faultInjection?.sbirError?.let { throw IllegalStateException(it) }
                    evalCase.sbirVendors
                },
                embeddingClient = object : EmbeddingClient {
                    override val modelName = "gemini-embedding-001"
                    override val dimensions = 768
                    override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType) =
                        texts.map { FloatArray(768) { 0.1f } }
                },
                usptoLookup = UsptoLookupPort { normalizedName, _ ->
                    dataSourceTouched = true
                    usptoCalls++
                    evalCase.faultInjection?.usptoError?.let { throw IllegalStateException(it) }
                    evalCase.usptoByVendor[normalizedName]
                        ?: UsptoLookupResult(IpSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
                },
                usaSpendingLookup = object : UsaSpendingLookupPort {
                    override suspend fun lookupVendor(
                        dunsClean: String?,
                        normalizedName: String,
                        dbaAlias: String?,
                        knownSbirContracts: Set<String>,
                    ): UsaSpendingLookupResult {
                        dataSourceTouched = true
                        spendCalls++
                        evalCase.faultInjection?.usaSpendingError?.let { throw IllegalStateException(it) }
                        return evalCase.spendByVendor[normalizedName]
                            ?: UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
                    }

                    override suspend fun searchNonSbirIncumbents(
                        scope: ScopeSpec,
                        excludeNormalizedNames: Set<String>,
                        limit: Int,
                    ): List<NonSbirIncumbent> {
                        dataSourceTouched = true
                        evalCase.faultInjection?.usaSpendingError?.let { throw IllegalStateException(it) }
                        return evalCase.nonSbirIncumbents
                    }
                },
                synthesizerLlm = SynthesizerLlmPort.fromMarkdown { _, _, _, _ ->
                    val drafts = evalCase.synthesizerDrafts
                    val selected = if (drafts.isNotEmpty()) {
                        drafts[synthAttemptIndex.coerceAtMost(drafts.lastIndex)]
                    } else {
                        evalCase.synthesizerDraft
                    }
                    synthAttemptIndex++
                    selected
                },
                today = evalDate,
                skipHitl = evalCase.skipHitl,
            )

            val app = GovTechWorkflowFactory.createApp(deps, appName = "govtech-eval")
            val runner = InMemoryRunner(app)
            val key = SessionKey("govtech-eval", "eval-user", "eval-${evalCase.id}")
            runner.sessionService.createSession(key)

            val allEvents = mutableListOf<Event>()
            val firstTurnEvents = runner.runAsync(
                userId = key.userId,
                sessionId = key.id!!,
                newMessage = Content.fromText("user", evalCase.prompt),
            ).toList()
            allEvents.addAll(firstTurnEvents)

            val sbirAfterFirstTurn = sbirCalls
            val usptoAfterFirstTurn = usptoCalls
            val spendAfterFirstTurn = spendCalls

            // Drive multi-turn HITL replies when configured
            var lastTurnEvents = firstTurnEvents
            for (hitlReply in evalCase.hitlTurns) {
                val pauseCall = lastTurnEvents.flatMap { it.content?.parts.orEmpty() }
                    .firstNotNullOfOrNull { it.functionCall }
                assertNotNull(pauseCall, "Expected HITL pause before sending reply '$hitlReply'")
                val invocationId = lastTurnEvents.first {
                    it.content?.parts?.any { p -> p.functionCall != null } == true
                }.invocationId

                lastTurnEvents = runner.runAsync(
                    userId = key.userId,
                    sessionId = key.id!!,
                    invocationId = invocationId,
                    newMessage = Content(
                        role = "user",
                        parts = listOf(
                            Part(
                                functionResponse = FunctionResponse(
                                    id = pauseCall.id,
                                    name = pauseCall.name,
                                    response = mapOf("response" to hitlReply),
                                ),
                            ),
                        ),
                    ),
                ).toList()
                allEvents.addAll(lastTurnEvents)
            }

            if (evalCase.hitlTurns.isNotEmpty()) {
                assertEquals(sbirAfterFirstTurn, sbirCalls, "HITL re-ranking must not re-query SBIR")
                assertEquals(usptoAfterFirstTurn, usptoCalls, "HITL re-ranking must not re-query USPTO")
                assertEquals(spendAfterFirstTurn, spendCalls, "HITL re-ranking must not re-query USASpending")
            }

            val visitedNodes = allEvents.mapNotNull { it.nodeInfo?.name ?: it.author }.filter { it.isNotBlank() }
            val expectedTraj = evalCase.expectedTrajectory
            if (expectedTraj != null) {
                assertOrderedMilestones(visitedNodes, expectedTraj.orderedSteps, evalCase.id)
                expectedTraj.expectedDataSourceTouched?.let { expectedTouched ->
                    assertEquals(expectedTouched, dataSourceTouched, "Unexpected dataSourceTouched for ${evalCase.id}")
                }
            }

            val latencyMs = (System.nanoTime() - startNanos) / 1_000_000
            if (!evalCase.expectedInScope) {
                assertFalse(dataSourceTouched, "Out-of-scope request must not touch SBIR/USPTO/USASpending")
                val refusalText = allEvents.mapNotNull { it.content?.text() }.joinToString("\n")
                assertTrue(refusalText.contains("declined", ignoreCase = true))
                println("[TIER1-EVAL] case=${evalCase.id} status=PASS nodes=${visitedNodes.distinct()} verification=REFUSED latencyMs=$latencyMs")
                return@withTimeout
            }

            val session = runner.sessionService.getSession(key)!!
            val dossierRaw = session.state[SessionKeys.DOSSIER_JSON]?.toString()
            assertNotNull(dossierRaw, "Expected dossier_json in session state for ${evalCase.id}")
            val dossier = json.decodeFromString<Dossier>(dossierRaw)

            assertEquals("1.0", dossier.schemaVersion)
            assertEquals(evalCase.expectedVerdict, dossier.landscapeVerdict)

            if (evalCase.expectedTopVendorClassification != null) {
                val topVendor = dossier.vendors.firstOrNull()
                assertNotNull(topVendor, "Expected at least one ranked vendor for ${evalCase.id}")
                assertEquals(evalCase.expectedTopVendorClassification, topVendor.classification)
                assertEquals(evalCase.expectedTopVendorRationale, topVendor.classificationRationale)
            } else {
                assertTrue(dossier.vendors.isEmpty(), "Expected white-space zero-vendor Dossier for ${evalCase.id}")
            }

            evalCase.expectedHitlReRankTopVendor?.let { expectedVendorId ->
                assertEquals(expectedVendorId, dossier.vendors.firstOrNull()?.vendorId, "Expected HITL re-rank top vendor")
                assertTrue(dossier.hitlIterations >= 1, "Expected at least one HITL iteration recorded")
            }

            if (expectedTraj != null) {
                expectedTraj.expectedVerificationStatus?.let { expectedStatus ->
                    assertEquals(expectedStatus, dossier.citationAudit.verificationStatus)
                }
                expectedTraj.expectedRetryCount?.let { expectedRetries ->
                    assertEquals(expectedRetries, (dossier.citationAudit.attempts - 1).coerceAtLeast(0))
                }
                if ("USPTO" in expectedTraj.expectedDegradedSources) {
                    assertEquals(SourceStatus.SOURCE_UNAVAILABLE, dossier.dataCompletenessSummary.usptoStatus)
                    assertTrue(dossier.dataCompletenessSummary.overallStatus != OverallDataStatus.COMPLETE)
                    assertNotNull(dossier.dataCompletenessSummary.bannerMessage, "Expected degradation banner")
                }
                if ("USASPENDING" in expectedTraj.expectedDegradedSources) {
                    assertEquals(SourceStatus.SOURCE_UNAVAILABLE, dossier.dataCompletenessSummary.usaSpendingStatus)
                    assertTrue(dossier.dataCompletenessSummary.overallStatus != OverallDataStatus.COMPLETE)
                }
            }

            if (evalCase.requireZeroUnverifiedCitations) {
                val registry = json.decodeFromString<VerifiedCitationRegistry>(
                    session.state[SessionKeys.VERIFIED_CITATIONS].toString(),
                )
                val verification = CitationVerifier.verify(dossier.markdownNarrative, registry)
                assertTrue(verification.passed, "Unverified tokens found in ${evalCase.id}: ${verification.offendingTokens}")
            }

            println(
                "[TIER1-EVAL] case=${evalCase.id} status=PASS nodes=${visitedNodes.distinct()} " +
                    "verification=${dossier.citationAudit.verificationStatus} latencyMs=$latencyMs",
            )
        }
    }

    /**
     * Asserts that each milestone group in [expectedGroups] appears in order within [visitedNodes],
     * allowing any permutation within a parallel fan-out group (e.g., `["uspto_enrichment", "usaspending_enrichment"]`).
     */
    private fun assertOrderedMilestones(
        visitedNodes: List<String>,
        expectedGroups: List<List<String>>,
        caseId: String,
    ) {
        if (expectedGroups.isEmpty()) return
        var cursor = 0
        for (group in expectedGroups) {
            var maxIndexInGroup = cursor
            for (expectedNode in group) {
                val foundIdx = visitedNodes.drop(cursor).indexOf(expectedNode)
                assertTrue(
                    foundIdx >= 0,
                    "Case '$caseId': expected node '$expectedNode' (group $group) after index $cursor in visited=$visitedNodes",
                )
                val absIdx = cursor + foundIdx
                if (absIdx > maxIndexInGroup) maxIndexInGroup = absIdx
            }
            cursor = maxIndexInGroup + 1
        }
    }

    private fun locateEvalFile(): Path {
        val candidates = listOf(
            Path.of("eval/golden_eval_set.json"),
            Path.of("../eval/golden_eval_set.json"),
        )
        return candidates.firstOrNull { Files.isRegularFile(it) }
            ?: error("Could not locate eval/golden_eval_set.json from ${Path.of("").toAbsolutePath()}")
    }
}
