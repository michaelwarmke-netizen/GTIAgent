/**
 * Scoring, citation-guardrail, and final dossier output models serialized into
 * workflow session state and returned to callers.
 */
package com.govtech.intel.model

import kotlinx.serialization.Serializable

/**
 * Relative weights controlling how the four vendor sub-scores combine into a composite rank.
 * Weights are normalized to sum to 1.0 before ranking.
 */
@Serializable
data class ScoringWeights(
    val millRiskAvoidance: Double = 0.30,
    val ipStrength: Double = 0.25,
    val phase2Readiness: Double = 0.25,
    val productionMaturity: Double = 0.20,
) {
    /** Validates non-negativity and returns a copy whose components sum to 1.0. */
    fun normalized(): ScoringWeights {
        require(millRiskAvoidance >= 0.0 && ipStrength >= 0.0 && phase2Readiness >= 0.0 && productionMaturity >= 0.0) {
            "Scoring weights must be non-negative"
        }
        val total = millRiskAvoidance + ipStrength + phase2Readiness + productionMaturity
        require(total > 0.0) { "At least one scoring weight must be positive" }
        return ScoringWeights(
            millRiskAvoidance = millRiskAvoidance / total,
            ipStrength = ipStrength / total,
            phase2Readiness = phase2Readiness / total,
            productionMaturity = productionMaturity / total,
        )
    }

    companion object {
        /** Balanced default weights used before any human-in-the-loop adjustment. */
        val DEFAULT = ScoringWeights()
    }
}

/** Individual 0–100 component scores calculated deterministically for a vendor. */
@Serializable
data class VendorSubScores(
    val ipStrength: Int,
    val phase2Readiness: Int,
    val productionMaturity: Int,
    val millRiskAvoidance: Int,
)

/** Fully scored and ranked vendor profile included inside a [ScoredLandscape] and [Dossier]. */
@Serializable
data class DossierVendor(
    val rank: Int,
    val inTopK: Boolean,
    val vendorId: String,
    val canonicalName: String,
    val aliases: List<String>,
    val duns: String?,
    val uei: String?,
    val isNonSbirIncumbent: Boolean,
    val classification: VendorClassification,
    val classificationRationale: ClassificationRationale,
    val compositeRankScore: Double,
    val millRiskScore: Int?,
    val millRiskBand: MillRiskBand?,
    val insufficientHistory: Boolean,
    val subScores: VendorSubScores,
    val phase2Window: Phase2Window,
    val expiringSoon: Boolean,
    val sbirSummary: SbirSummary,
    val ipSummary: IpSummary,
    val spendSummary: SpendSummary,
    val dataCompleteness: DataCompleteness,
    val citations: List<VerifiedCitation>,
)

/** Landscape-wide summary of external data availability and any user-facing warning banner. */
@Serializable
data class DataCompletenessSummary(
    val overallStatus: OverallDataStatus,
    val usptoStatus: SourceStatus,
    val usaSpendingStatus: SourceStatus,
    val affectedVendorCount: Int,
    val bannerMessage: String? = null,
)

/** Deterministic output of scoring and ranking all discovered vendors for a capability area. */
@Serializable
data class ScoredLandscape(
    val landscapeVerdict: LandscapeVerdict,
    val verdictRationale: String,
    val appliedWeights: ScoringWeights,
    val hitlIterations: Int = 0,
    val dataCompletenessSummary: DataCompletenessSummary,
    val vendors: List<DossierVendor>,
)

/** Allow-list of verified identifiers and dollar figures permitted inside generated prose. */
@Serializable
data class VerifiedCitationRegistry(
    val sbirIds: Set<String> = emptySet(),
    val usptoNumbers: Set<String> = emptySet(),
    val usaSpendingAwardIds: Set<String> = emptySet(),
    val documentIds: Set<String> = emptySet(),
    val documentExtractedIds: Set<String> = emptySet(),
    val allowedDollarAmounts: Set<Double> = emptySet(),
    val userInputExemptions: Set<String> = emptySet(),
)

/** Audit trail recording how many synthesis attempts ran and any rejected unverified tokens. */
@Serializable
data class CitationAudit(
    val verificationStatus: VerificationStatus,
    val attempts: Int,
    val verifiedIdentifierCount: Int,
    val verifiedDollarCount: Int,
    val rejectedTokensByAttempt: List<List<String>> = emptyList(),
)

/** Synthesized Markdown deep-dive section for a single vendor. */
@Serializable
data class VendorNarrative(
    val vendorId: String,
    val citedProfileMarkdown: String,
)

/** Structured prose output produced by the synthesizer language model and checked by the guardrail. */
@Serializable
data class DossierSynthesisOutput(
    val executiveSummary: String,
    val verdictNarrative: String,
    val vendorDeepDives: List<VendorNarrative> = emptyList(),
    val caveatsMarkdown: String,
    val fullMarkdownNarrative: String,
) {
    /** Returns every narrative text field so citation verification checks the full projection. */
    fun allProseFields(): List<String> = buildList {
        add(executiveSummary)
        add(verdictNarrative)
        vendorDeepDives.forEach { add(it.citedProfileMarkdown) }
        add(caveatsMarkdown)
        add(fullMarkdownNarrative)
    }

    companion object {
        /** Wraps plain Markdown into a [DossierSynthesisOutput] when structured fields are absent. */
        fun fromPlainMarkdown(markdown: String): DossierSynthesisOutput = DossierSynthesisOutput(
            executiveSummary = "",
            verdictNarrative = "",
            vendorDeepDives = emptyList(),
            caveatsMarkdown = "",
            fullMarkdownNarrative = markdown,
        )
    }
}

/** Final persisted intelligence dossier combining deterministic scores, audit data, and narrative. */
@Serializable
data class Dossier(
    val schemaVersion: String = "1.0",
    val generatedAt: String,
    val capabilityArea: ScopeSpec,
    val landscapeVerdict: LandscapeVerdict,
    val verdictRationale: String,
    val appliedWeights: ScoringWeights,
    val hitlIterations: Int,
    val dataCompletenessSummary: DataCompletenessSummary,
    val vendors: List<DossierVendor>,
    val citationAudit: CitationAudit,
    val markdownNarrative: String,
    val synthesisProjection: DossierSynthesisOutput? = null,
)
