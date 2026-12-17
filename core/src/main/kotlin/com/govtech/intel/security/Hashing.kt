/**
 * Shared SHA-256 hashing helpers used for cache keys, content-change tracking,
 * and audit-log fingerprints.
 */
package com.govtech.intel.security

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Computes deterministic lowercase hexadecimal SHA-256 digests for strings and files.
 */
object Hashing {
    private const val BUFFER_SIZE = 8_192

    /** Returns the lowercase SHA-256 hex digest of a UTF-8 [text] string. */
    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.toHex()
    }

    /** Streams a file at [path] and returns its lowercase SHA-256 hex digest. */
    fun sha256File(path: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
