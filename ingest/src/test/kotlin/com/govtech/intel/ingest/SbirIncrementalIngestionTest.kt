package com.govtech.intel.ingest

import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.storage.SbirRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SbirIncrementalIngestionTest {
    private class StubEmbedder(
        override val modelName: String,
        override val dimensions: Int,
        private val fill: Float,
    ) : EmbeddingClient {
        var calls = 0
        override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray> {
            calls += texts.size
            return texts.map { FloatArray(dimensions) { fill } }
        }
    }

    @Test
    fun `skips unchanged CSV, partitions embeddings by model, and prunes orphaned rows in memory`(@TempDir tempDir: Path) = runTest {
        val csv = tempDir.resolve("awards.csv")
        Files.writeString(csv, twoRowCsv())

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            val modelA = StubEmbedder("model-a", 4, 1.0f)
            val pipelineA = SbirIngestionPipeline(modelA, connectionProvider = { conn }, closeConnection = false)
            val opts = IngestOptions(csvPath = csv, dbPath = tempDir.resolve("unused"), minRequiredRows = 1)

            val run1 = pipelineA.ingest(opts)
            assertFalse(run1.skippedUnchanged)
            assertEquals(2, run1.embeddedNewCount)
            assertEquals(0, run1.prunedEmbeddingsCount)

            // Same CSV + same model/config short-circuits without re-embedding.
            val run2 = pipelineA.ingest(opts)
            assertTrue(run2.skippedUnchanged)
            assertEquals(0, run2.embeddedNewCount)
            assertEquals(2, run2.embeddedReusedCount)
            assertEquals(2, modelA.calls)

            // Different model + dimensions writes into its own partition without overwriting model-a.
            val modelB = StubEmbedder("model-b", 8, 0.5f)
            val pipelineB = SbirIngestionPipeline(modelB, connectionProvider = { conn }, closeConnection = false)
            val run3 = pipelineB.ingest(opts)
            assertFalse(run3.skippedUnchanged)
            assertEquals(2, run3.embeddedNewCount)
            assertEquals(2, modelB.calls)

            val repoB = SbirRepository(conn, embeddingModel = "model-b")
            val hits = repoB.searchVendors(ScopeSpec("radar", "radar", listOf("radar")), FloatArray(8) { 0.5f }, 5)
            assertEquals(2, hits.size)
            assertEquals("duns:081315312", hits.first().vendorKey)

            // Removing 1 row from the CSV prunes its orphaned embeddings across both model partitions.
            Files.writeString(csv, oneRowCsv())
            val run4 = pipelineA.ingest(opts)
            assertFalse(run4.skippedUnchanged)
            assertEquals(0, run4.embeddedNewCount)
            assertEquals(1, run4.embeddedReusedCount)
            assertEquals(2, run4.prunedEmbeddingsCount)
        }
    }

    private fun twoRowCsv(): String = """
        Company,"Award Title",Agency,Phase,"Award Year","Award Amount",Duns,Abstract
        "Alpha Corp","Radar One",DOD,"Phase I",2024,100000,081315312,"Compact radar sensor"
        "Beta Corp","Optics One",DOD,"Phase I",2024,200000,123987654,"Laser optics module"
    """.trimIndent()

    private fun oneRowCsv(): String = """
        Company,"Award Title",Agency,Phase,"Award Year","Award Amount",Duns,Abstract
        "Alpha Corp","Radar One",DOD,"Phase I",2024,100000,081315312,"Compact radar sensor"
    """.trimIndent()
}
