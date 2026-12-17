/**
 * DuckDB persistence helpers for document metadata, document listing, and
 * ingestion-run audit records.
 */
package com.govtech.intel.ingest.docs

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant

internal object DocumentStore {
    /** Looks up an existing document record by its canonical [sourcePath], or returns null. */
    fun findBySourcePath(conn: Connection, sourcePath: String): StoredDocument? =
        queryOne(conn, "SELECT * FROM documents WHERE source_path = ?", sourcePath)

    /** Looks up a document by exact `document_id` or canonical `source_path`. */
    fun findByIdOrPath(conn: Connection, target: String, normalizedPath: String): StoredDocument? =
        queryOne(conn, "SELECT * FROM documents WHERE document_id = ? OR source_path = ?", target, normalizedPath)

    /** Returns all documents previously recorded under the given canonical [sourceRoot]. */
    fun findBySourceRoot(conn: Connection, sourceRoot: String): List<StoredDocument> {
        val results = mutableListOf<StoredDocument>()
        conn.prepareStatement("SELECT * FROM documents WHERE source_root = ? ORDER BY source_path").use { stmt ->
            stmt.setString(1, sourceRoot)
            stmt.executeQuery().use { rs -> while (rs.next()) results.add(rs.toStoredDocument()) }
        }
        return results
    }

    /** Deletes a single document metadata row by [documentId]. */
    fun deleteDocument(conn: Connection, documentId: String): Boolean =
        conn.prepareStatement("DELETE FROM documents WHERE document_id = ?").use { stmt ->
            stmt.setString(1, documentId)
            stmt.executeUpdate() > 0
        }

    /** Updates the active strategy key and timestamp on an existing document row. */
    fun updateActiveStrategy(conn: Connection, documentId: String, strategyKey: String, now: Instant) {
        conn.prepareStatement("UPDATE documents SET active_strategy_key = ?, updated_at = ? WHERE document_id = ?").use { stmt ->
            stmt.setString(1, strategyKey)
            stmt.setTimestamp(2, Timestamp.from(now))
            stmt.setString(3, documentId)
            stmt.executeUpdate()
        }
    }

    private fun queryOne(conn: Connection, sql: String, vararg params: String): StoredDocument? =
        conn.prepareStatement(sql).use { stmt ->
            params.forEachIndexed { idx, value -> stmt.setString(idx + 1, value) }
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toStoredDocument() else null }
        }

    /**
     * Atomically updates only changed chunk rows via [DocumentChunkStore] and upserts
     * [doc]. Returns the number of chunk rows inserted or replaced.
     */
    fun saveDocumentAndChunks(
        conn: Connection,
        doc: StoredDocument,
        strategyKey: String,
        chunks: List<DocumentChunkDraft>,
        now: Instant,
    ): Int {
        conn.autoCommit = false
        return try {
            val written = DocumentChunkStore.replaceChangedChunks(conn, doc.documentId, strategyKey, chunks, now)
            upsertDocument(conn, doc)
            conn.commit()
            written
        } catch (ex: Exception) {
            conn.rollback()
            throw ex
        } finally {
            conn.autoCommit = true
        }
    }

    /** Inserts or updates a document metadata row without touching its chunks. */
    fun upsertDocument(conn: Connection, doc: StoredDocument) {
        val sql = """
            INSERT INTO documents (
                document_id, source_path, source_root, title, document_type, mime_type,
                content_sha256, size_bytes, active_strategy_key, status, error_message,
                indexed_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (document_id) DO UPDATE SET
                source_root = COALESCE(excluded.source_root, documents.source_root),
                title = excluded.title,
                document_type = excluded.document_type,
                mime_type = excluded.mime_type,
                content_sha256 = excluded.content_sha256,
                size_bytes = excluded.size_bytes,
                active_strategy_key = excluded.active_strategy_key,
                status = excluded.status,
                error_message = excluded.error_message,
                updated_at = excluded.updated_at
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, doc.documentId)
            stmt.setString(2, doc.sourcePath)
            stmt.setNullableString(3, doc.sourceRoot)
            stmt.setString(4, doc.title)
            stmt.setString(5, doc.documentType)
            stmt.setString(6, doc.mimeType)
            stmt.setString(7, doc.contentSha256)
            stmt.setLong(8, doc.sizeBytes)
            stmt.setString(9, doc.activeStrategyKey)
            stmt.setString(10, doc.status)
            stmt.setNullableString(11, doc.errorMessage)
            stmt.setTimestamp(12, Timestamp.from(doc.indexedAt))
            stmt.setTimestamp(13, Timestamp.from(doc.updatedAt))
            stmt.executeUpdate()
        }
    }

    /** Lists all tracked documents ordered by source path with active-strategy chunk counts. */
    fun listDocuments(conn: Connection): List<IndexedDocumentSummary> {
        if (!DocumentSchema.hasDocumentTables(conn)) return emptyList()
        val sql = """
            SELECT d.document_id, d.title, d.source_path, d.document_type,
                   d.active_strategy_key, COUNT(c.chunk_index) AS chunk_count,
                   d.status, d.updated_at
            FROM documents d
            LEFT JOIN document_chunks c
                ON c.document_id = d.document_id
               AND c.strategy_key = d.active_strategy_key
            GROUP BY d.document_id, d.title, d.source_path, d.document_type,
                     d.active_strategy_key, d.status, d.updated_at
            ORDER BY d.source_path
        """.trimIndent()
        val results = mutableListOf<IndexedDocumentSummary>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                while (rs.next()) {
                    results.add(
                        IndexedDocumentSummary(
                            documentId = rs.getString("document_id"),
                            title = rs.getString("title"),
                            sourcePath = rs.getString("source_path"),
                            documentType = rs.getString("document_type"),
                            activeStrategyKey = rs.getString("active_strategy_key"),
                            chunkCount = rs.getInt("chunk_count"),
                            status = rs.getString("status"),
                            updatedAt = rs.getTimestamp("updated_at").toInstant(),
                        ),
                    )
                }
            }
        }
        return results
    }

    /** Appends an audit row for a completed document ingestion run. */
    fun recordRun(conn: Connection, run: DocumentRunRecord) {
        val sql = "INSERT INTO document_ingestion_runs VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, run.runId)
            stmt.setString(2, run.command)
            stmt.setString(3, run.targetPaths.joinToString("\n") { it.toAbsolutePath().normalize().toString() })
            stmt.setString(4, run.embeddingModel)
            stmt.setInt(5, run.dimensions)
            stmt.setInt(6, run.filesAdded)
            stmt.setInt(7, run.filesUpdated)
            stmt.setInt(8, run.filesSkipped)
            stmt.setInt(9, run.filesFailed)
            stmt.setInt(10, run.chunksWritten)
            stmt.setInt(11, run.embeddingsNew)
            stmt.setInt(12, run.embeddingsReused)
            stmt.setTimestamp(13, Timestamp.from(run.startedAt))
            stmt.setTimestamp(14, Timestamp.from(run.completedAt))
            stmt.executeUpdate()
        }
    }

    private fun PreparedStatement.setNullableString(index: Int, value: String?) {
        if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
    }

    private fun ResultSet.toStoredDocument(): StoredDocument = StoredDocument(
        documentId = getString("document_id"),
        sourcePath = getString("source_path"),
        sourceRoot = getString("source_root"),
        title = getString("title"),
        documentType = getString("document_type"),
        mimeType = getString("mime_type"),
        contentSha256 = getString("content_sha256"),
        sizeBytes = getLong("size_bytes"),
        activeStrategyKey = getString("active_strategy_key"),
        status = getString("status"),
        errorMessage = getString("error_message"),
        indexedAt = getTimestamp("indexed_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant(),
    )
}
