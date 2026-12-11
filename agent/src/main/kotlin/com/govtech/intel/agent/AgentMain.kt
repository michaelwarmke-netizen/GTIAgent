package com.govtech.intel.agent

import com.google.adk.kt.apps.App
import com.google.adk.kt.webserver.AdkApiServer
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.adk.kt.webserver.dev.AdkDevServer
import com.govtech.intel.cache.ApiCacheStore
import com.govtech.intel.clients.JavaHttpTransport
import com.govtech.intel.clients.UsaSpendingClient
import com.govtech.intel.clients.UsptoClient
import com.govtech.intel.config.EnvironmentConfig
import com.govtech.intel.embedding.GeminiEmbeddingClient
import com.govtech.intel.storage.SbirRepository

fun main(args: Array<String>) {
    val devMode = "--api" !in args
    val noCache = "--no-cache" in args
    val skipHitl = "--skip-hitl" in args
    val includeInlineJson = "--inline-json" in args
    val port = args.indexOf("--port").takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1].toInt() } ?: 8080

    val config = EnvironmentConfig.load(
        noCache = noCache,
        skipHitl = skipHitl,
        includeInlineJson = includeInlineJson,
    )
    // Fail fast if pre-built SBIR knowledge base is missing or unreadable
    config.requireReadableSbirDatabase()
    require(config.geminiApiKey.isNotBlank()) { "GEMINI_API_KEY is required in .env or environment." }
    require(config.usptoApiKey.isNotBlank()) { "USPTO_API_KEY is required in .env or environment." }

    val sbirRepo = SbirRepository(config.sbirDbPath)
    val apiCache = ApiCacheStore(config.apiCacheDbPath)
    val httpTransport = JavaHttpTransport()
    val nlFallback = GeminiHitlFallbackParser(config.geminiApiKey, config.intakeModel)

    val deps = WorkflowDependencies(
        intakeLlm = GeminiIntakeLlmPort(config.geminiApiKey, config.intakeModel),
        sbirSearch = sbirRepo,
        embeddingClient = GeminiEmbeddingClient(config.geminiApiKey),
        usptoLookup = UsptoClient(config.usptoApiKey, httpTransport, apiCache, noCache = config.noCache),
        usaSpendingLookup = UsaSpendingClient(httpTransport, apiCache, noCache = config.noCache),
        synthesizerLlm = GeminiSynthesizerLlmPort(config.geminiApiKey, config.synthModel),
        hitlReplyParser = HitlReplyParser(nlFallback = nlFallback::parse),
        skipHitl = config.skipHitl,
        includeInlineJson = config.includeInlineJson,
    )

    val app = GovTechWorkflowFactory.createApp(deps, appName = "govtech-market-gap")

    val serverConfig = AdkServerConfig.inMemory(app, port)
    if (devMode) {
        AdkDevServer(serverConfig).start(wait = true)
    } else {
        AdkApiServer(serverConfig).start(wait = true)
    }
}
