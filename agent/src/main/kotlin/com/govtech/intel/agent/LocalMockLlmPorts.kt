/**
 * Zero-cost deterministic local implementations of the intake and synthesizer
 * LLM ports for running and inspecting the full workflow without a Gemini API key.
 */
package com.govtech.intel.agent

import com.govtech.intel.dossier.DeterministicFallbackRenderer
import com.govtech.intel.model.DossierSynthesisOutput
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.VerifiedCitationRegistry

/**
 * Simple keyword-extracting [IntakeLlmPort] used when running with `--mock-llm`.
 */
class LocalMockIntakeLlmPort : IntakeLlmPort {
    override suspend fun scope(userPrompt: String): ScopeSpec {
        val trimmed = userPrompt.trim()
        val keywords = trimmed.split(Regex("""\W+"""))
            .map { it.lowercase() }
            .filter { it.length >= 4 }
            .distinct()
            .take(8)
        return ScopeSpec(
            capabilityAreaSummary = trimmed.take(200).ifBlank { "Local mock capability area" },
            semanticQuery = trimmed.take(500).ifBlank { "defense capability" },
            keywords = keywords,
            inScope = trimmed.isNotBlank(),
            rejectionReason = if (trimmed.isBlank()) "Prompt was empty." else null,
        )
    }
}

/**
 * Deterministic [SynthesizerLlmPort] that delegates directly to [DeterministicFallbackRenderer]
 * when running with `--mock-llm`.
 */
class LocalMockSynthesizerLlmPort : SynthesizerLlmPort {
    override suspend fun synthesize(
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        registry: VerifiedCitationRegistry,
        correctionFeedback: String?,
    ): DossierSynthesisOutput {
        val markdown = DeterministicFallbackRenderer.render(
            scope = scope,
            landscape = landscape,
            registry = registry,
            isGuardrailFallback = false,
        )
        return DossierSynthesisOutput(
            executiveSummary = "Mock-LLM deterministic summary for ${scope.capabilityAreaSummary}.",
            verdictNarrative = landscape.verdictRationale,
            vendorDeepDives = emptyList(),
            caveatsMarkdown = "Generated locally using `--mock-llm` without external language-model calls.",
            fullMarkdownNarrative = markdown,
        )
    }
}
