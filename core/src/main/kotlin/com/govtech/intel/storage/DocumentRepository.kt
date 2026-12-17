/**
 * DuckDB implementation of [DocumentSearchPort] performing hybrid semantic (cosine
 * similarity) and keyword retrieval over a single active chunking strategy partition
 * per document type. Returns empty results cleanly when document tables do not exist.
 */
package com.govtech.intel.storage

import com.govtech.intel.model.ScopeSpec
import java.io.Closeable
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

/** Queries a local DuckDB database for relevant indexed supporting document chunks. */
class DocumentRepository(
    private val connection: Connection,
    private val embeddingModel: String? = null,
    private val defaultStrategyOverrides: Map<String, String> = emptyMap(),
    private val ownsConnection: Boolean = false,
) : DocumentSearchPort, Closeable {

    /** Opens a read-only DuckDB connection to [dbPath]. */
    constructor(
        dbPath: Path,
        embeddingModel: String? = null,
        defaultStrategyOverrides: Map<String, String> = emptyMap(),
    ) : this(
        connection = openReadOnly(dbPath),
        embeddingModel = embeddingModel,
        defaultStrategyOverrides = defaultStrategyOverrides,
        ownsConnection = true,
    )

    override fun searchDocuments(
        scope: ScopeSpec,
        queryEmbedding: FloatArray?,
        limit: Int,
        strategyOverrides: Map<String, String>,
    ): List<DocumentChunkMatch> {
        if (limit <= 0) return emptyList()
        if (!tablesExist("documents", "document_chunks")) return emptyList()

        val effectiveOverrides = defaultStrategyOverrides + strategyOverrides
        val candidateScores = linkedMapOf<String, Double>()

        if (queryEmbedding != null && tablesExist("document_chunk_embeddings")) {
            collectSemanticCandidates(queryEmbedding, effectiveOverrides, limit * 5).forEach { (chunkId, sim) ->
                val current = candidateScores[chunkId] ?: 0.0
                if (sim > current) candidateScores[chunkId] = sim
            }
        }
        collectKeywordCandidates(scope.keywords, effectiveOverrides, limit * 5).forEach { (chunkId, kwScore) ->
            candidateScores[chunkId] = (candidateScores[chunkId] ?: 0.0) + kwScore * 0.25
        }

        return candidateScores.entries
            .sortedByDescending { it.value }
            .take(limit)
            .mapNotNull { (chunkId, score) -> loadChunkMatch(chunkId, score) }
    }

    private fun collectSemanticCandidates(
        queryEmbedding: FloatArray,
        overrides: Map<String, String>,
        limit: Int,
    ): List<Pair<String, Double>> {
        val (strategyClause, strategyParams) = buildStrategyFilter(overrides)
        val modelClause = if (embeddingModel != null) "AND e.embedding_model = ?" else ""
        val sql = """
            SELECT c.chunk_id,
                   list_cosine_similarity(e.embedding, ?::FLOAT[]) AS sim
            FROM document_chunks c
            JOIN documents d ON d.document_id = c.document_id
            JOIN document_chunk_embeddings e ON e.content_hash = c.content_hash
            WHERE d.status = 'indexed'
              AND ($strategyClause)
              AND e.dimensions = ?
              $modelClause
            ORDER BY sim DESC
            LIMIT ?
        """.trimIndent()

        val results = mutableListOf<Pair<String, Double>>()
        connection.prepareStatement(sql).use { stmt ->
            DuckDbVectors.withFloatArray(connection, queryEmbedding) { sqlArray ->
                var idx = 1
                stmt.setObject(idx++, sqlArray)
                strategyParams.forEach { stmt.setString(idx++, it) }
                stmt.setInt(idx++, queryEmbedding.size)
                if (embeddingModel != null) stmt.setString(idx++, embeddingModel)
                stmt.setInt(idx, limit)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) results.add(rs.getString(1) to rs.getDouble(2))
                }
            }
        }
        return results
    }

    private fun collectKeywordCandidates(
        keywords: List<String>,
        overrides: Map<String, String>,
        limit: Int,
    ): List<Pair<String, Double>> {
        val cleaned = keywords.map { it.trim().lowercase() }.filter { it.length >= 2 }.distinct().take(10)
        if (cleaned.isEmpty()) return emptyList()

        val (strategyClause, strategyParams) = buildStrategyFilter(overrides)
        val matchExpr = cleaned.joinToString(" + ") {
            "(CASE WHEN lower(coalesce(d.title, '') || ' ' || coalesce(c.content_text, '')) LIKE ? THEN 1 ELSE 0 END)"
        }
        val sql = """
            SELECT c.chunk_id, ($matchExpr) AS kw_hits
            FROM document_chunks c
            JOIN documents d ON d.document_id = c.document_id
            WHERE d.status = 'indexed'
              AND ($strategyClause)
              AND ($matchExpr) > 0
            ORDER BY kw_hits DESC
            LIMIT ?
        """.trimIndent()

        val results = mutableListOf<Pair<String, Double>>()
        connection.prepareStatement(sql).use { stmt ->
            var idx = 1
            cleaned.forEach { stmt.setString(idx++, "%$it%") }
            strategyParams.forEach { stmt.setString(idx++, it) }
            cleaned.forEach { stmt.setString(idx++, "%$it%") }
            stmt.setInt(idx, limit)
            stmt.executeQuery().use { rs ->
                while (rs.next()) results.add(rs.getString(1) to (rs.getDouble(2) / cleaned.size.toDouble()))
            }
        }
        return results
    }

    private fun buildStrategyFilter(overrides: Map<String, String>): Pair<String, List<String>> {
        if (overrides.isEmpty()) return "c.strategy_key = d.active_strategy_key" to emptyList()
        val entries = overrides.entries.sortedBy { it.key }
        val whenClauses = entries.joinToString(" ") { "WHEN ? THEN ?" }
        val params = entries.flatMap { listOf(it.key.lowercase(), it.value) }
        return "c.strategy_key = CASE d.document_type $whenClauses ELSE d.active_strategy_key END" to params
    }

    private fun loadChunkMatch(chunkId: String, score: Double): DocumentChunkMatch? {
        val sql = """
            SELECT c.document_id, c.chunk_id, c.chunk_index, d.title, d.source_path,
                   d.document_type, c.strategy_key, c.content_text
            FROM document_chunks c
            JOIN documents d ON d.document_id = c.document_id
            WHERE c.chunk_id = ?
            LIMIT 1
        """.trimIndent()
        return connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, chunkId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                DocumentChunkMatch(
                    documentId = rs.getString("document_id"),
                    chunkId = rs.getString("chunk_id"),
                    chunkIndex = rs.getInt("chunk_index"),
                    title = rs.getString("title"),
                    sourcePath = rs.getString("source_path"),
                    documentType = rs.getString("document_type"),
                    strategyKey = rs.getString("strategy_key"),
                    contentText = rs.getString("content_text"),
                    relevanceScore = score,
                )
            }
        }
    }

    private fun tablesExist(vararg names: String): Boolean {
        val sql = "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'main' AND table_name = ?"
        return names.all { name ->
            connection.prepareStatement(sql).use { stmt ->
                stmt.setString(1, name)
                stmt.executeQuery().use { rs -> rs.next() && rs.getInt(1) > 0 }
            }
        }
    }

    override fun close() {
        if (ownsConnection) connection.close()
    }

    private companion object {
        fun openReadOnly(dbPath: Path): Connection {
            val props = Properties().apply { setProperty("duckdb.read_only", "true") }
            return DriverManager.getConnection("jdbc:duckdb:${dbPath.toAbsolutePath()}", props)
        }
    }
}
