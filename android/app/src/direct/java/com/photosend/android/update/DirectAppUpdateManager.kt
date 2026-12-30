package com.photosend.android.update

import com.photosend.android.sync.HashUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Zero-cloud self-update manager for the `direct` distribution channel.
 * Checks GitHub Releases over strict HTTPS, enforces SHA-256 verification before install,
 * persists 24h auto-check throttle and dismissed versions, and guides unknown-app install permission.
 */
class DirectAppUpdateManager(
    private val currentVersion: String,
    private val transport: UpdateTransport,
    private val preferencesStore: UpdatePreferencesStore,
    private val installer: UpdateInstaller,
    private val updatesDir: File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) : AppUpdateManager {

    private val mutex = Mutex()
    private val _state = MutableStateFlow<AppUpdateUiState>(AppUpdateUiState.Idle)
    override val state: StateFlow<AppUpdateUiState> = _state.asStateFlow()
    override val supportsInAppSelfUpdate: Boolean = true

    @Volatile
    private var pendingAsset: PendingUpdateAsset? = null

    override suspend fun checkForUpdatesIfDue() {
        if (!mutex.tryLock()) return
        try {
            if (_state.value is AppUpdateUiState.PermissionRequired) {
                return
            }
            val now = clockMs()
            val lastCheck = preferencesStore.getLastCheckEpochMs()
            if (lastCheck != null && now >= lastCheck && now - lastCheck < AUTO_CHECK_INTERVAL_MS) {
                return
            }
            preferencesStore.setLastCheckEpochMs(now)

            val resolved = fetchAndResolveLatestRelease() ?: return
            val dismissed = preferencesStore.getDismissedVersion()
            if (dismissed != null && dismissed == resolved.info.version) {
                return
            }
            pendingAsset = resolved
            _state.value = AppUpdateUiState.Available(resolved.info)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Silent failure for automatic background checks.
        } finally {
            mutex.unlock()
        }
    }

    override suspend fun checkForUpdatesManually() {
        if (!mutex.tryLock()) return
        try {
            _state.value = AppUpdateUiState.Checking
            preferencesStore.setLastCheckEpochMs(clockMs())

            val resolved = fetchAndResolveLatestRelease(strict = true)
            if (resolved == null) {
                pendingAsset = null
                _state.value = AppUpdateUiState.UpToDate(currentVersion)
            } else {
                pendingAsset = resolved
                _state.value = AppUpdateUiState.Available(resolved.info)
            }
        } catch (ce: CancellationException) {
            _state.value = AppUpdateUiState.Idle
            throw ce
        } catch (t: Throwable) {
            _state.value = AppUpdateUiState.Error(sanitizeError(t))
        } finally {
            mutex.unlock()
        }
    }

    override suspend fun downloadAndInstall() {
        if (!mutex.tryLock()) return
        try {
            val targetInfo = currentUpdateInfo() ?: return
            val asset = pendingAsset?.takeIf { it.info.version == targetInfo.version } ?: run {
                _state.value = AppUpdateUiState.Error("更新信息已失效，请重新检查更新")
                return
            }
            val safeName = validateSafeApkFilename(asset.info.assetName) ?: run {
                _state.value = AppUpdateUiState.Error("更新包文件名异常，已终止下载", asset.info)
                return
            }

            val finalFile = resolveChildFile(updatesDir, safeName) ?: run {
                _state.value = AppUpdateUiState.Error("本地缓存路径异常，已终止下载", asset.info)
                return
            }

            val hasValidCachedApk = withContext(ioDispatcher) {
                verifyFileSha256(finalFile, asset.info.expectedSha256)
            }
            if (!hasValidCachedApk) {
                val downloaded = downloadAndVerify(asset, safeName, finalFile)
                if (!downloaded) return
            }

            proceedToInstall(asset.info, finalFile)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val info = currentUpdateInfo()
            _state.value = AppUpdateUiState.Error(sanitizeError(t), info)
        } finally {
            mutex.unlock()
        }
    }

    override suspend fun dismissAvailableUpdate() {
        if (!mutex.tryLock()) return
        try {
            val info = currentUpdateInfo() ?: return
            preferencesStore.setDismissedVersion(info.version)
            pendingAsset = null
            _state.value = AppUpdateUiState.Idle
        } finally {
            mutex.unlock()
        }
    }

    override fun openInstallPermissionSettings() {
        installer.openInstallPermissionSettings()
    }

    override fun onForegroundResumed() {
        val current = _state.value
        if (current !is AppUpdateUiState.PermissionRequired) return
        if (!installer.canRequestPackageInstalls()) return

        scope.launch {
            if (!mutex.tryLock()) return@launch
            try {
                val latest = _state.value
                if (latest !is AppUpdateUiState.PermissionRequired) return@launch
                if (!installer.canRequestPackageInstalls()) return@launch

                val safeName = validateSafeApkFilename(latest.info.assetName) ?: run {
                    _state.value = AppUpdateUiState.Error("更新包文件名异常", latest.info)
                    return@launch
                }
                val finalFile = resolveChildFile(updatesDir, safeName) ?: run {
                    _state.value = AppUpdateUiState.Error("本地缓存路径异常", latest.info)
                    return@launch
                }
                val stillValid = withContext(ioDispatcher) {
                    verifyFileSha256(finalFile, latest.info.expectedSha256)
                }
                if (!stillValid) {
                    finalFile.delete()
                    _state.value = AppUpdateUiState.Available(latest.info)
                    return@launch
                }
                proceedToInstall(latest.info, finalFile)
            } finally {
                mutex.unlock()
            }
        }
    }

    private suspend fun fetchAndResolveLatestRelease(strict: Boolean = false): PendingUpdateAsset? {
        val currentSemVer = SemVer.parseOrNull(currentVersion)
            ?: throw UpdateIntegrityException("当前版本号格式无效")

        val rawJson = transport.fetchLatestReleaseJson()
        val release = GitHubReleaseParser.parseRelease(rawJson)
        if (release.draft || release.prerelease) {
            return null
        }

        val remoteSemVer = SemVer.parseOrNull(release.tagName)
            ?: if (strict) throw UpdateIntegrityException("远端版本号格式无效") else return null
        if (remoteSemVer <= currentSemVer) {
            return null
        }

        val apkAsset = GitHubReleaseParser.selectApkAsset(release.assets)
            ?: if (strict) throw UpdateIntegrityException("未找到可用的直装 APK 安装包") else return null

        val safeName = validateSafeApkFilename(apkAsset.name)
            ?: if (strict) throw UpdateIntegrityException("远端 APK 文件名非法") else return null

        val checksumCandidates = GitHubReleaseParser.findChecksumAssets(safeName, release.assets)
        if (checksumCandidates.isEmpty()) {
            throw UpdateIntegrityException("该版本缺少 SHA-256 校验文件，已拒绝更新")
        }

        var expectedSha256: String? = null
        var lastError: Throwable? = null
        for (candidate in checksumCandidates) {
            try {
                val checksumText = transport.fetchChecksumText(candidate.asset.browserDownloadUrl)
                expectedSha256 = Sha256SumsParser.parseExpectedSha256(
                    content = checksumText,
                    targetFilename = safeName,
                    allowBareDigest = candidate.allowBareDigest,
                )
                break
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
            }
        }

        val validSha256 = expectedSha256
            ?: throw UpdateIntegrityException(
                "校验文件无效或缺少目标安装包哈希，已拒绝更新",
                lastError,
            )

        val info = AvailableUpdateInfo(
            version = remoteSemVer.canonical,
            tagName = release.tagName,
            releaseNotes = release.body.trim(),
            assetName = safeName,
            assetSizeBytes = apkAsset.size.coerceAtLeast(0L),
            expectedSha256 = validSha256,
        )
        return PendingUpdateAsset(
            info = info,
            downloadUrl = apkAsset.browserDownloadUrl,
        )
    }

    private suspend fun downloadAndVerify(
        asset: PendingUpdateAsset,
        safeName: String,
        finalFile: File,
    ): Boolean {
        val tempFile = resolveChildFile(updatesDir, "$safeName.tmp") ?: run {
            _state.value = AppUpdateUiState.Error("本地缓存路径异常", asset.info)
            return false
        }

        withContext(ioDispatcher) {
            cleanUpdatesDir()
        }

        val totalHint = asset.info.assetSizeBytes.coerceAtLeast(0L)
        _state.value = AppUpdateUiState.Downloading(asset.info, 0L, totalHint)

        val downloadResult = try {
            transport.downloadToFile(asset.downloadUrl, tempFile) { downloaded, total ->
                val displayTotal = if (total > 0L) total else totalHint
                _state.value = AppUpdateUiState.Downloading(asset.info, downloaded, displayTotal)
            }
        } catch (ce: CancellationException) {
            tempFile.delete()
            _state.value = AppUpdateUiState.Available(asset.info)
            throw ce
        } catch (t: Throwable) {
            tempFile.delete()
            _state.value = AppUpdateUiState.Error(sanitizeError(t), asset.info)
            return false
        }

        _state.value = AppUpdateUiState.Verifying(asset.info)
        val sizeMismatch = asset.info.assetSizeBytes > 0L && downloadResult.bytesWritten != asset.info.assetSizeBytes
        val hashMatches = Sha256SumsParser.constantTimeEquals(asset.info.expectedSha256, downloadResult.sha256Hex)
        if (sizeMismatch || !hashMatches) {
            tempFile.delete()
            _state.value = AppUpdateUiState.Error("安装包校验失败，已删除本地文件", asset.info)
            return false
        }

        val moved = withContext(ioDispatcher) {
            if (finalFile.exists()) finalFile.delete()
            if (tempFile.renameTo(finalFile)) {
                true
            } else {
                try {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                    true
                } catch (_: IOException) {
                    tempFile.delete()
                    finalFile.delete()
                    false
                }
            }
        }
        if (!moved) {
            tempFile.delete()
            finalFile.delete()
            _state.value = AppUpdateUiState.Error("保存安装包失败，请重试", asset.info)
            return false
        }

        return true
    }

    private suspend fun proceedToInstall(info: AvailableUpdateInfo, finalFile: File) {
        val verifiedOnDisk = withContext(ioDispatcher) {
            verifyFileSha256(finalFile, info.expectedSha256)
        }
        if (!verifiedOnDisk) {
            finalFile.delete()
            _state.value = AppUpdateUiState.Error("安装包完整性复核失败，已删除本地文件", info)
            return
        }

        if (!installer.canRequestPackageInstalls()) {
            _state.value = AppUpdateUiState.PermissionRequired(info)
            return
        }

        _state.value = AppUpdateUiState.ReadyToInstall(info)
        val launched = installer.launchInstaller(finalFile)
        if (!launched) {
            _state.value = AppUpdateUiState.Error("无法拉起系统安装器", info)
        }
    }

    private fun verifyFileSha256(file: File, expectedSha256: String): Boolean {
        if (!file.isFile) return false
        return try {
            val actual = FileInputStream(file).use { HashUtils.sha256Hex(it) }
            Sha256SumsParser.constantTimeEquals(expectedSha256, actual)
        } catch (_: IOException) {
            false
        }
    }

    private fun cleanUpdatesDir() {
        if (!updatesDir.exists()) {
            updatesDir.mkdirs()
            return
        }
        updatesDir.listFiles()?.forEach { child ->
            if (child.isFile) child.delete()
        }
    }

    private fun validateSafeApkFilename(raw: String): String? {
        if (raw.isBlank()) return null
        if (raw.contains('/') || raw.contains('\\') || raw.contains('\u0000')) return null
        if (raw == "." || raw == ".." || raw.contains("..")) return null
        if (!raw.endsWith(".apk", ignoreCase = true)) return null
        return raw
    }

    private fun resolveChildFile(dir: File, name: String): File? {
        return try {
            val dirCanonical = dir.canonicalFile
            val childCanonical = File(dirCanonical, name).canonicalFile
            if (childCanonical.parentFile == dirCanonical) childCanonical else null
        } catch (_: IOException) {
            null
        }
    }

    private fun currentUpdateInfo(): AvailableUpdateInfo? {
        return when (val current = _state.value) {
            is AppUpdateUiState.Available -> current.info
            is AppUpdateUiState.Downloading -> current.info
            is AppUpdateUiState.Verifying -> current.info
            is AppUpdateUiState.PermissionRequired -> current.info
            is AppUpdateUiState.ReadyToInstall -> current.info
            is AppUpdateUiState.Error -> current.availableUpdate ?: pendingAsset?.info
            else -> pendingAsset?.info
        }
    }

    private fun sanitizeError(error: Throwable): String {
        return when (error) {
            is DisallowedUpdateUrlException -> "更新地址校验未通过，已阻止连接"
            is UpdateIntegrityException -> error.message?.takeIf { it.isNotBlank() } ?: "更新包校验失败"
            is UpdateNetworkException -> error.message?.takeIf { it.isNotBlank() } ?: "网络请求失败"
            is IOException -> "网络连接失败，请稍后重试"
            else -> "检查更新失败，请稍后重试"
        }
    }

    private data class PendingUpdateAsset(
        val info: AvailableUpdateInfo,
        val downloadUrl: String,
    )

    companion object {
        const val AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    }
}
