/**
 * MCP server tool registrations and pure handler functions for USPTO patent
 * lookups and admin-only patent cache purging.
 */
package com.govtech.intel.mcp

import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.ToolErrorCode
import com.govtech.intel.model.ToolErrorPayload
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Registers patent MCP tools on a per-request [Server] and exposes testable handler helpers.
 */
object PatentMcpTools {
    /** Builds an MCP [Server] exposing `lookup_uspto_patents` and `purge_patent_cache` for [principal]. */
    fun buildServer(
        principal: McpCallerPrincipal,
        usptoLookup: UsptoLookupPort,
        onPurgeCache: suspend () -> Int,
        knownSecrets: Collection<String>,
    ): Server {
        val server = Server(
            serverInfo = Implementation(name = PatentMcpServer.SERVER_NAME, version = PatentMcpServer.SERVER_VERSION),
            options = ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
        )
        registerLookupTool(server, usptoLookup, knownSecrets)
        registerPurgeTool(server, principal, onPurgeCache, knownSecrets)
        return server
    }

    /** Executes the `lookup_uspto_patents` tool with sanitized error handling. */
    suspend fun handleLookup(
        args: JsonObject?,
        usptoLookup: UsptoLookupPort,
        knownSecrets: Collection<String> = emptyList(),
    ): CallToolResult {
        val normalizedName = args?.get("normalizedName")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val dbaAlias = args?.get("dbaAlias")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedName.isEmpty()) {
            return errorResult(
                code = ToolErrorCode.INVALID_INPUT,
                retryable = false,
                message = "Parameter 'normalizedName' must be a non-empty string.",
                knownSecrets = knownSecrets,
            )
        }
        return runCatching {
            val result = usptoLookup.lookupVendor(normalizedName, dbaAlias)
            CallToolResult(content = listOf(TextContent(AppJson.withDefaults.encodeToString(result))), isError = false)
        }.getOrElse { error ->
            errorResult(
                code = ToolErrorCode.UPSTREAM_5XX,
                retryable = true,
                message = error.message ?: "USPTO patent lookup failed.",
                knownSecrets = knownSecrets,
            )
        }
    }

    /** Executes the admin-only `purge_patent_cache` tool, rejecting non-admin callers. */
    suspend fun handlePurge(
        principal: McpCallerPrincipal,
        onPurgeCache: suspend () -> Int,
        knownSecrets: Collection<String> = emptyList(),
    ): CallToolResult {
        if (!principal.isAdmin) {
            return errorResult(
                code = ToolErrorCode.TOOL_BLOCKED,
                retryable = false,
                message = "Administrative tool '${PatentMcpServer.TOOL_PURGE_CACHE}' is blocked for caller '${principal.subject}'.",
                knownSecrets = knownSecrets,
            )
        }
        val purged = onPurgeCache()
        return CallToolResult(content = listOf(TextContent("""{"purgedRows":$purged,"source":"USPTO"}""")), isError = false)
    }

    private fun registerLookupTool(server: Server, usptoLookup: UsptoLookupPort, knownSecrets: Collection<String>) {
        server.addTool(
            name = PatentMcpServer.TOOL_LOOKUP_USPTO,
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
        ) { request -> handleLookup(request.arguments, usptoLookup, knownSecrets) }
    }

    private fun registerPurgeTool(
        server: Server,
        principal: McpCallerPrincipal,
        onPurgeCache: suspend () -> Int,
        knownSecrets: Collection<String>,
    ) {
        server.addTool(
            name = PatentMcpServer.TOOL_PURGE_CACHE,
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
        ) { _ -> handlePurge(principal, onPurgeCache, knownSecrets) }
    }

    private fun errorResult(
        code: ToolErrorCode,
        retryable: Boolean,
        message: String,
        knownSecrets: Collection<String>,
    ): CallToolResult {
        val payload = ToolErrorPayload.sanitized(code, retryable, message, SourceStatus.SOURCE_UNAVAILABLE, knownSecrets)
        return CallToolResult(content = listOf(TextContent(AppJson.withDefaults.encodeToString(payload))), isError = true)
    }
}
