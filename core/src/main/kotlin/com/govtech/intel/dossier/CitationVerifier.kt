package com.govtech.intel.dossier

import com.govtech.intel.model.CitationSource
import com.govtech.intel.model.ScoredLandscape
import com.govtech.intel.model.VerifiedCitationRegistry
import java.util.Locale
import kotlin.math.abs

data class CitationVerificationResult(
    val passed: Boolean,
    val verifiedIdentifierCount: Int,
    val verifiedDollarCount: Int,
    val offendingTokens: List<String>,
)

object VerifiedCitationRegistryBuilder {
    private val policyThresholdDollars = setOf(0.0, 1_000_000.0, 5_000_000.0)
    private val promptIdRegex = Regex("""\b[A-Z]{1,4}\d{2,5}[- ]?\d{2}[- ]?[A-Z]{1,2}[- ]?\d{3,5}\b""", RegexOption.IGNORE_CASE)
    private val dollarRegex = Regex("""\$\d+(?:,\d{3})*(?:\.\d+)?\s*[KMBkmb]?""")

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

        val exemptions = extractUserPromptExemptions(userPrompt)
        return VerifiedCitationRegistry(
            sbirIds = sbirIds,
            usptoNumbers = usptoNumbers,
            usaSpendingAwardIds = usaSpendingIds,
            allowedDollarAmounts = dollars,
            userInputExemptions = exemptions,
        )
    }

    private fun extractUserPromptExemptions(userPrompt: String): Set<String> {
        if (userPrompt.isBlank()) return emptySet()
        val ids = promptIdRegex.findAll(userPrompt).map { CitationVerifier.normalizeId(it.value) }
        val dollars = dollarRegex.findAll(userPrompt).map { CitationVerifier.normalizeDollarToken(it.value) }
        return (ids + dollars).toSet()
    }
}

object CitationVerifier {
    private val bracketTagRegex = Regex("""\[(SBIR|USPTO|USASpending):([^\]]+)]""", RegexOption.IGNORE_CASE)
    private val barePiidRegex = Regex("""\b(?:FA|W9|N0|HQ|HD|SP|GS|NNX)\w{2,4}-?\d{2}-?[A-Z]-?\d{3,5}\b""", RegexOption.IGNORE_CASE)
    private val barePatentRegex = Regex("""\bUS\s?\d{1,2},?\d{3},?\d{3}\s?(?:[AB]\d)?\b""", RegexOption.IGNORE_CASE)
    private val dollarRegex = Regex("""\$\d+(?:,\d{3})*(?:\.\d+)?\s*[KMBkmb]?""")

    fun verify(markdown: String, registry: VerifiedCitationRegistry): CitationVerificationResult {
        val allowedSbir = registry.sbirIds.map(::normalizeId).toSet()
        val allowedUspto = registry.usptoNumbers.map(::normalizeUsptoNumber).toSet()
        val allowedUsaSpending = registry.usaSpendingAwardIds.map(::normalizeId).toSet()
        val allAllowedIds = allowedSbir + allowedUspto + allowedUsaSpending + registry.userInputExemptions
        val allowedDollarStrings = buildAllowedDollarStrings(registry.allowedDollarAmounts) + registry.userInputExemptions

        val offending = linkedSetOf<String>()
        var verifiedIds = 0
        var verifiedDollars = 0

        val bracketedSpans = mutableListOf<IntRange>()
        for (match in bracketTagRegex.findAll(markdown)) {
            bracketedSpans.add(match.range)
            val source = match.groupValues[1].uppercase(Locale.US)
            val rawId = match.groupValues[2].trim()
            val ok = when (source) {
                "SBIR" -> normalizeId(rawId) in allowedSbir || normalizeId(rawId) in registry.userInputExemptions
                "USPTO" -> normalizeUsptoNumber(rawId) in allowedUspto || normalizeId(rawId) in registry.userInputExemptions
                "USASPENDING" -> normalizeId(rawId) in allowedUsaSpending || normalizeId(rawId) in registry.userInputExemptions
                else -> false
            }
            if (ok) verifiedIds++ else offending.add(match.value)
        }

        val proseOutsideBrackets = maskRanges(markdown, bracketedSpans)

        for (match in barePiidRegex.findAll(proseOutsideBrackets)) {
            val norm = normalizeId(match.value)
            if (norm in allAllowedIds) verifiedIds++ else offending.add(match.value)
        }

        for (match in barePatentRegex.findAll(proseOutsideBrackets)) {
            val norm = normalizeUsptoNumber(match.value)
            if (norm in allowedUspto || normalizeId(match.value) in registry.userInputExemptions) {
                verifiedIds++
            } else {
                offending.add(match.value)
            }
        }

        for (match in dollarRegex.findAll(markdown)) {
            val raw = match.value.trim()
            val normToken = normalizeDollarToken(raw)
            val parsedUsd = parseDollarToken(raw)
            val exactMatch = normToken in allowedDollarStrings
            val toleranceMatch = parsedUsd != null && matchesAllowedAmount(parsedUsd, registry.allowedDollarAmounts)
            if (exactMatch || toleranceMatch) verifiedDollars++ else offending.add(raw)
        }

        return CitationVerificationResult(
            passed = offending.isEmpty(),
            verifiedIdentifierCount = verifiedIds,
            verifiedDollarCount = verifiedDollars,
            offendingTokens = offending.toList(),
        )
    }

    fun normalizeId(raw: String): String =
        raw.uppercase(Locale.US).replace(Regex("""[\s\-,]"""), "")

    fun normalizeUsptoNumber(raw: String): String {
        val stripped = normalizeId(raw)
            .removePrefix("US")
            .replace(Regex("""(?:A1|A2|B1|B2)$"""), "")
        return stripped
    }

    fun normalizeDollarToken(raw: String): String =
        raw.uppercase(Locale.US).replace(Regex("""[\s,]"""), "")

    private fun buildAllowedDollarStrings(amounts: Set<Double>): Set<String> {
        val allowed = mutableSetOf<String>()
        for (amt in amounts) {
            allowed.add(normalizeDollarToken(formatExact(amt)))
            if (amt >= 1_000_000_000.0) {
                val b = amt / 1_000_000_000.0
                allowed.add(normalizeDollarToken("$${trimTrailingZeros("%.1f".format(Locale.US, b))}B"))
                allowed.add(normalizeDollarToken("$${trimTrailingZeros("%.2f".format(Locale.US, b))}B"))
            }
            if (amt >= 1_000_000.0) {
                val m = amt / 1_000_000.0
                allowed.add(normalizeDollarToken("$${trimTrailingZeros("%.1f".format(Locale.US, m))}M"))
                allowed.add(normalizeDollarToken("$${trimTrailingZeros("%.2f".format(Locale.US, m))}M"))
            }
            if (amt >= 1_000.0) {
                val k = amt / 1_000.0
                allowed.add(normalizeDollarToken("$${trimTrailingZeros("%.1f".format(Locale.US, k))}K"))
                allowed.add(normalizeDollarToken("$${trimTrailingZeros("%.2f".format(Locale.US, k))}K"))
            }
        }
        return allowed
    }

    private fun parseDollarToken(raw: String): Double? {
        val clean = normalizeDollarToken(raw).removePrefix("$")
        val multiplier = when {
            clean.endsWith("B") -> 1_000_000_000.0
            clean.endsWith("M") -> 1_000_000.0
            clean.endsWith("K") -> 1_000.0
            else -> 1.0
        }
        val numStr = clean.trimEnd('K', 'M', 'B')
        val value = numStr.toDoubleOrNull() ?: return null
        return value * multiplier
    }

    private fun matchesAllowedAmount(parsedUsd: Double, allowedAmounts: Set<Double>): Boolean =
        allowedAmounts.any { allowed ->
            if (allowed == 0.0) parsedUsd == 0.0
            else abs(parsedUsd - allowed) / allowed <= 0.01
        }

    private fun formatExact(amount: Double): String =
        "$${"%.0f".format(Locale.US, amount)}"

    private fun trimTrailingZeros(s: String): String =
        if ('.' in s) s.trimEnd('0').trimEnd('.') else s

    private fun maskRanges(text: String, ranges: List<IntRange>): String {
        if (ranges.isEmpty()) return text
        val chars = text.toCharArray()
        for (range in ranges) {
            for (i in range) {
                if (i in chars.indices) chars[i] = ' '
            }
        }
        return String(chars)
    }
}
