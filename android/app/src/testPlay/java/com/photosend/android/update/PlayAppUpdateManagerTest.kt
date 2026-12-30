package com.photosend.android.update

import com.photosend.android.BuildConfig
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlayAppUpdateManagerTest {

    @Test
    fun playFlavorBuildConfigMatchesSpec() {
        assertFalse(BuildConfig.ALLOW_SELF_UPDATE)
        assertEquals("play", BuildConfig.DISTRIBUTION_CHANNEL)
        assertEquals("com.badships.photosend", BuildConfig.APPLICATION_ID)
        assertEquals("0.2.0", BuildConfig.VERSION_NAME)
        assertEquals(2, BuildConfig.VERSION_CODE)
    }

    @Test
    fun playUpdateManagerIsStrictlyNoOpAndUnsupported() = runTest {
        val manager = PlayAppUpdateManager()
        assertFalse(manager.supportsInAppSelfUpdate)
        assertEquals(AppUpdateUiState.Unsupported, manager.state.value)

        manager.checkForUpdatesIfDue()
        manager.checkForUpdatesManually()
        manager.downloadAndInstall()
        manager.dismissAvailableUpdate()
        manager.openInstallPermissionSettings()
        manager.onForegroundResumed()

        assertEquals(AppUpdateUiState.Unsupported, manager.state.value)
    }

    @Test
    fun noOpUpdateManagerMatchesUnsupportedContract() = runTest {
        assertFalse(NoOpAppUpdateManager.supportsInAppSelfUpdate)
        assertEquals(AppUpdateUiState.Unsupported, NoOpAppUpdateManager.state.value)

        NoOpAppUpdateManager.checkForUpdatesIfDue()
        NoOpAppUpdateManager.checkForUpdatesManually()
        NoOpAppUpdateManager.downloadAndInstall()
        NoOpAppUpdateManager.dismissAvailableUpdate()
        NoOpAppUpdateManager.openInstallPermissionSettings()
        NoOpAppUpdateManager.onForegroundResumed()

        assertEquals(AppUpdateUiState.Unsupported, NoOpAppUpdateManager.state.value)
    }
}
