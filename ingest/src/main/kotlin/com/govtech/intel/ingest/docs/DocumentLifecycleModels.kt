/**
 * Request options and summary results for incremental corpus lifecycle operations
 * (`docs remove` and `docs sync`).
 */
package com.govtech.intel.ingest.docs

import java.nio.file.Path

/** Parameters controlling a `docs remove` operation. */
data class DocumentRemoveOptions(
    /** Document ID (e.g., `doc-...`) or file path to remove. */
    val target: String,
    /** When non-null, removes only this strategy partition (`name:maxChars:overlapChars`). */
    val strategyKey: String? = null,
    /** Path to the shared local DuckDB database file. */
    val dbPath: Path = Path.of("data/sbir_intel.duckdb"),
) {
    init {
        require(target.isNotBlank()) { "Removal target (document ID or path) must not be blank." }
    }
}

/** Counters returned after running `docs remove`. */
data class DocumentRemoveSummary(
    val runId: String,
    val found: Boolean,
    val documentId: String?,
    val chunksDeleted: Int,
    val documentDeleted: Boolean,
    val remainingStrategies: List<String>,
    val embeddingsPruned: Int,
)

/** Parameters controlling a `docs sync` directory reconciliation run. */
data class DocumentSyncOptions(
    /** Directory root to reconcile against previously indexed records from the same root. */
    val rootDir: Path,
    /** Path to the shared local DuckDB database file. */
    val dbPath: Path = Path.of("data/sbir_intel.duckdb"),
    /** When true, indexes chunks without calling an embedding model. */
    val skipEmbeddings: Boolean = false,
    /** Number of unique chunks sent per embedding API batch request. */
    val batchSize: Int = 100,
    /** When true, disables automatic Tesseract OCR on scanned PDFs. */
    val disableOcr: Boolean = false,
    /** Maximum extracted characters permitted per document. */
    val maxExtractedChars: Int = DocumentAddOptions.DEFAULT_MAX_EXTRACTED_CHARS,
    /** Maximum raw file size in bytes permitted before rejecting a file as oversized. */
    val maxFileSizeBytes: Long = DocumentAddOptions.DEFAULT_MAX_FILE_SIZE_BYTES,
    /** Optional per-document-type chunking strategy overrides stored in separate partitions. */
    val strategyOverrides: Map<DocumentType, ChunkingStrategySpec> = emptyMap(),
) {
    init {
        require(batchSize > 0) { "batchSize must be positive." }
        require(maxExtractedChars > 0) { "maxExtractedChars must be positive." }
        require(maxFileSizeBytes > 0) { "maxFileSizeBytes must be positive." }
    }

    /** Converts this sync configuration into [DocumentAddOptions] for adding/updating files under [rootDir]. */
    fun toAddOptions(): DocumentAddOptions = DocumentAddOptions(
        targetPaths = listOf(rootDir),
        dbPath = dbPath,
        skipEmbeddings = skipEmbeddings,
        batchSize = batchSize,
        disableOcr = disableOcr,
        maxExtractedChars = maxExtractedChars,
        maxFileSizeBytes = maxFileSizeBytes,
        strategyOverrides = strategyOverrides,
    )
}

/** Counters returned after running `docs sync`. */
data class DocumentSyncSummary(
    val runId: String,
    val filesAdded: Int,
    val filesUpdated: Int,
    val filesSkipped: Int,
    val filesFailed: Int,
    val filesRemoved: Int,
    val chunksWritten: Int,
    val chunksDeleted: Int,
    val embeddingsNew: Int,
    val embeddingsReused: Int,
    val embeddingsPruned: Int,
)
