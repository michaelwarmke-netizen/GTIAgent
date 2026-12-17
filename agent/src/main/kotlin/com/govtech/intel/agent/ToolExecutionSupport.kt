/**
 * ADK tool-execution wrapper and error callback that convert uncaught tool
 * exceptions into sanitized, secret-redacted error payloads.
 */
package com.govtech.intel.agent

import com.google.adk.kt.agents.Context
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import kotlinx.coroutines.CancellationException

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
        private val RETRYABLE_CODES = setOf(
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
 * routing uncaught exceptions through [OnToolErrorCallback].
 */
object DeterministicToolExecutor {
    /** Runs [tool] with [args] inside [context] and returns the unwrapped result map. */
    suspend fun execute(
        context: Context,
        tool: BaseTool,
        args: Map<String, Any?>,
        onToolError: OnToolErrorCallback,
    ): Map<String, Any?> {
        val toolContext = ToolContext(context.invocationContext)
        return try {
            unwrapToolResult(tool.run(toolContext, args))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            when (val choice = onToolError.call(toolContext, tool, args, e)) {
                is CallbackChoice.Break -> choice.value
                else -> ToolErrorPayload.sanitized(
                    code = GovTechToolErrorCallback.classifyErrorCode(e),
                    retryable = false,
                    rawMessage = e.message ?: "Tool execution failed.",
                    sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                ).toAdkErrorMap()
            }
        }
    }

    private fun unwrapToolResult(raw: Any?): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        val outer = raw as? Map<String, Any?> ?: return mapOf("result" to raw)
        @Suppress("UNCHECKED_CAST")
        val nested = outer[BaseTool.RESULT_KEY] as? Map<String, Any?>
        return nested ?: outer
    }
}
