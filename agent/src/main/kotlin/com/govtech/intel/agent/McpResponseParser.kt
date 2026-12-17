/**
 * Parses raw MCP tool responses and classifies transport or authorization
 * exceptions into structured [McpLookupOutcome] records.
 */
package com.govtech.intel.agent

import com.google.adk.kt.tools.mcp.McpToolException
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import com.govtech.intel.observability.McpCallSummary
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal class McpResponseParser(
    private val knownSecrets: Collection<String>,
) {
    fun parse(rawResponse: Any?, latencyMs: Long): McpLookupOutcome {
        val textContent = extractTextPayload(rawResponse)
        if (isErrorResponse(rawResponse)) {
            val err = textContent?.let { runCatching { AppJson.default.decodeFromString<ToolErrorPayload>(it) }.getOrNull() }
                ?: sanitized(ToolErrorCode.UPSTREAM_5XX, true, textContent ?: "MCP tool returned an error response.")
            return failureOutcome(latencyMs, err)
        }

        val parsed = textContent?.let { runCatching { AppJson.default.decodeFromString<UsptoLookupResult>(it) }.getOrNull() }
            ?: return failureOutcome(
                latencyMs,
                sanitized(ToolErrorCode.UPSTREAM_5XX, false, "Could not deserialize UsptoLookupResult from MCP response."),
            )

        return McpLookupOutcome(
            result = parsed,
            errorPayload = null,
            summary = McpCallSummary(McpPatentClient.TOOL_LOOKUP_USPTO, parsed.ipSummary.sourceStatus.name, latencyMs),
        )
    }

    fun classifyException(error: Throwable): ToolErrorPayload {
        val causeChain = generateSequence(error) { it.cause }.toList()
        val fullMessage = causeChain.mapNotNull { it.message }.joinToString(" | ")
        val classNames = causeChain.mapNotNull { it::class.simpleName }.joinToString(" | ")
        val lower = "$fullMessage $classNames".lowercase()

        val code = when {
            "401" in lower || "unauthorized" in lower || "403" in lower ||
                "authorization" in lower || "mcpserverrejected" in lower -> ToolErrorCode.AUTH_REJECTED
            error is McpToolException -> ToolErrorCode.MCP_DISCONNECTED
            "connect" in lower || "refused" in lower || "closed" in lower || "reset" in lower -> ToolErrorCode.MCP_DISCONNECTED
            "timeout" in lower || "timed out" in lower -> ToolErrorCode.UPSTREAM_TIMEOUT
            else -> ToolErrorCode.MCP_DISCONNECTED
        }
        return sanitized(
            code = code,
            retryable = code == ToolErrorCode.MCP_DISCONNECTED || code == ToolErrorCode.UPSTREAM_TIMEOUT,
            message = fullMessage.ifBlank { "MCP call to ${McpPatentClient.TOOL_LOOKUP_USPTO} failed." },
        )
    }

    fun failureOutcome(latencyMs: Long, error: ToolErrorPayload): McpLookupOutcome =
        McpLookupOutcome(
            result = UsptoLookupResult.unavailable(),
            errorPayload = error,
            summary = McpCallSummary(McpPatentClient.TOOL_LOOKUP_USPTO, error.code.name, latencyMs),
        )

    fun sanitized(code: ToolErrorCode, retryable: Boolean, message: String): ToolErrorPayload =
        ToolErrorPayload.sanitized(code, retryable, message, SourceStatus.SOURCE_UNAVAILABLE, knownSecrets)

    private fun isErrorResponse(rawResponse: Any?): Boolean {
        val map = rawResponse as? Map<*, *> ?: return false
        val flag = map["isError"] ?: map["is_error"]
        return flag == true || flag?.toString().equals("true", ignoreCase = true)
    }

    private fun extractTextPayload(rawResponse: Any?): String? {
        if (rawResponse is String) return rawResponse
        val map = rawResponse as? Map<*, *> ?: return rawResponse?.toString()
        return when (val content = map["content"]) {
            is List<*> -> content.firstNotNullOfOrNull { item ->
                when (item) {
                    is Map<*, *> -> item["text"]?.toString()
                    is JsonObject -> item["text"]?.jsonPrimitive?.contentOrNull
                    else -> item?.toString()
                }
            }
            is JsonArray -> content.firstNotNullOfOrNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }
            is String -> content
            else -> map["result"]?.toString()
        }
    }
}
