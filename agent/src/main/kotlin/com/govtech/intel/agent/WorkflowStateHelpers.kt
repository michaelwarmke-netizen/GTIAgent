/**
 * Shared session-state serialization, node latency timing, USPTO lookup dispatch,
 * and final run-audit helpers used across workflow nodes.
 */
package com.govtech.intel.agent

import com.google.adk.kt.agents.Context
import com.google.adk.kt.tools.ToolContext
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.CitationAudit
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.observability.CacheStats
import com.govtech.intel.observability.CitationAuditSummary
import com.govtech.intel.observability.DataCompletenessAudit
import com.govtech.intel.observability.McpCallSummary
import com.govtech.intel.observability.NodeCompletionEvent
import com.govtech.intel.observability.RunAuditRecord
import com.govtech.intel.security.Hashing
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString

internal object WorkflowStateHelpers {
    suspend fun lookupUsptoForVendor(
        usptoLookup: UsptoLookupPort,
        normalizedName: String,
        dbaAlias: String?,
        context: Context,
        mcpCalls: MutableList<McpCallSummary>,
    ): UsptoLookupResult {
        if (usptoLookup is DetailedUsptoLookupPort) {
            val outcome = usptoLookup.lookupVendorDetailed(normalizedName, dbaAlias, ToolContext(context.invocationContext))
            mcpCalls.add(outcome.summary)
            return outcome.result
        }
        return runCatching { usptoLookup.lookupVendor(normalizedName, dbaAlias) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrElse { UsptoLookupResult.unavailable() }
    }

    suspend inline fun <T> timedNode(
        context: Context,
        nodeName: String,
        auditLogger: AuditLogger?,
        block: suspend () -> T,
    ): T {
        val startNanos = System.nanoTime()
        return try {
            block()
        } finally {
            val latencyMs = (System.nanoTime() - startNanos) / 1_000_000
            val latencies = readNodeLatencies(context).toMutableMap()
            latencies[nodeName] = (latencies[nodeName] ?: 0L) + latencyMs
            context.updateState(SessionKeys.NODE_LATENCIES, AppJson.withDefaults.encodeToString(latencies))
            auditLogger?.logNodeCompletion(
                NodeCompletionEvent(
                    traceId = context.invocationId,
                    sessionId = context.session.key.id ?: "unknown",
                    nodeName = nodeName,
                    latencyMs = latencyMs,
                ),
            )
        }
    }

    fun emitRunAudit(
        context: Context,
        deps: WorkflowDependencies,
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        audit: CitationAudit,
    ) {
        val logger = deps.auditLogger ?: return
        val dc = landscape.dataCompletenessSummary
        logger.logRunAudit(
            RunAuditRecord(
                sessionId = context.session.key.id ?: "unknown",
                traceId = context.invocationId,
                scopeSpecHash = Hashing.sha256Hex(AppJson.withDefaults.encodeToString(scope)),
                capabilityAreaSummary = scope.capabilityAreaSummary,
                inScope = true,
                cacheStats = deps.cacheStatsTracker?.snapshot() ?: CacheStats(),
                nodeLatenciesMs = readNodeLatencies(context),
                tokenUsage = deps.tokenUsageProvider(),
                hitlIterations = landscape.hitlIterations,
                appliedWeights = landscape.appliedWeights,
                citationAudit = CitationAuditSummary(
                    verificationStatus = audit.verificationStatus,
                    retryCount = (audit.attempts - 1).coerceAtLeast(0),
                    rejectedTokens = audit.rejectedTokensByAttempt.flatten(),
                ),
                dataCompleteness = DataCompletenessAudit(
                    overallStatus = dc.overallStatus,
                    usptoStatus = dc.usptoStatus,
                    usaSpendingStatus = dc.usaSpendingStatus,
                    affectedVendorCount = dc.affectedVendorCount,
                ),
                mcpCallSummary = readMcpCalls(context),
            ),
        )
    }

    fun readNodeLatencies(context: Context): Map<String, Long> =
        readOptionalJsonState(context, SessionKeys.NODE_LATENCIES) ?: emptyMap()

    fun readMcpCalls(context: Context): List<McpCallSummary> =
        readOptionalJsonState(context, SessionKeys.MCP_CALLS) ?: emptyList()

    fun appendMcpCalls(context: Context, newCalls: List<McpCallSummary>) {
        if (newCalls.isEmpty()) return
        context.updateState(SessionKeys.MCP_CALLS, AppJson.withDefaults.encodeToString(readMcpCalls(context) + newCalls))
    }

    inline fun <reified T> readJsonState(context: Context, key: String): T {
        val raw = context.state[key]?.toString()
            ?: throw IllegalStateException("Expected session state key '$key' to be present")
        return AppJson.withDefaults.decodeFromString(raw)
    }

    inline fun <reified T> readOptionalJsonState(context: Context, key: String): T? =
        context.state[key]?.toString()
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { AppJson.withDefaults.decodeFromString<T>(it) }.getOrNull() }
}
