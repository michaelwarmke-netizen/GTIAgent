package com.govtech.intel.agent

import com.google.adk.kt.events.Event
import com.google.adk.kt.retry.ExponentialBackoff
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.summarizer.EventsCompactionConfig
import com.google.adk.kt.summarizer.TokenThresholdEventCompactor
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.webserver.AdkServerConfig
import com.google.genai.errors.ApiException
import com.govtech.intel.cache.ApiCacheStore
import com.govtech.intel.clients.HttpRequest
import com.govtech.intel.clients.HttpResponse
import com.govtech.intel.clients.HttpTransport
import com.govtech.intel.clients.UsaSpendingClient
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.context.ContextManagementConfig
import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.ingest.IngestOptions
import com.govtech.intel.ingest.SbirIngestionPipeline
import com.govtech.intel.ingest.docs.DocumentAddOptions
import com.govtech.intel.ingest.docs.DocumentIngestionPipeline
import com.govtech.intel.ingest.docs.DocumentRemoveOptions
import com.govtech.intel.mcp.PatentMcpServer
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.Dossier
import com.govtech.intel.model.DossierSynthesisOutput
import com.govtech.intel.model.IpSummary
import com.govtech.intel.model.MatchConfidence
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.VerificationStatus
import com.govtech.intel.model.VerifiedCitation
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.storage.DocumentChunkMatch
import com.govtech.intel.storage.DocumentRepository
import com.govtech.intel.storage.SbirRepository
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.net.http.HttpRequest as JdkHttpRequest
import java.net.http.HttpResponse as JdkHttpResponse

@Tag("integration")
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class FullStackIntegrationTest {
    private val today = LocalDate.of(2026, 12, 10)
    private val mockEmbedder = object : EmbeddingClient {
        override val modelName = "mock-embed-v1"
        override val dimensions = 4
        override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray> =
            texts.map { text ->
                val lower = text.lowercase()
                floatArrayOf(
                    if ("sonar" in lower || "maritime" in lower) 1.0f else 0.1f,
                    if ("radar" in lower) 1.0f else 0.1f,
                    if ("harbortech" in lower) 0.9f else 0.2f,
                    0.5f,
                )
            }
    }

    private val stubUsaSpendingTransport = object : HttpTransport {
        override suspend fun send(request: HttpRequest): HttpResponse = HttpResponse(200, """{"results":[]}""")
    }

    @Test
    fun `happy path runs real DuckDB ingestion, real repos, real MCP server over HTTP, and verified DOC dossier`(@TempDir tempDir: Path) = runBlocking {
        val dbPath = tempDir.resolve("full_stack.duckdb")
        val cachePath = tempDir.resolve("cache.duckdb")
        val csvPath = writeSampleSbirCsv(tempDir.resolve("awards.csv"))
        val docsDir = tempDir.resolve("docs").also { Files.createDirectories(it) }
        Files.writeString(
            docsDir.resolve("field_brief.md"),
            "# Maritime Sonar Brief\n\nHarborTech completed trials under contract W911NF-26-C-0042 for \$2.4M.\n",
        )
        Files.writeString(docsDir.resolve("notes.html"), "<html><body><p>Maritime sonar array endurance summary.</p></body></html>")
        Files.writeString(docsDir.resolve("summary.json"), """{"topic":"maritime sonar","status":"active"}""")
        Files.writeString(docsDir.resolve("vendors.csv"), "Vendor,Capability\nHarborTech,Maritime Sonar\n")

        // 1. Real ingestion into real temporary DuckDB file.
        SbirIngestionPipeline(embeddingClient = mockEmbedder).ingest(
            IngestOptions(csvPath = csvPath, dbPath = dbPath, minRequiredRows = 1),
        )
        val docAdd = DocumentIngestionPipeline(embeddingClient = mockEmbedder).add(
            DocumentAddOptions(targetPaths = listOf(docsDir), dbPath = dbPath),
        )
        assertEquals(4, docAdd.filesAdded)
        assertEquals(0, docAdd.filesFailed)
        val mdDocId = DocumentIngestionPipeline().listDocuments(dbPath)
            .first { it.documentType == "markdown" }.documentId

        // 2. Real in-process PatentMcpServer with Bearer-token auth.
        val token = "int-test-bearer-token-999"
        val mcpServer = PatentMcpServer.start(
            port = 0,
            usptoLookup = UsptoLookupPort { _, _ ->
                UsptoLookupResult(
                    ipSummary = IpSummary(
                        matchConfidence = MatchConfidence.HIGH,
                        sourceStatus = SourceStatus.VERIFIED_MATCH,
                        activeGrantedPatents = 3,
                    ),
                    citations = listOf(VerifiedCitation(CitationSource.USPTO, "US11328000B2", "Sonar Transducer")),
                )
            },
            tokenValidator = PatentMcpServer.staticTokenValidator(accessTokenProvider = { token }),
            knownSecrets = listOf(token),
        )

        try {
            SbirRepository(dbPath, embeddingModel = mockEmbedder.modelName).use { sbirRepo ->
                DocumentRepository(dbPath, embeddingModel = mockEmbedder.modelName).use { docRepo ->
                    ApiCacheStore(cachePath).use { apiCache ->
                        McpPatentClient(
                            serverUrl = mcpServer.mcpUrl(),
                            accessTokenProvider = { token },
                            knownSecrets = listOf(token),
                        ).use { mcpClient ->
                            var receivedDocIds = emptyList<String>()
                            val synth = object : SynthesizerLlmPort {
                                override suspend fun synthesize(
                                    scope: ScopeSpec, landscape: ScoredLandscape, registry: VerifiedCitationRegistry, correctionFeedback: String?,
                                ) = DossierSynthesisOutput.fromPlainMarkdown("")

                                override suspend fun synthesizeWithDocuments(
                                    scope: ScopeSpec,
                                    landscape: ScoredLandscape,
                                    registry: VerifiedCitationRegistry,
                                    correctionFeedback: String?,
                                    supportingDocuments: List<DocumentChunkMatch>,
                                ): DossierSynthesisOutput {
                                    receivedDocIds = supportingDocuments.map { it.documentId }
                                    return DossierSynthesisOutput.fromPlainMarkdown(
                                        "HarborTech holds [SBIR:FA8649-25-C-0100] (\$1.5M) and [USPTO:US11328000B2]. " +
                                            "Supporting brief [DOC:$mdDocId] cites W911NF-26-C-0042 (\$2.4M).",
                                    )
                                }
                            }

                            val deps = WorkflowDependencies(
                                intakeLlm = IntakeLlmPort {
                                    ScopeSpec("Maritime sonar", "maritime sonar", listOf("maritime", "sonar"), inScope = true)
                                },
                                sbirSearch = sbirRepo,
                                embeddingClient = mockEmbedder,
                                usptoLookup = mcpClient,
                                usaSpendingLookup = UsaSpendingClient(stubUsaSpendingTransport, apiCache),
                                synthesizerLlm = synth,
                                documentSearch = docRepo,
                                today = today,
                                skipHitl = true,
                                knownSecrets = listOf(token),
                            )

                            val runner = InMemoryRunner(GovTechWorkflowFactory.createApp(deps, "int-happy"))
                            val key = SessionKey("int-happy", "u1", "s1")
                            runner.sessionService.createSession(key)
                            runner.runAsync(key.userId, key.id!!, newMessage = Content.fromText("user", "Evaluate maritime sonar")).toList()

                            val session = runner.sessionService.getSession(key)!!
                            val dossier = AppJson.withDefaults.decodeFromString<Dossier>(session.state[SessionKeys.DOSSIER_JSON].toString())
                            assertEquals(VerificationStatus.VERIFIED, dossier.citationAudit.verificationStatus)
                            assertTrue(mdDocId in receivedDocIds)
                            assertTrue(dossier.markdownNarrative.contains("[DOC:$mdDocId]"))
                            assertEquals(1, dossier.vendors.size)
                            assertEquals(3, dossier.vendors.single().ipSummary.activeGrantedPatents)
                        }
                    }
                }
            }
        } finally {
            mcpServer.stop()
        }
    }

    @Test
    fun `corpus lifecycle adds and removes documents in real DuckDB without reindexing other docs`(@TempDir tempDir: Path) = runBlocking {
        val dbPath = tempDir.resolve("lifecycle.duckdb")
        val doc1 = tempDir.resolve("keep.txt").also { Files.writeString(it, "Maritime sonar baseline architecture.") }
        val doc2 = tempDir.resolve("temp.txt").also { Files.writeString(it, "Maritime sonar experimental prototype.") }

        val pipeline = DocumentIngestionPipeline(embeddingClient = mockEmbedder)
        pipeline.add(DocumentAddOptions(targetPaths = listOf(doc1, doc2), dbPath = dbPath))
        val scope = ScopeSpec("Maritime sonar", "maritime sonar", listOf("maritime", "sonar"))
        val qVec = mockEmbedder.embedBatch(listOf("maritime sonar"), EmbeddingTaskType.RETRIEVAL_QUERY).single()

        DocumentRepository(dbPath, embeddingModel = mockEmbedder.modelName).use { repo ->
            val hits = repo.searchDocuments(scope, qVec, 10)
            assertEquals(2, hits.size)
        }

        val removed = pipeline.remove(DocumentRemoveOptions(target = doc2.toString(), dbPath = dbPath))
        assertTrue(removed.documentDeleted)
        assertEquals(1, removed.embeddingsPruned)

        DocumentRepository(dbPath, embeddingModel = mockEmbedder.modelName).use { repo ->
            val hits = repo.searchDocuments(scope, qVec, 10)
            assertEquals(1, hits.size)
            assertEquals("keep", hits.single().title)
        }
    }

    @Test
    fun `resilience covers retry recovery, fallback failover, dual exhaustion, and non-retriable across workflow`(@TempDir tempDir: Path) = runBlocking {
        val policy = ExponentialBackoff.builder()
            .maxAttempts(2).initialDelayMillis(1L).maxDelayMillis(10L).backoffFactor(2.0).jitter(0.0).build()
        val audit = mutableListOf<String>()
        val caller = ResilientModelCaller(
            policy = policy,
            auditLogger = AuditLogger(knownSecrets = listOf("top-secret-key"), sink = audit::add),
            knownSecrets = listOf("top-secret-key"),
            delayFn = { },
        )

        // 1. Failover recovery on intake (2x 503 on primary -> fallback succeeds).
        var intakeCalls = 0
        val failoverDeps = minimalDeps(
            intakeLlm = IntakeLlmPort {
                caller.execute("intake_agent", "primary", "gemini-2.5-flash") { model ->
                    intakeCalls++
                    if (model == "primary") throw ApiException(503, "UNAVAILABLE", "down")
                    ScopeSpec("sonar", "sonar", listOf("sonar"), inScope = true)
                }
            },
            synth = SynthesizerLlmPort { _, _, _, _ -> DossierSynthesisOutput.fromPlainMarkdown("Clean dossier.") },
            audit = audit,
        )
        runOnce(failoverDeps, "int-failover", "s1")
        assertEquals(3, intakeCalls)
        assertTrue(audit.any { "MODEL_FAILOVER" in it })

        // 2. Dual exhaustion surfaces prominent redacted error with no DOSSIER_JSON.
        val dualDeps = minimalDeps(
            intakeLlm = IntakeLlmPort { ScopeSpec("sonar", "sonar", listOf("sonar"), inScope = true) },
            synth = SynthesizerLlmPort { _, _, _, _ ->
                caller.execute("synthesizer_agent", "primary", "gemini-2.5-flash") {
                    throw ApiException(503, "UNAVAILABLE", "down top-secret-key")
                }
            },
            audit = audit,
        )
        val (dualText, dualDossier) = runOnce(dualDeps, "int-dual", "s2")
        assertTrue("Error" in dualText && "gemini-2.5-flash" in dualText)
        assertFalse("top-secret-key" in dualText)
        assertNull(dualDossier)

        // 3. Non-retriable 401 performs 0 retries and surfaces redacted error.
        var authCalls = 0
        val authDeps = minimalDeps(
            intakeLlm = IntakeLlmPort {
                caller.execute("intake_agent", "primary", "gemini-2.5-flash") {
                    authCalls++
                    throw ApiException(401, "UNAUTHENTICATED", "bad top-secret-key")
                }
            },
            synth = SynthesizerLlmPort { _, _, _, _ -> error("unreachable") },
            audit = audit,
        )
        val (authText, _) = runOnce(authDeps, "int-auth", "s3")
        assertEquals(1, authCalls)
        assertTrue("Error" in authText)
        assertFalse("top-secret-key" in authText)
    }

    @Test
    fun `context management runs across turns and GtiApiServer healthz reports healthy and degraded`(@TempDir tempDir: Path) = runBlocking {
        val audit = mutableListOf<String>()
        val seenPrompts = mutableListOf<String>()
        var compactedEvents = 0
        val summarizer = DeterministicEventSummarizer(onSummarized = { compactedEvents += it })
        val deps = minimalDeps(
            intakeLlm = IntakeLlmPort { prompt ->
                seenPrompts.add(prompt)
                ScopeSpec("sonar", "sonar", listOf("sonar"), inScope = true)
            },
            synth = SynthesizerLlmPort { _, _, _, _ -> DossierSynthesisOutput.fromPlainMarkdown("Response.") },
            audit = audit,
            summarizer = summarizer,
            contextConfig = ContextManagementConfig(compactionTokenThreshold = 100, compactionRetentionSize = 1, intakeTurnWindow = 2),
        )
        val app = GovTechWorkflowFactory.createApp(deps, "int-ctx")
        val runner = InMemoryRunner(app)
        val key = SessionKey("int-ctx", "u1", "s-ctx")
        runner.sessionService.createSession(key)

        runner.runAsync(key.userId, key.id!!, newMessage = Content.fromText("user", "First turn about sonar")).toList()
        runner.runAsync(key.userId, key.id!!, newMessage = Content.fromText("user", "Second turn follow up")).toList()
        assertEquals(2, seenPrompts.size)
        assertTrue("First turn about sonar" in seenPrompts[1])
        assertTrue(audit.count { "CONTEXT_BUDGET" in it } >= 4)

        // Append high-token event metadata and trigger ADK compactor cleanly.
        var session = runner.sessionService.getSession(key)!!
        runner.sessionService.appendEvent(
            session,
            Event(
                id = "tok-1", invocationId = "inv-tok", author = "model",
                content = Content.fromText("model", "Long response " + "x".repeat(400)),
                usageMetadata = UsageMetadata(promptTokenCount = 300, candidatesTokenCount = 50, totalTokenCount = 350),
                timestamp = System.currentTimeMillis() + 10_000L,
            ),
        )
        session = runner.sessionService.getSession(key)!!
        TokenThresholdEventCompactor(
            EventsCompactionConfig(summarizer = summarizer, tokenThreshold = 100, eventRetentionSize = 1),
            key.appName, key.userId,
        ).compact(session, runner.sessionService)
        assertTrue(compactedEvents > 0)

        // Headless GtiApiServer /healthz check: healthy vs. degraded (missing DB).
        val existingDb = tempDir.resolve("present.duckdb").also { Files.writeString(it, "stub") }
        val missingDb = tempDir.resolve("missing.duckdb")
        val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

        val healthyPort = freePort()
        val healthyServer = GtiApiServer(AdkServerConfig.inMemory(app, healthyPort), existingDb, mcpHealthzUrl = null)
        healthyServer.start(wait = false)
        try {
            val resp = http.send(JdkHttpRequest.newBuilder(URI.create("http://127.0.0.1:$healthyPort/healthz")).GET().build(), JdkHttpResponse.BodyHandlers.ofString())
            assertEquals(200, resp.statusCode())
            assertTrue("\"status\":\"ok\"" in resp.body())
        } finally {
            healthyServer.stop()
        }

        val degradedPort = freePort()
        val degradedServer = GtiApiServer(AdkServerConfig.inMemory(app, degradedPort), missingDb, mcpHealthzUrl = null)
        degradedServer.start(wait = false)
        try {
            val resp = http.send(JdkHttpRequest.newBuilder(URI.create("http://127.0.0.1:$degradedPort/healthz")).GET().build(), JdkHttpResponse.BodyHandlers.ofString())
            assertEquals(503, resp.statusCode())
            assertTrue("\"status\":\"degraded\"" in resp.body())
        } finally {
            degradedServer.stop()
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private suspend fun runOnce(deps: WorkflowDependencies, appName: String, sessionId: String): Pair<String, String?> {
        val runner = InMemoryRunner(GovTechWorkflowFactory.createApp(deps, appName))
        val key = SessionKey(appName, "u1", sessionId)
        runner.sessionService.createSession(key)
        val events = runner.runAsync(key.userId, key.id!!, newMessage = Content.fromText("user", "sonar")).toList()
        val text = events.mapNotNull { it.content?.text() }.joinToString("\n")
        val session = runner.sessionService.getSession(key)!!
        return text to session.state[SessionKeys.DOSSIER_JSON]?.toString()
    }

    private fun minimalDeps(
        intakeLlm: IntakeLlmPort,
        synth: SynthesizerLlmPort,
        audit: MutableList<String>,
        summarizer: DeterministicEventSummarizer = DeterministicEventSummarizer(),
        contextConfig: ContextManagementConfig = ContextManagementConfig(),
    ) = WorkflowDependencies(
        intakeLlm = intakeLlm,
        sbirSearch = { _, _, _ -> emptyList() },
        embeddingClient = null,
        usptoLookup = UsptoLookupPort { _, _ -> UsptoLookupResult(IpSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList()) },
        usaSpendingLookup = object : com.govtech.intel.clients.UsaSpendingLookupPort {
            override suspend fun lookupVendor(dunsClean: String?, normalizedName: String, dbaAlias: String?, knownSbirContracts: Set<String>) =
                com.govtech.intel.clients.UsaSpendingLookupResult(null, com.govtech.intel.model.SpendSummary(sourceStatus = SourceStatus.VERIFIED_ZERO), emptyList())
            override suspend fun searchNonSbirIncumbents(scope: ScopeSpec, excludeNormalizedNames: Set<String>, limit: Int) =
                emptyList<com.govtech.intel.clients.NonSbirIncumbent>()
        },
        synthesizerLlm = synth,
        eventSummarizer = summarizer,
        contextConfig = contextConfig,
        skipHitl = true,
        auditLogger = AuditLogger(knownSecrets = listOf("top-secret-key"), sink = audit::add),
        knownSecrets = listOf("top-secret-key"),
    )

    private fun writeSampleSbirCsv(path: Path): Path {
        Files.writeString(
            path,
            """
            Company,"Award Title",Agency,Phase,"Award Year","Award Amount",Contract,Duns,Abstract
            "HarborTech LLC","Maritime Sonar Array",DOD,"Phase II",2025,1500000,FA8649-25-C-0100,123456789,"Autonomous maritime sonar array for shallow water."
            """.trimIndent(),
        )
        return path
    }
}
