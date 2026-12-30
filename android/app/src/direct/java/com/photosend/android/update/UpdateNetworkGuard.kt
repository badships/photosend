package com.photosend.android.update

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

class DisallowedUpdateUrlException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Strict HTTPS allowlist dedicated solely to `direct`-channel GitHub Release updates.
 * Completely separate from `PrivateNetworkGuard`, which continues to reject all public hosts.
 */
object UpdateNetworkGuard {
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/badships/photosend/releases/latest"
    const val API_HOST = "api.github.com"
    const val API_PATH = "/repos/badships/photosend/releases/latest"
    const val GITHUB_HOST = "github.com"
    const val GITHUB_REPO_PATH_PREFIX = "/badships/photosend/"
    const val HTTPS_PORT = 443
    const val MAX_REDIRECTS = 5

    const val MAX_API_BYTES = 1L * 1024L * 1024L
    const val MAX_CHECKSUM_BYTES = 1L * 1024L * 1024L
    const val MAX_APK_BYTES = 256L * 1024L * 1024L

    val ALLOWED_DOWNLOAD_HOSTS: Set<String> = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    fun validateApiUrl(url: String): HttpUrl {
        val parsed = validateBaseHttpsUrl(url)
        if (!parsed.host.equals(API_HOST, ignoreCase = true)) {
            throw DisallowedUpdateUrlException("Update API host is not allowed.")
        }
        if (parsed.encodedQuery != null || parsed.encodedFragment != null) {
            throw DisallowedUpdateUrlException("Update API URL must not include query or fragment.")
        }
        val rawPath = extractRawPath(url)
        validatePathNoTraversal(rawPath, parsed.encodedPath)
        if (rawPath != API_PATH || parsed.encodedPath != API_PATH) {
            throw DisallowedUpdateUrlException("Update API path does not match the pinned endpoint.")
        }
        return parsed
    }

    fun validateDownloadUrl(url: String): HttpUrl {
        val parsed = validateBaseHttpsUrl(url)
        val lowerHost = parsed.host.lowercase()
        if (lowerHost !in ALLOWED_DOWNLOAD_HOSTS) {
            throw DisallowedUpdateUrlException("Update download host is not allowed.")
        }
        val rawPath = extractRawPath(url)
        validatePathNoTraversal(rawPath, parsed.encodedPath)
        if (lowerHost == GITHUB_HOST && !rawPath.startsWith(GITHUB_REPO_PATH_PREFIX)) {
            throw DisallowedUpdateUrlException("GitHub download path must stay under $GITHUB_REPO_PATH_PREFIX")
        }
        if (lowerHost == GITHUB_HOST && !parsed.encodedPath.startsWith(GITHUB_REPO_PATH_PREFIX)) {
            throw DisallowedUpdateUrlException("GitHub download path must stay under $GITHUB_REPO_PATH_PREFIX")
        }
        return parsed
    }

    fun resolveRedirectUrl(
        currentUrl: HttpUrl,
        locationHeader: String,
        targetValidator: (String) -> HttpUrl = ::validateDownloadUrl,
    ): HttpUrl {
        if (locationHeader.isBlank() || locationHeader.any { it.isWhitespace() || Character.isISOControl(it) }) {
            throw DisallowedUpdateUrlException("Redirect Location header is empty or invalid.")
        }
        val resolved = if (locationHeader.contains("://")) {
            locationHeader
        } else {
            val pathPart = locationHeader.substringBefore('?').substringBefore('#')
            validatePathNoTraversal(pathPart, pathPart)
            val target = currentUrl.resolve(locationHeader)
                ?: throw DisallowedUpdateUrlException("Redirect Location header could not be resolved.")
            target.toString()
        }
        return targetValidator(resolved)
    }

    private fun validateBaseHttpsUrl(url: String): HttpUrl {
        if (url.isEmpty() || url.any { it.isWhitespace() || Character.isISOControl(it) }) {
            throw DisallowedUpdateUrlException("Update URL must not be empty or contain whitespace/control chars.")
        }
        val schemeSep = url.indexOf("://")
        if (schemeSep <= 0) {
            throw DisallowedUpdateUrlException("Update URL must use an explicit https:// scheme.")
        }
        val rawScheme = url.substring(0, schemeSep)
        if (!rawScheme.equals("https", ignoreCase = true)) {
            throw DisallowedUpdateUrlException("Only https:// is allowed for updates.")
        }

        val afterScheme = url.substring(schemeSep + 3)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val rawAuthority = if (authorityEnd >= 0) afterScheme.substring(0, authorityEnd) else afterScheme
        if (rawAuthority.isEmpty()) {
            throw DisallowedUpdateUrlException("Update URL host must not be empty.")
        }
        if (rawAuthority.contains('@')) {
            throw DisallowedUpdateUrlException("URL userinfo is not allowed.")
        }
        if (rawAuthority.startsWith('[')) {
            throw DisallowedUpdateUrlException("IPv6 literal hosts are not allowed.")
        }
        if (rawAuthority.contains('\\')) {
            throw DisallowedUpdateUrlException("Backslashes are not allowed in URL authority.")
        }
        val rawHost = if (rawAuthority.contains(':')) {
            val portSep = rawAuthority.indexOf(':')
            if (rawAuthority.indexOf(':', portSep + 1) >= 0) {
                throw DisallowedUpdateUrlException("Invalid port syntax in URL authority.")
            }
            val rawPort = rawAuthority.substring(portSep + 1)
            val port = rawPort.toIntOrNull()
                ?: throw DisallowedUpdateUrlException("Invalid port in URL authority.")
            if (port != HTTPS_PORT) {
                throw DisallowedUpdateUrlException("Only port 443 is allowed for updates.")
            }
            rawAuthority.substring(0, portSep)
        } else {
            rawAuthority
        }
        if (rawHost.isEmpty() || rawHost.endsWith('.')) {
            throw DisallowedUpdateUrlException("Update URL host format is invalid.")
        }

        val parsed = url.toHttpUrlOrNull()
            ?: throw DisallowedUpdateUrlException("Malformed update URL.")
        if (parsed.scheme != "https") {
            throw DisallowedUpdateUrlException("Only https:// is allowed for updates.")
        }
        if (parsed.port != HTTPS_PORT) {
            throw DisallowedUpdateUrlException("Only port 443 is allowed for updates.")
        }
        if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) {
            throw DisallowedUpdateUrlException("URL userinfo is not allowed.")
        }
        if (!parsed.host.equals(rawHost, ignoreCase = true)) {
            throw DisallowedUpdateUrlException("Update URL host canonicalization mismatch.")
        }
        return parsed
    }

    private fun extractRawPath(url: String): String {
        val schemeSep = url.indexOf("://")
        val afterScheme = url.substring(schemeSep + 3)
        val pathStart = afterScheme.indexOf('/')
        if (pathStart < 0) return "/"
        val pathAndTail = afterScheme.substring(pathStart)
        val tailStart = pathAndTail.indexOfAny(charArrayOf('?', '#'))
        return if (tailStart >= 0) pathAndTail.substring(0, tailStart) else pathAndTail
    }

    private fun validatePathNoTraversal(rawPath: String, encodedPath: String) {
        val lowerRaw = rawPath.lowercase()
        val lowerEncoded = encodedPath.lowercase()
        val forbidden = listOf("\\", "%5c", "%2e", "%2f", "%00")
        for (token in forbidden) {
            if (lowerRaw.contains(token) || lowerEncoded.contains(token)) {
                throw DisallowedUpdateUrlException("Update URL path contains forbidden escape sequence.")
            }
        }
        for (path in listOf(rawPath, encodedPath)) {
            if (path.contains("//")) {
                throw DisallowedUpdateUrlException("Update URL path must not contain empty segments.")
            }
            val segments = path.split('/')
            for (segment in segments) {
                if (segment == "." || segment == "..") {
                    throw DisallowedUpdateUrlException("Update URL path must not contain traversal segments.")
                }
            }
        }
    }
}
