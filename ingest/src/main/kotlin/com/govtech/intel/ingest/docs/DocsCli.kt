/**
 * Command-line subcommands (`docs add`, `docs remove`, `docs sync`, and `docs list`)
 * for managing indexed supporting documents inside the shared DuckDB database.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.config.EnvironmentConfig
import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.embedding.GeminiEmbeddingClient

/** Parses and executes `docs` subcommands invoked from the ingestion CLI. */
object DocsCli {
    /** Dispatches [args] (the arguments following `docs`) and prints human-readable output. */
    suspend fun run(args: List<String>, out: (String) -> Unit = ::println) {
        val subcommand = args.firstOrNull()
        val rest = args.drop(1)
        when (subcommand) {
            "add" -> runAdd(rest, out)
            "remove" -> runRemove(rest, out)
            "sync" -> runSync(rest, out)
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
            listOf(doc.documentId, doc.documentType, doc.activeStrategyKey, doc.chunkCount.toString(), doc.status, doc.title, doc.sourcePath)
        }
        val widths = header.indices.map { col -> maxOf(header[col].length, rows.maxOf { it[col].length }) }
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
        val parsed = DocsCliArgs.parseIngestArgs(args, command = "add")
        val config = EnvironmentConfig.load()
        val pipeline = DocumentIngestionPipeline(embeddingClient = buildEmbedder(config, parsed.skipEmbeddings, parsed.maxRpm))
        val summary = pipeline.add(
            DocumentAddOptions(
                targetPaths = parsed.paths,
                dbPath = parsed.dbPath ?: config.sbirDbPath,
                skipEmbeddings = parsed.skipEmbeddings,
                batchSize = parsed.batchSize,
                disableOcr = parsed.disableOcr,
                maxExtractedChars = parsed.maxExtractedChars,
                strategyOverrides = parsed.strategyOverrides,
            ),
        )
        out("Document ingestion complete: runId=${summary.runId}")
        out("  files: added=${summary.filesAdded}, updated=${summary.filesUpdated}, skipped=${summary.filesSkipped}, failed=${summary.filesFailed}")
        out("  chunksWritten=${summary.chunksWritten}, embeddings: new=${summary.embeddingsNew}, reused=${summary.embeddingsReused}")
    }

    private fun runRemove(args: List<String>, out: (String) -> Unit) {
        val parsed = DocsCliArgs.parseRemoveArgs(args)
        val config = EnvironmentConfig.load()
        val summary = DocumentIngestionPipeline().remove(
            DocumentRemoveOptions(parsed.target, parsed.strategyKey, parsed.dbPath ?: config.sbirDbPath),
        )
        if (!summary.found) {
            out("Document not found: ${parsed.target}")
            return
        }
        val state = if (summary.documentDeleted) "document deleted" else "document retained (remaining=${summary.remainingStrategies})"
        out("Removed ${summary.documentId}: chunksDeleted=${summary.chunksDeleted}, embeddingsPruned=${summary.embeddingsPruned}, $state")
    }

    private suspend fun runSync(args: List<String>, out: (String) -> Unit) {
        val parsed = DocsCliArgs.parseIngestArgs(args, command = "sync", requireSinglePath = true)
        val config = EnvironmentConfig.load()
        val pipeline = DocumentIngestionPipeline(embeddingClient = buildEmbedder(config, parsed.skipEmbeddings, parsed.maxRpm))
        val summary = pipeline.sync(
            DocumentSyncOptions(
                rootDir = parsed.paths.single(),
                dbPath = parsed.dbPath ?: config.sbirDbPath,
                skipEmbeddings = parsed.skipEmbeddings,
                batchSize = parsed.batchSize,
                disableOcr = parsed.disableOcr,
                maxExtractedChars = parsed.maxExtractedChars,
                strategyOverrides = parsed.strategyOverrides,
            ),
        )
        out("Document sync complete: runId=${summary.runId}")
        out("  files: added=${summary.filesAdded}, updated=${summary.filesUpdated}, skipped=${summary.filesSkipped}, removed=${summary.filesRemoved}, failed=${summary.filesFailed}")
        out("  chunks: written=${summary.chunksWritten}, deleted=${summary.chunksDeleted}; embeddings: new=${summary.embeddingsNew}, reused=${summary.embeddingsReused}, pruned=${summary.embeddingsPruned}")
    }

    private fun runList(args: List<String>, out: (String) -> Unit) {
        val dbPath = DocsCliArgs.parseDbFlag(args, command = "list") ?: EnvironmentConfig.load().sbirDbPath
        out(formatDocumentList(DocumentIngestionPipeline().listDocuments(dbPath)))
    }

    private fun buildEmbedder(config: EnvironmentConfig, skipEmbeddings: Boolean, maxRpm: Int): EmbeddingClient? {
        if (skipEmbeddings) return null
        require(config.geminiApiKey.isNotBlank()) {
            "GEMINI_API_KEY is required for embedding generation (or pass --skip-embeddings)."
        }
        return GeminiEmbeddingClient(apiKey = config.geminiApiKey, maxRpm = maxRpm)
    }

    private fun usageText(): String = """
        Usage:
          docs add <path...> [--db <path>] [--skip-embeddings] [--disable-ocr] [--max-chars <n>] [--strategy <type>=<name>:<max>:<overlap>]
          docs remove <id-or-path> [--strategy <name>:<max>:<overlap>] [--db <path>]
          docs sync <dir> [--db <path>] [--skip-embeddings] [--disable-ocr] [--max-chars <n>] [--strategy <type>=<name>:<max>:<overlap>]
          docs list [--db <path>]
    """.trimIndent()
}
