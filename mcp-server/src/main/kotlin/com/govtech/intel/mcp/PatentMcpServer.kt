package com.govtech.intel.mcp

import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class McpCallerPrincipal(
    val subject: String,
    val isAdmin: Boolean = false,
)

class PatentMcpServerHandle(
    private val engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>,
    private val host: String,
) : AutoCloseable {
    suspend fun actualPort(): Int = engine.engine.resolvedConnectors().first().port

    suspend fun mcpUrl(): String = "http://$host:${actualPort()}/mcp"

    suspend fun healthzUrl(): String = "http://$host:${actualPort()}/healthz"

    fun stop() {
        engine.stop(gracePeriodMillis = 250, timeoutMillis = 1_000)
    }

    override fun close() = stop()
}

object PatentMcpServer {
    const val SERVER_NAME = "gti-patent-mcp-server"
    const val SERVER_VERSION = "1.0.0"
    const val TOOL_LOOKUP_USPTO = "lookup_uspto_patents"
    const val TOOL_PURGE_CACHE = "purge_patent_cache"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun start(
        port: Int = 8081,
        host: String = "127.0.0.1",
        usptoLookup: UsptoLookupPort,
        onPurgeCache: suspend () -> Int = { 0 },
        tokenValidator: (String) -> McpCallerPrincipal?,
        knownSecrets: Collection<String> = emptyList(),
        wait: Boolean = false,
    ): PatentMcpServerHandle {
        val engine = embeddedServer(Netty, port = port, host = host) {
            configurePatentMcpModule(
                usptoLookup = usptoLookup,
                onPurgeCache = onPurgeCache,
                tokenValidator = tokenValidator,
                knownSecrets = knownSecrets,
            )
        }
        engine.start(wait = wait)
        return PatentMcpServerHandle(engine, host)
    }

    fun staticTokenValidator(
        accessTokenProvider: () -> String,
        adminTokenProvider: () -> String = { "" },
    ): (String) -> McpCallerPrincipal? = { candidate ->
        val expectedUser = accessTokenProvider()
        val expectedAdmin = adminTokenProvider()
        when {
            expectedAdmin.isNotBlank() && constantTimeEquals(candidate, expectedAdmin) ->
                McpCallerPrincipal(subject = "mcp-admin", isAdmin = true)
            expectedUser.isNotBlank() && constantTimeEquals(candidate, expectedUser) ->
                McpCallerPrincipal(subject = "gti-adk-mcp-client", isAdmin = false)
            else -> null
        }
    }

    private val mcpPrincipalKey = AttributeKey<McpCallerPrincipal>("gti_mcp_caller_principal")

    private fun Application.configurePatentMcpModule(
        usptoLookup: UsptoLookupPort,
        onPurgeCache: suspend () -> Int,
        tokenValidator: (String) -> McpCallerPrincipal?,
        knownSecrets: Collection<String>,
    ) {
        install(Authentication) {
            bearer("mcp-auth") {
                realm = SERVER_NAME
                authenticate { credential ->
                    tokenValidator(credential.token)
                }
            }
        }

        // Enforce Bearer authentication on /mcp before mcpStatelessStreamableHttp handles the request,
        // keeping /healthz open for Cloud Run loopback probes.
        intercept(ApplicationCallPipeline.Plugins) {
            if (!call.request.path().startsWith("/mcp")) return@intercept
            val authHeader = call.request.headers[HttpHeaders.Authorization].orEmpty()
            val bearerPrefix = "Bearer "
            val token = if (authHeader.startsWith(bearerPrefix, ignoreCase = true)) {
                authHeader.substring(bearerPrefix.length).trim()
            } else {
                ""
            }
            val principal = token.takeIf { it.isNotEmpty() }?.let(tokenValidator)
            if (principal == null) {
                call.response.header(HttpHeaders.WWWAuthenticate, """Bearer realm="$SERVER_NAME"""")
                call.respondText(
                    text = """{"error":"Unauthorized: missing, invalid, or disabled MCP bearer token."}""",
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.Unauthorized,
                )
                finish()
                return@intercept
            }
            call.attributes.put(mcpPrincipalKey, principal)
        }

        routing {
            get("/healthz") {
                call.respondText(
                    text = """{"status":"ok","service":"$SERVER_NAME"}""",
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.OK,
                )
            }
        }

        mcpStatelessStreamableHttp(path = "/mcp") {
            val principal = call.attributes[mcpPrincipalKey]
            buildMcpServer(
                principal = principal,
                usptoLookup = usptoLookup,
                onPurgeCache = onPurgeCache,
                knownSecrets = knownSecrets,
            )
        }
    }

    private fun buildMcpServer(
        principal: McpCallerPrincipal,
        usptoLookup: UsptoLookupPort,
        onPurgeCache: suspend () -> Int,
        knownSecrets: Collection<String>,
    ): Server {
        val server = Server(
            serverInfo = Implementation(name = SERVER_NAME, version = SERVER_VERSION),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false),
                ),
            ),
        )

        server.addTool(
            name = TOOL_LOOKUP_USPTO,
            description = "Looks up active granted, expired, and pending U.S. patent records for a company " +
                "from the USPTO Open Data Portal (ODP) using rate-limited, 14-day-cached requests.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("normalizedName") {
                        put("type", "string")
                        put("description", "Normalized legal company name to search in USPTO applicant and assignee fields.")
                    }
                    putJsonObject("dbaAlias") {
                        put("type", "string")
                        put("description", "Optional DBA or alternate company alias to include in the USPTO search.")
                    }
                },
                required = listOf("normalizedName"),
            ),
        ) { request ->
            val args = request.arguments
            val normalizedName = args?.get("normalizedName")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val dbaAlias = args?.get("dbaAlias")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

            if (normalizedName.isEmpty()) {
                val payload = ToolErrorPayload.sanitized(
                    code = ToolErrorCode.INVALID_INPUT,
                    retryable = false,
                    rawMessage = "Parameter 'normalizedName' must be a non-empty string.",
                    sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                    knownSecrets = knownSecrets,
                )
                return@addTool CallToolResult(
                    content = listOf(TextContent(json.encodeToString(payload))),
                    isError = true,
                )
            }

            runCatching {
                val result = usptoLookup.lookupVendor(normalizedName, dbaAlias)
                CallToolResult(
                    content = listOf(TextContent(json.encodeToString(result))),
                    isError = false,
                )
            }.getOrElse { error ->
                val payload = ToolErrorPayload.sanitized(
                    code = ToolErrorCode.UPSTREAM_5XX,
                    retryable = true,
                    rawMessage = error.message ?: "USPTO patent lookup failed.",
                    sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                    knownSecrets = knownSecrets,
                )
                CallToolResult(
                    content = listOf(TextContent(json.encodeToString(payload))),
                    isError = true,
                )
            }
        }

        server.addTool(
            name = TOOL_PURGE_CACHE,
            description = "Administrative tool that purges cached USPTO patent responses from the local API cache. " +
                "Requires admin authorization and is blocked for standard agent clients.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    putJsonObject("reason") {
                        put("type", "string")
                        put("description", "Optional operator reason for purging the patent cache.")
                    }
                },
            ),
        ) { _ ->
            if (!principal.isAdmin) {
                val blocked = ToolErrorPayload.sanitized(
                    code = ToolErrorCode.TOOL_BLOCKED,
                    retryable = false,
                    rawMessage = "Administrative tool '$TOOL_PURGE_CACHE' is blocked for caller '${principal.subject}'.",
                    sourceStatus = SourceStatus.SOURCE_UNAVAILABLE,
                    knownSecrets = knownSecrets,
                )
                return@addTool CallToolResult(
                    content = listOf(TextContent(json.encodeToString(blocked))),
                    isError = true,
                )
            }
            val purged = onPurgeCache()
            CallToolResult(
                content = listOf(TextContent("""{"purgedRows":$purged,"source":"USPTO"}""")),
                isError = false,
            )
        }

        return server
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val aBytes = a.toByteArray(StandardCharsets.UTF_8)
        val bBytes = b.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(aBytes, bBytes)
    }
}
