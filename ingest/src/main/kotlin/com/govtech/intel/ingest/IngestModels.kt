/**
 * Configuration options, run summaries, and internal parsed-row models for the
 * SBIR/STTR bulk CSV ingestion pipeline.
 */
package com.govtech.intel.ingest

import java.nio.file.Path
import java.time.LocalDate

/** Parameters controlling a single SBIR/STTR bulk CSV ingestion run. */
data class IngestOptions(
    val csvPath: Path,
    val dbPath: Path = Path.of("data/sbir_intel.duckdb"),
    val agencyFilter: String? = "DOD",
    val minYear: Int? = 2020,
    val embedAll: Boolean = false,
    val skipEmbeddings: Boolean = false,
    val batchSize: Int = 100,
    val minRequiredRows: Int = 100_000,
    val maxParseFailureRatio: Double = 0.05,
    val forceRebuild: Boolean = false,
) {
    /** Deterministic fingerprint of options that affect which rows receive embeddings. */
    fun configFingerprint(embeddingModel: String, dimensions: Int): String =
        listOf(
            embeddingModel,
            dimensions.toString(),
            agencyFilter.orEmpty().uppercase(),
            minYear?.toString().orEmpty(),
            embedAll.toString(),
            skipEmbeddings.toString(),
        ).joinToString("|")
}

/** Counters and metadata returned when an ingestion run completes or skips unchanged input. */
data class IngestRunSummary(
    val runId: String,
    val csvSha256: String,
    val totalRows: Int,
    val invalidDunsCount: Int,
    val skippedAbstractCount: Int,
    val embeddedNewCount: Int,
    val embeddedReusedCount: Int,
    val prunedEmbeddingsCount: Int = 0,
    val skippedUnchanged: Boolean = false,
)

internal data class ParseResult(
    val rows: List<ParsedAwardRow>,
    val invalidDunsCount: Int,
    val skippedAbstractCount: Int,
)

internal data class ParsedAwardRow(
    val awardKey: String,
    val awardAmountUsd: Double,
    val proposalAwardDate: LocalDate?,
    val contractEndDate: LocalDate?,
    val awardYear: Int,
    val phase: String,
    val program: String,
    val agency: String,
    val branch: String,
    val contract: String,
    val agencyTrackingNumber: String,
    val dunsRaw: String,
    val dunsClean: String?,
    val companyRaw: String,
    val normalizedCompanyName: String,
    val dbaAlias: String?,
    val awardTitle: String,
    val abstractText: String,
    val vendorKey: String,
)
