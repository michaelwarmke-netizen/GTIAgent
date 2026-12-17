/**
 * Orchestrates incremental, content-addressed ingestion and listing of supporting
 * plain-text and Markdown documents in the local DuckDB database.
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
 * Coordinates file discovery, unchanged-file skipping, LangChain4j parsing and
 * chunking, content-addressed embedding reuse, and transactional DuckDB writes.
 * Accepts an injectable [connectionProvider] for offline in-memory DuckDB tests.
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
     * Unchanged files skip parsing, embedding, and document/chunk database writes.
     */
    suspend fun add(options: DocumentAddOptions): DocumentAddSummary {
        val startedAt = clock.instant()
        val files = DocumentFileDiscovery.discover(options.targetPaths)
        val activeEmbedder = if (options.skipEmbeddings) null else embeddingClient
        val counters = RunCounters()

        return withConnection(options.dbPath) { conn ->
            DocumentSchema.ensureTables(conn)
            for (file in files) {
                processFile(conn, file, activeEmbedder, options.batchSize, counters)
            }
            val summary = DocumentAddSummary(
                runId = UUID.randomUUID().toString(),
                filesAdded = counters.added,
                filesUpdated = counters.updated,
                filesSkipped = counters.skipped,
                filesFailed = counters.failed,
                chunksWritten = counters.chunksWritten,
                embeddingsNew = counters.embeddingStats.embeddedNew,
                embeddingsReused = counters.embeddingStats.embeddedReused,
            )
            DocumentStore.recordRun(
                conn,
                DocumentRunRecord(
                    runId = summary.runId,
                    command = "add",
                    targetPaths = options.targetPaths,
                    embeddingModel = activeEmbedder?.modelName.orEmpty(),
                    dimensions = activeEmbedder?.dimensions ?: 0,
                    filesAdded = summary.filesAdded,
                    filesUpdated = summary.filesUpdated,
                    filesSkipped = summary.filesSkipped,
                    filesFailed = summary.filesFailed,
                    chunksWritten = summary.chunksWritten,
                    embeddingsNew = summary.embeddingsNew,
                    embeddingsReused = summary.embeddingsReused,
                    startedAt = startedAt,
                    completedAt = clock.instant(),
                ),
            )
            summary
        }
    }

    /** Returns all tracked documents in [dbPath] ordered by source path. */
    fun listDocuments(dbPath: Path = Path.of("data/sbir_intel.duckdb")): List<IndexedDocumentSummary> {
        if (closeConnection && !Files.isRegularFile(dbPath)) return emptyList()
        return withConnection(dbPath) { conn -> DocumentStore.listDocuments(conn) }
    }

    private suspend fun processFile(
        conn: Connection,
        file: DiscoveredFile,
        embedder: EmbeddingClient?,
        batchSize: Int,
        counters: RunCounters,
    ) {
        val docType = registry.detectType(file.path)
        if (docType == null) {
            if (!file.explicit) {
                counters.skipped++
                return
            }
            recordFailure(conn, file, "unknown", "application/octet-stream", "Unsupported file extension: ${file.path.fileName}")
            counters.failed++
            return
        }

        val normalizedPath = file.path.toAbsolutePath().normalize().toString()
        val strategy = registry.defaultStrategyFor(docType)
        val fileSha256 = Hashing.sha256File(file.path)
        val existing = DocumentStore.findBySourcePath(conn, normalizedPath)

        if (isUnchanged(conn, existing, fileSha256, strategy.key, embedder)) {
            counters.skipped++
            return
        }

        val now = clock.instant()
        val document = registry.parse(file.path)
        val chunks = registry.chunk(document, strategy)
        if (embedder != null) {
            counters.embeddingStats += DocumentEmbeddingStage.embedMissingChunks(conn, chunks, embedder, batchSize, now)
        }

        val record = StoredDocument(
            documentId = existing?.documentId ?: DocumentIds.forSourcePath(normalizedPath),
            sourcePath = normalizedPath,
            sourceRoot = file.sourceRoot?.toAbsolutePath()?.normalize()?.toString(),
            title = DocumentFileDiscovery.deriveTitle(file.path, docType, document.text()),
            documentType = docType.key,
            mimeType = docType.defaultMimeType,
            contentSha256 = fileSha256,
            sizeBytes = Files.size(file.path),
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
        if (existing == null) return false
        if (existing.status != DocumentStatus.INDEXED.key) return false
        if (existing.contentSha256 != fileSha256) return false
        if (existing.activeStrategyKey != strategyKey) return false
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
                documentId = DocumentIds.forSourcePath(normalizedPath),
                sourcePath = normalizedPath,
                sourceRoot = file.sourceRoot?.toAbsolutePath()?.normalize()?.toString(),
                title = file.path.fileName?.toString().orEmpty(),
                documentType = typeKey,
                mimeType = mimeType,
                contentSha256 = "",
                sizeBytes = if (Files.isRegularFile(file.path)) Files.size(file.path) else 0L,
                activeStrategyKey = "",
                status = DocumentStatus.FAILED.key,
                errorMessage = message,
                indexedAt = now,
                updatedAt = now,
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

    private class RunCounters(
        var added: Int = 0,
        var updated: Int = 0,
        var skipped: Int = 0,
        var failed: Int = 0,
        var chunksWritten: Int = 0,
        var embeddingStats: EmbeddingStats = EmbeddingStats(),
    )
}
