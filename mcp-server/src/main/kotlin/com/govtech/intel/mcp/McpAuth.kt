/**
 * Bearer-token authentication and constant-time token comparison helpers
 * protecting the Model Context Protocol (MCP) patent server endpoints.
 */
package com.govtech.intel.mcp

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Authenticated caller identity attached to each verified `/mcp` HTTP request. */
data class McpCallerPrincipal(
    val subject: String,
    val isAdmin: Boolean = false,
)

/**
 * Provides bearer-token parsing, constant-time validation, and Ktor request interception.
 */
object McpAuth {
    private const val BEARER_PREFIX = "Bearer "
    internal val principalKey = AttributeKey<McpCallerPrincipal>("gti_mcp_caller_principal")

    /** Builds a constant-time validator distinguishing standard agent and admin bearer tokens. */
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

    /** Extracts the trimmed token from an `Authorization: Bearer <token>` header, or empty string. */
    fun extractBearerToken(authHeader: String?): String {
        val raw = authHeader.orEmpty()
        if (!raw.startsWith(BEARER_PREFIX, ignoreCase = true)) return ""
        return raw.substring(BEARER_PREFIX.length).trim()
    }

    /**
     * Installs an interceptor enforcing Bearer authentication on `/mcp` routes while
     * leaving `/healthz` open for local/Cloud Run loopback probes.
     */
    internal fun installBearerGate(
        application: Application,
        realm: String,
        tokenValidator: (String) -> McpCallerPrincipal?,
    ) {
        application.intercept(ApplicationCallPipeline.Plugins) {
            if (!call.request.path().startsWith("/mcp")) return@intercept
            val token = extractBearerToken(call.request.headers[HttpHeaders.Authorization])
            val principal = token.takeIf { it.isNotEmpty() }?.let(tokenValidator)
            if (principal == null) {
                call.response.header(HttpHeaders.WWWAuthenticate, """Bearer realm="$realm"""")
                call.respondText(
                    text = """{"error":"Unauthorized: missing, invalid, or disabled MCP bearer token."}""",
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.Unauthorized,
                )
                finish()
                return@intercept
            }
            call.attributes.put(principalKey, principal)
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))
}
