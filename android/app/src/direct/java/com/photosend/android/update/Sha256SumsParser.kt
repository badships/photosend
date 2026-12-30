package com.photosend.android.update

import java.security.MessageDigest

class UpdateIntegrityException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Strict parser for `SHA256SUMS*.txt` and single-file `<apk>.sha256` checksum files.
 */
object Sha256SumsParser {
    private const val SHA256_HEX_LENGTH = 64
    private val LINE_REGEX = Regex("^([0-9a-fA-F]{64})[ \\t]+(\\*?)(.+)$")
    private val BARE_HEX_REGEX = Regex("^([0-9a-fA-F]{64})$")

    fun parseExpectedSha256(
        content: String,
        targetFilename: String,
        allowBareDigest: Boolean,
    ): String {
        val target = normalizeFilename(targetFilename)
            ?: throw UpdateIntegrityException("Invalid target filename for checksum lookup.")

        val nonEmptyLines = content
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        if (nonEmptyLines.isEmpty()) {
            throw UpdateIntegrityException("Checksum file is empty.")
        }

        if (allowBareDigest && nonEmptyLines.size == 1) {
            val bareMatch = BARE_HEX_REGEX.matchEntire(nonEmptyLines.first())
            if (bareMatch != null) {
                return bareMatch.groupValues[1].lowercase()
            }
        }

        val entries = LinkedHashMap<String, String>()
        for (line in nonEmptyLines) {
            val match = LINE_REGEX.matchEntire(line)
                ?: throw UpdateIntegrityException("Malformed line in checksum file.")
            val hash = match.groupValues[1].lowercase()
            val rawName = match.groupValues[3].trim()
            val normalizedName = normalizeFilename(rawName)
                ?: throw UpdateIntegrityException("Invalid filename entry in checksum file.")

            val existing = entries[normalizedName]
            if (existing != null && existing != hash) {
                throw UpdateIntegrityException("Conflicting duplicate checksum entries for '$normalizedName'.")
            }
            entries[normalizedName] = hash
        }

        return entries[target]
            ?: throw UpdateIntegrityException("Missing checksum entry for '$target'.")
    }

    fun isValidSha256Hex(value: String): Boolean {
        return value.length == SHA256_HEX_LENGTH &&
            value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    fun constantTimeEquals(expectedHex: String, actualHex: String): Boolean {
        if (!isValidSha256Hex(expectedHex) || !isValidSha256Hex(actualHex)) return false
        return MessageDigest.isEqual(
            expectedHex.lowercase().toByteArray(Charsets.US_ASCII),
            actualHex.lowercase().toByteArray(Charsets.US_ASCII),
        )
    }

    private fun normalizeFilename(raw: String): String? {
        val stripped = if (raw.startsWith("./")) raw.substring(2) else raw
        if (stripped.isEmpty()) return null
        if (stripped.contains('/') || stripped.contains('\\') || stripped == "." || stripped == "..") {
            return null
        }
        return stripped
    }
}
