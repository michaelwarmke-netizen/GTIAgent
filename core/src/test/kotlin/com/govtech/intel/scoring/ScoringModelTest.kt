package com.govtech.intel.scoring

import com.govtech.intel.model.ClassificationRationale
import com.govtech.intel.model.DataCompleteness
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.LandscapeVerdict
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.MillRiskBand
import com.govtech.intel.model.Phase2Window
import com.govtech.intel.model.SbirSummary
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VendorClassification
import com.govtech.intel.model.VendorEvidence
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScoringModelTest {
    private val today = LocalDate.of(2026, 12, 10)

    @Test
    fun `evaluates Phase II window with expiringSoon flag and date fallbacks`() {
        val expiring = Phase2WindowEvaluator.evaluate(
            latestPhase2EndDate = today.plusDays(90),
            latestPhase2AwardDate = null,
            latestPhase2AwardYear = null,
            isNonSbirIncumbent = false,
            today = today,
        )
        assertEquals(Phase2Window.ACTIVE, expiring.window)
        assertTrue(expiring.expiringSoon)

        val activeNotExpiring = Phase2WindowEvaluator.evaluate(
            latestPhase2EndDate = today.plusDays(240),
            latestPhase2AwardDate = null,
            latestPhase2AwardYear = null,
            isNonSbirIncumbent = false,
            today = today,
        )
        assertEquals(Phase2Window.ACTIVE, activeNotExpiring.window)
        assertFalse(activeNotExpiring.expiringSoon)

        val recentViaAwardDateFallback = Phase2WindowEvaluator.evaluate(
            latestPhase2EndDate = null,
            latestPhase2AwardDate = today.minusMonths(30), // +24m => today - 6m (RECENT)
            latestPhase2AwardYear = null,
            isNonSbirIncumbent = false,
            today = today,
        )
        assertEquals(Phase2Window.RECENT, recentViaAwardDateFallback.window)
        assertFalse(recentViaAwardDateFallback.expiringSoon)

        val historicalViaYearFallback = Phase2WindowEvaluator.evaluate(
            latestPhase2EndDate = null,
            latestPhase2AwardDate = null,
            latestPhase2AwardYear = 2020, // 2022-12-31 < 2024-12-10
            isNonSbirIncumbent = false,
            today = today,
        )
        assertEquals(Phase2Window.HISTORICAL, historicalViaYearFallback.window)

        val incumbent = Phase2WindowEvaluator.evaluate(
            latestPhase2EndDate = null,
            latestPhase2AwardDate = null,
            latestPhase2AwardYear = null,
            isNonSbirIncumbent = true,
            today = today,
        )
        assertEquals(Phase2Window.NONE, incumbent.window)
    }

    @Test
    fun `computes high Mill Risk Score for prolific SBIR mill with recycled abstracts and zero patents`() {
        val evidence = vendorEvidence(
            vendorId = "duns:111222333",
            name = "Mill Corp",
            totalSbirAwards = 10,
            phase1Count = 6,
            phase2Count = 4,
            totalSbirDollars = 5_000_000.0,
            intraVendorMeanSim = 0.95,
            embeddedAwardCount = 8,
            activePatents = 0,
            expiredPatents = 0,
            postPhase2DodObligations = 0.0,
        )

        val scored = LandscapeScorer.score(listOf(evidence), ScoringWeights.DEFAULT, today)
        val vendor = scored.vendors.single()

        // 50 (volume=1.0, relief=0) + 30 (sim=0.95) + 20 (0 patents) = 100
        assertEquals(100, vendor.millRiskScore)
        assertEquals(MillRiskBand.HIGH, vendor.millRiskBand)
        assertFalse(vendor.insufficientHistory)
        assertEquals(VendorClassification.BUILD, vendor.classification)
        assertEquals(ClassificationRationale.SBIR_MILL, vendor.classificationRationale)
        assertEquals(LandscapeVerdict.BUILD, scored.landscapeVerdict)
    }

    @Test
    fun `caps Mill Risk Score at 34 for insufficient SBIR history`() {
        val evidence = vendorEvidence(
            vendorId = "duns:222333444",
            name = "Early Startup",
            totalSbirAwards = 2,
            phase1Count = 1,
            phase2Count = 1,
            totalSbirDollars = 1_000_000.0,
            intraVendorMeanSim = 0.95,
            embeddedAwardCount = 2,
            activePatents = 0,
            expiredPatents = 0,
            postPhase2DodObligations = 0.0,
        )

        val vendor = LandscapeScorer.score(listOf(evidence), ScoringWeights.DEFAULT, today).vendors.single()

        // Raw = 0 (volume) + 30 (sim) + 20 (no patents) = 50 -> capped at 34
        assertEquals(34, vendor.millRiskScore)
        assertEquals(MillRiskBand.LOW, vendor.millRiskBand)
        assertTrue(vendor.insufficientHistory)
        assertEquals(VendorClassification.BUILD, vendor.classification)
        assertEquals(ClassificationRationale.EARLY_STAGE_UNPROVEN, vendor.classificationRationale)
    }

    @Test
    fun `does not penalize Mill Risk Score when USPTO or USASpending is unresolved or unavailable`() {
        val evidence = vendorEvidence(
            vendorId = "duns:333444555",
            name = "Degraded Vendor",
            totalSbirAwards = 10,
            phase1Count = 5,
            phase2Count = 5,
            totalSbirDollars = 5_000_000.0,
            intraVendorMeanSim = 0.85, // 15 pts
            embeddedAwardCount = 5,
            usptoStatus = SourceStatus.SOURCE_UNAVAILABLE,
            usaSpendingStatus = SourceStatus.AMBIGUOUS_UNRESOLVED,
        )

        val vendor = LandscapeScorer.score(listOf(evidence), ScoringWeights.DEFAULT, today).vendors.single()

        // Only abstract recycling (15 pts) contributes; volume & IP penalties = 0
        assertEquals(15, vendor.millRiskScore)
        assertEquals(MillRiskBand.LOW, vendor.millRiskBand)
        assertEquals(DataCompleteness.UNRESOLVED, vendor.dataCompleteness)
        assertEquals(VendorClassification.BUILD, vendor.classification)
        assertEquals(ClassificationRationale.INCOMPLETE_DATA, vendor.classificationRationale)
    }

    @Test
    fun `classifies active Phase II vendor with active granted patent and low mill risk as PARTNER_TEAM`() {
        val evidence = vendorEvidence(
            vendorId = "duns:444555666",
            name = "DeepTech SmallBiz",
            totalSbirAwards = 4,
            phase1Count = 2,
            phase2Count = 2,
            totalSbirDollars = 2_000_000.0,
            intraVendorMeanSim = 0.72,
            embeddedAwardCount = 4,
            latestPhase2EndDate = today.plusDays(100),
            activePatents = 2,
            expiredPatents = 1,
            pendingPatents = 2,
            postPhase2DodObligations = 500_000.0,
        )

        val scored = LandscapeScorer.score(listOf(evidence), ScoringWeights.DEFAULT, today)
        val vendor = scored.vendors.single()

        assertEquals(VendorClassification.PARTNER_TEAM, vendor.classification)
        assertEquals(ClassificationRationale.SOLE_SOURCE_IP_PARTNER, vendor.classificationRationale)
        assertEquals(LandscapeVerdict.PARTNER_TEAM, scored.landscapeVerdict)
        // Weighted credit: 2*1.0 + 1*0.25 + min(1.0, 2*0.20) = 2.65 -> ipStrength = round(2.65 * 20) = 53
        assertEquals(53, vendor.subScores.ipStrength)
        assertEquals(100, vendor.subScores.phase2Readiness)
    }

    @Test
    fun `requires active patent for PARTNER_TEAM and does not count expired-only patents`() {
        val evidence = vendorEvidence(
            vendorId = "duns:555666777",
            name = "Expired IP Biz",
            totalSbirAwards = 3,
            phase1Count = 2,
            phase2Count = 1,
            latestPhase2EndDate = today.plusDays(60),
            activePatents = 0,
            expiredPatents = 2,
        )

        val vendor = LandscapeScorer.score(listOf(evidence), ScoringWeights.DEFAULT, today).vendors.single()

        assertEquals(VendorClassification.BUILD, vendor.classification)
        assertEquals(ClassificationRationale.EARLY_STAGE_UNPROVEN, vendor.classificationRationale)
    }

    @Test
    fun `classifies non-SBIR mature IDV incumbent as BUY_INTEGRATE with null Mill Risk Score`() {
        val incumbent = vendorEvidence(
            vendorId = "uei:INCUMBENT001",
            name = "Prime Defense Corp",
            isNonSbirIncumbent = true,
            totalSbirAwards = 0,
            phase1Count = 0,
            phase2Count = 0,
            totalSbirDollars = 0.0,
            activePatents = 4,
            postPhase2DodObligations = 12_000_000.0,
            activeDodIdv = true,
            sr3St3Obligations = 0.0,
        )

        val scored = LandscapeScorer.score(listOf(incumbent), ScoringWeights.DEFAULT, today)
        val vendor = scored.vendors.single()

        assertNull(vendor.millRiskScore)
        assertNull(vendor.millRiskBand)
        assertEquals(100, vendor.subScores.millRiskAvoidance)
        assertEquals(Phase2Window.NONE, vendor.phase2Window)
        assertEquals(VendorClassification.BUY_INTEGRATE, vendor.classification)
        assertEquals(ClassificationRationale.MATURE_IDV_INCUMBENT, vendor.classificationRationale)
        assertEquals(LandscapeVerdict.BUY_INTEGRATE, scored.landscapeVerdict)
        assertTrue(vendor.spendSummary.hasProductionTransition)
    }

    @Test
    fun `HITL weight adjustment re-sorts vendors without mutating Mill Risk Score or federal totals`() {
        val partner = vendorEvidence(
            vendorId = "duns:100000001",
            name = "Expiring Phase II Partner",
            totalSbirAwards = 3,
            phase1Count = 2,
            phase2Count = 1,
            totalSbirDollars = 1_500_000.0,
            latestPhase2EndDate = today.plusDays(45),
            activePatents = 1,
            postPhase2DodObligations = 0.0,
        )
        val incumbent = vendorEvidence(
            vendorId = "uei:INCUMBENT002",
            name = "Mature Production Vendor",
            isNonSbirIncumbent = true,
            totalSbirAwards = 0,
            phase1Count = 0,
            phase2Count = 0,
            totalSbirDollars = 0.0,
            activePatents = 5,
            postPhase2DodObligations = 15_000_000.0,
            activeDodIdv = true,
        )

        val prodHeavy = ScoringWeights(
            millRiskAvoidance = 0.05,
            ipStrength = 0.15,
            phase2Readiness = 0.0,
            productionMaturity = 0.80,
        )
        val phase2Heavy = ScoringWeights(
            millRiskAvoidance = 0.05,
            ipStrength = 0.05,
            phase2Readiness = 0.85,
            productionMaturity = 0.05,
        )

        val rankedProd = LandscapeScorer.score(listOf(partner, incumbent), prodHeavy, today)
        val rankedPhase2 = LandscapeScorer.rerank(rankedProd, phase2Heavy)

        assertEquals("uei:INCUMBENT002", rankedProd.vendors.first().vendorId)
        assertEquals("duns:100000001", rankedPhase2.vendors.first().vendorId)

        val partnerBefore = rankedProd.vendors.first { it.vendorId == "duns:100000001" }
        val partnerAfter = rankedPhase2.vendors.first { it.vendorId == "duns:100000001" }
        assertEquals(partnerBefore.millRiskScore, partnerAfter.millRiskScore)
        assertEquals(partnerBefore.sbirSummary.totalSbirDollars, partnerAfter.sbirSummary.totalSbirDollars)
        assertEquals(partnerBefore.classification, partnerAfter.classification)
    }

    @Test
    fun `zero-vendor white-space landscape returns BUILD verdict`() {
        val scored = LandscapeScorer.score(emptyList(), ScoringWeights.DEFAULT, today)

        assertEquals(LandscapeVerdict.BUILD, scored.landscapeVerdict)
        assertTrue(scored.vendors.isEmpty())
        assertTrue(scored.verdictRationale.contains("white-space", ignoreCase = true))
    }

    private fun vendorEvidence(
        vendorId: String,
        name: String,
        isNonSbirIncumbent: Boolean = false,
        totalSbirAwards: Int = 3,
        phase1Count: Int = 2,
        phase2Count: Int = 1,
        totalSbirDollars: Double = 1_500_000.0,
        latestPhase2EndDate: LocalDate? = null,
        intraVendorMeanSim: Double? = null,
        embeddedAwardCount: Int = 0,
        activePatents: Int = 0,
        expiredPatents: Int = 0,
        pendingPatents: Int = 0,
        usptoStatus: SourceStatus = SourceStatus.VERIFIED_MATCH,
        sr3St3Obligations: Double = 0.0,
        postPhase2DodObligations: Double = 0.0,
        activeDodIdv: Boolean = false,
        usaSpendingStatus: SourceStatus = SourceStatus.VERIFIED_MATCH,
    ): VendorEvidence = VendorEvidence(
        vendorId = vendorId,
        canonicalName = name,
        aliases = emptyList(),
        duns = vendorId.removePrefix("duns:").takeIf { vendorId.startsWith("duns:") },
        uei = vendorId.removePrefix("uei:").takeIf { vendorId.startsWith("uei:") },
        isNonSbirIncumbent = isNonSbirIncumbent,
        sbirSummary = SbirSummary(
            totalSbirAwards = totalSbirAwards,
            phase1Count = phase1Count,
            phase2Count = phase2Count,
            totalSbirDollars = totalSbirDollars,
            latestPhase2EndDate = latestPhase2EndDate?.toString(),
            latestPhase2AwardDate = null,
            latestPhase2AwardYear = null,
            embeddedAwardCount = embeddedAwardCount,
            intraVendorMeanSim = intraVendorMeanSim,
        ),
        ipSummary = IpSummary(
            activeGrantedPatents = activePatents,
            expiredGrantedPatents = expiredPatents,
            pendingApplications = pendingPatents,
            sourceStatus = usptoStatus,
            matchConfidence = if (usptoStatus == SourceStatus.AMBIGUOUS_UNRESOLVED) MatchConfidence.UNRESOLVED else MatchConfidence.HIGH,
        ),
        spendSummary = SpendSummary(
            sr3St3Obligations = sr3St3Obligations,
            postPhase2NonSbirDodObligations = postPhase2DodObligations,
            activeDodIdv = activeDodIdv,
            hasProductionTransition = sr3St3Obligations > 0.0 || postPhase2DodObligations >= 1_000_000.0,
            sourceStatus = usaSpendingStatus,
            matchConfidence = if (usaSpendingStatus == SourceStatus.AMBIGUOUS_UNRESOLVED) MatchConfidence.UNRESOLVED else MatchConfidence.HIGH,
        ),
        citations = emptyList(),
    )
}
