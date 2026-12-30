package com.photosend.android.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PrivateNetworkGuardTest {

    @Test
    fun allowsPrivateLanLoopbackTailscaleAndMagicDnsHosts() {
        val allowed = listOf(
            // RFC 1918
            "10.0.0.0",
            "10.0.0.1",
            "10.255.255.255",
            "172.16.0.0",
            "172.16.0.1",
            "172.24.10.20",
            "172.31.255.255",
            "192.168.0.0",
            "192.168.1.20",
            "192.168.255.255",
            // Loopback
            "127.0.0.0",
            "127.0.0.1",
            "127.255.255.254",
            // Tailscale CGNAT 100.64.0.0/10
            "100.64.0.0",
            "100.64.0.10",
            "100.127.255.255",
            // Tailscale MagicDNS
            "receiver.ts.net",
            "receiver.example.ts.net",
            "STUDIO-01.EXAMPLE.TS.NET",
            "node.tailnet.ts.net.",
            "a1-b2.c3.ts.net",
        )

        for (host in allowed) {
            assertTrue("Expected host '$host' to be allowed", PrivateNetworkGuard.isAllowedPlaintextHost(host))
        }
    }

    @Test
    fun blocksPublicIpsInvalidRangesNonTailscaleDomainsAndIpv6() {
        val blocked = listOf(
            "",
            "   ",
            // Public / out-of-range IPv4
            "198.51.100.1",
            "203.0.113.10",
            "8.8.8.8",
            "9.255.255.255",
            "11.0.0.0",
            "172.15.255.255",
            "172.32.0.1",
            "192.167.255.255",
            "192.169.0.1",
            "100.63.255.255",
            "100.128.0.1",
            "169.254.1.1",
            "0.0.0.0",
            // Leading zeros (rejected by Go netip.ParseAddr)
            "010.0.0.1",
            "192.168.01.20",
            // IPv6
            "::1",
            "::ffff:192.168.1.20",
            "fd7a:115c:a1e0::1",
            "fe80::1%en0",
            // Domains
            "example.com",
            "ts.net",
            ".ts.net",
            "bad-ts.net",
            "node.ts.net.example.com",
            "-bad.ts.net",
            "bad-.ts.net",
            "bad..ts.net",
            "node.ts.net..",
            "bad_label.ts.net",
            // Overlong domain (> 253 chars)
            "${"a".repeat(60)}.${"b".repeat(60)}.${"c".repeat(60)}.${"d".repeat(60)}.${"e".repeat(10)}.ts.net",
            // Overlong label (> 63 chars)
            "${"a".repeat(64)}.ts.net",
            // Non-bare host syntax
            "http://192.168.1.20",
            "192.168.1.20:8080",
            "192.168.1.20/path",
            "user@receiver.example.ts.net",
            "192.168.1.20?x=1",
            "192.168.1.20#frag",
            "[192.168.1.20]",
        )

        for (host in blocked) {
            assertFalse("Expected host '$host' to be blocked", PrivateNetworkGuard.isAllowedPlaintextHost(host))
        }
    }

    @Test
    fun buildBaseUrlValidatesHostAndPort() {
        assertEquals("http://192.168.1.20:47831", PrivateNetworkGuard.buildBaseUrl("192.168.1.20", 47831))
        assertEquals("http://100.64.0.10:8080", PrivateNetworkGuard.buildBaseUrl("100.64.0.10", 8080))
        assertEquals(
            "http://node.tailnet.ts.net.:8787",
            PrivateNetworkGuard.buildBaseUrl("NODE.Tailnet.TS.NET.", 8787),
        )

        assertThrowsDisallowedHost { PrivateNetworkGuard.buildBaseUrl("198.51.100.1", 8080) }
        assertThrowsDisallowedHost { PrivateNetworkGuard.buildBaseUrl("example.com", 8080) }
        assertThrowsDisallowedHost { PrivateNetworkGuard.buildBaseUrl("192.168.1.20", 0) }
        assertThrowsDisallowedHost { PrivateNetworkGuard.buildBaseUrl("192.168.1.20", 65536) }
        assertThrowsDisallowedHost { PrivateNetworkGuard.buildBaseUrl("192.168.1.20", -1) }
    }

    @Test
    fun validateUrlEnforcesSchemePortAuthorityAndAllowlist() {
        val valid = listOf(
            "http://192.168.1.20:8787/api/v1/health",
            "http://10.0.0.5/api/v1/health",
            "http://127.0.0.1:1/api/v1/health",
            "http://100.64.0.10:65535/api/v1/health",
            "http://receiver.example.ts.net:8787/api/v1/health",
        )
        for (url in valid) {
            PrivateNetworkGuard.validateUrl(url)
        }

        val blocked = listOf(
            "",
            "192.168.1.20:8787/api/v1/health",
            "https://192.168.1.20:8787/api/v1/health",
            "https://receiver.example.ts.net/api/v1/health",
            "ftp://192.168.1.20/file",
            "http://198.51.100.1:8787/api/v1/health",
            "http://8.8.8.8/api/v1/health",
            "http://example.com/api/v1/health",
            "http://ts.net/api/v1/health",
            "http://[::1]:8787/api/v1/health",
            "http://[::ffff:192.168.1.20]:8787/api/v1/health",
            "http://192.168.1.20:0/api/v1/health",
            "http://192.168.1.20:65536/api/v1/health",
            "http://user:pass@192.168.1.20:8787/api/v1/health",
            "http://0177.0.0.1:8787/api/v1/health",
            "http://2130706433:8787/api/v1/health",
            "http://192.168.1.20:8787/api/v1/health\n",
        )
        for (url in blocked) {
            assertThrowsDisallowedHost("Expected URL '$url' to be blocked") {
                PrivateNetworkGuard.validateUrl(url)
            }
        }
        // Public update hosts must never be permitted on PrivateNetworkGuard.
        val updateHosts = listOf(
            "api.github.com",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )
        for (host in updateHosts) {
            assertFalse("Expected update host '$host' to be blocked", PrivateNetworkGuard.isAllowedPlaintextHost(host))
            assertThrowsDisallowedHost("Expected HTTPS update URL for '$host' to be blocked") {
                PrivateNetworkGuard.validateUrl("https://$host/repos/badships/photosend/releases/latest")
            }
            assertThrowsDisallowedHost("Expected HTTP update URL for '$host' to be blocked") {
                PrivateNetworkGuard.validateUrl("http://$host/repos/badships/photosend/releases/latest")
            }
        }
    }

    @Test
    fun okHttpInterceptorAllowsLoopbackAndBlocksDisallowedBeforeSending() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"status":"ok","version":"0.1","receiver_name":"Test"}"""))
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .addInterceptor(PrivateNetworkGuard.interceptor())
                .build()

            val allowedReq = Request.Builder()
                .url("http://127.0.0.1:${server.port}/api/v1/health")
                .build()
            client.newCall(allowedReq).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals(1, server.requestCount)

            val disallowedRequests = listOf(
                Request.Builder().url("http://198.51.100.1:8080/api/v1/health").build(),
                Request.Builder().url("http://example.com/api/v1/health").build(),
                Request.Builder().url("https://127.0.0.1:${server.port}/api/v1/health").build(),
                Request.Builder().url("http://[::1]:${server.port}/api/v1/health").build(),
            )
            for (req in disallowedRequests) {
                assertThrowsDisallowedHost("Expected interceptor to block ${req.url}") {
                    client.newCall(req).execute().close()
                }
            }
            // No extra request reached the server.
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    private fun assertThrowsDisallowedHost(
        message: String = "Expected DisallowedHostException",
        block: () -> Unit,
    ) {
        try {
            block()
            fail(message)
        } catch (_: DisallowedHostException) {
            // Expected.
        }
    }
}
