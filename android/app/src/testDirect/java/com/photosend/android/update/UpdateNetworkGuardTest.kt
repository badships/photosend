package com.photosend.android.update

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class UpdateNetworkGuardTest {

    @Test
    fun allowsPinnedApiEndpointWithDefaultOr443Port() {
        val defaultPort = UpdateNetworkGuard.validateApiUrl(
            "https://api.github.com/repos/badships/photosend/releases/latest",
        )
        assertEquals("api.github.com", defaultPort.host)
        assertEquals(443, defaultPort.port)

        val explicitPort = UpdateNetworkGuard.validateApiUrl(
            "https://api.github.com:443/repos/badships/photosend/releases/latest",
        )
        assertEquals(443, explicitPort.port)
    }

    @Test
    fun blocksDisallowedApiUrls() {
        val blocked = listOf(
            "http://api.github.com/repos/badships/photosend/releases/latest",
            "https://api.github.com:8443/repos/badships/photosend/releases/latest",
            "https://user:pass@api.github.com/repos/badships/photosend/releases/latest",
            "https://api.github.com/repos/other/repo/releases/latest",
            "https://api.github.com/repos/badships/photosend/releases/latest?per_page=1",
            "https://api.github.com/repos/badships/photosend/releases/latest#frag",
            "https://api.github.com/repos/badships/photosend/releases/../releases/latest",
            "https://api.github.com./repos/badships/photosend/releases/latest",
            "https://evil.example.com/repos/badships/photosend/releases/latest",
            "https://api.github.com/repos/badships/photosend/releases/latest\n",
        )
        for (url in blocked) {
            assertBlocked("Expected API URL blocked: $url") {
                UpdateNetworkGuard.validateApiUrl(url)
            }
        }
    }

    @Test
    fun allowsOnlyWhitelistedDownloadHostsAndRepoPaths() {
        val allowed = listOf(
            "https://github.com/badships/photosend/releases/download/v0.2.0/PhotoSend-0.2.0-android-direct.apk",
            "https://github.com:443/badships/photosend/releases/download/v0.2.0/SHA256SUMS-android.txt",
            "https://objects.githubusercontent.com/github-production-release-asset-123/asset?sp=r&sv=2024",
            "https://release-assets.githubusercontent.com/github-production-release-asset-456/asset?sig=abc",
        )
        for (url in allowed) {
            UpdateNetworkGuard.validateDownloadUrl(url)
        }
    }

    @Test
    fun blocksDisallowedDownloadUrlsAndTraversal() {
        val blocked = listOf(
            "http://github.com/badships/photosend/releases/download/v0.2.0/app.apk",
            "https://github.com:8443/badships/photosend/releases/download/v0.2.0/app.apk",
            "https://user:pass@github.com/badships/photosend/releases/download/v0.2.0/app.apk",
            "https://github.com/badships/photosend-evil/releases/download/v0.2.0/app.apk",
            "https://github.com/other/photosend/releases/download/v0.2.0/app.apk",
            "https://github.com/badships/photosend/../other/app.apk",
            "https://github.com/badships/photosend/%2e%2e/other/app.apk",
            "https://github.com/badships/photosend/%2fother/app.apk",
            "https://github.com/badships/photosend/./releases/app.apk",
            "https://github.com/badships/photosend//releases/app.apk",
            "https://github.com/badships/photosend\\other/app.apk",
            "https://evil.githubusercontent.com/asset.apk",
            "https://sub.objects.githubusercontent.com/asset.apk",
            "https://objects.githubusercontent.com:9443/asset.apk",
            "https://192.168.1.20/app.apk",
            "https://[::1]/app.apk",
        )
        for (url in blocked) {
            assertBlocked("Expected download URL blocked: $url") {
                UpdateNetworkGuard.validateDownloadUrl(url)
            }
        }
    }

    @Test
    fun redirectResolverValidatesAbsoluteAndRelativeLocations() {
        val start = "https://github.com/badships/photosend/releases/download/v0.2.0/app.apk".toHttpUrl()

        val validAbs = UpdateNetworkGuard.resolveRedirectUrl(
            start,
            "https://objects.githubusercontent.com/release-asset/app.apk?token=xyz",
        )
        assertEquals("objects.githubusercontent.com", validAbs.host)

        val validRel = UpdateNetworkGuard.resolveRedirectUrl(
            start,
            "/badships/photosend/releases/download/v0.2.0/SHA256SUMS-android.txt",
        )
        assertEquals("github.com", validRel.host)

        assertBlocked("Downgrade to http must be rejected") {
            UpdateNetworkGuard.resolveRedirectUrl(start, "http://objects.githubusercontent.com/app.apk")
        }
        assertBlocked("External host redirect must be rejected") {
            UpdateNetworkGuard.resolveRedirectUrl(start, "https://attacker.example/app.apk")
        }
        assertBlocked("Repo escape relative redirect must be rejected") {
            UpdateNetworkGuard.resolveRedirectUrl(start, "/other/repo/app.apk")
        }
        assertBlocked("Traversal relative redirect must be rejected") {
            UpdateNetworkGuard.resolveRedirectUrl(start, "../../../other/repo/app.apk")
        }
        val apiStart = UpdateNetworkGuard.LATEST_RELEASE_API_URL.toHttpUrl()
        assertBlocked("API redirect to download host must be rejected") {
            UpdateNetworkGuard.resolveRedirectUrl(
                apiStart,
                "https://github.com/badships/photosend/releases/download/v0.2.0/app.apk",
                UpdateNetworkGuard::validateApiUrl,
            )
        }
    }

    private fun assertBlocked(message: String, block: () -> Unit) {
        try {
            block()
            fail(message)
        } catch (_: DisallowedUpdateUrlException) {
            // Expected.
        }
    }
}
