/**
 * Plain-English formatting helpers for rendering vendor metrics, currency amounts,
 * verdicts, and inline citation tags inside Markdown dossiers.
 */
package com.govtech.intel.dossier

import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.DossierVendor
import com.govtech.intel.model.LandscapeVerdict
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.VendorClassification
import java.util.Locale

internal object DossierFormatters {
    fun formatIpDisplay(v: DossierVendor): String = when (v.ipSummary.sourceStatus) {
        SourceStatus.SOURCE_UNAVAILABLE -> "N/A (API Unavailable)"
        SourceStatus.AMBIGUOUS_UNRESOLVED -> "N/A (Unresolved)"
        SourceStatus.VERIFIED_ZERO -> "0"
        SourceStatus.VERIFIED_MATCH ->
            "${v.ipSummary.activeGrantedPatents} active, ${v.ipSummary.expiredGrantedPatents} expired, ${v.ipSummary.pendingApplications} pending"
    }

    fun formatSpendDisplay(v: DossierVendor): String =
        formatStatusDollars(v.spendSummary.sourceStatus, v.spendSummary.postPhase2NonSbirDodObligations)

    fun formatSr3Display(v: DossierVendor): String =
        formatStatusDollars(v.spendSummary.sourceStatus, v.spendSummary.sr3St3Obligations)

    fun formatDollars(amount: Double): String = when {
        amount <= 0.0 -> "$0"
        amount >= 1_000_000_000.0 -> "$${"%.2f".format(Locale.US, amount / 1_000_000_000.0)}B"
        amount >= 1_000_000.0 -> "$${"%.2f".format(Locale.US, amount / 1_000_000.0)}M"
        amount >= 1_000.0 -> "$${"%.1f".format(Locale.US, amount / 1_000.0)}K"
        else -> "$${"%.0f".format(Locale.US, amount)}"
    }

    fun formatVerdict(v: LandscapeVerdict): String = when (v) {
        LandscapeVerdict.BUILD -> "BUILD"
        LandscapeVerdict.PARTNER_TEAM -> "PARTNER / TEAM"
        LandscapeVerdict.BUY_INTEGRATE -> "BUY / INTEGRATE"
    }

    fun formatClassification(c: VendorClassification): String = when (c) {
        VendorClassification.BUILD -> "BUILD"
        VendorClassification.PARTNER_TEAM -> "PARTNER / TEAM"
        VendorClassification.BUY_INTEGRATE -> "BUY / INTEGRATE"
    }

    fun formatTag(source: CitationSource, id: String): String = when (source) {
        CitationSource.SBIR -> "[SBIR:$id]"
        CitationSource.USPTO -> "[USPTO:$id]"
        CitationSource.USASPENDING -> "[USASpending:$id]"
        CitationSource.DOCUMENT -> "[DOC:$id]"
    }

    private fun formatStatusDollars(status: SourceStatus, amount: Double): String = when (status) {
        SourceStatus.SOURCE_UNAVAILABLE -> "N/A (API Unavailable)"
        SourceStatus.AMBIGUOUS_UNRESOLVED -> "N/A (Unresolved)"
        SourceStatus.VERIFIED_ZERO -> "$0"
        SourceStatus.VERIFIED_MATCH -> formatDollars(amount)
    }
}
