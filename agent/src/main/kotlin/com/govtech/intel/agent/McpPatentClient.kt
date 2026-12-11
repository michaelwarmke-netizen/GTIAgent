package com.govtech.intel.agent

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.ToolFilter
import com.google.adk.kt.tools.mcp.McpConnectionParameters
import com.google.adk.kt.tools.mcp.McpToolException
import com.google.adk.kt.tools.mcp.McpToolset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import com.govtech.intel.observability.McpCallSummary
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration

data class McpLookupOutcome(
    val result: UsptoLookupResult,
    val errorPayload: ToolErrorPayload? = null,
    val summary: McpCallSummary,
)

/**
 * ADK MCP client adapter ("gti-adk-mcp-client") connecting to gti-patent-mcp-server
 * over Streamable HTTP with Bearer-token header injection and ToolFilter.allowList.
 */
class McpPatentClient(
    private val serverUrl: String,
    private val accessTokenProvider: () -> String,
    private val allowedTools: Set<String> = setOf(TOOL_LOOKUP_USPTO),
    private val timeout: Duration = Duration.ofSeconds(15),
    private val readTimeout: Duration = Duration.ofSeconds(30),
    private val knownSecrets: Collection<String> = emptyList(),
    private val onCallRecorded: (McpCallSummary) -> Unit = {},
) : UsptoLookupPort, AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }

    val toolset: McpToolset = McpToolset.McpToolsetConfig(
        streamableHttpConnectionParams = McpConnectionParameters.StreamableHttp(
            url = serverUrl,
            timeout = timeout,
            readTimeout = readTimeout,
        ),
        toolFilter = ToolFilter.allowList(*allowedTools.toTypedArray()),
    ).toToolset(
        headerProvider = { _ ->
            val token = accessTokenProvider()
            if (token.isNotBlank()) mapOf("Authorization" to "Bearer $token") else emptyMap()
        },
    )

    suspend fun discoverAllowedTools(context: ReadonlyContext? = null): List<BaseTool> =
        toolset.getTools(context ?: createStandaloneToolContext())

    override suspend fun lookupVendor(normalizedName: String, dbaAlias: String?): UsptoLookupResult =
        lookupVendorDetailed(normalizedName, dbaAlias, toolContext = null).result

    suspend fun lookupVendorDetailed(
        normalizedName: String,
        dbaAlias: String?,
        toolContext: ToolContext? = null,
    ): McpLookupOutcome {
        val startNanos = System.nanoTime()
        val args = buildMap<String, Any?> {
            put("normalizedName", normalizedName)
            if (!dbaAlias.isNullOrBlank()) put("dbaAlias", dbaAlias)
        }

        val resolvedContext = toolContext ?: createStandaloneToolContext()
        val outcome = try {
            val tools = toolset.getTools(resolvedContext)
            val lookupTool = tools.firstOrNull { it.name == TOOL_LOOKUP_USPTO }
                ?: return recordOutcome(
                    startNanos = startNanos,
                    error = ToolErrorPayload.sanitized(
                        code = ToolErrorCode.TOOL_BLOCKED,
                        retryable = false,
                        rawMessage = "MCP tool '$TOOL_LOOKUP_USPTO' is not exposed or allowed by $CLIENT_NAME.",
                        sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                        knownSecrets = knownSecrets,
                    ),
                )

            val rawResponse = invokeTool(lookupTool, resolvedContext, args)
            parseMcpToolResponse(rawResponse, startNanos)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val errorPayload = classifyMcpException(e)
            recordOutcome(startNanos, errorPayload)
        }

        onCallRecorded(outcome.summary)
        return outcome
    }

    private suspend fun invokeTool(
        tool: BaseTool,
        toolContext: ToolContext?,
        args: Map<String, Any?>,
    ): Any? {
        val resolvedContext = toolContext ?: createStandaloneToolContext()
        return tool.run(resolvedContext, args)
    }

    private fun createStandaloneToolContext(): ToolContext {
        val placeholderAgent = object : BaseAgent(name = CLIENT_NAME, description = "Standalone MCP client context") {
            override fun runAsyncImpl(context: InvocationContext): Flow<Event> = emptyFlow()
            override fun runLiveImpl(context: InvocationContext): Flow<Event> = emptyFlow()
        }
        val invocationContext = InvocationContext(
            session = Session(key = SessionKey(CLIENT_NAME, "system", "mcp-standalone")),
            runConfig = RunConfig(),
            agent = placeholderAgent,
        )
        return ToolContext(invocationContext)
    }

    private fun parseMcpToolResponse(rawResponse: Any?, startNanos: Long): McpLookupOutcome {
        val latencyMs = (System.nanoTime() - startNanos) / 1_000_000
        val textContent = extractTextPayload(rawResponse)
        val isError = isErrorResponse(rawResponse)

        if (isError) {
            val parsedErr = textContent?.let { runCatching { json.decodeFromString<ToolErrorPayload>(it) }.getOrNull() }
                ?: ToolErrorPayload.sanitized(
                    code = ToolErrorCode.UPSTREAM_5XX,
                    retryable = true,
                    rawMessage = textContent ?: "MCP tool returned an error response.",
                    sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                    knownSecrets = knownSecrets,
                )
            return McpLookupOutcome(
                result = unavailableResult(),
                errorPayload = parsedErr,
                summary = McpCallSummary(TOOL_LOOKUP_USPTO, parsedErr.code.name, latencyMs),
            )
        }

        val parsed = textContent?.let { runCatching { json.decodeFromString<UsptoLookupResult>(it) }.getOrNull() }
        if (parsed == null) {
            val err = ToolErrorPayload.sanitized(
                code = ToolErrorCode.UPSTREAM_5XX,
                retryable = false,
                rawMessage = "Could not deserialize UsptoLookupResult from MCP response.",
                sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                knownSecrets = knownSecrets,
            )
            return McpLookupOutcome(
                result = unavailableResult(),
                errorPayload = err,
                summary = McpCallSummary(TOOL_LOOKUP_USPTO, err.code.name, latencyMs),
            )
        }

        return McpLookupOutcome(
            result = parsed,
            errorPayload = null,
            summary = McpCallSummary(TOOL_LOOKUP_USPTO, parsed.ipSummary.sourceStatus.name, latencyMs),
        )
    }

    private fun isErrorResponse(rawResponse: Any?): Boolean {
        val map = rawResponse as? Map<*, *> ?: return false
        val flag = map["isError"] ?: map["is_error"]
        return flag == true || flag?.toString().equals("true", ignoreCase = true)
    }

    private fun extractTextPayload(rawResponse: Any?): String? {
        if (rawResponse is String) return rawResponse
        val map = rawResponse as? Map<*, *> ?: return rawResponse?.toString()
        val content = map["content"]
        return when (content) {
            is List<*> -> content.firstNotNullOfOrNull { item ->
                when (item) {
                    is Map<*, *> -> item["text"]?.toString()
                    is JsonObject -> item["text"]?.jsonPrimitive?.contentOrNull
                    else -> item?.toString()
                }
            }
            is JsonArray -> content.firstNotNullOfOrNull { elem ->
                (elem as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
            }
            is String -> content
            else -> map["result"]?.toString()
        }
    }

    private fun classifyMcpException(error: Throwable): ToolErrorPayload {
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
        return ToolErrorPayload.sanitized(
            code = code,
            retryable = code == ToolErrorCode.MCP_DISCONNECTED || code == ToolErrorCode.UPSTREAM_TIMEOUT,
            rawMessage = fullMessage.ifBlank { "MCP call to $TOOL_LOOKUP_USPTO failed." },
            sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
            knownSecrets = knownSecrets,
        )
    }

    private fun recordOutcome(startNanos: Long, error: ToolErrorPayload): McpLookupOutcome {
        val latencyMs = (System.nanoTime() - startNanos) / 1_000_000
        return McpLookupOutcome(
            result = unavailableResult(),
            errorPayload = error,
            summary = McpCallSummary(TOOL_LOOKUP_USPTO, error.code.name, latencyMs),
        )
    }

    private fun unavailableResult(): UsptoLookupResult = UsptoLookupResult(
        ipSummary = IpSummary(
            sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
            matchConfidence = MatchConfidence.UNRESOLVED,
        ),
        citations = emptyList(),
    )

    override fun close() {
        runCatching { toolset.close() }
    }

    companion object {
        const val CLIENT_NAME = "gti-adk-mcp-client"
        const val TOOL_LOOKUP_USPTO = "lookup_uspto_patents"
    }
}
