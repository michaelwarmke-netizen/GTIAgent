/**
 * ADK tool-execution wrapper and error callback that convert uncaught tool
 * exceptions into sanitized, secret-redacted error payloads and apply bounded
 * single-layer retries for retryable failures on tools not already retried over HTTP.
 */
package com.govtech.intel.agent

import com.google.adk.kt.agents.Context
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import com.govtech.intel.resilience.BackoffConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * Intercepts uncaught tool exceptions and converts them into a sanitized [ToolErrorPayload]
 * map under ADK's standard `"error"` key.
 */
class GovTechToolErrorCallback(
    private val knownSecrets: Collection<String> = emptyList(),
) : OnToolErrorCallback {
    override suspend fun call(
        context: ToolContext,
        tool: BaseTool,
        args: Map<String, Any?>,
        error: Throwable,
    ): CallbackChoice<Unit, Map<String, Any?>> {
        val code = classifyErrorCode(error)
        val payload = ToolErrorPayload.sanitized(
            code = code,
            retryable = code in RETRYABLE_CODES,
            rawMessage = error.message ?: "Tool '${tool.name}' failed with ${error::class.simpleName}.",
            sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
            knownSecrets = knownSecrets,
        )
        return CallbackChoice.Break(payload.toAdkErrorMap())
    }

    companion object {
        /** Tool error codes safe to retry in a bounded single-layer wrapper. */
        val RETRYABLE_CODES: Set<ToolErrorCode> = setOf(
            ToolErrorCode.RATE_LIMITED,
            ToolErrorCode.UPSTREAM_TIMEOUT,
            ToolErrorCode.UPSTREAM_5XX,
            ToolErrorCode.MCP_DISCONNECTED,
        )

        /** Maps an exception message to the closest structured [ToolErrorCode]. */
        fun classifyErrorCode(error: Throwable): ToolErrorCode {
            val msg = error.message.orEmpty().lowercase()
            return when {
                "401" in msg || "unauthorized" in msg || "403" in msg -> ToolErrorCode.AUTH_REJECTED
                "429" in msg || "rate limit" in msg -> ToolErrorCode.RATE_LIMITED
                "timeout" in msg || "timed out" in msg -> ToolErrorCode.UPSTREAM_TIMEOUT
                "blocked" in msg -> ToolErrorCode.TOOL_BLOCKED
                "connect" in msg || "refused" in msg || "disconnect" in msg -> ToolErrorCode.MCP_DISCONNECTED
                else -> ToolErrorCode.UPSTREAM_5XX
            }
        }
    }
}

/**
 * Executes a registered ADK [BaseTool] deterministically from a workflow node,
 * routing uncaught exceptions through [OnToolErrorCallback] and retrying only
 * retryable failures when the tool is not already retried by the HTTP transport.
 */
object DeterministicToolExecutor {
    /** Default bounded backoff for tool retries (3 total attempts, 200ms initial, 2s cap). */
    val DEFAULT_BACKOFF: BackoffConfig = BackoffConfig(maxAttempts = 3, initialDelayMs = 200L, maxDelayMs = 2_000L)

    /** Tools whose underlying HTTP client already performs bounded retries (skip wrapper retries). */
    val HTTP_RETRIED_TOOLS: Set<String> = setOf(GovTechLocalTools.TOOL_LOOKUP_USASPENDING)

    private val retryableCodeNames: Set<String> = GovTechToolErrorCallback.RETRYABLE_CODES.map { it.name }.toSet()

    /** Runs [tool] with [args] inside [context] and returns the unwrapped result map. */
    suspend fun execute(
        context: Context,
        tool: BaseTool,
        args: Map<String, Any?>,
        onToolError: OnToolErrorCallback,
        backoff: BackoffConfig = DEFAULT_BACKOFF,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        randomUnit: () -> Double = { Random.nextDouble() },
    ): Map<String, Any?> {
        val toolContext = ToolContext(context.invocationContext)
        val maxAttempts = if (tool.name in HTTP_RETRIED_TOOLS) 1 else backoff.maxAttempts
        var attempt = 0
        while (true) {
            attempt++
            val result = try {
                unwrapToolResult(tool.run(toolContext, args))
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                convertException(toolContext, tool, args, e, onToolError)
            } catch (e: Throwable) {
                convertException(toolContext, tool, args, e, onToolError)
            }
            if (attempt >= maxAttempts || !isRetryableResult(result)) return result
            delayFn(backoff.delayMillis(attempt, randomUnit))
        }
    }

    private suspend fun convertException(
        toolContext: ToolContext,
        tool: BaseTool,
        args: Map<String, Any?>,
        error: Throwable,
        onToolError: OnToolErrorCallback,
    ): Map<String, Any?> = when (val choice = onToolError.call(toolContext, tool, args, error)) {
        is CallbackChoice.Break -> choice.value
        else -> ToolErrorPayload.sanitized(
            code = GovTechToolErrorCallback.classifyErrorCode(error),
            retryable = false,
            rawMessage = error.message ?: "Tool execution failed.",
            sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
        ).toAdkErrorMap()
    }

    private fun isRetryableResult(result: Map<String, Any?>): Boolean {
        if (result[FunctionTool.ERROR_KEY] == null) return false
        if (result["retryable"] != true) return false
        val code = result["code"]?.toString() ?: return false
        return code in retryableCodeNames
    }

    private fun unwrapToolResult(raw: Any?): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        val outer = raw as? Map<String, Any?> ?: return mapOf("result" to raw)
        @Suppress("UNCHECKED_CAST")
        val nested = outer[BaseTool.RESULT_KEY] as? Map<String, Any?>
        return nested ?: outer
    }
}
