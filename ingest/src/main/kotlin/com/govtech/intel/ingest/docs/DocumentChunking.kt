/**
 * Document type detection, off-the-shelf LangChain4j parsing, and per-type
 * chunking strategy definitions for plain text and Markdown files.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.security.Hashing
import dev.langchain4j.data.document.Document
import dev.langchain4j.data.document.DocumentParser
import dev.langchain4j.data.document.DocumentSplitter
import dev.langchain4j.data.document.parser.TextDocumentParser
import dev.langchain4j.data.document.splitter.DocumentByRegexSplitter
import dev.langchain4j.data.document.splitter.DocumentSplitters
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Pairs a supported [DocumentType] with its default [ChunkingStrategySpec] and LangChain4j splitter. */
class DocumentTypeRegistry(
    private val textParser: DocumentParser = TextDocumentParser(StandardCharsets.UTF_8),
    private val defaultStrategies: Map<DocumentType, ChunkingStrategySpec> = DEFAULT_STRATEGIES,
) {
    /** Identifies the [DocumentType] from a file's extension, or returns null if unsupported. */
    fun detectType(path: Path): DocumentType? {
        val ext = path.fileName?.toString()?.substringAfterLast('.', missingDelimiterValue = "")?.lowercase()
        return when (ext) {
            "txt", "text" -> DocumentType.PLAIN_TEXT
            "md", "markdown" -> DocumentType.MARKDOWN
            else -> null
        }
    }

    /** Returns the default [ChunkingStrategySpec] configured for [type]. */
    fun defaultStrategyFor(type: DocumentType): ChunkingStrategySpec =
        defaultStrategies.getValue(type)

    /** Parses the file at [path] using the off-the-shelf LangChain4j text parser. */
    fun parse(path: Path): Document =
        Files.newInputStream(path).use { input -> textParser.parse(input) }

    /**
     * Splits [document] into hashed chunk drafts using the LangChain4j splitter
     * matching [strategy].
     */
    internal fun chunk(document: Document, strategy: ChunkingStrategySpec): List<DocumentChunkDraft> {
        val splitter = buildSplitter(strategy)
        return splitter.split(document)
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .mapIndexed { index, text ->
                DocumentChunkDraft(
                    chunkIndex = index,
                    contentText = text,
                    contentHash = Hashing.sha256Hex(text),
                    charCount = text.length,
                )
            }
    }

    /** Builds the off-the-shelf LangChain4j [DocumentSplitter] for [strategy]. */
    fun buildSplitter(strategy: ChunkingStrategySpec): DocumentSplitter {
        val recursive = DocumentSplitters.recursive(strategy.maxChars, strategy.overlapChars)
        return when (strategy.name) {
            STRATEGY_RECURSIVE -> recursive
            STRATEGY_MARKDOWN_HEADING -> DocumentByRegexSplitter(
                MARKDOWN_HEADING_REGEX,
                "\n",
                strategy.maxChars,
                strategy.overlapChars,
                recursive,
            )
            else -> throw IllegalArgumentException("Unsupported chunking strategy: '${strategy.name}'.")
        }
    }

    companion object {
        const val STRATEGY_RECURSIVE = "recursive"
        const val STRATEGY_MARKDOWN_HEADING = "markdown_heading"
        private const val MARKDOWN_HEADING_REGEX = "(?m)^(?=#{1,6}\\s)"

        /** Default per-format chunking strategies. */
        val DEFAULT_STRATEGIES: Map<DocumentType, ChunkingStrategySpec> = mapOf(
            DocumentType.PLAIN_TEXT to ChunkingStrategySpec(STRATEGY_RECURSIVE, maxChars = 1_000, overlapChars = 150),
            DocumentType.MARKDOWN to ChunkingStrategySpec(STRATEGY_MARKDOWN_HEADING, maxChars = 1_200, overlapChars = 150),
        )
    }
}
