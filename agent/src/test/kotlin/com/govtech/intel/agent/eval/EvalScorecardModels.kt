package com.govtech.intel.agent.eval

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Locale

@Serializable
data class EvalCaseResult(
    val id: String,
    val dimension: String,
    val category: String,
    val passed: Boolean,
    val score: Double,
    val detail: String,
)

@Serializable
data class DimensionScore(
    val dimension: String,
    val weight: Double,
    val passedCount: Int,
    val totalCount: Int,
    val score: Double,
)

@Serializable
data class EvalScorecard(
    val generatedAt: String,
    val totalCases: Int,
    val passedCases: Int,
    val overallWeightedScore: Double,
    val dimensions: List<DimensionScore>,
    val cases: List<EvalCaseResult>,
)

object EvalScorecardBuilder {
    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

    val DIMENSION_WEIGHTS: Map<String, Double> = linkedMapOf(
        "verdict_accuracy" to 0.20,
        "vendor_classification" to 0.15,
        "citation_fidelity" to 0.15,
        "trajectory_conformance" to 0.10,
        "retrieval_quality" to 0.15,
        "refusal_precision" to 0.10,
        "resilience_handling" to 0.15,
    )

    fun build(cases: List<EvalCaseResult>, generatedAt: Instant = Instant.now()): EvalScorecard {
        val dimensions = DIMENSION_WEIGHTS.map { (dim, weight) ->
            val dimCases = cases.filter { it.dimension == dim }
            val avg = if (dimCases.isEmpty()) 0.0 else dimCases.map { it.score }.average()
            DimensionScore(
                dimension = dim,
                weight = weight,
                passedCount = dimCases.count { it.passed },
                totalCount = dimCases.size,
                score = avg,
            )
        }
        val activeWeight = dimensions.filter { it.totalCount > 0 }.sumOf { it.weight }.coerceAtLeast(1e-9)
        val weighted = dimensions.filter { it.totalCount > 0 }.sumOf { it.score * it.weight } / activeWeight
        return EvalScorecard(
            generatedAt = generatedAt.toString(),
            totalCases = cases.size,
            passedCases = cases.count { it.passed },
            overallWeightedScore = weighted,
            dimensions = dimensions,
            cases = cases,
        )
    }

    fun writeReports(scorecard: EvalScorecard, outputDir: Path) {
        Files.createDirectories(outputDir)
        Files.writeString(outputDir.resolve("scorecard.json"), prettyJson.encodeToString(scorecard))
        Files.writeString(outputDir.resolve("scorecard.md"), toMarkdown(scorecard))
    }

    fun toMarkdown(scorecard: EvalScorecard): String = buildString {
        appendLine("# Full Evaluation Scorecard")
        appendLine()
        appendLine("- **Generated At:** ${scorecard.generatedAt}")
        appendLine("- **Cases Passed:** ${scorecard.passedCases} / ${scorecard.totalCases}")
        appendLine("- **Overall Weighted Score:** ${"%.2f%%".format(Locale.US, scorecard.overallWeightedScore * 100.0)}")
        appendLine()
        appendLine("## Dimension Scores")
        appendLine()
        appendLine("| Dimension | Weight | Passed | Score |")
        appendLine("| --- | ---: | ---: | ---: |")
        for (d in scorecard.dimensions) {
            appendLine("| `${d.dimension}` | ${"%.2f".format(Locale.US, d.weight)} | ${d.passedCount}/${d.totalCount} | ${"%.2f%%".format(Locale.US, d.score * 100.0)} |")
        }
        appendLine()
        appendLine("## Case Results")
        appendLine()
        appendLine("| ID | Dimension | Category | Pass | Score | Detail |")
        appendLine("| --- | --- | --- | :---: | ---: | --- |")
        for (c in scorecard.cases) {
            appendLine("| `${c.id}` | `${c.dimension}` | ${c.category} | ${if (c.passed) "PASS" else "FAIL"} | ${"%.2f".format(Locale.US, c.score)} | ${c.detail} |")
        }
    }

    fun toConsoleSummary(scorecard: EvalScorecard, reportDir: Path): String = buildString {
        appendLine("=== Full Eval Scorecard: ${scorecard.passedCases}/${scorecard.totalCases} passed | Overall=${"%.2f%%".format(Locale.US, scorecard.overallWeightedScore * 100.0)} ===")
        for (d in scorecard.dimensions) {
            appendLine("  - ${d.dimension.padEnd(24)} ${d.passedCount}/${d.totalCount}  (${"%.1f%%".format(Locale.US, d.score * 100.0)}, weight=${d.weight})")
        }
        appendLine("  Reports written to: $reportDir")
    }
}
