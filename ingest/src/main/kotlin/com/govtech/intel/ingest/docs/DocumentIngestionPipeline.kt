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
            DocumentStore.recordRun(conn, counters.toRunRecord(summary, options, activeEmbedder, startedAt, clock.instant()))
            summary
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
            recordFailure(conn, file, detectedTypeKey, detectedMime, message)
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
        val strategy = registry.defaultStrategyFor(docType)
        val fileSha256 = Hashing.sha256File(file.path)
        val existing = DocumentStore.findBySourcePath(conn, normalizedPath)

        if (isUnchanged(conn, existing, fileSha256, strategy.key, embedder)) {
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

    private fun isUnchanged(
        conn: Connection,
        existing: StoredDocument?,
        fileSha256: String,
        strategyKey: String,
        embedder: EmbeddingClient?,
    ): Boolean {
        if (existing == null || existing.status != DocumentStatus.INDEXED.key) return false
        if (existing.contentSha256 != fileSha256 || existing.activeStrategyKey != strategyKey) return false
        val existingHashes = DocumentChunkStore.loadChunkHashes(conn, existing.documentId, strategyKey).values
        if (existingHashes.isEmpty()) return false
        if (embedder == null) return true
        val embedded = DocumentEmbeddingStage.findExistingHashes(conn, existingHashes, embedder.modelName, embedder.dimensions)
        return existingHashes.all { it in embedded }
    }

    private fun recordFailure(conn: Connection, file: DiscoveredFile, typeKey: String, mimeType: String, message: String) {
        val normalizedPath = file.path.toAbsolutePath().normalize().toString()
        val now = clock.instant()
        DocumentStore.upsertDocument(
            conn,
            StoredDocument(
                DocumentIds.forSourcePath(normalizedPath), normalizedPath,
                file.sourceRoot?.toAbsolutePath()?.normalize()?.toString(),
                file.path.fileName?.toString().orEmpty(), typeKey, mimeType, "",
                if (Files.isRegularFile(file.path)) Files.size(file.path) else 0L,
                "", DocumentStatus.FAILED.key, message.take(1_000), now, now,
            ),
        )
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
        var added = 0
        var updated = 0
        var skipped = 0
        var failed = 0
        var chunksWritten = 0
        var embeddingStats = EmbeddingStats()
        fun toSummary(runId: String) = DocumentAddSummary(
            runId, added, updated, skipped, failed, chunksWritten,
            embeddingStats.embeddedNew, embeddingStats.embeddedReused,
        )
        fun toRunRecord(
            s: DocumentAddSummary,
            opts: DocumentAddOptions,
            embedder: EmbeddingClient?,
            startedAt: java.time.Instant,
            completedAt: java.time.Instant,
        ) = DocumentRunRecord(
            s.runId, "add", opts.targetPaths, embedder?.modelName.orEmpty(), embedder?.dimensions ?: 0,
            s.filesAdded, s.filesUpdated, s.filesSkipped, s.filesFailed,
            s.chunksWritten, s.embeddingsNew, s.embeddingsReused, startedAt, completedAt,
        )
    }
}
