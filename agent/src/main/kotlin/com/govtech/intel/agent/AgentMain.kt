/**
 * Thin CLI and HTTP server entry point wiring the GTIAgent ADK workflow,
 * local DuckDB stores, external API clients, and optional `--mock-llm` dev mode.
 */
package com.govtech.intel.agent

import com.google.adk.kt.summarizer.EventSummarizer
import com.google.adk.kt.summarizer.LlmEventSummarizer
import com.google.adk.kt.webserver.AdkApiServer
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import com.govtech.intel.cache.ApiCacheStore
import com.govtech.intel.clients.HttpRequest
import com.govtech.intel.clients.HttpTransport
import com.govtech.intel.clients.JavaHttpTransport
import com.govtech.intel.clients.UsaSpendingClient
import com.govtech.intel.clients.UsptoClient
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.config.EnvironmentConfig
import com.govtech.intel.context.ContextManagementConfig
import com.govtech.intel.context.GeminiTokenCounter
import com.govtech.intel.context.TokenCounter
import com.govtech.intel.embedding.GeminiEmbeddingClient
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.observability.CacheStatsTracker
import com.govtech.intel.observability.TokenCount
import com.govtech.intel.observability.TokenUsage
import com.govtech.intel.resilience.GenAiClientFactory
import com.govtech.intel.storage.DocumentRepository
import com.govtech.intel.storage.SbirRepository
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

internal class GtiApiServer(
    config: AdkServerConfig,
    private val sbirDbPath: Path,
    private val mcpHealthzUrl: String?,
    private val healthTransport: HttpTransport = JavaHttpTransport(timeout = Duration.ofSeconds(2), maxRetries = 0),
) : AdkApiServer(config) {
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

    private suspend fun checkMcpHealth(url: String): Boolean =
        runCatching { healthTransport.send(HttpRequest(method = "GET", url = url)).statusCode == 200 }.getOrDefault(false)
}

/** Starts either the ADK dev web UI (default) or the headless `--api` server. */
fun main(args: Array<String>) {
    val devMode = "--api" !in args
    val mockLlm = "--mock-llm" in args
    val directUspto = "--direct-uspto" in args
    val port = resolvePort(args)

    val config = EnvironmentConfig.load(
        noCache = "--no-cache" in args,
        skipHitl = "--skip-hitl" in args,
        includeInlineJson = "--inline-json" in args,
    )
    config.requireReadableSbirDatabase()

    val cacheStatsTracker = CacheStatsTracker()
    val auditLogger = AuditLogger(knownSecrets = config.knownSecrets())
    val intakeTokens = AtomicReference(TokenCount())
    val hitlTokens = AtomicReference(TokenCount())
    val synthTokens = AtomicReference(TokenCount())

    val apiCache = ApiCacheStore(config.apiCacheDbPath, statsTracker = cacheStatsTracker)
    val httpTransport = JavaHttpTransport()
    val usptoLookup = buildUsptoLookup(config, directUspto, mockLlm, httpTransport, apiCache)

    val contextConfig = ContextManagementConfig(
        compactionTokenThreshold = config.compactionTokenThreshold,
        compactionRetentionSize = config.compactionRetentionSize,
        intakeTurnWindow = config.intakeTurnWindow,
        maxPromptTokens = config.maxPromptTokens,
    )
    val (intakeLlm, synthesizerLlm, embeddingClient, hitlParser, eventSummarizer, tokenCounter) = if (mockLlm) {
        LlmBundle(LocalMockIntakeLlmPort(), LocalMockSynthesizerLlmPort(), null, HitlReplyParser(), DeterministicEventSummarizer(), null)
    } else {
        require(config.geminiApiKey.isNotBlank()) { "GEMINI_API_KEY is required in .env or environment (or pass --mock-llm)." }
        val genaiClient = GenAiClientFactory.create(config.geminiApiKey)
        val counter = GeminiTokenCounter(genaiClient)
        val modelCaller = ResilientModelCaller(auditLogger = auditLogger, knownSecrets = config.knownSecrets())
        val nlFallback = GeminiHitlFallbackParser(genaiClient, config.intakeModel, config.intakeFallbackModel, modelCaller) { c ->
            hitlTokens.updateAndGet { it + c }
        }
        val summarizerModel = ResilientGeminiAdkModel(genaiClient, config.intakeModel, config.intakeFallbackModel, modelCaller)
        LlmBundle(
            intake = GeminiIntakeLlmPort(genaiClient, config.intakeModel, config.intakeFallbackModel, modelCaller) { c ->
                intakeTokens.updateAndGet { it + c }
            },
            synthesizer = GeminiSynthesizerLlmPort(
                genaiClient, config.synthModel, config.synthFallbackModel, modelCaller, config.maxPromptTokens, counter,
            ) { c -> synthTokens.updateAndGet { it + c } },
            embedder = GeminiEmbeddingClient(genaiClient),
            hitlParser = HitlReplyParser(nlFallback = nlFallback::parse),
            eventSummarizer = LlmEventSummarizer(summarizerModel),
            tokenCounter = counter,
        )
    }

    val sbirRepo = SbirRepository(config.sbirDbPath, embeddingModel = embeddingClient?.modelName)
    val docRepo = DocumentRepository(
        config.sbirDbPath,
        embeddingModel = embeddingClient?.modelName,
        defaultStrategyOverrides = config.documentStrategyOverrides,
    )
    val deps = WorkflowDependencies(
        intakeLlm = intakeLlm,
        sbirSearch = sbirRepo,
        embeddingClient = embeddingClient,
        usptoLookup = usptoLookup,
        usaSpendingLookup = UsaSpendingClient(httpTransport, apiCache, noCache = config.noCache),
        synthesizerLlm = synthesizerLlm,
        documentSearch = docRepo,
        documentStrategyOverrides = config.documentStrategyOverrides,
        eventSummarizer = eventSummarizer,
        contextConfig = contextConfig,
        tokenCounter = tokenCounter,
        hitlReplyParser = hitlParser,
        skipHitl = config.skipHitl,
        includeInlineJson = config.includeInlineJson,
        auditLogger = auditLogger,
        cacheStatsTracker = cacheStatsTracker,
        tokenUsageProvider = { TokenUsage(intakeTokens.get(), hitlTokens.get(), synthTokens.get()) },
        knownSecrets = config.knownSecrets(),
    )

    val app = GovTechWorkflowFactory.createApp(deps, appName = "govtech-market-gap")
    val serverConfig = AdkServerConfig.inMemory(app, port)
    val mcpHealthzUrl = if (directUspto || (mockLlm && config.mcpAccessToken.isBlank())) null else config.mcpServerUrl.removeSuffix("/mcp") + "/healthz"
    if (devMode) {
        AdkDevServer(serverConfig).start(wait = true)
    } else {
        GtiApiServer(serverConfig, config.sbirDbPath, mcpHealthzUrl).start(wait = true)
    }
}

private data class LlmBundle(
    val intake: IntakeLlmPort,
    val synthesizer: SynthesizerLlmPort,
    val embedder: GeminiEmbeddingClient?,
    val hitlParser: HitlReplyParser,
    val eventSummarizer: EventSummarizer,
    val tokenCounter: TokenCounter?,
)

private fun buildUsptoLookup(
    config: EnvironmentConfig,
    directUspto: Boolean,
    mockLlm: Boolean,
    httpTransport: HttpTransport,
    apiCache: ApiCacheStore,
): UsptoLookupPort {
    if (directUspto) {
        require(config.usptoApiKey.isNotBlank()) { "USPTO_API_KEY is required when running with --direct-uspto." }
        return UsptoClient(config.usptoApiKey, httpTransport, apiCache, noCache = config.noCache)
    }
    if (mockLlm && config.mcpAccessToken.isBlank()) {
        return UsptoLookupPort { _, _ -> UsptoLookupResult.unavailable(SourceStatus.VERIFIED_ZERO) }
    }
    require(config.mcpAccessToken.isNotBlank()) {
        "GTI_MCP_ACCESS_TOKEN is required to connect to gti-patent-mcp-server (or pass --direct-uspto for local direct mode)."
    }
    return McpPatentClient(config.mcpServerUrl, { config.mcpAccessToken }, knownSecrets = config.knownSecrets())
}

private fun resolvePort(args: Array<String>): Int {
    val idx = args.indexOf("--port")
    if (idx >= 0) {
        require(idx + 1 < args.size) { "Missing value for CLI flag '--port'." }
        return args[idx + 1].toInt()
    }
    return System.getenv("PORT")?.toIntOrNull() ?: 8080
}
