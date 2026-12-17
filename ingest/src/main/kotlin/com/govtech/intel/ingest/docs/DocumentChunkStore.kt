/**
 * DuckDB persistence helpers for reading and incrementally updating
 * strategy-partitioned rows in the `document_chunks` table.
 */
package com.govtech.intel.ingest.docs

import java.sql.Connection
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant

internal object DocumentChunkStore {
    /** Returns a map of `chunk_index -> content_hash` for one document and strategy partition. */
    fun loadChunkHashes(conn: Connection, documentId: String, strategyKey: String): Map<Int, String> {
        val sql = "SELECT chunk_index, content_hash FROM document_chunks WHERE document_id = ? AND strategy_key = ?"
        val hashes = mutableMapOf<Int, String>()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, documentId)
            stmt.setString(2, strategyKey)
            stmt.executeQuery().use { rs ->
                while (rs.next()) hashes[rs.getInt(1)] = rs.getString(2)
            }
        }
        return hashes
    }

    /**
     * Replaces only chunk rows whose content hash differs from [chunks] and deletes
     * trailing indices beyond the new chunk count. Must be called inside a transaction
     * when paired with a document metadata update.
     */
    fun replaceChangedChunks(
        conn: Connection,
        documentId: String,
        strategyKey: String,
        chunks: List<DocumentChunkDraft>,
        now: Instant,
    ): Int {
        val existingByIndex = loadChunkHashes(conn, documentId, strategyKey)
        val removedIndices = existingByIndex.keys.filter { it >= chunks.size }
        val changedChunks = chunks.filter { existingByIndex[it.chunkIndex] != it.contentHash }

        deleteChunkIndices(conn, documentId, strategyKey, removedIndices + changedChunks.map { it.chunkIndex })
        insertChunks(conn, documentId, strategyKey, changedChunks, now)
        return changedChunks.size
    }

    /** Deletes every chunk row belonging to [documentId] across all strategy partitions. */
    fun deleteAllForDocument(conn: Connection, documentId: String): Int =
        conn.prepareStatement("DELETE FROM document_chunks WHERE document_id = ?").use { stmt ->
            stmt.setString(1, documentId)
            stmt.executeUpdate()
        }

    /** Deletes only the chunk partition for ([documentId], [strategyKey]). */
    fun deleteStrategyForDocument(conn: Connection, documentId: String, strategyKey: String): Int =
        conn.prepareStatement("DELETE FROM document_chunks WHERE document_id = ? AND strategy_key = ?").use { stmt ->
            stmt.setString(1, documentId)
            stmt.setString(2, strategyKey)
            stmt.executeUpdate()
        }

    /** Returns distinct strategy keys currently stored for [documentId], sorted ascending. */
    fun listStrategiesForDocument(conn: Connection, documentId: String): List<String> {
        val sql = "SELECT DISTINCT strategy_key FROM document_chunks WHERE document_id = ? ORDER BY strategy_key"
        val keys = mutableListOf<String>()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, documentId)
            stmt.executeQuery().use { rs -> while (rs.next()) keys.add(rs.getString(1)) }
        }
        return keys
    }

    /** Deletes content-addressed embeddings no longer referenced by any remaining chunk row. */
    fun pruneOrphanedEmbeddings(conn: Connection): Int {
        val sql = """
            DELETE FROM document_chunk_embeddings
            WHERE content_hash NOT IN (SELECT DISTINCT content_hash FROM document_chunks)
        """.trimIndent()
        return conn.createStatement().use { it.executeUpdate(sql) }
    }

    private fun deleteChunkIndices(conn: Connection, documentId: String, strategyKey: String, indices: List<Int>) {
        if (indices.isEmpty()) return
        for (group in indices.distinct().chunked(500)) {
            val placeholders = group.joinToString(",") { "?" }
            val sql = "DELETE FROM document_chunks WHERE document_id = ? AND strategy_key = ? AND chunk_index IN ($placeholders)"
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, documentId)
                stmt.setString(2, strategyKey)
                group.forEachIndexed { idx, chunkIdx -> stmt.setInt(3 + idx, chunkIdx) }
                stmt.executeUpdate()
            }
        }
    }

    private fun insertChunks(
        conn: Connection,
        documentId: String,
        strategyKey: String,
        chunks: List<DocumentChunkDraft>,
        now: Instant,
    ) {
        if (chunks.isEmpty()) return
        val sql = "INSERT INTO document_chunks VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
        val timestamp = Timestamp.from(now)
        conn.prepareStatement(sql).use { stmt ->
            for (chunk in chunks) {
                stmt.setString(1, documentId)
                stmt.setString(2, strategyKey)
                stmt.setInt(3, chunk.chunkIndex)
                stmt.setString(4, chunk.chunkId(documentId, strategyKey))
                stmt.setString(5, chunk.contentText)
                stmt.setString(6, chunk.contentHash)
                stmt.setInt(7, chunk.charCount)
                if (chunk.metadataJson == null) stmt.setNull(8, Types.VARCHAR) else stmt.setString(8, chunk.metadataJson)
                stmt.setTimestamp(9, timestamp)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }
}
