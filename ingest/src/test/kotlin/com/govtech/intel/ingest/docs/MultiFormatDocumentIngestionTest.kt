package com.govtech.intel.ingest.docs

import kotlinx.coroutines.test.runTest
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MultiFormatDocumentIngestionTest {
    private fun fixturePath(name: String): Path {
        val url = requireNotNull(javaClass.getResource("/fixtures/docs/$name")) { "Missing fixture $name" }
        return Path.of(url.toURI())
    }

    @Test
    fun `ingests PDF, DOCX, PPTX, XLSX, HTML, XML, JSON, YAML, CSV, TSV, MD, and TXT with default strategies`(@TempDir tempDir: Path) = runTest {
        val corpus = tempDir.resolve("mixed")
        Files.createDirectories(corpus)
        listOf("field_memo.txt", "maritime_notes.md", "sample.html", "sample.xml", "sample.json", "sample.yaml", "sample.csv", "sample.tsv")
            .forEach { Files.copy(fixturePath(it), corpus.resolve(it)) }

        createTextPdf(corpus.resolve("brief.pdf"), "PDF briefing on autonomous coastal relays and battery endurance.")
        createDocx(corpus.resolve("memo.docx"), "DOCX evaluation memo comparing modular sonar packages.")
        createPptx(corpus.resolve("deck.pptx"), "Presentation slide highlighting shallow water trial outcomes.")
        createXlsx(corpus.resolve("sheet.xlsx"), listOf("Vendor", "Status"), listOf("HarborTech", "Active"))

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            val pipeline = DocumentIngestionPipeline(connectionProvider = { conn }, closeConnection = false)
            val summary = pipeline.add(
                DocumentAddOptions(targetPaths = listOf(corpus), dbPath = tempDir.resolve("unused"), skipEmbeddings = true),
            )
            assertEquals(12, summary.filesAdded, "Failed files: ${queryFailures(conn)}")
            assertEquals(0, summary.filesFailed)

            val byType = pipeline.listDocuments(tempDir.resolve("unused")).associateBy { it.documentType }
            assertEquals("sentence:1000:150", byType.getValue("pdf").activeStrategyKey)
            assertEquals("recursive:1000:150", byType.getValue("word").activeStrategyKey)
            assertEquals("paragraph:800:100", byType.getValue("presentation").activeStrategyKey)
            assertEquals("line:1000:100", byType.getValue("spreadsheet").activeStrategyKey)
            assertEquals("paragraph:1200:150", byType.getValue("html").activeStrategyKey)
            assertEquals("xml_structural:1200:150", byType.getValue("xml").activeStrategyKey)
            assertEquals("json_structural:1200:150", byType.getValue("json").activeStrategyKey)
            assertEquals("yaml_structural:1000:100", byType.getValue("yaml").activeStrategyKey)
            assertEquals("line:1000:100", byType.getValue("csv").activeStrategyKey)
            assertEquals("line:1000:100", byType.getValue("tsv").activeStrategyKey)
            assertEquals("markdown_heading:1200:150", byType.getValue("markdown").activeStrategyKey)
            assertEquals("recursive:1000:150", byType.getValue("plain_text").activeStrategyKey)

            // Verify HTML script/style stripped, CSV formatted with headers, JSON pretty-printed.
            val htmlText = queryChunkText(conn, byType.getValue("html").documentId)
            assertTrue("Edge Sensor Modernization" in htmlText)
            assertFalse("ignore script text" in htmlText)

            val csvText = queryChunkText(conn, byType.getValue("csv").documentId)
            assertTrue("Vendor: HarborTech" in csvText)
            assertTrue("Stage: Phase II" in csvText)

            val jsonText = queryChunkText(conn, byType.getValue("json").documentId)
            assertTrue("\n  \"program\":" in jsonText)
        }
    }

    @Test
    fun `detects MIME type from magic bytes even when extensions vary`(@TempDir tempDir: Path) {
        val detector = MimeTypeDetector()
        val disguisedPdf = tempDir.resolve("report.bin")
        createTextPdf(disguisedPdf, "Disguised PDF payload.")
        assertEquals(DocumentType.PDF, detector.detect(disguisedPdf).documentType)

        val disguisedDocx = tempDir.resolve("contract.dat")
        createDocx(disguisedDocx, "Disguised DOCX payload.")
        assertEquals(DocumentType.WORD, detector.detect(disguisedDocx).documentType)

        val disguisedHtml = tempDir.resolve("page.unknown")
        Files.copy(fixturePath("sample.html"), disguisedHtml)
        assertEquals(DocumentType.HTML, detector.detect(disguisedHtml).documentType)

        val disguisedJson = tempDir.resolve("payload.data")
        Files.copy(fixturePath("sample.json"), disguisedJson)
        assertEquals(DocumentType.JSON, detector.detect(disguisedJson).documentType)
    }

    @Test
    fun `isolates corrupt, empty, oversized, unsupported, and XXE XML files while valid files succeed`(@TempDir tempDir: Path) = runTest {
        val batch = tempDir.resolve("batch")
        Files.createDirectories(batch)
        val secretFile = tempDir.resolve("secret.txt")
        Files.writeString(secretFile, "TOP_SECRET_DO_NOT_LEAK")

        Files.writeString(batch.resolve("valid.txt"), "This valid document should still be indexed.")
        Files.write(batch.resolve("empty.txt"), ByteArray(0))
        Files.writeString(batch.resolve("whitespace.txt"), "   \n\t  ")
        Files.writeString(batch.resolve("oversized.txt"), "x".repeat(500))
        Files.writeString(batch.resolve("corrupt.json"), "{ invalid json ")
        Files.writeString(batch.resolve("corrupt.pdf"), "%PDF-1.7\nnot actually a valid pdf structure")
        Files.write(batch.resolve("unsupported.bin"), byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x7F))
        Files.writeString(
            batch.resolve("xxe.xml"),
            """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "${secretFile.toUri()}">]><root>&xxe;</root>""",
        )

        DriverManager.getConnection("jdbc:duckdb:").use { conn ->
            val pipeline = DocumentIngestionPipeline(connectionProvider = { conn }, closeConnection = false)
            val summary = pipeline.add(
                DocumentAddOptions(
                    targetPaths = listOf(batch),
                    dbPath = tempDir.resolve("unused"),
                    skipEmbeddings = true,
                    maxExtractedChars = 200,
                ),
            )
            assertEquals(1, summary.filesAdded)
            assertEquals(7, summary.filesFailed)

            val failures = queryFailures(conn)
            assertEquals(7, failures.size)
            assertTrue(failures.values.all { it.isNotBlank() })
            assertNotNull(failures.entries.firstOrNull { it.key.endsWith("xxe.xml") })
            assertFalse(failures.values.any { "TOP_SECRET_DO_NOT_LEAK" in it })
            assertTrue(failures.entries.first { it.key.endsWith("oversized.txt") }.value.contains("200"))
        }
    }

    @Test
    fun `logs warning and skips OCR gracefully when Tesseract is unavailable`(@TempDir tempDir: Path) = runTest {
        val textPdf = tempDir.resolve("text.pdf")
        createTextPdf(textPdf, "Plain text PDF works without Tesseract.")
        val warnings = mutableListOf<String>()
        val router = DocumentParserRouter(tesseractAvailable = { false }, warningSink = warnings::add)

        val doc = router.parse(textPdf, DocumentType.PDF, ParseOptions(disableOcr = false))
        assertTrue("Plain text PDF works without Tesseract." in doc.text())
        assertEquals(1, warnings.size)
        assertTrue("Tesseract" in warnings.single())

        // With OCR explicitly disabled, no warning is emitted on a fresh router.
        val silentWarnings = mutableListOf<String>()
        val silentRouter = DocumentParserRouter(tesseractAvailable = { false }, warningSink = silentWarnings::add)
        silentRouter.parse(textPdf, DocumentType.PDF, ParseOptions(disableOcr = true))
        assertTrue(silentWarnings.isEmpty())
    }

    @Test
    fun `OCRs scanned image-only PDF when Tesseract is installed locally and respects disableOcr`(@TempDir tempDir: Path) {
        assumeTrue(DocumentParserRouter.detectTesseract(), "Skipping OCR test: Tesseract is not installed locally.")
        val scannedPdf = tempDir.resolve("scanned.pdf")
        createScannedImagePdf(scannedPdf, "HARBORTECH 2026")

        val router = DocumentParserRouter()
        val ocrDoc = router.parse(scannedPdf, DocumentType.PDF, ParseOptions(disableOcr = false))
        assertTrue(ocrDoc.text().uppercase().contains("HARBORTECH"), "Expected OCR text to contain HARBORTECH, got: ${ocrDoc.text()}")

        // When OCR is disabled, an image-only PDF has no extractable text and is rejected cleanly.
        val disabledResult = runCatching { router.parse(scannedPdf, DocumentType.PDF, ParseOptions(disableOcr = true)) }
        assertTrue(disabledResult.isFailure, "Expected image-only PDF parsing to fail when OCR is disabled")
    }

    private fun createTextPdf(path: Path, text: String) {
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.LETTER)
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                cs.newLineAtOffset(50f, 700f)
                cs.showText(text)
                cs.endText()
            }
            doc.save(path.toFile())
        }
    }

    private fun createScannedImagePdf(path: Path, text: String) {
        val image = BufferedImage(600, 150, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, image.width, image.height)
        g.color = Color.BLACK
        g.font = Font("SansSerif", Font.BOLD, 42)
        g.drawString(text, 40, 95)
        g.dispose()

        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.LETTER)
            doc.addPage(page)
            val pdImage = LosslessFactory.createFromImage(doc, image)
            PDPageContentStream(doc, page).use { cs ->
                cs.drawImage(pdImage, 50f, 550f, 450f, 112f)
            }
            doc.save(path.toFile())
        }
    }

    private fun createDocx(path: Path, text: String) {
        XWPFDocument().use { doc ->
            doc.createParagraph().createRun().setText(text)
            Files.newOutputStream(path).use { doc.write(it) }
        }
    }

    private fun createPptx(path: Path, text: String) {
        XMLSlideShow().use { ppt ->
            val slide = ppt.createSlide()
            slide.createTextBox().text = text
            Files.newOutputStream(path).use { ppt.write(it) }
        }
    }

    private fun createXlsx(path: Path, headers: List<String>, row: List<String>) {
        XSSFWorkbook().use { wb ->
            val sheet = wb.createSheet("Data")
            val r0 = sheet.createRow(0)
            headers.forEachIndexed { i, v -> r0.createCell(i).setCellValue(v) }
            val r1 = sheet.createRow(1)
            row.forEachIndexed { i, v -> r1.createCell(i).setCellValue(v) }
            Files.newOutputStream(path).use { wb.write(it) }
        }
    }

    private fun queryChunkText(conn: Connection, documentId: String): String {
        val sql = "SELECT content_text FROM document_chunks WHERE document_id = ? ORDER BY chunk_index"
        val parts = mutableListOf<String>()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, documentId)
            stmt.executeQuery().use { rs -> while (rs.next()) parts.add(rs.getString(1)) }
        }
        return parts.joinToString("\n")
    }

    private fun queryFailures(conn: Connection): Map<String, String> {
        val sql = "SELECT source_path, error_message FROM documents WHERE status = 'failed'"
        val map = linkedMapOf<String, String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                while (rs.next()) map[rs.getString(1)] = rs.getString(2).orEmpty()
            }
        }
        return map
    }
}
