package com.photosend.android.ui

import com.photosend.android.model.AppContainer
import com.photosend.android.model.BackgroundSyncScheduler
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.MediaIndexEntry
import com.photosend.android.model.MediaScanner
import com.photosend.android.model.SyncCoordinator
import com.photosend.android.model.SyncProgress
import com.photosend.android.model.SyncResult
import com.photosend.android.model.SyncSummary
import com.photosend.android.model.Target
import com.photosend.android.model.TargetRepository
import com.photosend.android.update.AppUpdateManager
import com.photosend.android.update.AppUpdateUiState
import com.photosend.android.update.AvailableUpdateInfo
import com.photosend.android.update.NoOpAppUpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelUpdateTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun directChannelDelegatesAllUpdateActionsAndReflectsState() {
        val manager = FakeAppUpdateManager(supportsSelfUpdate = true)
        val harness = createHarness(updateManager = manager)

        assertTrue(harness.viewModel.supportsInAppSelfUpdate)
        assertEquals(AppUpdateUiState.Idle, harness.viewModel.updateState.value)

        val updateInfo = sampleUpdateInfo()
        manager.emit(AppUpdateUiState.Available(updateInfo))
        assertEquals(AppUpdateUiState.Available(updateInfo), harness.viewModel.updateState.value)

        harness.viewModel.checkForUpdatesIfDue()
        harness.viewModel.checkForUpdatesManually()
        harness.viewModel.downloadAndInstallUpdate()
        harness.viewModel.dismissAvailableUpdate()
        harness.viewModel.openInstallPermissionSettings()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, manager.checkIfDueCalls)
        assertEquals(1, manager.checkManuallyCalls)
        assertEquals(1, manager.downloadAndInstallCalls)
        assertEquals(1, manager.dismissCalls)
        assertEquals(1, manager.openPermissionSettingsCalls)
    }

    @Test
    fun directForegroundResumeChecksUpdatesEvenWithoutPermissionsOrDuringAutoSyncCooldown() {
        val manager = FakeAppUpdateManager(supportsSelfUpdate = true)
        val harness = createHarness(
            updateManager = manager,
            initialTargets = listOf(eligibleTarget()),
        )

        // Missing media permissions skip auto-sync, but still invoke update manager resume + quiet check.
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = false)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, harness.syncStarter.syncAllCalls)
        assertEquals(1, manager.foregroundResumedCalls)
        assertEquals(1, manager.checkIfDueCalls)

        // First permitted resume triggers auto-sync AND update resume/check.
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, harness.syncStarter.syncAllCalls)
        assertEquals(2, manager.foregroundResumedCalls)
        assertEquals(2, manager.checkIfDueCalls)

        // Subsequent resume within auto-sync cooldown skips sync, still invokes update resume/check.
        harness.nowMs += 1_000L
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, harness.syncStarter.syncAllCalls)
        assertEquals(3, manager.foregroundResumedCalls)
        assertEquals(3, manager.checkIfDueCalls)
    }

    @Test
    fun unsupportedChannelGuardsAllUpdateCallsAndForegroundHook() {
        val manager = FakeAppUpdateManager(
            supportsSelfUpdate = false,
            initialState = AppUpdateUiState.Unsupported,
        )
        val harness = createHarness(
            updateManager = manager,
            initialTargets = listOf(eligibleTarget()),
        )

        assertFalse(harness.viewModel.supportsInAppSelfUpdate)
        assertEquals(AppUpdateUiState.Unsupported, harness.viewModel.updateState.value)

        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        harness.viewModel.checkForUpdatesIfDue()
        harness.viewModel.checkForUpdatesManually()
        harness.viewModel.downloadAndInstallUpdate()
        harness.viewModel.dismissAvailableUpdate()
        harness.viewModel.openInstallPermissionSettings()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, harness.syncStarter.syncAllCalls)
        assertEquals(0, manager.foregroundResumedCalls)
        assertEquals(0, manager.checkIfDueCalls)
        assertEquals(0, manager.checkManuallyCalls)
        assertEquals(0, manager.downloadAndInstallCalls)
        assertEquals(0, manager.dismissCalls)
        assertEquals(0, manager.openPermissionSettingsCalls)
    }

    @Test
    fun defaultNoOpUpdateManagerExposesUnsupportedState() {
        val harness = createHarness(updateManager = NoOpAppUpdateManager)

        assertFalse(harness.viewModel.supportsInAppSelfUpdate)
        assertEquals(AppUpdateUiState.Unsupported, harness.viewModel.updateState.value)
    }

    @Test
    fun homeUpdateBannerVisibilityFollowsChannelAndStateRules() {
        val info = sampleUpdateInfo()
        val allStates = listOf(
            AppUpdateUiState.Unsupported,
            AppUpdateUiState.Idle,
            AppUpdateUiState.Checking,
            AppUpdateUiState.UpToDate("0.2.0"),
            AppUpdateUiState.Available(info),
            AppUpdateUiState.Downloading(info, downloadedBytes = 10L, totalBytes = 100L),
            AppUpdateUiState.Verifying(info),
            AppUpdateUiState.PermissionRequired(info),
            AppUpdateUiState.ReadyToInstall(info),
            AppUpdateUiState.Error(message = "网络异常", availableUpdate = null),
            AppUpdateUiState.Error(message = "下载失败", availableUpdate = info),
        )

        // Play / non-self-updating channel must never show the Home update banner.
        for (state in allStates) {
            assertFalse(
                "Unsupported channel must hide $state",
                isVisibleHomeUpdateState(supportsInAppSelfUpdate = false, state = state),
            )
        }

        // Direct channel shows only actionable/in-progress states with an available update.
        assertFalse(isVisibleHomeUpdateState(true, AppUpdateUiState.Unsupported))
        assertFalse(isVisibleHomeUpdateState(true, AppUpdateUiState.Idle))
        assertFalse(isVisibleHomeUpdateState(true, AppUpdateUiState.Checking))
        assertFalse(isVisibleHomeUpdateState(true, AppUpdateUiState.UpToDate("0.2.0")))
        assertFalse(isVisibleHomeUpdateState(true, AppUpdateUiState.Error("网络异常", null)))

        assertTrue(isVisibleHomeUpdateState(true, AppUpdateUiState.Available(info)))
        assertTrue(isVisibleHomeUpdateState(true, AppUpdateUiState.Downloading(info, 10L, 100L)))
        assertTrue(isVisibleHomeUpdateState(true, AppUpdateUiState.Verifying(info)))
        assertTrue(isVisibleHomeUpdateState(true, AppUpdateUiState.PermissionRequired(info)))
        assertTrue(isVisibleHomeUpdateState(true, AppUpdateUiState.ReadyToInstall(info)))
        assertTrue(isVisibleHomeUpdateState(true, AppUpdateUiState.Error("下载失败", info)))
    }

    @Test
    fun formatUpdateBytesProducesReadableUnitsWithAsciiDigits() {
        assertEquals("0 B", formatUpdateBytes(-10L))
        assertEquals("512 B", formatUpdateBytes(512L))
        assertEquals("1.5 KB", formatUpdateBytes(1536L))
        assertEquals("2.0 MB", formatUpdateBytes(2L * 1024L * 1024L))
    }

    private fun sampleUpdateInfo(): AvailableUpdateInfo = AvailableUpdateInfo(
        version = "0.3.0",
        tagName = "v0.3.0",
        releaseNotes = "性能改进与问题修复",
        assetName = "PhotoSend-0.3.0-android-direct.apk",
        assetSizeBytes = 10_485_760L,
        expectedSha256 = "0".repeat(64),
    )

    private fun eligibleTarget(): Target = Target(
        id = "target-1",
        name = "Test Receiver",
        lanHost = "192.168.1.20",
        tailscaleHost = "100.64.0.10",
        port = 8080,
        deviceId = "device-1",
        dayOneModeCompleted = true,
    )

    private fun createHarness(
        updateManager: AppUpdateManager,
        initialTargets: List<Target> = emptyList(),
    ): TestHarness {
        val repository = FakeTargetRepository(initialTargets)
        val syncStarter = FakeSyncStarter()
        val container = object : AppContainer {
            override val targetRepository: TargetRepository = repository
            override val syncCoordinator: SyncCoordinator = FakeSyncCoordinator()
            override val mediaScanner: MediaScanner = EmptyMediaScanner
            override val backgroundSyncScheduler: BackgroundSyncScheduler = object : BackgroundSyncScheduler {
                override fun syncSchedule(targets: List<Target>) = Unit
            }
            override val appUpdateManager: AppUpdateManager = updateManager
        }
        val harness = TestHarness(syncStarter = syncStarter)
        harness.viewModel = MainViewModel(
            appContainer = container,
            syncStarter = syncStarter,
            deviceNameProvider = { "TestDevice" },
            clockMs = { harness.nowMs },
        )
        return harness
    }

    private class TestHarness(
        var nowMs: Long = 1_000L,
        val syncStarter: FakeSyncStarter,
    ) {
        lateinit var viewModel: MainViewModel
    }

    private class FakeAppUpdateManager(
        supportsSelfUpdate: Boolean,
        initialState: AppUpdateUiState = if (supportsSelfUpdate) AppUpdateUiState.Idle else AppUpdateUiState.Unsupported,
    ) : AppUpdateManager {
        private val _state = MutableStateFlow(initialState)
        override val state: StateFlow<AppUpdateUiState> = _state.asStateFlow()
        override val supportsInAppSelfUpdate: Boolean = supportsSelfUpdate

        var checkIfDueCalls = 0
        var checkManuallyCalls = 0
        var downloadAndInstallCalls = 0
        var dismissCalls = 0
        var openPermissionSettingsCalls = 0
        var foregroundResumedCalls = 0

        fun emit(next: AppUpdateUiState) {
            _state.value = next
        }

        override suspend fun checkForUpdatesIfDue() {
            checkIfDueCalls += 1
        }

        override suspend fun checkForUpdatesManually() {
            checkManuallyCalls += 1
        }

        override suspend fun downloadAndInstall() {
            downloadAndInstallCalls += 1
        }

        override suspend fun dismissAvailableUpdate() {
            dismissCalls += 1
        }

        override fun openInstallPermissionSettings() {
            openPermissionSettingsCalls += 1
        }

        override fun onForegroundResumed() {
            foregroundResumedCalls += 1
        }
    }

    private class FakeSyncStarter : SyncStarter {
        var syncAllCalls = 0

        override fun startSyncTarget(targetId: String) = Unit

        override fun startSyncAll() {
            syncAllCalls += 1
        }
    }

    private class FakeTargetRepository(initial: List<Target>) : TargetRepository {
        private val _targets = MutableStateFlow(initial)
        override val targets: StateFlow<List<Target>> = _targets.asStateFlow()
        override val targetsLoaded: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

        override suspend fun getTarget(targetId: String): Target? =
            _targets.value.firstOrNull { it.id == targetId }

        override suspend fun upsertTarget(target: Target) {
            _targets.value = _targets.value.filterNot { it.id == target.id } + target
        }

        override suspend fun updateTarget(targetId: String, transform: (Target) -> Target): Target? {
            var updated: Target? = null
            _targets.value = _targets.value.map { current ->
                if (current.id == targetId) transform(current).also { updated = it } else current
            }
            return updated
        }

        override suspend fun deleteTarget(targetId: String) {
            _targets.value = _targets.value.filterNot { it.id == targetId }
        }
    }

    private class FakeSyncCoordinator : SyncCoordinator {
        override val progress: StateFlow<Map<String, SyncProgress>> =
            MutableStateFlow<Map<String, SyncProgress>>(emptyMap()).asStateFlow()

        override suspend fun pair(rawPayloadJson: String, deviceName: String): Result<Target> =
            Result.failure(UnsupportedOperationException())

        override suspend fun applyDayOneChoice(
            targetId: String,
            choice: DayOneChoice,
            selectedFolders: Set<String>?,
        ): SyncResult = SyncResult.Success(SyncSummary(targetId = targetId))

        override suspend fun enableFolderWithBaseline(
            targetId: String,
            relativeFolder: String,
        ): Result<Target> = Result.failure(UnsupportedOperationException())

        override suspend fun syncTarget(targetId: String): SyncResult =
            SyncResult.Success(SyncSummary(targetId = targetId))

        override suspend fun syncAllEligible(): Map<String, SyncResult> = emptyMap()

        override suspend fun deleteTarget(targetId: String) = Unit
    }

    private object EmptyMediaScanner : MediaScanner {
        override suspend fun scanIndex(
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaIndexEntry> = emptyList()

        override suspend fun probeAndPair(
            entries: List<MediaIndexEntry>,
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaCandidate> = emptyList()

        override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
    }
}
