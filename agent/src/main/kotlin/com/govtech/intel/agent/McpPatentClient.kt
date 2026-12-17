/**
 * ADK Model Context Protocol (MCP) client adapter that queries the standalone
 * patent server over Streamable HTTP with bearer-token injection and tool allow-listing.
 */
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
import com.google.adk.kt.tools.mcp.McpToolset
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import com.govtech.intel.observability.McpCallSummary
import com.govtech.intel.resilience.BackoffConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.time.Duration
import kotlin.random.Random

/** Detailed MCP call result pairing the domain [result] with optional error and latency metadata. */
data class McpLookupOutcome(
    val result: UsptoLookupResult,
    val errorPayload: ToolErrorPayload? = null,
    val summary: McpCallSummary,
)

/** Optional extension of [UsptoLookupPort] for adapters that report per-call MCP telemetry. */
interface DetailedUsptoLookupPort : UsptoLookupPort {
    /** Performs a USPTO lookup using the supplied [toolContext] and returns a detailed outcome. */
    suspend fun lookupVendorDetailed(
        normalizedName: String,
        dbaAlias: String?,
        toolContext: ToolContext? = null,
    ): McpLookupOutcome
}

/**
 * Connects to `gti-patent-mcp-server` over Streamable HTTP with `ToolFilter.allowList`.
 */
class McpPatentClient(
    private val serverUrl: String,
    private val accessTokenProvider: () -> String,
    private val allowedTools: Set<String> = setOf(TOOL_LOOKUP_USPTO),
    private val timeout: Duration = Duration.ofSeconds(15),
    private val readTimeout: Duration = Duration.ofSeconds(30),
    knownSecrets: Collection<String> = emptyList(),
    private val onCallRecorded: (McpCallSummary) -> Unit = {},
    private val backoff: BackoffConfig = DEFAULT_BACKOFF,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val randomUnit: () -> Double = { Random.nextDouble() },
) : DetailedUsptoLookupPort, AutoCloseable {
    private val parser = McpResponseParser(knownSecrets)

    /** Underlying ADK MCP toolset configured with bearer-token headers and tool allow-list. */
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

    /** Returns the subset of server tools permitted by [allowedTools]. */
    suspend fun discoverAllowedTools(context: ReadonlyContext? = null): List<BaseTool> =
        toolset.getTools(context ?: createStandaloneToolContext())

    override suspend fun lookupVendor(normalizedName: String, dbaAlias: String?): UsptoLookupResult =
        lookupVendorDetailed(normalizedName, dbaAlias, toolContext = null).result

    override suspend fun lookupVendorDetailed(
        normalizedName: String,
        dbaAlias: String?,
        toolContext: ToolContext?,
    ): McpLookupOutcome {
        val startNanos = System.nanoTime()
        val args = buildMap<String, Any?> {
            put("normalizedName", normalizedName)
            if (!dbaAlias.isNullOrBlank()) put("dbaAlias", dbaAlias)
        }
        val resolvedContext = toolContext ?: createStandaloneToolContext()

        val outcome = retryOutcome(backoff, delayFn, randomUnit) {
            try {
                val lookupTool = toolset.getTools(resolvedContext).firstOrNull { it.name == TOOL_LOOKUP_USPTO }
                if (lookupTool == null) {
                    val err = parser.sanitized(
                        ToolErrorCode.TOOL_BLOCKED,
                        false,
                        "MCP tool '$TOOL_LOOKUP_USPTO' is not exposed or allowed by $CLIENT_NAME.",
                    )
                    parser.failureOutcome(elapsedMs(startNanos), err)
                } else {
                    parser.parse(lookupTool.run(resolvedContext, args), elapsedMs(startNanos))
                }
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                parser.failureOutcome(elapsedMs(startNanos), parser.classifyException(e))
            } catch (e: Throwable) {
                parser.failureOutcome(elapsedMs(startNanos), parser.classifyException(e))
            }
        }

        if (outcome.errorPayload?.code != ToolErrorCode.TOOL_BLOCKED) {
            onCallRecorded(outcome.summary)
        }
        return outcome
    }

    override fun close() {
        runCatching { toolset.close() }
    }

    private fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000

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

    companion object {
        /** Identifier reported by this MCP client in logs and standalone contexts. */
        const val CLIENT_NAME = "gti-adk-mcp-client"

        /** Remote MCP tool name invoked for USPTO patent lookups. */
        const val TOOL_LOOKUP_USPTO = "lookup_uspto_patents"

        /** Default bounded retry policy for transient MCP transport/upstream errors. */
        val DEFAULT_BACKOFF: BackoffConfig = BackoffConfig(maxAttempts = 3, initialDelayMs = 250L, maxDelayMs = 2_000L)

        internal suspend fun retryOutcome(
            backoff: BackoffConfig = DEFAULT_BACKOFF,
            delayFn: suspend (Long) -> Unit = { delay(it) },
            randomUnit: () -> Double = { Random.nextDouble() },
            attemptFn: suspend () -> McpLookupOutcome,
        ): McpLookupOutcome {
            var attempt = 0
            while (true) {
                attempt++
                val outcome = attemptFn()
                val err = outcome.errorPayload
                val shouldRetry = err != null && err.retryable && err.code in GovTechToolErrorCallback.RETRYABLE_CODES
                if (attempt >= backoff.maxAttempts || !shouldRetry) return outcome
                delayFn(backoff.delayMillis(attempt, randomUnit))
            }
        }
    }
}
