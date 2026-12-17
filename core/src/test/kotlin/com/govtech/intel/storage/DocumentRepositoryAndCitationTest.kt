package com.govtech.intel.storage

import com.govtech.intel.dossier.CitationVerifier
import com.govtech.intel.dossier.VerifiedCitationRegistryBuilder
import com.govtech.intel.model.DataCompletenessSummary
import com.govtech.intel.model.LandscapeVerdict
import com.govtech.intel.model.OverallDataStatus
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DocumentRepositoryAndCitationTest {
    private val scope = ScopeSpec(
        capabilityAreaSummary = "Autonomous maritime sonar",
        semanticQuery = "autonomous maritime sonar",
        keywords = listOf("sonar", "maritime"),
    )

    @Test
    fun `returns empty list cleanly when document tables do not exist`() {
        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            val repo = DocumentRepository(conn)
            val hits = repo.searchDocuments(scope, FloatArray(4) { 0.5f }, limit = 5)
            assertTrue(hits.isEmpty())
        }
    }

    @Test
    fun `filters to a single active strategy partition per type and honors strategy overrides without duplicates`() {
        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            createDocumentTables(conn)
            conn.createStatement().use { stmt ->
                stmt.execute(
                    """
                    INSERT INTO documents VALUES
                    ('doc-1', '/tmp/a.pdf', NULL, 'Maritime Sonar Brief', 'pdf', 'application/pdf', 'h1', 100, 'sentence:1000:150', 'indexed', NULL, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
                    ('doc-bad', '/tmp/bad.pdf', NULL, 'Corrupt Sonar PDF', 'pdf', 'application/pdf', '', 10, 'sentence:1000:150', 'failed', 'corrupt', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    INSERT INTO document_chunks VALUES
                    ('doc-1', 'sentence:1000:150', 0, 'c-sent-0', 'Maritime sonar array from sentence partition.', 'hash-sent', 45, NULL, CURRENT_TIMESTAMP),
                    ('doc-1', 'recursive:800:100', 0, 'c-rec-0', 'Maritime sonar array from recursive partition.', 'hash-rec', 46, NULL, CURRENT_TIMESTAMP),
                    ('doc-bad', 'sentence:1000:150', 0, 'c-bad-0', 'Maritime sonar corrupt chunk.', 'hash-bad', 29, NULL, CURRENT_TIMESTAMP)
                    """.trimIndent(),
                )
                stmt.execute(
                    """
                    INSERT INTO document_chunk_embeddings VALUES
                    ('hash-sent', 'm1', 4, [1.0, 0.0, 0.0, 0.0]::FLOAT[], CURRENT_TIMESTAMP),
                    ('hash-rec', 'm1', 4, [1.0, 0.0, 0.0, 0.0]::FLOAT[], CURRENT_TIMESTAMP),
                    ('hash-bad', 'm1', 4, [1.0, 0.0, 0.0, 0.0]::FLOAT[], CURRENT_TIMESTAMP)
                    """.trimIndent(),
                )
            }

            val repo = DocumentRepository(conn, embeddingModel = "m1")
            val queryVec = floatArrayOf(1.0f, 0.0f, 0.0f, 0.0f)

            // Default: only active_strategy_key ('sentence:1000:150') and indexed docs are returned.
            val defaultHits = repo.searchDocuments(scope, queryVec, limit = 10)
            assertEquals(1, defaultHits.size)
            assertEquals("c-sent-0", defaultHits.single().chunkId)
            assertEquals("sentence:1000:150", defaultHits.single().strategyKey)
            assertTrue(defaultHits.single().relevanceScore > 1.0) // cosine 1.0 + keyword bonus

            // Override pdf strategy to 'recursive:800:100': switches cleanly without duplicate hits.
            val overrideHits = repo.searchDocuments(scope, queryVec, limit = 10, strategyOverrides = mapOf("pdf" to "recursive:800:100"))
            assertEquals(1, overrideHits.size)
            assertEquals("c-rec-0", overrideHits.single().chunkId)
            assertEquals("recursive:800:100", overrideHits.single().strategyKey)
        }
    }

    @Test
    fun `extracts DOC IDs, dollars, contract IDs, and patents into citation registry and rejects hallucinations`() {
        val landscape = ScoredLandscape(
            landscapeVerdict = LandscapeVerdict.BUILD,
            verdictRationale = "White space",
            appliedWeights = ScoringWeights.DEFAULT,
            dataCompletenessSummary = DataCompletenessSummary(OverallDataStatus.COMPLETE, SourceStatus.VERIFIED_ZERO, SourceStatus.VERIFIED_ZERO, 0),
            vendors = emptyList(),
        )
        val chunk = DocumentChunkMatch(
            documentId = "doc-abc123",
            chunkId = "c1",
            chunkIndex = 0,
            title = "Brief",
            sourcePath = "/tmp/brief.md",
            documentType = "markdown",
            strategyKey = "markdown_heading:1200:150",
            contentText = "The memo references contract W911NF-26-C-0042 for $2.4M and patent US11,500,123B2.",
            relevanceScore = 0.9,
        )

        val registry = VerifiedCitationRegistryBuilder.build(landscape, supportingDocuments = listOf(chunk))
        assertTrue("doc-abc123" in registry.documentIds)

        val validProse = "According to [DOC:doc-abc123], contract W911NF-26-C-0042 was funded at $2.4M citing US11,500,123B2."
        val validCheck = CitationVerifier.verify(validProse, registry)
        assertTrue(validCheck.passed, "Expected valid doc citation to pass, offending=${validCheck.offendingTokens}")

        val badProse = "Fabricated [DOC:doc-missing], fake $7.7M, fake FA9999-26-C-1111, and wrong source [SBIR:W911NF-26-C-0042]."
        val badCheck = CitationVerifier.verify(badProse, registry)
        assertFalse(badCheck.passed)
        assertTrue(badCheck.offendingTokens.any { "doc-missing" in it })
        assertTrue(badCheck.offendingTokens.any { "$7.7M" in it })
        assertTrue(badCheck.offendingTokens.any { "FA9999-26-C-1111" in it })
        assertTrue(badCheck.offendingTokens.any { "[SBIR:W911NF-26-C-0042]" in it })
    }

    private fun createDocumentTables(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                CREATE TABLE documents (
                    document_id VARCHAR PRIMARY KEY, source_path VARCHAR NOT NULL UNIQUE, source_root VARCHAR,
                    title VARCHAR NOT NULL, document_type VARCHAR NOT NULL, mime_type VARCHAR NOT NULL,
                    content_sha256 VARCHAR NOT NULL, size_bytes BIGINT NOT NULL, active_strategy_key VARCHAR NOT NULL,
                    status VARCHAR NOT NULL, error_message VARCHAR, indexed_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE document_chunks (
                    document_id VARCHAR NOT NULL, strategy_key VARCHAR NOT NULL, chunk_index INT NOT NULL,
                    chunk_id VARCHAR NOT NULL, content_text VARCHAR NOT NULL, content_hash VARCHAR NOT NULL,
                    char_count INT NOT NULL, metadata_json VARCHAR, created_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (document_id, strategy_key, chunk_index)
                )
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE document_chunk_embeddings (
                    content_hash VARCHAR NOT NULL, embedding_model VARCHAR NOT NULL, dimensions INT NOT NULL,
                    embedding FLOAT[] NOT NULL, embedded_at TIMESTAMP NOT NULL,
                    PRIMARY KEY (content_hash, embedding_model, dimensions)
                )
                """.trimIndent(),
            )
        }
    }
}
