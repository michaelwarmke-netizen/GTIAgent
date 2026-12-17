/**
 * Read-side contract and match model for searching the local SBIR/STTR vendor database.
 */
package com.govtech.intel.storage

import com.govtech.intel.model.SbirSummary
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.VerifiedCitation
import kotlinx.serialization.Serializable

/** Aggregated vendor record returned by hybrid semantic and keyword SBIR search. */
@Serializable
data class SbirVendorMatch(
    val vendorKey: String,
    val canonicalName: String,
    val dunsClean: String?,
    val aliases: List<String>,
    val totalSbirAwards: Int,
    val phase1Count: Int,
    val phase2Count: Int,
    val totalSbirDollars: Double,
    val latestPhase2EndDate: String? = null,
    val latestPhase2AwardDate: String? = null,
    val latestPhase2AwardYear: Int? = null,
    val embeddedAwardCount: Int = 0,
    val intraVendorMeanSim: Double? = null,
    val relevanceScore: Double,
    val citations: List<VerifiedCitation>,
) {
    /** Projects this search hit into the [SbirSummary] used by scoring and dossier models. */
    fun toSbirSummary(): SbirSummary = SbirSummary(
        totalSbirAwards = totalSbirAwards,
        phase1Count = phase1Count,
        phase2Count = phase2Count,
        totalSbirDollars = totalSbirDollars,
        latestPhase2EndDate = latestPhase2EndDate,
        latestPhase2AwardDate = latestPhase2AwardDate,
        latestPhase2AwardYear = latestPhase2AwardYear,
        embeddedAwardCount = embeddedAwardCount,
        intraVendorMeanSim = intraVendorMeanSim,
    )
}

/** Port interface for retrieving candidate SBIR/STTR vendors matching a capability scope. */
fun interface SbirSearchPort {
    /** Returns up to [limit] vendors ranked by combined semantic and keyword relevance. */
    fun searchVendors(scope: ScopeSpec, queryEmbedding: FloatArray?, limit: Int): List<SbirVendorMatch>
}
