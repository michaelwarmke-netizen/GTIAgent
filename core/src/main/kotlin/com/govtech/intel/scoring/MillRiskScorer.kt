/**
 * Computes the deterministic SBIR Mill Risk Score (0–100), estimating whether a
 * company repeatedly wins research grants without transitioning to production or patents.
 */
package com.govtech.intel.scoring

import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.MillRiskBand
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.VendorEvidence
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Numeric Mill Risk Score (null for non-SBIR incumbents), qualitative band, and history flag. */
data class MillRiskResult(
    val score: Int?,
    val band: MillRiskBand?,
    val insufficientHistory: Boolean,
)

/**
 * Scores SBIR mill risk from non-transition award volume (0–50 pts), abstract similarity
 * (0–30 pts), and absence of granted patents (0–20 pts). Unavailable sources add 0 penalty.
 */
object MillRiskScorer {
    /** Computes the [MillRiskResult] for [evidence], capping sparse histories at 34 (LOW). */
    fun score(evidence: VendorEvidence): MillRiskResult {
        if (evidence.isNonSbirIncumbent) {
            return MillRiskResult(score = null, band = null, insufficientHistory = false)
        }

        val sbir = evidence.sbirSummary
        val insufficientHistory = sbir.totalSbirAwards < 3 && sbir.phase2Count < 2
        val rawScore = (
            nonTransitionVolumePoints(evidence) +
                abstractRecyclingPoints(sbir.embeddedAwardCount, sbir.intraVendorMeanSim) +
                ipAbsencePoints(evidence.ipSummary)
            ).roundToInt().coerceIn(0, 100)

        val finalScore = if (insufficientHistory) min(rawScore, 34) else rawScore
        return MillRiskResult(score = finalScore, band = toBand(finalScore), insufficientHistory = insufficientHistory)
    }

    private fun nonTransitionVolumePoints(evidence: VendorEvidence): Double {
        if (isDegraded(evidence.spendSummary.sourceStatus)) return 0.0
        val sbir = evidence.sbirSummary
        val volumeFactor = ((sbir.totalSbirAwards - 2) / 8.0).coerceIn(0.0, 1.0)
        val transitionRelief = if (evidence.spendSummary.sr3St3Obligations >= sbir.totalSbirDollars && sbir.totalSbirDollars > 0.0) {
            1.0
        } else {
            (evidence.spendSummary.postPhase2NonSbirDodObligations / max(1.0, sbir.totalSbirDollars)).coerceIn(0.0, 1.0)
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
