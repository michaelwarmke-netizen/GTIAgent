/**
 * HTTP client for querying USASpending.gov v2 to measure production-contract
 * transition, active DoD contract vehicles (IDVs), and non-SBIR incumbents.
 */
package com.govtech.intel.clients

import com.govtech.intel.cache.ApiCachePort
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VerifiedCitation
import com.govtech.intel.resolution.CompanyNameNormalizer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Duration

/**
 * Queries USASpending.gov v2 with bounded concurrency and 7-day response caching.
 */
class UsaSpendingClient(
    transport: HttpTransport,
    cache: ApiCachePort? = null,
    noCache: Boolean = false,
    baseUrl: String = "https://api.usaspending.gov/api/v2",
    maxConcurrency: Int = 4,
) : UsaSpendingLookupPort {
    private val http = CachedHttpClient(
        source = "USASPENDING",
        baseUrl = baseUrl,
        transport = transport,
        cache = cache,
        noCache = noCache,
        cacheTtl = Duration.ofDays(7),
        maxConcurrency = maxConcurrency,
    )

    override suspend fun lookupVendor(
        dunsClean: String?,
        normalizedName: String,
        dbaAlias: String?,
        knownSbirContracts: Set<String>,
    ): UsaSpendingLookupResult = coroutineScope {
        val searchTerm = dunsClean ?: normalizedName
        val usedDuns = dunsClean != null

        val contractsDeferred = async { queryAwards(listOf(searchTerm), CONTRACT_CODES) }
        val idvsDeferred = async { queryAwards(listOf(searchTerm), IDV_CODES) }
        val contractRows = contractsDeferred.await() ?: return@coroutineScope UsaSpendingLookupResult.unavailable()
        val idvRows = idvsDeferred.await() ?: return@coroutineScope UsaSpendingLookupResult.unavailable()

        val allRows = contractRows + idvRows
        val confidence = if (usedDuns) MatchConfidence.HIGH else MatchConfidence.MEDIUM
        if (allRows.isEmpty()) {
            return@coroutineScope UsaSpendingLookupResult.unavailable(SourceStatus.VERIFIED_ZERO, confidence)
        }

        val distinctUeis = allRows.mapNotNull { it.uei }.distinct()
        if (!usedDuns && distinctUeis.size > 1) {
            return@coroutineScope UsaSpendingLookupResult.unavailable(SourceStatus.AMBIGUOUS_UNRESOLVED)
        }

        val metrics = evaluateContracts(contractRows, knownSbirContracts)
        val idvCitations = idvRows.map { idv ->
            VerifiedCitation(CitationSource.USASPENDING, idv.awardId, "${idv.recipientName} (IDV)", idv.awardAmount)
        }
        val hasTransition = metrics.sr3St3Total > 0.0 || metrics.postPhase2NonSbirDod >= 1_000_000.0
        UsaSpendingLookupResult(
            canonicalUei = distinctUeis.firstOrNull(),
            spendSummary = SpendSummary(
                sr3St3Obligations = metrics.sr3St3Total,
                postPhase2NonSbirDodObligations = metrics.postPhase2NonSbirDod,
                activeDodIdv = hasActiveDodIdv(idvRows),
                hasProductionTransition = hasTransition,
                sourceStatus = SourceStatus.VERIFIED_MATCH,
                matchConfidence = confidence,
            ),
            citations = (metrics.citations + idvCitations).distinctBy { it.identifier },
        )
    }

    override suspend fun searchNonSbirIncumbents(
        scope: ScopeSpec,
        excludeNormalizedNames: Set<String>,
        limit: Int,
    ): List<NonSbirIncumbent> = coroutineScope {
        val contractsDeferred = async { queryLandscape(scope, CONTRACT_CODES) }
        val idvsDeferred = async { queryLandscape(scope, IDV_CODES) }
        val contractRows = contractsDeferred.await() ?: return@coroutineScope emptyList()
        val idvRows = idvsDeferred.await() ?: return@coroutineScope emptyList()

        (contractRows + idvRows)
            .filter { it.recipientName.isNotBlank() }
            .groupBy { CompanyNameNormalizer.normalize(it.recipientName).legalName }
            .filterKeys { it.isNotBlank() && it !in excludeNormalizedNames }
            .entries
            .map { (normName, rows) -> toIncumbent(normName, rows) }
            .sortedByDescending { it.spendSummary.postPhase2NonSbirDodObligations }
            .take(limit)
    }

    // Results are already sorted descending by award amount, so inspecting the top
    // non-SBIR rows captures production transition signals without N+1 detail fan-out.
    private suspend fun evaluateContracts(
        contractRows: List<AwardRow>,
        knownSbirContracts: Set<String>,
    ): ContractMetrics = coroutineScope {
        val normalizedKnown = knownSbirContracts.map(::normalizeAwardId).toSet()
        val candidates = contractRows
            .filter { normalizeAwardId(it.awardId) !in normalizedKnown }
            .take(MAX_CONTRACT_DETAIL_LOOKUPS)

        val researched = candidates.map { row ->
            async { row to row.generatedInternalId?.let { http.get("/awards/$it/")?.let(UsaSpendingJsonCodec::parseResearchCode) } }
        }.awaitAll()

        var sr3St3Total = 0.0
        var postPhase2NonSbirDod = 0.0
        val citations = mutableListOf<VerifiedCitation>()
        for ((row, code) in researched) {
            if (code in PHASE_1_2_CODES) continue
            if (code in PHASE_3_CODES) sr3St3Total += row.awardAmount
            if (row.isDod) postPhase2NonSbirDod += row.awardAmount
            citations.add(VerifiedCitation(CitationSource.USASPENDING, row.awardId, row.recipientName, row.awardAmount))
        }
        ContractMetrics(sr3St3Total, postPhase2NonSbirDod, citations)
    }

    private suspend fun hasActiveDodIdv(idvRows: List<AwardRow>): Boolean {
        val dodIdvs = idvRows.filter { it.isDod && it.generatedInternalId != null }.take(MAX_IDV_ACTIVITY_LOOKUPS)
        return dodIdvs.any { idv ->
            val payload = UsaSpendingJsonCodec.idvActivityPayload(idv.generatedInternalId!!)
            http.postJson("/idvs/activity/", payload)?.let(UsaSpendingJsonCodec::hasActivityResults) == true
        }
    }

    private suspend fun queryAwards(recipients: List<String>, awardTypeCodes: List<String>): List<AwardRow>? {
        val payload = UsaSpendingJsonCodec.recipientSearchPayload(recipients, awardTypeCodes, AWARD_QUERY_LIMIT)
        val body = http.postJson("/search/spending_by_award/", payload) ?: return null
        return UsaSpendingJsonCodec.parseAwardRows(body, isIdv = awardTypeCodes.first().startsWith("IDV_"))
    }

    private suspend fun queryLandscape(scope: ScopeSpec, awardTypeCodes: List<String>): List<AwardRow>? {
        val payload = UsaSpendingJsonCodec.landscapeSearchPayload(scope, awardTypeCodes, AWARD_QUERY_LIMIT)
        val body = http.postJson("/search/spending_by_award/", payload) ?: return null
        return UsaSpendingJsonCodec.parseAwardRows(body, isIdv = awardTypeCodes.first().startsWith("IDV_"))
    }

    private fun toIncumbent(normName: String, rows: List<AwardRow>): NonSbirIncumbent {
        val uei = rows.firstNotNullOfOrNull { it.uei }
        val totalDod = rows.filter { it.isDod }.sumOf { it.awardAmount }
        val citations = rows.map {
            VerifiedCitation(CitationSource.USASPENDING, it.awardId, it.recipientName, it.awardAmount)
        }.distinctBy { it.identifier }
        return NonSbirIncumbent(
            vendorId = if (uei != null) "uei:$uei" else "name:$normName",
            canonicalName = rows.first().recipientName,
            normalizedName = normName,
            uei = uei,
            spendSummary = SpendSummary(
                sr3St3Obligations = 0.0,
                postPhase2NonSbirDodObligations = totalDod,
                activeDodIdv = rows.any { it.isIdv && it.isDod },
                hasProductionTransition = totalDod >= 1_000_000.0,
                sourceStatus = SourceStatus.VERIFIED_MATCH,
                matchConfidence = if (uei != null) MatchConfidence.HIGH else MatchConfidence.MEDIUM,
            ),
            citations = citations,
        )
    }

    private fun normalizeAwardId(awardId: String): String =
        awardId.uppercase().replace("-", "").replace(" ", "")

    private companion object {
        const val AWARD_QUERY_LIMIT = 25
        const val MAX_CONTRACT_DETAIL_LOOKUPS = 10
        const val MAX_IDV_ACTIVITY_LOOKUPS = 5
        val PHASE_1_2_CODES = setOf("SR1", "SR2", "ST1", "ST2")
        val PHASE_3_CODES = setOf("SR3", "ST3")
        val CONTRACT_CODES = listOf("A", "B", "C", "D")
        val IDV_CODES = listOf("IDV_A", "IDV_B", "IDV_B_A", "IDV_B_B", "IDV_B_C", "IDV_C", "IDV_D", "IDV_E")
    }
}
