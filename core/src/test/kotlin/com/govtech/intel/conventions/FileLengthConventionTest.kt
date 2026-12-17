package com.govtech.intel.conventions

import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertTrue

class FileLengthConventionTest {
    private val maxLines = 200
    private val modules = listOf("core", "ingest", "agent", "mcp-server")

    @Test
    fun `every main Kotlin source file stays at or under 200 lines`() {
        val repoRoot = findRepoRoot()
        val offenders = mutableListOf<Pair<String, Int>>()

        for (module in modules) {
            val mainDir = repoRoot.resolve("$module/src/main/kotlin")
            if (!Files.isDirectory(mainDir)) continue
            Files.walk(mainDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                    .forEach { file ->
                        val lineCount = Files.readAllLines(file).size
                        if (lineCount > maxLines) {
                            offenders.add(repoRoot.relativize(file).toString() to lineCount)
                        }
                    }
            }
        }

        val sorted = offenders.sortedByDescending { it.second }
        assertTrue(
            sorted.isEmpty(),
            "Found ${sorted.size} main Kotlin file(s) exceeding $maxLines lines:\n" +
                sorted.joinToString("\n") { (path, count) -> "  $count lines: $path" },
        )
    }

    private fun findRepoRoot(): Path {
        var current = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (current.parent != null && !Files.exists(current.resolve("settings.gradle.kts"))) {
            current = current.parent
        }
        require(Files.exists(current.resolve("settings.gradle.kts"))) {
            "Could not locate repository root containing settings.gradle.kts from ${System.getProperty("user.dir")}"
        }
        return current
    }
}
