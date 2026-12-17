/**
 * Core domain enumerations describing landscape recommendations, vendor risk bands,
 * data-source confidence levels, and citation verification states.
 */
package com.govtech.intel.model

import kotlinx.serialization.Serializable

/** Overall build, partner, or buy recommendation for a target capability area. */
@Serializable
enum class LandscapeVerdict {
    BUILD,
    PARTNER_TEAM,
    BUY_INTEGRATE,
}

/** Per-vendor strategic recommendation based on spending, patents, and grant history. */
@Serializable
enum class VendorClassification {
    BUILD,
    PARTNER_TEAM,
    BUY_INTEGRATE,
}

/** Deterministic reason explaining why a vendor received its [VendorClassification]. */
@Serializable
enum class ClassificationRationale {
    MATURE_IDV_INCUMBENT,
    SOLE_SOURCE_IP_PARTNER,
    SBIR_MILL,
    INCOMPLETE_DATA,
    EARLY_STAGE_UNPROVEN,
}

/** Qualitative risk tier derived from a vendor's numeric SBIR Mill Risk Score (0–100). */
@Serializable
enum class MillRiskBand {
    LOW,
    MODERATE,
    HIGH,
}

/**
 * Recency of a company's latest SBIR/STTR Phase II award, indicating whether it still
 * supports sole-source Phase III production contract eligibility.
 */
@Serializable
enum class Phase2Window {
    ACTIVE,
    RECENT,
    HISTORICAL,
    NONE,
}

/** Confidence that an external API record refers to the same company as our local record. */
@Serializable
enum class MatchConfidence {
    HIGH,
    MEDIUM,
    UNRESOLVED,
}

/** Outcome of querying an external federal dataset (USPTO or USASpending) for a vendor. */
@Serializable
enum class SourceStatus {
    VERIFIED_MATCH,
    VERIFIED_ZERO,
    AMBIGUOUS_UNRESOLVED,
    SOURCE_UNAVAILABLE,
}

/** Whether both, one, or neither of the external enrichment sources succeeded for a vendor. */
@Serializable
enum class DataCompleteness {
    COMPLETE,
    PARTIAL,
    UNRESOLVED,
}

/** Roll-up completeness indicator across all vendors in a scored landscape. */
@Serializable
enum class OverallDataStatus {
    COMPLETE,
    PARTIAL,
    DEGRADED,
}

/** Authoritative federal dataset from which a [VerifiedCitation] originated. */
@Serializable
enum class CitationSource {
    SBIR,
    USPTO,
    USASPENDING,
    DOCUMENT,
}

/** Final outcome of checking a generated narrative against the verified citation registry. */
@Serializable
enum class VerificationStatus {
    VERIFIED,
    VERIFIED_AFTER_RETRY,
    FALLBACK_TEMPLATE,
}
