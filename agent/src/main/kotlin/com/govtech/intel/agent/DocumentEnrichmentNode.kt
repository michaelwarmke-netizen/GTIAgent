/**
 * Parallel ADK workflow node that retrieves supporting document passages during
 * enrichment and persists them in session state for narrative synthesis only.
 */
package com.govtech.intel.agent

import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeConfig
import com.google.adk.kt.workflow.node
import com.govtech.intel.agent.WorkflowStateHelpers.readJsonState
import com.govtech.intel.agent.WorkflowStateHelpers.timedNode
import com.govtech.intel.model.AppJson
import com.govtech.intel.model.ScopeSpec
import kotlinx.serialization.encodeToString
import kotlin.time.Duration.Companion.seconds

internal object DocumentEnrichmentNode {
    private const val DEFAULT_CHUNK_LIMIT = 8

    /** Builds the parallel enrichment node executing the `search_documents` tool. */
    fun build(
        deps: WorkflowDependencies,
        searchDocumentsTool: BaseTool,
        errorCallback: GovTechToolErrorCallback,
    ): Node = node<SbirIntel, DocumentIntel>(
        name = "document_enrichment",
        config = NodeConfig(timeout = 60.seconds),
    ) { context, _ ->
        timedNode(context, "document_enrichment", deps.auditLogger) {
            val scope = readJsonState<ScopeSpec>(context, SessionKeys.SCOPE_SPEC)
            val response = DeterministicToolExecutor.execute(
                context = context,
                tool = searchDocumentsTool,
                args = mapOf(
                    "scopeJson" to AppJson.withDefaults.encodeToString(scope),
                    "limit" to DEFAULT_CHUNK_LIMIT,
                ),
                onToolError = errorCallback,
            )
            val intel = response["result"]?.toString()
                ?.let { runCatching { AppJson.withDefaults.decodeFromString<DocumentIntel>(it) }.getOrNull() }
                ?: DocumentIntel(emptyList())
            context.updateState(SessionKeys.DOCUMENT_INTEL, AppJson.withDefaults.encodeToString(intel))
            intel
        }
    }
}
