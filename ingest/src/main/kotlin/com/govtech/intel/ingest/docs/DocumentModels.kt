/**
 * Data models, options, and run summaries for indexing multi-format supporting
 * documents into the local DuckDB database.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.security.Hashing
import java.nio.file.Path
import java.time.Instant

/** Supported document formats in the ingestion pipeline. */
enum class DocumentType(
    /** Stable lowercase identifier stored in DuckDB. */
    val key: String,
    /** Standard MIME type associated with this format. */
    val defaultMimeType: String,
) {
    PLAIN_TEXT("plain_text", "text/plain"),
    MARKDOWN("markdown", "text/markdown"),
    HTML("html", "text/html"),
    PDF("pdf", "application/pdf"),
    WORD("word", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    PRESENTATION("presentation", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
    SPREADSHEET("spreadsheet", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    CSV("csv", "text/csv"),
    TSV("tsv", "text/tab-separated-values"),
    JSON("json", "application/json"),
    XML("xml", "application/xml"),
    YAML("yaml", "application/x-yaml"),
    ;

    companion object {
        /** Looks up a [DocumentType] by its stored [key], returning null if unknown. */
        fun fromKey(key: String): DocumentType? = entries.firstOrNull { it.key == key }
    }
}

/** Result of MIME-type classification for a single file. */
data class DetectedFormat(
    val documentType: DocumentType?,
    val mimeType: String,
)

/** Per-document parsing safeguards and OCR settings. */
data class ParseOptions(
    /** When true, skips Tesseract OCR even for scanned image-only PDFs. */
    val disableOcr: Boolean = false,
    /** Maximum extracted character count allowed before rejecting a document as oversized. */
    val maxExtractedChars: Int = DocumentAddOptions.DEFAULT_MAX_EXTRACTED_CHARS,
)

/** Named chunking configuration used to partition stored document chunks. */
data class ChunkingStrategySpec(
    /** Short identifier for the splitting method (e.g., `recursive` or `markdown_heading`). */
    val name: String,
    /** Target maximum length of each chunk in characters. */
    val maxChars: Int,
    /** Overlap in characters carried across consecutive chunks. */
    val overlapChars: Int,
) {
    init {
        require(name.isNotBlank()) { "Strategy name must not be blank." }
        require(maxChars > 0) { "maxChars must be positive." }
        require(overlapChars in 0 until maxChars) { "overlapChars must be between 0 and maxChars - 1." }
    }

    /** Deterministic partition key stored alongside chunk rows. */
    val key: String get() = "$name:$maxChars:$overlapChars"

    companion object {
        /** Parses a strategy string formatted as `name:maxChars:overlapChars`. */
        fun parse(raw: String): ChunkingStrategySpec {
            val parts = raw.split(':')
            require(parts.size == 3) { "Invalid strategy '$raw'. Expected name:maxChars:overlapChars." }
            return ChunkingStrategySpec(parts[0].trim(), parts[1].trim().toInt(), parts[2].trim().toInt())
        }
    }
}

/** Lifecycle state of a tracked document record in DuckDB. */
enum class DocumentStatus(
    /** Stable lowercase label stored in the `documents` table. */
    val key: String,
) {
    INDEXED("indexed"),
    FAILED("failed"),
}

/** Parameters controlling a single `docs add` ingestion run. */
data class DocumentAddOptions(
    /** One or more files or directories to ingest. */
    val targetPaths: List<Path>,
    /** Path to the shared local DuckDB database file. */
    val dbPath: Path = Path.of("data/sbir_intel.duckdb"),
    /** When true, indexes chunks without calling an embedding model. */
    val skipEmbeddings: Boolean = false,
    /** Number of unique chunks sent per embedding API batch request. */
    val batchSize: Int = 100,
    /** When true, disables automatic Tesseract OCR on scanned PDFs. */
    val disableOcr: Boolean = false,
    /** Maximum extracted characters permitted per document. */
    val maxExtractedChars: Int = DEFAULT_MAX_EXTRACTED_CHARS,
    /** Maximum raw file size in bytes permitted before rejecting a file as oversized. */
    val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    /** Optional per-document-type chunking strategy overrides stored in separate partitions. */
    val strategyOverrides: Map<DocumentType, ChunkingStrategySpec> = emptyMap(),
) {
    init {
        require(targetPaths.isNotEmpty()) { "At least one file or directory path is required." }
        require(batchSize > 0) { "batchSize must be positive." }
        require(maxExtractedChars > 0) { "maxExtractedChars must be positive." }
        require(maxFileSizeBytes > 0) { "maxFileSizeBytes must be positive." }
    }

    /** Extracts the parsing subset of options for [DocumentParserRouter]. */
    fun toParseOptions(): ParseOptions = ParseOptions(disableOcr = disableOcr, maxExtractedChars = maxExtractedChars)

    companion object {
        const val DEFAULT_MAX_EXTRACTED_CHARS = 500_000
        const val DEFAULT_MAX_FILE_SIZE_BYTES = 50L * 1024 * 1024
    }
}

/** Summary counters returned after running `docs add`. */
data class DocumentAddSummary(
    val runId: String,
    val filesAdded: Int,
    val filesUpdated: Int,
    val filesSkipped: Int,
    val filesFailed: Int,
    val chunksWritten: Int,
    val embeddingsNew: Int,
    val embeddingsReused: Int,
)

/** Summary row displayed by `docs list` for each indexed or failed document. */
data class IndexedDocumentSummary(
    val documentId: String,
    val title: String,
    val sourcePath: String,
    val documentType: String,
    val activeStrategyKey: String,
    val chunkCount: Int,
    val status: String,
    val updatedAt: Instant,
)

internal data class StoredDocument(
    val documentId: String,
    val sourcePath: String,
    val sourceRoot: String?,
    val title: String,
    val documentType: String,
    val mimeType: String,
    val contentSha256: String,
    val sizeBytes: Long,
    val activeStrategyKey: String,
    val status: String,
    val errorMessage: String?,
    val indexedAt: Instant,
    val updatedAt: Instant,
)

internal data class DocumentChunkDraft(
    val chunkIndex: Int,
    val contentText: String,
    val contentHash: String,
    val charCount: Int,
    val metadataJson: String? = null,
) {
    fun chunkId(documentId: String, strategyKey: String): String =
        Hashing.sha256Hex("$documentId|$strategyKey|$chunkIndex")
}

internal data class DiscoveredFile(val path: Path, val sourceRoot: Path?, val explicit: Boolean)

internal data class DocumentRunRecord(
    val runId: String,
    val command: String,
    val targetPaths: List<Path>,
    val embeddingModel: String,
    val dimensions: Int,
    val filesAdded: Int,
    val filesUpdated: Int,
    val filesSkipped: Int,
    val filesFailed: Int,
    val chunksWritten: Int,
    val embeddingsNew: Int,
    val embeddingsReused: Int,
    val startedAt: Instant,
    val completedAt: Instant,
)

/** Builds deterministic IDs for document records from their canonical file path. */
internal object DocumentIds {
    /** Returns a compact, deterministic identifier derived from [normalizedSourcePath]. */
    fun forSourcePath(normalizedSourcePath: String): String =
        "doc-${Hashing.sha256Hex(normalizedSourcePath).take(16)}"
}
