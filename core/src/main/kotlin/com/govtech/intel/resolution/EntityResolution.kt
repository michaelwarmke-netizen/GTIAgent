/**
 * Deterministic company-name normalization, DUNS identifier validation, and
 * canonical vendor-key construction for joining records across datasets.
 */
package com.govtech.intel.resolution

data class NormalizedCompanyName(
    val legalName: String,
    val dbaAlias: String?,
)

object CompanyNameNormalizer {
    private val dbaSplitRegex = Regex("""(?i)\b(?:d/?b/?a|doing\s+business\s+as)\b""")
    private val dottedSuffixRegex = Regex("""(?i)\b([a-z])\.([a-z])\.([a-z])\.?([a-z])?\.?""")
    private val punctuationRegex = Regex("""[^a-z0-9\s]""")
    private val whitespaceRegex = Regex("""\s+""")

    private val legalSuffixes = setOf(
        "inc",
        "incorporated",
        "llc",
        "corp",
        "corporation",
        "ltd",
        "limited",
        "co",
        "company",
        "lp",
        "llp",
        "pllc",
        "pc",
        "gmbh",
    )

    fun normalize(raw: String): NormalizedCompanyName {
        val parts = raw.split(dbaSplitRegex, limit = 2)
        val legal = normalizeSingle(parts[0])
        val dba = parts.getOrNull(1)?.let(::normalizeSingle)?.takeIf { it.isNotEmpty() && it != legal }
        return NormalizedCompanyName(legalName = legal, dbaAlias = dba)
    }

    fun normalizeSingle(raw: String): String {
        val collapsedAcronyms = dottedSuffixRegex.replace(raw.lowercase()) { match ->
            match.value.replace(".", "")
        }
        val tokens = punctuationRegex.replace(collapsedAcronyms, " ")
            .trim()
            .split(whitespaceRegex)
            .filter { it.isNotEmpty() }
            .toMutableList()

        while (tokens.size > 1 && tokens.last() in legalSuffixes) {
            tokens.removeLast()
        }
        return tokens.joinToString(" ")
    }
}

object DunsValidator {
    private val sentinelValues = setOf("123456789") +
        ('0'..'9').map { digit -> digit.toString().repeat(9) }

    fun clean(raw: String?, overloadedDuns: Set<String> = emptySet()): String? {
        if (raw.isNullOrBlank()) return null
        val digits = raw.trim().trim('\'', '"').replace("-", "").replace(" ", "")
        if (digits.length != 9 || !digits.all { it in '0'..'9' }) return null
        if (digits in sentinelValues) return null
        if (digits in overloadedDuns) return null
        return digits
    }

    fun findOverloadedDuns(
        dunsToNormalizedCompanies: Map<String, Set<String>>,
        maxDistinctCompanies: Int = 3,
    ): Set<String> =
        dunsToNormalizedCompanies
            .filterValues { it.size > maxDistinctCompanies }
            .keys
}

object VendorKeyBuilder {
    fun build(dunsClean: String?, normalizedLegalName: String): String {
        if (!dunsClean.isNullOrBlank()) return "duns:$dunsClean"
        return "name:$normalizedLegalName"
    }
}
