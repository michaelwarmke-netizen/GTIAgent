package com.govtech.intel.dossier

import com.govtech.intel.model.CitationAudit
import com.govtech.intel.model.Dossier
import com.govtech.intel.model.DossierSynthesisOutput
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant

data class AssembledDossier(
    val dossier: Dossier,
    val dossierJson: String,
    val chatOutput: String,
)

object DossierAssembler {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    fun assemble(
        scope: ScopeSpec,
        landscape: ScoredLandscape,
        citationAudit: CitationAudit,
        markdownNarrative: String,
        generatedAt: Instant = Instant.now(),
        includeInlineJson: Boolean = false,
        synthesisProjection: DossierSynthesisOutput? = null,
    ): AssembledDossier {
        val dossier = Dossier(
            schemaVersion = "1.0",
            generatedAt = generatedAt.toString(),
            capabilityArea = scope,
            landscapeVerdict = landscape.landscapeVerdict,
            verdictRationale = landscape.verdictRationale,
            appliedWeights = landscape.appliedWeights,
            hitlIterations = landscape.hitlIterations,
            dataCompletenessSummary = landscape.dataCompletenessSummary,
            vendors = landscape.vendors,
            citationAudit = citationAudit,
            markdownNarrative = markdownNarrative,
            synthesisProjection = synthesisProjection,
        )
        val dossierJson = json.encodeToString(dossier)
        val chatOutput = if (includeInlineJson) {
            "$markdownNarrative\n\n```json\n$dossierJson\n```"
        } else {
            markdownNarrative
        }
        return AssembledDossier(
            dossier = dossier,
            dossierJson = dossierJson,
            chatOutput = chatOutput,
        )
    }
}
