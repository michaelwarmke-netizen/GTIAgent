/**
 * Shared typed error classification for Gemini LLM, embedding, and external
 * service calls. Distinguishes transient retriable failures from permanent errors.
 */
package com.govtech.intel.resilience

import com.google.genai.errors.ApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.util.Locale
import java.util.concurrent.TimeoutException

/** Classifies exceptions into retriable vs. non-retriable categories. */
object RetryClassifier {
    /** HTTP status codes eligible for retry with exponential backoff. */
    val RETRIABLE_HTTP_CODES: Set<Int> = setOf(408, 429, 500, 502, 503, 504, 529)

    /** HTTP status codes that must fail immediately without retry or failover. */
    val NON_RETRIABLE_HTTP_CODES: Set<Int> = setOf(400, 401, 403, 404, 422)

    private val nonRetriableKeywords = listOf(
        "INVALID_ARGUMENT", "PERMISSION_DENIED", "UNAUTHENTICATED", "API_KEY_INVALID",
        "SAFETY", "PROHIBITED_CONTENT", "RECITATION", "BLOCKLIST", "SPII",
    )
    private val retriableKeywords = listOf(
        "RESOURCE_EXHAUSTED", "UNAVAILABLE", "DEADLINE_EXCEEDED", "INTERNAL",
        "OVERLOADED", "RATE_LIMIT", "429", "500", "502", "503", "504", "529", "408",
    )

    /**
     * Returns true if [error] represents a transient failure safe to retry.
     * Coroutine cancellation, typed non-retriable HTTP codes, auth failures, and
     * safety/policy blocks always return false.
     */
    fun isRetriable(error: Throwable): Boolean {
        if (error is TimeoutCancellationException) return true
        if (error is CancellationException) return false

        val apiEx = findCause<ApiException>(error)
        if (apiEx != null) {
            return classifyApiException(apiEx)
        }

        if (findCause<TimeoutCancellationException>(error) != null) return true
        if (findCause<CancellationException>(error) != null) return false
        if (findCause<SocketTimeoutException>(error) != null) return true
        if (findCause<ConnectException>(error) != null) return true
        if (findCause<HttpTimeoutException>(error) != null) return true
        if (findCause<TimeoutException>(error) != null) return true
        if (findCause<IOException>(error) != null) return true

        val upper = error.message.orEmpty().uppercase(Locale.US)
        if (nonRetriableKeywords.any { it in upper }) return false
        return retriableKeywords.any { it in upper }
    }

    /** Returns a short human-readable summary of [error] (without redacting secrets). */
    fun describe(error: Throwable): String {
        val apiEx = findCause<ApiException>(error)
        if (apiEx != null) {
            val status = apiEx.status().orEmpty().ifBlank { "HTTP ${apiEx.code()}" }
            val msg = apiEx.message().orEmpty().take(300)
            return if (msg.isBlank()) "HTTP ${apiEx.code()} ($status)" else "HTTP ${apiEx.code()} ($status): $msg"
        }
        return "${error.javaClass.simpleName}: ${error.message.orEmpty().take(300)}".trimEnd(':', ' ')
    }

    private fun classifyApiException(apiEx: ApiException): Boolean {
        val code = apiEx.code()
        if (code in NON_RETRIABLE_HTTP_CODES) return false
        if (code in RETRIABLE_HTTP_CODES) return true
        if (code in 400..499) return false
        val upper = "${apiEx.status().orEmpty()} ${apiEx.message().orEmpty()}".uppercase(Locale.US)
        if (nonRetriableKeywords.any { it in upper }) return false
        return code >= 500
    }

    private inline fun <reified T : Throwable> findCause(error: Throwable): T? {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 16) {
            if (current is T) return current
            current = current.cause
            depth++
        }
        return null
    }
}
