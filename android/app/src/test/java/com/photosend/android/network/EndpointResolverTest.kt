package com.photosend.android.network

import com.photosend.android.model.Target
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

class EndpointResolverTest {

    private val transport = HttpReceiverTransport()
    private val resolver = DefaultEndpointResolver(transport)

    @Test
    fun usesLanDirectlyWhenHealthy() = runTest {
        val lan = MockWebServer()
        val tailscale = MockWebServer()
        lan.enqueue(healthOk("LAN Mac"))
        tailscale.enqueue(healthOk("TS Mac"))
        lan.start()
        tailscale.start()
        try {
            val target = Target(
                id = "t1",
                name = "Test",
                lanHost = "127.0.0.1",
                tailscaleHost = "100.64.0.10",
                port = lan.port,
                deviceId = "d1",
            )
            // Use separate ports by testing single server? No, Target shares one port across hosts.
            // Allocate two listeners: verify LAN succeeds without touching Tailscale.
            val lanOnly = target.copy(tailscaleHost = null)
            val resolved = resolver.resolveReachableBaseUrl(lanOnly)
            assertEquals("http://127.0.0.1:${lan.port}", resolved)
            assertEquals(1, lan.requestCount)
            assertEquals(0, tailscale.requestCount)
        } finally {
            lan.shutdown()
            tailscale.shutdown()
        }
    }

    @Test
    fun usesLanOnSamePortWithoutFallingBackToTailscale() = runTest {
        val lan = MockWebServer()
        lan.enqueue(healthOk("LAN Mac"))
        lan.start()
        try {
            val target = Target(
                id = "t1",
                name = "Test",
                lanHost = "127.0.0.1",
                // Different loopback host on the same port isn't needed if we prove request hit LAN once.
                tailscaleHost = "127.0.0.2",
                port = lan.port,
                deviceId = "d1",
            )
            val resolved = resolver.resolveReachableBaseUrl(target)
            assertEquals("http://127.0.0.1:${lan.port}", resolved)
            assertEquals(1, lan.requestCount)
            val req = lan.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("/api/v1/health", req?.path)
            assertEquals("GET", req?.method)
        } finally {
            lan.shutdown()
        }
    }

    @Test
    fun fallsBackToTailscaleWhenLanExceedsTwoSecondTimeout() = runTest {
        val slowLan = MockWebServer()
        val fastTailscale = MockWebServer()
        slowLan.enqueue(
            MockResponse()
                .setBodyDelay(3_200, TimeUnit.MILLISECONDS)
                .setBody("""{"status":"ok","version":"0.1","receiver_name":"Slow LAN"}"""),
        )
        fastTailscale.enqueue(healthOk("Fast Tailscale"))
        slowLan.start()
        fastTailscale.start()
        try {
            val recordedCalls = mutableListOf<Pair<String, Long>>()
            val routingTransport = object : com.photosend.android.protocol.ReceiverTransport by transport {
                override suspend fun health(
                    baseUrl: String,
                    timeoutMs: Long,
                ): com.photosend.android.protocol.HealthResponse {
                    recordedCalls.add(baseUrl to timeoutMs)
                    return if (baseUrl.startsWith("http://100.64.0.10:")) {
                        transport.health("http://127.0.0.1:${fastTailscale.port}", timeoutMs)
                    } else {
                        transport.health(baseUrl, timeoutMs)
                    }
                }
            }
            val customResolver = DefaultEndpointResolver(routingTransport)
            val target = Target(
                id = "t-timeout",
                name = "Timeout Receiver",
                lanHost = "127.0.0.1",
                tailscaleHost = "100.64.0.10",
                port = slowLan.port,
                deviceId = "d1",
            )
            val startMs = System.currentTimeMillis()
            val resolved = customResolver.resolveReachableBaseUrl(target)
            val elapsedMs = System.currentTimeMillis() - startMs

            assertEquals("http://100.64.0.10:${slowLan.port}", resolved)
            assertEquals(2, recordedCalls.size)
            assertEquals("http://127.0.0.1:${slowLan.port}" to 2_000L, recordedCalls[0])
            assertEquals("http://100.64.0.10:${slowLan.port}", recordedCalls[1].first)
            assertEquals(1, slowLan.requestCount)
            assertEquals(1, fastTailscale.requestCount)
            assertTrue("Expected LAN timeout fallback around ~2s, elapsed=${elapsedMs}ms", elapsedMs in 1_800L..3_100L)
        } finally {
            slowLan.shutdown()
            fastTailscale.shutdown()
        }
    }

    @Test
    fun fallsBackToTailscaleWhenLanConnectionIsRefused() = runTest {
        // Bind a fake transport that refuses LAN connection and serves Tailscale on the same port.
        val server = MockWebServer()
        server.enqueue(healthOk("Tailscale"))
        server.start()
        try {
            val refusedTransport = object : com.photosend.android.protocol.ReceiverTransport by transport {
                override suspend fun health(
                    baseUrl: String,
                    timeoutMs: Long,
                ): com.photosend.android.protocol.HealthResponse {
                    if (baseUrl.startsWith("http://192.168.1.20:")) {
                        throw IOException("Connection refused")
                    }
                    return transport.health(baseUrl, timeoutMs)
                }
            }
            val customResolver = DefaultEndpointResolver(refusedTransport)
            val target = Target(
                id = "t-refused",
                name = "Refused Receiver",
                lanHost = "192.168.1.20",
                tailscaleHost = "127.0.0.1",
                port = server.port,
                deviceId = "d1",
            )
            val resolved = customResolver.resolveReachableBaseUrl(target)
            assertEquals("http://127.0.0.1:${server.port}", resolved)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun throwsIOExceptionWhenLanFailsAgainstClosedPortWithoutTailscale() = runTest {
        val unusedPort = ServerSocket(0).use { it.localPort }
        val target = Target(
            id = "t-no-ts",
            name = "LAN Only",
            lanHost = "127.0.0.1",
            tailscaleHost = null,
            port = unusedPort,
            deviceId = "d1",
        )
        try {
            resolver.resolveReachableBaseUrl(target)
            fail("Expected IOException for closed LAN port without Tailscale fallback")
        } catch (_: IOException) {
            // Expected.
        }
    }

    @Test
    fun neverSwallowsDisallowedHostException() = runTest {
        val badLanTarget = Target(
            id = "t-bad-lan",
            name = "Bad LAN",
            lanHost = "198.51.100.1",
            tailscaleHost = "100.64.0.10",
            port = 8787,
            deviceId = "d1",
        )
        try {
            resolver.resolveReachableBaseUrl(badLanTarget)
            fail("Expected DisallowedHostException for public LAN IP")
        } catch (_: DisallowedHostException) {
            // Expected.
        }

        val badTailscaleTransport = object : com.photosend.android.protocol.ReceiverTransport by transport {
            override suspend fun health(
                baseUrl: String,
                timeoutMs: Long,
            ): com.photosend.android.protocol.HealthResponse {
                throw IOException("LAN unreachable")
            }
        }
        val badTsResolver = DefaultEndpointResolver(badTailscaleTransport)
        val badTsTarget = Target(
            id = "t-bad-ts",
            name = "Bad TS",
            lanHost = "192.168.1.20",
            tailscaleHost = "example.com",
            port = 8787,
            deviceId = "d1",
        )
        try {
            badTsResolver.resolveReachableBaseUrl(badTsTarget)
            fail("Expected DisallowedHostException for public Tailscale host")
        } catch (_: DisallowedHostException) {
            // Expected.
        }
    }

    @Test
    fun httpTransportRefusesRedirects() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "http://example.com/api/v1/health"),
        )
        server.start()
        try {
            try {
                transport.health("http://127.0.0.1:${server.port}")
                fail("Expected TransportException on 302 redirect")
            } catch (e: com.photosend.android.protocol.TransportException) {
                assertEquals(302, e.httpStatus)
            }
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    private fun healthOk(receiverName: String): MockResponse {
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .setBody("""{"status":"ok","version":"0.1","receiver_name":"$receiverName"}""")
    }
}
