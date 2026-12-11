package com.govtech.intel.agent

import com.google.adk.kt.webserver.AdkApiServer
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import com.govtech.intel.cache.ApiCacheStore
import com.govtech.intel.clients.JavaHttpTransport
import com.govtech.intel.clients.UsaSpendingClient
import com.govtech.intel.clients.UsptoClient
import com.govtech.intel.config.EnvironmentConfig
import com.govtech.intel.embedding.GeminiEmbeddingClient
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.observability.CacheStatsTracker
import com.govtech.intel.observability.TokenCount
import com.govtech.intel.observability.TokenUsage
import com.govtech.intel.storage.SbirRepository
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

private class GtiApiServer(
    config: AdkServerConfig,
    private val sbirDbPath: Path,
    private val mcpHealthzUrl: String?,
) : AdkApiServer(config) {
    private val httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .build()

    override fun configure(application: Application) {
        super.configure(application)
        application.routing {
            get("/healthz") {
                val dbReadable = Files.isRegularFile(sbirDbPath) && Files.isReadable(sbirDbPath)
                val mcpHealthy = mcpHealthzUrl == null || checkMcpHealth(mcpHealthzUrl)
                val healthy = dbReadable && mcpHealthy
                val status = if (healthy) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
                call.respondText(
                    text = """{"status":"${if (healthy) "ok" else "degraded"}","service":"gti-agent","sbirDbReadable":$dbReadable,"mcpReachable":$mcpHealthy}""",
                    contentType = ContentType.Application.Json,
                    status = status,
                )
            }
        }
    }

    private fun checkMcpHealth(url: String): Boolean = runCatching {
        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(2))
            .GET()
            .build()
        httpClient.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200
    }.getOrDefault(false)
}

fun main(args: Array<String>) {
    val devMode = "--api" !in args
    val noCache = "--no-cache" in args
    val skipHitl = "--skip-hitl" in args
    val includeInlineJson = "--inline-json" in args
    val directUspto = "--direct-uspto" in args
    val port = args.indexOf("--port").takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1].toInt() }
        ?: System.getenv("PORT")?.toIntOrNull()
        ?: 8080

    val config = EnvironmentConfig.load(
        noCache = noCache,
        skipHitl = skipHitl,
        includeInlineJson = includeInlineJson,
    )
    // Fail fast if pre-built SBIR knowledge base is missing or unreadable
    config.requireReadableSbirDatabase()
    require(config.geminiApiKey.isNotBlank()) { "GEMINI_API_KEY is required in .env or environment." }

    val cacheStatsTracker = CacheStatsTracker()
    val auditLogger = AuditLogger(knownSecrets = config.knownSecrets())
    val intakeTokens = AtomicReference(TokenCount())
    val hitlTokens = AtomicReference(TokenCount())
    val synthTokens = AtomicReference(TokenCount())

    val sbirRepo = SbirRepository(config.sbirDbPath)
    val apiCache = ApiCacheStore(config.apiCacheDbPath, statsTracker = cacheStatsTracker)
    val httpTransport = JavaHttpTransport()

    val usptoLookup = if (directUspto) {
        require(config.usptoApiKey.isNotBlank()) { "USPTO_API_KEY is required when running with --direct-uspto." }
        UsptoClient(config.usptoApiKey, httpTransport, apiCache, noCache = config.noCache)
    } else {
        require(config.mcpAccessToken.isNotBlank()) {
            "GTI_MCP_ACCESS_TOKEN is required to connect to gti-patent-mcp-server (or pass --direct-uspto for local direct mode)."
        }
        McpPatentClient(
            serverUrl = config.mcpServerUrl,
            accessTokenProvider = { config.mcpAccessToken },
            knownSecrets = config.knownSecrets(),
        )
    }

    val nlFallback = GeminiHitlFallbackParser(
        apiKey = config.geminiApiKey,
        modelName = config.intakeModel,
        onTokens = { count -> hitlTokens.updateAndGet { it + count } },
    )

    val deps = WorkflowDependencies(
        intakeLlm = GeminiIntakeLlmPort(
            apiKey = config.geminiApiKey,
            modelName = config.intakeModel,
            onTokens = { count -> intakeTokens.updateAndGet { it + count } },
        ),
        sbirSearch = sbirRepo,
        embeddingClient = GeminiEmbeddingClient(config.geminiApiKey),
        usptoLookup = usptoLookup,
        usaSpendingLookup = UsaSpendingClient(httpTransport, apiCache, noCache = config.noCache),
        synthesizerLlm = GeminiSynthesizerLlmPort(
            apiKey = config.geminiApiKey,
            modelName = config.synthModel,
            onTokens = { count -> synthTokens.updateAndGet { it + count } },
        ),
        hitlReplyParser = HitlReplyParser(nlFallback = nlFallback::parse),
        skipHitl = config.skipHitl,
        includeInlineJson = config.includeInlineJson,
        auditLogger = auditLogger,
        cacheStatsTracker = cacheStatsTracker,
        tokenUsageProvider = {
            TokenUsage(
                intakeAgent = intakeTokens.get(),
                hitlFallbackParser = hitlTokens.get(),
                synthesizerAgent = synthTokens.get(),
            )
        },
        knownSecrets = config.knownSecrets(),
    )

    val app = GovTechWorkflowFactory.createApp(deps, appName = "govtech-market-gap")

    val serverConfig = AdkServerConfig.inMemory(app, port)
    val mcpHealthzUrl = if (directUspto) null else config.mcpServerUrl.removeSuffix("/mcp") + "/healthz"
    if (devMode) {
        AdkDevServer(serverConfig).start(wait = true)
    } else {
        GtiApiServer(serverConfig, config.sbirDbPath, mcpHealthzUrl).start(wait = true)
    }
}
