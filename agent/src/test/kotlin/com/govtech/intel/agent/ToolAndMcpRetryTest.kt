package com.govtech.intel.agent

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.Context
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.events.Event
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import com.govtech.intel.observability.McpCallSummary
import com.govtech.intel.resilience.BackoffConfig
import com.govtech.intel.storage.DocumentSearchPort
import com.govtech.intel.storage.SbirSearchPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolAndMcpRetryTest {
    private fun fakeContext(): Context {
        val agent = object : BaseAgent(name = "test", description = "test") {
            override fun runAsyncImpl(context: InvocationContext): Flow<Event> = emptyFlow()
            override fun runLiveImpl(context: InvocationContext): Flow<Event> = emptyFlow()
        }
        return Context(InvocationContext(Session(SessionKey("app", "u", "s")), RunConfig(), agent))
    }

    private fun fakeTool(name: String, block: suspend () -> Map<String, Any?>): BaseTool =
        object : BaseTool(name = name, description = "fake") {
            override fun declaration(): com.google.adk.kt.types.FunctionDeclaration? = null
            override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any = block()
        }

    @Test
    fun `DeterministicToolExecutor retries retryable errors, skips non-retryable and HTTP-retried tools, and rethrows cancellation`() = runTest {
        val ctx = fakeContext()
        val cb = GovTechToolErrorCallback()
        val backoff = BackoffConfig(maxAttempts = 3, initialDelayMs = 50L, maxDelayMs = 500L, jitter = 0.0)
        val delays = mutableListOf<Long>()

        // 1. Transient retryable failure recovers on attempt 3.
        var attempts = 0
        val okTool = fakeTool("custom_tool") {
            attempts++
            if (attempts < 3) {
                ToolErrorPayload.sanitized(ToolErrorCode.UPSTREAM_TIMEOUT, true, "timeout", SourceStatus.SOURCE_UNAVAILABLE).toAdkErrorMap()
            } else {
                mapOf("status" to "OK")
            }
        }
        val res = DeterministicToolExecutor.execute(ctx, okTool, emptyMap(), cb, backoff, delayFn = { delays.add(it) }, randomUnit = { 0.5 })
        assertEquals("OK", res["status"])
        assertEquals(3, attempts)
        assertEquals(listOf(50L, 100L), delays)

        // 2. Non-retryable error (AUTH_REJECTED) performs zero retries.
        var authAttempts = 0
        val authTool = fakeTool("custom_tool") {
            authAttempts++
            ToolErrorPayload.sanitized(ToolErrorCode.AUTH_REJECTED, false, "401", SourceStatus.SOURCE_UNAVAILABLE).toAdkErrorMap()
        }
        DeterministicToolExecutor.execute(ctx, authTool, emptyMap(), cb, backoff, delayFn = { error("no delay") })
        assertEquals(1, authAttempts)

        // 3. HTTP-retried tool (lookup_usaspending_awards) is NOT double-retried by DeterministicToolExecutor.
        var httpToolAttempts = 0
        val httpTool = fakeTool(GovTechLocalTools.TOOL_LOOKUP_USASPENDING) {
            httpToolAttempts++
            ToolErrorPayload.sanitized(ToolErrorCode.UPSTREAM_5XX, true, "503", SourceStatus.SOURCE_UNAVAILABLE).toAdkErrorMap()
        }
        DeterministicToolExecutor.execute(ctx, httpTool, emptyMap(), cb, backoff, delayFn = { error("no double retry") })
        assertEquals(1, httpToolAttempts)

        // 4. Cancellation propagates immediately.
        val cancelTool = fakeTool("custom_tool") { throw CancellationException("cancelled") }
        assertFailsWith<CancellationException> {
            DeterministicToolExecutor.execute(ctx, cancelTool, emptyMap(), cb, backoff)
        }
    }

    @Test
    fun `McpPatentClient retryOutcome recovers from transient disconnect and skips AUTH_REJECTED`() = runTest {
        val backoff = BackoffConfig(maxAttempts = 3, initialDelayMs = 25L, maxDelayMs = 200L, jitter = 0.0)
        var attempts = 0
        val recovered = McpPatentClient.retryOutcome(backoff, delayFn = { }) {
            attempts++
            if (attempts == 1) {
                McpLookupOutcome(
                    UsptoLookupResult.unavailable(),
                    ToolErrorPayload.sanitized(ToolErrorCode.MCP_DISCONNECTED, true, "disconnected", SourceStatus.SOURCE_UNAVAILABLE),
                    McpCallSummary("lookup_uspto_patents", "MCP_DISCONNECTED", 5),
                )
            } else {
                McpLookupOutcome(UsptoLookupResult.unavailable(SourceStatus.VERIFIED_ZERO), null, McpCallSummary("lookup_uspto_patents", "OK", 10))
            }
        }
        assertEquals(2, attempts)
        assertNull(recovered.errorPayload)

        var authCalls = 0
        val authFail = McpPatentClient.retryOutcome(backoff, delayFn = { error("no retry") }) {
            authCalls++
            McpLookupOutcome(
                UsptoLookupResult.unavailable(),
                ToolErrorPayload.sanitized(ToolErrorCode.AUTH_REJECTED, false, "401", SourceStatus.SOURCE_UNAVAILABLE),
                McpCallSummary("lookup_uspto_patents", "AUTH_REJECTED", 5),
            )
        }
        assertEquals(1, authCalls)
        assertEquals(ToolErrorCode.AUTH_REJECTED, authFail.errorPayload?.code)
    }

    @Test
    fun `query-time search degrades to keyword-only when embedding client fails`() = runTest {
        var receivedEmbedding: FloatArray? = floatArrayOf(1.0f)
        val failingEmbedder = object : EmbeddingClient {
            override val modelName = "m"
            override val dimensions = 4
            override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray> =
                throw RuntimeException("embedding service unavailable")
        }
        val tools = GovTechLocalTools(
            sbirSearch = SbirSearchPort { _, _, _ -> emptyList() },
            embeddingClient = failingEmbedder,
            usaSpendingLookup = object : UsaSpendingLookupPort {
                override suspend fun lookupVendor(dunsClean: String?, normalizedName: String, dbaAlias: String?, knownSbirContracts: Set<String>) =
                    UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
                override suspend fun searchNonSbirIncumbents(scope: ScopeSpec, excludeNormalizedNames: Set<String>, limit: Int) =
                    emptyList<NonSbirIncumbent>()
            },
            documentSearch = DocumentSearchPort { _, embedding, _, _ ->
                receivedEmbedding = embedding
                emptyList()
            },
        )
        val scopeJson = AppJson.withDefaults.encodeToString(ScopeSpec("sonar", "sonar", listOf("sonar")))
        val result = tools.searchDocuments(scopeJson)
        assertEquals("OK", result["status"])
        assertNull(receivedEmbedding)
        assertTrue(result["chunkCount"] == 0)
    }
}
