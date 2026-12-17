package com.govtech.intel.agent

import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.Dossier
import com.govtech.intel.model.DossierSynthesisOutput
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VerificationStatus
import com.govtech.intel.model.VerifiedCitation
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.storage.DocumentChunkMatch
import com.govtech.intel.storage.DocumentSearchPort
import com.govtech.intel.storage.SbirSearchPort
import com.govtech.intel.storage.SbirVendorMatch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DocumentRetrievalWorkflowTest {
    private val today = LocalDate.of(2026, 12, 10)
    private val sampleChunk = DocumentChunkMatch(
        documentId = "doc-field-42",
        chunkId = "chunk-1",
        chunkIndex = 0,
        title = "Harbor Field Memo",
        sourcePath = "/tmp/harbor.md",
        documentType = "markdown",
        strategyKey = "markdown_heading:1200:150",
        contentText = "HarborTech demonstrated endurance under contract W911NF-26-C-0099 worth $3.2M.",
        relevanceScore = 0.88,
    )

    @Test
    fun `retrieves supporting docs in parallel, verifies DOC citations, and leaves deterministic scores unchanged`() = runTest {
        val withoutDocs = runWorkflow(docs = emptyList(), emitHallucinatedFirst = false)
        val withDocs = runWorkflow(docs = listOf(sampleChunk), emitHallucinatedFirst = true)

        assertEquals(VerificationStatus.VERIFIED_AFTER_RETRY, withDocs.dossier.citationAudit.verificationStatus)
        assertEquals(1, withDocs.receivedDocsCount)
        assertTrue(withDocs.dossier.markdownNarrative.contains("[DOC:doc-field-42]"))

        // Deterministic verdict, classification, rationale, and mill risk score are completely unchanged.
        assertEquals(withoutDocs.dossier.landscapeVerdict, withDocs.dossier.landscapeVerdict)
        assertEquals(withoutDocs.dossier.vendors.size, withDocs.dossier.vendors.size)
        val vWithout = withoutDocs.dossier.vendors.single()
        val vWith = withDocs.dossier.vendors.single()
        assertEquals(vWithout.classification, vWith.classification)
        assertEquals(vWithout.classificationRationale, vWith.classificationRationale)
        assertEquals(vWithout.millRiskScore, vWith.millRiskScore)
    }

    private data class RunOutcome(val dossier: Dossier, val receivedDocsCount: Int)

    private suspend fun runWorkflow(docs: List<DocumentChunkMatch>, emitHallucinatedFirst: Boolean): RunOutcome {
        var attempts = 0
        var receivedDocs = 0
        val synthesizer = object : SynthesizerLlmPort {
            override suspend fun synthesize(
                scope: ScopeSpec,
                landscape: ScoredLandscape,
                registry: VerifiedCitationRegistry,
                correctionFeedback: String?,
            ): DossierSynthesisOutput = DossierSynthesisOutput.fromPlainMarkdown("Unused")

            override suspend fun synthesizeWithDocuments(
                scope: ScopeSpec,
                landscape: ScoredLandscape,
                registry: VerifiedCitationRegistry,
                correctionFeedback: String?,
                supportingDocuments: List<DocumentChunkMatch>,
            ): DossierSynthesisOutput {
                attempts++
                receivedDocs = supportingDocuments.size
                if (emitHallucinatedFirst && attempts == 1) {
                    return DossierSynthesisOutput.fromPlainMarkdown("Citing fake [DOC:doc-does-not-exist] and $99M.")
                }
                val docNote = if (supportingDocuments.isNotEmpty()) {
                    " Field memo [DOC:doc-field-42] cites W911NF-26-C-0099 ($3.2M)."
                } else {
                    ""
                }
                return DossierSynthesisOutput.fromPlainMarkdown("HarborTech holds [SBIR:FA8649-25-C-0100] ($1.5M).$docNote")
            }
        }

        val deps = WorkflowDependencies(
            intakeLlm = IntakeLlmPort { ScopeSpec("Maritime sonar", "maritime sonar", listOf("maritime", "sonar"), inScope = true) },
            sbirSearch = SbirSearchPort { _, _, _ ->
                listOf(
                    SbirVendorMatch(
                        vendorKey = "duns:123456789",
                        canonicalName = "HarborTech LLC",
                        dunsClean = "123456789",
                        aliases = listOf("harbortech"),
                        totalSbirAwards = 2,
                        phase1Count = 1,
                        phase2Count = 1,
                        totalSbirDollars = 1_500_000.0,
                        latestPhase2EndDate = "2027-06-01",
                        latestPhase2AwardYear = 2025,
                        relevanceScore = 0.9,
                        citations = listOf(VerifiedCitation(CitationSource.SBIR, "FA8649-25-C-0100", "Sonar", 1_500_000.0)),
                    ),
                )
            },
            embeddingClient = null,
            usptoLookup = UsptoLookupPort { _, _ -> UsptoLookupResult(IpSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList()) },
            usaSpendingLookup = object : UsaSpendingLookupPort {
                override suspend fun lookupVendor(dunsClean: String?, normalizedName: String, dbaAlias: String?, knownSbirContracts: Set<String>) =
                    UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
                override suspend fun searchNonSbirIncumbents(scope: ScopeSpec, excludeNormalizedNames: Set<String>, limit: Int) =
                    emptyList<NonSbirIncumbent>()
            },
            synthesizerLlm = synthesizer,
            documentSearch = DocumentSearchPort { _, _, _, _ -> docs },
            today = today,
            skipHitl = true,
        )

        val appName = "doc-retrieval-test-${docs.size}"
        val app = GovTechWorkflowFactory.createApp(deps, appName = appName)
        val runner = InMemoryRunner(app)
        val key = SessionKey(appName, "u1", "s1")
        runner.sessionService.createSession(key)
        runner.runAsync(userId = key.userId, sessionId = key.id!!, newMessage = Content.fromText("user", "Evaluate maritime sonar")).toList()

        val session = runner.sessionService.getSession(key)!!
        val storedDocIntel = AppJson.withDefaults.decodeFromString<DocumentIntel>(session.state[SessionKeys.DOCUMENT_INTEL].toString())
        assertEquals(docs.size, storedDocIntel.chunks.size)
        val dossier = AppJson.withDefaults.decodeFromString<Dossier>(session.state[SessionKeys.DOSSIER_JSON].toString())
        return RunOutcome(dossier, receivedDocs)
    }
}
