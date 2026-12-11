package com.govtech.intel.model

import kotlinx.serialization.Serializable

@Serializable
enum class LandscapeVerdict {
    BUILD,
    PARTNER_TEAM,
    BUY_INTEGRATE,
}

@Serializable
enum class VendorClassification {
    BUILD,
    PARTNER_TEAM,
    BUY_INTEGRATE,
}

@Serializable
enum class ClassificationRationale {
    MATURE_IDV_INCUMBENT,
    SOLE_SOURCE_IP_PARTNER,
    SBIR_MILL,
    INCOMPLETE_DATA,
    EARLY_STAGE_UNPROVEN,
}

@Serializable
enum class MillRiskBand {
    LOW,
    MODERATE,
    HIGH,
}

@Serializable
enum class Phase2Window {
    ACTIVE,
    RECENT,
    HISTORICAL,
    NONE,
}

@Serializable
enum class MatchConfidence {
    HIGH,
    MEDIUM,
    UNRESOLVED,
}

@Serializable
enum class SourceStatus {
    VERIFIED_MATCH,
    VERIFIED_ZERO,
    AMBIGUOUS_UNRESOLVED,
    SOURCE_UNAVAILABLE,
}

@Serializable
enum class DataCompleteness {
    COMPLETE,
    PARTIAL,
    UNRESOLVED,
}

@Serializable
enum class OverallDataStatus {
    COMPLETE,
    PARTIAL,
    DEGRADED,
}

@Serializable
enum class CitationSource {
    SBIR,
    USPTO,
    USASPENDING,
}

@Serializable
data class VerifiedCitation(
    val source: CitationSource,
    val identifier: String,
    val label: String = "",
    val amountUsd: Double? = null,
)

@Serializable
data class ScopeSpec(
    val capabilityAreaSummary: String,
    val semanticQuery: String,
    val keywords: List<String> = emptyList(),
    val dodBranches: List<String> = emptyList(),
    val naicsCodes: List<String> = emptyList(),
    val pscCodes: List<String> = emptyList(),
    val inScope: Boolean = true,
    val rejectionReason: String? = null,
)

@Serializable
data class SbirSummary(
    val totalSbirAwards: Int,
    val phase1Count: Int,
    val phase2Count: Int,
    val totalSbirDollars: Double,
    val latestPhase2EndDate: String? = null,
    val latestPhase2AwardDate: String? = null,
    val latestPhase2AwardYear: Int? = null,
    val embeddedAwardCount: Int = 0,
    val intraVendorMeanSim: Double? = null,
)

@Serializable
data class IpSummary(
    val activeGrantedPatents: Int = 0,
    val expiredGrantedPatents: Int = 0,
    val pendingApplications: Int = 0,
    val sourceStatus: SourceStatus = SourceStatus.VERIFIED_ZERO,
    val matchConfidence: MatchConfidence = MatchConfidence.HIGH,
)

@Serializable
data class SpendSummary(
    val sr3St3Obligations: Double = 0.0,
    val postPhase2NonSbirDodObligations: Double = 0.0,
    val activeDodIdv: Boolean = false,
    val hasProductionTransition: Boolean = false,
    val sourceStatus: SourceStatus = SourceStatus.VERIFIED_ZERO,
    val matchConfidence: MatchConfidence = MatchConfidence.HIGH,
)

@Serializable
data class VendorEvidence(
    val vendorId: String,
    val canonicalName: String,
    val aliases: List<String> = emptyList(),
    val duns: String? = null,
    val uei: String? = null,
    val isNonSbirIncumbent: Boolean = false,
    val sbirSummary: SbirSummary,
    val ipSummary: IpSummary,
    val spendSummary: SpendSummary,
    val citations: List<VerifiedCitation> = emptyList(),
)

@Serializable
data class ScoringWeights(
    val millRiskAvoidance: Double = 0.30,
    val ipStrength: Double = 0.25,
    val phase2Readiness: Double = 0.25,
    val productionMaturity: Double = 0.20,
) {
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
        val DEFAULT = ScoringWeights()
    }
}

@Serializable
data class VendorSubScores(
    val ipStrength: Int,
    val phase2Readiness: Int,
    val productionMaturity: Int,
    val millRiskAvoidance: Int,
)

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

@Serializable
data class DataCompletenessSummary(
    val overallStatus: OverallDataStatus,
    val usptoStatus: SourceStatus,
    val usaSpendingStatus: SourceStatus,
    val affectedVendorCount: Int,
    val bannerMessage: String? = null,
)

@Serializable
data class ScoredLandscape(
    val landscapeVerdict: LandscapeVerdict,
    val verdictRationale: String,
    val appliedWeights: ScoringWeights,
    val hitlIterations: Int = 0,
    val dataCompletenessSummary: DataCompletenessSummary,
    val vendors: List<DossierVendor>,
)

@Serializable
data class VerifiedCitationRegistry(
    val sbirIds: Set<String> = emptySet(),
    val usptoNumbers: Set<String> = emptySet(),
    val usaSpendingAwardIds: Set<String> = emptySet(),
    val allowedDollarAmounts: Set<Double> = emptySet(),
    val userInputExemptions: Set<String> = emptySet(),
)

@Serializable
enum class VerificationStatus {
    VERIFIED,
    VERIFIED_AFTER_RETRY,
    FALLBACK_TEMPLATE,
}

@Serializable
data class CitationAudit(
    val verificationStatus: VerificationStatus,
    val attempts: Int,
    val verifiedIdentifierCount: Int,
    val verifiedDollarCount: Int,
    val rejectedTokensByAttempt: List<List<String>> = emptyList(),
)

@Serializable
data class VendorNarrative(
    val vendorId: String,
    val citedProfileMarkdown: String,
)

@Serializable
data class DossierSynthesisOutput(
    val executiveSummary: String,
    val verdictNarrative: String,
    val vendorDeepDives: List<VendorNarrative> = emptyList(),
    val caveatsMarkdown: String,
    val fullMarkdownNarrative: String,
) {
    fun allProseFields(): List<String> = buildList {
        add(executiveSummary)
        add(verdictNarrative)
        vendorDeepDives.forEach { add(it.citedProfileMarkdown) }
        add(caveatsMarkdown)
        add(fullMarkdownNarrative)
    }

    companion object {
        fun fromPlainMarkdown(markdown: String): DossierSynthesisOutput = DossierSynthesisOutput(
            executiveSummary = "",
            verdictNarrative = "",
            vendorDeepDives = emptyList(),
            caveatsMarkdown = "",
            fullMarkdownNarrative = markdown,
        )
    }
}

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
