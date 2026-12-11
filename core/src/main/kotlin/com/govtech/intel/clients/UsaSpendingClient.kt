package com.govtech.intel.clients

import com.govtech.intel.cache.ApiCacheStore
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.VerifiedCitation
import com.govtech.intel.resolution.CompanyNameNormalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Duration

@Serializable
data class UsaSpendingLookupResult(
    val canonicalUei: String?,
    val spendSummary: SpendSummary,
    val citations: List<VerifiedCitation>,
)

@Serializable
data class NonSbirIncumbent(
    val vendorId: String,
    val canonicalName: String,
    val normalizedName: String,
    val uei: String?,
    val spendSummary: SpendSummary,
    val citations: List<VerifiedCitation>,
)

interface UsaSpendingLookupPort {
    suspend fun lookupVendor(
        dunsClean: String?,
        normalizedName: String,
        dbaAlias: String?,
        knownSbirContracts: Set<String>,
    ): UsaSpendingLookupResult

    suspend fun searchNonSbirIncumbents(
        scope: ScopeSpec,
        excludeNormalizedNames: Set<String>,
        limit: Int = 5,
    ): List<NonSbirIncumbent>
}

class UsaSpendingClient(
    private val transport: HttpTransport,
    private val cache: ApiCacheStore? = null,
    private val noCache: Boolean = false,
    private val baseUrl: String = "https://api.usaspending.gov/api/v2",
    maxConcurrency: Int = 4,
) : UsaSpendingLookupPort {
    private val semaphore = Semaphore(maxConcurrency)
    private val json = Json { ignoreUnknownKeys = true }
    private val cacheTtl = Duration.ofDays(7)

    private companion object {
        const val AWARD_QUERY_LIMIT = 25
        const val MAX_CONTRACT_DETAIL_LOOKUPS = 10
        const val MAX_IDV_ACTIVITY_LOOKUPS = 5
        val PHASE_1_2_CODES = setOf("SR1", "SR2", "ST1", "ST2")
        val PHASE_3_CODES = setOf("SR3", "ST3")
    }

    private val contractCodes = listOf("A", "B", "C", "D")
    private val idvCodes = listOf("IDV_A", "IDV_B", "IDV_B_A", "IDV_B_B", "IDV_B_C", "IDV_C", "IDV_D", "IDV_E")
    private val awardFields = listOf(
        "Award ID",
        "Recipient Name",
        "Recipient UEI",
        "Award Amount",
        "Start Date",
        "End Date",
        "Awarding Agency",
        "Awarding Sub Agency",
        "Description",
        "generated_internal_id",
    )

    override suspend fun lookupVendor(
        dunsClean: String?,
        normalizedName: String,
        dbaAlias: String?,
        knownSbirContracts: Set<String>,
    ): UsaSpendingLookupResult = coroutineScope {
        val searchTerm = dunsClean ?: normalizedName
        val usedDuns = dunsClean != null

        val contractsDeferred = async { queryAwards(listOf(searchTerm), contractCodes) }
        val idvsDeferred = async { queryAwards(listOf(searchTerm), idvCodes) }
        val contractRows = contractsDeferred.await() ?: return@coroutineScope unavailable()
        val idvRows = idvsDeferred.await() ?: return@coroutineScope unavailable()

        val allRows = contractRows + idvRows
        if (allRows.isEmpty()) {
            return@coroutineScope UsaSpendingLookupResult(
                canonicalUei = null,
                spendSummary = SpendSummary(
                    sourceStatus = SourceStatus.VERIFIED_ZERO,
                    matchConfidence = if (usedDuns) MatchConfidence.HIGH else MatchConfidence.MEDIUM,
                ),
                citations = emptyList(),
            )
        }

        val distinctUeis = allRows.mapNotNull { it.uei }.distinct()
        if (!usedDuns && distinctUeis.size > 1) {
            return@coroutineScope UsaSpendingLookupResult(
                canonicalUei = null,
                spendSummary = SpendSummary(
                    sourceStatus = SourceStatus.AMBIGUOUS_UNRESOLVED,
                    matchConfidence = MatchConfidence.UNRESOLVED,
                ),
                citations = emptyList(),
            )
        }

        val canonicalUei = distinctUeis.firstOrNull()
        val contractMetrics = evaluateContracts(contractRows, knownSbirContracts)
        val idvCitations = idvRows.map { idv ->
            VerifiedCitation(CitationSource.USASPENDING, idv.awardId, "${idv.recipientName} (IDV)", idv.awardAmount)
        }
        val activeDodIdv = hasActiveDodIdv(idvRows)

        val confidence = if (usedDuns) MatchConfidence.HIGH else MatchConfidence.MEDIUM
        val hasTransition = contractMetrics.sr3St3Total > 0.0 || contractMetrics.postPhase2NonSbirDod >= 1_000_000.0
        UsaSpendingLookupResult(
            canonicalUei = canonicalUei,
            spendSummary = SpendSummary(
                sr3St3Obligations = contractMetrics.sr3St3Total,
                postPhase2NonSbirDodObligations = contractMetrics.postPhase2NonSbirDod,
                activeDodIdv = activeDodIdv,
                hasProductionTransition = hasTransition,
                sourceStatus = SourceStatus.VERIFIED_MATCH,
                matchConfidence = confidence,
            ),
            citations = (contractMetrics.citations + idvCitations).distinctBy { it.identifier },
        )
    }

    override suspend fun searchNonSbirIncumbents(
        scope: ScopeSpec,
        excludeNormalizedNames: Set<String>,
        limit: Int,
    ): List<NonSbirIncumbent> = coroutineScope {
        val contractsDeferred = async { queryLandscape(scope, contractCodes) }
        val idvsDeferred = async { queryLandscape(scope, idvCodes) }
        val contractRows = contractsDeferred.await() ?: return@coroutineScope emptyList()
        val idvRows = idvsDeferred.await() ?: return@coroutineScope emptyList()

        val grouped = (contractRows + idvRows)
            .filter { it.recipientName.isNotBlank() }
            .groupBy { CompanyNameNormalizer.normalize(it.recipientName).legalName }
            .filterKeys { it.isNotBlank() && it !in excludeNormalizedNames }

        grouped.entries
            .map { (normName, rows) ->
                val uei = rows.firstNotNullOfOrNull { it.uei }
                val totalDod = rows.filter { it.isDod }.sumOf { it.awardAmount }
                val hasIdv = rows.any { it.isIdv && it.isDod }
                val citations = rows.map {
                    VerifiedCitation(CitationSource.USASPENDING, it.awardId, it.recipientName, it.awardAmount)
                }.distinctBy { it.identifier }
                NonSbirIncumbent(
                    vendorId = if (uei != null) "uei:$uei" else "name:$normName",
                    canonicalName = rows.first().recipientName,
                    normalizedName = normName,
                    uei = uei,
                    spendSummary = SpendSummary(
                        sr3St3Obligations = 0.0,
                        postPhase2NonSbirDodObligations = totalDod,
                        activeDodIdv = hasIdv,
                        hasProductionTransition = totalDod >= 1_000_000.0,
                        sourceStatus = SourceStatus.VERIFIED_MATCH,
                        matchConfidence = if (uei != null) MatchConfidence.HIGH else MatchConfidence.MEDIUM,
                    ),
                    citations = citations,
                )
            }
            .sortedByDescending { it.spendSummary.postPhase2NonSbirDodObligations }
            .take(limit)
    }

    private data class ContractMetrics(
        val sr3St3Total: Double,
        val postPhase2NonSbirDod: Double,
        val citations: List<VerifiedCitation>,
    )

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
            async { row to row.generatedInternalId?.let { fetchResearchCode(it) } }
        }.awaitAll()

        var sr3St3Total = 0.0
        var postPhase2NonSbirDod = 0.0
        val citations = mutableListOf<VerifiedCitation>()
        for ((row, researchCode) in researched) {
            if (researchCode in PHASE_1_2_CODES) continue
            if (researchCode in PHASE_3_CODES) sr3St3Total += row.awardAmount
            if (row.isDod) postPhase2NonSbirDod += row.awardAmount
            citations.add(VerifiedCitation(CitationSource.USASPENDING, row.awardId, row.recipientName, row.awardAmount))
        }
        ContractMetrics(sr3St3Total, postPhase2NonSbirDod, citations)
    }

    private suspend fun hasActiveDodIdv(idvRows: List<AwardRow>): Boolean {
        val dodIdvs = idvRows
            .filter { it.isDod && it.generatedInternalId != null }
            .take(MAX_IDV_ACTIVITY_LOOKUPS)
        for (idv in dodIdvs) {
            if (hasIdvActivity(idv.generatedInternalId!!)) return true
        }
        return false
    }

    private fun normalizeAwardId(awardId: String): String =
        awardId.uppercase().replace("-", "").replace(" ", "")

    private data class AwardRow(
        val awardId: String,
        val recipientName: String,
        val uei: String?,
        val awardAmount: Double,
        val isDod: Boolean,
        val isIdv: Boolean,
        val generatedInternalId: String?,
    )

    private suspend fun queryAwards(recipients: List<String>, awardTypeCodes: List<String>): List<AwardRow>? {
        val payload = buildJsonObject {
            put(
                "filters",
                buildJsonObject {
                    put("award_type_codes", JsonArray(awardTypeCodes.map(::JsonPrimitive)))
                    put("recipient_search_text", JsonArray(recipients.map(::JsonPrimitive)))
                },
            )
            put("fields", JsonArray(awardFields.map(::JsonPrimitive)))
            put("page", 1)
            put("limit", AWARD_QUERY_LIMIT)
            put("sort", "Award Amount")
            put("order", "desc")
        }.toString()

        val body = postWithCache("/search/spending_by_award/", payload) ?: return null
        return parseAwardRows(body, isIdv = awardTypeCodes.first().startsWith("IDV_"))
    }

    private suspend fun queryLandscape(scope: ScopeSpec, awardTypeCodes: List<String>): List<AwardRow>? {
        val payload = buildJsonObject {
            put(
                "filters",
                buildJsonObject {
                    put("award_type_codes", JsonArray(awardTypeCodes.map(::JsonPrimitive)))
                    put(
                        "agencies",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "awarding")
                                    put("tier", "toptier")
                                    put("name", "Department of Defense")
                                },
                            )
                        },
                    )
                    if (scope.keywords.isNotEmpty()) {
                        put("keywords", JsonArray(scope.keywords.take(5).map(::JsonPrimitive)))
                    }
                    if (scope.naicsCodes.isNotEmpty()) {
                        put("naics_codes", JsonArray(scope.naicsCodes.map(::JsonPrimitive)))
                    }
                    if (scope.pscCodes.isNotEmpty()) {
                        put("psc_codes", JsonArray(scope.pscCodes.map(::JsonPrimitive)))
                    }
                },
            )
            put("fields", JsonArray(awardFields.map(::JsonPrimitive)))
            put("page", 1)
            put("limit", 25)
            put("sort", "Award Amount")
            put("order", "desc")
        }.toString()

        val body = postWithCache("/search/spending_by_award/", payload) ?: return null
        return parseAwardRows(body, isIdv = awardTypeCodes.first().startsWith("IDV_"))
    }

    private suspend fun hasIdvActivity(generatedInternalId: String): Boolean {
        val payload = buildJsonObject {
            put("award_id", generatedInternalId)
            put("limit", 10)
            put("page", 1)
            put("hide_edge_cases", true)
        }.toString()
        val body = postWithCache("/idvs/activity/", payload) ?: return false
        val results = runCatching { json.parseToJsonElement(body).jsonObject["results"]?.jsonArray }.getOrNull()
        return !results.isNullOrEmpty()
    }

    private suspend fun fetchResearchCode(generatedInternalId: String): String? {
        val endpoint = "/awards/$generatedInternalId/"
        val body = getWithCache(endpoint) ?: return null
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        return root["latest_transaction_contract_data"]
            ?.jsonObject
            ?.get("research")
            ?.jsonPrimitive
            ?.content
            ?.uppercase()
    }

    private suspend fun postWithCache(endpoint: String, payload: String): String? {
        cache?.get("USASPENDING", endpoint, payload, noCache)?.let { return it }
        val response = runCatching {
            semaphore.withPermit {
                transport.send(
                    HttpRequest(
                        method = "POST",
                        url = "$baseUrl$endpoint",
                        headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                        body = payload,
                    ),
                )
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return null
        if (response.statusCode != 200) return null
        cache?.put("USASPENDING", endpoint, payload, response.statusCode, response.body, cacheTtl)
        return response.body
    }

    private suspend fun getWithCache(endpoint: String): String? {
        cache?.get("USASPENDING", endpoint, "{}", noCache)?.let { return it }
        val response = runCatching {
            semaphore.withPermit {
                transport.send(
                    HttpRequest(
                        method = "GET",
                        url = "$baseUrl$endpoint",
                        headers = mapOf("Accept" to "application/json"),
                    ),
                )
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return null
        if (response.statusCode != 200) return null
        cache?.put("USASPENDING", endpoint, "{}", response.statusCode, response.body, cacheTtl)
        return response.body
    }

    private fun parseAwardRows(body: String, isIdv: Boolean): List<AwardRow> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"]?.jsonArray ?: return emptyList()
        return results.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val awardId = obj["Award ID"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val agency = obj["Awarding Agency"]?.jsonPrimitive?.content.orEmpty()
            AwardRow(
                awardId = awardId,
                recipientName = obj["Recipient Name"]?.jsonPrimitive?.content.orEmpty(),
                uei = obj["Recipient UEI"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                awardAmount = obj["Award Amount"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                isDod = agency.contains("Defense", ignoreCase = true) || agency.equals("DOD", ignoreCase = true),
                isIdv = isIdv,
                generatedInternalId = obj["generated_internal_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
            )
        }
    }

    private fun unavailable(): UsaSpendingLookupResult = UsaSpendingLookupResult(
        canonicalUei = null,
        spendSummary = SpendSummary(
            sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
            matchConfidence = MatchConfidence.UNRESOLVED,
        ),
        citations = emptyList(),
    )
}
