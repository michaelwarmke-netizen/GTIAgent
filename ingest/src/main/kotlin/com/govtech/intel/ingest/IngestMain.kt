/**
 * Thin command-line entry point for running the SBIR/STTR bulk CSV ingestion pipeline.
 */
package com.govtech.intel.ingest

import com.govtech.intel.config.EnvironmentConfig
import com.govtech.intel.embedding.GeminiEmbeddingClient
import com.govtech.intel.ingest.docs.DocsCli
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/** Parses CLI flags, wires the optional Gemini embedding client, and executes ingestion. */
fun main(args: Array<String>) = runBlocking {
    if (args.firstOrNull() == "docs") {
        DocsCli.run(args.drop(1))
        return@runBlocking
    }
    val parsed = parseCliArgs(args)
    val config = EnvironmentConfig.load()

    val embedder = if (parsed.skipEmbeddings) {
        null
    } else {
        require(config.geminiApiKey.isNotBlank()) {
            "GEMINI_API_KEY is required for embedding generation (or pass --skip-embeddings)."
        }
        GeminiEmbeddingClient(apiKey = config.geminiApiKey, maxRpm = parsed.maxRpm)
    }

    val summary = SbirIngestionPipeline(embeddingClient = embedder).ingest(
        IngestOptions(
            csvPath = parsed.csvPath,
            dbPath = parsed.dbPath ?: config.sbirDbPath,
            agencyFilter = parsed.agency,
            minYear = parsed.minYear,
            embedAll = parsed.embedAll,
            skipEmbeddings = parsed.skipEmbeddings,
            minRequiredRows = parsed.minRequiredRows,
            forceRebuild = parsed.forceRebuild,
        ),
    )

    val status = if (summary.skippedUnchanged) "skipped (unchanged)" else "complete"
    println("Ingestion $status: runId=${summary.runId}")
    println("  rows=${summary.totalRows}, invalidDuns=${summary.invalidDunsCount}, skippedAbstracts=${summary.skippedAbstractCount}")
    println("  embeddings: new=${summary.embeddedNewCount}, reused=${summary.embeddedReusedCount}, pruned=${summary.prunedEmbeddingsCount}")
}

private data class CliArgs(
    val csvPath: Path = Path.of("data/raw/award_data.csv"),
    val dbPath: Path? = null,
    val agency: String? = "DOD",
    val minYear: Int? = 2020,
    val embedAll: Boolean = false,
    val skipEmbeddings: Boolean = false,
    val forceRebuild: Boolean = false,
    val maxRpm: Int = 60,
    val minRequiredRows: Int = 100_000,
)

private fun parseCliArgs(args: Array<String>): CliArgs {
    var result = CliArgs()
    var i = 0
    fun nextValue(flag: String): String {
        require(i + 1 < args.size) { "Missing value for CLI flag '$flag'." }
        return args[++i]
    }
    while (i < args.size) {
        when (val flag = args[i]) {
            "--csv" -> result = result.copy(csvPath = Path.of(nextValue(flag)))
            "--db" -> result = result.copy(dbPath = Path.of(nextValue(flag)))
            "--agency" -> result = result.copy(agency = nextValue(flag))
            "--min-year" -> result = result.copy(minYear = nextValue(flag).toInt())
            "--embed-all" -> result = result.copy(embedAll = true)
            "--skip-embeddings" -> result = result.copy(skipEmbeddings = true)
            "--force-rebuild" -> result = result.copy(forceRebuild = true)
            "--max-rpm" -> result = result.copy(maxRpm = nextValue(flag).toInt())
            "--min-rows" -> result = result.copy(minRequiredRows = nextValue(flag).toInt())
        }
        i++
    }
    return result
}
