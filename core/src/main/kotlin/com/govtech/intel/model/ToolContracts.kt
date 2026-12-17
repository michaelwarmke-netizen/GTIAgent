/**
 * Structured, secret-redacted error contract returned by local ADK tools
 * and the standalone MCP patent server when an invocation fails.
 */
package com.govtech.intel.model

import com.govtech.intel.security.SecretRedactor
import kotlinx.serialization.Serializable

@Serializable
enum class ToolErrorCode {
    RATE_LIMITED,
    UPSTREAM_TIMEOUT,
    UPSTREAM_5XX,
    AUTH_REJECTED,
    MCP_DISCONNECTED,
    TOOL_BLOCKED,
    INVALID_INPUT,
}

@Serializable
data class ToolErrorPayload(
    val code: ToolErrorCode,
    val retryable: Boolean,
    val message: String,
    val sourceStatus: SourceStatus,
) {
    fun toAdkErrorMap(): Map<String, Any?> = mapOf(
        "error" to message,
        "code" to code.name,
        "retryable" to retryable,
        "sourceStatus" to sourceStatus.name,
    )

    companion object {
        fun sanitized(
            code: ToolErrorCode,
            retryable: Boolean,
            rawMessage: String,
            sourceStatus: SourceStatus,
            knownSecrets: Collection<String> = emptyList(),
        ): ToolErrorPayload = ToolErrorPayload(
            code = code,
            retryable = retryable,
            message = SecretRedactor.redact(rawMessage, knownSecrets).take(300),
            sourceStatus = sourceStatus,
        )
    }
}
