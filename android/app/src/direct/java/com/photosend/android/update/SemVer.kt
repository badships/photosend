package com.photosend.android.update

/**
 * Strict SemVer 2.0.0 version representation supporting an optional leading `v`/`V`,
 * dot-separated prerelease identifiers, and build metadata (ignored during comparison).
 */
data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String> = emptyList(),
    val buildMetadata: String? = null,
) : Comparable<SemVer> {

    val canonical: String
        get() = buildString {
            append(major).append('.').append(minor).append('.').append(patch)
            if (prerelease.isNotEmpty()) {
                append('-').append(prerelease.joinToString("."))
            }
        }

    override fun compareTo(other: SemVer): Int {
        major.compareTo(other.major).let { if (it != 0) return it }
        minor.compareTo(other.minor).let { if (it != 0) return it }
        patch.compareTo(other.patch).let { if (it != 0) return it }

        val a = prerelease
        val b = other.prerelease
        if (a.isEmpty() && b.isEmpty()) return 0
        if (a.isEmpty()) return 1
        if (b.isEmpty()) return -1

        val minSize = minOf(a.size, b.size)
        for (i in 0 until minSize) {
            val idA = a[i]
            val idB = b[i]
            if (idA == idB) continue
            val numA = idA.all { it in '0'..'9' }
            val numB = idB.all { it in '0'..'9' }
            return when {
                numA && numB -> {
                    val lenCmp = idA.length.compareTo(idB.length)
                    if (lenCmp != 0) lenCmp else idA.compareTo(idB)
                }
                numA -> -1
                numB -> 1
                else -> idA.compareTo(idB)
            }
        }
        return a.size.compareTo(b.size)
    }

    companion object {
        private val IDENT_REGEX = Regex("^[0-9A-Za-z-]+$")

        fun parseOrNull(raw: String): SemVer? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val withoutPrefix = if (trimmed.startsWith('v') || trimmed.startsWith('V')) {
                trimmed.substring(1)
            } else {
                trimmed
            }
            if (withoutPrefix.isEmpty()) return null

            val plusIndex = withoutPrefix.indexOf('+')
            val build = if (plusIndex >= 0) {
                val meta = withoutPrefix.substring(plusIndex + 1)
                if (meta.isEmpty()) return null
                val metaParts = meta.split('.')
                if (metaParts.any { it.isEmpty() || !IDENT_REGEX.matches(it) }) return null
                meta
            } else {
                null
            }
            val beforeBuild = if (plusIndex >= 0) withoutPrefix.substring(0, plusIndex) else withoutPrefix

            val dashIndex = beforeBuild.indexOf('-')
            val prerelease = if (dashIndex >= 0) {
                val pre = beforeBuild.substring(dashIndex + 1)
                if (pre.isEmpty()) return null
                val parts = pre.split('.')
                for (part in parts) {
                    if (part.isEmpty() || !IDENT_REGEX.matches(part)) return null
                    if (part.length > 1 && part[0] == '0' && part.all { it in '0'..'9' }) return null
                }
                parts
            } else {
                emptyList()
            }
            val core = if (dashIndex >= 0) beforeBuild.substring(0, dashIndex) else beforeBuild

            val coreParts = core.split('.')
            if (coreParts.size != 3) return null
            val major = parseCoreNumber(coreParts[0]) ?: return null
            val minor = parseCoreNumber(coreParts[1]) ?: return null
            val patch = parseCoreNumber(coreParts[2]) ?: return null

            return SemVer(
                major = major,
                minor = minor,
                patch = patch,
                prerelease = prerelease,
                buildMetadata = build,
            )
        }

        private fun parseCoreNumber(segment: String): Int? {
            if (segment.isEmpty() || segment.any { it !in '0'..'9' }) return null
            if (segment.length > 1 && segment[0] == '0') return null
            return segment.toIntOrNull()?.takeIf { it >= 0 }
        }
    }
}
