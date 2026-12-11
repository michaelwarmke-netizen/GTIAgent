package com.govtech.intel.agent

import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.mcp.McpCallerPrincipal
import com.govtech.intel.mcp.PatentMcpServer
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.Dossier
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.SpendSummary
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.VerifiedCitation
import com.govtech.intel.storage.SbirSearchPort
import com.govtech.intel.storage.SbirVendorMatch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Live local MCP verification suite (`./gradlew mcpVerify` and `./gradlew check`).
 *
 * Runs against a real local `gti-patent-mcp-server` Ktor Streamable HTTP instance on localhost
 * with Bearer-token authentication, capturing Evidence 1 (live discovery & call) and Evidence 2
 * (server disconnect, blocked admin action, and disabled access token).
 */
@Tag("mcp-verify")
class McpSecurityVerificationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    @Test
    fun `evidence 1 - live MCP tools list, client allowlist filtering, healthz, and Streamable HTTP tools call`() = runBlocking {
        val token = "mcp-verify-live-token-001"
        val server = PatentMcpServer.start(
            port = 0,
            usptoLookup = sampleUsptoLookup(),
            tokenValidator = PatentMcpServer.staticTokenValidator(accessTokenProvider = { token }),
            knownSecrets = listOf(token),
        )

        try {
            val mcpUrl = server.mcpUrl()

            // 1. Verify /healthz probe
            val healthResp = httpClient.send(
                HttpRequest.newBuilder(URI.create(server.healthzUrl())).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, healthResp.statusCode())
            assertTrue(healthResp.body().contains("gti-patent-mcp-server"))

            // 2. Verify raw server tools/list exposes both lookup_uspto_patents and purge_patent_cache
            val listResp = postJsonRpc(
                url = mcpUrl,
                bearerToken = token,
                body = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""",
            )
            assertEquals(200, listResp.statusCode(), "Expected 200 for authenticated tools/list, body=${listResp.body()}")
            assertTrue(listResp.body().contains("lookup_uspto_patents"), "Server must expose lookup_uspto_patents")
            assertTrue(listResp.body().contains("purge_patent_cache"), "Server must expose admin tool purge_patent_cache")

            // 3. Verify ADK McpToolset client allowlist filters out purge_patent_cache
            McpPatentClient(
                serverUrl = mcpUrl,
                accessTokenProvider = { token },
                knownSecrets = listOf(token),
            ).use { client ->
                val allowedTools = client.discoverAllowedTools()
                assertEquals(listOf("lookup_uspto_patents"), allowedTools.map { it.name })

                // 4. Verify live tools/call through ADK McpToolset
                val outcome = client.lookupVendorDetailed("starlight autonomy systems", null)
                assertNull(outcome.errorPayload, "Expected live MCP call to succeed, got ${outcome.errorPayload}")
                assertEquals(SourceStatus.VERIFIED_MATCH, outcome.result.ipSummary.sourceStatus)
                assertEquals(2, outcome.result.ipSummary.activeGrantedPatents)
                assertEquals("11450200", outcome.result.citations.single().identifier)

                println("[MCP-EVIDENCE-1] server=${PatentMcpServer.SERVER_NAME} client=${McpPatentClient.CLIENT_NAME} " +
                    "serverTools=[lookup_uspto_patents, purge_patent_cache] clientAllowedTools=${allowedTools.map { it.name }} " +
                    "callOutcome=${outcome.summary.outcomeCode} latencyMs=${outcome.summary.latencyMs}")
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `evidence 2a - server disconnect after live call normalizes to MCP_DISCONNECTED and degrades workflow gracefully`() = runBlocking {
        val token = "mcp-verify-disconnect-token-002"
        val server = PatentMcpServer.start(
            port = 0,
            usptoLookup = sampleUsptoLookup(),
            tokenValidator = PatentMcpServer.staticTokenValidator(accessTokenProvider = { token }),
            knownSecrets = listOf(token),
        )
        val mcpUrl = server.mcpUrl()

        McpPatentClient(
            serverUrl = mcpUrl,
            accessTokenProvider = { token },
            timeout = Duration.ofSeconds(3),
            readTimeout = Duration.ofSeconds(3),
            knownSecrets = listOf(token),
        ).use { client ->
            // Verify live call succeeds while server is up
            val liveOutcome = client.lookupVendorDetailed("starlight autonomy systems", null)
            assertEquals(SourceStatus.VERIFIED_MATCH, liveOutcome.result.ipSummary.sourceStatus)

            // Stop server to simulate real disconnect
            server.stop()

            // Invoke tool again against stopped server
            val disconnectedOutcome = client.lookupVendorDetailed("starlight autonomy systems", null)
            val disconnectErr = disconnectedOutcome.errorPayload
            assertNotNull(disconnectErr, "Expected ToolErrorPayload after server disconnect")
            assertEquals(ToolErrorCode.MCP_DISCONNECTED, disconnectErr.code)
            assertEquals(SourceStatus.SOURCE_UNAVAILABLE, disconnectedOutcome.result.ipSummary.sourceStatus)
            assertFalse(disconnectErr.message.contains(token))

            // Verify end-to-end workflow degrades gracefully without crashing
            val deps = WorkflowDependencies(
                intakeLlm = IntakeLlmPort { ScopeSpec("Edge optical nav", "edge optical nav", listOf("optical"), inScope = true) },
                sbirSearch = SbirSearchPort { _, _, _ -> listOf(sampleSbirVendor()) },
                embeddingClient = null,
                usptoLookup = client,
                usaSpendingLookup = emptySpendPort(),
                synthesizerLlm = SynthesizerLlmPort.fromMarkdown { _, _, _, _ ->
                    "# Dossier\nVerified [SBIR:FA8649-25-C-0102] ($1.50M); USPTO unavailable."
                },
                today = LocalDate.of(2026, 12, 10),
                skipHitl = true,
            )
            val app = GovTechWorkflowFactory.createApp(deps, appName = "mcp-disconnect-test")
            val runner = InMemoryRunner(app)
            val key = SessionKey("mcp-disconnect-test", "u1", "sess-disconnect")
            runner.sessionService.createSession(key)

            runner.runAsync(key.userId, key.id!!, newMessage = Content.fromText("user", "Edge optical nav")).toList()
            val dossier = json.decodeFromString<Dossier>(runner.sessionService.getSession(key)!!.state[SessionKeys.DOSSIER_JSON].toString())
            assertEquals(SourceStatus.SOURCE_UNAVAILABLE, dossier.dataCompletenessSummary.usptoStatus)
            assertNotNull(dossier.dataCompletenessSummary.bannerMessage)

            println("[MCP-EVIDENCE-2A] disconnectErrorCode=${disconnectErr.code} " +
                "workflowUsptoStatus=${dossier.dataCompletenessSummary.usptoStatus} bannerPresent=true")
        }
    }

    @Test
    fun `evidence 2b - blocked admin action purge_patent_cache is hidden by client allowlist and rejected by server`() = runBlocking {
        val standardToken = "mcp-verify-standard-token-003"
        val purgeInvocations = AtomicInteger(0)
        val server = PatentMcpServer.start(
            port = 0,
            usptoLookup = sampleUsptoLookup(),
            onPurgeCache = { purgeInvocations.incrementAndGet() },
            tokenValidator = PatentMcpServer.staticTokenValidator(accessTokenProvider = { standardToken }),
            knownSecrets = listOf(standardToken),
        )

        try {
            val mcpUrl = server.mcpUrl()

            // Layer 1 (client): ToolFilter.allowList hides purge_patent_cache
            McpPatentClient(
                serverUrl = mcpUrl,
                accessTokenProvider = { standardToken },
                knownSecrets = listOf(standardToken),
            ).use { client ->
                val allowed = client.discoverAllowedTools().map { it.name }
                assertFalse("purge_patent_cache" in allowed, "Client ToolFilter must block purge_patent_cache")
            }

            // Layer 2 (server): Direct JSON-RPC tools/call to purge_patent_cache with standard token is rejected with TOOL_BLOCKED
            val directCallResp = postJsonRpc(
                url = mcpUrl,
                bearerToken = standardToken,
                body = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"purge_patent_cache","arguments":{"reason":"unauthorized test"}}}""",
            )
            assertEquals(200, directCallResp.statusCode())
            assertTrue(directCallResp.body().contains("TOOL_BLOCKED"), "Expected TOOL_BLOCKED in response: ${directCallResp.body()}")
            assertTrue(directCallResp.body().contains("\"isError\":true"), "Expected isError=true in response: ${directCallResp.body()}")
            assertEquals(0, purgeInvocations.get(), "Cache purge handler must not execute for non-admin caller")

            println("[MCP-EVIDENCE-2B] clientHidden=true serverRejected=TOOL_BLOCKED purgeInvocations=${purgeInvocations.get()}")
        } finally {
            server.stop()
        }
    }

    @Test
    fun `evidence 2c - disabled access token returns HTTP 401 and normalizes to AUTH_REJECTED`() = runBlocking {
        val token = "mcp-verify-revoked-secret-token-004"
        val tokenActive = AtomicBoolean(true)

        val server = PatentMcpServer.start(
            port = 0,
            usptoLookup = sampleUsptoLookup(),
            tokenValidator = { candidate ->
                if (tokenActive.get() && candidate == token) {
                    McpCallerPrincipal(subject = "gti-adk-mcp-client", isAdmin = false)
                } else {
                    null
                }
            },
            knownSecrets = listOf(token),
        )

        try {
            val mcpUrl = server.mcpUrl()

            // 1. Verify active token succeeds
            val okResp = postJsonRpc(
                url = mcpUrl,
                bearerToken = token,
                body = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""",
            )
            assertEquals(200, okResp.statusCode())

            // 2. Disable / revoke token
            tokenActive.set(false)

            // 3. Direct HTTP request receives 401 Unauthorized
            val unauthorizedResp = postJsonRpc(
                url = mcpUrl,
                bearerToken = token,
                body = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""",
            )
            assertEquals(401, unauthorizedResp.statusCode(), "Disabled token must return HTTP 401 Unauthorized")

            // 4. ADK McpPatentClient normalizes 401 into AUTH_REJECTED / SOURCE_UNAVAILABLE without leaking token
            McpPatentClient(
                serverUrl = mcpUrl,
                accessTokenProvider = { token },
                timeout = Duration.ofSeconds(3),
                readTimeout = Duration.ofSeconds(3),
                knownSecrets = listOf(token),
            ).use { client ->
                val outcome = client.lookupVendorDetailed("starlight autonomy systems", null)
                val authErr = outcome.errorPayload
                assertNotNull(authErr, "Expected ToolErrorPayload for disabled token")
                assertEquals(ToolErrorCode.AUTH_REJECTED, authErr.code)
                assertEquals(SourceStatus.SOURCE_UNAVAILABLE, outcome.result.ipSummary.sourceStatus)
                assertFalse(authErr.message.contains(token), "Error message must never leak bearer token")

                println("[MCP-EVIDENCE-2C] httpStatus=${unauthorizedResp.statusCode()} " +
                    "clientErrorCode=${authErr.code} sourceStatus=${outcome.result.ipSummary.sourceStatus}")
            }
        } finally {
            server.stop()
        }
    }

    private fun postJsonRpc(url: String, bearerToken: String, body: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer $bearerToken")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun sampleUsptoLookup(): UsptoLookupPort = UsptoLookupPort { _, _ ->
        UsptoLookupResult(
            ipSummary = IpSummary(
                activeGrantedPatents = 2,
                expiredGrantedPatents = 0,
                pendingApplications = 1,
                sourceStatus = SourceStatus.VERIFIED_MATCH,
                matchConfidence = MatchConfidence.HIGH,
            ),
            citations = listOf(VerifiedCitation(CitationSource.USPTO, "11450200", "Low-SWaP Optical Odometry Engine")),
        )
    }

    private fun sampleSbirVendor() = SbirVendorMatch(
        vendorKey = "duns:081315312",
        canonicalName = "Starlight Autonomy Systems, Inc.",
        dunsClean = "081315312",
        aliases = listOf("starlight autonomy systems"),
        totalSbirAwards = 3,
        phase1Count = 2,
        phase2Count = 1,
        totalSbirDollars = 1_750_000.0,
        latestPhase2EndDate = "2027-03-01",
        latestPhase2AwardYear = 2025,
        relevanceScore = 0.95,
        citations = listOf(VerifiedCitation(CitationSource.SBIR, "FA8649-25-C-0102", "Optical Nav II", 1_500_000.0)),
    )

    private fun emptySpendPort() = object : UsaSpendingLookupPort {
        override suspend fun lookupVendor(dunsClean: String?, normalizedName: String, dbaAlias: String?, knownSbirContracts: Set<String>) =
            UsaSpendingLookupResult(null, SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
        override suspend fun searchNonSbirIncumbents(scope: ScopeSpec, excludeNormalizedNames: Set<String>, limit: Int) =
            emptyList<NonSbirIncumbent>()
    }
}
