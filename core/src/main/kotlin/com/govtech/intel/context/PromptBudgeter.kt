/**
 * Priority-based prompt budgeter that uses a model-backed [TokenCounter] (such as
 * Gemini's `countTokens` API) when supported by the target model, falling back to
 * a fast local character-based heuristic. Pins Tier 1 invariants, compacts Tier 2
 * lower-ranked vendors (ranks 11-25) when over budget, and trims Tier 3
 * lowest-scoring document chunks and older turns first.
 */
package com.govtech.intel.context

import com.govtech.intel.context.PromptAssembler.assembleIntake
import com.govtech.intel.context.PromptAssembler.assembleSynthesis
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.observability.ContextBudgetEvent
import com.govtech.intel.storage.DocumentChunkMatch

/**
 * Deterministic prompt-budgeting helpers shared between synthesis and intake nodes.
 */
object PromptBudgeter {
    private const val CHARS_PER_TOKEN = 4

    /**
     * Counts tokens in [text] for [modelName] using [tokenCounter] when provided and
     * supported by the model; otherwise falls back to [estimateTokens].
     */
    suspend fun countTokens(text: String, modelName: String? = null, tokenCounter: TokenCounter? = null): Int {
        if (text.isEmpty()) return 0
        if (tokenCounter != null && !modelName.isNullOrBlank() && tokenCounter.supportsModel(modelName)) {
            val exact = tokenCounter.countTokens(text, modelName)
            if (exact != null && exact >= 0) return exact
        }
        return estimateTokens(text)
    }

    /** Fast local heuristic estimating token count (~4 UTF-16 characters per token). */
    fun estimateTokens(text: String): Int = if (text.isEmpty()) 0 else (text.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN

    /**
     * Budgets a synthesizer prompt to stay within [maxTokens] by trimming lowest-scoring
     * [supportingDocuments] first (Tier 3), then compacting vendors with `rank > 10`
     * into one-line summaries (Tier 2). Tier 1 ([instructions], [scope], [registry], and
     * [correctionFeedback]) is pinned and never dropped.
     */
    suspend fun budgetSynthesis(
        instructions: String,
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
        correctionFeedback: String?,
        supportingDocuments: List<DocumentChunkMatch>,
        maxTokens: Int,
        traceId: String = "synth",
        sessionId: String = "unknown",
        modelName: String? = null,
        tokenCounter: TokenCounter? = null,
    ): BudgetedSynthesisPrompt {
        val rankedDocs = supportingDocuments.sortedByDescending { it.relevanceScore }.toMutableList()
        val initialPrompt = assembleSynthesis(instructions, scope, landscape, registry, correctionFeedback, rankedDocs, compactTail = false)
        val tokensBefore = countTokens(initialPrompt, modelName, tokenCounter)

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
        var candidate = initialPrompt
        var currentTokens = tokensBefore
        while (currentTokens > maxTokens && rankedDocs.isNotEmpty()) {
            rankedDocs.removeAt(rankedDocs.lastIndex)
            chunksDropped++
            candidate = assembleSynthesis(instructions, scope, landscape, registry, correctionFeedback, rankedDocs, compactTail = false)
            currentTokens = countTokens(candidate, modelName, tokenCounter)
        }

        // Tier 2: compact lower-ranked vendors (ranks 11-25) to one-line summaries when still over budget.
        val tailCount = landscape.vendors.count { it.rank > 10 }
        var vendorsCompacted = 0
        if (currentTokens > maxTokens && tailCount > 0) {
            vendorsCompacted = tailCount
            candidate = assembleSynthesis(instructions, scope, landscape, registry, correctionFeedback, rankedDocs, compactTail = true)
            currentTokens = countTokens(candidate, modelName, tokenCounter)
        }

        return BudgetedSynthesisPrompt(
            prompt = candidate,
            keptDocuments = rankedDocs.toList(),
            auditEvent = ContextBudgetEvent(
                traceId = traceId, sessionId = sessionId, operation = "synthesizer_agent",
                estimatedTokensBefore = tokensBefore, estimatedTokensAfter = currentTokens, maxTokens = maxTokens,
                chunksKept = rankedDocs.size, chunksDropped = chunksDropped, vendorsCompacted = vendorsCompacted,
            ),
        )
    }

    /**
     * Combines an optional [compactedSummary], the latest [turnWindow] entries of [priorTurns],
     * and [currentPrompt]. Drops older turns past the window (or when over [maxTokens]) while
     * keeping [currentPrompt] and [compactedSummary] pinned.
     */
    suspend fun budgetIntake(
        compactedSummary: String?,
        priorTurns: List<String>,
        currentPrompt: String,
        turnWindow: Int,
        maxTokens: Int,
        traceId: String = "intake",
        sessionId: String = "unknown",
        modelName: String? = null,
        tokenCounter: TokenCounter? = null,
    ): BudgetedIntakePrompt {
        val beforePrompt = assembleIntake(compactedSummary, priorTurns, currentPrompt)
        val tokensBefore = countTokens(beforePrompt, modelName, tokenCounter)
        val windowed = if (turnWindow <= 0) mutableListOf() else priorTurns.takeLast(turnWindow).toMutableList()
        var dropped = priorTurns.size - windowed.size

        var candidate = if (dropped == 0) beforePrompt else assembleIntake(compactedSummary, windowed, currentPrompt)
        var currentTokens = if (dropped == 0) tokensBefore else countTokens(candidate, modelName, tokenCounter)
        while (currentTokens > maxTokens && windowed.isNotEmpty()) {
            windowed.removeAt(0)
            dropped++
            candidate = assembleIntake(compactedSummary, windowed, currentPrompt)
            currentTokens = countTokens(candidate, modelName, tokenCounter)
        }

        return BudgetedIntakePrompt(
            prompt = candidate,
            auditEvent = ContextBudgetEvent(
                traceId = traceId, sessionId = sessionId, operation = "intake_agent",
                estimatedTokensBefore = tokensBefore, estimatedTokensAfter = currentTokens, maxTokens = maxTokens,
                turnsKept = windowed.size, turnsDropped = dropped, hadCompactedSummary = !compactedSummary.isNullOrBlank(),
            ),
        )
    }

}
