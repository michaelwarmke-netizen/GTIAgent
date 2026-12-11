package com.govtech.intel.scoring

import com.govtech.intel.model.ClassificationRationale
import com.govtech.intel.model.DataCompleteness
import com.govtech.intel.model.DataCompletenessSummary
import com.govtech.intel.model.DossierVendor
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.LandscapeVerdict
import com.govtech.intel.model.MillRiskBand
import com.govtech.intel.model.OverallDataStatus
import com.govtech.intel.model.Phase2Window
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorClassification
import com.govtech.intel.model.VendorEvidence
import com.govtech.intel.model.VendorSubScores
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class Phase2WindowResult(
    val window: Phase2Window,
    val expiringSoon: Boolean,
)

object Phase2WindowEvaluator {
    fun evaluate(
        latestPhase2EndDate: LocalDate?,
        latestPhase2AwardDate: LocalDate?,
        latestPhase2AwardYear: Int?,
        isNonSbirIncumbent: Boolean,
        today: LocalDate,
    ): Phase2WindowResult {
        if (isNonSbirIncumbent) return Phase2WindowResult(Phase2Window.NONE, expiringSoon = false)

        val effectiveEndDate = latestPhase2EndDate
            ?: latestPhase2AwardDate?.plusMonths(24)
            ?: latestPhase2AwardYear?.let { LocalDate.of(it + 2, 12, 31) }
            ?: return Phase2WindowResult(Phase2Window.HISTORICAL, expiringSoon = false)

        if (!effectiveEndDate.isBefore(today)) {
            val expiringSoon = !effectiveEndDate.isAfter(today.plusDays(180))
            return Phase2WindowResult(Phase2Window.ACTIVE, expiringSoon)
        }
        if (!effectiveEndDate.isBefore(today.minusMonths(24))) {
            return Phase2WindowResult(Phase2Window.RECENT, expiringSoon = false)
        }
        return Phase2WindowResult(Phase2Window.HISTORICAL, expiringSoon = false)
    }
}

data class MillRiskResult(
    val score: Int?,
    val band: MillRiskBand?,
    val insufficientHistory: Boolean,
)

object MillRiskScorer {
    fun score(evidence: VendorEvidence): MillRiskResult {
        if (evidence.isNonSbirIncumbent) {
            return MillRiskResult(score = null, band = null, insufficientHistory = false)
        }

        val sbir = evidence.sbirSummary
        val insufficientHistory = sbir.totalSbirAwards < 3 && sbir.phase2Count < 2
        val volumePts = nonTransitionVolumePoints(evidence)
        val recyclingPts = abstractRecyclingPoints(sbir.embeddedAwardCount, sbir.intraVendorMeanSim)
        val ipPts = ipAbsencePoints(evidence.ipSummary)

        val rawScore = (volumePts + recyclingPts + ipPts).roundToInt().coerceIn(0, 100)
        val finalScore = if (insufficientHistory) min(rawScore, 34) else rawScore
        return MillRiskResult(
            score = finalScore,
            band = toBand(finalScore),
            insufficientHistory = insufficientHistory,
        )
    }

    private fun nonTransitionVolumePoints(evidence: VendorEvidence): Double {
        if (isDegraded(evidence.spendSummary.sourceStatus)) return 0.0
        val sbir = evidence.sbirSummary
        val volumeFactor = ((sbir.totalSbirAwards - 2) / 8.0).coerceIn(0.0, 1.0)
        val transitionRelief = if (evidence.spendSummary.sr3St3Obligations >= sbir.totalSbirDollars && sbir.totalSbirDollars > 0.0) {
            1.0
        } else {
            (evidence.spendSummary.postPhase2NonSbirDodObligations / max(1.0, sbir.totalSbirDollars))
                .coerceIn(0.0, 1.0)
        }
        return 50.0 * volumeFactor * (1.0 - transitionRelief)
    }

    private fun abstractRecyclingPoints(embeddedCount: Int, meanSim: Double?): Double {
        if (embeddedCount < 2 || meanSim == null) return 0.0
        return 30.0 * ((meanSim - 0.75) / 0.20).coerceIn(0.0, 1.0)
    }

    private fun ipAbsencePoints(ip: IpSummary): Double {
        if (isDegraded(ip.sourceStatus)) return 0.0
        val granted = ip.activeGrantedPatents + ip.expiredGrantedPatents
        return when {
            granted == 0 -> 20.0
            granted <= 2 -> 8.0
            else -> 0.0
        }
    }

    private fun toBand(score: Int): MillRiskBand = when {
        score <= 34 -> MillRiskBand.LOW
        score <= 64 -> MillRiskBand.MODERATE
        else -> MillRiskBand.HIGH
    }

    private fun isDegraded(status: SourceStatus): Boolean =
        status == SourceStatus.AMBIGUOUS_UNRESOLVED || status == SourceStatus.SOURCE_UNAVAILABLE
}

object LandscapeScorer {
    const val TOP_K = 10

    fun score(
        evidences: List<VendorEvidence>,
        weights: ScoringWeights = ScoringWeights.DEFAULT,
        today: LocalDate = LocalDate.now(),
        hitlIterations: Int = 0,
    ): ScoredLandscape {
        val normalizedWeights = weights.normalized()
        if (evidences.isEmpty()) {
            return emptyLandscape(normalizedWeights, hitlIterations)
        }

        val unscoredOrder = evidences.map { scoreVendor(it, normalizedWeights, today) }
        val ranked = rankAndTagTopK(unscoredOrder)
        val (verdict, rationale) = computeLandscapeVerdict(ranked)
        val completenessSummary = summarizeCompleteness(ranked)

        return ScoredLandscape(
            landscapeVerdict = verdict,
            verdictRationale = rationale,
            appliedWeights = normalizedWeights,
            hitlIterations = hitlIterations,
            dataCompletenessSummary = completenessSummary,
            vendors = ranked,
        )
    }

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
            vendor.copy(compositeRankScore = compositeRank(vendor.subScores, normalizedWeights))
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

    private fun scoreVendor(
        evidence: VendorEvidence,
        weights: ScoringWeights,
        today: LocalDate,
    ): DossierVendor {
        val phase2 = Phase2WindowEvaluator.evaluate(
            latestPhase2EndDate = evidence.sbirSummary.latestPhase2EndDate?.let(LocalDate::parse),
            latestPhase2AwardDate = evidence.sbirSummary.latestPhase2AwardDate?.let(LocalDate::parse),
            latestPhase2AwardYear = evidence.sbirSummary.latestPhase2AwardYear,
            isNonSbirIncumbent = evidence.isNonSbirIncumbent,
            today = today,
        )
        val millRisk = MillRiskScorer.score(evidence)
        val completeness = computeDataCompleteness(evidence.ipSummary.sourceStatus, evidence.spendSummary.sourceStatus)
        val subScores = computeSubScores(evidence, phase2, millRisk)
        val (classification, rationale) = classifyVendor(evidence, phase2.window, millRisk.score, completeness)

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
            compositeRankScore = compositeRank(subScores, weights),
            millRiskScore = millRisk.score,
            millRiskBand = millRisk.band,
            insufficientHistory = millRisk.insufficientHistory,
            subScores = subScores,
            phase2Window = phase2.window,
            expiringSoon = phase2.expiringSoon,
            sbirSummary = evidence.sbirSummary,
            ipSummary = evidence.ipSummary,
            spendSummary = enrichProductionTransition(evidence.spendSummary),
            dataCompleteness = completeness,
            citations = evidence.citations,
        )
    }

    private fun computeSubScores(
        evidence: VendorEvidence,
        phase2: Phase2WindowResult,
        millRisk: MillRiskResult,
    ): VendorSubScores {
        val ip = evidence.ipSummary
        val weightedCredit = ip.activeGrantedPatents * 1.0 +
            ip.expiredGrantedPatents * 0.25 +
            min(1.0, ip.pendingApplications * 0.20)
        val ipStrength = min(100, (weightedCredit * 20.0).roundToInt())

        val phase2Readiness = when {
            phase2.window == Phase2Window.ACTIVE && phase2.expiringSoon -> 100
            phase2.window == Phase2Window.ACTIVE -> 85
            phase2.window == Phase2Window.RECENT -> 65
            phase2.window == Phase2Window.HISTORICAL -> 15
            else -> 0
        }

        val spend = evidence.spendSummary
        val spendPts = min(70, (70.0 * spend.postPhase2NonSbirDodObligations / 10_000_000.0).roundToInt())
        val idvPts = if (spend.activeDodIdv) 20 else 0
        val sr3Pts = if (spend.sr3St3Obligations > 0.0) 10 else 0
        val productionMaturity = min(100, spendPts + idvPts + sr3Pts)

        val millRiskAvoidance = if (evidence.isNonSbirIncumbent) 100 else 100 - (millRisk.score ?: 0)

        return VendorSubScores(
            ipStrength = ipStrength,
            phase2Readiness = phase2Readiness,
            productionMaturity = productionMaturity,
            millRiskAvoidance = millRiskAvoidance,
        )
    }

    private fun classifyVendor(
        evidence: VendorEvidence,
        phase2Window: Phase2Window,
        millRiskScore: Int?,
        completeness: DataCompleteness,
    ): Pair<VendorClassification, ClassificationRationale> {
        val spend = evidence.spendSummary
        val ip = evidence.ipSummary

        val hasMatureSpend = spend.postPhase2NonSbirDodObligations >= 5_000_000.0 || spend.activeDodIdv
        val hasVerifiedBacking = ip.activeGrantedPatents >= 1 || spend.sr3St3Obligations > 0.0
        if (hasMatureSpend && hasVerifiedBacking) {
            return VendorClassification.BUY_INTEGRATE to ClassificationRationale.MATURE_IDV_INCUMBENT
        }

        val phase2Eligible = phase2Window == Phase2Window.ACTIVE || phase2Window == Phase2Window.RECENT
        if (phase2Eligible && ip.activeGrantedPatents >= 1 && (millRiskScore ?: 0) < 65) {
            return VendorClassification.PARTNER_TEAM to ClassificationRationale.SOLE_SOURCE_IP_PARTNER
        }

        if ((millRiskScore ?: 0) >= 65) {
            return VendorClassification.BUILD to ClassificationRationale.SBIR_MILL
        }
        if (completeness != DataCompleteness.COMPLETE) {
            return VendorClassification.BUILD to ClassificationRationale.INCOMPLETE_DATA
        }
        return VendorClassification.BUILD to ClassificationRationale.EARLY_STAGE_UNPROVEN
    }

    private fun compositeRank(subScores: VendorSubScores, weights: ScoringWeights): Double {
        val raw = weights.millRiskAvoidance * subScores.millRiskAvoidance +
            weights.ipStrength * subScores.ipStrength +
            weights.phase2Readiness * subScores.phase2Readiness +
            weights.productionMaturity * subScores.productionMaturity
        return (raw * 100.0).roundToInt() / 100.0
    }

    private fun rankAndTagTopK(vendors: List<DossierVendor>): List<DossierVendor> =
        vendors
            .sortedWith(compareByDescending<DossierVendor> { it.compositeRankScore }.thenBy { it.vendorId })
            .mapIndexed { index, vendor ->
                vendor.copy(rank = index + 1, inTopK = index < TOP_K)
            }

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

    private fun computeDataCompleteness(uspto: SourceStatus, usaSpending: SourceStatus): DataCompleteness {
        val usptoOk = uspto == SourceStatus.VERIFIED_MATCH || uspto == SourceStatus.VERIFIED_ZERO
        val spendOk = usaSpending == SourceStatus.VERIFIED_MATCH || usaSpending == SourceStatus.VERIFIED_ZERO
        return when {
            usptoOk && spendOk -> DataCompleteness.COMPLETE
            usptoOk || spendOk -> DataCompleteness.PARTIAL
            else -> DataCompleteness.UNRESOLVED
        }
    }

    private fun summarizeCompleteness(vendors: List<DossierVendor>): DataCompletenessSummary {
        val usptoAggregate = aggregateSourceStatus(vendors.map { it.ipSummary.sourceStatus })
        val spendAggregate = aggregateSourceStatus(vendors.map { it.spendSummary.sourceStatus })
        val affected = vendors.count { it.dataCompleteness != DataCompleteness.COMPLETE }

        if (affected == 0) {
            return DataCompletenessSummary(
                overallStatus = OverallDataStatus.COMPLETE,
                usptoStatus = usptoAggregate,
                usaSpendingStatus = spendAggregate,
                affectedVendorCount = 0,
                bannerMessage = null,
            )
        }

        val overall = if (usptoAggregate == SourceStatus.SOURCE_UNAVAILABLE || spendAggregate == SourceStatus.SOURCE_UNAVAILABLE) {
            OverallDataStatus.DEGRADED
        } else {
            OverallDataStatus.PARTIAL
        }
        val affectedSources = buildList {
            if (usptoAggregate == SourceStatus.SOURCE_UNAVAILABLE || usptoAggregate == SourceStatus.AMBIGUOUS_UNRESOLVED) {
                add("USPTO ODP ($usptoAggregate)")
            }
            if (spendAggregate == SourceStatus.SOURCE_UNAVAILABLE || spendAggregate == SourceStatus.AMBIGUOUS_UNRESOLVED) {
                add("USASpending v2 ($spendAggregate)")
            }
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

    private fun aggregateSourceStatus(statuses: List<SourceStatus>): SourceStatus {
        if (statuses.any { it == SourceStatus.SOURCE_UNAVAILABLE }) return SourceStatus.SOURCE_UNAVAILABLE
        if (statuses.any { it == SourceStatus.AMBIGUOUS_UNRESOLVED }) return SourceStatus.AMBIGUOUS_UNRESOLVED
        if (statuses.any { it == SourceStatus.VERIFIED_MATCH }) return SourceStatus.VERIFIED_MATCH
        return SourceStatus.VERIFIED_ZERO
    }

    private fun enrichProductionTransition(spend: SpendSummary): SpendSummary =
        spend.copy(
            hasProductionTransition = spend.sr3St3Obligations > 0.0 || spend.postPhase2NonSbirDodObligations >= 1_000_000.0,
        )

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
