/**
 * Command-line subcommands (`docs add` and `docs list`) for managing indexed
 * supporting documents inside the shared DuckDB database.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.config.EnvironmentConfig
import com.govtech.intel.embedding.GeminiEmbeddingClient
import java.nio.file.Path

/** Parses and executes `docs` subcommands invoked from the ingestion CLI. */
object DocsCli {
    /** Dispatches [args] (the arguments following `docs`) and prints human-readable output. */
    suspend fun run(args: List<String>, out: (String) -> Unit = ::println) {
        val subcommand = args.firstOrNull()
        val rest = args.drop(1)
        when (subcommand) {
            "add" -> runAdd(rest, out)
            "list" -> runList(rest, out)
            null, "--help", "-h", "help" -> out(usageText())
            else -> throw IllegalArgumentException("Unknown docs subcommand '$subcommand'.\n${usageText()}")
        }
    }

    /** Formats [documents] as a compact, aligned table for CLI output. */
    fun formatDocumentList(documents: List<IndexedDocumentSummary>): String {
        if (documents.isEmpty()) return "No indexed documents."
        val header = listOf("ID", "TYPE", "STRATEGY", "CHUNKS", "STATUS", "TITLE", "PATH")
        val rows = documents.map { doc ->
            listOf(
                doc.documentId,
                doc.documentType,
                doc.activeStrategyKey,
                doc.chunkCount.toString(),
                doc.status,
                doc.title,
                doc.sourcePath,
            )
        }
        val widths = header.indices.map { col ->
            maxOf(header[col].length, rows.maxOf { it[col].length })
        }
        fun formatRow(cols: List<String>): String =
            cols.mapIndexed { idx, value -> value.padEnd(widths[idx]) }.joinToString("  ").trimEnd()
        val divider = widths.joinToString("  ") { "-".repeat(it) }
        return buildString {
            appendLine(formatRow(header))
            appendLine(divider)
            rows.forEach { appendLine(formatRow(it)) }
        }.trimEnd()
    }

    private suspend fun runAdd(args: List<String>, out: (String) -> Unit) {
        val parsed = parseAddArgs(args)
        val config = EnvironmentConfig.load()
        val embedder = if (parsed.skipEmbeddings) {
            null
        } else {
            require(config.geminiApiKey.isNotBlank()) {
                "GEMINI_API_KEY is required for embedding generation (or pass --skip-embeddings)."
            }
            GeminiEmbeddingClient(apiKey = config.geminiApiKey, maxRpm = parsed.maxRpm)
        }

        val pipeline = DocumentIngestionPipeline(embeddingClient = embedder)
        val summary = pipeline.add(
            DocumentAddOptions(
                targetPaths = parsed.paths,
                dbPath = parsed.dbPath ?: config.sbirDbPath,
                skipEmbeddings = parsed.skipEmbeddings,
                batchSize = parsed.batchSize,
                disableOcr = parsed.disableOcr,
                maxExtractedChars = parsed.maxExtractedChars,
            ),
        )
        out("Document ingestion complete: runId=${summary.runId}")
        out("  files: added=${summary.filesAdded}, updated=${summary.filesUpdated}, skipped=${summary.filesSkipped}, failed=${summary.filesFailed}")
        out("  chunksWritten=${summary.chunksWritten}, embeddings: new=${summary.embeddingsNew}, reused=${summary.embeddingsReused}")
    }

    private fun runList(args: List<String>, out: (String) -> Unit) {
        val dbPath = parseDbFlag(args) ?: EnvironmentConfig.load().sbirDbPath
        val documents = DocumentIngestionPipeline().listDocuments(dbPath)
        out(formatDocumentList(documents))
    }

    private data class AddArgs(
        val paths: List<Path> = emptyList(),
        val dbPath: Path? = null,
        val skipEmbeddings: Boolean = false,
        val maxRpm: Int = 60,
        val batchSize: Int = 100,
        val disableOcr: Boolean = false,
        val maxExtractedChars: Int = DocumentAddOptions.DEFAULT_MAX_EXTRACTED_CHARS,
    )

    private fun parseAddArgs(args: List<String>): AddArgs {
        val paths = mutableListOf<Path>()
        var dbPath: Path? = null
        var skipEmbeddings = false
        var maxRpm = 60
        var batchSize = 100
        var disableOcr = false
        var maxExtractedChars = DocumentAddOptions.DEFAULT_MAX_EXTRACTED_CHARS
        var i = 0
        fun nextValue(flag: String): String {
            require(i + 1 < args.size) { "Missing value for CLI flag '$flag'." }
            return args[++i]
        }
        while (i < args.size) {
            when (val token = args[i]) {
                "--db" -> dbPath = Path.of(nextValue(token))
                "--skip-embeddings" -> skipEmbeddings = true
                "--disable-ocr" -> disableOcr = true
                "--max-chars" -> maxExtractedChars = nextValue(token).toInt()
                "--max-rpm" -> maxRpm = nextValue(token).toInt()
                "--batch-size" -> batchSize = nextValue(token).toInt()
                else -> {
                    require(!token.startsWith("--")) { "Unknown CLI flag '$token'." }
                    paths.add(Path.of(token))
                }
            }
            i++
        }
        require(paths.isNotEmpty()) { "docs add requires at least one file or directory path." }
        return AddArgs(paths, dbPath, skipEmbeddings, maxRpm, batchSize, disableOcr, maxExtractedChars)
    }

    private fun parseDbFlag(args: List<String>): Path? {
        var dbPath: Path? = null
        var i = 0
        while (i < args.size) {
            when (val token = args[i]) {
                "--db" -> {
                    require(i + 1 < args.size) { "Missing value for CLI flag '--db'." }
                    dbPath = Path.of(args[++i])
                }
                else -> throw IllegalArgumentException("Unknown CLI argument '$token' for docs list.")
            }
            i++
        }
        return dbPath
    }

    private fun usageText(): String = """
        Usage:
          docs add <path...> [--db <path>] [--skip-embeddings] [--disable-ocr] [--max-chars <n>] [--max-rpm <n>] [--batch-size <n>]
          docs list [--db <path>]
    """.trimIndent()
}
