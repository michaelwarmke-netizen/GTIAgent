package com.govtech.intel.dossier

import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.DataCompleteness
import com.govtech.intel.model.DossierVendor
import com.govtech.intel.model.LandscapeVerdict
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.VendorClassification
import com.govtech.intel.model.VerifiedCitationRegistry
import java.util.Locale

object DeterministicFallbackRenderer {

    fun render(
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
        isGuardrailFallback: Boolean = false,
    ): String {
        val sb = StringBuilder()
        appendHeaderAndBanner(sb, scope, landscape, isGuardrailFallback)
        appendLandscapeVerdict(sb, landscape)

        if (landscape.vendors.isEmpty()) {
            appendWhiteSpaceSummary(sb, scope)
            appendMethodologyAndCitations(sb, landscape, registry)
            return sb.toString().trimEnd()
        }

        val topK = landscape.vendors.filter { it.inTopK }
        val additional = landscape.vendors.filter { !it.inTopK }

        appendComparisonTable(sb, topK)
        appendDeepDiveProfiles(sb, topK)
        if (additional.isNotEmpty()) {
            appendAdditionalVendors(sb, additional)
        }
        appendMethodologyAndCitations(sb, landscape, registry)
        return sb.toString().trimEnd()
    }

    private fun appendHeaderAndBanner(
        sb: StringBuilder,
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        isGuardrailFallback: Boolean,
    ) {
        sb.appendLine("# GovTech Market-Gap & Build/Buy/Partner Dossier")
        sb.appendLine()
        sb.appendLine("**Capability Area:** ${scope.capabilityAreaSummary}")
        sb.appendLine()
        if (isGuardrailFallback) {
            sb.appendLine("> **GUARDRAIL_FALLBACK:** Rendered deterministically from verified tool outputs after citation guardrail retries were exhausted.")
            sb.appendLine()
        }
        val needsBanner = landscape.dataCompletenessSummary.bannerMessage != null ||
            landscape.vendors.filter { it.inTopK }.any { it.dataCompleteness != DataCompleteness.COMPLETE }
        if (needsBanner) {
            sb.appendLine("> **Data Completeness & Degradation Banner:** ${landscape.dataCompletenessSummary.bannerMessage}")
            sb.appendLine()
        }
    }

    private fun appendLandscapeVerdict(sb: StringBuilder, landscape: ScoredLandscape) {
        val w = landscape.appliedWeights
        sb.appendLine("## 2. Landscape Verdict")
        sb.appendLine()
        sb.appendLine("**Verdict:** ${formatVerdict(landscape.landscapeVerdict)}")
        sb.appendLine()
        sb.appendLine("**Trigger Rationale:** ${landscape.verdictRationale}")
        sb.appendLine()
        sb.appendLine(
            "**Applied HITL Weights:** Mill Risk Avoidance ${"%.2f".format(Locale.US, w.millRiskAvoidance)} | " +
                "IP Strength ${"%.2f".format(Locale.US, w.ipStrength)} | " +
                "Phase II Readiness ${"%.2f".format(Locale.US, w.phase2Readiness)} | " +
                "Production Maturity ${"%.2f".format(Locale.US, w.productionMaturity)}",
        )
        sb.appendLine()
    }

    private fun appendWhiteSpaceSummary(sb: StringBuilder, scope: ScopeSpec) {
        sb.appendLine("## 3. White-Space Search Scope")
        sb.appendLine()
        sb.appendLine("No SBIR vendors or non-SBIR DoD incumbents matched the target Capability Area.")
        sb.appendLine("- **Semantic Query:** ${scope.semanticQuery}")
        if (scope.keywords.isNotEmpty()) sb.appendLine("- **Keywords:** ${scope.keywords.joinToString(", ")}")
        if (scope.naicsCodes.isNotEmpty()) sb.appendLine("- **NAICS Codes:** ${scope.naicsCodes.joinToString(", ")}")
        if (scope.pscCodes.isNotEmpty()) sb.appendLine("- **PSC Codes:** ${scope.pscCodes.joinToString(", ")}")
        sb.appendLine()
    }

    private fun appendComparisonTable(sb: StringBuilder, topK: List<DossierVendor>) {
        sb.appendLine("## 3. Ranked Vendor Comparison Table")
        sb.appendLine()
        sb.appendLine("| Rank | Vendor | Classification | Rationale | Composite | Mill Risk | Phase II Window | Active Patents | Non-SBIR DoD Spend |")
        sb.appendLine("|---:|---|---|---|---:|---|---|---|---:|")
        for (v in topK) {
            val millDisplay = v.millRiskScore?.let { "$it (${v.millRiskBand})" } ?: "N/A — Non-SBIR"
            val p2Display = if (v.expiringSoon) "${v.phase2Window} (EXPIRING_SOON)" else v.phase2Window.name
            val ipDisplay = formatIpDisplay(v)
            val spendDisplay = formatSpendDisplay(v)
            sb.appendLine(
                "| ${v.rank} | ${v.canonicalName} | ${formatClassification(v.classification)} | ${v.classificationRationale} | " +
                    "${"%.1f".format(Locale.US, v.compositeRankScore)} | $millDisplay | $p2Display | $ipDisplay | $spendDisplay |",
            )
        }
        sb.appendLine()
    }

    private fun appendDeepDiveProfiles(sb: StringBuilder, topK: List<DossierVendor>) {
        sb.appendLine("## 4. Vendor Deep-Dive Profiles")
        sb.appendLine()
        for (v in topK) {
            sb.appendLine("### ${v.rank}. ${v.canonicalName} — ${formatClassification(v.classification)} (${v.classificationRationale})")
            sb.appendLine("- **SBIR History:** ${v.sbirSummary.totalSbirAwards} awards (Phase I: ${v.sbirSummary.phase1Count}, Phase II: ${v.sbirSummary.phase2Count}), total ${formatDollars(v.sbirSummary.totalSbirDollars)}.")
            sb.appendLine("- **USPTO IP (${v.ipSummary.sourceStatus} / ${v.ipSummary.matchConfidence}):** ${formatIpDisplay(v)}.")
            sb.appendLine("- **USASpending (${v.spendSummary.sourceStatus} / ${v.spendSummary.matchConfidence}):** Post-Phase-II DoD ${formatSpendDisplay(v)}; Explicit SR3/ST3 ${formatSr3Display(v)}; Active DoD IDV: ${v.spendSummary.activeDodIdv}.")
            if (v.citations.isNotEmpty()) {
                val tags = v.citations.take(6).joinToString(", ") { formatTag(it.source, it.identifier) }
                sb.appendLine("- **Verified Citations:** $tags")
            }
            sb.appendLine()
        }
    }

    private fun appendAdditionalVendors(sb: StringBuilder, additional: List<DossierVendor>) {
        sb.appendLine("## 5. Additional Screened Vendors")
        sb.appendLine()
        sb.appendLine("| Rank | Vendor | Classification | Composite | Mill Risk |")
        sb.appendLine("|---:|---|---|---:|---|")
        for (v in additional) {
            val millDisplay = v.millRiskScore?.let { "$it" } ?: "N/A — Non-SBIR"
            sb.appendLine("| ${v.rank} | ${v.canonicalName} | ${formatClassification(v.classification)} | ${"%.1f".format(Locale.US, v.compositeRankScore)} | $millDisplay |")
        }
        sb.appendLine()
    }

    private fun appendMethodologyAndCitations(
        sb: StringBuilder,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
    ) {
        sb.appendLine("## 6. Caveats, Methodology & Verified Citation Appendix")
        sb.appendLine()
        sb.appendLine("- All Mill Risk Scores, obligation sums, Phase II windows, and Vendor Classifications are computed deterministically.")
        sb.appendLine("- Production Transition requires explicit SR3/ST3 Phase III awards or at least \$1M in post-Phase-II non-SBIR DoD obligations.")
        sb.appendLine("- BUY / INTEGRATE requires at least \$5M in post-Phase-II DoD spend or an active DoD IDV, backed by active granted IP or SR3/ST3.")
        sb.appendLine()
        if (registry.sbirIds.isNotEmpty()) {
            sb.appendLine("**SBIR Citations:** ${registry.sbirIds.sorted().joinToString(", ") { "[SBIR:$it]" }}")
        }
        if (registry.usptoNumbers.isNotEmpty()) {
            sb.appendLine("**USPTO Citations:** ${registry.usptoNumbers.sorted().joinToString(", ") { "[USPTO:$it]" }}")
        }
        if (registry.usaSpendingAwardIds.isNotEmpty()) {
            sb.appendLine("**USASpending Citations:** ${registry.usaSpendingAwardIds.sorted().joinToString(", ") { "[USASpending:$it]" }}")
        }
    }

    private fun formatIpDisplay(v: DossierVendor): String = when (v.ipSummary.sourceStatus) {
        SourceStatus.SOURCE_UNAVAILABLE -> "N/A (API Unavailable)"
        SourceStatus.AMBIGUOUS_UNRESOLVED -> "N/A (Unresolved)"
        SourceStatus.VERIFIED_ZERO -> "0"
        SourceStatus.VERIFIED_MATCH -> "${v.ipSummary.activeGrantedPatents} active, ${v.ipSummary.expiredGrantedPatents} expired, ${v.ipSummary.pendingApplications} pending"
    }

    private fun formatSpendDisplay(v: DossierVendor): String = when (v.spendSummary.sourceStatus) {
        SourceStatus.SOURCE_UNAVAILABLE -> "N/A (API Unavailable)"
        SourceStatus.AMBIGUOUS_UNRESOLVED -> "N/A (Unresolved)"
        SourceStatus.VERIFIED_ZERO -> "$0"
        SourceStatus.VERIFIED_MATCH -> formatDollars(v.spendSummary.postPhase2NonSbirDodObligations)
    }

    private fun formatSr3Display(v: DossierVendor): String = when (v.spendSummary.sourceStatus) {
        SourceStatus.SOURCE_UNAVAILABLE -> "N/A (API Unavailable)"
        SourceStatus.AMBIGUOUS_UNRESOLVED -> "N/A (Unresolved)"
        SourceStatus.VERIFIED_ZERO -> "$0"
        SourceStatus.VERIFIED_MATCH -> formatDollars(v.spendSummary.sr3St3Obligations)
    }

    private fun formatDollars(amount: Double): String = when {
        amount <= 0.0 -> "$0"
        amount >= 1_000_000_000.0 -> "$${"%.2f".format(Locale.US, amount / 1_000_000_000.0)}B"
        amount >= 1_000_000.0 -> "$${"%.2f".format(Locale.US, amount / 1_000_000.0)}M"
        amount >= 1_000.0 -> "$${"%.1f".format(Locale.US, amount / 1_000.0)}K"
        else -> "$${"%.0f".format(Locale.US, amount)}"
    }

    private fun formatVerdict(v: LandscapeVerdict): String = when (v) {
        LandscapeVerdict.BUILD -> "BUILD"
        LandscapeVerdict.PARTNER_TEAM -> "PARTNER / TEAM"
        LandscapeVerdict.BUY_INTEGRATE -> "BUY / INTEGRATE"
    }

    private fun formatClassification(c: VendorClassification): String = when (c) {
        VendorClassification.BUILD -> "BUILD"
        VendorClassification.PARTNER_TEAM -> "PARTNER / TEAM"
        VendorClassification.BUY_INTEGRATE -> "BUY / INTEGRATE"
    }

    private fun formatTag(source: CitationSource, id: String): String = when (source) {
        CitationSource.SBIR -> "[SBIR:$id]"
        CitationSource.USPTO -> "[USPTO:$id]"
        CitationSource.USASPENDING -> "[USASpending:$id]"
    }
}
