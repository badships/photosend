package com.photosend.android.update

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Channel-agnostic metadata describing an available application release.
 */
@Immutable
data class AvailableUpdateInfo(
    val version: String,
    val tagName: String,
    val releaseNotes: String,
    val assetName: String,
    val assetSizeBytes: Long,
    val expectedSha256: String,
)

/**
 * Immutable UI state exposed by [AppUpdateManager] to Compose screens.
 */
@Immutable
sealed interface AppUpdateUiState {
    data object Unsupported : AppUpdateUiState
    data object Idle : AppUpdateUiState
    data object Checking : AppUpdateUiState
    data class UpToDate(val currentVersion: String) : AppUpdateUiState
    data class Available(val info: AvailableUpdateInfo) : AppUpdateUiState
    data class Downloading(
        val info: AvailableUpdateInfo,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : AppUpdateUiState

    data class Verifying(val info: AvailableUpdateInfo) : AppUpdateUiState
    data class PermissionRequired(val info: AvailableUpdateInfo) : AppUpdateUiState
    data class ReadyToInstall(val info: AvailableUpdateInfo) : AppUpdateUiState
    data class Error(
        val message: String,
        val availableUpdate: AvailableUpdateInfo? = null,
    ) : AppUpdateUiState
}

/**
 * Distribution-neutral contract for optional in-app update checks and actions.
 * The `play` flavor provides a strict no-op implementation with [supportsInAppSelfUpdate] = false.
 */
interface AppUpdateManager {
    val state: StateFlow<AppUpdateUiState>
    val supportsInAppSelfUpdate: Boolean

    suspend fun checkForUpdatesIfDue()
    suspend fun checkForUpdatesManually()
    suspend fun downloadAndInstall()
    suspend fun dismissAvailableUpdate()
    fun openInstallPermissionSettings()
    fun onForegroundResumed()
}

/**
 * Safe default used by tests and non-self-updating distributions.
 */
object NoOpAppUpdateManager : AppUpdateManager {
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
