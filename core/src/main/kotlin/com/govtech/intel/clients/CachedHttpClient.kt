/**
 * Reusable cached, concurrency-limited HTTP helper shared by external API clients
 * so caching, rate limiting, and cancellation handling live in one place.
 */
package com.govtech.intel.clients

import com.govtech.intel.cache.ApiCachePort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Duration

/**
 * Wraps an [HttpTransport] with optional response caching and a bounded concurrency [Semaphore].
 */
class CachedHttpClient(
    private val source: String,
    private val baseUrl: String,
    private val transport: HttpTransport,
    private val cache: ApiCachePort? = null,
    private val noCache: Boolean = false,
    private val cacheTtl: Duration,
    maxConcurrency: Int = 1,
    private val defaultHeaders: Map<String, String> = mapOf("Accept" to "application/json"),
) {
    private val semaphore = Semaphore(maxConcurrency)

    /** Sends an HTTP GET request to [endpoint], returning the cached or fresh 200 body, or null on failure. */
    suspend fun get(endpoint: String): String? =
        execute(method = "GET", endpoint = endpoint, cachePayload = "{}", body = null, headers = defaultHeaders)

    /** Sends an HTTP POST request with JSON [payload] to [endpoint], returning the 200 body or null on failure. */
    suspend fun postJson(endpoint: String, payload: String): String? =
        execute(
            method = "POST",
            endpoint = endpoint,
            cachePayload = payload,
            body = payload,
            headers = defaultHeaders + ("Content-Type" to "application/json"),
        )

    private suspend fun execute(
        method: String,
        endpoint: String,
        cachePayload: String,
        body: String?,
        headers: Map<String, String>,
    ): String? {
        cache?.get(source, endpoint, cachePayload, noCache)?.let { return it }
        val response = runCatching {
            semaphore.withPermit {
                transport.send(HttpRequest(method = method, url = "$baseUrl$endpoint", headers = headers, body = body))
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return null
        if (response.statusCode != 200) return null
        cache?.put(source, endpoint, cachePayload, response.statusCode, response.body, cacheTtl)
        return response.body
    }
}
