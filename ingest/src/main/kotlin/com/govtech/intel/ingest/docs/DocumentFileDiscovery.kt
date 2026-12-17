/**
 * Filesystem helpers for discovering documents to ingest, deriving display titles,
 * and opening local DuckDB JDBC connections.
 */
package com.govtech.intel.ingest.docs

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

internal object DocumentFileDiscovery {
    /**
     * Expands [targetPaths] into a deterministically ordered, deduplicated list of
     * regular files. Directories are walked recursively while skipping hidden entries.
     */
    fun discover(targetPaths: List<Path>): List<DiscoveredFile> {
        val seen = linkedMapOf<Path, DiscoveredFile>()
        for (raw in targetPaths) {
            val normalized = raw.toAbsolutePath().normalize()
            require(Files.exists(normalized)) { "Path not found: $raw" }
            if (Files.isRegularFile(normalized)) {
                seen[normalized] = DiscoveredFile(normalized, sourceRoot = null, explicit = true)
                continue
            }
            if (!Files.isDirectory(normalized)) continue
            walkDirectory(normalized, seen)
        }
        return seen.values.toList()
    }

    /** Picks the first top-level Markdown heading as title when available, else the filename stem. */
    fun deriveTitle(path: Path, docType: DocumentType, text: String): String {
        if (docType == DocumentType.MARKDOWN) {
            val heading = text.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("# ") }
                ?.removePrefix("# ")
                ?.trim()
            if (!heading.isNullOrEmpty()) return heading
        }
        val fileName = path.fileName?.toString().orEmpty()
        return fileName.substringBeforeLast('.', missingDelimiterValue = fileName)
    }

    /** Opens a DuckDB file connection, creating parent directories if needed. */
    fun openFileConnection(dbPath: Path): Connection {
        dbPath.parent?.let { Files.createDirectories(it) }
        return DriverManager.getConnection("jdbc:duckdb:${dbPath.toAbsolutePath()}")
    }

    private fun walkDirectory(root: Path, seen: MutableMap<Path, DiscoveredFile>) {
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) && !isHiddenRelative(root, it) }
                .sorted()
                .forEach { file ->
                    val normalized = file.toAbsolutePath().normalize()
                    seen.putIfAbsent(normalized, DiscoveredFile(normalized, sourceRoot = root, explicit = false))
                }
        }
    }

    private fun isHiddenRelative(root: Path, file: Path): Boolean =
        root.relativize(file).any { part -> part.toString().startsWith(".") }
}
