/**
 * Deterministic priority-based prompt budgeter using a fast local token estimator
 * (no external network call). Pins Tier 1 invariants, compacts Tier 2 lower-ranked
 * vendors (ranks 11-25) when over budget, and trims Tier 3 lowest-scoring document
 * chunks and older turns first.
 */
package com.govtech.intel.context

import com.govtech.intel.model.AppJson
import com.govtech.intel.model.DossierVendor
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.observability.ContextBudgetEvent
import com.govtech.intel.storage.DocumentChunkMatch
import kotlinx.serialization.encodeToString
import java.util.Locale

/**
 * Deterministic prompt-budgeting helpers shared between synthesis and intake nodes.
 */
object PromptBudgeter {
    private const val CHARS_PER_TOKEN = 4

    /** Fast local heuristic estimating token count (~4 UTF-16 characters per token). */
    fun estimateTokens(text: String): Int = if (text.isEmpty()) 0 else (text.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN

    /**
     * Budgets a synthesizer prompt to stay within [maxTokens] by trimming lowest-scoring
     * [supportingDocuments] first (Tier 3), then compacting vendors with `rank > 10`
     * into one-line summaries (Tier 2). Tier 1 ([instructions], [scope], [registry], and
     * [correctionFeedback]) is pinned and never dropped.
     */
    fun budgetSynthesis(
        instructions: String,
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
        correctionFeedback: String?,
        supportingDocuments: List<DocumentChunkMatch>,
        maxTokens: Int,
        traceId: String = "synth",
        sessionId: String = "unknown",
    ): BudgetedSynthesisPrompt {
        val rankedDocs = supportingDocuments.sortedByDescending { it.relevanceScore }.toMutableList()
        val initialPrompt = assembleSynthesis(instructions, scope, landscape, registry, correctionFeedback, rankedDocs, compactTail = false)
        val tokensBefore = estimateTokens(initialPrompt)

        if (tokensBefore <= maxTokens) {
            return BudgetedSynthesisPrompt(
                prompt = initialPrompt,
                keptDocuments = rankedDocs.toList(),
                auditEvent = ContextBudgetEvent(
                    traceId = traceId, sessionId = sessionId, operation = "synthesizer_agent",
                    estimatedTokensBefore = tokensBefore, estimatedTokensAfter = tokensBefore, maxTokens = maxTokens,
                    chunksKept = rankedDocs.size, chunksDropped = 0, vendorsCompacted = 0,
                ),
            )
        }

        // Tier 3: drop lowest-scoring supporting document chunks first.
        var chunksDropped = 0
        var compactTail = false
        var candidate = initialPrompt
        while (estimateTokens(candidate) > maxTokens && rankedDocs.isNotEmpty()) {
            rankedDocs.removeAt(rankedDocs.lastIndex)
            chunksDropped++
            candidate = assembleSynthesis(instructions, scope, landscape, registry, correctionFeedback, rankedDocs, compactTail = false)
        }

        // Tier 2: compact lower-ranked vendors (ranks 11-25) to one-line summaries when still over budget.
        val tailCount = landscape.vendors.count { it.rank > 10 }
        var vendorsCompacted = 0
        if (estimateTokens(candidate) > maxTokens && tailCount > 0) {
            compactTail = true
            vendorsCompacted = tailCount
            candidate = assembleSynthesis(instructions, scope, landscape, registry, correctionFeedback, rankedDocs, compactTail = true)
        }

        val tokensAfter = estimateTokens(candidate)
        return BudgetedSynthesisPrompt(
            prompt = candidate,
            keptDocuments = rankedDocs.toList(),
            auditEvent = ContextBudgetEvent(
                traceId = traceId, sessionId = sessionId, operation = "synthesizer_agent",
                estimatedTokensBefore = tokensBefore, estimatedTokensAfter = tokensAfter, maxTokens = maxTokens,
                chunksKept = rankedDocs.size, chunksDropped = chunksDropped, vendorsCompacted = vendorsCompacted,
            ),
        )
    }

    /**
     * Combines an optional [compactedSummary], the latest [turnWindow] entries of [priorTurns],
     * and [currentPrompt]. Drops older turns past the window (or when over [maxTokens]) while
     * keeping [currentPrompt] and [compactedSummary] pinned.
     */
    fun budgetIntake(
        compactedSummary: String?,
        priorTurns: List<String>,
        currentPrompt: String,
        turnWindow: Int,
        maxTokens: Int,
        traceId: String = "intake",
        sessionId: String = "unknown",
    ): BudgetedIntakePrompt {
        val beforePrompt = assembleIntake(compactedSummary, priorTurns, currentPrompt)
        val tokensBefore = estimateTokens(beforePrompt)
        val windowed = if (turnWindow <= 0) mutableListOf() else priorTurns.takeLast(turnWindow).toMutableList()
        var dropped = priorTurns.size - windowed.size

        var candidate = assembleIntake(compactedSummary, windowed, currentPrompt)
        while (estimateTokens(candidate) > maxTokens && windowed.isNotEmpty()) {
            windowed.removeAt(0)
            dropped++
            candidate = assembleIntake(compactedSummary, windowed, currentPrompt)
        }

        return BudgetedIntakePrompt(
            prompt = candidate,
            auditEvent = ContextBudgetEvent(
                traceId = traceId, sessionId = sessionId, operation = "intake_agent",
                estimatedTokensBefore = tokensBefore, estimatedTokensAfter = estimateTokens(candidate), maxTokens = maxTokens,
                turnsKept = windowed.size, turnsDropped = dropped, hadCompactedSummary = !compactedSummary.isNullOrBlank(),
            ),
        )
    }

    private fun assembleSynthesis(
        instructions: String,
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
        correctionFeedback: String?,
        docs: List<DocumentChunkMatch>,
        compactTail: Boolean,
    ): String {
        val feedbackSection = if (!correctionFeedback.isNullOrBlank()) {
            "\nCORRECTION FEEDBACK FROM CITATION GUARDRAIL:\n$correctionFeedback\n"
        } else ""
        val landscapeSection = if (!compactTail) {
            AppJson.withDefaults.encodeToString(landscape)
        } else {
            val topLandscape = landscape.copy(vendors = landscape.vendors.filter { it.rank <= 10 })
            val tailLines = landscape.vendors.filter { it.rank > 10 }.joinToString("\n") { formatCompactVendor(it) }
            "${AppJson.withDefaults.encodeToString(topLandscape)}\nADDITIONAL SCREENED VENDORS (COMPACTED):\n$tailLines"
        }
        val docsSection = if (docs.isNotEmpty()) {
            val formatted = docs.joinToString("\n---\n") { d ->
                "[DOC:${d.documentId}] (${d.title}, ${d.documentType}, chunk ${d.chunkIndex}):\n${d.contentText}"
            }
            "\nSUPPORTING DOCUMENTS (narrative context only; never alter deterministic scores or verdict):\n$formatted\n"
        } else ""

        return """
            $instructions
            $feedbackSection
            SCOPE:
            ${AppJson.withDefaults.encodeToString(scope)}

            SCORED LANDSCAPE:
            $landscapeSection

            VERIFIED CITATION REGISTRY:
            ${AppJson.withDefaults.encodeToString(registry)}
            $docsSection
        """.trimIndent()
    }

    private fun formatCompactVendor(v: DossierVendor): String =
        "#${v.rank} ${v.canonicalName} | ${v.classification} | ${v.classificationRationale} | " +
            "millRisk=${v.millRiskScore ?: "N/A"} | sbirUsd=${"%.0f".format(Locale.US, v.sbirSummary.totalSbirDollars)}"

    private fun assembleIntake(summary: String?, turns: List<String>, currentPrompt: String): String {
        if (summary.isNullOrBlank() && turns.isEmpty()) return currentPrompt
        return buildString {
            if (!summary.isNullOrBlank()) {
                appendLine("COMPACTED SESSION SUMMARY:")
                appendLine(summary.trim())
                appendLine()
            }
            if (turns.isNotEmpty()) {
                appendLine("RECENT CONVERSATION TURNS:")
                turns.forEach { appendLine("- $it") }
                appendLine()
            }
            appendLine("CURRENT USER REQUEST:")
            append(currentPrompt)
        }.trimEnd()
    }
}
