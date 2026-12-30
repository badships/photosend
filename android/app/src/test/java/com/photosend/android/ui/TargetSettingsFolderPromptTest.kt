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
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TargetSettingsFolderPromptTest {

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
    fun nonEmptyUnselectedFolderOnLocalBaselineTargetOpensPromptWithoutMutatingTarget() {
        val target = baselineTarget(id = "target-a", usesLocalBaseline = true, baselineEntryCount = 10)
        val harness = createHarness(
            targets = listOf(target),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 5),
            ),
        )

        loadFoldersAndAwait(harness, target.id)
        harness.viewModel.toggleFolder(target.id, "DCIM//Screenshots/", selected = true)

        val prompt = harness.viewModel.settingsState.value.pendingFolderPrompt
        assertNotNull(prompt)
        assertEquals(target.id, prompt!!.targetId)
        assertEquals("DCIM/Screenshots", prompt.folder.relativePath)
        assertEquals(5, prompt.folder.itemCount)
        assertNull(harness.viewModel.settingsState.value.folderActionError)
        assertFalse(harness.viewModel.settingsState.value.isApplyingFolderChoice)
        assertEquals(setOf("DCIM/Camera"), harness.targetRepository.targets.value.first().selectedFolders)
        assertTrue(harness.coordinator.enableFolderCalls.isEmpty())
    }

    @Test
    fun confirmNewOnlyCallsEnableFolderWithBaselineAndClearsPromptOnSuccess() {
        val target = baselineTarget(id = "target-a", usesLocalBaseline = true, baselineEntryCount = 10)
        val harness = createHarness(
            targets = listOf(target),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("Pictures/Downloads", "Downloads", itemCount = 7),
            ),
        )
        harness.coordinator.enableFolderHandler = { targetId, folder ->
            val updated = harness.targetRepository.updateTarget(targetId) { current ->
                current.copy(
                    selectedFolders = current.selectedFolders + folder,
                    baselineEntryCount = current.baselineEntryCount + 7,
                )
            }!!
            Result.success(updated)
        }

        loadFoldersAndAwait(harness, target.id)
        harness.viewModel.toggleFolder(target.id, "Pictures/Downloads", selected = true)
        harness.viewModel.confirmPendingFolderPrompt(FolderEnableChoice.NEW_ONLY)

        awaitCondition("enableFolderWithBaseline should complete and clear prompt") {
            harness.coordinator.enableFolderCalls.size == 1 &&
                !harness.viewModel.settingsState.value.isApplyingFolderChoice &&
                harness.viewModel.settingsState.value.pendingFolderPrompt == null
        }

        assertEquals(listOf(target.id to "Pictures/Downloads"), harness.coordinator.enableFolderCalls)
        assertNull(harness.viewModel.settingsState.value.folderActionError)
        val updated = harness.targetRepository.targets.value.first()
        assertTrue("Pictures/Downloads" in updated.selectedFolders)
        assertEquals(17, updated.baselineEntryCount)
    }

    @Test
    fun confirmNewOnlyFailureKeepsFolderUncheckedAndShowsSanitizedError() {
        val target = baselineTarget(id = "target-a", usesLocalBaseline = true, baselineEntryCount = 10)
        val harness = createHarness(
            targets = listOf(target),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 4),
            ),
        )
        harness.coordinator.enableFolderHandler = { _, _ ->
            Result.failure(
                IllegalStateException(
                    """Baseline corrupted for Bearer super-secret-token and "device_token":"tok-123"""",
                ),
            )
        }

        loadFoldersAndAwait(harness, target.id)
        harness.viewModel.toggleFolder(target.id, "DCIM/Screenshots", selected = true)
        harness.viewModel.confirmPendingFolderPrompt(FolderEnableChoice.NEW_ONLY)

        awaitCondition("failure should populate sanitized folderActionError") {
            !harness.viewModel.settingsState.value.isApplyingFolderChoice &&
                harness.viewModel.settingsState.value.folderActionError != null
        }

        val state = harness.viewModel.settingsState.value
        assertNotNull(state.pendingFolderPrompt)
        assertTrue(state.folderActionError!!.contains("Bearer [REDACTED]"))
        assertTrue(state.folderActionError!!.contains(""""device_token":"[REDACTED]""""))
        assertFalse(state.folderActionError!!.contains("super-secret-token"))
        assertFalse(state.folderActionError!!.contains("tok-123"))
        assertFalse("DCIM/Screenshots" in harness.targetRepository.targets.value.first().selectedFolders)

        harness.viewModel.dismissPendingFolderPrompt()
        assertNull(harness.viewModel.settingsState.value.pendingFolderPrompt)
        assertNull(harness.viewModel.settingsState.value.folderActionError)
    }

    @Test
    fun confirmIncludeExistingUpdatesSelectedFoldersWithoutCallingBaseline() {
        val target = baselineTarget(id = "target-a", usesLocalBaseline = true, baselineEntryCount = 10)
        val harness = createHarness(
            targets = listOf(target),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 9),
            ),
        )

        loadFoldersAndAwait(harness, target.id)
        harness.viewModel.toggleFolder(target.id, "DCIM/Screenshots", selected = true)
        harness.viewModel.confirmPendingFolderPrompt(FolderEnableChoice.INCLUDE_EXISTING)

        awaitCondition("INCLUDE_EXISTING should add folder and clear prompt") {
            !harness.viewModel.settingsState.value.isApplyingFolderChoice &&
                harness.viewModel.settingsState.value.pendingFolderPrompt == null &&
                "DCIM/Screenshots" in harness.targetRepository.targets.value.first().selectedFolders
        }

        assertTrue(harness.coordinator.enableFolderCalls.isEmpty())
        assertEquals(10, harness.targetRepository.targets.value.first().baselineEntryCount)
        assertNull(harness.viewModel.settingsState.value.folderActionError)
    }

    @Test
    fun dismissPendingFolderPromptCancelsWithoutMutatingTargetOrCallingBaseline() {
        val target = baselineTarget(id = "target-a", usesLocalBaseline = true, baselineEntryCount = 10)
        val harness = createHarness(
            targets = listOf(target),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 3),
            ),
        )

        loadFoldersAndAwait(harness, target.id)
        harness.viewModel.toggleFolder(target.id, "DCIM/Screenshots", selected = true)
        assertNotNull(harness.viewModel.settingsState.value.pendingFolderPrompt)

        harness.viewModel.dismissPendingFolderPrompt()

        assertNull(harness.viewModel.settingsState.value.pendingFolderPrompt)
        assertNull(harness.viewModel.settingsState.value.folderActionError)
        assertEquals(setOf("DCIM/Camera"), harness.targetRepository.targets.value.first().selectedFolders)
        assertTrue(harness.coordinator.enableFolderCalls.isEmpty())
    }

    @Test
    fun emptyFolderUncheckAlreadySelectedAndNonBaselineTargetApplyDirectlyWithoutPrompt() {
        val baseline = baselineTarget(
            id = "target-baseline",
            usesLocalBaseline = true,
            baselineEntryCount = 10,
            selectedFolders = setOf("DCIM/Camera", "DCIM/Keep"),
        )
        val fullSync = baselineTarget(
            id = "target-full",
            usesLocalBaseline = false,
            baselineEntryCount = 0,
            selectedFolders = setOf("DCIM/Camera"),
        )
        val harness = createHarness(
            targets = listOf(baseline, fullSync),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Empty", "Empty", itemCount = 0),
                MediaFolderInfo("DCIM/Keep", "Keep", itemCount = 8),
                MediaFolderInfo("DCIM/Extra", "Extra", itemCount = 6),
            ),
        )

        loadFoldersAndAwait(harness, baseline.id)

        // Empty folder on local baseline target -> zero prompt, enabled directly.
        harness.viewModel.toggleFolder(baseline.id, "DCIM/Empty", selected = true)
        assertNull(harness.viewModel.settingsState.value.pendingFolderPrompt)
        awaitCondition("empty folder should be added") {
            "DCIM/Empty" in harness.targetRepository.targets.value.first { it.id == baseline.id }.selectedFolders
        }

        // Re-checking already selected non-empty folder -> zero prompt.
        harness.viewModel.toggleFolder(baseline.id, "DCIM/Keep", selected = true)
        assertNull(harness.viewModel.settingsState.value.pendingFolderPrompt)

        // Unchecking non-empty folder -> zero prompt, removed directly.
        harness.viewModel.toggleFolder(baseline.id, "DCIM/Keep", selected = false)
        assertNull(harness.viewModel.settingsState.value.pendingFolderPrompt)
        awaitCondition("unchecked folder should be removed") {
            "DCIM/Keep" !in harness.targetRepository.targets.value.first { it.id == baseline.id }.selectedFolders
        }

        // Non-baseline target checking non-empty folder -> zero prompt, added directly.
        loadFoldersAndAwait(harness, fullSync.id)
        harness.viewModel.toggleFolder(fullSync.id, "DCIM/Extra", selected = true)
        assertNull(harness.viewModel.settingsState.value.pendingFolderPrompt)
        awaitCondition("full sync target folder should be added") {
            "DCIM/Extra" in harness.targetRepository.targets.value.first { it.id == fullSync.id }.selectedFolders
        }

        assertTrue(harness.coordinator.enableFolderCalls.isEmpty())
    }

    @Test
    fun inFlightSubmissionBlocksReentryDismissAndSameTargetRefresh() {
        val target = baselineTarget(id = "target-a", usesLocalBaseline = true, baselineEntryCount = 10)
        val deferred = CompletableDeferred<Result<Target>>()
        val harness = createHarness(
            targets = listOf(target),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 5),
                MediaFolderInfo("DCIM/Other", "Other", itemCount = 2),
            ),
        )
        harness.coordinator.enableFolderHandler = { _, _ -> deferred.await() }

        loadFoldersAndAwait(harness, target.id)
        harness.viewModel.toggleFolder(target.id, "DCIM/Screenshots", selected = true)
        harness.viewModel.confirmPendingFolderPrompt(FolderEnableChoice.NEW_ONLY)
        testDispatcher.scheduler.runCurrent()

        assertTrue(harness.viewModel.settingsState.value.isApplyingFolderChoice)
        awaitCondition("first enableFolderWithBaseline call should start") {
            harness.coordinator.enableFolderCalls.size == 1
        }

        // Re-entry, dismiss, toggle, and same-target refresh must all be ignored while submitting.
        harness.viewModel.confirmPendingFolderPrompt(FolderEnableChoice.INCLUDE_EXISTING)
        harness.viewModel.dismissPendingFolderPrompt()
        harness.viewModel.toggleFolder(target.id, "DCIM/Other", selected = true)
        harness.viewModel.loadFoldersForTarget(target.id)
        testDispatcher.scheduler.runCurrent()

        assertEquals(1, harness.coordinator.enableFolderCalls.size)
        assertTrue(harness.viewModel.settingsState.value.isApplyingFolderChoice)
        assertEquals("DCIM/Screenshots", harness.viewModel.settingsState.value.pendingFolderPrompt?.folder?.relativePath)

        deferred.complete(
            Result.success(
                target.copy(
                    selectedFolders = target.selectedFolders + "DCIM/Screenshots",
                    baselineEntryCount = 15,
                ),
            ),
        )

        awaitCondition("completing deferred should finish submission") {
            !harness.viewModel.settingsState.value.isApplyingFolderChoice &&
                harness.viewModel.settingsState.value.pendingFolderPrompt == null
        }
    }

    @Test
    fun switchingTargetClearsPromptStateAndIgnoresStaleCompletionError() {
        val targetA = baselineTarget(id = "target-a", usesLocalBaseline = true, baselineEntryCount = 10)
        val targetB = baselineTarget(id = "target-b", usesLocalBaseline = true, baselineEntryCount = 2)
        val deferred = CompletableDeferred<Result<Target>>()
        val harness = createHarness(
            targets = listOf(targetA, targetB),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 5),
            ),
        )
        harness.coordinator.enableFolderHandler = { _, _ -> deferred.await() }

        loadFoldersAndAwait(harness, targetA.id)
        harness.viewModel.toggleFolder(targetA.id, "DCIM/Screenshots", selected = true)
        harness.viewModel.confirmPendingFolderPrompt(FolderEnableChoice.NEW_ONLY)
        testDispatcher.scheduler.runCurrent()
        awaitCondition("target-a baseline call should start") {
            harness.coordinator.enableFolderCalls.size == 1
        }

        // Switch to target-b while target-a is still submitting.
        loadFoldersAndAwait(harness, targetB.id)
        val switchedState = harness.viewModel.settingsState.value
        assertEquals(targetB.id, switchedState.targetId)
        assertNull(switchedState.pendingFolderPrompt)
        assertFalse(switchedState.isApplyingFolderChoice)
        assertNull(switchedState.folderActionError)

        // Late failure from target-a must not leak into target-b state.
        deferred.complete(Result.failure(IllegalStateException("stale failure")))
        Thread.sleep(50L)
        testDispatcher.scheduler.advanceUntilIdle()

        val finalState = harness.viewModel.settingsState.value
        assertEquals(targetB.id, finalState.targetId)
        assertNull(finalState.pendingFolderPrompt)
        assertFalse(finalState.isApplyingFolderChoice)
        assertNull(finalState.folderActionError)
    }

    @Test
    fun folderCacheHitsWithinTtlExpiresAtBoundaryAndInvalidatesOnClockRollback() {
        val target = baselineTarget(id = "target-cache", usesLocalBaseline = true, baselineEntryCount = 10)
        var nowMs = 10_000L
        val harness = createHarness(
            targets = listOf(target),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 5),
            ),
            clockMs = { nowMs },
        )

        loadFoldersAndAwait(harness, target.id)
        assertEquals(1, harness.scanner.listFoldersCalls)

        // Within TTL (+59_999 ms): cache hit, zero extra scan, zero loading state flicker.
        nowMs = 10_000L + MainViewModel.DEFAULT_FOLDER_CACHE_TTL_MS - 1L
        harness.viewModel.loadFoldersForTarget(target.id, forceRefresh = false)
        assertFalse(harness.viewModel.settingsState.value.isLoadingFolders)
        assertEquals(1, harness.scanner.listFoldersCalls)

        // Exact TTL boundary (+60_000 ms): cache expired, must rescan.
        nowMs = 10_000L + MainViewModel.DEFAULT_FOLDER_CACHE_TTL_MS
        loadFoldersAndAwait(harness, target.id)
        assertEquals(2, harness.scanner.listFoldersCalls)

        // Clock rollback (nowMs < cachedAt): must invalidate cache and rescan.
        nowMs = 5_000L
        loadFoldersAndAwait(harness, target.id)
        assertEquals(3, harness.scanner.listFoldersCalls)

        // Explicit forceRefresh = true within TTL: must rescan.
        nowMs = 5_500L
        harness.viewModel.loadFoldersForTarget(target.id, forceRefresh = true)
        awaitCondition("forceRefresh should complete") {
            !harness.viewModel.settingsState.value.isLoadingFolders && harness.scanner.listFoldersCalls == 4
        }
    }

    @Test
    fun folderItemsMapSelectedAndDefaultFlagsAndSyncWithTargetsUpdates() {
        val target = baselineTarget(
            id = "target-items",
            usesLocalBaseline = false,
            baselineEntryCount = 0,
            selectedFolders = setOf("DCIM/Camera"),
        )
        val harness = createHarness(
            targets = listOf(target),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 5),
            ),
        )

        loadFoldersAndAwait(harness, target.id)
        assertEquals(
            listOf(
                FolderOptionItem(
                    relativePath = "DCIM/Camera",
                    displayName = "Camera",
                    itemCount = 10,
                    selected = true,
                    isDefault = true,
                ),
                FolderOptionItem(
                    relativePath = "DCIM/Screenshots",
                    displayName = "Screenshots",
                    itemCount = 5,
                    selected = false,
                    isDefault = false,
                ),
            ),
            harness.viewModel.settingsState.value.folderItems,
        )

        harness.viewModel.toggleFolder(target.id, "DCIM/Screenshots", selected = true)
        awaitCondition("folderItems should reflect newly selected folder") {
            harness.viewModel.settingsState.value.folderItems
                .firstOrNull { it.relativePath == "DCIM/Screenshots" }
                ?.selected == true
        }
    }

    private fun loadFoldersAndAwait(harness: TestHarness, targetId: String) {
        harness.viewModel.loadFoldersForTarget(targetId)
        awaitCondition("folders should load for $targetId") {
            val state = harness.viewModel.settingsState.value
            state.targetId == targetId && !state.isLoadingFolders
        }
    }

    private fun awaitCondition(message: String, timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            if (predicate()) return
            Thread.sleep(10L)
        }
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(message, predicate())
    }

    private fun createHarness(
        targets: List<Target>,
        folders: List<MediaFolderInfo>,
        clockMs: () -> Long = { 0L },
    ): TestHarness {
        val repository = FakeTargetRepository(targets)
        val coordinator = FakeSyncCoordinator()
        val scanner = FakeMediaScanner(folders)
        val container = object : AppContainer {
            override val targetRepository: TargetRepository = repository
            override val syncCoordinator: SyncCoordinator = coordinator
            override val mediaScanner: MediaScanner = scanner
            override val backgroundSyncScheduler: BackgroundSyncScheduler = object : BackgroundSyncScheduler {
                override fun syncSchedule(targets: List<Target>) = Unit
            }
        }
        val syncStarter = object : SyncStarter {
            override fun startSyncTarget(targetId: String) = Unit
            override fun startSyncAll() = Unit
        }
        val viewModel = MainViewModel(
            appContainer = container,
            syncStarter = syncStarter,
            deviceNameProvider = { "TestDevice" },
            clockMs = clockMs,
        )
        return TestHarness(repository, coordinator, scanner, viewModel)
    }

    private fun baselineTarget(
        id: String,
        usesLocalBaseline: Boolean,
        baselineEntryCount: Int,
        selectedFolders: Set<String> = setOf("DCIM/Camera"),
    ): Target = Target(
        id = id,
        name = "Receiver $id",
        lanHost = "192.168.1.20",
        tailscaleHost = "100.64.0.10",
        port = 8080,
        deviceId = "device-$id",
        dayOneModeCompleted = true,
        usesLocalBaseline = usesLocalBaseline,
        baselineEntryCount = baselineEntryCount,
        selectedFolders = selectedFolders,
    )

    private class TestHarness(
        val targetRepository: FakeTargetRepository,
        val coordinator: FakeSyncCoordinator,
        val scanner: FakeMediaScanner,
        val viewModel: MainViewModel,
    )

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
                if (current.id == targetId) {
                    transform(current).also { updated = it }
                } else {
                    current
                }
            }
            return updated
        }

        override suspend fun deleteTarget(targetId: String) {
            _targets.value = _targets.value.filterNot { it.id == targetId }
        }
    }

    private class FakeSyncCoordinator : SyncCoordinator {
        private val _progress = MutableStateFlow<Map<String, SyncProgress>>(emptyMap())
        override val progress: StateFlow<Map<String, SyncProgress>> = _progress.asStateFlow()

        val enableFolderCalls = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        var enableFolderHandler: suspend (String, String) -> Result<Target> = { _, _ ->
            Result.failure(UnsupportedOperationException())
        }

        override suspend fun pair(rawPayloadJson: String, deviceName: String): Result<Target> =
            Result.failure(UnsupportedOperationException())

        override suspend fun applyDayOneChoice(
            targetId: String,
            choice: DayOneChoice,
            selectedFolders: Set<String>?,
        ): SyncResult =
            SyncResult.Success(SyncSummary(targetId = targetId))

        override suspend fun enableFolderWithBaseline(
            targetId: String,
            relativeFolder: String,
        ): Result<Target> {
            enableFolderCalls.add(targetId to relativeFolder)
            return enableFolderHandler(targetId, relativeFolder)
        }

        override suspend fun syncTarget(targetId: String): SyncResult =
            SyncResult.Success(SyncSummary(targetId = targetId))

        override suspend fun syncAllEligible(): Map<String, SyncResult> = emptyMap()

        override suspend fun deleteTarget(targetId: String) = Unit
    }

    private class FakeMediaScanner(
        private val folders: List<MediaFolderInfo>,
    ) : MediaScanner {
        @Volatile
        var listFoldersCalls: Int = 0

        override suspend fun scanIndex(
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaIndexEntry> = emptyList()

        override suspend fun probeAndPair(
            entries: List<MediaIndexEntry>,
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaCandidate> = emptyList()

        override suspend fun listFolders(): List<MediaFolderInfo> {
            listFoldersCalls += 1
            return folders
        }
    }
}
