/**
 * Orchestrates incremental, content-addressed ingestion and listing of multi-format
 * supporting documents in the local DuckDB database.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.security.Hashing
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Clock
import java.util.UUID

/**
 * Coordinates file discovery, MIME classification, unchanged-file skipping,
 * off-the-shelf parsing and chunking, content-addressed embedding reuse, failure
 * isolation, and transactional DuckDB writes.
 */
class DocumentIngestionPipeline(
    private val embeddingClient: EmbeddingClient? = null,
    private val registry: DocumentTypeRegistry = DocumentTypeRegistry(),
    private val clock: Clock = Clock.systemUTC(),
    private val connectionProvider: (Path) -> Connection = DocumentFileDiscovery::openFileConnection,
    private val closeConnection: Boolean = true,
) {
    /**
     * Adds or incrementally updates all discovered files under [options].targetPaths.
     * Unchanged files skip parsing, embedding, and document/chunk writes; invalid
     * files are recorded as failed without aborting the rest of the batch.
     */
    suspend fun add(options: DocumentAddOptions): DocumentAddSummary {
        val startedAt = clock.instant()
        val files = DocumentFileDiscovery.discover(options.targetPaths)
        val activeEmbedder = if (options.skipEmbeddings) null else embeddingClient
        val counters = RunCounters()

        return withConnection(options.dbPath) { conn ->
            DocumentSchema.ensureTables(conn)
            for (file in files) {
                processFileSafely(conn, file, activeEmbedder, options, counters)
            }
            val summary = counters.toSummary(UUID.randomUUID().toString())
            DocumentStore.recordRun(conn, counters.toRunRecord("add", summary, options, activeEmbedder, startedAt, clock.instant()))
            summary
        }
    }

    /** Removes a document (or a single strategy partition) and prunes orphaned embeddings. */
    fun remove(options: DocumentRemoveOptions): DocumentRemoveSummary {
        if (closeConnection && !Files.isRegularFile(options.dbPath)) {
            return DocumentRemoveSummary(UUID.randomUUID().toString(), false, null, 0, false, emptyList(), 0)
        }
        return withConnection(options.dbPath) { conn ->
            DocumentCorpusManager.remove(conn, options, clock.instant())
        }
    }

    /** Reconciles [options].rootDir: adds new, updates changed, skips unchanged, removes deleted under that root. */
    suspend fun sync(options: DocumentSyncOptions): DocumentSyncSummary {
        val normalizedRoot = options.rootDir.toAbsolutePath().normalize()
        require(Files.isDirectory(normalizedRoot)) { "Sync root is not a directory: ${options.rootDir}" }
        val startedAt = clock.instant()
        val addOptions = options.toAddOptions()
        val files = DocumentFileDiscovery.discover(listOf(normalizedRoot))
        val presentPaths = files.map { it.path.toAbsolutePath().normalize().toString() }.toSet()
        val activeEmbedder = if (options.skipEmbeddings) null else embeddingClient
        val counters = RunCounters()

        return withConnection(options.dbPath) { conn ->
            DocumentSchema.ensureTables(conn)
            for (file in files) processFileSafely(conn, file, activeEmbedder, addOptions, counters)
            val (removed, chunksDeleted, pruned) =
                DocumentCorpusManager.removeDeletedUnderRoot(conn, normalizedRoot.toString(), presentPaths)
            val summary = counters.toSummary(UUID.randomUUID().toString())
            DocumentStore.recordRun(conn, counters.toRunRecord("sync", summary, addOptions, activeEmbedder, startedAt, clock.instant()))
            DocumentSyncSummary(
                summary.runId, summary.filesAdded, summary.filesUpdated, summary.filesSkipped,
                summary.filesFailed, removed, summary.chunksWritten, chunksDeleted,
                summary.embeddingsNew, summary.embeddingsReused, pruned,
            )
        }
    }

    /** Returns all tracked documents in [dbPath] ordered by source path. */
    fun listDocuments(dbPath: Path = Path.of("data/sbir_intel.duckdb")): List<IndexedDocumentSummary> {
        if (closeConnection && !Files.isRegularFile(dbPath)) return emptyList()
        return withConnection(dbPath) { conn -> DocumentStore.listDocuments(conn) }
    }

    private suspend fun processFileSafely(
        conn: Connection,
        file: DiscoveredFile,
        embedder: EmbeddingClient?,
        options: DocumentAddOptions,
        counters: RunCounters,
    ) {
        var detectedTypeKey = "unknown"
        var detectedMime = "application/octet-stream"
        try {
            val sizeBytes = Files.size(file.path)
            require(sizeBytes > 0L) { "Document is empty (0 bytes)." }
            require(sizeBytes <= options.maxFileSizeBytes) {
                "File size ($sizeBytes bytes) exceeds maximum limit of ${options.maxFileSizeBytes} bytes."
            }

            val detected = registry.detectFormat(file.path)
            detectedMime = detected.mimeType
            val docType = detected.documentType
                ?: throw IllegalArgumentException("Unsupported file type: $detectedMime")
            detectedTypeKey = docType.key

            processSupportedFile(conn, file, docType, detectedMime, sizeBytes, embedder, options, counters)
        } catch (ex: Exception) {
            val message = ex.message?.takeIf { it.isNotBlank() } ?: ex.javaClass.simpleName
            DocumentCorpusManager.recordFailure(conn, file, detectedTypeKey, detectedMime, message, clock.instant())
            counters.failed++
        }
    }

    private suspend fun processSupportedFile(
        conn: Connection,
        file: DiscoveredFile,
        docType: DocumentType,
        mimeType: String,
        sizeBytes: Long,
        embedder: EmbeddingClient?,
        options: DocumentAddOptions,
        counters: RunCounters,
    ) {
        val normalizedPath = file.path.toAbsolutePath().normalize().toString()
        val strategy = registry.strategyFor(docType, options.strategyOverrides)
        val fileSha256 = Hashing.sha256File(file.path)
        val existing = DocumentStore.findBySourcePath(conn, normalizedPath)

        if (DocumentCorpusManager.isUnchanged(conn, existing, fileSha256, strategy.key, embedder)) {
            counters.skipped++
            return
        }

        val now = clock.instant()
        val document = registry.parse(file.path, docType, options.toParseOptions())
        val chunks = registry.chunk(document, strategy)
        require(chunks.isNotEmpty()) { "Document produced no indexable chunks." }
        if (embedder != null) {
            counters.embeddingStats += DocumentEmbeddingStage.embedMissingChunks(conn, chunks, embedder, options.batchSize, now)
        }

        val record = StoredDocument(
            documentId = existing?.documentId ?: DocumentIds.forSourcePath(normalizedPath),
            sourcePath = normalizedPath,
            sourceRoot = file.sourceRoot?.toAbsolutePath()?.normalize()?.toString(),
            title = DocumentFileDiscovery.deriveTitle(file.path, docType, document.text()),
            documentType = docType.key,
            mimeType = mimeType,
            contentSha256 = fileSha256,
            sizeBytes = sizeBytes,
            activeStrategyKey = strategy.key,
            status = DocumentStatus.INDEXED.key,
            errorMessage = null,
            indexedAt = existing?.indexedAt ?: now,
            updatedAt = now,
        )
        counters.chunksWritten += DocumentStore.saveDocumentAndChunks(conn, record, strategy.key, chunks, now)
        if (existing == null) counters.added++ else counters.updated++
    }

    private inline fun <T> withConnection(dbPath: Path, block: (Connection) -> T): T {
        val conn = connectionProvider(dbPath)
        return try {
            block(conn)
        } finally {
            if (closeConnection) conn.close()
        }
    }

    private class RunCounters {
        var added = 0; var updated = 0; var skipped = 0; var failed = 0; var chunksWritten = 0
        var embeddingStats = EmbeddingStats()
        fun toSummary(runId: String) = DocumentAddSummary(
            runId, added, updated, skipped, failed, chunksWritten, embeddingStats.embeddedNew, embeddingStats.embeddedReused,
        )
        fun toRunRecord(
            command: String, s: DocumentAddSummary, opts: DocumentAddOptions,
            embedder: EmbeddingClient?, startedAt: java.time.Instant, completedAt: java.time.Instant,
        ) = DocumentRunRecord(
            s.runId, command, opts.targetPaths, embedder?.modelName.orEmpty(), embedder?.dimensions ?: 0,
            s.filesAdded, s.filesUpdated, s.filesSkipped, s.filesFailed,
            s.chunksWritten, s.embeddingsNew, s.embeddingsReused, startedAt, completedAt,
        )
    }
}
