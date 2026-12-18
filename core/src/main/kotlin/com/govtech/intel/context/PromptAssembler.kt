/**
 * Prompt text formatting helpers used by [PromptBudgeter] to render synthesis
 * and intake prompts (including compacting lower-ranked vendors to one-line summaries).
 */
package com.govtech.intel.context

import com.govtech.intel.model.AppJson
import com.govtech.intel.model.DossierVendor
import com.govtech.intel.model.ScopeSpec
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.VerifiedCitationRegistry
import com.govtech.intel.storage.DocumentChunkMatch
import kotlinx.serialization.encodeToString
import java.util.Locale

internal object PromptAssembler {
    fun assembleSynthesis(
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

    fun assembleIntake(summary: String?, turns: List<String>, currentPrompt: String): String {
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

    private fun formatCompactVendor(v: DossierVendor): String =
        "#${v.rank} ${v.canonicalName} | ${v.classification} | ${v.classificationRationale} | " +
            "millRisk=${v.millRiskScore ?: "N/A"} | sbirUsd=${"%.0f".format(Locale.US, v.sbirSummary.totalSbirDollars)}"
}
