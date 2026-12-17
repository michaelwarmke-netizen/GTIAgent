/**
 * Transactional removal of indexed documents (or single strategy partitions),
 * orphan embedding pruning, and corpus-root deletion cleanup for `docs sync`.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.embedding.EmbeddingClient
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Instant
import java.util.UUID

internal object DocumentCorpusManager {
    /**
     * Transactionally removes a document (by ID or path) across all strategy
     * partitions, or only [options].strategyKey when provided. Keeps the document
     * record intact while other strategy partitions remain, and prunes unreferenced
     * embeddings afterward.
     */
    fun remove(conn: Connection, options: DocumentRemoveOptions, now: Instant): DocumentRemoveSummary {
        val runId = UUID.randomUUID().toString()
        if (!DocumentSchema.hasDocumentTables(conn)) {
            return DocumentRemoveSummary(runId, found = false, null, 0, false, emptyList(), 0)
        }
        val normalizedPath = runCatching { Path.of(options.target).toAbsolutePath().normalize().toString() }
            .getOrDefault(options.target)
        val doc = DocumentStore.findByIdOrPath(conn, options.target, normalizedPath)
            ?: return DocumentRemoveSummary(runId, found = false, null, 0, false, emptyList(), 0)

        var chunksDeleted = 0
        var documentDeleted = false
        var remaining = emptyList<String>()
        var pruned = 0

        inTransaction(conn) {
            if (options.strategyKey == null) {
                chunksDeleted = DocumentChunkStore.deleteAllForDocument(conn, doc.documentId)
                documentDeleted = DocumentStore.deleteDocument(conn, doc.documentId)
                remaining = emptyList()
            } else {
                chunksDeleted = DocumentChunkStore.deleteStrategyForDocument(conn, doc.documentId, options.strategyKey)
                remaining = DocumentChunkStore.listStrategiesForDocument(conn, doc.documentId)
                if (remaining.isEmpty()) {
                    documentDeleted = DocumentStore.deleteDocument(conn, doc.documentId)
                } else if (doc.activeStrategyKey == options.strategyKey) {
                    DocumentStore.updateActiveStrategy(conn, doc.documentId, remaining.first(), now)
                }
            }
            pruned = DocumentChunkStore.pruneOrphanedEmbeddings(conn)
        }

        DocumentStore.recordRun(
            conn,
            DocumentRunRecord(
                runId = runId,
                command = "remove",
                targetPaths = listOf(Path.of(doc.sourcePath)),
                embeddingModel = "",
                dimensions = 0,
                filesAdded = 0,
                filesUpdated = 0,
                filesSkipped = 0,
                filesFailed = 0,
                chunksWritten = 0,
                embeddingsNew = 0,
                embeddingsReused = 0,
                startedAt = now,
                completedAt = now,
            ),
        )
        return DocumentRemoveSummary(runId, found = true, doc.documentId, chunksDeleted, documentDeleted, remaining, pruned)
    }

    /**
     * Deletes all documents previously recorded under [normalizedRoot] whose
     * `source_path` is no longer present in [presentPaths], then prunes unreferenced
     * embeddings. Returns `(filesRemoved, chunksDeleted, embeddingsPruned)`.
     */
    fun removeDeletedUnderRoot(
        conn: Connection,
        normalizedRoot: String,
        presentPaths: Set<String>,
    ): Triple<Int, Int, Int> {
        val tracked = DocumentStore.findBySourceRoot(conn, normalizedRoot)
        val stale = tracked.filter { it.sourcePath !in presentPaths }
        if (stale.isEmpty()) return Triple(0, 0, 0)

        var filesRemoved = 0
        var chunksDeleted = 0
        var pruned = 0
        inTransaction(conn) {
            for (doc in stale) {
                chunksDeleted += DocumentChunkStore.deleteAllForDocument(conn, doc.documentId)
                if (DocumentStore.deleteDocument(conn, doc.documentId)) filesRemoved++
            }
            pruned = DocumentChunkStore.pruneOrphanedEmbeddings(conn)
        }
        return Triple(filesRemoved, chunksDeleted, pruned)
    }

    /** Returns true when an already-indexed document matches file hash, strategy, and active embeddings. */
    fun isUnchanged(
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

    /** Records a failed document row without altering any other document or aborting the batch. */
    fun recordFailure(conn: Connection, file: DiscoveredFile, typeKey: String, mimeType: String, message: String, now: Instant) {
        val normalizedPath = file.path.toAbsolutePath().normalize().toString()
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

    private inline fun inTransaction(conn: Connection, block: () -> Unit) {
        conn.autoCommit = false
        try {
            block()
            conn.commit()
        } catch (ex: Exception) {
            conn.rollback()
            throw ex
        } finally {
            conn.autoCommit = true
        }
    }
}
