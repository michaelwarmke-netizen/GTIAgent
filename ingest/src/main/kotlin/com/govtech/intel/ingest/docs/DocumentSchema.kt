/**
 * DuckDB table definitions for supporting document ingestion: document metadata,
 * strategy-partitioned chunks, content-addressed embeddings, and run audit logs.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.ingest.SbirSchema
import java.sql.Connection

internal object DocumentSchema {
    /**
     * Creates persistent document ingestion tables if they do not already exist.
     * Existing federal R&D grant (SBIR) tables are never modified.
     */
    fun ensureTables(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS documents (
                    document_id VARCHAR PRIMARY KEY,
                    source_path VARCHAR NOT NULL UNIQUE,
                    source_root VARCHAR,
                    title VARCHAR NOT NULL,
                    document_type VARCHAR NOT NULL,
                    mime_type VARCHAR NOT NULL,
                    content_sha256 VARCHAR NOT NULL,
                    size_bytes BIGINT NOT NULL,
                    active_strategy_key VARCHAR NOT NULL,
                    status VARCHAR NOT NULL,
                    error_message VARCHAR,
                    indexed_at TIMESTAMP NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS document_chunks (
                    document_id VARCHAR NOT NULL,
                    strategy_key VARCHAR NOT NULL,
                    chunk_index INT NOT NULL,
                    chunk_id VARCHAR NOT NULL,
                    content_text VARCHAR NOT NULL,
                    content_hash VARCHAR NOT NULL,
                    char_count INT NOT NULL,
                    metadata_json VARCHAR,
                    created_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (document_id, strategy_key, chunk_index)
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS document_chunk_embeddings (
                    content_hash VARCHAR NOT NULL,
                    embedding_model VARCHAR NOT NULL,
                    dimensions INT NOT NULL,
                    embedding FLOAT[] NOT NULL,
                    embedded_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (content_hash, embedding_model, dimensions)
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS document_ingestion_runs (
                    run_id VARCHAR PRIMARY KEY,
                    command VARCHAR NOT NULL,
                    target_paths VARCHAR NOT NULL,
                    embedding_model VARCHAR NOT NULL,
                    dimensions INT NOT NULL,
                    files_added INT NOT NULL,
                    files_updated INT NOT NULL,
                    files_skipped INT NOT NULL,
                    files_failed INT NOT NULL,
                    chunks_written INT NOT NULL,
                    embeddings_new INT NOT NULL,
                    embeddings_reused INT NOT NULL,
                    started_at TIMESTAMP NOT NULL,
                    completed_at TIMESTAMP NOT NULL
                )
                """.trimIndent(),
            )
        }
    }

    /** Returns true if all core document tables are present in the database. */
    fun hasDocumentTables(conn: Connection): Boolean =
        SbirSchema.tablesExist(conn, "documents", "document_chunks")
}
