/**
 * Secret and personal-information redaction utilities used to keep credentials
 * out of structured tool errors and stdout audit logs.
 */
package com.govtech.intel.security

/**
 * Strips credentials, authorization headers, and sensitive personal patterns
 * from structured tool errors and stdout audit logs.
 */
object SecretRedactor {
    private const val REDACTED = "[REDACTED]"
    const val MAX_SUMMARY_CHARS = 200

    private val secretPatterns = listOf(
        Regex("""(?i)(authorization\s*[:=]\s*bearer\s+)[^\s"',;]+"""),
        Regex("""(?i)(bearer\s+)[A-Za-z0-9._~+/=-]{8,}"""),
        Regex("""(?i)(x-api-key\s*[:=]\s*)[^\s"',;]+"""),
        Regex("""(?i)((?:gemini|uspto|gti_mcp|api)[_-]?(?:api[_-]?)?(?:key|token|secret)\s*[:=]\s*["']?)[^\s"',;]+"""),
        Regex("""\bAIza[0-9A-Za-z_-]{20,}\b"""),
    )

    private val piiPatterns = listOf(
        Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b"""),
        Regex("""\b\d{3}-\d{2}-\d{4}\b"""),
    )

    fun redact(text: String, knownSecrets: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text

        var scrubbed = text
        for (secret in knownSecrets) {
            if (secret.length >= 6) {
                scrubbed = scrubbed.replace(secret, REDACTED)
            }
        }
        for (pattern in secretPatterns) {
            scrubbed = pattern.replace(scrubbed) { match ->
                if (match.groups.size > 1 && match.groups[1] != null) {
                    "${match.groups[1]!!.value}$REDACTED"
                } else {
                    REDACTED
                }
            }
        }
        for (pattern in piiPatterns) {
            scrubbed = pattern.replace(scrubbed, REDACTED)
        }
        return scrubbed
    }

    fun sanitizeSummary(
        text: String,
        knownSecrets: Collection<String> = emptyList(),
        maxChars: Int = MAX_SUMMARY_CHARS,
    ): String {
        val collapsed = redact(text, knownSecrets)
            .replace(Regex("""\s+"""), " ")
            .trim()
        return collapsed.take(maxChars)
    }

    /** Returns the lowercase SHA-256 hex digest of [text]; delegates to [Hashing.sha256Hex]. */
    fun sha256Hex(text: String): String = Hashing.sha256Hex(text)
}
