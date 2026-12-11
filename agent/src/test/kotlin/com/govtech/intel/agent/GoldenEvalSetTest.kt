package com.govtech.intel.agent

import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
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
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorClassification
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.storage.SbirSearchPort
import com.govtech.intel.storage.SbirVendorMatch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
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

@Serializable
private data class GoldenEvalSet(
    val evalSetVersion: String,
    val description: String,
    val cases: List<GoldenEvalCase>,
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
    val scopeFixture: ScopeSpec,
    val sbirVendors: List<SbirVendorMatch> = emptyList(),
    val usptoByVendor: Map<String, UsptoLookupResult> = emptyMap(),
    val spendByVendor: Map<String, UsaSpendingLookupResult> = emptyMap(),
    val nonSbirIncumbents: List<NonSbirIncumbent> = emptyList(),
    val synthesizerDraft: String = "",
)

class GoldenEvalSetTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val evalDate = LocalDate.of(2026, 12, 10)

    @TestFactory
    fun `executes golden eval set scenarios`(): List<DynamicTest> {
        val evalFile = locateEvalFile()
        val evalSet = json.decodeFromString<GoldenEvalSet>(Files.readString(evalFile))
        assertTrue(evalSet.cases.isNotEmpty(), "Eval set must contain at least one case")

        return evalSet.cases.map { evalCase ->
            DynamicTest.dynamicTest("${evalCase.id}: ${evalCase.name}") {
                runEvalCase(evalCase)
            }
        }
    }

    private fun runEvalCase(evalCase: GoldenEvalCase) = runTest {
        var dataSourceTouched = false

        val deps = WorkflowDependencies(
            intakeLlm = IntakeLlmPort { evalCase.scopeFixture },
            sbirSearch = SbirSearchPort { _, _, _ ->
                dataSourceTouched = true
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
                    return evalCase.spendByVendor[normalizedName]
                        ?: UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
                }

                override suspend fun searchNonSbirIncumbents(
                    scope: ScopeSpec,
                    excludeNormalizedNames: Set<String>,
                    limit: Int,
                ): List<NonSbirIncumbent> {
                    dataSourceTouched = true
                    return evalCase.nonSbirIncumbents
                }
            },
            synthesizerLlm = SynthesizerLlmPort { _, _, _, _ -> evalCase.synthesizerDraft },
            today = evalDate,
            skipHitl = true,
        )

        val app = GovTechWorkflowFactory.createApp(deps, appName = "govtech-eval")
        val runner = InMemoryRunner(app)
        val key = SessionKey("govtech-eval", "eval-user", "eval-${evalCase.id}")
        runner.sessionService.createSession(key)

        val events = runner.runAsync(
            userId = key.userId,
            sessionId = key.id!!,
            newMessage = Content.fromText("user", evalCase.prompt),
        ).toList()

        if (!evalCase.expectedInScope) {
            assertFalse(dataSourceTouched, "Out-of-scope request must not touch SBIR/USPTO/USASpending")
            val refusalText = events.mapNotNull { it.content?.text() }.joinToString("\n")
            assertTrue(refusalText.contains("declined", ignoreCase = true))
            return@runTest
        }

        val session = runner.sessionService.getSession(key)!!
        val dossierRaw = session.state[SessionKeys.DOSSIER_JSON]?.toString()
        assertNotNull(dossierRaw, "Expected dossier_json in session state")
        val dossier = json.decodeFromString<Dossier>(dossierRaw)

        assertEquals("1.0", dossier.schemaVersion)
        assertEquals(evalCase.expectedVerdict, dossier.landscapeVerdict)

        val topVendor = dossier.vendors.firstOrNull()
        assertNotNull(topVendor, "Expected at least one ranked vendor")
        assertEquals(evalCase.expectedTopVendorClassification, topVendor.classification)
        assertEquals(evalCase.expectedTopVendorRationale, topVendor.classificationRationale)

        if (evalCase.requireZeroUnverifiedCitations) {
            val registry = json.decodeFromString<VerifiedCitationRegistry>(
                session.state[SessionKeys.VERIFIED_CITATIONS].toString(),
            )
            val verification = CitationVerifier.verify(dossier.markdownNarrative, registry)
            assertTrue(verification.passed, "Unverified tokens found: ${verification.offendingTokens}")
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
