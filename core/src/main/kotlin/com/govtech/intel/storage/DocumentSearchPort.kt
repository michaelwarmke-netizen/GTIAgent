/**
 * Read-side contract and match model for hybrid semantic and keyword retrieval
 * over indexed supporting document chunks in the local DuckDB database.
 */
package com.govtech.intel.storage

import com.govtech.intel.model.ScopeSpec
import kotlinx.serialization.Serializable

/** Single indexed document chunk returned by hybrid supporting-document search. */
@Serializable
data class DocumentChunkMatch(
    val documentId: String,
    val chunkId: String,
    val chunkIndex: Int,
    val title: String,
    val sourcePath: String,
    val documentType: String,
    val strategyKey: String,
    val contentText: String,
    val relevanceScore: Double,
)

/** Port interface for retrieving relevant supporting document passages for a capability scope. */
fun interface DocumentSearchPort {
    /**
     * Returns up to [limit] document chunks ranked by combined semantic and keyword relevance.
     * [strategyOverrides] maps a lowercase document-type key (e.g., `pdf`) to a strategy key
     * (e.g., `recursive:800:100`) overriding the document's active strategy partition.
     */
    fun searchDocuments(
        scope: ScopeSpec,
        queryEmbedding: FloatArray?,
        limit: Int,
        strategyOverrides: Map<String, String>,
    ): List<DocumentChunkMatch>

    /** Convenience overload searching without per-call strategy overrides. */
    fun searchDocuments(scope: ScopeSpec, queryEmbedding: FloatArray?, limit: Int): List<DocumentChunkMatch> =
        searchDocuments(scope, queryEmbedding, limit, emptyMap())
}
