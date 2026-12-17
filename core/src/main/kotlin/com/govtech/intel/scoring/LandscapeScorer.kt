/**
 * Orchestrates deterministic scoring, ranking, and overall verdict selection across
 * all candidate vendors in a capability-area landscape.
 */
package com.govtech.intel.scoring

import com.govtech.intel.model.ClassificationRationale
import com.govtech.intel.model.DataCompletenessSummary
import com.govtech.intel.model.DossierVendor
import com.govtech.intel.model.LandscapeVerdict
import com.govtech.intel.model.OverallDataStatus
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.VendorClassification
import com.govtech.intel.model.VendorEvidence
import java.time.LocalDate

/**
 * Entry point for scoring [VendorEvidence] lists into a ranked [ScoredLandscape]
 * and re-ranking when a human reviewer updates [ScoringWeights].
 */
object LandscapeScorer {
    /** Number of top-ranked vendors highlighted in deep-dive profiles and verdict calculation. */
    const val TOP_K = 10

    /** Scores and ranks [evidences] under normalized [weights] as of [today]. */
    fun score(
        evidences: List<VendorEvidence>,
        weights: ScoringWeights = ScoringWeights.DEFAULT,
        today: LocalDate = LocalDate.now(),
        hitlIterations: Int = 0,
    ): ScoredLandscape {
        val normalizedWeights = weights.normalized()
        if (evidences.isEmpty()) return emptyLandscape(normalizedWeights, hitlIterations)

        val ranked = rankAndTagTopK(evidences.map { scoreVendor(it, normalizedWeights, today) })
        val (verdict, rationale) = computeLandscapeVerdict(ranked)
        return ScoredLandscape(
            landscapeVerdict = verdict,
            verdictRationale = rationale,
            appliedWeights = normalizedWeights,
            hitlIterations = hitlIterations,
            dataCompletenessSummary = CompletenessEvaluator.summarize(ranked),
            vendors = ranked,
        )
    }

    /** Recomputes composite rank scores and ordering on an [existing] landscape using [newWeights]. */
    fun rerank(
        existing: ScoredLandscape,
        newWeights: ScoringWeights,
        hitlIterations: Int = existing.hitlIterations + 1,
    ): ScoredLandscape {
        val normalizedWeights = newWeights.normalized()
        if (existing.vendors.isEmpty()) {
            return existing.copy(appliedWeights = normalizedWeights, hitlIterations = hitlIterations)
        }

        val recomputed = existing.vendors.map { vendor ->
            vendor.copy(compositeRankScore = VendorClassifier.compositeRank(vendor.subScores, normalizedWeights))
        }
        val ranked = rankAndTagTopK(recomputed)
        val (verdict, rationale) = computeLandscapeVerdict(ranked)
        return existing.copy(
            landscapeVerdict = verdict,
            verdictRationale = rationale,
            appliedWeights = normalizedWeights,
            hitlIterations = hitlIterations,
            vendors = ranked,
        )
    }

    private fun scoreVendor(evidence: VendorEvidence, weights: ScoringWeights, today: LocalDate): DossierVendor {
        val phase2 = Phase2WindowEvaluator.evaluate(
            latestPhase2EndDate = evidence.sbirSummary.latestPhase2EndDate?.let(LocalDate::parse),
            latestPhase2AwardDate = evidence.sbirSummary.latestPhase2AwardDate?.let(LocalDate::parse),
            latestPhase2AwardYear = evidence.sbirSummary.latestPhase2AwardYear,
            isNonSbirIncumbent = evidence.isNonSbirIncumbent,
            today = today,
        )
        val millRisk = MillRiskScorer.score(evidence)
        val completeness = CompletenessEvaluator.forVendor(evidence.ipSummary.sourceStatus, evidence.spendSummary.sourceStatus)
        val subScores = VendorClassifier.computeSubScores(evidence, phase2, millRisk)
        val (classification, rationale) = VendorClassifier.classify(evidence, phase2.window, millRisk.score, completeness)

        return DossierVendor(
            rank = 0,
            inTopK = false,
            vendorId = evidence.vendorId,
            canonicalName = evidence.canonicalName,
            aliases = evidence.aliases,
            duns = evidence.duns,
            uei = evidence.uei,
            isNonSbirIncumbent = evidence.isNonSbirIncumbent,
            classification = classification,
            classificationRationale = rationale,
            compositeRankScore = VendorClassifier.compositeRank(subScores, weights),
            millRiskScore = millRisk.score,
            millRiskBand = millRisk.band,
            insufficientHistory = millRisk.insufficientHistory,
            subScores = subScores,
            phase2Window = phase2.window,
            expiringSoon = phase2.expiringSoon,
            sbirSummary = evidence.sbirSummary,
            ipSummary = evidence.ipSummary,
            spendSummary = VendorClassifier.enrichProductionTransition(evidence.spendSummary),
            dataCompleteness = completeness,
            citations = evidence.citations,
        )
    }

    private fun rankAndTagTopK(vendors: List<DossierVendor>): List<DossierVendor> =
        vendors
            .sortedWith(compareByDescending<DossierVendor> { it.compositeRankScore }.thenBy { it.vendorId })
            .mapIndexed { index, vendor -> vendor.copy(rank = index + 1, inTopK = index < TOP_K) }

    private fun computeLandscapeVerdict(ranked: List<DossierVendor>): Pair<LandscapeVerdict, String> {
        val topK = ranked.filter { it.inTopK }
        val buyCount = topK.count { it.classification == VendorClassification.BUY_INTEGRATE }
        if (buyCount >= 1) {
            return LandscapeVerdict.BUY_INTEGRATE to
                "$buyCount top-$TOP_K vendor(s) meet BUY / INTEGRATE thresholds (mature DoD production/IDV with verified IP or Phase III transition)."
        }
        val partnerCount = topK.count { it.classification == VendorClassification.PARTNER_TEAM }
        if (partnerCount >= 1) {
            return LandscapeVerdict.PARTNER_TEAM to
                "$partnerCount top-$TOP_K vendor(s) hold active granted patents with ACTIVE/RECENT Phase II sole-source teaming eligibility."
        }
        val millCount = topK.count { it.classificationRationale == ClassificationRationale.SBIR_MILL }
        return LandscapeVerdict.BUILD to
            "No top-$TOP_K vendor meets BUY / INTEGRATE or PARTNER / TEAM thresholds ($millCount flagged as SBIR_MILL)."
    }

    private fun emptyLandscape(weights: ScoringWeights, hitlIterations: Int): ScoredLandscape =
        ScoredLandscape(
            landscapeVerdict = LandscapeVerdict.BUILD,
            verdictRationale = "White-space capability area: 0 SBIR vendors and 0 non-SBIR incumbents matched the search scope.",
            appliedWeights = weights,
            hitlIterations = hitlIterations,
            dataCompletenessSummary = DataCompletenessSummary(
                overallStatus = OverallDataStatus.COMPLETE,
                usptoStatus = SourceStatus.VERIFIED_ZERO,
                usaSpendingStatus = SourceStatus.VERIFIED_ZERO,
                affectedVendorCount = 0,
                bannerMessage = null,
            ),
            vendors = emptyList(),
        )
}
