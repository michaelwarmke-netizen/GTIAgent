package com.govtech.intel.config

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnvironmentConfigTest {

    @Test
    fun `loads credentials and default models from env file and overrides`(@TempDir tempDir: Path) {
        val envFile = tempDir.resolve(".env")
        Files.writeString(
            envFile,
            """
            # Comment line
            GEMINI_API_KEY="gem-secret-123"
            USPTO_API_KEY=uspto-secret-456
            """.trimIndent(),
        )

        val config = EnvironmentConfig.load(envFile = envFile, envMap = emptyMap())

        assertEquals("gem-secret-123", config.geminiApiKey)
        assertEquals("uspto-secret-456", config.usptoApiKey)
        assertEquals("gemini-3.5-flash-lite", config.intakeModel)
        assertEquals("gemini-3.5-flash-lite", config.synthModel)
        assertEquals(Path.of("data/sbir_intel.duckdb"), config.sbirDbPath)
        assertEquals(Path.of("data/api_cache.duckdb"), config.apiCacheDbPath)
        assertEquals(Path.of("data/mcp_api_cache.duckdb"), config.mcpApiCacheDbPath)
        assertFalse(config.noCache)
        assertFalse(config.skipHitl)
        assertFalse(config.includeInlineJson)
    }

    @Test
    fun `environment variables override dotenv file values`(@TempDir tempDir: Path) {
        val envFile = tempDir.resolve(".env")
        Files.writeString(envFile, "GEMINI_API_KEY=from-file\nGTI_INTAKE_MODEL=from-file-model\n")

        val config = EnvironmentConfig.load(
            envFile = envFile,
            envMap = mapOf(
                "GEMINI_API_KEY" to "from-env",
                "GTI_INTAKE_MODEL" to "gemini-3.5-flash",
                "GTI_SYNTH_MODEL" to "gemini-3.5-pro",
                "GTI_MCP_API_CACHE_DB_PATH" to "/tmp/custom_mcp_cache.duckdb",
            ),
        )

        assertEquals("from-env", config.geminiApiKey)
        assertEquals("gemini-3.5-flash", config.intakeModel)
        assertEquals("gemini-3.5-pro", config.synthModel)
        assertEquals(Path.of("/tmp/custom_mcp_cache.duckdb"), config.mcpApiCacheDbPath)
    }

    @Test
    fun `fail fast when sbir duckdb is missing or unreadable`(@TempDir tempDir: Path) {
        val missingDb = tempDir.resolve("missing.duckdb")
        val config = EnvironmentConfig(
            geminiApiKey = "key",
            usptoApiKey = "key",
            sbirDbPath = missingDb,
            apiCacheDbPath = tempDir.resolve("cache.duckdb"),
        )

        val error = assertThrows<IllegalStateException> {
            config.requireReadableSbirDatabase()
        }
        assertTrue(error.message!!.contains("missing.duckdb"))
    }
}
