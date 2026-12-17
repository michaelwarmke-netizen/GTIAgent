/**
 * Telemetry and audit-record models capturing token usage, cache hit counters,
 * MCP call latencies, node durations, and end-of-run summaries.
 */
package com.govtech.intel.observability

import com.govtech.intel.model.OverallDataStatus
import com.govtech.intel.model.ScoringWeights
import com.govtech.intel.model.SourceStatus
import com.govtech.intel.model.VerificationStatus
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class CacheCounters(
    val hits: Long = 0,
    val misses: Long = 0,
)

@Serializable
data class CacheStats(
    val sbirDuckDb: CacheCounters = CacheCounters(),
    val usptoCache: CacheCounters = CacheCounters(),
    val usaSpendingCache: CacheCounters = CacheCounters(),
)

@Serializable
data class TokenCount(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
) {
    operator fun plus(other: TokenCount): TokenCount = TokenCount(
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
    )
}

@Serializable
data class TokenUsage(
    val intakeAgent: TokenCount = TokenCount(),
    val hitlFallbackParser: TokenCount = TokenCount(),
    val synthesizerAgent: TokenCount = TokenCount(),
)

@Serializable
data class McpCallSummary(
    val toolName: String,
    val outcomeCode: String,
    val latencyMs: Long,
)

@Serializable
data class CitationAuditSummary(
    val verificationStatus: VerificationStatus,
    val retryCount: Int,
    val rejectedTokens: List<String> = emptyList(),
)

@Serializable
data class DataCompletenessAudit(
    val overallStatus: OverallDataStatus,
    val usptoStatus: SourceStatus,
    val usaSpendingStatus: SourceStatus,
    val affectedVendorCount: Int,
)

@Serializable
data class NodeCompletionEvent(
    val eventType: String = "NODE_COMPLETE",
    val traceId: String,
    val sessionId: String,
    val nodeName: String,
    val latencyMs: Long,
)

@Serializable
data class SecurityRefusalEvent(
    val eventType: String = "SECURITY_REFUSAL",
    val traceId: String,
    val sessionId: String,
    val rejectionReason: String,
    val inputSha256: String,
)

@Serializable
data class ModelFailoverEvent(
    val eventType: String = "MODEL_FAILOVER",
    val traceId: String,
    val sessionId: String,
    val operation: String,
    val primaryModel: String,
    val fallbackModel: String,
    val primaryAttempts: Int,
    val reason: String,
)

@Serializable
data class ModelFailureEvent(
    val eventType: String = "MODEL_FAILURE",
    val traceId: String,
    val sessionId: String,
    val operation: String,
    val primaryModel: String,
    val fallbackModel: String?,
    val attempts: Int,
    val retriable: Boolean,
    val reason: String,
)

@Serializable
data class ContextBudgetEvent(
    val eventType: String = "CONTEXT_BUDGET",
    val traceId: String,
    val sessionId: String,
    val operation: String,
    val estimatedTokensBefore: Int,
    val estimatedTokensAfter: Int,
    val maxTokens: Int,
    val chunksKept: Int = 0,
    val chunksDropped: Int = 0,
    val vendorsCompacted: Int = 0,
    val turnsKept: Int = 0,
    val turnsDropped: Int = 0,
    val hadCompactedSummary: Boolean = false,
)

@Serializable
data class RunAuditRecord(
    val eventType: String = "RUN_AUDIT",
    val sessionId: String,
    val traceId: String,
    val scopeSpecHash: String,
    val capabilityAreaSummary: String,
    val inScope: Boolean,
    val rejectionReason: String? = null,
    val cacheStats: CacheStats = CacheStats(),
    val nodeLatenciesMs: Map<String, Long> = emptyMap(),
    val tokenUsage: TokenUsage = TokenUsage(),
    val hitlIterations: Int = 0,
    val appliedWeights: ScoringWeights? = null,
    val citationAudit: CitationAuditSummary? = null,
    val dataCompleteness: DataCompletenessAudit? = null,
    val mcpCallSummary: List<McpCallSummary> = emptyList(),
)

class CacheStatsTracker {
    private val sbirHits = AtomicLong(0)
    private val sbirMisses = AtomicLong(0)
    private val usptoHits = AtomicLong(0)
    private val usptoMisses = AtomicLong(0)
    private val usaSpendingHits = AtomicLong(0)
    private val usaSpendingMisses = AtomicLong(0)

    fun recordSbir(hit: Boolean) {
        if (hit) sbirHits.incrementAndGet() else sbirMisses.incrementAndGet()
    }

    fun recordCache(source: String, hit: Boolean) {
        when (source.uppercase()) {
            "USPTO" -> if (hit) usptoHits.incrementAndGet() else usptoMisses.incrementAndGet()
            "USASPENDING" -> if (hit) usaSpendingHits.incrementAndGet() else usaSpendingMisses.incrementAndGet()
        }
    }

    fun snapshot(): CacheStats = CacheStats(
        sbirDuckDb = CacheCounters(sbirHits.get(), sbirMisses.get()),
        usptoCache = CacheCounters(usptoHits.get(), usptoMisses.get()),
        usaSpendingCache = CacheCounters(usaSpendingHits.get(), usaSpendingMisses.get()),
    )
}
