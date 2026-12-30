package com.photosend.android.ui

import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.photosend.android.media.MediaPairingEngine
import com.photosend.android.model.AppContainer
import com.photosend.android.model.DEFAULT_SELECTED_FOLDERS
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.SyncPhase
import com.photosend.android.model.SyncProgress
import com.photosend.android.model.SyncResult
import com.photosend.android.model.Target
import com.photosend.android.update.AppUpdateUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Abstraction for kicking off foreground-priority sync runs from the UI layer.
 */
interface SyncStarter {
    fun startSyncTarget(targetId: String)
    fun startSyncAll()
}

data class PairingUiState(
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val pairedTargetId: String? = null,
)

@Immutable
data class FolderOptionItem(
    val relativePath: String,
    val displayName: String,
    val itemCount: Int,
    val selected: Boolean,
    val isDefault: Boolean,
)

@Immutable
data class DayOneUiState(
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val folderItems: List<FolderOptionItem> = emptyList(),
    val isLoadingFolders: Boolean = false,
    val folderError: String? = null,
)

enum class FolderEnableChoice {
    NEW_ONLY,
    INCLUDE_EXISTING,
}

@Immutable
data class PendingFolderPrompt(
    val targetId: String,
    val folder: MediaFolderInfo,
)

@Immutable
data class TargetSettingsUiState(
    val targetId: String? = null,
    val availableFolders: List<MediaFolderInfo> = emptyList(),
    val folderItems: List<FolderOptionItem> = emptyList(),
    val isLoadingFolders: Boolean = false,
    val folderError: String? = null,
    val pendingFolderPrompt: PendingFolderPrompt? = null,
    val isApplyingFolderChoice: Boolean = false,
    val folderActionError: String? = null,
)

class MainViewModel(
    private val appContainer: AppContainer,
    private val syncStarter: SyncStarter,
    private val deviceNameProvider: () -> String = {
        listOfNotNull(
            Build.MANUFACTURER?.takeIf { it.isNotBlank() },
            Build.MODEL?.takeIf { it.isNotBlank() },
        ).joinToString(" ").ifBlank { "Android" }
    },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val autoSyncCooldownMs: Long = DEFAULT_AUTO_SYNC_COOLDOWN_MS,
    private val folderCacheTtlMs: Long = DEFAULT_FOLDER_CACHE_TTL_MS,
) : ViewModel() {

    val targets: StateFlow<List<Target>> = appContainer.targetRepository.targets

    val targetsLoaded: StateFlow<Boolean> = appContainer.targetRepository.targetsLoaded

    val progressByTarget: StateFlow<Map<String, SyncProgress>> = appContainer.syncCoordinator.progress

    val updateState: StateFlow<AppUpdateUiState> = appContainer.appUpdateManager.state

    val supportsInAppSelfUpdate: Boolean = appContainer.appUpdateManager.supportsInAppSelfUpdate

    val pendingDayOneTarget: StateFlow<Target?> = targets
        .map { list -> list.firstOrNull { !it.dayOneModeCompleted } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = targets.value.firstOrNull { !it.dayOneModeCompleted },
        )

    private val _pairingState = MutableStateFlow(PairingUiState())
    val pairingState: StateFlow<PairingUiState> = _pairingState.asStateFlow()

    private val _dayOneState = MutableStateFlow(DayOneUiState())
    val dayOneState: StateFlow<DayOneUiState> = _dayOneState.asStateFlow()

    private val _settingsState = MutableStateFlow(TargetSettingsUiState())
    val settingsState: StateFlow<TargetSettingsUiState> = _settingsState.asStateFlow()

    private var lastAutoSyncAtMs: Long? = null

    private var cachedScannedFolders: List<MediaFolderInfo>? = null
    private var cachedFoldersAtMs: Long? = null
    private var settingsFolderRequestId: Long = 0L
    private var dayOneFolderRequestId: Long = 0L

    init {
        viewModelScope.launch {
            targets.collect { latestTargets ->
                _settingsState.update { current ->
                    val currentTargetId = current.targetId ?: return@update current
                    if (current.availableFolders.isEmpty()) return@update current
                    val selected = latestTargets
                        .firstOrNull { it.id == currentTargetId }
                        ?.selectedFolders
                        ?: DEFAULT_SELECTED_FOLDERS
                    val merged = mergeFolders(current.availableFolders, selected)
                    val mapped = mapToFolderItems(merged, selected)
                    if (mapped == current.folderItems && merged == current.availableFolders) {
                        current
                    } else {
                        current.copy(
                            availableFolders = merged,
                            folderItems = mapped,
                        )
                    }
                }
            }
        }
    }

    fun targetFlow(targetId: String): Flow<Target?> =
        targets
            .map { list -> list.firstOrNull { it.id == targetId } }
            .distinctUntilChanged()

    fun onForegroundResumed(hasCoreMediaPermissions: Boolean) {
        if (supportsInAppSelfUpdate) {
            appContainer.appUpdateManager.onForegroundResumed()
            checkForUpdatesIfDue()
        }
        if (!hasCoreMediaPermissions) return
        if (targets.value.none { it.dayOneModeCompleted }) return
        if (progressByTarget.value.values.any { it.phase in ACTIVE_SYNC_PHASES }) return
        val nowMs = clockMs()
        val previous = lastAutoSyncAtMs
        if (previous != null && nowMs >= previous && nowMs - previous < autoSyncCooldownMs) {
            return
        }
        syncStarter.startSyncAll()
        lastAutoSyncAtMs = nowMs
    }

    fun checkForUpdatesIfDue() {
        if (!supportsInAppSelfUpdate) return
        viewModelScope.launch {
            appContainer.appUpdateManager.checkForUpdatesIfDue()
        }
    }

    fun checkForUpdatesManually() {
        if (!supportsInAppSelfUpdate) return
        viewModelScope.launch {
            appContainer.appUpdateManager.checkForUpdatesManually()
        }
    }

    fun downloadAndInstallUpdate() {
        if (!supportsInAppSelfUpdate) return
        viewModelScope.launch {
            appContainer.appUpdateManager.downloadAndInstall()
        }
    }

    fun dismissAvailableUpdate() {
        if (!supportsInAppSelfUpdate) return
        viewModelScope.launch {
            appContainer.appUpdateManager.dismissAvailableUpdate()
        }
    }

    fun openInstallPermissionSettings() {
        if (!supportsInAppSelfUpdate) return
        appContainer.appUpdateManager.openInstallPermissionSettings()
    }

    fun syncTarget(targetId: String) {
        syncStarter.startSyncTarget(targetId)
    }

    fun syncAllEligible() {
        if (targets.value.none { it.dayOneModeCompleted }) return
        syncStarter.startSyncAll()
    }

    fun pairWithJson(rawPayloadJson: String) {
        if (_pairingState.value.isSubmitting || _pairingState.value.pairedTargetId != null) return
        val trimmed = rawPayloadJson.trim()
        if (trimmed.isEmpty()) {
            _pairingState.value = PairingUiState(errorMessage = "请输入或扫描配对 JSON")
            return
        }

        _pairingState.value = PairingUiState(isSubmitting = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                appContainer.syncCoordinator.pair(trimmed, deviceNameProvider())
            }
            result.fold(
                onSuccess = { target ->
                    _pairingState.value = PairingUiState(pairedTargetId = target.id)
                },
                onFailure = { error ->
                    _pairingState.value = PairingUiState(
                        errorMessage = sanitizeErrorMessage(error.message, "配对失败，请检查配对信息与私网连接"),
                    )
                },
            )
        }
    }

    fun clearPairingError() {
        _pairingState.update { it.copy(errorMessage = null) }
    }

    fun consumePairedTargetId() {
        _pairingState.update { it.copy(pairedTargetId = null) }
    }

    fun clearDayOneError() {
        _dayOneState.update { it.copy(errorMessage = null) }
    }

    fun loadFoldersForDayOne(targetId: String, forceRefresh: Boolean = false) {
        if (!forceRefresh) {
            val cached = getValidCachedFolders()
            if (cached != null) {
                val items = buildDayOneFolderItems(cached)
                _dayOneState.update {
                    it.copy(
                        folderItems = items,
                        isLoadingFolders = false,
                        folderError = null,
                    )
                }
                return
            }
        }

        val requestId = ++dayOneFolderRequestId
        _dayOneState.update { current ->
            val provisional = current.folderItems.ifEmpty {
                buildDayOneFolderItems(cachedScannedFolders.orEmpty())
            }
            current.copy(
                folderItems = provisional,
                isLoadingFolders = true,
                folderError = null,
            )
        }

        viewModelScope.launch {
            try {
                val scanned = withContext(Dispatchers.IO) {
                    appContainer.mediaScanner.listFolders()
                }
                storeCachedFolders(scanned)
                if (requestId != dayOneFolderRequestId) return@launch
                _dayOneState.update { current ->
                    current.copy(
                        folderItems = buildDayOneFolderItems(scanned),
                        isLoadingFolders = false,
                        folderError = null,
                    )
                }
            } catch (e: Exception) {
                if (requestId != dayOneFolderRequestId) return@launch
                _dayOneState.update { current ->
                    current.copy(
                        folderItems = current.folderItems.ifEmpty {
                            buildDayOneFolderItems(cachedScannedFolders.orEmpty())
                        },
                        isLoadingFolders = false,
                        folderError = sanitizeErrorMessage(e.message, "无法读取相册目录列表"),
                    )
                }
            }
        }
    }

    fun applyDayOneChoice(
        targetId: String,
        choice: DayOneChoice,
        selectedFolders: Set<String> = targets.value
            .firstOrNull { it.id == targetId }
            ?.selectedFolders
            ?: DEFAULT_SELECTED_FOLDERS,
    ) {
        if (_dayOneState.value.isSubmitting) return
        val normalizedFolders = selectedFolders
            .map(::normalizeFolderPath)
            .filter { it.isNotEmpty() }
            .toSet()
        if (normalizedFolders.isEmpty()) {
            _dayOneState.update {
                it.copy(
                    isSubmitting = false,
                    errorMessage = EMPTY_FOLDER_SELECTION_ERROR,
                )
            }
            return
        }

        _dayOneState.update {
            it.copy(
                isSubmitting = true,
                errorMessage = null,
            )
        }
        viewModelScope.launch {
            if (choice == DayOneChoice.ALL_EXISTING) {
                val updated = withContext(Dispatchers.IO) {
                    appContainer.targetRepository.updateTarget(targetId) {
                        it.copy(
                            selectedFolders = normalizedFolders,
                            dayOneModeCompleted = true,
                            lastError = null,
                        )
                    }
                }
                if (updated == null) {
                    _dayOneState.update {
                        it.copy(
                            isSubmitting = false,
                            errorMessage = "未找到该接收端，请返回重试",
                        )
                    }
                    return@launch
                }
                _dayOneState.update { it.copy(isSubmitting = false, errorMessage = null) }
                syncStarter.startSyncTarget(targetId)
                return@launch
            }

            val result = withContext(Dispatchers.IO) {
                appContainer.syncCoordinator.applyDayOneChoice(
                    targetId = targetId,
                    choice = DayOneChoice.NEW_ONLY,
                    selectedFolders = normalizedFolders,
                )
            }
            when (result) {
                is SyncResult.Success -> {
                    _dayOneState.update { it.copy(isSubmitting = false, errorMessage = null) }
                }

                is SyncResult.Failure -> {
                    _dayOneState.update {
                        it.copy(
                            isSubmitting = false,
                            errorMessage = sanitizeErrorMessage(result.message, "首日初始化失败，请重试"),
                        )
                    }
                }
            }
        }
    }

    fun loadFoldersForTarget(targetId: String, forceRefresh: Boolean = false) {
        val previous = _settingsState.value
        if (previous.isApplyingFolderChoice && previous.targetId == targetId) return
        val currentSelected = targets.value.firstOrNull { it.id == targetId }?.selectedFolders
            ?: DEFAULT_SELECTED_FOLDERS

        if (!forceRefresh) {
            val cached = getValidCachedFolders()
            if (cached != null) {
                val merged = mergeFolders(cached, currentSelected)
                _settingsState.value = TargetSettingsUiState(
                    targetId = targetId,
                    availableFolders = merged,
                    folderItems = mapToFolderItems(merged, currentSelected),
                    isLoadingFolders = false,
                    folderError = null,
                )
                return
            }
        }

        val requestId = ++settingsFolderRequestId
        val provisionalFolders = if (previous.targetId == targetId && previous.availableFolders.isNotEmpty()) {
            previous.availableFolders
        } else {
            mergeFolders(cachedScannedFolders.orEmpty(), currentSelected)
        }
        _settingsState.value = TargetSettingsUiState(
            targetId = targetId,
            availableFolders = provisionalFolders,
            folderItems = mapToFolderItems(provisionalFolders, currentSelected),
            isLoadingFolders = true,
        )

        viewModelScope.launch {
            try {
                val scanned = withContext(Dispatchers.IO) {
                    appContainer.mediaScanner.listFolders()
                }
                storeCachedFolders(scanned)
                val latestSelected = targets.value.firstOrNull { it.id == targetId }?.selectedFolders
                    ?: DEFAULT_SELECTED_FOLDERS
                _settingsState.update { current ->
                    if (current.targetId != targetId || requestId != settingsFolderRequestId) {
                        current
                    } else {
                        val merged = mergeFolders(scanned, latestSelected)
                        current.copy(
                            availableFolders = merged,
                            folderItems = mapToFolderItems(merged, latestSelected),
                            isLoadingFolders = false,
                            folderError = null,
                        )
                    }
                }
            } catch (e: Exception) {
                val latestSelected = targets.value.firstOrNull { it.id == targetId }?.selectedFolders
                    ?: DEFAULT_SELECTED_FOLDERS
                _settingsState.update { current ->
                    if (current.targetId != targetId || requestId != settingsFolderRequestId) {
                        current
                    } else {
                        val fallbackFolders = if (current.availableFolders.isNotEmpty()) {
                            mergeFolders(current.availableFolders, latestSelected)
                        } else {
                            mergeFolders(emptyList(), latestSelected)
                        }
                        current.copy(
                            availableFolders = fallbackFolders,
                            folderItems = mapToFolderItems(fallbackFolders, latestSelected),
                            isLoadingFolders = false,
                            folderError = sanitizeErrorMessage(e.message, "无法读取相册目录列表"),
                        )
                    }
                }
            }
        }
    }

    fun toggleFolder(targetId: String, relativePath: String, selected: Boolean) {
        val state = _settingsState.value
        if (state.isApplyingFolderChoice) return
        val normalized = normalizeFolderPath(relativePath)
        if (normalized.isEmpty()) return

        val target = targets.value.firstOrNull { it.id == targetId }
        val alreadySelected = target?.selectedFolders?.any { normalizeFolderPath(it) == normalized } == true
        if (selected && target != null && target.usesLocalBaseline && !alreadySelected) {
            val folder = state.availableFolders
                .firstOrNull { normalizeFolderPath(it.relativePath) == normalized }
                ?.copy(relativePath = normalized)
            if (folder != null && folder.itemCount > 0) {
                _settingsState.update {
                    it.copy(
                        pendingFolderPrompt = PendingFolderPrompt(
                            targetId = targetId,
                            folder = folder,
                        ),
                        folderActionError = null,
                    )
                }
                return
            }
        }

        _settingsState.update { it.copy(folderActionError = null) }
        viewModelScope.launch(Dispatchers.IO) {
            appContainer.targetRepository.updateTarget(targetId) { current ->
                val updated = current.selectedFolders.toMutableSet()
                if (selected) {
                    updated.add(normalized)
                } else {
                    updated.removeAll { normalizeFolderPath(it) == normalized }
                }
                current.copy(selectedFolders = updated)
            }
        }
    }

    fun dismissPendingFolderPrompt() {
        if (_settingsState.value.isApplyingFolderChoice) return
        _settingsState.update {
            it.copy(
                pendingFolderPrompt = null,
                folderActionError = null,
            )
        }
    }

    fun confirmPendingFolderPrompt(choice: FolderEnableChoice) {
        val state = _settingsState.value
        if (state.isApplyingFolderChoice) return
        val pending = state.pendingFolderPrompt ?: return
        val normalized = normalizeFolderPath(pending.folder.relativePath)
        if (normalized.isEmpty()) {
            dismissPendingFolderPrompt()
            return
        }

        _settingsState.update {
            it.copy(
                isApplyingFolderChoice = true,
                folderActionError = null,
            )
        }

        viewModelScope.launch {
            when (choice) {
                FolderEnableChoice.NEW_ONLY -> {
                    val result = withContext(Dispatchers.IO) {
                        appContainer.syncCoordinator.enableFolderWithBaseline(
                            targetId = pending.targetId,
                            relativeFolder = normalized,
                        )
                    }
                    result.fold(
                        onSuccess = {
                            _settingsState.update { current ->
                                if (current.targetId != pending.targetId && current.targetId != null) {
                                    current
                                } else {
                                    current.copy(
                                        pendingFolderPrompt = null,
                                        isApplyingFolderChoice = false,
                                        folderActionError = null,
                                    )
                                }
                            }
                        },
                        onFailure = { error ->
                            val sanitized = sanitizeErrorMessage(error.message, "新增目录快照失败，请重试")
                            _settingsState.update { current ->
                                if (current.targetId != pending.targetId && current.targetId != null) {
                                    current
                                } else {
                                    current.copy(
                                        isApplyingFolderChoice = false,
                                        folderActionError = sanitized,
                                    )
                                }
                            }
                        },
                    )
                }

                FolderEnableChoice.INCLUDE_EXISTING -> {
                    withContext(Dispatchers.IO) {
                        appContainer.targetRepository.updateTarget(pending.targetId) { current ->
                            current.copy(selectedFolders = current.selectedFolders + normalized)
                        }
                    }
                    _settingsState.update { current ->
                        if (current.targetId != pending.targetId && current.targetId != null) {
                            current
                        } else {
                            current.copy(
                                pendingFolderPrompt = null,
                                isApplyingFolderChoice = false,
                                folderActionError = null,
                            )
                        }
                    }
                }
            }
        }
    }

    fun setStripMotionPhotoVideo(targetId: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            appContainer.targetRepository.updateTarget(targetId) { target ->
                target.copy(stripMotionPhotoVideo = enabled)
            }
        }
    }

    fun setSkipRawDng(targetId: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            appContainer.targetRepository.updateTarget(targetId) { target ->
                target.copy(skipRawDng = enabled)
            }
        }
    }

    fun setBackgroundSyncEnabled(targetId: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val updatedTarget = appContainer.targetRepository.updateTarget(targetId) { target ->
                target.copy(backgroundSyncEnabled = enabled)
            }
            val latestTargets = appContainer.targetRepository.targets.value.let { list ->
                if (updatedTarget == null) {
                    list
                } else {
                    list.map { if (it.id == updatedTarget.id) updatedTarget else it }
                }
            }
            appContainer.backgroundSyncScheduler.syncSchedule(latestTargets)
        }
    }

    fun deleteTarget(targetId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            appContainer.syncCoordinator.deleteTarget(targetId)
            val remaining = appContainer.targetRepository.targets.value.filterNot { it.id == targetId }
            appContainer.backgroundSyncScheduler.syncSchedule(remaining)
        }
    }

    private fun getValidCachedFolders(): List<MediaFolderInfo>? {
        val folders = cachedScannedFolders ?: return null
        val cachedAt = cachedFoldersAtMs ?: return null
        val nowMs = clockMs()
        if (nowMs < cachedAt || nowMs - cachedAt >= folderCacheTtlMs) {
            return null
        }
        return folders
    }

    private fun storeCachedFolders(folders: List<MediaFolderInfo>) {
        cachedScannedFolders = folders
        cachedFoldersAtMs = clockMs()
    }

    private fun buildDayOneFolderItems(scanned: List<MediaFolderInfo>): List<FolderOptionItem> {
        val nonEmpty = scanned.filter { it.itemCount > 0 }
        val merged = mergeFolders(nonEmpty, DEFAULT_SELECTED_FOLDERS)
        return mapToFolderItems(merged, DEFAULT_SELECTED_FOLDERS)
    }

    private fun mapToFolderItems(
        folders: List<MediaFolderInfo>,
        selectedFolders: Set<String>,
    ): List<FolderOptionItem> {
        val normalizedSelected = selectedFolders
            .map(::normalizeFolderPath)
            .filter { it.isNotEmpty() }
            .toSet()
        return folders.map { folder ->
            val path = normalizeFolderPath(folder.relativePath)
            FolderOptionItem(
                relativePath = path,
                displayName = folder.displayName,
                itemCount = folder.itemCount,
                selected = path in normalizedSelected,
                isDefault = path in DEFAULT_SELECTED_FOLDERS,
            )
        }
    }

    private fun mergeFolders(
        scanned: List<MediaFolderInfo>,
        selectedFolders: Set<String>,
    ): List<MediaFolderInfo> {
        val byPath = linkedMapOf<String, MediaFolderInfo>()
        for (item in scanned) {
            val normalized = normalizeFolderPath(item.relativePath)
            if (normalized.isEmpty()) continue
            byPath[normalized] = item.copy(relativePath = normalized)
        }
        val guaranteed = DEFAULT_SELECTED_FOLDERS + selectedFolders
        for (rawPath in guaranteed) {
            val normalized = normalizeFolderPath(rawPath)
            if (normalized.isEmpty() || byPath.containsKey(normalized)) continue
            byPath[normalized] = MediaFolderInfo(
                relativePath = normalized,
                displayName = normalized.substringAfterLast('/'),
                itemCount = 0,
            )
        }
        return byPath.values.sortedWith(
            compareBy<MediaFolderInfo>(
                { it.relativePath !in DEFAULT_SELECTED_FOLDERS },
                { it.relativePath.lowercase() },
            ),
        )
    }

    private fun normalizeFolderPath(path: String): String {
        return MediaPairingEngine.normalizeRelativeFolder(path)
    }

    class Factory(
        private val appContainer: AppContainer,
        private val syncStarter: SyncStarter,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
                return MainViewModel(appContainer, syncStarter) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }

    companion object {
        const val DEFAULT_AUTO_SYNC_COOLDOWN_MS: Long = 10_000L
        const val DEFAULT_FOLDER_CACHE_TTL_MS: Long = 60_000L
        const val EMPTY_FOLDER_SELECTION_ERROR: String = "请至少勾选 1 个同步目录"

        private val ACTIVE_SYNC_PHASES = setOf(
            SyncPhase.PROBING,
            SyncPhase.SCANNING,
            SyncPhase.BASELINING,
            SyncPhase.CHECKING,
            SyncPhase.UPLOADING,
        )

        private val BEARER_TOKEN_REGEX = Regex("""(?i)Bearer\s+[A-Za-z0-9._~+/=-]+""")
        private val JSON_TOKEN_REGEX = Regex("""(?i)"(pairing_token|device_token)"\s*:\s*"[^"]*"""")

        fun sanitizeErrorMessage(raw: String?, fallback: String): String {
            if (raw.isNullOrBlank()) return fallback
            val redacted = raw
                .replace(BEARER_TOKEN_REGEX, "Bearer [REDACTED]")
                .replace(JSON_TOKEN_REGEX) { match ->
                    "\"${match.groupValues[1]}\":\"[REDACTED]\""
                }
                .trim()
            return if (redacted.isEmpty()) fallback else redacted
        }
    }
}
