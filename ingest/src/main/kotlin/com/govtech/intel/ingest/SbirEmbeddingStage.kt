/**
 * Incremental embedding stage that hashes award text, skips unchanged vectors for
 * the active model/dimension partition, and computes intra-vendor cosine similarity.
 */
package com.govtech.intel.ingest

import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.security.Hashing
import com.govtech.intel.storage.DuckDbVectors
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import kotlin.math.sqrt

internal object SbirEmbeddingStage {
    private data class PendingEmbedding(val awardKey: String, val contentHash: String, val text: String)

    suspend fun embedEligibleRows(
        conn: Connection,
        rows: List<ParsedAwardRow>,
        options: IngestOptions,
        client: EmbeddingClient,
        now: Instant,
    ): Pair<Int, Int> {
        val existingHashes = loadExistingHashes(conn, client.modelName, client.dimensions)
        val pending = mutableListOf<PendingEmbedding>()
        var reusedCount = 0

        for (row in rows) {
            if (!isEligible(row, options)) continue
            val text = "${row.awardTitle}\n\n${row.abstractText}".take(6_000)
            val hash = Hashing.sha256Hex(text)
            if (existingHashes[row.awardKey] == hash) {
                reusedCount++
                continue
            }
            pending.add(PendingEmbedding(row.awardKey, hash, text))
        }

        var embeddedNew = 0
        for (batch in pending.chunked(options.batchSize)) {
            val vectors = client.embedBatch(batch.map { it.text }, EmbeddingTaskType.RETRIEVAL_DOCUMENT)
            upsertBatch(conn, batch, vectors, client, now)
            embeddedNew += batch.size
        }
        return embeddedNew to reusedCount
    }

    fun loadVendorEmbeddingsCapped(conn: Connection, modelName: String?): Map<String, List<FloatArray>> {
        val modelClause = if (modelName != null) "WHERE e.embedding_model = ?" else ""
        val sql = """
            SELECT vendor_key, embedding
            FROM (
                SELECT a.vendor_key, e.embedding,
                       ROW_NUMBER() OVER (PARTITION BY a.vendor_key ORDER BY a.award_year DESC, a.award_key) AS rn
                FROM sbir_awards_staging a
                JOIN sbir_award_embeddings e ON e.award_key = a.award_key
                $modelClause
            )
            WHERE rn <= 30
        """.trimIndent()

        val map = mutableMapOf<String, MutableList<FloatArray>>()
        conn.prepareStatement(sql).use { stmt ->
            if (modelName != null) stmt.setString(1, modelName)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val vec = DuckDbVectors.toFloatArrayOrNull(rs.getArray(2)) ?: continue
                    map.getOrPut(rs.getString(1)) { mutableListOf() }.add(vec)
                }
            }
        }
        return map
    }

    fun computeMeanPairwiseCosine(vectors: List<FloatArray>): Double? {
        if (vectors.size < 2) return null
        val norms = DoubleArray(vectors.size) { idx ->
            sqrt(vectors[idx].sumOf { it.toDouble() * it.toDouble() })
        }
        var totalSim = 0.0
        var pairCount = 0
        for (i in vectors.indices) {
            for (j in i + 1 until vectors.size) {
                val denom = norms[i] * norms[j]
                if (denom == 0.0 || vectors[i].size != vectors[j].size) continue
                var dot = 0.0
                for (k in vectors[i].indices) dot += vectors[i][k].toDouble() * vectors[j][k].toDouble()
                totalSim += dot / denom
                pairCount++
            }
        }
        return if (pairCount == 0) null else totalSim / pairCount.toDouble()
    }

    private fun isEligible(row: ParsedAwardRow, options: IngestOptions): Boolean {
        if (row.abstractText.isBlank()) return false
        if (options.embedAll) return true
        val agencyOk = options.agencyFilter == null ||
            options.agencyFilter.equals("all", ignoreCase = true) ||
            row.agency.equals(options.agencyFilter, ignoreCase = true)
        val yearOk = options.minYear == null || row.awardYear >= options.minYear
        return agencyOk && yearOk
    }

    private fun loadExistingHashes(conn: Connection, modelName: String, dimensions: Int): Map<String, String> {
        val sql = "SELECT award_key, content_hash FROM sbir_award_embeddings WHERE embedding_model = ? AND dimensions = ?"
        val hashes = mutableMapOf<String, String>()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, modelName)
            stmt.setInt(2, dimensions)
            stmt.executeQuery().use { rs ->
                while (rs.next()) hashes[rs.getString(1)] = rs.getString(2)
            }
        }
        return hashes
    }

    private fun upsertBatch(
        conn: Connection,
        batch: List<PendingEmbedding>,
        vectors: List<FloatArray>,
        client: EmbeddingClient,
        now: Instant,
    ) {
        val sql = """
            INSERT OR REPLACE INTO sbir_award_embeddings (
                award_key, embedding_model, dimensions, content_hash, embedding, embedded_at
            ) VALUES (?, ?, ?, ?, ?::FLOAT[], ?)
        """.trimIndent()
        val timestamp = Timestamp.from(now)
        conn.prepareStatement(sql).use { stmt ->
            batch.forEachIndexed { idx, item ->
                DuckDbVectors.withFloatArray(conn, vectors[idx]) { sqlArray ->
                    stmt.setString(1, item.awardKey)
                    stmt.setString(2, client.modelName)
                    stmt.setInt(3, client.dimensions)
                    stmt.setString(4, item.contentHash)
                    stmt.setObject(5, sqlArray)
                    stmt.setTimestamp(6, timestamp)
                    stmt.executeUpdate()
                }
            }
        }
    }
}
