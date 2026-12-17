/**
 * Apache Tika-backed MIME-type detection using both file magic bytes and filename,
 * routing incoming files to a supported [DocumentType] even when extensions vary.
 */
package com.govtech.intel.ingest.docs

import kotlinx.serialization.json.Json
import org.apache.tika.Tika
import org.apache.tika.io.TikaInputStream
import org.apache.tika.metadata.Metadata
import org.apache.tika.metadata.TikaCoreProperties
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Classifies files using Apache Tika magic-byte and filename inspection. */
class MimeTypeDetector(
    private val tika: Tika = Tika(),
) {
    /** Detects the MIME type of [path] and maps it to a supported [DocumentType] if recognized. */
    fun detect(path: Path): DetectedFormat {
        val fileName = path.fileName?.toString().orEmpty()
        val rawMime = detectWithTika(path, fileName)
        val normalizedMime = rawMime.substringBefore(';').trim().lowercase()

        val byMime = mapMimeType(normalizedMime)
        if (byMime != null && byMime != DocumentType.PLAIN_TEXT) {
            return DetectedFormat(byMime, normalizedMime)
        }

        val byExtension = mapExtension(fileName)
        if (byExtension != null && normalizedMime in GENERIC_MIMES) {
            return DetectedFormat(byExtension, byExtension.defaultMimeType)
        }

        if (normalizedMime == "text/plain") {
            val sniffed = sniffStructuredText(path)
            if (sniffed != null) return DetectedFormat(sniffed, sniffed.defaultMimeType)
            return DetectedFormat(DocumentType.PLAIN_TEXT, normalizedMime)
        }

        return DetectedFormat(byMime, normalizedMime)
    }

    private fun detectWithTika(path: Path, fileName: String): String {
        val metadata = Metadata().apply {
            if (fileName.isNotBlank()) set(TikaCoreProperties.RESOURCE_NAME_KEY, fileName)
        }
        return TikaInputStream.get(path, metadata).use { stream ->
            tika.detect(stream, metadata)
        }
    }

    private fun mapMimeType(mime: String): DocumentType? = when (mime) {
        "application/pdf" -> DocumentType.PDF
        "text/html", "application/xhtml+xml" -> DocumentType.HTML
        "text/markdown", "text/x-web-markdown" -> DocumentType.MARKDOWN
        "text/csv" -> DocumentType.CSV
        "text/tab-separated-values" -> DocumentType.TSV
        "application/json", "text/json", "application/ld+json" -> DocumentType.JSON
        "application/xml", "text/xml" -> DocumentType.XML
        "application/x-yaml", "text/yaml", "text/x-yaml", "application/yaml" -> DocumentType.YAML
        "text/plain" -> DocumentType.PLAIN_TEXT
        in WORD_MIMES -> DocumentType.WORD
        in PRESENTATION_MIMES -> DocumentType.PRESENTATION
        in SPREADSHEET_MIMES -> DocumentType.SPREADSHEET
        else -> null
    }

    private fun mapExtension(fileName: String): DocumentType? {
        val ext = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return when (ext) {
            "txt", "text" -> DocumentType.PLAIN_TEXT
            "md", "markdown" -> DocumentType.MARKDOWN
            "html", "htm", "xhtml" -> DocumentType.HTML
            "csv" -> DocumentType.CSV
            "tsv" -> DocumentType.TSV
            "json" -> DocumentType.JSON
            "xml" -> DocumentType.XML
            "yaml", "yml" -> DocumentType.YAML
            else -> null
        }
    }

    private fun sniffStructuredText(path: Path): DocumentType? {
        val size = Files.size(path)
        if (size <= 0L || size > 262_144L) return null
        val text = Files.readString(path, StandardCharsets.UTF_8).trim()
        if (text.startsWith("<?xml") || text.startsWith("<!DOCTYPE")) return DocumentType.XML
        if ((text.startsWith("{") && text.endsWith("}")) || (text.startsWith("[") && text.endsWith("]"))) {
            return runCatching { Json.parseToJsonElement(text) }.map { DocumentType.JSON }.getOrNull()
        }
        return null
    }

    private companion object {
        val GENERIC_MIMES = setOf("text/plain", "application/octet-stream", "application/zip")
        val WORD_MIMES = setOf(
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.oasis.opendocument.text",
            "application/rtf",
            "text/rtf",
        )
        val PRESENTATION_MIMES = setOf(
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.oasis.opendocument.presentation",
        )
        val SPREADSHEET_MIMES = setOf(
            "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.oasis.opendocument.spreadsheet",
        )
    }
}
