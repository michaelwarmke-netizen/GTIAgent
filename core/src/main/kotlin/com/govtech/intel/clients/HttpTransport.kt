/**
 * Minimal HTTP transport abstraction and JDK HttpClient implementation with
 * bounded exponential backoff and proportional jitter for retriable responses.
 */
package com.govtech.intel.clients

import com.govtech.intel.resilience.BackoffConfig
import com.govtech.intel.resilience.RetryClassifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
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

/**
 * JDK [HttpClient]-backed [HttpTransport] retrying only [RetryClassifier.RETRIABLE_HTTP_CODES]
 * and transient I/O exceptions with deterministic-testable backoff and jitter.
 */
class JavaHttpTransport(
    private val timeout: Duration = Duration.ofSeconds(15),
    maxRetries: Int = 2,
    private val backoff: BackoffConfig = BackoffConfig(maxAttempts = maxRetries + 1, initialDelayMs = 500L, maxDelayMs = 5_000L),
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val randomUnit: () -> Double = { Random.nextDouble() },
    private val executeOverride: (suspend (HttpRequest) -> HttpResponse)? = null,
) : HttpTransport {
    private val client: HttpClient by lazy {
        HttpClient.newBuilder().connectTimeout(timeout).build()
    }

    override suspend fun send(request: HttpRequest): HttpResponse {
        var attempt = 0
        while (true) {
            attempt++
            val response = try {
                executeOverride?.invoke(request) ?: executeOnce(request)
            } catch (ex: Exception) {
                if (ex is CancellationException && ex !is TimeoutCancellationException) throw ex
                if (attempt >= backoff.maxAttempts || !RetryClassifier.isRetriable(ex)) throw ex
                delayFn(backoff.delayMillis(attempt, randomUnit))
                continue
            }
            if (response.statusCode !in RetryClassifier.RETRIABLE_HTTP_CODES) return response
            if (attempt >= backoff.maxAttempts) return response
            delayFn(backoff.delayMillis(attempt, randomUnit))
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
}
