/**
 * Thin CLI entry point that loads environment config and starts the standalone
 * USPTO patent Model Context Protocol (MCP) server.
 */
package com.govtech.intel.mcp

import com.govtech.intel.cache.ApiCacheStore
import com.govtech.intel.clients.JavaHttpTransport
import com.govtech.intel.clients.UsptoClient
import com.govtech.intel.config.EnvironmentConfig

fun main(args: Array<String>) {
    val noCache = "--no-cache" in args
    val port = args.indexOf("--port").takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1].toInt() }
        ?: System.getenv("GTI_MCP_PORT")?.toIntOrNull()
        ?: 8081
    val host = System.getenv("GTI_MCP_HOST")?.takeIf { it.isNotBlank() } ?: "0.0.0.0"

    val config = EnvironmentConfig.load(noCache = noCache)
    require(config.usptoApiKey.isNotBlank()) { "USPTO_API_KEY is required for gti-patent-mcp-server." }
    require(config.mcpAccessToken.isNotBlank()) { "GTI_MCP_ACCESS_TOKEN is required for gti-patent-mcp-server." }

    val apiCache = ApiCacheStore(config.mcpApiCacheDbPath)
    val usptoClient = UsptoClient(
        apiKey = config.usptoApiKey,
        transport = JavaHttpTransport(),
        cache = apiCache,
        noCache = config.noCache,
    )

    PatentMcpServer.start(
        port = port,
        host = host,
        usptoLookup = usptoClient,
        onPurgeCache = { apiCache.purgeSource("USPTO") },
        tokenValidator = PatentMcpServer.staticTokenValidator(
            accessTokenProvider = { config.mcpAccessToken },
            adminTokenProvider = { config.mcpAdminToken },
        ),
        knownSecrets = config.knownSecrets(),
        wait = true,
    )
}
