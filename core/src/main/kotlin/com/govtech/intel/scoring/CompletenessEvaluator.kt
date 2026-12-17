/**
 * Computes per-vendor and landscape-wide data completeness banners whenever
 * USPTO or USASpending lookups are unavailable or ambiguous.
 */
package com.govtech.intel.scoring

import com.govtech.intel.model.DataCompleteness
import com.govtech.intel.model.DataCompletenessSummary
import com.govtech.intel.model.DossierVendor
import com.govtech.intel.model.OverallDataStatus
import com.govtech.intel.model.SourceStatus

internal object CompletenessEvaluator {
    fun forVendor(uspto: SourceStatus, usaSpending: SourceStatus): DataCompleteness {
        val usptoOk = uspto == SourceStatus.VERIFIED_MATCH || uspto == SourceStatus.VERIFIED_ZERO
        val spendOk = usaSpending == SourceStatus.VERIFIED_MATCH || usaSpending == SourceStatus.VERIFIED_ZERO
        return when {
            usptoOk && spendOk -> DataCompleteness.COMPLETE
            usptoOk || spendOk -> DataCompleteness.PARTIAL
            else -> DataCompleteness.UNRESOLVED
        }
    }

    fun summarize(vendors: List<DossierVendor>): DataCompletenessSummary {
        val usptoAggregate = aggregate(vendors.map { it.ipSummary.sourceStatus })
        val spendAggregate = aggregate(vendors.map { it.spendSummary.sourceStatus })
        val affected = vendors.count { it.dataCompleteness != DataCompleteness.COMPLETE }

        if (affected == 0) {
            return DataCompletenessSummary(OverallDataStatus.COMPLETE, usptoAggregate, spendAggregate, 0, null)
        }

        val overall = if (usptoAggregate == SourceStatus.SOURCE_UNAVAILABLE || spendAggregate == SourceStatus.SOURCE_UNAVAILABLE) {
            OverallDataStatus.DEGRADED
        } else {
            OverallDataStatus.PARTIAL
        }
        val affectedSources = buildList {
            if (isDegraded(usptoAggregate)) add("USPTO ODP ($usptoAggregate)")
            if (isDegraded(spendAggregate)) add("USASpending v2 ($spendAggregate)")
        }.joinToString(", ")

        return DataCompletenessSummary(
            overallStatus = overall,
            usptoStatus = usptoAggregate,
            usaSpendingStatus = spendAggregate,
            affectedVendorCount = affected,
            bannerMessage = "Data completeness notice: $affected vendor(s) affected by $affectedSources. " +
                "Unresolved or unavailable sources contribute 0 penalty to Mill Risk Score and are never treated as zero patents or \$0 spend.",
        )
    }

    private fun aggregate(statuses: List<SourceStatus>): SourceStatus = when {
        statuses.any { it == SourceStatus.SOURCE_UNAVAILABLE } -> SourceStatus.SOURCE_UNAVAILABLE
        statuses.any { it == SourceStatus.AMBIGUOUS_UNRESOLVED } -> SourceStatus.AMBIGUOUS_UNRESOLVED
        statuses.any { it == SourceStatus.VERIFIED_MATCH } -> SourceStatus.VERIFIED_MATCH
        else -> SourceStatus.VERIFIED_ZERO
    }

    private fun isDegraded(status: SourceStatus): Boolean =
        status == SourceStatus.SOURCE_UNAVAILABLE || status == SourceStatus.AMBIGUOUS_UNRESOLVED
}
