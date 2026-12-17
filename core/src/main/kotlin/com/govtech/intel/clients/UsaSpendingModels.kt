/**
 * Data transfer objects and lookup port contract for querying federal contract
 * spending from the USASpending.gov v2 API.
 */
package com.govtech.intel.clients

import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VerifiedCitation
import kotlinx.serialization.Serializable

/** Spending summary and canonical Unique Entity Identifier (UEI) for a single vendor lookup. */
@Serializable
data class UsaSpendingLookupResult(
    val canonicalUei: String?,
    val spendSummary: SpendSummary,
    val citations: List<VerifiedCitation>,
) {
    companion object {
        /** Builds an empty result with the given [status] and [confidence]. */
        fun unavailable(
            status: SourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
            confidence: MatchConfidence = MatchConfidence.UNRESOLVED,
        ): UsaSpendingLookupResult = UsaSpendingLookupResult(
            canonicalUei = null,
            spendSummary = SpendSummary(sourceStatus = status, matchConfidence = confidence),
            citations = emptyList(),
        )
    }
}

/** Established defense contractor discovered via USASpending without prior SBIR awards in scope. */
@Serializable
data class NonSbirIncumbent(
    val vendorId: String,
    val canonicalName: String,
    val normalizedName: String,
    val uei: String?,
    val spendSummary: SpendSummary,
    val citations: List<VerifiedCitation>,
)

/** Port interface for retrieving vendor spending history and non-SBIR defense incumbents. */
interface UsaSpendingLookupPort {
    /** Looks up production contracts and active contract vehicles (IDVs) for a single vendor. */
    suspend fun lookupVendor(
        dunsClean: String?,
        normalizedName: String,
        dbaAlias: String?,
        knownSbirContracts: Set<String>,
    ): UsaSpendingLookupResult

    /** Finds top Department of Defense contractors matching [scope], excluding known SBIR vendors. */
    suspend fun searchNonSbirIncumbents(
        scope: ScopeSpec,
        excludeNormalizedNames: Set<String>,
        limit: Int = 5,
    ): List<NonSbirIncumbent>
}

internal data class AwardRow(
    val awardId: String,
    val recipientName: String,
    val uei: String?,
    val awardAmount: Double,
    val isDod: Boolean,
    val isIdv: Boolean,
    val generatedInternalId: String?,
)

internal data class ContractMetrics(
    val sr3St3Total: Double,
    val postPhase2NonSbirDod: Double,
    val citations: List<VerifiedCitation>,
)
