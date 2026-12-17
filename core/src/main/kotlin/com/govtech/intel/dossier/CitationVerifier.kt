/**
 * Guardrail scanner that verifies every bracketed citation, bare contract/patent
 * identifier, and dollar figure in generated Markdown against an allow-list.
 */
package com.govtech.intel.dossier

import com.govtech.intel.model.VerifiedCitationRegistry
import java.util.Locale
import kotlin.math.abs

/** Outcome of scanning a prose block against a [VerifiedCitationRegistry]. */
data class CitationVerificationResult(
    val passed: Boolean,
    val verifiedIdentifierCount: Int,
    val verifiedDollarCount: Int,
    val offendingTokens: List<String>,
)

/**
 * Checks generated narrative text to prevent fabricated contract numbers, patent IDs, or dollar figures.
 */
object CitationVerifier {
    private val bracketTagRegex = Regex("""\[(SBIR|USPTO|USASpending|DOC):([^\]]+)]""", RegexOption.IGNORE_CASE)
    internal val barePiidRegex = Regex("""\b(?:FA|W9|N0|HQ|HD|SP|GS|NNX)\w{2,4}-?\d{2}-?[A-Z]-?\d{3,5}\b""", RegexOption.IGNORE_CASE)
    internal val barePatentRegex = Regex("""\bUS\s?\d{1,2},?\d{3},?\d{3}\s?(?:[AB]\d)?\b""", RegexOption.IGNORE_CASE)
    internal val dollarRegex = Regex("""\$\d+(?:,\d{3})*(?:\.\d+)?\s*[KMBkmb]?""")

    /** Scans [markdown] and reports any identifiers or dollar amounts absent from [registry]. */
    fun verify(markdown: String, registry: VerifiedCitationRegistry): CitationVerificationResult {
        val allowedSbir = registry.sbirIds.map(::normalizeId).toSet()
        val allowedUspto = registry.usptoNumbers.map(::normalizeUsptoNumber).toSet()
        val allowedUsaSpending = registry.usaSpendingAwardIds.map(::normalizeId).toSet()
        val allowedDocs = registry.documentIds.map(::normalizeId).toSet()
        val allowedDocExtracted = registry.documentExtractedIds.map(::normalizeId).toSet()
        val allowedDocPatents = registry.documentExtractedIds.map(::normalizeUsptoNumber).toSet()
        val allAllowedIds = allowedSbir + allowedUspto + allowedUsaSpending + allowedDocExtracted + registry.userInputExemptions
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
                "DOC" -> normalizeId(rawId) in allowedDocs || normalizeId(rawId) in registry.userInputExemptions
                else -> false
            }
            if (ok) verifiedIds++ else offending.add(match.value)
        }

        val proseOutsideBrackets = maskRanges(markdown, bracketedSpans)
        for (match in barePiidRegex.findAll(proseOutsideBrackets)) {
            if (normalizeId(match.value) in allAllowedIds) verifiedIds++ else offending.add(match.value)
        }
        for (match in barePatentRegex.findAll(proseOutsideBrackets)) {
            val normPatent = normalizeUsptoNumber(match.value)
            val ok = normPatent in allowedUspto || normPatent in allowedDocPatents || normalizeId(match.value) in registry.userInputExemptions
            if (ok) verifiedIds++ else offending.add(match.value)
        }
        for (match in dollarRegex.findAll(markdown)) {
            val raw = match.value.trim()
            val parsedUsd = parseDollarToken(raw)
            val ok = normalizeDollarToken(raw) in allowedDollarStrings ||
                (parsedUsd != null && matchesAllowedAmount(parsedUsd, registry.allowedDollarAmounts))
            if (ok) verifiedDollars++ else offending.add(raw)
        }

        return CitationVerificationResult(offending.isEmpty(), verifiedIds, verifiedDollars, offending.toList())
    }

    /** Uppercases [raw] and strips whitespace, hyphens, and commas for identifier matching. */
    fun normalizeId(raw: String): String =
        raw.uppercase(Locale.US).replace(Regex("""[\s\-,]"""), "")

    /** Normalizes a patent identifier by stripping the optional `US` prefix and kind code suffix. */
    fun normalizeUsptoNumber(raw: String): String =
        normalizeId(raw).removePrefix("US").replace(Regex("""(?:A1|A2|B1|B2)$"""), "")

    /** Uppercases a dollar token [raw] and strips whitespace and commas. */
    fun normalizeDollarToken(raw: String): String =
        raw.uppercase(Locale.US).replace(Regex("""[\s,]"""), "")

    private fun buildAllowedDollarStrings(amounts: Set<Double>): Set<String> {
        val allowed = mutableSetOf<String>()
        for (amt in amounts) {
            allowed.add(normalizeDollarToken("$${"%.0f".format(Locale.US, amt)}"))
            addScaledVariants(allowed, amt, 1_000_000_000.0, "B")
            addScaledVariants(allowed, amt, 1_000_000.0, "M")
            addScaledVariants(allowed, amt, 1_000.0, "K")
        }
        return allowed
    }

    private fun addScaledVariants(target: MutableSet<String>, amt: Double, divisor: Double, suffix: String) {
        if (amt < divisor) return
        val scaled = amt / divisor
        target.add(normalizeDollarToken("$${trimTrailingZeros("%.1f".format(Locale.US, scaled))}$suffix"))
        target.add(normalizeDollarToken("$${trimTrailingZeros("%.2f".format(Locale.US, scaled))}$suffix"))
    }

    internal fun parseDollarToken(raw: String): Double? {
        val clean = normalizeDollarToken(raw).removePrefix("$")
        val multiplier = when {
            clean.endsWith("B") -> 1_000_000_000.0
            clean.endsWith("M") -> 1_000_000.0
            clean.endsWith("K") -> 1_000.0
            else -> 1.0
        }
        return clean.trimEnd('K', 'M', 'B').toDoubleOrNull()?.times(multiplier)
    }

    private fun matchesAllowedAmount(parsedUsd: Double, allowedAmounts: Set<Double>): Boolean =
        allowedAmounts.any { allowed ->
            if (allowed == 0.0) parsedUsd == 0.0 else abs(parsedUsd - allowed) / allowed <= 0.01
        }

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
