/**
 * Evaluates the recency window of a company's latest SBIR/STTR Phase II award
 * to determine sole-source Phase III contract eligibility.
 */
package com.govtech.intel.scoring

import com.govtech.intel.model.Phase2Window
import java.time.LocalDate

/** Outcome of evaluating a vendor's Phase II timing window and 180-day expiry flag. */
data class Phase2WindowResult(
    val window: Phase2Window,
    val expiringSoon: Boolean,
)

/**
 * Classifies a vendor's latest Phase II award as ACTIVE, RECENT, HISTORICAL, or NONE
 * relative to a caller-supplied reference date.
 */
object Phase2WindowEvaluator {
    /** Evaluates the Phase II window using end date, award date (+24 mo), or award year (+2 yr) fallback. */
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
            return Phase2WindowResult(Phase2Window.ACTIVE, expiringSoon = !effectiveEndDate.isAfter(today.plusDays(180)))
        }
        if (!effectiveEndDate.isBefore(today.minusMonths(24))) {
            return Phase2WindowResult(Phase2Window.RECENT, expiringSoon = false)
        }
        return Phase2WindowResult(Phase2Window.HISTORICAL, expiringSoon = false)
    }
}
