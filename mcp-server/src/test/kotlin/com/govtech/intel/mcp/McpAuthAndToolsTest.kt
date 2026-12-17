package com.govtech.intel.mcp

import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.SourceStatus
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpAuthAndToolsTest {
    @Test
    fun `staticTokenValidator distinguishes admin, user, and invalid tokens`() {
        val validator = McpAuth.staticTokenValidator(
            accessTokenProvider = { "user-secret" },
            adminTokenProvider = { "admin-secret" },
        )

        val user = validator("user-secret")
        assertNotNull(user)
        assertFalse(user.isAdmin)

        val admin = validator("admin-secret")
        assertNotNull(admin)
        assertTrue(admin.isAdmin)

        assertNull(validator("wrong"))
        assertNull(validator(""))
    }

    @Test
    fun `extractBearerToken handles case-insensitive prefix and missing headers`() {
        assertEquals("abc123", McpAuth.extractBearerToken("Bearer abc123"))
        assertEquals("abc123", McpAuth.extractBearerToken("bearer   abc123  "))
        assertEquals("", McpAuth.extractBearerToken("Basic abc123"))
        assertEquals("", McpAuth.extractBearerToken(null))
    }

    @Test
    fun `handleLookup validates required normalizedName and redacts secrets on error`() = runTest {
        val emptyResult = PatentMcpTools.handleLookup(
            args = buildJsonObject { put("normalizedName", "   ") },
            usptoLookup = UsptoLookupPort { _, _ -> UsptoLookupResult.unavailable() },
        )
        assertEquals(true, emptyResult.isError)
        assertTrue((emptyResult.content.first() as TextContent).text.contains("INVALID_INPUT"))

        val errorResult = PatentMcpTools.handleLookup(
            args = buildJsonObject { put("normalizedName", "ACME") },
            usptoLookup = UsptoLookupPort { _, _ -> error("boom with super-secret-key-123") },
            knownSecrets = listOf("super-secret-key-123"),
        )
        assertEquals(true, errorResult.isError)
        val body = (errorResult.content.first() as TextContent).text
        assertFalse(body.contains("super-secret-key-123"))
        assertTrue(body.contains("[REDACTED]"))
    }

    @Test
    fun `handleLookup returns serialized UsptoLookupResult on success`() = runTest {
        val result = PatentMcpTools.handleLookup(
            args = buildJsonObject { put("normalizedName", "ACME") },
            usptoLookup = UsptoLookupPort { _, _ ->
                UsptoLookupResult(IpSummary(activeGrantedPatents = 2, sourceStatus = SourceStatus.VERIFIED_MATCH), emptyList())
            },
        )
        assertEquals(false, result.isError)
        assertTrue((result.content.first() as TextContent).text.contains("\"activeGrantedPatents\":2"))
    }

    @Test
    fun `handlePurge blocks standard callers and allows admin callers`() = runTest {
        var purgeCalls = 0
        val blocked = PatentMcpTools.handlePurge(
            principal = McpCallerPrincipal("gti-adk-mcp-client", isAdmin = false),
            onPurgeCache = { ++purgeCalls },
        )
        assertEquals(true, blocked.isError)
        assertTrue((blocked.content.first() as TextContent).text.contains("TOOL_BLOCKED"))
        assertEquals(0, purgeCalls)

        val allowed = PatentMcpTools.handlePurge(
            principal = McpCallerPrincipal("mcp-admin", isAdmin = true),
            onPurgeCache = { 7 },
        )
        assertEquals(false, allowed.isError)
        assertTrue((allowed.content.first() as TextContent).text.contains("\"purgedRows\":7"))
    }
}
