/**
 * Argument parsing helpers for `docs add`, `docs remove`, `docs sync`, and `docs list`.
 */
package com.govtech.intel.ingest.docs

import java.nio.file.Path

internal data class ParsedIngestArgs(
    val paths: List<Path>,
    val dbPath: Path? = null,
    val skipEmbeddings: Boolean = false,
    val maxRpm: Int = 60,
    val batchSize: Int = 100,
    val disableOcr: Boolean = false,
    val maxExtractedChars: Int = DocumentAddOptions.DEFAULT_MAX_EXTRACTED_CHARS,
    val strategyOverrides: Map<DocumentType, ChunkingStrategySpec> = emptyMap(),
)

internal data class ParsedRemoveArgs(
    val target: String,
    val strategyKey: String? = null,
    val dbPath: Path? = null,
)

internal object DocsCliArgs {
    fun parseIngestArgs(args: List<String>, command: String, requireSinglePath: Boolean = false): ParsedIngestArgs {
        val paths = mutableListOf<Path>()
        val overrides = linkedMapOf<DocumentType, ChunkingStrategySpec>()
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
                "--strategy" -> {
                    val (type, spec) = parseStrategyOverride(nextValue(token))
                    overrides[type] = spec
                }
                else -> {
                    require(!token.startsWith("--")) { "Unknown CLI flag '$token'." }
                    paths.add(Path.of(token))
                }
            }
            i++
        }
        require(paths.isNotEmpty()) { "docs $command requires at least one path." }
        if (requireSinglePath) require(paths.size == 1) { "docs $command accepts exactly one directory path." }
        return ParsedIngestArgs(paths, dbPath, skipEmbeddings, maxRpm, batchSize, disableOcr, maxExtractedChars, overrides)
    }

    fun parseRemoveArgs(args: List<String>): ParsedRemoveArgs {
        var target: String? = null
        var strategyKey: String? = null
        var dbPath: Path? = null
        var i = 0
        fun nextValue(flag: String): String {
            require(i + 1 < args.size) { "Missing value for CLI flag '$flag'." }
            return args[++i]
        }
        while (i < args.size) {
            when (val token = args[i]) {
                "--db" -> dbPath = Path.of(nextValue(token))
                "--strategy" -> strategyKey = nextValue(token)
                else -> {
                    require(!token.startsWith("--")) { "Unknown CLI flag '$token'." }
                    require(target == null) { "docs remove accepts only one document ID or path." }
                    target = token
                }
            }
            i++
        }
        val resolved = requireNotNull(target) { "docs remove requires a document ID or path." }
        return ParsedRemoveArgs(resolved, strategyKey, dbPath)
    }

    fun parseDbFlag(args: List<String>, command: String): Path? {
        var dbPath: Path? = null
        var i = 0
        while (i < args.size) {
            when (val token = args[i]) {
                "--db" -> {
                    require(i + 1 < args.size) { "Missing value for CLI flag '--db'." }
                    dbPath = Path.of(args[++i])
                }
                else -> throw IllegalArgumentException("Unknown CLI argument '$token' for docs $command.")
            }
            i++
        }
        return dbPath
    }

    /** Parses `<documentType>=<name>:<maxChars>:<overlapChars>`. */
    fun parseStrategyOverride(raw: String): Pair<DocumentType, ChunkingStrategySpec> {
        val idx = raw.indexOf('=')
        require(idx > 0 && idx < raw.lastIndex) {
            "Invalid --strategy value '$raw'. Expected format: <type>=<name>:<maxChars>:<overlapChars>."
        }
        val typeKey = raw.substring(0, idx).trim().lowercase()
        val docType = DocumentType.fromKey(typeKey)
            ?: throw IllegalArgumentException(
                "Unknown document type '$typeKey'. Supported: ${DocumentType.entries.joinToString(", ") { it.key }}.",
            )
        return docType to ChunkingStrategySpec.parse(raw.substring(idx + 1).trim())
    }
}
