/**
 * Wires the GovTech market-gap analysis nodes into a resumable Google ADK
 * workflow graph (intake, parallel enrichment, scoring, HITL, and synthesis).
 */
package com.govtech.intel.agent

import com.google.adk.kt.agents.ResumabilityConfig
import com.google.adk.kt.apps.App
import com.google.adk.kt.summarizer.EventsCompactionConfig
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.workflow.JoinNode
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.Workflow
import com.google.adk.kt.workflow.workflow

/**
 * Factory creating the resumable ADK [App] and underlying [Workflow] graph.
 */
object GovTechWorkflowFactory {
    /** Maximum prompt length accepted at intake before truncation. */
    const val MAX_PROMPT_CHARS = 20_000

    /** Creates a resumable ADK [App] with token-threshold event compaction enabled. */
    fun createApp(deps: WorkflowDependencies, appName: String = "govtech-market-gap"): App =
        App(
            appName = appName,
            rootNode = create(deps),
            resumabilityConfig = ResumabilityConfig(isResumable = true),
            eventsCompactionConfig = EventsCompactionConfig(
                summarizer = deps.eventSummarizer,
                tokenThreshold = deps.contextConfig.compactionTokenThreshold,
                eventRetentionSize = deps.contextConfig.compactionRetentionSize,
            ),
        )

    /** Builds the deterministic ADK [Workflow] graph using the injected [deps]. */
    fun create(deps: WorkflowDependencies): Workflow {
        val localTools = GovTechLocalTools(
            sbirSearch = deps.sbirSearch,
            embeddingClient = deps.embeddingClient,
            usaSpendingLookup = deps.usaSpendingLookup,
            documentSearch = deps.documentSearch,
            documentStrategyOverrides = deps.documentStrategyOverrides,
            today = deps.today,
            knownSecrets = deps.knownSecrets,
        )
        val toolsByName: Map<String, BaseTool> = localTools.generatedTools().associateBy { it.name }
        val errorCallback = GovTechToolErrorCallback(deps.knownSecrets)

        val intakeNode = IntakeAndDiscoveryNodes.buildIntakeNode(deps, MAX_PROMPT_CHARS)
        val refusalNode = IntakeAndDiscoveryNodes.buildRefusalNode(deps)
        val sbirNode = IntakeAndDiscoveryNodes.buildSbirDiscoveryNode(
            deps, toolsByName.getValue(GovTechLocalTools.TOOL_SEARCH_SBIR), errorCallback,
        )
        val usptoNode = EnrichmentAndScoringNodes.buildUsptoEnrichmentNode(deps)
        val usaSpendingNode = EnrichmentAndScoringNodes.buildUsaSpendingEnrichmentNode(
            deps, toolsByName.getValue(GovTechLocalTools.TOOL_LOOKUP_USASPENDING), errorCallback,
        )
        val documentNode = DocumentEnrichmentNode.build(
            deps, toolsByName.getValue(GovTechLocalTools.TOOL_SEARCH_DOCUMENTS), errorCallback,
        )
        val enrichmentJoin = JoinNode("enrichment_join")
        val scoringNode = EnrichmentAndScoringNodes.buildScoringNode(
            deps, toolsByName.getValue(GovTechLocalTools.TOOL_SCORE_LANDSCAPE), errorCallback,
        )
        val hitlReviewNode = HitlReviewNode.build(deps)
        val rescoreNode = EnrichmentAndScoringNodes.buildRescoreNode(deps)
        val synthesizerNode = SynthesisNodes.buildSynthesizerNode(deps)
        val citationNode = SynthesisNodes.buildCitationVerificationNode(deps)
        val fallbackNode = SynthesisNodes.buildFallbackRendererNode(deps)
        val assemblerNode = SynthesisNodes.buildDossierAssemblerNode(deps)
        val llmErrorNode = SynthesisNodes.buildLlmErrorNode(deps)

        return workflow("govtech-market-gap") {
            Start.then(intakeNode)

            intakeNode.on("out_of_scope").then(refusalNode)
            intakeNode.on("in_scope").then(sbirNode)
            intakeNode.on("llm_error").then(llmErrorNode)

            sbirNode.then(usptoNode, usaSpendingNode, documentNode).joinTo(enrichmentJoin)
            enrichmentJoin.then(scoringNode)

            scoringNode.on("skip_hitl").then(synthesizerNode)
            scoringNode.on("hitl").then(hitlReviewNode)

            hitlReviewNode.on("approved").then(synthesizerNode)
            hitlReviewNode.on("rescore").then(rescoreNode)
            rescoreNode.then(hitlReviewNode)

            synthesizerNode.on("ok").then(citationNode)
            synthesizerNode.on("llm_error").then(llmErrorNode)
            citationNode.on("retry").then(synthesizerNode)
            citationNode.on("fallback").then(fallbackNode)
            fallbackNode.then(assemblerNode)
            citationNode.on("verified").then(assemblerNode)
        }
    }
}
