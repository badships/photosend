package com.photosend.android.update

import com.photosend.android.BuildConfig
import com.photosend.android.sync.HashUtils
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DirectAppUpdateManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun directFlavorBuildConfigMatchesSpec() {
        assertTrue(BuildConfig.ALLOW_SELF_UPDATE)
        assertEquals("direct", BuildConfig.DISTRIBUTION_CHANNEL)
        assertEquals("com.badships.photosend", BuildConfig.APPLICATION_ID)
        assertEquals("0.2.0", BuildConfig.VERSION_NAME)
        assertEquals(2, BuildConfig.VERSION_CODE)
    }

    @Test
    fun autoCheckRespects24hThrottleAndClockRollbackAndDismissedVersion() = runTest {
        var now = 1_000_000L
        val prefs = FakeUpdatePreferencesStore()
        val payload = "apk-content-v030".toByteArray(Charsets.UTF_8)
        val transport = FakeUpdateTransport(
            releaseJson = releaseJson("v0.3.0", payload.size.toLong()),
            checksumText = "${HashUtils.sha256Hex(payload)}  PhotoSend-0.3.0-android-direct.apk\n",
            payload = payload,
        )
        val manager = createManager(transport, prefs, FakeUpdateInstaller(), clock = { now })

        manager.checkForUpdatesIfDue()
        assertEquals(1, transport.apiCalls)
        assertTrue(manager.state.value is AppUpdateUiState.Available)

        // Within 24h: skipped.
        now += DirectAppUpdateManager.AUTO_CHECK_INTERVAL_MS - 1_000L
        manager.checkForUpdatesIfDue()
        assertEquals(1, transport.apiCalls)

        // Dismiss version and verify auto-check suppresses it after 24h.
        manager.dismissAvailableUpdate()
        assertEquals("0.3.0", prefs.dismissedVersion)
        assertEquals(AppUpdateUiState.Idle, manager.state.value)

        now += 2_000L
        manager.checkForUpdatesIfDue()
        assertEquals(2, transport.apiCalls)
        assertEquals(AppUpdateUiState.Idle, manager.state.value)

        // Manual check bypasses both throttle and dismissedVersion.
        manager.checkForUpdatesManually()
        assertEquals(3, transport.apiCalls)
        assertTrue(manager.state.value is AppUpdateUiState.Available)

        // Clock rollback does not lock out auto-check.
        now = 500_000L
        manager.checkForUpdatesIfDue()
        assertEquals(4, transport.apiCalls)
    }

    @Test
    fun autoCheckSwallowsErrorsSilentlyAndManualCheckReportsUpToDateOrError() = runTest {
        val prefs = FakeUpdatePreferencesStore()
        val failing = FakeUpdateTransport(releaseError = IOException("offline"))
        val manager1 = createManager(failing, prefs, FakeUpdateInstaller())
        manager1.checkForUpdatesIfDue()
        assertEquals(AppUpdateUiState.Idle, manager1.state.value)

        manager1.checkForUpdatesManually()
        assertTrue(manager1.state.value is AppUpdateUiState.Error)

        val prerelease = FakeUpdateTransport(
            releaseJson = releaseJson("v0.3.0-rc.1", 10, prerelease = true),
        )
        val manager2 = createManager(prerelease, FakeUpdatePreferencesStore(), FakeUpdateInstaller())
        manager2.checkForUpdatesManually()
        assertEquals(AppUpdateUiState.UpToDate("0.2.0"), manager2.state.value)

        val missingChecksum = FakeUpdateTransport(
            releaseJson = releaseJson("v0.3.0", 10, includeChecksumAsset = false),
        )
        val manager3 = createManager(missingChecksum, FakeUpdatePreferencesStore(), FakeUpdateInstaller())
        manager3.checkForUpdatesManually()
        assertTrue(manager3.state.value is AppUpdateUiState.Error)
    }

    @Test
    fun tamperedDownloadDeletesFileAndNeverLaunchesInstaller() = runTest {
        val goodPayload = "real-apk-bytes".toByteArray(Charsets.UTF_8)
        val badPayload = "evil-apk-bytes".toByteArray(Charsets.UTF_8)
        val installer = FakeUpdateInstaller(canInstall = true)
        val updatesDir = tempFolder.newFolder("updates-tampered")
        val transport = FakeUpdateTransport(
            releaseJson = releaseJson("v0.3.0", goodPayload.size.toLong()),
            checksumText = "${HashUtils.sha256Hex(goodPayload)}  PhotoSend-0.3.0-android-direct.apk\n",
            payload = badPayload,
        )
        val manager = createManager(transport, FakeUpdatePreferencesStore(), installer, updatesDir)

        manager.checkForUpdatesManually()
        manager.downloadAndInstall()

        assertTrue(manager.state.value is AppUpdateUiState.Error)
        assertEquals(0, installer.launchCount)
        assertTrue(updatesDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun downloadsVerifiesGuidesPermissionAndResumesInstallAfterGrant() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val payload = "verified-apk-v030".toByteArray(Charsets.UTF_8)
        val installer = FakeUpdateInstaller(canInstall = false)
        val updatesDir = tempFolder.newFolder("updates-ok")
        val transport = FakeUpdateTransport(
            releaseJson = releaseJson("v0.3.0", payload.size.toLong()),
            checksumText = "${HashUtils.sha256Hex(payload)}  PhotoSend-0.3.0-android-direct.apk\n",
            payload = payload,
        )
        val manager = DirectAppUpdateManager(
            currentVersion = "0.2.0",
            transport = transport,
            preferencesStore = FakeUpdatePreferencesStore(),
            installer = installer,
            updatesDir = updatesDir,
            ioDispatcher = dispatcher,
            scope = scope,
        )

        manager.checkForUpdatesManually()
        manager.downloadAndInstall()

        assertTrue(manager.state.value is AppUpdateUiState.PermissionRequired)
        assertEquals(0, installer.launchCount)

        manager.openInstallPermissionSettings()
        assertEquals(1, installer.settingsOpenedCount)

        installer.canInstall = true
        manager.onForegroundResumed()
        advanceUntilIdle()

        assertTrue(manager.state.value is AppUpdateUiState.ReadyToInstall)
        assertEquals(1, installer.launchCount)
        assertEquals("PhotoSend-0.3.0-android-direct.apk", installer.lastLaunchedFile?.name)
    }

    @Test
    fun tamperedCachedFileBeforeResumeIsDeletedAndBlocked() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val payload = "verified-apk-v030".toByteArray(Charsets.UTF_8)
        val installer = FakeUpdateInstaller(canInstall = false)
        val updatesDir = tempFolder.newFolder("updates-resume-tamper")
        val transport = FakeUpdateTransport(
            releaseJson = releaseJson("v0.3.0", payload.size.toLong()),
            checksumText = "${HashUtils.sha256Hex(payload)}  PhotoSend-0.3.0-android-direct.apk\n",
            payload = payload,
        )
        val manager = DirectAppUpdateManager(
            currentVersion = "0.2.0",
            transport = transport,
            preferencesStore = FakeUpdatePreferencesStore(),
            installer = installer,
            updatesDir = updatesDir,
            ioDispatcher = dispatcher,
            scope = scope,
        )

        manager.checkForUpdatesManually()
        manager.downloadAndInstall()
        assertTrue(manager.state.value is AppUpdateUiState.PermissionRequired)

        // Tamper with the cached APK on disk before permission is granted.
        val cachedApk = File(updatesDir, "PhotoSend-0.3.0-android-direct.apk")
        assertTrue(cachedApk.isFile)
        cachedApk.writeBytes("corrupted".toByteArray(Charsets.UTF_8))

        installer.canInstall = true
        manager.onForegroundResumed()
        advanceUntilIdle()

        assertEquals(0, installer.launchCount)
        assertFalse(cachedApk.exists())
        assertTrue(manager.state.value is AppUpdateUiState.Available)
    }

    private fun createManager(
        transport: UpdateTransport,
        prefs: UpdatePreferencesStore,
        installer: UpdateInstaller,
        updatesDir: File = tempFolder.newFolder(),
        clock: () -> Long = { 1_000_000L },
    ): DirectAppUpdateManager {
        return DirectAppUpdateManager(
            currentVersion = "0.2.0",
            transport = transport,
            preferencesStore = prefs,
            installer = installer,
            updatesDir = updatesDir,
            clockMs = clock,
        )
    }

    private fun releaseJson(
        tagName: String,
        size: Long,
        prerelease: Boolean = false,
        includeChecksumAsset: Boolean = true,
    ): String {
        val checksumEntry = if (includeChecksumAsset) {
            """,
                {
                  "name": "SHA256SUMS-android.txt",
                  "browser_download_url": "https://github.com/badships/photosend/releases/download/$tagName/SHA256SUMS-android.txt",
                  "size": 100
                }"""
        } else {
            ""
        }
        return """
            {
              "tag_name": "$tagName",
              "name": "PhotoSend $tagName",
              "body": "Release notes",
              "draft": false,
              "prerelease": $prerelease,
              "assets": [
                {
                  "name": "PhotoSend-0.3.0-android-direct.apk",
                  "browser_download_url": "https://github.com/badships/photosend/releases/download/$tagName/PhotoSend-0.3.0-android-direct.apk",
                  "size": $size
                }$checksumEntry
              ]
            }
        """.trimIndent()
    }

    private class FakeUpdatePreferencesStore : UpdatePreferencesStore {
        var lastCheck: Long? = null
        var dismissedVersion: String? = null

        override suspend fun getLastCheckEpochMs(): Long? = lastCheck
        override suspend fun setLastCheckEpochMs(epochMs: Long) {
            lastCheck = epochMs
        }

        override suspend fun getDismissedVersion(): String? = dismissedVersion
        override suspend fun setDismissedVersion(version: String?) {
            dismissedVersion = version
        }
    }

    private class FakeUpdateTransport(
        private val releaseJson: String = "",
        private val checksumText: String = "",
        private val payload: ByteArray = ByteArray(0),
        private val releaseError: Throwable? = null,
    ) : UpdateTransport {
        var apiCalls = 0

        override suspend fun fetchLatestReleaseJson(): String {
            apiCalls++
            releaseError?.let { throw it }
            return releaseJson
        }

        override suspend fun fetchChecksumText(url: String): String = checksumText

        override suspend fun downloadToFile(
            url: String,
            destination: File,
            onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        ): UpdateDownloadResult {
            destination.parentFile?.mkdirs()
            destination.writeBytes(payload)
            onProgress(payload.size.toLong(), payload.size.toLong())
            return UpdateDownloadResult(
                sha256Hex = HashUtils.sha256Hex(payload),
                bytesWritten = payload.size.toLong(),
            )
        }
    }

    private class FakeUpdateInstaller(
        var canInstall: Boolean = true,
    ) : UpdateInstaller {
        var launchCount = 0
        var settingsOpenedCount = 0
        var lastLaunchedFile: File? = null

        override fun canRequestPackageInstalls(): Boolean = canInstall

        override fun openInstallPermissionSettings() {
            settingsOpenedCount++
        }

        override fun launchInstaller(apkFile: File): Boolean {
            launchCount++
            lastLaunchedFile = apkFile
            return true
        }
    }
}
