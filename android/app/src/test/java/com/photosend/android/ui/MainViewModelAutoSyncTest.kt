package com.photosend.android.ui

import com.photosend.android.model.AppContainer
import com.photosend.android.model.BackgroundSyncScheduler
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.MediaIndexEntry
import com.photosend.android.model.MediaScanner
import com.photosend.android.model.SyncCoordinator
import com.photosend.android.model.SyncPhase
import com.photosend.android.model.SyncProgress
import com.photosend.android.model.SyncResult
import com.photosend.android.model.SyncSummary
import com.photosend.android.model.Target
import com.photosend.android.model.TargetRepository
import com.photosend.android.service.SyncRequest
import com.photosend.android.service.SyncRequestQueue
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelAutoSyncTest {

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
    fun firstForegroundResumeAtZeroClockTriggersSyncAll() {
        val harness = createHarness(
            initialClockMs = 0L,
            initialTargets = listOf(eligibleTarget()),
        )

        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)

        assertEquals(1, harness.syncStarter.syncAllCalls)
    }

    @Test
    fun foregroundResumeRetriggersOnceCooldownExpires() {
        val harness = createHarness(
            initialClockMs = 0L,
            initialTargets = listOf(eligibleTarget()),
        )

        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)

        // Exact cooldown boundary (== 10_000 ms) must allow re-trigger.
        harness.nowMs = MainViewModel.DEFAULT_AUTO_SYNC_COOLDOWN_MS
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(2, harness.syncStarter.syncAllCalls)

        // Beyond cooldown (> 10_000 ms) must also re-trigger.
        harness.nowMs += MainViewModel.DEFAULT_AUTO_SYNC_COOLDOWN_MS + 500L
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(3, harness.syncStarter.syncAllCalls)
    }

    @Test
    fun clockRollbackDoesNotLockOutAutoSync() {
        val harness = createHarness(
            initialClockMs = 20_000L,
            initialTargets = listOf(eligibleTarget()),
        )

        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)

        // Clock moves backwards relative to previous trigger timestamp.
        harness.nowMs = 5_000L
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(2, harness.syncStarter.syncAllCalls)

        // Cooldown is now anchored to the new rolled-back timestamp.
        harness.nowMs = 5_000L + MainViewModel.DEFAULT_AUTO_SYNC_COOLDOWN_MS - 1L
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(2, harness.syncStarter.syncAllCalls)

        harness.nowMs = 5_000L + MainViewModel.DEFAULT_AUTO_SYNC_COOLDOWN_MS
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(3, harness.syncStarter.syncAllCalls)
    }

    @Test
    fun foregroundResumeWithinCooldownIsDebounced() {
        val harness = createHarness(
            initialClockMs = 1_000L,
            initialTargets = listOf(eligibleTarget()),
        )

        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)

        harness.nowMs = 1_000L // +0 ms
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)

        harness.nowMs = 6_000L // +5_000 ms
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)

        harness.nowMs = 10_999L // +9_999 ms
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)

        harness.nowMs = 11_000L // +10_000 ms
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(2, harness.syncStarter.syncAllCalls)
    }

    @Test
    fun activeSyncPhasesBlockAutoSyncWithoutConsumingCooldown() {
        val activePhases = listOf(
            SyncPhase.PROBING,
            SyncPhase.SCANNING,
            SyncPhase.BASELINING,
            SyncPhase.CHECKING,
            SyncPhase.UPLOADING,
        )

        for (phase in activePhases) {
            val target = eligibleTarget(id = "target-a")
            val harness = createHarness(
                initialClockMs = 0L,
                initialTargets = listOf(target),
            )
            harness.coordinator.setProgress(
                mapOf(target.id to SyncProgress(targetId = target.id, phase = phase)),
            )

            harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
            assertEquals("Phase $phase must block auto-sync", 0, harness.syncStarter.syncAllCalls)

            // Transition to terminal state at the exact same timestamp: must trigger immediately.
            val terminalPhase = if (phase == SyncPhase.UPLOADING) SyncPhase.FAILED else SyncPhase.COMPLETED
            harness.coordinator.setProgress(
                mapOf(target.id to SyncProgress(targetId = target.id, phase = terminalPhase)),
            )
            harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
            assertEquals(
                "Transition from $phase to $terminalPhase must allow immediate trigger",
                1,
                harness.syncStarter.syncAllCalls,
            )
        }
    }

    @Test
    fun activePhaseOnAnyTargetBlocksAutoSyncWhileOtherTargetIsTerminal() {
        val targetA = eligibleTarget(id = "target-a", lanHost = "192.168.1.20")
        val targetB = eligibleTarget(id = "target-b", lanHost = "100.64.0.10")
        val harness = createHarness(
            initialClockMs = 50_000L,
            initialTargets = listOf(targetA, targetB),
        )

        harness.coordinator.setProgress(
            mapOf(
                targetA.id to SyncProgress(targetId = targetA.id, phase = SyncPhase.COMPLETED),
                targetB.id to SyncProgress(targetId = targetB.id, phase = SyncPhase.UPLOADING),
            ),
        )
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(0, harness.syncStarter.syncAllCalls)

        harness.coordinator.setProgress(
            mapOf(
                targetA.id to SyncProgress(targetId = targetA.id, phase = SyncPhase.COMPLETED),
                targetB.id to SyncProgress(targetId = targetB.id, phase = SyncPhase.FAILED),
            ),
        )
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)
    }

    @Test
    fun missingPermissionsSkipWithoutConsumingCooldown() {
        val harness = createHarness(
            initialClockMs = 1_000L,
            initialTargets = listOf(eligibleTarget()),
        )

        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = false)
        assertEquals(0, harness.syncStarter.syncAllCalls)

        // Same timestamp after granting permissions must trigger immediately.
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)
    }

    @Test
    fun noEligibleTargetsSkipWithoutConsumingCooldown() {
        val harness = createHarness(
            initialClockMs = 1_000L,
            initialTargets = emptyList(),
        )

        // Cold start before DataStore emits any targets.
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(0, harness.syncStarter.syncAllCalls)

        // Only an unconfigured Day-1 target exists.
        val pendingTarget = eligibleTarget(id = "target-pending", dayOneCompleted = false)
        harness.targetRepository.setTargets(listOf(pendingTarget))
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(0, harness.syncStarter.syncAllCalls)

        // Same timestamp once target completes Day-1 setup must trigger immediately.
        harness.targetRepository.setTargets(listOf(pendingTarget.copy(dayOneModeCompleted = true)))
        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)
    }

    @Test
    fun manualSyncCallsBypassAutoSyncCooldown() {
        val target = eligibleTarget(id = "target-manual", lanHost = "127.0.0.1")
        val harness = createHarness(
            initialClockMs = 1_000L,
            initialTargets = listOf(target),
        )

        harness.viewModel.onForegroundResumed(hasCoreMediaPermissions = true)
        assertEquals(1, harness.syncStarter.syncAllCalls)

        harness.nowMs = 1_100L
        harness.viewModel.syncAllEligible()
        harness.viewModel.syncTarget(target.id)

        assertEquals(2, harness.syncStarter.syncAllCalls)
        assertEquals(listOf(target.id), harness.syncStarter.syncTargetCalls)
    }

    @Test
    fun syncRequestQueueDeduplicatesInFlightAndQueuedAllEligible() {
        val queue = SyncRequestQueue()

        // First AllEligible enqueues and becomes in-flight.
        assertTrue(queue.enqueue(SyncRequest.AllEligible))
        assertEquals(SyncRequest.AllEligible, queue.pollNext())

        // Redundant AllEligible while another AllEligible is in-flight is rejected.
        assertFalse(queue.enqueue(SyncRequest.AllEligible))
        assertTrue(queue.isEmpty)

        // SingleTarget is NOT blocked while AllEligible is in-flight.
        assertTrue(queue.enqueue(SyncRequest.SingleTarget("target-a")))
        // Once SingleTarget is queued, AllEligible can be queued once.
        assertFalse(queue.enqueue(SyncRequest.AllEligible)) // still rejected due to in-flight AllEligible

        // Finish in-flight AllEligible; now SingleTarget becomes in-flight.
        queue.finishInFlight()
        assertEquals(SyncRequest.SingleTarget("target-a"), queue.pollNext())

        // Queuing AllEligible succeeds once while SingleTarget is in-flight; duplicate is rejected.
        assertTrue(queue.enqueue(SyncRequest.AllEligible))
        assertFalse(queue.enqueue(SyncRequest.AllEligible))

        // Another SingleTarget is still allowed behind the queued AllEligible.
        assertTrue(queue.enqueue(SyncRequest.SingleTarget("target-b")))

        // Poll order preserved: AllEligible then SingleTarget("target-b").
        queue.finishInFlight()
        assertEquals(SyncRequest.AllEligible, queue.pollNext())
        assertFalse(queue.enqueue(SyncRequest.AllEligible))

        queue.finishInFlight()
        assertEquals(SyncRequest.SingleTarget("target-b"), queue.pollNext())

        queue.finishInFlight()
        assertNull(queue.pollNext())

        // After full drain and finishInFlight, AllEligible may be enqueued again.
        assertTrue(queue.enqueue(SyncRequest.AllEligible))
        assertFalse(queue.isEmpty)
    }

    private fun createHarness(
        initialClockMs: Long,
        initialTargets: List<Target>,
    ): TestHarness {
        val repository = FakeTargetRepository(initialTargets)
        val coordinator = FakeSyncCoordinator()
        val syncStarter = FakeSyncStarter()
        val container = FakeAppContainer(
            targetRepository = repository,
            syncCoordinator = coordinator,
        )
        val harness = TestHarness(
            nowMs = initialClockMs,
            targetRepository = repository,
            coordinator = coordinator,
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

    private fun eligibleTarget(
        id: String = "target-1",
        lanHost: String = "192.168.1.20",
        tailscaleHost: String? = "100.64.0.10",
        dayOneCompleted: Boolean = true,
    ): Target = Target(
        id = id,
        name = "Test Receiver",
        lanHost = lanHost,
        tailscaleHost = tailscaleHost,
        port = 8080,
        deviceId = "device-1",
        dayOneModeCompleted = dayOneCompleted,
    )

    private class TestHarness(
        var nowMs: Long,
        val targetRepository: FakeTargetRepository,
        val coordinator: FakeSyncCoordinator,
        val syncStarter: FakeSyncStarter,
    ) {
        lateinit var viewModel: MainViewModel
    }

    private class FakeSyncStarter : SyncStarter {
        var syncAllCalls: Int = 0
        val syncTargetCalls = mutableListOf<String>()

        override fun startSyncTarget(targetId: String) {
            syncTargetCalls.add(targetId)
        }

        override fun startSyncAll() {
            syncAllCalls += 1
        }
    }

    private class FakeTargetRepository(initial: List<Target>) : TargetRepository {
        private val _targets = MutableStateFlow(initial)
        override val targets: StateFlow<List<Target>> = _targets.asStateFlow()
        override val targetsLoaded: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

        fun setTargets(list: List<Target>) {
            _targets.value = list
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

        fun setProgress(map: Map<String, SyncProgress>) {
            _progress.value = map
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
        ): Result<Target> = Result.failure(UnsupportedOperationException())

        override suspend fun syncTarget(targetId: String): SyncResult =
            SyncResult.Success(SyncSummary(targetId = targetId))

        override suspend fun syncAllEligible(): Map<String, SyncResult> = emptyMap()

        override suspend fun deleteTarget(targetId: String) = Unit
    }

    private class FakeAppContainer(
        override val targetRepository: TargetRepository,
        override val syncCoordinator: SyncCoordinator,
    ) : AppContainer {
        override val mediaScanner: MediaScanner = object : MediaScanner {
            override suspend fun scanIndex(
                selectedFolders: Set<String>,
                skipRawDng: Boolean,
            ): List<MediaIndexEntry> = emptyList()

            override suspend fun probeAndPair(
                entries: List<MediaIndexEntry>,
                selectedFolders: Set<String>,
                skipRawDng: Boolean,
            ): List<MediaCandidate> = emptyList()

            override suspend fun scanCandidates(
                selectedFolders: Set<String>,
                skipRawDng: Boolean,
            ): List<MediaCandidate> = emptyList()

            override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
        }

        override val backgroundSyncScheduler: BackgroundSyncScheduler = object : BackgroundSyncScheduler {
            override fun syncSchedule(targets: List<Target>) = Unit
        }
    }
}
