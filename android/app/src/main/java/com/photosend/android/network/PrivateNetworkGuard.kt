package com.photosend.android.network

import com.photosend.android.protocol.ProtocolConstants
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import java.io.IOException

/**
 * Raised before any network I/O when a target scheme, host, or port violates
 * the PhotoSend v0.1 cleartext HTTP allowlist.
 */
class DisallowedHostException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Strict client-side cleartext HTTP allowlist aligned with
 * `server/internal/protocol/validate.go` (`ValidateAllowedPlaintextHost`).
 *
 * Allowed hosts only:
 * - RFC 1918 IPv4: `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`
 * - Loopback IPv4: `127.0.0.0/8`
 * - Tailscale CGNAT IPv4: `100.64.0.0/10`
 * - Tailscale MagicDNS domain: `<label>[.<label>...].ts.net` (case-insensitive, optional trailing `.`)
 *
 * Zero DNS lookups are performed during validation.
 */
object PrivateNetworkGuard {
    private val FORBIDDEN_HOST_CHARS = charArrayOf(' ', '\t', '\r', '\n', '/', ':', '@', '?', '#', '[', ']')

    fun isAllowedPlaintextHost(host: String): Boolean {
        return try {
            validateAllowedPlaintextHost(host)
            true
        } catch (_: DisallowedHostException) {
            false
        }
    }

    fun validateAllowedPlaintextHost(host: String) {
        if (host.isEmpty()) {
            throw DisallowedHostException("host must not be empty")
        }
        if (host.any { it in FORBIDDEN_HOST_CHARS }) {
            throw DisallowedHostException("host '$host' must be a bare IPv4 address or hostname")
        }

        val ipv4 = parseStrictIpv4OrNull(host)
        if (ipv4 != null) {
            if (isAllowedIpv4(ipv4)) {
                return
            }
            throw DisallowedHostException("ip '$host' is outside private LAN and Tailscale ranges")
        }

        if (isAllowedTailscaleDomain(host)) {
            return
        }

        throw DisallowedHostException("host '$host' is not allowed for plaintext HTTP")
    }

    fun buildBaseUrl(host: String, port: Int): String {
        validateAllowedPlaintextHost(host)
        if (port !in ProtocolConstants.MIN_PORT..ProtocolConstants.MAX_PORT) {
            throw DisallowedHostException(
                "port must be between ${ProtocolConstants.MIN_PORT} and ${ProtocolConstants.MAX_PORT}, got $port",
            )
        }
        val normalizedHost = if (parseStrictIpv4OrNull(host) != null) host else host.lowercase()
        return "http://$normalizedHost:$port"
    }

    fun validateUrl(url: String): HttpUrl {
        if (url.isEmpty() || url.any { it.isWhitespace() || Character.isISOControl(it) }) {
            throw DisallowedHostException("URL must not be empty or contain whitespace/control characters")
        }

        val schemeSep = url.indexOf("://")
        if (schemeSep <= 0) {
            throw DisallowedHostException("URL must include an explicit http:// scheme")
        }
        val rawScheme = url.substring(0, schemeSep)
        if (!rawScheme.equals("http", ignoreCase = true)) {
            throw DisallowedHostException("Only plaintext http scheme is allowed, got '$rawScheme'")
        }

        // Validate the raw authority host before OkHttp canonicalizes decimal/octal IPv4 forms.
        val afterScheme = url.substring(schemeSep + 3)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val rawAuthority = if (authorityEnd >= 0) afterScheme.substring(0, authorityEnd) else afterScheme
        if (rawAuthority.contains('@')) {
            throw DisallowedHostException("URL userinfo is not allowed")
        }
        if (rawAuthority.startsWith('[')) {
            throw DisallowedHostException("IPv6 hosts are not allowed for plaintext HTTP")
        }
        val rawHost = if (rawAuthority.contains(':')) {
            val portSep = rawAuthority.indexOf(':')
            if (rawAuthority.indexOf(':', portSep + 1) >= 0) {
                throw DisallowedHostException("Invalid authority '$rawAuthority'")
            }
            val rawPort = rawAuthority.substring(portSep + 1)
            val portVal = rawPort.toIntOrNull()
                ?: throw DisallowedHostException("Invalid port in URL authority")
            if (portVal !in ProtocolConstants.MIN_PORT..ProtocolConstants.MAX_PORT) {
                throw DisallowedHostException("Port must be between ${ProtocolConstants.MIN_PORT} and ${ProtocolConstants.MAX_PORT}")
            }
            rawAuthority.substring(0, portSep)
        } else {
            rawAuthority
        }
        validateAllowedPlaintextHost(rawHost)

        val parsed = url.toHttpUrlOrNull()
            ?: throw DisallowedHostException("Invalid URL syntax")
        return validateHttpUrl(parsed)
    }

    fun validateHttpUrl(url: HttpUrl): HttpUrl {
        if (url.scheme != "http") {
            throw DisallowedHostException("Only plaintext http scheme is allowed, got '${url.scheme}'")
        }
        if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) {
            throw DisallowedHostException("URL userinfo is not allowed")
        }
        if (url.port !in ProtocolConstants.MIN_PORT..ProtocolConstants.MAX_PORT) {
            throw DisallowedHostException(
                "Port must be between ${ProtocolConstants.MIN_PORT} and ${ProtocolConstants.MAX_PORT}, got ${url.port}",
            )
        }
        validateAllowedPlaintextHost(url.host)
        return url
    }

    /**
     * OkHttp interceptor that rejects any disallowed scheme, host, or port before a socket is opened.
     */
    fun interceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        validateHttpUrl(request.url)
        chain.proceed(request)
    }

    private fun parseStrictIpv4OrNull(host: String): UInt? {
        val parts = host.split('.')
        if (parts.size != 4) return null

        var value = 0u
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            var octet = 0
            for (c in part) {
                if (c !in '0'..'9') return null
                octet = octet * 10 + (c - '0')
            }
            if (octet > 255) return null
            value = (value shl 8) or octet.toUInt()
        }
        return value
    }

    private fun isAllowedIpv4(ip: UInt): Boolean {
        return ((ip and 0xFF000000u) == 0x0A000000u) || // 10.0.0.0/8
            ((ip and 0xFFF00000u) == 0xAC100000u) || // 172.16.0.0/12
            ((ip and 0xFFFF0000u) == 0xC0A80000u) || // 192.168.0.0/16
            ((ip and 0xFF000000u) == 0x7F000000u) || // 127.0.0.0/8
            ((ip and 0xFFC00000u) == 0x64400000u)    // 100.64.0.0/10
    }

    private fun isAllowedTailscaleDomain(host: String): Boolean {
        val lower = host.lowercase()
        val normalized = if (lower.endsWith('.')) lower.dropLast(1) else lower
        if (normalized.isEmpty() || normalized.length > 253) return false
        if (!normalized.endsWith(".ts.net")) return false

        val labels = normalized.split('.')
        // Require at least "<node>.ts.net".
        if (labels.size < 3) return false

        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return false
            if (label.first() == '-' || label.last() == '-') return false
            for (c in label) {
                val valid = (c in 'a'..'z') || (c in '0'..'9') || c == '-'
                if (!valid) return false
            }
        }
        return true
    }
}
