/**
 * Configurable document-type registry pairing each supported format with its
 * off-the-shelf parser router and default LangChain4j chunking strategy.
 */
package com.govtech.intel.ingest.docs

import com.govtech.intel.security.Hashing
import dev.langchain4j.data.document.Document
import dev.langchain4j.data.document.DocumentParser
import dev.langchain4j.data.document.DocumentSplitter
import dev.langchain4j.data.document.parser.TextDocumentParser
import dev.langchain4j.data.document.splitter.DocumentByLineSplitter
import dev.langchain4j.data.document.splitter.DocumentByParagraphSplitter
import dev.langchain4j.data.document.splitter.DocumentByRegexSplitter
import dev.langchain4j.data.document.splitter.DocumentBySentenceSplitter
import dev.langchain4j.data.document.splitter.DocumentSplitters
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/** Pairs each [DocumentType] with MIME detection, parsing, and a default [ChunkingStrategySpec]. */
class DocumentTypeRegistry(
    private val parserRouter: DocumentParserRouter = DocumentParserRouter(),
    private val mimeDetector: MimeTypeDetector = MimeTypeDetector(),
    private val defaultStrategies: Map<DocumentType, ChunkingStrategySpec> = DEFAULT_STRATEGIES,
) {
    /** Convenience constructor for supplying a custom plain-text [DocumentParser] (e.g., in tests). */
    constructor(
        textParser: DocumentParser = TextDocumentParser(StandardCharsets.UTF_8),
        defaultStrategies: Map<DocumentType, ChunkingStrategySpec> = DEFAULT_STRATEGIES,
    ) : this(
        parserRouter = DocumentParserRouter(textParser = textParser),
        mimeDetector = MimeTypeDetector(),
        defaultStrategies = defaultStrategies,
    )

    /** Detects MIME type and [DocumentType] for [path] using Apache Tika. */
    fun detectFormat(path: Path): DetectedFormat = mimeDetector.detect(path)

    /** Returns the default [ChunkingStrategySpec] configured for [type]. */
    fun defaultStrategyFor(type: DocumentType): ChunkingStrategySpec =
        defaultStrategies[type] ?: DEFAULT_STRATEGIES.getValue(type)

    /** Resolves the effective [ChunkingStrategySpec] for [type], applying any [overrides] first. */
    fun strategyFor(type: DocumentType, overrides: Map<DocumentType, ChunkingStrategySpec>): ChunkingStrategySpec =
        overrides[type] ?: defaultStrategyFor(type)

    /** Parses [path] according to [type] using [DocumentParserRouter]. */
    fun parse(path: Path, type: DocumentType, options: ParseOptions = ParseOptions()): Document =
        parserRouter.parse(path, type, options)

    /** Splits [document] into hashed chunk drafts using the LangChain4j splitter for [strategy]. */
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

    /** Builds the off-the-shelf LangChain4j [DocumentSplitter] matching [strategy]. */
    fun buildSplitter(strategy: ChunkingStrategySpec): DocumentSplitter {
        val max = strategy.maxChars
        val overlap = strategy.overlapChars
        val recursive = DocumentSplitters.recursive(max, overlap)
        val line = DocumentByLineSplitter(max, overlap, recursive)
        return when (strategy.name) {
            STRATEGY_RECURSIVE -> recursive
            STRATEGY_PARAGRAPH -> DocumentByParagraphSplitter(max, overlap, recursive)
            STRATEGY_SENTENCE -> DocumentBySentenceSplitter(max, overlap, recursive)
            STRATEGY_LINE -> line
            STRATEGY_MARKDOWN_HEADING -> DocumentByRegexSplitter(MARKDOWN_HEADING_REGEX, "\n", max, overlap, recursive)
            STRATEGY_JSON_STRUCTURAL -> DocumentByRegexSplitter(JSON_STRUCTURAL_REGEX, "\n", max, overlap, line)
            STRATEGY_XML_STRUCTURAL -> DocumentByRegexSplitter(XML_STRUCTURAL_REGEX, "\n", max, overlap, line)
            STRATEGY_YAML_STRUCTURAL -> DocumentByRegexSplitter(YAML_STRUCTURAL_REGEX, "\n", max, overlap, line)
            else -> throw IllegalArgumentException("Unsupported chunking strategy: '${strategy.name}'.")
        }
    }

    companion object {
        const val STRATEGY_RECURSIVE = "recursive"
        const val STRATEGY_PARAGRAPH = "paragraph"
        const val STRATEGY_SENTENCE = "sentence"
        const val STRATEGY_LINE = "line"
        const val STRATEGY_MARKDOWN_HEADING = "markdown_heading"
        const val STRATEGY_JSON_STRUCTURAL = "json_structural"
        const val STRATEGY_XML_STRUCTURAL = "xml_structural"
        const val STRATEGY_YAML_STRUCTURAL = "yaml_structural"

        private const val MARKDOWN_HEADING_REGEX = "(?m)^(?=#{1,6}\\s)"
        private const val JSON_STRUCTURAL_REGEX = "(?m)^(?=\\s{0,2}[\"\\{])"
        private const val XML_STRUCTURAL_REGEX = "(?m)^(?=\\s{0,2}<[^/!?])"
        private const val YAML_STRUCTURAL_REGEX = "(?m)^(?=[A-Za-z0-9_.-]+:|---)"

        /** Default per-format chunking strategies. */
        val DEFAULT_STRATEGIES: Map<DocumentType, ChunkingStrategySpec> = mapOf(
            DocumentType.PLAIN_TEXT to ChunkingStrategySpec(STRATEGY_RECURSIVE, maxChars = 1_000, overlapChars = 150),
            DocumentType.MARKDOWN to ChunkingStrategySpec(STRATEGY_MARKDOWN_HEADING, maxChars = 1_200, overlapChars = 150),
            DocumentType.HTML to ChunkingStrategySpec(STRATEGY_PARAGRAPH, maxChars = 1_200, overlapChars = 150),
            DocumentType.PDF to ChunkingStrategySpec(STRATEGY_SENTENCE, maxChars = 1_000, overlapChars = 150),
            DocumentType.WORD to ChunkingStrategySpec(STRATEGY_RECURSIVE, maxChars = 1_000, overlapChars = 150),
            DocumentType.PRESENTATION to ChunkingStrategySpec(STRATEGY_PARAGRAPH, maxChars = 800, overlapChars = 100),
            DocumentType.SPREADSHEET to ChunkingStrategySpec(STRATEGY_LINE, maxChars = 1_000, overlapChars = 100),
            DocumentType.CSV to ChunkingStrategySpec(STRATEGY_LINE, maxChars = 1_000, overlapChars = 100),
            DocumentType.TSV to ChunkingStrategySpec(STRATEGY_LINE, maxChars = 1_000, overlapChars = 100),
            DocumentType.JSON to ChunkingStrategySpec(STRATEGY_JSON_STRUCTURAL, maxChars = 1_200, overlapChars = 150),
            DocumentType.XML to ChunkingStrategySpec(STRATEGY_XML_STRUCTURAL, maxChars = 1_200, overlapChars = 150),
            DocumentType.YAML to ChunkingStrategySpec(STRATEGY_YAML_STRUCTURAL, maxChars = 1_000, overlapChars = 100),
        )
    }
}
