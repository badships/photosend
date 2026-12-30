package com.photosend.android.update

import com.photosend.android.sync.HashUtils
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OkHttpUpdateTransportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun followsAllowedRedirectsUpToLimitAndStreamsSha256() = runTest {
        val server = MockWebServer()
        val payload = "photosend-apk-bytes".toByteArray(Charsets.UTF_8)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/hop1"))
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/hop2"))
        server.enqueue(MockResponse().setResponseCode(200).setBody(String(payload, Charsets.UTF_8)))
        server.start()
        try {
            val base = server.url("/start")
            val transport = OkHttpUpdateTransport(
                baseClient = OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build(),
                userAgent = "PhotoSend-Test/0.2.0",
                apiUrl = base.toString(),
                apiUrlValidator = { base },
                downloadUrlValidator = { base },
                redirectResolver = { current, loc ->
                    val resolved = current.resolve(loc)
                        ?: throw DisallowedUpdateUrlException("bad redirect")
                    if (resolved.host != base.host || resolved.port != base.port) {
                        throw DisallowedUpdateUrlException("escaped host")
                    }
                    resolved
                },
                maxRedirects = 5,
            )

            val dest = tempFolder.newFile("test.apk")
            val result = transport.downloadToFile(base.toString(), dest) { _, _ -> }
            assertEquals(payload.size.toLong(), result.bytesWritten)
            assertEquals(HashUtils.sha256Hex(payload), result.sha256Hex)
            assertTrue(dest.isFile)
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun blocksDisallowedRedirectWithoutConnectingToTarget() = runTest {
        val server = MockWebServer()
        val evilServer = MockWebServer()
        evilServer.enqueue(MockResponse().setResponseCode(200).setBody("evil"))
        evilServer.start()
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", evilServer.url("/evil.apk").toString()),
        )
        server.start()
        try {
            val base = server.url("/start")
            val transport = OkHttpUpdateTransport(
                baseClient = OkHttpClient(),
                userAgent = "PhotoSend-Test/0.2.0",
                apiUrl = base.toString(),
                apiUrlValidator = { base },
                downloadUrlValidator = { base },
                redirectResolver = { current, loc ->
                    val resolved = current.resolve(loc)!!
                    if (resolved.host != base.host || resolved.port != base.port) {
                        throw DisallowedUpdateUrlException("Blocked external redirect")
                    }
                    resolved
                },
            )

            val dest = tempFolder.newFile("blocked.apk")
            try {
                transport.downloadToFile(base.toString(), dest) { _, _ -> }
                fail("Expected DisallowedUpdateUrlException")
            } catch (_: DisallowedUpdateUrlException) {
                // Expected.
            }
            assertEquals(0, evilServer.requestCount)
            assertFalse(dest.exists())
        } finally {
            server.shutdown()
            evilServer.shutdown()
        }
    }

    @Test
    fun rejectsExcessiveRedirects() = runTest {
        val server = MockWebServer()
        repeat(7) { idx ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/hop-${idx + 1}"))
        }
        server.start()
        try {
            val base = server.url("/hop-0")
            val transport = createLocalTransport(base, maxRedirects = 5)
            try {
                transport.fetchLatestReleaseJson()
                fail("Expected UpdateNetworkException for too many redirects")
            } catch (_: UpdateNetworkException) {
                // Expected.
            }
            assertEquals(6, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun enforcesByteCapOnApiAndDownloadAndDeletesOversizedFile() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(64)))
        server.enqueue(MockResponse().setResponseCode(200).setBody("y".repeat(128)))
        server.start()
        try {
            val base = server.url("/test")
            val transport = createLocalTransport(base, maxApiBytes = 32, maxApkBytes = 64)

            try {
                transport.fetchLatestReleaseJson()
                fail("Expected oversize API failure")
            } catch (_: UpdateNetworkException) {
                // Expected.
            }

            val dest = tempFolder.newFile("oversize.apk")
            try {
                transport.downloadToFile(base.toString(), dest) { _, _ -> }
                fail("Expected oversize download failure")
            } catch (_: UpdateNetworkException) {
                // Expected.
            }
            assertFalse(dest.exists())
        } finally {
            server.shutdown()
        }
    }

    private fun createLocalTransport(
        base: HttpUrl,
        maxRedirects: Int = 5,
        maxApiBytes: Long = UpdateNetworkGuard.MAX_API_BYTES,
        maxApkBytes: Long = UpdateNetworkGuard.MAX_APK_BYTES,
    ): OkHttpUpdateTransport {
        return OkHttpUpdateTransport(
            baseClient = OkHttpClient(),
            userAgent = "PhotoSend-Test/0.2.0",
            apiUrl = base.toString(),
            apiUrlValidator = { base },
            downloadUrlValidator = { base },
            apiRedirectResolver = { current, loc -> current.resolve(loc)!! },
            redirectResolver = { current, loc -> current.resolve(loc)!! },
            maxRedirects = maxRedirects,
            maxApiBytes = maxApiBytes,
            maxApkBytes = maxApkBytes,
        )
    }
}
