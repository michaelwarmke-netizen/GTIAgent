package com.govtech.intel.dossier

import com.govtech.intel.model.CitationAudit
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.Dossier
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.SbirSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorEvidence
import com.govtech.intel.model.VerificationStatus
import com.govtech.intel.model.VerifiedCitation
import com.govtech.intel.scoring.LandscapeScorer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CitationGuardrailAndDossierTest {
    private val today = LocalDate.of(2026, 12, 10)
    private val scope = ScopeSpec(
        capabilityAreaSummary = "Autonomous edge sensor fusion for Air Force ISR",
        semanticQuery = "autonomous edge sensor fusion ISR",
        keywords = listOf("edge", "sensor fusion", "ISR"),
        dodBranches = listOf("Air Force"),
        naicsCodes = listOf("541715"),
        pscCodes = listOf("AC12"),
    )

    @Test
    fun `accepts verified bracketed tags, normalized USPTO kind-codes, rounded dollars, and user-prompt exemptions`() {
        val landscape = sampleLandscape()
        val registry = VerifiedCitationRegistryBuilder.build(
            landscape = landscape,
            userPrompt = "Evaluate solicitation FA8649-26-S-9999 with a $3.5M ceiling for edge sensor fusion.",
        )

        val draft = """
            ATA Engineering holds [SBIR:FA8649-24-C-0002] totaling $1.75M in SBIR awards,
            active patent [USPTO:US11,328,000B2], and Phase III contract [USASpending:FA864924C0055] worth $2.5M.
            Per solicitation FA8649-26-S-9999 ($3.5M ceiling) and the $1M transition threshold, this is verified.
        """.trimIndent()

        val result = CitationVerifier.verify(draft, registry)

        assertTrue(result.passed, "Expected draft to pass but got offending tokens: ${result.offendingTokens}")
        assertTrue(result.verifiedIdentifierCount >= 3)
        assertTrue(result.verifiedDollarCount >= 3)
        assertTrue(result.offendingTokens.isEmpty())
    }

    @Test
    fun `rejects hallucinated bracketed IDs, bare DoD PIIDs, bare patent numbers, and unverified dollar figures`() {
        val landscape = sampleLandscape()
        val registry = VerifiedCitationRegistryBuilder.build(landscape, userPrompt = "Edge sensor fusion")

        val draft = """
            Vendor holds [SBIR:FA9999-24-C-8888], bare PIID W911NF-24-C-0999,
            unverified patent US12345678B2, and $9.9M in fabricated spend.
        """.trimIndent()

        val result = CitationVerifier.verify(draft, registry)

        assertFalse(result.passed)
        assertTrue(result.offendingTokens.any { it.contains("FA9999-24-C-8888") })
        assertTrue(result.offendingTokens.any { it.contains("W911NF-24-C-0999") })
        assertTrue(result.offendingTokens.any { it.contains("US12345678B2") })
        assertTrue(result.offendingTokens.any { it.contains("$9.9M") })
    }

    @Test
    fun `deterministic fallback renderer produces 6-section verified Markdown with degradation banner and N A labels`() {
        val landscape = sampleLandscape(includeDegradedVendor = true)
        val registry = VerifiedCitationRegistryBuilder.build(landscape, userPrompt = "Edge sensor fusion")

        val markdown = DeterministicFallbackRenderer.render(
            scope = scope,
            landscape = landscape,
            registry = registry,
            isGuardrailFallback = true,
        )

        assertTrue(markdown.contains("GUARDRAIL_FALLBACK"))
        assertTrue(markdown.contains("Data completeness notice"))
        assertTrue(markdown.contains("N/A (API Unavailable)"))
        assertTrue(markdown.contains("N/A (Unresolved)"))
        assertTrue(markdown.contains("## 2. Landscape Verdict"))
        assertTrue(markdown.contains("## 3. Ranked Vendor Comparison Table"))
        assertTrue(markdown.contains("## 4. Vendor Deep-Dive Profiles"))
        assertTrue(markdown.contains("## 6. Caveats, Methodology & Verified Citation Appendix"))

        // Fallback output MUST always pass citation verification
        val verification = CitationVerifier.verify(markdown, registry)
        assertTrue(verification.passed, "Fallback output failed verification: ${verification.offendingTokens}")
    }

    @Test
    fun `deterministic fallback handles zero-vendor white-space capability area`() {
        val landscape = LandscapeScorer.score(emptyList(), ScoringWeights.DEFAULT, today)
        val registry = VerifiedCitationRegistryBuilder.build(landscape, userPrompt = "Zero vendor topic")

        val markdown = DeterministicFallbackRenderer.render(
            scope = scope,
            landscape = landscape,
            registry = registry,
            isGuardrailFallback = false,
        )

        assertTrue(markdown.contains("BUILD"))
        assertTrue(markdown.contains("541715"))
        assertTrue(markdown.contains("AC12"))
        assertTrue(CitationVerifier.verify(markdown, registry).passed)
    }

    @Test
    fun `DossierAssembler produces schema v1 0 JSON and toggles inline JSON output`() {
        val landscape = sampleLandscape()
        val audit = CitationAudit(
            verificationStatus = VerificationStatus.VERIFIED,
            attempts = 1,
            verifiedIdentifierCount = 3,
            verifiedDollarCount = 2,
        )
        val assembled = DossierAssembler.assemble(
            scope = scope,
            landscape = landscape,
            citationAudit = audit,
            markdownNarrative = "# Verified Dossier",
            generatedAt = Instant.parse("2026-12-10T18:00:00Z"),
            includeInlineJson = false,
        )

        val decoded = Json.decodeFromString<Dossier>(assembled.dossierJson)
        assertEquals("1.0", decoded.schemaVersion)
        assertEquals("2026-12-10T18:00:00Z", decoded.generatedAt)
        assertEquals(landscape.landscapeVerdict, decoded.landscapeVerdict)
        assertFalse(assembled.chatOutput.contains("```json"))

        val withInline = DossierAssembler.assemble(
            scope = scope,
            landscape = landscape,
            citationAudit = audit,
            markdownNarrative = "# Verified Dossier",
            generatedAt = Instant.parse("2026-12-10T18:00:00Z"),
            includeInlineJson = true,
        )
        assertTrue(withInline.chatOutput.contains("```json"))
    }

    private fun sampleLandscape(includeDegradedVendor: Boolean = false) = LandscapeScorer.score(
        evidences = buildList {
            add(
                VendorEvidence(
                    vendorId = "duns:081315312",
                    canonicalName = "ATA Engineering, Inc.",
                    aliases = listOf("ata engineering"),
                    duns = "081315312",
                    uei = "UEIATA123456",
                    sbirSummary = SbirSummary(
                        totalSbirAwards = 2,
                        phase1Count = 1,
                        phase2Count = 1,
                        totalSbirDollars = 1_750_000.0,
                        latestPhase2EndDate = today.plusDays(120).toString(),
                    ),
                    ipSummary = IpSummary(
                        activeGrantedPatents = 1,
                        sourceStatus = SourceStatus.VERIFIED_MATCH,
                        matchConfidence = MatchConfidence.HIGH,
                    ),
                    spendSummary = SpendSummary(
                        sr3St3Obligations = 2_500_000.0,
                        postPhase2NonSbirDodObligations = 2_500_000.0,
                        activeDodIdv = false,
                        hasProductionTransition = true,
                        sourceStatus = SourceStatus.VERIFIED_MATCH,
                        matchConfidence = MatchConfidence.HIGH,
                    ),
                    citations = listOf(
                        VerifiedCitation(CitationSource.SBIR, "FA8649-24-C-0002", "Edge Sensor II", 1_500_000.0),
                        VerifiedCitation(CitationSource.USPTO, "11328000", "Edge Sensor Fusion"),
                        VerifiedCitation(CitationSource.USASPENDING, "FA864924C0055", "ATA Phase III", 2_500_000.0),
                    ),
                ),
            )
            if (includeDegradedVendor) {
                add(
                    VendorEvidence(
                        vendorId = "name:degraded labs",
                        canonicalName = "Degraded Labs LLC",
                        sbirSummary = SbirSummary(
                            totalSbirAwards = 4,
                            phase1Count = 2,
                            phase2Count = 2,
                            totalSbirDollars = 2_000_000.0,
                        ),
                        ipSummary = IpSummary(
                            sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                            matchConfidence = MatchConfidence.UNRESOLVED,
                        ),
                        spendSummary = SpendSummary(
                            sourceStatus = SourceStatus.AMBIGUOUS_UNRESOLVED,
                            matchConfidence = MatchConfidence.UNRESOLVED,
                        ),
                        citations = listOf(
                            VerifiedCitation(CitationSource.SBIR, "FA8649-23-P-0050", "Sensor Study", 250_000.0),
                        ),
                    ),
                )
            }
        },
        weights = ScoringWeights.DEFAULT,
        today = today,
    )
}
