/**
 * Ktor Netty bootstrap and lifecycle handle for the standalone USPTO patent
 * Model Context Protocol (MCP) server.
 */
package com.govtech.intel.mcp

import com.govtech.intel.clients.UsptoLookupPort
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp

/** Running server handle exposing resolved endpoint URLs and graceful shutdown. */
class PatentMcpServerHandle(
    private val engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>,
    private val host: String,
) : AutoCloseable {
    /** Returns the bound TCP port (useful when started with port `0`). */
    suspend fun actualPort(): Int = engine.engine.resolvedConnectors().first().port

    /** Returns the full Streamable HTTP `/mcp` endpoint URL. */
    suspend fun mcpUrl(): String = "http://$host:${actualPort()}/mcp"

    /** Returns the unauthenticated `/healthz` readiness probe URL. */
    suspend fun healthzUrl(): String = "http://$host:${actualPort()}/healthz"

    /** Gracefully stops the underlying Netty engine. */
    fun stop() {
        engine.stop(gracePeriodMillis = 250, timeoutMillis = 1_000)
    }

    override fun close() = stop()
}

/**
 * Factory for starting the standalone `gti-patent-mcp-server` over Streamable HTTP.
 */
object PatentMcpServer {
    /** Service identifier exposed in MCP server info and `/healthz` responses. */
    const val SERVER_NAME = "gti-patent-mcp-server"

    /** Semantic version reported in MCP server info. */
    const val SERVER_VERSION = "1.0.0"

    /** Registered MCP tool name for patent portfolio lookups. */
    const val TOOL_LOOKUP_USPTO = "lookup_uspto_patents"

    /** Registered MCP tool name for admin-only cache purging. */
    const val TOOL_PURGE_CACHE = "purge_patent_cache"

    /** Starts the embedded Netty MCP server bound to [host]:[port]. */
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
            configurePatentMcpModule(usptoLookup, onPurgeCache, tokenValidator, knownSecrets)
        }
        engine.start(wait = wait)
        return PatentMcpServerHandle(engine, host)
    }

    /** Delegates to [McpAuth.staticTokenValidator] for backward compatibility with existing callers. */
    fun staticTokenValidator(
        accessTokenProvider: () -> String,
        adminTokenProvider: () -> String = { "" },
    ): (String) -> McpCallerPrincipal? = McpAuth.staticTokenValidator(accessTokenProvider, adminTokenProvider)

    private fun Application.configurePatentMcpModule(
        usptoLookup: UsptoLookupPort,
        onPurgeCache: suspend () -> Int,
        tokenValidator: (String) -> McpCallerPrincipal?,
        knownSecrets: Collection<String>,
    ) {
        McpAuth.installBearerGate(this, SERVER_NAME, tokenValidator)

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
            val principal = call.attributes[McpAuth.principalKey]
            PatentMcpTools.buildServer(principal, usptoLookup, onPurgeCache, knownSecrets)
        }
    }
}
