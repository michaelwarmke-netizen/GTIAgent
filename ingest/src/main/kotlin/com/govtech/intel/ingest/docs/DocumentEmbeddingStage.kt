/**
 * Content-addressed embedding stage for document chunks. Checks which unique
 * chunk hashes already exist for the active model and dimension partition and
 * calls the embedding client only for genuinely new content.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.storage.DuckDbVectors
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant

internal data class EmbeddingStats(
    val embeddedNew: Int = 0,
    val embeddedReused: Int = 0,
) {
    operator fun plus(other: EmbeddingStats): EmbeddingStats =
        EmbeddingStats(embeddedNew + other.embeddedNew, embeddedReused + other.embeddedReused)
}

internal object DocumentEmbeddingStage {
    /**
     * Ensures every unique chunk in [chunks] has a stored vector for [client]'s
     * model and dimensions, returning counts of newly embedded vs. reused chunks.
     */
    suspend fun embedMissingChunks(
        conn: Connection,
        chunks: List<DocumentChunkDraft>,
        client: EmbeddingClient,
        batchSize: Int,
        now: Instant,
    ): EmbeddingStats {
        if (chunks.isEmpty()) return EmbeddingStats()

        val uniqueByHash = linkedMapOf<String, String>()
        for (chunk in chunks) {
            uniqueByHash.putIfAbsent(chunk.contentHash, chunk.contentText)
        }

        val existingHashes = findExistingHashes(conn, uniqueByHash.keys, client.modelName, client.dimensions)
        val pending = uniqueByHash.entries.filter { it.key !in existingHashes }
        val reusedCount = chunks.size - pending.size

        for (batch in pending.chunked(batchSize)) {
            val vectors = client.embedBatch(batch.map { it.value }, EmbeddingTaskType.RETRIEVAL_DOCUMENT)
            if (vectors.size != batch.size) {
                throw IllegalStateException("Expected ${batch.size} embeddings, got ${vectors.size}.")
            }
            upsertEmbeddings(conn, batch, vectors, client, now)
        }
        return EmbeddingStats(embeddedNew = pending.size, embeddedReused = reusedCount)
    }

    /** Returns the subset of [hashes] already stored for ([modelName], [dimensions]). */
    fun findExistingHashes(
        conn: Connection,
        hashes: Collection<String>,
        modelName: String,
        dimensions: Int,
    ): Set<String> {
        if (hashes.isEmpty()) return emptySet()
        val found = mutableSetOf<String>()
        for (group in hashes.distinct().chunked(500)) {
            val placeholders = group.joinToString(",") { "?" }
            val sql = """
                SELECT content_hash
                FROM document_chunk_embeddings
                WHERE embedding_model = ? AND dimensions = ? AND content_hash IN ($placeholders)
            """.trimIndent()
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, modelName)
                stmt.setInt(2, dimensions)
                group.forEachIndexed { idx, hash -> stmt.setString(3 + idx, hash) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) found.add(rs.getString(1))
                }
            }
        }
        return found
    }

    private fun upsertEmbeddings(
        conn: Connection,
        batch: List<Map.Entry<String, String>>,
        vectors: List<FloatArray>,
        client: EmbeddingClient,
        now: Instant,
    ) {
        val sql = """
            INSERT INTO document_chunk_embeddings (
                content_hash, embedding_model, dimensions, embedding, embedded_at
            ) VALUES (?, ?, ?, ?::FLOAT[], ?)
            ON CONFLICT (content_hash, embedding_model, dimensions) DO NOTHING
        """.trimIndent()
        val timestamp = Timestamp.from(now)
        conn.prepareStatement(sql).use { stmt ->
            batch.forEachIndexed { idx, (contentHash, _) ->
                DuckDbVectors.withFloatArray(conn, vectors[idx]) { sqlArray ->
                    stmt.setString(1, contentHash)
                    stmt.setString(2, client.modelName)
                    stmt.setInt(3, client.dimensions)
                    stmt.setObject(4, sqlArray)
                    stmt.setTimestamp(5, timestamp)
                    stmt.executeUpdate()
                }
            }
        }
    }
}
