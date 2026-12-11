package com.govtech.intel.ingest

import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.storage.SbirRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SbirIngestionAndRetrievalTest {

    private class CountingFakeEmbeddingClient : EmbeddingClient {
        var embeddedTextsCount = 0
        override val modelName: String = "gemini-embedding-001"
        override val dimensions: Int = 768

        override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray> {
            embeddedTextsCount += texts.size
            return texts.map { text -> deterministicVector(text) }
        }

        private fun deterministicVector(text: String): FloatArray {
            val lower = text.lowercase()
            val vec = FloatArray(768) { 0.001f }
            when {
                "sensor" in lower || "edge" in lower || "isr" in lower -> {
                    vec[0] = 1.0f
                    vec[1] = 0.2f
                }
                "rmf" in lower || "compliance" in lower -> {
                    vec[2] = 1.0f
                    vec[3] = 0.2f
                }
                else -> {
                    vec[4] = 1.0f
                }
            }
            return vec
        }
    }

    @Test
    fun `ingests SBIR CSV, computes intra-vendor similarity, preserves embeddings on re-run, and supports read-only hybrid search`(@TempDir tempDir: Path) = runTest {
        val csv = tempDir.resolve("award_data.csv")
        val db = tempDir.resolve("sbir_intel.duckdb")
        Files.writeString(csv, sampleCsv())

        val fakeEmbedder = CountingFakeEmbeddingClient()
        val pipeline = SbirIngestionPipeline(embeddingClient = fakeEmbedder)

        val run1 = pipeline.ingest(
            IngestOptions(
                csvPath = csv,
                dbPath = db,
                agencyFilter = "DOD",
                minYear = 2020,
                minRequiredRows = 1,
            ),
        )

        assertEquals(5, run1.totalRows)
        assertEquals(1, run1.invalidDunsCount) // '000000000'
        assertEquals(1, run1.skippedAbstractCount) // blank abstract row
        assertEquals(3, run1.embeddedNewCount) // 3 DoD >= 2020 rows with non-blank abstracts
        assertEquals(0, run1.embeddedReusedCount)
        assertEquals(3, fakeEmbedder.embeddedTextsCount)

        // Idempotent re-run reuses all unchanged embeddings (0 new API calls)
        val run2 = pipeline.ingest(
            IngestOptions(
                csvPath = csv,
                dbPath = db,
                agencyFilter = "DOD",
                minYear = 2020,
                minRequiredRows = 1,
            ),
        )
        assertEquals(0, run2.embeddedNewCount)
        assertEquals(3, run2.embeddedReusedCount)
        assertEquals(3, fakeEmbedder.embeddedTextsCount)

        // Read-only runtime search returns ranked SBIR vendors with precomputed intra_vendor_mean_sim
        SbirRepository(db).use { repo ->
            val scope = ScopeSpec(
                capabilityAreaSummary = "Autonomous edge sensor fusion for Air Force ISR",
                semanticQuery = "autonomous edge sensor fusion ISR",
                keywords = listOf("sensor", "edge", "ISR"),
                dodBranches = listOf("Air Force"),
            )
            val queryVector = fakeEmbedder.embedBatch(listOf(scope.semanticQuery), EmbeddingTaskType.RETRIEVAL_QUERY).single()
            val matches = repo.searchVendors(scope, queryVector, limit = 20)

            assertTrue(matches.isNotEmpty())
            val top = matches.first()
            assertEquals("duns:081315312", top.vendorKey)
            assertEquals(2, top.totalSbirAwards)
            assertEquals(1, top.phase1Count)
            assertEquals(1, top.phase2Count)
            assertEquals(1_750_000.0, top.totalSbirDollars)
            assertNotNull(top.intraVendorMeanSim)
            assertTrue(top.intraVendorMeanSim!! > 0.99)
            assertTrue(top.citations.any { it.identifier == "FA8649-23-P-0001" })

            // Blank-abstract / sentinel-DUNS vendor still has relational row with null duns
            val millVendor = matches.find { it.canonicalName.contains("ZeroDuns", ignoreCase = true) }
            if (millVendor != null) {
                assertNull(millVendor.dunsClean)
            }
        }
    }

    @Test
    fun `hard fails before atomic swap when required CSV headers are missing`(@TempDir tempDir: Path) = runTest {
        val badCsv = tempDir.resolve("bad.csv")
        val db = tempDir.resolve("sbir_intel.duckdb")
        Files.writeString(badCsv, "Company,Award Title\nAcme,Test\n")

        val pipeline = SbirIngestionPipeline(embeddingClient = CountingFakeEmbeddingClient())

        val error = assertThrows<IllegalArgumentException> {
            pipeline.ingest(IngestOptions(csvPath = badCsv, dbPath = db, minRequiredRows = 1))
        }
        assertTrue(error.message!!.contains("Missing required CSV header", ignoreCase = true))
    }

    @Test
    fun `hard fails when total parsed rows below minimum threshold`(@TempDir tempDir: Path) = runTest {
        val csv = tempDir.resolve("small.csv")
        val db = tempDir.resolve("sbir_intel.duckdb")
        Files.writeString(csv, sampleCsv())

        val pipeline = SbirIngestionPipeline(embeddingClient = CountingFakeEmbeddingClient())

        val error = assertThrows<IllegalStateException> {
            pipeline.ingest(IngestOptions(csvPath = csv, dbPath = db, minRequiredRows = 100_000))
        }
        assertTrue(error.message!!.contains("100000"))
    }

    private fun sampleCsv(): String = """
        Company,"Award Title",Agency,Branch,Phase,Program,"Agency Tracking Number",Contract,"Proposal Award Date","Contract End Date","Solicitation Number","Solicitation Year","Solicitation Close Date","Proposal Receipt Date","Date of Notification","Topic Code","Award Year","Award Amount",Duns,Abstract
        "ATA ENGINEERING, INC.","Autonomous Edge Sensor Fusion I",DOD,"Air Force","Phase I",SBIR,AF231-001,FA8649-23-P-0001,01/15/2023,07/15/2023,23.1,2023,02/01/2023,02/01/2023,03/01/2023,AF231-001,2023,"250,000",'081315312',"Edge sensor fusion for autonomous Air Force ISR platforms."
        "ATA ENGINEERING, INC.","Autonomous Edge Sensor Fusion II",DOD,"Air Force","Phase II",SBIR,AF241-002,FA8649-24-C-0002,06/01/2024,06/01/2026,24.1,2024,02/01/2024,02/01/2024,03/01/2024,AF241-002,2024,"1,500,000",'081315312',"Edge sensor fusion for autonomous Air Force ISR platforms phase two."
        "ComplianceBot LLC","Automated RMF Compliance Tool",DOD,"Air Force","Phase II",SBIR,AF221-009,FA8649-22-C-0099,05/01/2022,05/01/2024,22.1,2022,02/01/2022,02/01/2022,03/01/2022,AF221-009,2022,"1,200,000",'123987654',"Automated RMF compliance workflows for DoD authorization."
        "ZeroDuns Labs Inc.","Sensor Blank Abstract Award",DOD,"Air Force","Phase I",SBIR,AF231-050,FA8649-23-P-0050,,,23.1,2023,02/01/2023,02/01/2023,03/01/2023,AF231-050,2023,"150,000",'000000000',""
        "Legacy NASA Corp","Old Space Telescope",NASA,"",Phase I,SBIR,N15-001,NNX15AA01C,01/10/2015,07/10/2015,15.1,2015,02/01/2015,02/01/2015,03/01/2015,N15,2015,"125,000",'987654321',"Deep space optics."
    """.trimIndent()
}
