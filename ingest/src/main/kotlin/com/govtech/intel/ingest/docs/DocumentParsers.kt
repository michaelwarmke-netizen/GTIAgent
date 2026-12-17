/**
 * Multi-format document parsing routed through off-the-shelf libraries:
 * LangChain4j's text parser, Jsoup HTML transformer, Apache Tika (with optional
 * automatic Tesseract OCR for scanned PDFs), kotlinx.serialization JSON,
 * Apache Commons CSV, and XXE-hardened XML validation.
 */
package com.govtech.intel.ingest.docs

import dev.langchain4j.data.document.Document
import dev.langchain4j.data.document.DocumentParser
import dev.langchain4j.data.document.parser.TextDocumentParser
import dev.langchain4j.data.document.parser.apache.tika.ApacheTikaDocumentParser
import dev.langchain4j.data.document.transformer.jsoup.HtmlToTextDocumentTransformer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.apache.commons.csv.CSVFormat
import org.apache.tika.exception.WriteLimitReachedException
import org.apache.tika.metadata.Metadata
import org.apache.tika.parser.AutoDetectParser
import org.apache.tika.parser.ParseContext
import org.apache.tika.parser.ocr.TesseractOCRConfig
import org.apache.tika.parser.ocr.TesseractOCRParser
import org.apache.tika.parser.pdf.PDFParserConfig
import org.apache.tika.sax.BodyContentHandler
import org.slf4j.LoggerFactory
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Routes each [DocumentType] to its off-the-shelf parser and optional transformer. */
class DocumentParserRouter(
    private val textParser: DocumentParser = TextDocumentParser(StandardCharsets.UTF_8),
    private val tesseractAvailable: () -> Boolean = ::detectTesseract,
    private val warningSink: (String) -> Unit = { logger.warn(it) },
) {
    private val htmlTransformer = HtmlToTextDocumentTransformer()
    private val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }
    private var warnedMissingTesseract = false

    /**
     * Parses [path] according to [type] and enforces [options].maxExtractedChars.
     * Throws an exception if the file is empty, malformed, disallowed (e.g., XXE), or oversized.
     */
    fun parse(path: Path, type: DocumentType, options: ParseOptions = ParseOptions()): Document {
        val raw = when (type) {
            DocumentType.PLAIN_TEXT, DocumentType.MARKDOWN, DocumentType.YAML -> parseText(path)
            DocumentType.HTML -> htmlTransformer.transform(parseText(path))
                ?: throw IllegalArgumentException("HTML document produced no extractable text.")
            DocumentType.JSON -> parseAndPrettyPrintJson(path)
            DocumentType.XML -> parseAndValidateXml(path)
            DocumentType.CSV -> parseDelimited(path, ',')
            DocumentType.TSV -> parseDelimited(path, '\t')
            DocumentType.PDF -> parseWithTika(path, enablePdfOcr = !options.disableOcr, maxChars = options.maxExtractedChars)
            DocumentType.WORD, DocumentType.PRESENTATION, DocumentType.SPREADSHEET ->
                parseWithTika(path, enablePdfOcr = false, maxChars = options.maxExtractedChars)
        }
        val text = raw.text().orEmpty().trim()
        require(text.isNotEmpty()) { "Document is empty or contains no extractable text." }
        if (text.length > options.maxExtractedChars) {
            throw IllegalArgumentException(
                "Extracted text length (${text.length}) exceeds maximum cap of ${options.maxExtractedChars} characters.",
            )
        }
        return Document.from(text, raw.metadata())
    }

    private fun parseText(path: Path): Document =
        Files.newInputStream(path).use { input -> textParser.parse(input) }

    private fun parseAndPrettyPrintJson(path: Path): Document {
        val doc = parseText(path)
        val element: JsonElement = prettyJson.parseToJsonElement(doc.text())
        return Document.from(prettyJson.encodeToString(JsonElement.serializer(), element), doc.metadata())
    }

    private fun parseAndValidateXml(path: Path): Document {
        val doc = parseText(path)
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        factory.newDocumentBuilder().parse(InputSource(StringReader(doc.text())))
        return doc
    }

    private fun parseDelimited(path: Path, delimiter: Char): Document {
        val format = CSVFormat.DEFAULT.builder()
            .setDelimiter(delimiter)
            .setIgnoreEmptyLines(true)
            .setTrim(true)
            .get()
        Files.newBufferedReader(path, StandardCharsets.UTF_8).use { reader ->
            val records = format.parse(reader).records.filter { rec -> rec.any { it.isNotBlank() } }
            require(records.isNotEmpty()) { "Delimited file contains no rows." }
            val headers = records.first().values().map { it.trim() }
            val dataRows = if (records.size > 1) records.drop(1) else records
            val lines = dataRows.map { row ->
                headers.indices.mapNotNull { idx ->
                    val value = if (idx < row.size()) row.get(idx).trim() else ""
                    if (value.isEmpty()) null else if (records.size > 1) "${headers[idx]}: $value" else value
                }.joinToString(" | ")
            }.filter { it.isNotBlank() }
            return Document.from(lines.joinToString("\n"))
        }
    }

    private fun parseWithTika(path: Path, enablePdfOcr: Boolean, maxChars: Int): Document {
        val useOcr = resolvePdfOcr(enablePdfOcr)
        val parser = ApacheTikaDocumentParser(
            { AutoDetectParser() },
            { BodyContentHandler(maxChars + 1) },
            { Metadata() },
            { buildParseContext(useOcr) },
        )
        return try {
            Files.newInputStream(path).use { input -> parser.parse(input) }
        } catch (ex: RuntimeException) {
            if (isWriteLimitError(ex)) {
                throw IllegalArgumentException("Extracted text exceeds maximum cap of $maxChars characters.", ex)
            }
            throw ex
        }
    }

    private fun resolvePdfOcr(enablePdfOcr: Boolean): Boolean {
        if (!enablePdfOcr) return false
        if (tesseractAvailable()) return true
        if (!warnedMissingTesseract) {
            warnedMissingTesseract = true
            warningSink("Tesseract OCR is not installed; skipping automatic OCR for scanned PDF pages.")
        }
        return false
    }

    private fun buildParseContext(useOcr: Boolean): ParseContext = ParseContext().apply {
        val pdfConfig = PDFParserConfig().apply {
            ocrStrategy = if (useOcr) PDFParserConfig.OCR_STRATEGY.AUTO else PDFParserConfig.OCR_STRATEGY.NO_OCR
        }
        val ocrConfig = TesseractOCRConfig().apply {
            isSkipOcr = !useOcr
        }
        set(PDFParserConfig::class.java, pdfConfig)
        set(TesseractOCRConfig::class.java, ocrConfig)
    }

    private fun isWriteLimitError(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is WriteLimitReachedException) return true
            current = current.cause
        }
        return false
    }

    companion object {
        private val logger = LoggerFactory.getLogger(DocumentParserRouter::class.java)

        /** Checks whether the Tesseract OCR binary is available on this host. */
        fun detectTesseract(): Boolean = runCatching { TesseractOCRParser().hasTesseract() }.getOrDefault(false)
    }
}
