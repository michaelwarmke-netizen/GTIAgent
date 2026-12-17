/**
 * Typed runtime configuration loader merging process environment variables
 * with an optional local `.env` file and CLI flag overrides.
 */
package com.govtech.intel.config

import java.nio.file.Files
import java.nio.file.Path

data class EnvironmentConfig(
    val geminiApiKey: String,
    val usptoApiKey: String,
    val intakeModel: String = DEFAULT_MODEL,
    val synthModel: String = DEFAULT_MODEL,
    val intakeFallbackModel: String = DEFAULT_FALLBACK_MODEL,
    val synthFallbackModel: String = DEFAULT_FALLBACK_MODEL,
    val sbirDbPath: Path = Path.of("data/sbir_intel.duckdb"),
    val apiCacheDbPath: Path = Path.of("data/api_cache.duckdb"),
    val mcpApiCacheDbPath: Path = Path.of("data/mcp_api_cache.duckdb"),
    val mcpServerUrl: String = DEFAULT_MCP_SERVER_URL,
    val mcpAccessToken: String = "",
    val mcpAdminToken: String = "",
    val otelOtlpEndpoint: String = "",
    val noCache: Boolean = false,
    val skipHitl: Boolean = false,
    val includeInlineJson: Boolean = false,
    val documentStrategyOverrides: Map<String, String> = emptyMap(),
    val compactionTokenThreshold: Int = DEFAULT_COMPACTION_TOKEN_THRESHOLD,
    val compactionRetentionSize: Int = DEFAULT_COMPACTION_RETENTION_SIZE,
    val intakeTurnWindow: Int = DEFAULT_INTAKE_TURN_WINDOW,
    val maxPromptTokens: Int = DEFAULT_MAX_PROMPT_TOKENS,
) {
    fun knownSecrets(): List<String> = listOf(
        geminiApiKey,
        usptoApiKey,
        mcpAccessToken,
        mcpAdminToken,
    ).filter { it.isNotBlank() }

    fun requireReadableSbirDatabase() {
        if (!Files.isRegularFile(sbirDbPath) || !Files.isReadable(sbirDbPath)) {
            throw IllegalStateException(
                "SBIR intelligence database is missing or unreadable at $sbirDbPath. " +
                    "Run './gradlew :ingest:run --args=\"--csv data/raw/award_data.csv\"' first.",
            )
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_FALLBACK_MODEL = "gemini-2.5-flash"
        const val DEFAULT_MCP_SERVER_URL = "http://127.0.0.1:8081/mcp"
        const val DEFAULT_COMPACTION_TOKEN_THRESHOLD = 8_000
        const val DEFAULT_COMPACTION_RETENTION_SIZE = 6
        const val DEFAULT_INTAKE_TURN_WINDOW = 3
        const val DEFAULT_MAX_PROMPT_TOKENS = 24_000

        fun load(
            envFile: Path = Path.of(".env"),
            envMap: Map<String, String> = System.getenv(),
            noCache: Boolean = false,
            skipHitl: Boolean = false,
            includeInlineJson: Boolean = false,
        ): EnvironmentConfig {
            val fileValues = parseDotEnv(envFile)
            fun resolve(key: String, default: String = ""): String =
                envMap[key]?.takeIf { it.isNotBlank() }
                    ?: fileValues[key]?.takeIf { it.isNotBlank() }
                    ?: default

            return EnvironmentConfig(
                geminiApiKey = resolve("GEMINI_API_KEY"),
                usptoApiKey = resolve("USPTO_API_KEY"),
                intakeModel = resolve("GTI_INTAKE_MODEL", DEFAULT_MODEL),
                synthModel = resolve("GTI_SYNTH_MODEL", DEFAULT_MODEL),
                intakeFallbackModel = resolve("GTI_INTAKE_FALLBACK_MODEL", DEFAULT_FALLBACK_MODEL),
                synthFallbackModel = resolve("GTI_SYNTH_FALLBACK_MODEL", DEFAULT_FALLBACK_MODEL),
                sbirDbPath = Path.of(resolve("GTI_SBIR_DB_PATH", "data/sbir_intel.duckdb")),
                apiCacheDbPath = Path.of(resolve("GTI_API_CACHE_DB_PATH", "data/api_cache.duckdb")),
                mcpApiCacheDbPath = Path.of(resolve("GTI_MCP_API_CACHE_DB_PATH", "data/mcp_api_cache.duckdb")),
                mcpServerUrl = resolve("GTI_MCP_SERVER_URL", DEFAULT_MCP_SERVER_URL),
                mcpAccessToken = resolve("GTI_MCP_ACCESS_TOKEN"),
                mcpAdminToken = resolve("GTI_MCP_ADMIN_TOKEN"),
                otelOtlpEndpoint = resolve("OTEL_EXPORTER_OTLP_ENDPOINT"),
                noCache = noCache,
                skipHitl = skipHitl,
                includeInlineJson = includeInlineJson,
                documentStrategyOverrides = parseStrategyOverrides(resolve("GTI_DOC_STRATEGY_OVERRIDES")),
                compactionTokenThreshold = resolve("GTI_COMPACTION_TOKEN_THRESHOLD").toIntOrNull() ?: DEFAULT_COMPACTION_TOKEN_THRESHOLD,
                compactionRetentionSize = resolve("GTI_COMPACTION_RETENTION_SIZE").toIntOrNull() ?: DEFAULT_COMPACTION_RETENTION_SIZE,
                intakeTurnWindow = resolve("GTI_INTAKE_TURN_WINDOW").toIntOrNull() ?: DEFAULT_INTAKE_TURN_WINDOW,
                maxPromptTokens = resolve("GTI_MAX_PROMPT_TOKENS").toIntOrNull() ?: DEFAULT_MAX_PROMPT_TOKENS,
            )
        }

        private fun parseStrategyOverrides(raw: String): Map<String, String> {
            if (raw.isBlank()) return emptyMap()
            return raw.split(',')
                .map { it.trim() }
                .filter { '=' in it }
                .associate { entry ->
                    val idx = entry.indexOf('=')
                    entry.substring(0, idx).trim().lowercase() to entry.substring(idx + 1).trim()
                }
                .filter { (k, v) -> k.isNotEmpty() && v.isNotEmpty() }
        }

        private fun parseDotEnv(envFile: Path): Map<String, String> {
            if (!Files.isRegularFile(envFile)) return emptyMap()
            return Files.readAllLines(envFile)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
                .associate { line ->
                    val idx = line.indexOf('=')
                    val key = line.substring(0, idx).trim()
                    val value = line.substring(idx + 1).trim().removeSurrounding("\"").removeSurrounding("'")
                    key to value
                }
        }
    }
}
