/**
 * Minimal HTTP transport abstraction and JDK HttpClient implementation with
 * exponential backoff retries for 429 and 5xx responses.
 */
package com.govtech.intel.clients

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import kotlin.math.pow
import kotlin.random.Random
import java.net.http.HttpRequest as JdkHttpRequest
import java.net.http.HttpResponse as JdkHttpResponse

data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
)

data class HttpResponse(
    val statusCode: Int,
    val body: String,
)

interface HttpTransport {
    suspend fun send(request: HttpRequest): HttpResponse
}

class JavaHttpTransport(
    private val timeout: Duration = Duration.ofSeconds(15),
    private val maxRetries: Int = 2,
) : HttpTransport {
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(timeout)
        .build()

    override suspend fun send(request: HttpRequest): HttpResponse {
        var attempt = 0
        while (true) {
            val response = runCatching { executeOnce(request) }.getOrElse { ex ->
                if (attempt >= maxRetries) throw ex
                attempt++
                delay(backoffMs(attempt))
                return@getOrElse null
            }
            if (response == null) continue
            if (response.statusCode != 429 && response.statusCode < 500) return response
            if (attempt >= maxRetries) return response
            attempt++
            delay(backoffMs(attempt))
        }
    }

    private suspend fun executeOnce(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        val builder = JdkHttpRequest.newBuilder()
            .uri(URI.create(request.url))
            .timeout(timeout)

        request.headers.forEach { (k, v) -> builder.header(k, v) }

        val publisher = if (request.body != null) {
            JdkHttpRequest.BodyPublishers.ofString(request.body)
        } else {
            JdkHttpRequest.BodyPublishers.noBody()
        }
        builder.method(request.method, publisher)

        val jdkResp = client.send(builder.build(), JdkHttpResponse.BodyHandlers.ofString())
        HttpResponse(statusCode = jdkResp.statusCode(), body = jdkResp.body())
    }

    private fun backoffMs(attempt: Int): Long =
        (500.0 * 2.0.pow(attempt)).toLong() + Random.nextLong(50, 250)
}
