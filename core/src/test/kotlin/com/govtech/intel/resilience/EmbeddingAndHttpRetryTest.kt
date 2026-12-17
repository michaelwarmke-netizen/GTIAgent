package com.govtech.intel.resilience

import com.google.genai.errors.ApiException
import com.govtech.intel.clients.HttpRequest
import com.govtech.intel.clients.HttpResponse
import com.govtech.intel.clients.JavaHttpTransport
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.embedding.GeminiEmbeddingClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EmbeddingAndHttpRetryTest {
    private val fixedClock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Test
    fun `embedding client retries transient errors with jitter, fails immediately on 401, and exhausts cleanly without fallback`() = runTest {
        val delays = mutableListOf<Long>()
        var attempts = 0
        val client = GeminiEmbeddingClient(
            modelName = "gemini-embedding-001",
            dimensions = 2,
            maxRpm = 0,
            backoff = BackoffConfig(maxAttempts = 3, initialDelayMs = 100L, maxDelayMs = 1_000L, jitter = 0.0),
            clock = fixedClock,
            delayFn = { delays.add(it) },
            randomUnit = { 0.5 },
            executeFn = { texts, _ ->
                attempts++
                if (attempts < 3) throw ApiException(429, "RESOURCE_EXHAUSTED", "quota")
                texts.map { floatArrayOf(1.0f, 0.0f) }
            },
        )
        val vectors = client.embedBatch(listOf("hello"), EmbeddingTaskType.RETRIEVAL_DOCUMENT)
        assertEquals(1, vectors.size)
        assertEquals(3, attempts)
        assertEquals(listOf(100L, 200L), delays)

        // Non-retriable 401 fails immediately with zero retries.
        var authAttempts = 0
        val authClient = GeminiEmbeddingClient(
            modelName = "gemini-embedding-001",
            dimensions = 2,
            maxRpm = 0,
            backoff = BackoffConfig(maxAttempts = 3, initialDelayMs = 50L, maxDelayMs = 500L),
            clock = fixedClock,
            delayFn = { error("Should not delay on 401") },
            randomUnit = { 0.5 },
            executeFn = { _, _ -> authAttempts++; throw ApiException(401, "UNAUTHENTICATED", "bad key") },
        )
        assertFailsWith<ApiException> { authClient.embedBatch(listOf("x"), EmbeddingTaskType.RETRIEVAL_QUERY) }
        assertEquals(1, authAttempts)

        // Exhaustion throws original exception (no fallback model).
        var exhaustAttempts = 0
        val exhaustClient = GeminiEmbeddingClient(
            modelName = "gemini-embedding-001",
            dimensions = 2,
            maxRpm = 0,
            backoff = BackoffConfig(maxAttempts = 2, initialDelayMs = 10L, maxDelayMs = 100L),
            clock = fixedClock,
            delayFn = { },
            randomUnit = { 0.5 },
            executeFn = { _, _ -> exhaustAttempts++; throw IOException("network down") },
        )
        assertFailsWith<IOException> { exhaustClient.embedBatch(listOf("x"), EmbeddingTaskType.RETRIEVAL_DOCUMENT) }
        assertEquals(2, exhaustAttempts)
    }

    @Test
    fun `JavaHttpTransport retries retriable codes deterministically and skips non-retriable 4xx`() = runTest {
        val delays = mutableListOf<Long>()
        var attempts = 0
        val transport = JavaHttpTransport(
            backoff = BackoffConfig(maxAttempts = 3, initialDelayMs = 100L, maxDelayMs = 1_000L, jitter = 0.0),
            delayFn = { delays.add(it) },
            randomUnit = { 0.5 },
            executeOverride = {
                attempts++
                when (attempts) {
                    1 -> HttpResponse(429, "rate limited")
                    2 -> throw IOException("reset")
                    else -> HttpResponse(200, "ok")
                }
            },
        )
        val resp = transport.send(HttpRequest("GET", "https://example.test"))
        assertEquals(200, resp.statusCode)
        assertEquals(3, attempts)
        assertEquals(listOf(100L, 200L), delays)

        // 404 is not retried.
        var notFoundAttempts = 0
        val nfTransport = JavaHttpTransport(
            delayFn = { error("Should not delay on 404") },
            executeOverride = { notFoundAttempts++; HttpResponse(404, "missing") },
        )
        assertEquals(404, nfTransport.send(HttpRequest("GET", "https://example.test")).statusCode)
        assertEquals(1, notFoundAttempts)

        // Cancellation propagates immediately.
        val cancelTransport = JavaHttpTransport(executeOverride = { throw CancellationException("stop") })
        assertFailsWith<CancellationException> { cancelTransport.send(HttpRequest("GET", "https://example.test")) }
    }
}
