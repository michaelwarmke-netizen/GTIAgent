/**
 * Client for querying the U.S. Patent and Trademark Office (USPTO) Open Data Portal
 * to retrieve active granted, expired, and pending patent counts for a company.
 */
package com.govtech.intel.clients

import com.govtech.intel.cache.ApiCachePort
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.VerifiedCitation
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration

/**
 * Summary of patent records and verified citations returned by a USPTO lookup.
 */
@Serializable
data class UsptoLookupResult(
    val ipSummary: IpSummary,
    val citations: List<VerifiedCitation>,
) {
    companion object {
        /** Builds an empty result with the given [status] and corresponding match confidence. */
        fun unavailable(status: SourceStatus = SourceStatus.SOURCE_UNAVAILABLE): UsptoLookupResult =
            UsptoLookupResult(
                ipSummary = IpSummary(
                    sourceStatus = status,
                    matchConfidence = if (status == SourceStatus.SOURCE_UNAVAILABLE) MatchConfidence.UNRESOLVED else MatchConfidence.HIGH,
                ),
                citations = emptyList(),
            )
    }
}

/**
 * Port interface for looking up U.S. patent records for a single vendor.
 */
fun interface UsptoLookupPort {
    /** Searches patents matching [normalizedName] and an optional [dbaAlias] ("doing business as"). */
    suspend fun lookupVendor(normalizedName: String, dbaAlias: String?): UsptoLookupResult
}

/**
 * HTTP client for the USPTO Open Data Portal, enforcing single-flight requests
 * per API key and caching successful responses for 14 days.
 */
class UsptoClient(
    apiKey: String,
    transport: HttpTransport,
    cache: ApiCachePort? = null,
    noCache: Boolean = false,
    baseUrl: String = "https://api.uspto.gov",
) : UsptoLookupPort {
    // USPTO ODP enforces strict concurrency = 1 per API key.
    private val http = CachedHttpClient(
        source = "USPTO",
        baseUrl = baseUrl,
        transport = transport,
        cache = cache,
        noCache = noCache,
        cacheTtl = Duration.ofDays(14),
        maxConcurrency = 1,
        defaultHeaders = mapOf("X-API-KEY" to apiKey, "Accept" to "application/json"),
    )

    override suspend fun lookupVendor(normalizedName: String, dbaAlias: String?): UsptoLookupResult {
        val terms = listOfNotNull(
            normalizedName.takeIf { it.isNotBlank() },
            dbaAlias?.takeIf { it.isNotBlank() },
        ).distinct()
        if (terms.isEmpty()) return UsptoLookupResult.unavailable(SourceStatus.VERIFIED_ZERO)

        val queryClauses = terms.joinToString(" OR ") { term ->
            val escaped = term.replace("\"", "")
            "applicationMetaData.applicantBag.applicantNameText:\"$escaped\" OR " +
                "assignmentBag.assigneeBag.assigneeNameText:\"$escaped\""
        }
        val requestJson = """{"q":"$queryClauses","pagination":{"offset":0,"limit":100},"sort":[{"field":"applicationMetaData.filingDate","order":"Desc"}]}"""
        val body = http.postJson("/api/v1/patent/applications/search", requestJson)
            ?: return UsptoLookupResult.unavailable(SourceStatus.SOURCE_UNAVAILABLE)

        return parseResponse(body, hasDbaFallback = dbaAlias != null)
    }

    private fun parseResponse(body: String, hasDbaFallback: Boolean): UsptoLookupResult {
        val root = runCatching { AppJson.default.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return UsptoLookupResult.unavailable(SourceStatus.SOURCE_UNAVAILABLE)
        val bag = root["patentFileWrapperDataBag"]?.jsonArray.orEmpty()
        if (bag.isEmpty()) return UsptoLookupResult.unavailable(SourceStatus.VERIFIED_ZERO)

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
}
