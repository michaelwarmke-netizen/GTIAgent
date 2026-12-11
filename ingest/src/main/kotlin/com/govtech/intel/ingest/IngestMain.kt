package com.govtech.intel.ingest

import com.govtech.intel.config.EnvironmentConfig
import com.govtech.intel.embedding.GeminiEmbeddingClient
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

fun main(args: Array<String>) = runBlocking {
    val parsed = parseCliArgs(args)
    val config = EnvironmentConfig.load()

    val embedder = if (parsed.skipEmbeddings) {
        null
    } else {
        require(config.geminiApiKey.isNotBlank()) {
            "GEMINI_API_KEY is required for embedding generation (or pass --skip-embeddings)."
        }
        GeminiEmbeddingClient(
            apiKey = config.geminiApiKey,
            maxRpm = parsed.maxRpm,
        )
    }

    val pipeline = SbirIngestionPipeline(embeddingClient = embedder)
    val summary = pipeline.ingest(
        IngestOptions(
            csvPath = parsed.csvPath,
            dbPath = parsed.dbPath ?: config.sbirDbPath,
            agencyFilter = parsed.agency,
            minYear = parsed.minYear,
            embedAll = parsed.embedAll,
            skipEmbeddings = parsed.skipEmbeddings,
            minRequiredRows = parsed.minRequiredRows,
        ),
    )

    println("Ingestion complete: runId=${summary.runId}")
    println("  rows=${summary.totalRows}, invalidDuns=${summary.invalidDunsCount}, skippedAbstracts=${summary.skippedAbstractCount}")
    println("  embeddings: new=${summary.embeddedNewCount}, reused=${summary.embeddedReusedCount}")
}

private data class CliArgs(
    val csvPath: Path = Path.of("data/raw/award_data.csv"),
    val dbPath: Path? = null,
    val agency: String? = "DOD",
    val minYear: Int? = 2020,
    val embedAll: Boolean = false,
    val skipEmbeddings: Boolean = false,
    val maxRpm: Int = 60,
    val minRequiredRows: Int = 100_000,
)

private fun parseCliArgs(args: Array<String>): CliArgs {
    var result = CliArgs()
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--csv" -> { result = result.copy(csvPath = Path.of(args[++i])) }
            "--db" -> { result = result.copy(dbPath = Path.of(args[++i])) }
            "--agency" -> { result = result.copy(agency = args[++i]) }
            "--min-year" -> { result = result.copy(minYear = args[++i].toInt()) }
            "--embed-all" -> { result = result.copy(embedAll = true) }
            "--skip-embeddings" -> { result = result.copy(skipEmbeddings = true) }
            "--max-rpm" -> { result = result.copy(maxRpm = args[++i].toInt()) }
            "--min-rows" -> { result = result.copy(minRequiredRows = args[++i].toInt()) }
        }
        i++
    }
    return result
}
