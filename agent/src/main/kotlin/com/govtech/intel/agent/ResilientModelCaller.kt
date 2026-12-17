/**
 * Shared resilient LLM executor reusing Google ADK's [ExponentialBackoff] retry
 * policy, typed retriable-error classification, primary-to-fallback model failover,
 * and secret-redacted audit logging.
 */
package com.govtech.intel.agent

import com.google.adk.kt.retry.ExponentialBackoff
import com.google.adk.kt.retry.RetryPolicy
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.observability.ModelFailoverEvent
import com.govtech.intel.observability.ModelFailureEvent
import com.govtech.intel.resilience.BackoffConfig
import com.govtech.intel.resilience.LlmCallException
import com.govtech.intel.resilience.RetryClassifier
import com.govtech.intel.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Wraps Gemini model calls with bounded exponential backoff, jitter, and optional
 * failover to a secondary model after primary retries are exhausted.
 */
class ResilientModelCaller(
    private val policy: ExponentialBackoff = DEFAULT_POLICY,
    private val auditLogger: AuditLogger? = null,
    private val knownSecrets: Collection<String> = emptyList(),
    private val delayFn: suspend (Duration) -> Unit = { delay(it) },
    private val randomUnit: (() -> Double)? = null,
) {
    private val deterministicSchedule = BackoffConfig(
        maxAttempts = policy.maxAttempts,
        initialDelayMs = policy.initialDelayMillis(),
        maxDelayMs = policy.maxDelayMillis(),
        backoffFactor = policy.backoffFactor,
        jitter = policy.jitter,
    )

    /**
     * Executes [block] against [primaryModel]. Retries transient failures using [policy].
     * On primary exhaustion for a retriable error, fails over to [fallbackModel] (when
     * distinct and non-blank) using the same retry policy. Non-retriable errors and
     * coroutine cancellation fail immediately with zero retries and no fallback.
     */
    suspend fun <T> execute(
        operation: String,
        primaryModel: String,
        fallbackModel: String? = null,
        traceId: String = "model-call",
        sessionId: String = "unknown",
        block: suspend (modelName: String) -> T,
    ): T {
        val primaryOutcome = runWithRetries(primaryModel, block)
        if (primaryOutcome is AttemptOutcome.Success) return primaryOutcome.value

        val primaryFailure = primaryOutcome as AttemptOutcome.Failure
        val effectiveFallback = fallbackModel?.takeIf { it.isNotBlank() && it != primaryModel }

        if (!primaryFailure.retriable || effectiveFallback == null) {
            throw recordAndBuildException(
                operation = operation,
                primaryModel = primaryModel,
                fallbackModel = null,
                attempts = primaryFailure.attempts,
                retriable = primaryFailure.retriable,
                error = primaryFailure.error,
                traceId = traceId,
                sessionId = sessionId,
            )
        }

        auditLogger?.logModelFailover(
            ModelFailoverEvent(
                traceId = traceId,
                sessionId = sessionId,
                operation = operation,
                primaryModel = primaryModel,
                fallbackModel = effectiveFallback,
                primaryAttempts = primaryFailure.attempts,
                reason = RetryClassifier.describe(primaryFailure.error),
            ),
        )

        val fallbackOutcome = runWithRetries(effectiveFallback, block)
        if (fallbackOutcome is AttemptOutcome.Success) return fallbackOutcome.value

        val fallbackFailure = fallbackOutcome as AttemptOutcome.Failure
        throw recordAndBuildException(
            operation = operation,
            primaryModel = primaryModel,
            fallbackModel = effectiveFallback,
            attempts = primaryFailure.attempts + fallbackFailure.attempts,
            retriable = fallbackFailure.retriable,
            error = fallbackFailure.error,
            traceId = traceId,
            sessionId = sessionId,
        )
    }

    private suspend fun <T> runWithRetries(modelName: String, block: suspend (String) -> T): AttemptOutcome<T> {
        val typedPolicy: RetryPolicy = policy
        var attempt = 0
        while (true) {
            attempt++
            try {
                return AttemptOutcome.Success(block(modelName))
            } catch (ex: Exception) {
                if (ex is CancellationException && ex !is TimeoutCancellationException) throw ex
                val retriable = RetryClassifier.isRetriable(ex)
                if (!retriable || !typedPolicy.shouldRetry(ex, attempt)) {
                    return AttemptOutcome.Failure(ex, attempt, retriable)
                }
                val waitDuration = computeDelay(attempt)
                if (waitDuration.isPositive()) delayFn(waitDuration)
            }
        }
    }

    private fun computeDelay(attempt: Int): Duration {
        val unit = randomUnit
        if (unit != null) return deterministicSchedule.delayMillis(attempt, unit).milliseconds
        return policy.nextRetryDelay(attempt)
    }

    private fun recordAndBuildException(
        operation: String,
        primaryModel: String,
        fallbackModel: String?,
        attempts: Int,
        retriable: Boolean,
        error: Throwable,
        traceId: String,
        sessionId: String,
    ): LlmCallException {
        val reason = SecretRedactor.sanitizeSummary(RetryClassifier.describe(error), knownSecrets)
        auditLogger?.logModelFailure(
            ModelFailureEvent(
                traceId = traceId,
                sessionId = sessionId,
                operation = operation,
                primaryModel = primaryModel,
                fallbackModel = fallbackModel,
                attempts = attempts,
                retriable = retriable,
                reason = reason,
            ),
        )
        val scopeDesc = if (fallbackModel != null) {
            "Both primary model '$primaryModel' and fallback model '$fallbackModel' failed after $attempts total attempts"
        } else if (!retriable) {
            "Model '$primaryModel' rejected the request (non-retriable error)"
        } else {
            "Model '$primaryModel' failed after $attempts attempts"
        }
        val userMessage = SecretRedactor.redact(
            "**Error — Language Model Call Failed ($operation):** $scopeDesc. Cause: $reason",
            knownSecrets,
        )
        return LlmCallException(operation, primaryModel, fallbackModel, attempts, retriable, userMessage, error)
    }

    private sealed interface AttemptOutcome<out T> {
        data class Success<T>(val value: T) : AttemptOutcome<T>
        data class Failure(val error: Throwable, val attempts: Int, val retriable: Boolean) : AttemptOutcome<Nothing>
    }

    companion object {
        /** Default ADK exponential backoff policy (3 attempts, 500ms initial, 8s cap, 2x, 20% jitter). */
        val DEFAULT_POLICY: ExponentialBackoff = ExponentialBackoff.builder()
            .maxAttempts(3)
            .initialDelayMillis(500L)
            .maxDelayMillis(8_000L)
            .backoffFactor(2.0)
            .jitter(0.2)
            .build()

        /** Convenience factory providing a deterministic [Random] for unit tests. */
        fun withRandom(
            policy: ExponentialBackoff = DEFAULT_POLICY,
            auditLogger: AuditLogger? = null,
            knownSecrets: Collection<String> = emptyList(),
            delayFn: suspend (Duration) -> Unit = { delay(it) },
            random: Random = Random.Default,
        ): ResilientModelCaller = ResilientModelCaller(policy, auditLogger, knownSecrets, delayFn) { random.nextDouble() }
    }
}
