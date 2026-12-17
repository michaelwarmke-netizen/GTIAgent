/**
 * Constructs the allow-list of verified contract IDs, patent numbers, and dollar
 * amounts extracted from a scored landscape and the user's original prompt.
 */
package com.govtech.intel.dossier

import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.VerifiedCitationRegistry

/**
 * Collects every verified identifier and dollar figure permitted in synthesized dossier prose.
 */
object VerifiedCitationRegistryBuilder {
    private val policyThresholdDollars = setOf(0.0, 1_000_000.0, 5_000_000.0)
    private val promptIdRegex = Regex("""\b[A-Z]{1,4}\d{2,5}[- ]?\d{2}[- ]?[A-Z]{1,2}[- ]?\d{3,5}\b""", RegexOption.IGNORE_CASE)
    private val dollarRegex = Regex("""\$\d+(?:,\d{3})*(?:\.\d+)?\s*[KMBkmb]?""")

    /** Builds a [VerifiedCitationRegistry] from [landscape] plus any tokens echoed from [userPrompt]. */
    fun build(landscape: ScoredLandscape, userPrompt: String = ""): VerifiedCitationRegistry {
        val sbirIds = mutableSetOf<String>()
        val usptoNumbers = mutableSetOf<String>()
        val usaSpendingIds = mutableSetOf<String>()
        val dollars = mutableSetOf<Double>().apply { addAll(policyThresholdDollars) }

        for (vendor in landscape.vendors) {
            dollars.add(vendor.sbirSummary.totalSbirDollars)
            dollars.add(vendor.spendSummary.sr3St3Obligations)
            dollars.add(vendor.spendSummary.postPhase2NonSbirDodObligations)

            for (citation in vendor.citations) {
                when (citation.source) {
                    CitationSource.SBIR -> sbirIds.add(citation.identifier)
                    CitationSource.USPTO -> usptoNumbers.add(citation.identifier)
                    CitationSource.USASPENDING -> usaSpendingIds.add(citation.identifier)
                }
                citation.amountUsd?.let { dollars.add(it) }
            }
        }

        if (landscape.vendors.isNotEmpty()) {
            dollars.add(landscape.vendors.sumOf { it.sbirSummary.totalSbirDollars })
            dollars.add(landscape.vendors.sumOf { it.spendSummary.sr3St3Obligations })
            dollars.add(landscape.vendors.sumOf { it.spendSummary.postPhase2NonSbirDodObligations })
        }

        return VerifiedCitationRegistry(
            sbirIds = sbirIds,
            usptoNumbers = usptoNumbers,
            usaSpendingAwardIds = usaSpendingIds,
            allowedDollarAmounts = dollars,
            userInputExemptions = extractUserPromptExemptions(userPrompt),
        )
    }

    private fun extractUserPromptExemptions(userPrompt: String): Set<String> {
        if (userPrompt.isBlank()) return emptySet()
        val ids = promptIdRegex.findAll(userPrompt).map { CitationVerifier.normalizeId(it.value) }
        val dollars = dollarRegex.findAll(userPrompt).map { CitationVerifier.normalizeDollarToken(it.value) }
        return (ids + dollars).toSet()
    }
}
