/**
 * Configuration and result models for two-layer context management
 * (session compaction and priority-based per-call prompt budgeting).
 */
package com.govtech.intel.context

import com.govtech.intel.config.EnvironmentConfig
import com.govtech.intel.observability.ContextBudgetEvent
import com.govtech.intel.storage.DocumentChunkMatch

/** Configurable thresholds controlling both session compaction and per-call prompt budgets. */
data class ContextManagementConfig(
    val compactionTokenThreshold: Int = EnvironmentConfig.DEFAULT_COMPACTION_TOKEN_THRESHOLD,
    val compactionRetentionSize: Int = EnvironmentConfig.DEFAULT_COMPACTION_RETENTION_SIZE,
    val intakeTurnWindow: Int = EnvironmentConfig.DEFAULT_INTAKE_TURN_WINDOW,
    val maxPromptTokens: Int = EnvironmentConfig.DEFAULT_MAX_PROMPT_TOKENS,
) {
    init {
        require(compactionTokenThreshold > 0) { "compactionTokenThreshold must be positive." }
        require(compactionRetentionSize >= 0) { "compactionRetentionSize must be non-negative." }
        require(intakeTurnWindow >= 0) { "intakeTurnWindow must be non-negative." }
        require(maxPromptTokens > 0) { "maxPromptTokens must be positive." }
    }
}

/** Result of budgeting a synthesis prompt along with kept documents and audit counters. */
data class BudgetedSynthesisPrompt(
    val prompt: String,
    val keptDocuments: List<DocumentChunkMatch>,
    val auditEvent: ContextBudgetEvent,
)

/** Result of budgeting an intake prompt with session summary and sliding turn window. */
data class BudgetedIntakePrompt(
    val prompt: String,
    val auditEvent: ContextBudgetEvent,
)
