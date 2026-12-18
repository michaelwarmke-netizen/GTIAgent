/**
 * Workflow dependency ports, intermediate session-state DTOs, and canonical
 * session-key constants for the GovTech market-gap ADK graph.
 */
package com.govtech.intel.agent

import com.google.adk.kt.summarizer.EventSummarizer
import com.govtech.intel.clients.NonSbirIncumbent
import com.govtech.intel.clients.UsaSpendingLookupPort
import com.govtech.intel.clients.UsaSpendingLookupResult
import com.govtech.intel.clients.UsptoLookupPort
import com.govtech.intel.clients.UsptoLookupResult
import com.govtech.intel.context.ContextManagementConfig
import com.govtech.intel.context.TokenCounter
import com.govtech.intel.embedding.EmbeddingClient
import com.govtech.intel.model.DossierSynthesisOutput
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.observability.AuditLogger
import com.govtech.intel.observability.CacheStatsTracker
import com.govtech.intel.observability.TokenUsage
import com.govtech.intel.storage.DocumentChunkMatch
import com.govtech.intel.storage.DocumentSearchPort
import com.govtech.intel.storage.SbirSearchPort
import com.govtech.intel.storage.SbirVendorMatch
import kotlinx.serialization.Serializable
import java.time.LocalDate

/** Port that translates a raw user prompt into a structured [ScopeSpec] and scope decision. */
fun interface IntakeLlmPort {
    /** Model identifier used by this port, or `null` for local/mock implementations. */
    val modelName: String? get() = null

    /** Analyzes [userPrompt] and returns the extracted scope specification. */
    suspend fun scope(userPrompt: String): ScopeSpec
}

/** Port that generates a schema-enforced narrative dossier from verified deterministic outputs. */
fun interface SynthesizerLlmPort {
    /** Model identifier used by this port, or `null` for local/mock implementations. */
    val modelName: String? get() = null
    /** Drafts a [DossierSynthesisOutput], optionally incorporating citation guardrail [correctionFeedback]. */
    suspend fun synthesize(
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
        correctionFeedback: String?,
    ): DossierSynthesisOutput

    /**
     * Drafts a [DossierSynthesisOutput] with optional retrieved [supportingDocuments]
     * for grounded narrative context. Defaults to delegating to [synthesize].
     */
    suspend fun synthesizeWithDocuments(
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
        correctionFeedback: String?,
        supportingDocuments: List<DocumentChunkMatch>,
    ): DossierSynthesisOutput = synthesize(scope, landscape, registry, correctionFeedback)

    companion object {
        /** Adapts a plain-Markdown synthesizer lambda into a [SynthesizerLlmPort]. */
        fun fromMarkdown(
            block: suspend (ScopeSpec, ScoredLandscape, VerifiedCitationRegistry, String?) -> String,
        ): SynthesizerLlmPort = SynthesizerLlmPort { scope, landscape, registry, feedback ->
            DossierSynthesisOutput.fromPlainMarkdown(block(scope, landscape, registry, feedback))
        }
    }
}

/** All external ports, configuration flags, and observability hooks injected into the workflow. */
data class WorkflowDependencies(
    val intakeLlm: IntakeLlmPort,
    val sbirSearch: SbirSearchPort,
    val embeddingClient: EmbeddingClient?,
    val usptoLookup: UsptoLookupPort,
    val usaSpendingLookup: UsaSpendingLookupPort,
    val synthesizerLlm: SynthesizerLlmPort,
    val documentSearch: DocumentSearchPort = DocumentSearchPort { _, _, _, _ -> emptyList() },
    val documentStrategyOverrides: Map<String, String> = emptyMap(),
    val eventSummarizer: EventSummarizer = DeterministicEventSummarizer(),
    val contextConfig: ContextManagementConfig = ContextManagementConfig(),
    val tokenCounter: TokenCounter? = null,
    val hitlReplyParser: HitlReplyParser = HitlReplyParser(),
    val today: LocalDate = LocalDate.now(),
    val skipHitl: Boolean = false,
    val includeInlineJson: Boolean = false,
    val auditLogger: AuditLogger? = null,
    val cacheStatsTracker: CacheStatsTracker? = null,
    val tokenUsageProvider: () -> TokenUsage = { TokenUsage() },
    val knownSecrets: Collection<String> = emptyList(),
)

/** Wrapper storing candidate SBIR/STTR vendors in workflow session state. */
@Serializable
data class SbirIntel(val vendors: List<SbirVendorMatch>)

/** Wrapper storing USPTO patent lookup results keyed by vendor ID in workflow session state. */
@Serializable
data class IpIntel(val byVendorKey: Map<String, UsptoLookupResult>)

/** Wrapper storing USASpending vendor lookups and discovered non-SBIR incumbents in session state. */
@Serializable
data class SpendIntel(
    val byVendorKey: Map<String, UsaSpendingLookupResult>,
    val nonSbirIncumbents: List<NonSbirIncumbent>,
)

/** Wrapper storing retrieved supporting document chunks in workflow session state. */
@Serializable
data class DocumentIntel(val chunks: List<DocumentChunkMatch>)

/** Canonical ADK session-state keys read and written across workflow nodes. */
object SessionKeys {
    const val USER_PROMPT = "_user_prompt"
    const val SCOPE_SPEC = "scope_spec"
    const val SBIR_INTEL = "sbir_intel"
    const val IP_INTEL = "ip_intel"
    const val SPEND_INTEL = "spend_intel"
    const val DOCUMENT_INTEL = "document_intel"
    const val SCORING_WEIGHTS = "scoring_weights"
    const val SCORED_LANDSCAPE = "scored_landscape"
    const val VERIFIED_CITATIONS = "verified_citations"
    const val DOSSIER_JSON = "dossier_json"

    // Internal workflow control keys
    const val HITL_ITERATIONS = "_hitl_iterations"
    const val HITL_PENDING_PREVIEW = "_hitl_pending_preview"
    const val SYNTH_ATTEMPTS = "_synth_attempts"
    const val SYNTH_DRAFT = "_synth_draft"
    const val SYNTH_PROJECTION = "_synth_projection"
    const val SYNTH_FEEDBACK = "_synth_feedback"
    const val REJECTED_BY_ATTEMPT = "_rejected_by_attempt"
    const val CITATION_AUDIT = "_citation_audit"
    const val NODE_LATENCIES = "_node_latencies"
    const val MCP_CALLS = "_mcp_calls"
    const val WORKFLOW_ERROR = "_workflow_error"
}
