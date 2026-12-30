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
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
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
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingAndDayOneFlowTest {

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
    fun resolveInitialStartRouteReturnsNullBeforeTargetsLoaded() {
        assertNull(resolveInitialStartRoute(targetsLoaded = false, targets = emptyList()))
        assertNull(resolveInitialStartRoute(targetsLoaded = false, targets = listOf(sampleTarget("t1"))))
    }

    @Test
    fun resolveInitialStartRouteReturnsOnboardingWhenLoadedAndEmpty() {
        assertEquals(
            PhotoSendRoutes.ONBOARDING,
            resolveInitialStartRoute(targetsLoaded = true, targets = emptyList()),
        )
    }

    @Test
    fun resolveInitialStartRouteReturnsHomeWhenLoadedAndNonEmpty() {
        assertEquals(
            PhotoSendRoutes.HOME,
            resolveInitialStartRoute(targetsLoaded = true, targets = listOf(sampleTarget("t1"))),
        )
    }

    @Test
    fun targetsLoadedExposesRepositoryState() {
        val harness = createHarness(
            initialTargets = emptyList(),
            initialTargetsLoaded = false,
        )

        assertFalse(harness.viewModel.targetsLoaded.value)
        harness.repository.setTargetsLoaded(true)
        assertTrue(harness.viewModel.targetsLoaded.value)
    }

    @Test
    fun dayOneNewOnlyWithMultipleFoldersDelegatesNormalizedSelectionAtomically() {
        val pending = sampleTarget("t-new", dayOneCompleted = false)
        val harness = createHarness(initialTargets = listOf(pending))

        harness.viewModel.applyDayOneChoice(
            targetId = pending.id,
            choice = DayOneChoice.NEW_ONLY,
            selectedFolders = setOf("DCIM/Camera", "DCIM//Screenshots/", " Pictures/Work/ "),
        )

        awaitCondition("NEW_ONLY choice should complete") {
            harness.coordinator.dayOneCalls.size == 1 && !harness.viewModel.dayOneState.value.isSubmitting
        }

        val call = harness.coordinator.dayOneCalls.single()
        assertEquals(pending.id, call.targetId)
        assertEquals(DayOneChoice.NEW_ONLY, call.choice)
        assertEquals(setOf("DCIM/Camera", "DCIM/Screenshots", "Pictures/Work"), call.selectedFolders)
        assertTrue(harness.syncStarter.syncTargetCalls.isEmpty())
        assertNull(harness.viewModel.dayOneState.value.errorMessage)
    }

    @Test
    fun dayOneNewOnlyFailureSurfacesSanitizedErrorAndAllowsRetry() {
        val pending = sampleTarget("t-retry", dayOneCompleted = false)
        val harness = createHarness(initialTargets = listOf(pending))
        val attempts = AtomicInteger(0)
        harness.coordinator.dayOneHandler = { targetId, _, _ ->
            if (attempts.incrementAndGet() == 1) {
                SyncResult.Failure("""IO error with Bearer top-secret and "device_token":"tok-99"""")
            } else {
                SyncResult.Success(SyncSummary(targetId = targetId))
            }
        }

        harness.viewModel.applyDayOneChoice(pending.id, DayOneChoice.NEW_ONLY, setOf("DCIM/Camera"))
        awaitCondition("first attempt should fail with sanitized error") {
            !harness.viewModel.dayOneState.value.isSubmitting &&
                harness.viewModel.dayOneState.value.errorMessage != null
        }

        val error = harness.viewModel.dayOneState.value.errorMessage!!
        assertTrue(error.contains("Bearer [REDACTED]"))
        assertTrue(error.contains(""""device_token":"[REDACTED]""""))
        assertFalse(error.contains("top-secret"))
        assertFalse(error.contains("tok-99"))

        harness.viewModel.applyDayOneChoice(pending.id, DayOneChoice.NEW_ONLY, setOf("DCIM/Camera"))
        awaitCondition("retry should succeed and clear error") {
            attempts.get() == 2 &&
                !harness.viewModel.dayOneState.value.isSubmitting &&
                harness.viewModel.dayOneState.value.errorMessage == null
        }
    }

    @Test
    fun dayOneAllExistingWithMultipleFoldersUpdatesTargetAtomicallyAndStartsSync() {
        val pending = sampleTarget("t-all", dayOneCompleted = false, lastError = "old error")
        val harness = createHarness(initialTargets = listOf(pending))

        harness.viewModel.applyDayOneChoice(
            targetId = pending.id,
            choice = DayOneChoice.ALL_EXISTING,
            selectedFolders = setOf("DCIM/Camera", "DCIM//Trips/"),
        )

        awaitCondition("ALL_EXISTING should update target and trigger sync") {
            harness.syncStarter.syncTargetCalls.size == 1 && !harness.viewModel.dayOneState.value.isSubmitting
        }

        assertTrue(harness.coordinator.dayOneCalls.isEmpty())
        assertEquals(listOf(pending.id), harness.syncStarter.syncTargetCalls)
        val updated = harness.repository.targets.value.single()
        assertTrue(updated.dayOneModeCompleted)
        assertNull(updated.lastError)
        assertEquals(setOf("DCIM/Camera", "DCIM/Trips"), updated.selectedFolders)
    }

    @Test
    fun dayOneRejectsEmptyOrBlankSelectedFoldersWithoutMutatingOrSyncing() {
        val pending = sampleTarget("t-empty", dayOneCompleted = false)
        val harness = createHarness(initialTargets = listOf(pending))

        val invalidSelections = listOf(emptySet(), setOf("", "   ", "/"))
        for (choice in DayOneChoice.entries) {
            for (selection in invalidSelections) {
                harness.viewModel.applyDayOneChoice(pending.id, choice, selection)
                assertEquals("请至少勾选 1 个同步目录", harness.viewModel.dayOneState.value.errorMessage)
                assertFalse(harness.viewModel.dayOneState.value.isSubmitting)
            }
        }

        assertTrue(harness.coordinator.dayOneCalls.isEmpty())
        assertTrue(harness.syncStarter.syncTargetCalls.isEmpty())
        assertFalse(harness.repository.targets.value.single().dayOneModeCompleted)
    }

    @Test
    fun secondTargetReusesDayOneFlowAndSettingsStillPromptForNewFolder() {
        val first = sampleTarget(
            id = "t-1",
            dayOneCompleted = true,
            usesLocalBaseline = true,
            selectedFolders = setOf("DCIM/Camera"),
        )
        val second = sampleTarget(
            id = "t-2",
            dayOneCompleted = false,
            usesLocalBaseline = false,
            selectedFolders = setOf("DCIM/Camera"),
        )
        val harness = createHarness(
            initialTargets = listOf(first, second),
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 12),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 5),
                MediaFolderInfo("Pictures/Trips", "Trips", itemCount = 8),
            ),
        )
        harness.coordinator.dayOneHandler = { targetId, _, selectedFolders ->
            val folders = selectedFolders ?: setOf("DCIM/Camera")
            harness.repository.updateTarget(targetId) {
                it.copy(
                    dayOneModeCompleted = true,
                    usesLocalBaseline = true,
                    baselineEntryCount = 17,
                    selectedFolders = folders,
                )
            }
            SyncResult.Success(SyncSummary(targetId = targetId))
        }

        val collectedPending = mutableListOf<String?>()
        val job = harness.viewModel.pendingDayOneTarget
            .onEach { collectedPending.add(it?.id) }
            .launchIn(kotlinx.coroutines.CoroutineScope(testDispatcher))
        try {
            testDispatcher.scheduler.runCurrent()
            assertEquals("t-2", harness.viewModel.pendingDayOneTarget.value?.id)

            harness.viewModel.applyDayOneChoice(
                targetId = second.id,
                choice = DayOneChoice.NEW_ONLY,
                selectedFolders = setOf("DCIM/Camera", "DCIM/Screenshots"),
            )
            awaitCondition("second target should complete Day-1") {
                harness.viewModel.pendingDayOneTarget.value == null
            }

            // Now in settings, enabling a previously unselected non-empty folder MUST still prompt.
            harness.viewModel.loadFoldersForTarget(second.id)
            awaitCondition("settings folders should load") {
                harness.viewModel.settingsState.value.targetId == second.id &&
                    !harness.viewModel.settingsState.value.isLoadingFolders
            }
            harness.viewModel.toggleFolder(second.id, "Pictures/Trips", selected = true)

            val prompt = harness.viewModel.settingsState.value.pendingFolderPrompt
            assertNotNull(prompt)
            assertEquals(second.id, prompt!!.targetId)
            assertEquals("Pictures/Trips", prompt.folder.relativePath)
            assertEquals(8, prompt.folder.itemCount)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun dayOneFolderLoadingShowsNonEmptyFoldersPlusGuaranteedCameraDefault() {
        val pending = sampleTarget("t-folders", dayOneCompleted = false)
        val harness = createHarness(
            initialTargets = listOf(pending),
            folders = listOf(
                MediaFolderInfo("DCIM/Empty", "Empty", itemCount = 0),
                MediaFolderInfo("Pictures/Trips", "Trips", itemCount = 12),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 5),
            ),
        )

        harness.viewModel.loadFoldersForDayOne(pending.id)
        awaitCondition("day-one folders should load") {
            !harness.viewModel.dayOneState.value.isLoadingFolders &&
                harness.viewModel.dayOneState.value.folderItems.isNotEmpty()
        }

        val items = harness.viewModel.dayOneState.value.folderItems
        assertEquals(
            listOf("DCIM/Camera", "DCIM/Screenshots", "Pictures/Trips"),
            items.map { it.relativePath },
        )
        assertTrue(items.first().isDefault)
        assertEquals(0, items.first().itemCount)
        assertEquals(5, items[1].itemCount)
        assertFalse(items[1].isDefault)
        assertEquals(12, items[2].itemCount)
    }

    @Test
    fun dayOneAndSettingsShareFolderCacheAndForceRefreshKeepsPreviousList() {
        val pending = sampleTarget("t-cache", dayOneCompleted = false)
        val deferredRefresh = CompletableDeferred<List<MediaFolderInfo>>()
        val harness = createHarness(
            initialTargets = listOf(pending),
            initialClockMs = 1_000L,
            folders = listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 4),
            ),
        )

        // Day-1 populates the cache.
        harness.viewModel.loadFoldersForDayOne(pending.id)
        awaitCondition("day-one scan should finish") {
            !harness.viewModel.dayOneState.value.isLoadingFolders &&
                harness.viewModel.dayOneState.value.folderItems.size == 2
        }
        assertEquals(1, harness.scanner.listFoldersCallCount.get())

        // Opening settings right away reuses cache with zero extra scan.
        harness.nowMs = 30_000L
        harness.viewModel.loadFoldersForTarget(pending.id, forceRefresh = false)
        assertFalse(harness.viewModel.settingsState.value.isLoadingFolders)
        assertEquals(1, harness.scanner.listFoldersCallCount.get())
        assertEquals(2, harness.viewModel.settingsState.value.folderItems.size)

        // Force refresh triggers scan while preserving existing folder items.
        harness.scanner.listFoldersHandler = { deferredRefresh.await() }
        harness.viewModel.loadFoldersForTarget(pending.id, forceRefresh = true)
        testDispatcher.scheduler.runCurrent()

        assertTrue(harness.viewModel.settingsState.value.isLoadingFolders)
        assertEquals(
            listOf("DCIM/Camera", "DCIM/Screenshots"),
            harness.viewModel.settingsState.value.folderItems.map { it.relativePath },
        )

        deferredRefresh.complete(
            listOf(
                MediaFolderInfo("DCIM/Camera", "Camera", itemCount = 10),
                MediaFolderInfo("DCIM/Screenshots", "Screenshots", itemCount = 4),
                MediaFolderInfo("Pictures/New", "New", itemCount = 3),
            ),
        )
        awaitCondition("force refresh should finish") {
            !harness.viewModel.settingsState.value.isLoadingFolders &&
                harness.viewModel.settingsState.value.folderItems.size == 3
        }
        assertEquals(2, harness.scanner.listFoldersCallCount.get())
    }

    @Test
    fun targetFlowIsolatesUpdatesPerTargetId() {
        val targetA = sampleTarget("t-a", dayOneCompleted = true)
        val targetB = sampleTarget("t-b", dayOneCompleted = true)
        val harness = createHarness(initialTargets = listOf(targetA, targetB))

        val emissions = mutableListOf<Target?>()
        val job = harness.viewModel.targetFlow(targetA.id)
            .onEach { emissions.add(it) }
            .launchIn(kotlinx.coroutines.CoroutineScope(testDispatcher))
        try {
            testDispatcher.scheduler.runCurrent()
            assertEquals(listOf(targetA), emissions)

            harness.repository.setTargets(
                listOf(targetA, targetB.copy(lastError = "network error", lastSyncedCount = 99)),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals("Unrelated target updates must not re-emit targetA", 1, emissions.size)

            val updatedA = targetA.copy(stripMotionPhotoVideo = true)
            harness.repository.setTargets(
                listOf(updatedA, targetB.copy(lastError = "network error", lastSyncedCount = 99)),
            )
            testDispatcher.scheduler.runCurrent()
            assertEquals(listOf(targetA, updatedA), emissions)
        } finally {
            job.cancel()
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
        initialTargets: List<Target>,
        initialTargetsLoaded: Boolean = true,
        initialClockMs: Long = 0L,
        folders: List<MediaFolderInfo> = emptyList(),
    ): TestHarness {
        val repository = FakeTargetRepository(initialTargets, initialTargetsLoaded)
        val coordinator = FakeSyncCoordinator()
        val scanner = FakeMediaScanner(folders)
        val syncStarter = FakeSyncStarter()
        val container = object : AppContainer {
            override val targetRepository: TargetRepository = repository
            override val syncCoordinator: SyncCoordinator = coordinator
            override val mediaScanner: MediaScanner = scanner
            override val backgroundSyncScheduler: BackgroundSyncScheduler = object : BackgroundSyncScheduler {
                override fun syncSchedule(targets: List<Target>) = Unit
            }
        }
        val harness = TestHarness(
            nowMs = initialClockMs,
            repository = repository,
            coordinator = coordinator,
            scanner = scanner,
            syncStarter = syncStarter,
        )
        harness.viewModel = MainViewModel(
            appContainer = container,
            syncStarter = syncStarter,
            deviceNameProvider = { "TestDevice" },
            clockMs = { harness.nowMs },
        )
        return harness
    }

    private fun sampleTarget(
        id: String,
        dayOneCompleted: Boolean = true,
        usesLocalBaseline: Boolean = false,
        selectedFolders: Set<String> = setOf("DCIM/Camera"),
        lastError: String? = null,
    ): Target = Target(
        id = id,
        name = "Receiver $id",
        lanHost = "192.168.1.20",
        tailscaleHost = "100.64.0.10",
        port = 47831,
        deviceId = "device-$id",
        dayOneModeCompleted = dayOneCompleted,
        usesLocalBaseline = usesLocalBaseline,
        selectedFolders = selectedFolders,
        lastError = lastError,
    )

    private data class DayOneCall(
        val targetId: String,
        val choice: DayOneChoice,
        val selectedFolders: Set<String>?,
    )

    private class TestHarness(
        var nowMs: Long,
        val repository: FakeTargetRepository,
        val coordinator: FakeSyncCoordinator,
        val scanner: FakeMediaScanner,
        val syncStarter: FakeSyncStarter,
    ) {
        lateinit var viewModel: MainViewModel
    }

    private class FakeSyncStarter : SyncStarter {
        val syncTargetCalls = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun startSyncTarget(targetId: String) {
            syncTargetCalls.add(targetId)
        }
        override fun startSyncAll() = Unit
    }

    private class FakeTargetRepository(
        initialTargets: List<Target>,
        initialLoaded: Boolean,
    ) : TargetRepository {
        private val _targets = MutableStateFlow(initialTargets)
        override val targets: StateFlow<List<Target>> = _targets.asStateFlow()

        private val _targetsLoaded = MutableStateFlow(initialLoaded)
        override val targetsLoaded: StateFlow<Boolean> = _targetsLoaded.asStateFlow()

        fun setTargets(list: List<Target>) {
            _targets.value = list
        }

        fun setTargetsLoaded(loaded: Boolean) {
            _targetsLoaded.value = loaded
        }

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

        val dayOneCalls = java.util.concurrent.CopyOnWriteArrayList<DayOneCall>()
        var dayOneHandler: suspend (String, DayOneChoice, Set<String>?) -> SyncResult = { targetId, _, _ ->
            SyncResult.Success(SyncSummary(targetId = targetId))
        }

        override suspend fun pair(rawPayloadJson: String, deviceName: String): Result<Target> =
            Result.failure(UnsupportedOperationException())

        override suspend fun applyDayOneChoice(
            targetId: String,
            choice: DayOneChoice,
            selectedFolders: Set<String>?,
        ): SyncResult {
            dayOneCalls.add(DayOneCall(targetId, choice, selectedFolders))
            return dayOneHandler(targetId, choice, selectedFolders)
        }

        override suspend fun enableFolderWithBaseline(
            targetId: String,
            relativeFolder: String,
        ): Result<Target> = Result.failure(UnsupportedOperationException())

        override suspend fun syncTarget(targetId: String): SyncResult =
            SyncResult.Success(SyncSummary(targetId = targetId))

        override suspend fun syncAllEligible(): Map<String, SyncResult> = emptyMap()

        override suspend fun deleteTarget(targetId: String) = Unit
    }

    private class FakeMediaScanner(
        initialFolders: List<MediaFolderInfo>,
    ) : MediaScanner {
        val listFoldersCallCount = AtomicInteger(0)
        var listFoldersHandler: suspend () -> List<MediaFolderInfo> = { initialFolders }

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
            listFoldersCallCount.incrementAndGet()
            return listFoldersHandler()
        }
    }
}
