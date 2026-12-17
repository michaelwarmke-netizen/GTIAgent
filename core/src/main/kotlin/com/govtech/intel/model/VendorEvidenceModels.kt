/**
 * Input and intermediate data models representing the parsed user request scope
 * and per-vendor evidence joined from SBIR, USPTO, and USASpending datasets.
 */
package com.govtech.intel.model

import kotlinx.serialization.Serializable

/** Single verifiable reference (contract, grant, or patent) supporting a dossier claim. */
@Serializable
data class VerifiedCitation(
    val source: CitationSource,
    val identifier: String,
    val label: String = "",
    val amountUsd: Double? = null,
)

/**
 * Structured representation of the user's capability-area query produced by the intake step,
 * including industry codes (NAICS/PSC) and whether the request is within scope.
 */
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

/**
 * Aggregated history of a company's Small Business Innovation Research (SBIR)
 * and Small Business Technology Transfer (STTR) federal R&D awards.
 */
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

/** Summary of a company's U.S. patent portfolio retrieved from the USPTO Open Data Portal. */
@Serializable
data class IpSummary(
    val activeGrantedPatents: Int = 0,
    val expiredGrantedPatents: Int = 0,
    val pendingApplications: Int = 0,
    val sourceStatus: SourceStatus = SourceStatus.VERIFIED_ZERO,
    val matchConfidence: MatchConfidence = MatchConfidence.HIGH,
)

/**
 * Summary of a company's federal production-contract spending from USASpending.gov,
 * including Phase III (SR3/ST3) obligations and active DoD contract vehicles (IDVs).
 */
@Serializable
data class SpendSummary(
    val sr3St3Obligations: Double = 0.0,
    val postPhase2NonSbirDodObligations: Double = 0.0,
    val activeDodIdv: Boolean = false,
    val hasProductionTransition: Boolean = false,
    val sourceStatus: SourceStatus = SourceStatus.VERIFIED_ZERO,
    val matchConfidence: MatchConfidence = MatchConfidence.HIGH,
)

/** Combined evidence record for a single candidate vendor prior to deterministic scoring. */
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
