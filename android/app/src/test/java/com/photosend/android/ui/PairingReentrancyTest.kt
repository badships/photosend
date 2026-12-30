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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class PairingReentrancyTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun qrScanGateRejectsBlankWithoutLockingAndTrimsAcceptedPayload() {
        val gate = QrScanGate()

        assertNull(gate.tryAccept(""))
        assertNull(gate.tryAccept("   \n\t  "))

        val payload = samplePayloadJson(port = 48321)
        assertEquals(payload, gate.tryAccept("  $payload\n"))
    }

    @Test
    fun qrScanGateBlocksConsecutiveFramesUntilReset() {
        val gate = QrScanGate()
        val first = samplePayloadJson(port = 48321)
        val second = samplePayloadJson(port = 48322)

        assertEquals(first, gate.tryAccept(first))
        assertNull(gate.tryAccept(first))
        assertNull(gate.tryAccept(second))

        gate.reset()

        assertEquals(second, gate.tryAccept(second))
        assertNull(gate.tryAccept(second))
    }

    @Test
    fun qrScanGateAllowsExactlyOneConcurrentCallerPerRound() {
        val gate = QrScanGate()
        val threadCount = 16
        val executor = Executors.newFixedThreadPool(threadCount)
        try {
            repeat(5) { round ->
                val ready = CountDownLatch(threadCount)
                val start = CountDownLatch(1)
                val done = CountDownLatch(threadCount)
                val accepted = CopyOnWriteArrayList<String>()

                repeat(threadCount) { idx ->
                    executor.execute {
                        ready.countDown()
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            val result = gate.tryAccept(samplePayloadJson(port = 48320 + round * 100 + idx))
                            if (result != null) {
                                accepted.add(result)
                            }
                        } finally {
                            done.countDown()
                        }
                    }
                }

                assertTrue(ready.await(5, TimeUnit.SECONDS))
                start.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertEquals("Round $round must accept exactly one frame", 1, accepted.size)

                gate.reset()
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun pairWithJsonIgnoresDuplicateSubmissionWhileSubmitting() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<Result<Target>>()
        val coordinator = ControlledSyncCoordinator { _, _ ->
            if (!firstStarted.isCompleted) {
                firstStarted.complete(Unit)
            }
            firstGate.await()
        }
        val viewModel = createViewModel(coordinator)

        val firstPayload = samplePayloadJson(port = 48321)
        val secondPayload = samplePayloadJson(port = 48322)

        viewModel.pairWithJson(firstPayload)
        assertTrue(viewModel.pairingState.value.isSubmitting)

        withTimeout(5_000) { firstStarted.await() }

        viewModel.pairWithJson(firstPayload)
        viewModel.pairWithJson(secondPayload)
        viewModel.pairWithJson("   ")

        assertTrue(viewModel.pairingState.value.isSubmitting)
        assertNull(viewModel.pairingState.value.errorMessage)
        assertEquals(1, coordinator.pairCallCount.get())

        val pairedTarget = sampleTarget(id = "target-living-room")
        firstGate.complete(Result.success(pairedTarget))

        val settled = withTimeout(5_000) {
            viewModel.pairingState.first { !it.isSubmitting }
        }
        assertEquals(pairedTarget.id, settled.pairedTargetId)
        assertEquals(1, coordinator.pairCallCount.get())
    }

    @Test
    fun pairWithJsonIgnoresDuplicateSubmissionWhilePairedTargetIdIsPending() = runBlocking {
        val coordinator = ControlledSyncCoordinator { _, _ ->
            Result.success(sampleTarget(id = "target-living-room"))
        }
        val viewModel = createViewModel(coordinator)

        viewModel.pairWithJson(samplePayloadJson(port = 48321))
        val pairedState = withTimeout(5_000) {
            viewModel.pairingState.first { it.pairedTargetId != null }
        }
        assertEquals("target-living-room", pairedState.pairedTargetId)
        assertFalse(pairedState.isSubmitting)
        assertEquals(1, coordinator.pairCallCount.get())

        viewModel.pairWithJson(samplePayloadJson(port = 48322))
        viewModel.pairWithJson("   ")

        assertEquals("target-living-room", viewModel.pairingState.value.pairedTargetId)
        assertNull(viewModel.pairingState.value.errorMessage)
        assertEquals(1, coordinator.pairCallCount.get())

        viewModel.consumePairedTargetId()
        assertNull(viewModel.pairingState.value.pairedTargetId)

        viewModel.pairWithJson(samplePayloadJson(port = 48323))
        val rePairedState = withTimeout(5_000) {
            viewModel.pairingState.first { it.pairedTargetId != null }
        }
        assertEquals("target-living-room", rePairedState.pairedTargetId)
        assertEquals(2, coordinator.pairCallCount.get())
    }

    @Test
    fun pairWithJsonAllowsRetryAfterFailure() = runBlocking {
        val coordinator = ControlledSyncCoordinator { _, _ ->
            if (coordinatorAttempt == 1) {
                Result.failure(IllegalStateException("network timeout"))
            } else {
                Result.success(sampleTarget(id = "target-living-room"))
            }
        }
        val viewModel = createViewModel(coordinator)

        viewModel.pairWithJson(samplePayloadJson(port = 48321))
        val failedState = withTimeout(5_000) {
            viewModel.pairingState.first { !it.isSubmitting && it.errorMessage != null }
        }
        assertNull(failedState.pairedTargetId)
        assertEquals(1, coordinator.pairCallCount.get())

        viewModel.pairWithJson(samplePayloadJson(port = 48321))
        val successState = withTimeout(5_000) {
            viewModel.pairingState.first { !it.isSubmitting && it.pairedTargetId != null }
        }
        assertEquals("target-living-room", successState.pairedTargetId)
        assertEquals(2, coordinator.pairCallCount.get())
    }

    private fun createViewModel(coordinator: SyncCoordinator): MainViewModel {
        val container = FakeAppContainer(
            targetRepository = FakeTargetRepository(),
            syncCoordinator = coordinator,
        )
        return MainViewModel(
            appContainer = container,
            syncStarter = NoOpSyncStarter,
            deviceNameProvider = { "Phone X" },
        )
    }

    private fun samplePayloadJson(port: Int): String =
        """{"v":1,"name":"Living Room Mac","lan_host":"192.168.1.20","tailscale_host":"100.64.0.10","port":$port,"pairing_token":"test-token"}"""

    private fun sampleTarget(id: String): Target = Target(
        id = id,
        name = "Living Room Mac",
        lanHost = "192.168.1.20",
        tailscaleHost = "100.64.0.10",
        port = 48321,
        deviceId = "device-phone-x",
    )

    private object NoOpSyncStarter : SyncStarter {
        override fun startSyncTarget(targetId: String) = Unit
        override fun startSyncAll() = Unit
    }

    private class ControlledSyncCoordinator(
        private val onPair: suspend ControlledSyncCoordinator.(String, String) -> Result<Target>,
    ) : SyncCoordinator {
        private val _progress = MutableStateFlow<Map<String, SyncProgress>>(emptyMap())
        override val progress: StateFlow<Map<String, SyncProgress>> = _progress.asStateFlow()

        val pairCallCount = AtomicInteger(0)

        @Volatile
        var coordinatorAttempt: Int = 0
            private set

        override suspend fun pair(rawPayloadJson: String, deviceName: String): Result<Target> {
            coordinatorAttempt = pairCallCount.incrementAndGet()
            return onPair(rawPayloadJson, deviceName)
        }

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

    private class FakeTargetRepository : TargetRepository {
        private val _targets = MutableStateFlow<List<Target>>(emptyList())
        override val targets: StateFlow<List<Target>> = _targets.asStateFlow()
        override val targetsLoaded: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

        override suspend fun getTarget(targetId: String): Target? =
            _targets.value.firstOrNull { it.id == targetId }

        override suspend fun upsertTarget(target: Target) {
            _targets.value = _targets.value.filterNot { it.id == target.id } + target
        }

        override suspend fun updateTarget(targetId: String, transform: (Target) -> Target): Target? = null

        override suspend fun deleteTarget(targetId: String) {
            _targets.value = _targets.value.filterNot { it.id == targetId }
        }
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
