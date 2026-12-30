package com.photosend.android.update

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Google Play compliant update manager.
 * Performs no network requests and contains zero self-update functionality.
 */
class PlayAppUpdateManager : AppUpdateManager {
    private val unsupportedState = MutableStateFlow<AppUpdateUiState>(AppUpdateUiState.Unsupported)

    override val state: StateFlow<AppUpdateUiState> = unsupportedState.asStateFlow()
    override val supportsInAppSelfUpdate: Boolean = false

    override suspend fun checkForUpdatesIfDue() = Unit
    override suspend fun checkForUpdatesManually() = Unit
    override suspend fun downloadAndInstall() = Unit
    override suspend fun dismissAvailableUpdate() = Unit
    override fun openInstallPermissionSettings() = Unit
    override fun onForegroundResumed() = Unit
}

object UpdateManagerFactory {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context): AppUpdateManager = PlayAppUpdateManager()
}
