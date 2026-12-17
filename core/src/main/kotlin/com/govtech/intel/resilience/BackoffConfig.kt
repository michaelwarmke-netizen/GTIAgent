/**
 * Deterministic exponential-backoff delay calculator with proportional jitter
 * shared across core modules (embeddings, HTTP transport, and agent callers).
 */
package com.govtech.intel.resilience

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/** Exception thrown when an LLM call fails permanently or exhausts primary and fallback retries. */
class LlmCallException(
    val operation: String,
    val primaryModel: String,
    val fallbackModel: String?,
    val attemptsMade: Int,
    val retriable: Boolean,
    val redactedUserMessage: String,
    cause: Throwable? = null,
) : RuntimeException(redactedUserMessage, cause)

/** Computes bounded exponential backoff delays with symmetric proportional jitter. */
data class BackoffConfig(
    /** Total attempts including the initial try (must be >= 1). */
    val maxAttempts: Int = 3,
    /** Base delay before the first retry in milliseconds. */
    val initialDelayMs: Long = 500L,
    /** Upper cap on the pre-jitter delay in milliseconds. */
    val maxDelayMs: Long = 10_000L,
    /** Exponential multiplier applied per retry attempt. */
    val backoffFactor: Double = 2.0,
    /** Proportional jitter fraction in `[0.0, 1.0]` (e.g., 0.2 means ±20%). */
    val jitter: Double = 0.2,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1." }
        require(initialDelayMs >= 0L) { "initialDelayMs must be >= 0." }
        require(maxDelayMs >= initialDelayMs) { "maxDelayMs must be >= initialDelayMs." }
        require(backoffFactor >= 1.0) { "backoffFactor must be >= 1.0." }
        require(jitter in 0.0..1.0) { "jitter must be in [0.0, 1.0]." }
    }

    /**
     * Computes delay in milliseconds for 1-based retry number [retryIndex] (1 = first retry).
     * [randomUnit] must return a value in `[0.0, 1.0)`.
     */
    fun delayMillis(retryIndex: Int, randomUnit: () -> Double): Long {
        require(retryIndex >= 1) { "retryIndex must be >= 1." }
        val base = min(maxDelayMs.toDouble(), initialDelayMs.toDouble() * backoffFactor.pow(retryIndex - 1))
        if (jitter == 0.0) return base.roundToLong()
        val factor = 1.0 + ((randomUnit() * 2.0) - 1.0) * jitter
        return max(0L, (base * factor).roundToLong())
    }
}
