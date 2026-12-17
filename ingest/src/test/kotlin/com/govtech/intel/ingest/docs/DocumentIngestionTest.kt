package com.govtech.intel.ingest.docs

import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.EmbeddingTaskType
import dev.langchain4j.data.document.Document
import dev.langchain4j.data.document.DocumentParser
import dev.langchain4j.data.document.parser.TextDocumentParser
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DocumentIngestionTest {
    private class MutableClock(private var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = current
        fun advanceSeconds(seconds: Long) {
            current = current.plusSeconds(seconds)
        }
    }

    private class CountingParser(
        private val delegate: DocumentParser = TextDocumentParser(StandardCharsets.UTF_8),
    ) : DocumentParser {
        var parseCalls = 0
        override fun parse(inputStream: InputStream): Document {
            parseCalls++
            return delegate.parse(inputStream)
        }
    }

    private class RecordingEmbedder(
        override val modelName: String = "test-embed-model",
        override val dimensions: Int = 4,
    ) : EmbeddingClient {
        val embeddedTexts = mutableListOf<String>()
        override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray> {
            assertEquals(EmbeddingTaskType.RETRIEVAL_DOCUMENT, taskType)
            embeddedTexts.addAll(texts)
            return texts.map { text ->
                val seed = (text.hashCode() and 0xFF).toFloat() / 255f
                FloatArray(dimensions) { idx -> seed + idx * 0.1f }
            }
        }
    }

    private fun fixturePath(name: String): Path {
        val url = requireNotNull(javaClass.getResource("/fixtures/docs/$name")) { "Missing fixture $name" }
        return Path.of(url.toURI())
    }

    private fun smallRegistry(parser: DocumentParser = TextDocumentParser(StandardCharsets.UTF_8)): DocumentTypeRegistry =
        DocumentTypeRegistry(
            textParser = parser,
            defaultStrategies = mapOf(
                DocumentType.PLAIN_TEXT to ChunkingStrategySpec(DocumentTypeRegistry.STRATEGY_RECURSIVE, maxChars = 140, overlapChars = 0),
                DocumentType.MARKDOWN to ChunkingStrategySpec(DocumentTypeRegistry.STRATEGY_MARKDOWN_HEADING, maxChars = 240, overlapChars = 0),
            ),
        )

    @Test
    fun `creates tables alongside existing SBIR tables without altering them and ingests directory`(@TempDir tempDir: Path) = runTest {
        val corpus = tempDir.resolve("corpus")
        val nested = corpus.resolve("nested")
        Files.createDirectories(nested)
        Files.copy(fixturePath("field_memo.txt"), corpus.resolve("field_memo.txt"))
        Files.copy(fixturePath("maritime_notes.md"), nested.resolve("maritime_notes.md"))
        Files.writeString(corpus.resolve(".hidden.txt"), "should be ignored")
        Files.write(corpus.resolve("ignored.bin"), byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x7F))

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            // Seed a pre-existing SBIR table to ensure it stays untouched.
            conn.createStatement().use { stmt ->
                stmt.execute("CREATE TABLE sbir_awards (award_key VARCHAR PRIMARY KEY, company_raw VARCHAR)")
                stmt.execute("INSERT INTO sbir_awards VALUES ('aw-1', 'Alpha Corp')")
            }

            val embedder = RecordingEmbedder()
            val parser = CountingParser()
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val pipeline = DocumentIngestionPipeline(
                embeddingClient = embedder,
                registry = smallRegistry(parser),
                clock = clock,
                connectionProvider = { conn },
                closeConnection = false,
            )

            val summary = pipeline.add(DocumentAddOptions(targetPaths = listOf(corpus), dbPath = tempDir.resolve("unused")))
            assertEquals(2, summary.filesAdded)
            assertEquals(0, summary.filesUpdated)
            assertEquals(0, summary.filesSkipped)
            assertEquals(1, summary.filesFailed) // ignored.bin isolated as failed
            assertTrue(summary.chunksWritten >= 5)
            assertEquals(summary.chunksWritten, summary.embeddingsNew)
            assertEquals(2, parser.parseCalls)

            // Pre-existing SBIR table is completely unchanged.
            assertEquals(1, countRows(conn, "sbir_awards"))
            assertEquals(1, countRows(conn, "document_ingestion_runs"))

            // Verify docs list metadata (2 indexed + 1 failed unsupported binary).
            val listed = pipeline.listDocuments(tempDir.resolve("unused"))
            assertEquals(3, listed.size)
            val txtDoc = listed.first { it.documentType == "plain_text" }
            val mdDoc = listed.first { it.documentType == "markdown" }
            val failedDoc = listed.first { it.status == "failed" }
            assertEquals("ignored.bin", failedDoc.title)
            assertEquals("recursive:140:0", txtDoc.activeStrategyKey)
            assertEquals("markdown_heading:240:0", mdDoc.activeStrategyKey)
            assertEquals("indexed", txtDoc.status)
            assertEquals("Autonomous Maritime Survey Notes", mdDoc.title)
            assertTrue(txtDoc.chunkCount >= 2)
            assertTrue(mdDoc.chunkCount >= 3)

            // Second run with unchanged files skips parsing, embedding, and DB writes for those files.
            val initialUpdatedAt = querySingleInstant(conn, "SELECT updated_at FROM documents WHERE document_id = '${mdDoc.documentId}'")
            clock.advanceSeconds(60)
            val rerun = pipeline.add(DocumentAddOptions(targetPaths = listOf(corpus), dbPath = tempDir.resolve("unused")))
            assertEquals(0, rerun.filesAdded)
            assertEquals(0, rerun.filesUpdated)
            assertEquals(2, rerun.filesSkipped)
            assertEquals(1, rerun.filesFailed)
            assertEquals(0, rerun.chunksWritten)
            assertEquals(0, rerun.embeddingsNew)
            assertEquals(2, parser.parseCalls)
            assertEquals(summary.embeddingsNew, embedder.embeddedTexts.size)
            val afterUpdatedAt = querySingleInstant(conn, "SELECT updated_at FROM documents WHERE document_id = '${mdDoc.documentId}'")
            assertEquals(initialUpdatedAt, afterUpdatedAt)
            assertEquals(2, countRows(conn, "document_ingestion_runs"))
        }
    }

    @Test
    fun `editing one section replaces only changed chunk rows and reuses unchanged embeddings`(@TempDir tempDir: Path) = runTest {
        val mdFile = tempDir.resolve("report.md")
        Files.copy(fixturePath("maritime_notes.md"), mdFile)

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            val embedder = RecordingEmbedder()
            val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
            val pipeline = DocumentIngestionPipeline(
                embeddingClient = embedder,
                registry = smallRegistry(),
                clock = clock,
                connectionProvider = { conn },
                closeConnection = false,
            )

            val run1 = pipeline.add(DocumentAddOptions(targetPaths = listOf(mdFile), dbPath = tempDir.resolve("unused")))
            val initialEmbedCalls = embedder.embeddedTexts.size
            val docId = pipeline.listDocuments(tempDir.resolve("unused")).single().documentId
            val chunk0CreatedBefore = querySingleInstant(
                conn,
                "SELECT created_at FROM document_chunks WHERE document_id = '$docId' AND chunk_index = 0",
            )

            // Modify only the final section (Next Steps), leaving earlier sections identical.
            val original = Files.readString(mdFile)
            val edited = original.replace(
                "Collect maintenance interval records",
                "Review warranty coverage and maintenance interval records",
            )
            Files.writeString(mdFile, edited)
            clock.advanceSeconds(120)

            val run2 = pipeline.add(DocumentAddOptions(targetPaths = listOf(mdFile), dbPath = tempDir.resolve("unused")))
            assertEquals(0, run2.filesAdded)
            assertEquals(1, run2.filesUpdated)
            assertEquals(1, run2.chunksWritten)
            assertEquals(1, run2.embeddingsNew)
            assertEquals(run1.chunksWritten - 1, run2.embeddingsReused)
            assertEquals(initialEmbedCalls + 1, embedder.embeddedTexts.size)
            assertTrue(embedder.embeddedTexts.last().contains("warranty coverage"))

            // Chunk 0 was not rewritten, so its created_at timestamp stays unchanged.
            val chunk0CreatedAfter = querySingleInstant(
                conn,
                "SELECT created_at FROM document_chunks WHERE document_id = '$docId' AND chunk_index = 0",
            )
            assertEquals(chunk0CreatedBefore, chunk0CreatedAfter)
        }
    }

    @Test
    fun `markdown splitter splits on headings and falls back to recursive splitting for oversized sections`() {
        val registry = smallRegistry()
        val oversizedSection = "# Big Section\n" + "Sentence about radar calibration and field readiness. ".repeat(10) +
            "\n## Second Section\nShort closing note."
        val chunks = registry.chunk(Document.from(oversizedSection), registry.defaultStrategyFor(DocumentType.MARKDOWN))
        assertTrue(chunks.size >= 3, "Expected oversized section to fall back to recursive splitting, got ${chunks.size}")
        assertTrue(chunks.all { it.charCount <= 240 }, "Every chunk should respect maxChars=240")
        assertTrue(chunks.last().contentText.startsWith("## Second Section"))
    }

    @Test
    fun `docs CLI adds files and prints formatted table with type, strategy, chunk count, and status`(@TempDir tempDir: Path) = runTest {
        val dbFile = tempDir.resolve("intel.duckdb")
        val txtFile = tempDir.resolve("memo.txt")
        val unsupported = tempDir.resolve("archive.zip")
        Files.copy(fixturePath("field_memo.txt"), txtFile)
        Files.write(unsupported, byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x7F))

        // Listing before any DB exists returns friendly empty message.
        val emptyOut = mutableListOf<String>()
        DocsCli.run(listOf("list", "--db", dbFile.toString()), out = emptyOut::add)
        assertEquals("No indexed documents.", emptyOut.single())

        val addOut = mutableListOf<String>()
        DocsCli.run(
            listOf("add", txtFile.toString(), unsupported.toString(), "--db", dbFile.toString(), "--skip-embeddings"),
            out = addOut::add,
        )
        assertTrue(addOut.any { "added=1" in it && "failed=1" in it })

        val listOut = mutableListOf<String>()
        DocsCli.run(listOf("list", "--db", dbFile.toString()), out = listOut::add)
        val table = listOut.joinToString("\n")
        assertTrue("plain_text" in table)
        assertTrue("recursive:1000:150" in table)
        assertTrue("indexed" in table)
        assertTrue("failed" in table)
        assertTrue("memo" in table)
    }

    private fun countRows(conn: Connection, table: String): Int =
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM $table").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    private fun querySingleInstant(conn: Connection, sql: String): Instant =
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                rs.next()
                rs.getTimestamp(1).toInstant()
            }
        }
}
