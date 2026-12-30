package com.photosend.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseParserTest {

    @Test
    fun prefersSignedDirectApkAndOrdersChecksumCandidates() {
        val raw = """
            {
              "tag_name": "v0.3.0",
              "name": "PhotoSend 0.3.0",
              "body": "Bug fixes",
              "draft": false,
              "prerelease": false,
              "extra_ignored": true,
              "assets": [
                {
                  "name": "PhotoSend-0.3.0-android-direct-unsigned.apk",
                  "browser_download_url": "https://github.com/badships/photosend/releases/download/v0.3.0/PhotoSend-0.3.0-android-direct-unsigned.apk",
                  "size": 100
                },
                {
                  "name": "PhotoSend-0.3.0-android-direct.apk",
                  "browser_download_url": "https://github.com/badships/photosend/releases/download/v0.3.0/PhotoSend-0.3.0-android-direct.apk",
                  "size": 200
                },
                {
                  "name": "SHA256SUMS.txt",
                  "browser_download_url": "https://github.com/badships/photosend/releases/download/v0.3.0/SHA256SUMS.txt",
                  "size": 50
                },
                {
                  "name": "SHA256SUMS-android.txt",
                  "browser_download_url": "https://github.com/badships/photosend/releases/download/v0.3.0/SHA256SUMS-android.txt",
                  "size": 50
                },
                {
                  "name": "PhotoSend-0.3.0-android-direct.apk.sha256",
                  "browser_download_url": "https://github.com/badships/photosend/releases/download/v0.3.0/PhotoSend-0.3.0-android-direct.apk.sha256",
                  "size": 50
                }
              ]
            }
        """.trimIndent()

        val release = GitHubReleaseParser.parseRelease(raw)
        assertEquals("v0.3.0", release.tagName)
        assertFalse(release.draft)
        assertFalse(release.prerelease)

        val apk = GitHubReleaseParser.selectApkAsset(release.assets)
        assertNotNull(apk)
        assertEquals("PhotoSend-0.3.0-android-direct.apk", apk!!.name)

        val candidates = GitHubReleaseParser.findChecksumAssets(apk.name, release.assets)
        assertEquals(
            listOf(
                "PhotoSend-0.3.0-android-direct.apk.sha256",
                "SHA256SUMS-android.txt",
                "SHA256SUMS.txt",
            ),
            candidates.map { it.asset.name },
        )
        assertTrue(candidates[0].allowBareDigest)
        assertFalse(candidates[1].allowBareDigest)
        assertFalse(candidates[2].allowBareDigest)
    }

    @Test
    fun fallsBackToUnsignedDirectOrGenericApk() {
        val unsignedOnly = listOf(
            GitHubAssetDto(
                name = "PhotoSend-0.3.0-android-direct-unsigned.apk",
                browserDownloadUrl = "https://github.com/badships/photosend/releases/download/v0.3.0/u.apk",
            ),
        )
        assertEquals(
            "PhotoSend-0.3.0-android-direct-unsigned.apk",
            GitHubReleaseParser.selectApkAsset(unsignedOnly)?.name,
        )

        val genericOnly = listOf(
            GitHubAssetDto(
                name = "PhotoSend-0.3.0.apk",
                browserDownloadUrl = "https://github.com/badships/photosend/releases/download/v0.3.0/g.apk",
            ),
        )
        assertEquals(
            "PhotoSend-0.3.0.apk",
            GitHubReleaseParser.selectApkAsset(genericOnly)?.name,
        )
    }
}
