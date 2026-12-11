package com.govtech.intel.clients

import com.govtech.intel.cache.ApiCacheStore
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.VerifiedCitation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration

@Serializable
data class UsptoLookupResult(
    val ipSummary: IpSummary,
    val citations: List<VerifiedCitation>,
)

fun interface UsptoLookupPort {
    suspend fun lookupVendor(normalizedName: String, dbaAlias: String?): UsptoLookupResult
}

class UsptoClient(
    private val apiKey: String,
    private val transport: HttpTransport,
    private val cache: ApiCacheStore? = null,
    private val noCache: Boolean = false,
    private val baseUrl: String = "https://api.uspto.gov",
) : UsptoLookupPort {
    private val singleFlightMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val cacheTtl = Duration.ofDays(14)

    override suspend fun lookupVendor(normalizedName: String, dbaAlias: String?): UsptoLookupResult {
        val terms = listOfNotNull(normalizedName.takeIf { it.isNotBlank() }, dbaAlias?.takeIf { it.isNotBlank() }).distinct()
        if (terms.isEmpty()) return unavailable(SourceStatus.VERIFIED_ZERO)

        val queryClauses = terms.joinToString(" OR ") { term ->
            val escaped = term.replace("\"", "")
            "applicationMetaData.applicantBag.applicantNameText:\"$escaped\" OR " +
                "assignmentBag.assigneeBag.assigneeNameText:\"$escaped\""
        }
        val requestJson = """{"q":"$queryClauses","pagination":{"offset":0,"limit":100},"sort":[{"field":"applicationMetaData.filingDate","order":"Desc"}]}"""
        val endpoint = "/api/v1/patent/applications/search"

        val cached = cache?.get("USPTO", endpoint, requestJson, noCache)
        val body = if (cached != null) {
            cached
        } else {
            val response = runCatching {
                // USPTO ODP enforces strict concurrency = 1 per API key
                singleFlightMutex.withLock {
                    transport.send(
                        HttpRequest(
                            method = "POST",
                            url = "$baseUrl$endpoint",
                            headers = mapOf(
                                "X-API-KEY" to apiKey,
                                "Content-Type" to "application/json",
                                "Accept" to "application/json",
                            ),
                            body = requestJson,
                        ),
                    )
                }
            }.getOrNull() ?: return unavailable(SourceStatus.SOURCE_UNAVAILABLE)

            if (response.statusCode != 200) return unavailable(SourceStatus.SOURCE_UNAVAILABLE)
            cache?.put("USPTO", endpoint, requestJson, response.statusCode, response.body, cacheTtl)
            response.body
        }

        return parseResponse(body, hasDbaFallback = dbaAlias != null)
    }

    private fun parseResponse(body: String, hasDbaFallback: Boolean): UsptoLookupResult {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return unavailable(SourceStatus.SOURCE_UNAVAILABLE)
        val bag = root["patentFileWrapperDataBag"]?.jsonArray.orEmpty()
        if (bag.isEmpty()) {
            return UsptoLookupResult(
                ipSummary = IpSummary(
                    sourceStatus = SourceStatus.VERIFIED_ZERO,
                    matchConfidence = MatchConfidence.HIGH,
                ),
                citations = emptyList(),
            )
        }

        var activeGranted = 0
        var expiredGranted = 0
        var pending = 0
        val citations = mutableListOf<VerifiedCitation>()

        for (item in bag) {
            val obj = item.jsonObject
            val appNum = obj["applicationNumberText"]?.jsonPrimitive?.content.orEmpty()
            val meta = obj["applicationMetaData"]?.jsonObject ?: continue
            val title = meta["inventionTitle"]?.jsonPrimitive?.content.orEmpty()
            val patentNumber = meta["patentNumber"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val grantDate = meta["grantDate"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val statusCode = meta["applicationStatusCode"]?.jsonPrimitive?.intOrNull

            when {
                patentNumber != null && grantDate != null && statusCode == 150 -> {
                    activeGranted++
                    citations.add(VerifiedCitation(CitationSource.USPTO, patentNumber, title))
                }
                patentNumber != null && grantDate != null && statusCode == 250 -> {
                    expiredGranted++
                    citations.add(VerifiedCitation(CitationSource.USPTO, patentNumber, "$title (Expired)"))
                }
                patentNumber != null && grantDate != null -> {
                    activeGranted++
                    citations.add(VerifiedCitation(CitationSource.USPTO, patentNumber, title))
                }
                else -> {
                    pending++
                    if (appNum.isNotBlank()) {
                        citations.add(VerifiedCitation(CitationSource.USPTO, appNum, "$title (Pending)"))
                    }
                }
            }
        }

        val confidence = if (hasDbaFallback) MatchConfidence.MEDIUM else MatchConfidence.HIGH
        return UsptoLookupResult(
            ipSummary = IpSummary(
                activeGrantedPatents = activeGranted,
                expiredGrantedPatents = expiredGranted,
                pendingApplications = pending,
                sourceStatus = SourceStatus.VERIFIED_MATCH,
                matchConfidence = confidence,
            ),
            citations = citations.distinctBy { it.identifier },
        )
    }

    private fun unavailable(status: SourceStatus): UsptoLookupResult = UsptoLookupResult(
        ipSummary = IpSummary(
            sourceStatus = status,
            matchConfidence = if (status == SourceStatus.SOURCE_UNAVAILABLE) MatchConfidence.UNRESOLVED else MatchConfidence.HIGH,
        ),
        citations = emptyList(),
    )
}
