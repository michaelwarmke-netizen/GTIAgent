package com.govtech.intel.agent

import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.types.Content
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.Dossier
import com.govtech.intel.model.DossierSynthesisOutput
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorNarrative
import com.govtech.intel.model.VerificationStatus
import com.govtech.intel.model.VerifiedCitation
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.storage.SbirSearchPort
import com.govtech.intel.storage.SbirVendorMatch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RegisteredToolsAndSchemaTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val today = LocalDate.of(2026, 12, 10)

    @Test
    fun `KSP registers all 4 local ADK tools with KDoc descriptions and returns structured ToolErrorPayload on bad input`() = runTest {
        val localTools = GovTechLocalTools(
            sbirSearch = SbirSearchPort { _, _, _ -> emptyList() },
            embeddingClient = null,
            usaSpendingLookup = object : UsaSpendingLookupPort {
                override suspend fun lookupVendor(dunsClean: String?, normalizedName: String, dbaAlias: String?, knownSbirContracts: Set<String>) =
                    UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
                override suspend fun searchNonSbirIncumbents(scope: ScopeSpec, excludeNormalizedNames: Set<String>, limit: Int) =
                    emptyList<NonSbirIncumbent>()
            },
            today = today,
        )

        val generated = localTools.generatedTools()
        assertEquals(
            setOf("search_sbir_awards", "lookup_usaspending_awards", "score_govtech_landscape", "search_documents"),
            generated.map { it.name }.toSet(),
        )
        generated.forEach { tool ->
            assertTrue(tool.description.isNotBlank(), "Tool ${tool.name} should have KDoc description")
            assertNotNull(tool.declaration(), "Tool ${tool.name} should expose FunctionDeclaration")
        }

        val badResult = localTools.searchSbirAwards(scopeJson = "{not valid json")
        assertTrue(badResult.containsKey(FunctionTool.ERROR_KEY))
        assertEquals("INVALID_INPUT", badResult["code"])
        assertEquals(false, badResult["retryable"])
        assertEquals("SOURCE_UNAVAILABLE", badResult["sourceStatus"])
    }

    @Test
    fun `Gemini responseSchema builders produce shallow map-free schemas for Intake, HITL, and DossierSynthesisOutput`() {
        val scopeSchema = GeminiResponseSchemas.scopeSpecSchema()
        val weightsSchema = GeminiResponseSchemas.scoringWeightsSchema()
        val synthSchema = GeminiResponseSchemas.dossierSynthesisOutputSchema()

        assertTrue(scopeSchema.properties().get().containsKey("inScope"))
        assertTrue(weightsSchema.properties().get().containsKey("phase2Readiness"))
        val synthProps = synthSchema.properties().get()
        assertTrue(synthProps.containsKey("executiveSummary"))
        assertTrue(synthProps.containsKey("verdictNarrative"))
        assertTrue(synthProps.containsKey("vendorDeepDives"))
        assertTrue(synthProps.containsKey("caveatsMarkdown"))
        assertTrue(synthProps.containsKey("fullMarkdownNarrative"))
    }

    @Test
    fun `CitationVerificationNode checks all prose fields in DossierSynthesisOutput and emits RunAuditRecord`() = runTest {
        val auditLines = mutableListOf<String>()
        var attempts = 0

        val deps = WorkflowDependencies(
            intakeLlm = IntakeLlmPort {
                ScopeSpec("Autonomous swarm RF sensing", "swarm RF sensing", listOf("swarm", "RF"), inScope = true)
            },
            sbirSearch = SbirSearchPort { _, _, _ ->
                listOf(
                    SbirVendorMatch(
                        vendorKey = "duns:111222333",
                        canonicalName = "Beacon RF Labs LLC",
                        dunsClean = "111222333",
                        aliases = listOf("beacon rf labs"),
                        totalSbirAwards = 2,
                        phase1Count = 1,
                        phase2Count = 1,
                        totalSbirDollars = 1_500_000.0,
                        latestPhase2EndDate = "2027-06-01",
                        latestPhase2AwardYear = 2025,
                        relevanceScore = 0.91,
                        citations = listOf(VerifiedCitation(CitationSource.SBIR, "FA8649-25-C-0900", "RF Sensing", 1_500_000.0)),
                    ),
                )
            },
            embeddingClient = null,
            usptoLookup = UsptoLookupPort { _, _ ->
                UsptoLookupResult(IpSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
            },
            usaSpendingLookup = object : UsaSpendingLookupPort {
                override suspend fun lookupVendor(dunsClean: String?, normalizedName: String, dbaAlias: String?, knownSbirContracts: Set<String>) =
                    UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
                override suspend fun searchNonSbirIncumbents(scope: ScopeSpec, excludeNormalizedNames: Set<String>, limit: Int) =
                    emptyList<NonSbirIncumbent>()
            },
            synthesizerLlm = SynthesizerLlmPort { _, _, _, _ ->
                attempts++
                if (attempts == 1) {
                    // Hallucination hidden inside executiveSummary even though fullMarkdownNarrative is clean
                    DossierSynthesisOutput(
                        executiveSummary = "Beacon RF Labs won fake award [SBIR:FAKE-1234] worth $88M.",
                        verdictNarrative = "Verdict: BUILD.",
                        vendorDeepDives = listOf(VendorNarrative("duns:111222333", "Holds [SBIR:FA8649-25-C-0900].")),
                        caveatsMarkdown = "Verified against SBIR.",
                        fullMarkdownNarrative = "# Dossier\nVerified [SBIR:FA8649-25-C-0900] ($1.50M).",
                    )
                } else {
                    DossierSynthesisOutput(
                        executiveSummary = "Beacon RF Labs holds verified [SBIR:FA8649-25-C-0900] ($1.50M).",
                        verdictNarrative = "Verdict: BUILD.",
                        vendorDeepDives = listOf(VendorNarrative("duns:111222333", "Holds [SBIR:FA8649-25-C-0900].")),
                        caveatsMarkdown = "Verified against SBIR.",
                        fullMarkdownNarrative = "# Dossier\nVerified [SBIR:FA8649-25-C-0900] ($1.50M).",
                    )
                }
            },
            today = today,
            skipHitl = true,
            auditLogger = AuditLogger(knownSecrets = listOf("secret-api-key-999"), sink = auditLines::add),
        )

        val app = GovTechWorkflowFactory.createApp(deps, appName = "govtech-schema-test")
        val runner = InMemoryRunner(app)
        val key = SessionKey("govtech-schema-test", "u1", "sess-schema")
        runner.sessionService.createSession(key)

        runner.runAsync(
            userId = key.userId,
            sessionId = key.id!!,
            newMessage = Content.fromText("user", "Autonomous swarm RF sensing"),
        ).toList()

        assertEquals(2, attempts, "Hallucination in executiveSummary must trigger retry")
        val session = runner.sessionService.getSession(key)!!
        val dossier = json.decodeFromString<Dossier>(session.state[SessionKeys.DOSSIER_JSON].toString())
        assertEquals(VerificationStatus.VERIFIED_AFTER_RETRY, dossier.citationAudit.verificationStatus)
        assertNotNull(dossier.synthesisProjection)
        assertEquals(1, dossier.synthesisProjection!!.vendorDeepDives.size)

        assertTrue(auditLines.any { it.contains("\"eventType\":\"NODE_COMPLETE\"") })
        assertTrue(auditLines.any { it.contains("\"eventType\":\"RUN_AUDIT\"") })
        assertFalse(auditLines.any { it.contains("secret-api-key-999") })
    }
}
