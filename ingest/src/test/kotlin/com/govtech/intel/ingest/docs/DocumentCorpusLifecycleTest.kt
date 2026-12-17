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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DocumentCorpusLifecycleTest {
    private class CountingParser : DocumentParser {
        private val delegate = TextDocumentParser(StandardCharsets.UTF_8)
        var parseCalls = 0
        override fun parse(inputStream: InputStream): Document {
            parseCalls++
            return delegate.parse(inputStream)
        }
    }

    private class RecordingEmbedder : EmbeddingClient {
        override val modelName = "test-embed"
        override val dimensions = 4
        val embeddedTexts = mutableListOf<String>()
        override suspend fun embedBatch(texts: List<String>, taskType: EmbeddingTaskType): List<FloatArray> {
            embeddedTexts.addAll(texts)
            return texts.map { FloatArray(dimensions) { 0.25f } }
        }
    }

    @Test
    fun `stores side-by-side strategy partitions without overwriting previous ones and removes selectively`(@TempDir tempDir: Path) = runTest {
        val file = tempDir.resolve("brief.txt")
        val content = "First paragraph covers autonomous acoustic buoys in coastal waters.\n\n" +
            "Second paragraph covers satellite telemetry and battery swap intervals.\n\n" +
            "Third paragraph covers salt-fog durability testing results."
        Files.writeString(file, content)

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            val embedder = RecordingEmbedder()
            val pipeline = DocumentIngestionPipeline(embedder, connectionProvider = { conn }, closeConnection = false)
            val stratA = ChunkingStrategySpec("recursive", 160, 0)
            val stratB = ChunkingStrategySpec("sentence", 80, 0)

            val runA = pipeline.add(
                DocumentAddOptions(
                    targetPaths = listOf(file),
                    dbPath = tempDir.resolve("unused"),
                    strategyOverrides = mapOf(DocumentType.PLAIN_TEXT to stratA),
                ),
            )
            assertEquals(1, runA.filesAdded)
            val docId = pipeline.listDocuments().single().documentId
            val countA = countChunks(conn, docId, stratA.key)
            assertTrue(countA >= 2)

            // Re-ingest with stratB: both partitions coexist side by side.
            val runB = pipeline.add(
                DocumentAddOptions(
                    targetPaths = listOf(file),
                    dbPath = tempDir.resolve("unused"),
                    strategyOverrides = mapOf(DocumentType.PLAIN_TEXT to stratB),
                ),
            )
            assertEquals(1, runB.filesUpdated)
            assertEquals(countA, countChunks(conn, docId, stratA.key))
            val countB = countChunks(conn, docId, stratB.key)
            assertTrue(countB >= 2)
            assertEquals(stratB.key, pipeline.listDocuments().single().activeStrategyKey)

            // Remove only the active strategy (stratB): doc stays, active switches to stratA, stratB-only embeddings pruned.
            val removeB = pipeline.remove(DocumentRemoveOptions(target = docId, strategyKey = stratB.key))
            assertTrue(removeB.found)
            assertFalse(removeB.documentDeleted)
            assertEquals(countB, removeB.chunksDeleted)
            assertEquals(listOf(stratA.key), removeB.remainingStrategies)
            assertEquals(countA, countChunks(conn, docId, stratA.key))
            assertEquals(0, countChunks(conn, docId, stratB.key))
            assertEquals(stratA.key, pipeline.listDocuments().single().activeStrategyKey)
            assertTrue(removeB.embeddingsPruned > 0)

            // Remove the final remaining strategy: document record and remaining embeddings are deleted.
            val removeA = pipeline.remove(DocumentRemoveOptions(target = file.toString(), strategyKey = stratA.key))
            assertTrue(removeA.found)
            assertTrue(removeA.documentDeleted)
            assertEquals(emptyList(), removeA.remainingStrategies)
            assertEquals(0, countRows(conn, "documents"))
            assertEquals(0, countRows(conn, "document_chunk_embeddings"))
        }
    }

    @Test
    fun `remove preserves embeddings shared with another document and leaves other documents untouched`(@TempDir tempDir: Path) = runTest {
        val sharedText = "Identical shared paragraph describing coastal sonar calibration."
        val doc1 = tempDir.resolve("doc1.txt").also { Files.writeString(it, sharedText) }
        val doc2 = tempDir.resolve("doc2.txt").also { Files.writeString(it, sharedText) }
        val doc3 = tempDir.resolve("doc3.txt").also { Files.writeString(it, "Completely unique vendor note.") }

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            val embedder = RecordingEmbedder()
            val pipeline = DocumentIngestionPipeline(embedder, connectionProvider = { conn }, closeConnection = false)
            pipeline.add(DocumentAddOptions(targetPaths = listOf(doc1, doc2, doc3), dbPath = tempDir.resolve("unused")))
            assertEquals(2, countRows(conn, "document_chunk_embeddings")) // shared + unique

            // Removing doc1 keeps the shared embedding because doc2 still references it.
            val r1 = pipeline.remove(DocumentRemoveOptions(target = doc1.toString()))
            assertTrue(r1.documentDeleted)
            assertEquals(0, r1.embeddingsPruned)
            assertEquals(2, countRows(conn, "documents"))
            assertEquals(2, countRows(conn, "document_chunk_embeddings"))

            // Removing doc3 prunes its unique embedding.
            val r3 = pipeline.remove(DocumentRemoveOptions(target = doc3.toString()))
            assertTrue(r3.documentDeleted)
            assertEquals(1, r3.embeddingsPruned)
            assertEquals(1, countRows(conn, "documents"))
            assertEquals(1, countRows(conn, "document_chunk_embeddings"))
        }
    }

    @Test
    fun `sync adds new, updates changed, skips unchanged, removes deleted under root, and preserves external docs`(@TempDir tempDir: Path) = runTest {
        val rootA = tempDir.resolve("corpusA").also { Files.createDirectories(it) }
        val externalFile = tempDir.resolve("external_manual.txt").also { Files.writeString(it, "Manually added outside rootA.") }
        val keepFile = rootA.resolve("keep.txt").also { Files.writeString(it, "Unchanged note that stays untouched.") }
        val editFile = rootA.resolve("edit.txt").also { Files.writeString(it, "Version one of editable note.") }
        val deleteFile = rootA.resolve("delete.txt").also { Files.writeString(it, "Temporary file to be deleted.") }

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            val parser = CountingParser()
            val embedder = RecordingEmbedder()
            val pipeline = DocumentIngestionPipeline(
                embeddingClient = embedder,
                registry = DocumentTypeRegistry(textParser = parser),
                connectionProvider = { conn },
                closeConnection = false,
            )

            // Manually add external file (source_root = NULL).
            pipeline.add(DocumentAddOptions(targetPaths = listOf(externalFile), dbPath = tempDir.resolve("unused")))
            assertEquals(1, parser.parseCalls)

            // Initial sync of rootA.
            val sync1 = pipeline.sync(DocumentSyncOptions(rootDir = rootA, dbPath = tempDir.resolve("unused")))
            assertEquals(3, sync1.filesAdded)
            assertEquals(0, sync1.filesRemoved)
            assertEquals(4, parser.parseCalls)
            assertEquals(4, embedder.embeddedTexts.size)

            // Modify editFile, delete deleteFile, add newFile; leave keepFile and externalFile untouched.
            Files.writeString(editFile, "Version two of editable note.")
            Files.delete(deleteFile)
            rootA.resolve("added.txt").also { Files.writeString(it, "Brand new file added to rootA.") }

            val sync2 = pipeline.sync(DocumentSyncOptions(rootDir = rootA, dbPath = tempDir.resolve("unused")))
            assertEquals(1, sync2.filesAdded)
            assertEquals(1, sync2.filesUpdated)
            assertEquals(1, sync2.filesSkipped)
            assertEquals(1, sync2.filesRemoved)
            assertEquals(1, sync2.chunksDeleted)
            assertEquals(2, sync2.embeddingsPruned) // deleteFile + superseded editFile v1 embeddings pruned
            // Only editFile and added.txt were parsed and embedded (zero full reindex!).
            assertEquals(6, parser.parseCalls)
            assertEquals(6, embedder.embeddedTexts.size)

            // externalFile is still intact, keepFile untouched, deleteFile gone.
            val titles = pipeline.listDocuments().map { it.title }.toSet()
            assertEquals(setOf("external_manual", "keep", "edit", "added"), titles)
        }
    }

    @Test
    fun `docs CLI supports strategy override, sync, and remove commands`(@TempDir tempDir: Path) = runTest {
        val db = tempDir.resolve("cli.duckdb")
        val dir = tempDir.resolve("notes").also { Files.createDirectories(it) }
        val file = dir.resolve("a.txt").also { Files.writeString(it, "Short line one.\nShort line two.") }

        val addOut = mutableListOf<String>()
        DocsCli.run(
            listOf("add", dir.toString(), "--db", db.toString(), "--skip-embeddings", "--strategy", "plain_text=line:80:0"),
            out = addOut::add,
        )
        assertTrue(addOut.any { "added=1" in it })

        // Sync with a new strategy updates the active strategy to the override.
        val syncOut = mutableListOf<String>()
        DocsCli.run(
            listOf("sync", dir.toString(), "--db", db.toString(), "--skip-embeddings", "--strategy", "plain_text=recursive:100:0"),
            out = syncOut::add,
        )
        assertTrue(syncOut.any { "updated=1" in it })

        // Remove only the recursive partition via CLI.
        val remOut = mutableListOf<String>()
        DocsCli.run(
            listOf("remove", file.toString(), "--strategy", "recursive:100:0", "--db", db.toString()),
            out = remOut::add,
        )
        assertTrue(remOut.single().contains("document retained"))
        assertTrue(remOut.single().contains("line:80:0"))
    }

    private fun countChunks(conn: Connection, docId: String, strategyKey: String): Int =
        conn.prepareStatement("SELECT COUNT(*) FROM document_chunks WHERE document_id = ? AND strategy_key = ?").use { stmt ->
            stmt.setString(1, docId)
            stmt.setString(2, strategyKey)
            stmt.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }

    private fun countRows(conn: Connection, table: String): Int =
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getInt(1) }
        }
}
