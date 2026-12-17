/**
 * Cache contract and in-memory implementation for storing successful responses
 * from external government data services with time-to-live expiration.
 */
package com.govtech.intel.cache

import com.govtech.intel.model.AppJson
import com.govtech.intel.observability.CacheStatsTracker
import com.govtech.intel.security.Hashing
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Abstraction for caching external HTTP API responses by canonical request key.
 */
interface ApiCachePort : Closeable {
    /** Returns a cached response body if present and unexpired, or null on a miss. */
    suspend fun get(
        source: String,
        endpoint: String,
        requestJson: String,
        noCache: Boolean = false,
    ): String?

    /** Stores a response body when [httpStatus] is 200, expiring after [ttl]. */
    suspend fun put(
        source: String,
        endpoint: String,
        requestJson: String,
        httpStatus: Int,
        responseJson: String,
        ttl: Duration,
    )

    /** Removes all cached entries for [source] and returns the number deleted. */
    suspend fun purgeSource(source: String): Int

    /** Removes all expired entries and returns the number deleted. */
    suspend fun purgeExpired(): Int
}

/**
 * Lightweight thread-safe in-memory [ApiCachePort] for fast, offline unit tests and local runs.
 */
class InMemoryApiCache(
    private val clock: Clock = Clock.systemUTC(),
    private val statsTracker: CacheStatsTracker? = null,
    private val namespace: String = "v1",
) : ApiCachePort {
    private data class Entry(val source: String, val body: String, val expiresAt: Instant)

    private val entries = ConcurrentHashMap<String, Entry>()

    override suspend fun get(
        source: String,
        endpoint: String,
        requestJson: String,
        noCache: Boolean,
    ): String? {
        if (noCache) {
            statsTracker?.recordCache(source, hit = false)
            return null
        }
        val key = CacheKeyBuilder.computeKey(namespace, source, endpoint, requestJson)
        val entry = entries[key]
        val hitBody = entry?.takeIf { it.expiresAt.isAfter(clock.instant()) }?.body
        statsTracker?.recordCache(source, hit = hitBody != null)
        return hitBody
    }

    override suspend fun put(
        source: String,
        endpoint: String,
        requestJson: String,
        httpStatus: Int,
        responseJson: String,
        ttl: Duration,
    ) {
        if (httpStatus != 200) return
        val key = CacheKeyBuilder.computeKey(namespace, source, endpoint, requestJson)
        entries[key] = Entry(source, responseJson, clock.instant().plus(ttl))
    }

    override suspend fun purgeSource(source: String): Int {
        var removed = 0
        entries.entries.removeIf { (_, v) ->
            val match = v.source == source
            if (match) removed++
            match
        }
        return removed
    }

    override suspend fun purgeExpired(): Int {
        val now = clock.instant()
        var removed = 0
        entries.entries.removeIf { (_, v) ->
            val expired = !v.expiresAt.isAfter(now)
            if (expired) removed++
            expired
        }
        return removed
    }

    override fun close() = entries.clear()
}

internal object CacheKeyBuilder {
    fun computeKey(namespace: String, source: String, endpoint: String, requestJson: String): String {
        val canonical = canonicalizeJson(requestJson)
        return Hashing.sha256Hex("$namespace|$source|$endpoint|$canonical")
    }

    fun canonicalizeJson(raw: String): String {
        val parsed = runCatching { AppJson.default.parseToJsonElement(raw) }.getOrNull() ?: return raw.trim()
        return sortJsonElement(parsed).toString()
    }

    private fun sortJsonElement(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries.sortedBy { it.key }.associate { it.key to sortJsonElement(it.value) })
        is JsonArray -> JsonArray(element.map(::sortJsonElement))
        else -> element
    }
}
