package com.photosend.android.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
data class GitHubAssetDto(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L,
)

/**
 * Parses GitHub Releases API JSON and selects the best APK and checksum assets for `direct`.
 */
object GitHubReleaseParser {
    private val json = Json {
        ignoreUnknownKeys = true
    }

    fun parseRelease(rawJson: String): GitHubReleaseDto {
        return json.decodeFromString(GitHubReleaseDto.serializer(), rawJson)
    }

    /**
     * Prefers signed `direct` APKs over unsigned `direct` APKs, then other non-unsigned APKs,
     * and finally any `.apk` asset.
     */
    fun selectApkAsset(assets: List<GitHubAssetDto>): GitHubAssetDto? {
        val apkAssets = assets.filter { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) && asset.browserDownloadUrl.isNotBlank()
        }
        if (apkAssets.isEmpty()) return null

        return apkAssets.firstOrNull { isDirect(it.name) && !isUnsigned(it.name) }
            ?: apkAssets.firstOrNull { isDirect(it.name) }
            ?: apkAssets.firstOrNull { !isUnsigned(it.name) }
            ?: apkAssets.first()
    }

    /**
     * Returns candidate checksum assets in priority order:
     * `<apkName>.sha256` -> `SHA256SUMS-android.txt` -> `SHA256SUMS.txt`.
     */
    fun findChecksumAssets(apkName: String, assets: List<GitHubAssetDto>): List<ChecksumAssetCandidate> {
        val validAssets = assets.filter { it.browserDownloadUrl.isNotBlank() }
        val result = mutableListOf<ChecksumAssetCandidate>()

        val exactSha256 = "$apkName.sha256"
        validAssets.firstOrNull { it.name.equals(exactSha256, ignoreCase = true) }?.let {
            result.add(ChecksumAssetCandidate(it, allowBareDigest = true))
        }
        validAssets.firstOrNull { it.name.equals("SHA256SUMS-android.txt", ignoreCase = true) }?.let {
            result.add(ChecksumAssetCandidate(it, allowBareDigest = false))
        }
        validAssets.firstOrNull { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }?.let {
            result.add(ChecksumAssetCandidate(it, allowBareDigest = false))
        }
        return result
    }

    private fun isDirect(name: String): Boolean = name.contains("direct", ignoreCase = true)
    private fun isUnsigned(name: String): Boolean = name.contains("unsigned", ignoreCase = true)
}

data class ChecksumAssetCandidate(
    val asset: GitHubAssetDto,
    val allowBareDigest: Boolean,
)
