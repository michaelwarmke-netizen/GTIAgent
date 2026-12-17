/**
 * Deterministic vendor sub-score computation, composite ranking formula, and
 * BUILD / PARTNER / BUY classification thresholds.
 */
package com.govtech.intel.scoring

import com.govtech.intel.model.ClassificationRationale
import com.govtech.intel.model.DataCompleteness
import com.govtech.intel.model.Phase2Window
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorClassification
import com.govtech.intel.model.VendorEvidence
import com.govtech.intel.model.VendorSubScores
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure policy rules for turning vendor evidence into 0–100 sub-scores and a strategic recommendation.
 */
internal object VendorClassifier {
    fun computeSubScores(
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

        return VendorSubScores(ipStrength, phase2Readiness, productionMaturity, millRiskAvoidance)
    }

    fun classify(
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

        if ((millRiskScore ?: 0) >= 65) return VendorClassification.BUILD to ClassificationRationale.SBIR_MILL
        if (completeness != DataCompleteness.COMPLETE) return VendorClassification.BUILD to ClassificationRationale.INCOMPLETE_DATA
        return VendorClassification.BUILD to ClassificationRationale.EARLY_STAGE_UNPROVEN
    }

    fun compositeRank(subScores: VendorSubScores, weights: ScoringWeights): Double {
        val raw = weights.millRiskAvoidance * subScores.millRiskAvoidance +
            weights.ipStrength * subScores.ipStrength +
            weights.phase2Readiness * subScores.phase2Readiness +
            weights.productionMaturity * subScores.productionMaturity
        return (raw * 100.0).roundToInt() / 100.0
    }

    fun enrichProductionTransition(spend: SpendSummary): SpendSummary =
        spend.copy(
            hasProductionTransition = spend.sr3St3Obligations > 0.0 || spend.postPhase2NonSbirDodObligations >= 1_000_000.0,
        )
}
