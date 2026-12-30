package com.photosend.android.sync

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.photosend.android.data.DataStoreTargetRepository
import com.photosend.android.model.ClientDeviceIdStore
import com.photosend.android.model.EndpointResolver
import com.photosend.android.model.InMemoryClientDeviceIdStore
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.MediaIndexEntry
import com.photosend.android.model.MediaScanner
import com.photosend.android.model.MotionPhotoProcessor
import com.photosend.android.model.MotionPhotoResult
import com.photosend.android.model.Target
import com.photosend.android.model.TargetRepository
import com.photosend.android.model.TokenStore
import com.photosend.android.model.UploadCheckpoint
import com.photosend.android.model.UploadCheckpointStore
import com.photosend.android.network.HttpReceiverTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class SyncEnginePairingDedupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun repeatedPairDeleteAndEngineRebuildSendSameClientDeviceId() = runTest {
        val capturedDeviceIds = CopyOnWriteArrayList<String>()
        val tokenSeq = AtomicInteger(0)
        val server = startPairServer(
            receiverName = "Living Room Mac",
            onPair = { devId ->
                capturedDeviceIds.add(devId)
                "tok-${tokenSeq.incrementAndGet()}"
            },
        )
        val file = File(tempFolder.newFolder(), "photosend_targets.preferences_pb")
        val firstJob = SupervisorJob()
        val firstScope = CoroutineScope(firstJob + Dispatchers.IO)
        val tokenStore = InMemoryTokenStore()
        val uuidSeq1 = AtomicInteger(0)
        try {
            val firstDs = PreferenceDataStoreFactory.create(scope = firstScope, produceFile = { file })
            val firstRepo = DataStoreTargetRepository(
                dataStore = firstDs,
                scope = firstScope,
                deviceIdProvider = { "client-phone-x-1" },
            )
            val engine1 = createEngine(
                targetRepo = firstRepo,
                clientDeviceIdStore = firstRepo,
                tokenStore = tokenStore,
                endpointUrl = server.baseUrl(),
                uuidProvider = { "target-1-${uuidSeq1.incrementAndGet()}" },
            )
            val qr = pairJson(name = "Living Room Mac", lanHost = "192.168.1.20", port = server.port)

            val firstTarget = engine1.pair(qr, "Phone X").getOrThrow()
            val secondTarget = engine1.pair(qr, "Phone X").getOrThrow()
            assertEquals(firstTarget.id, secondTarget.id)
            assertEquals(1, firstRepo.listTargets().size)

            engine1.deleteTarget(firstTarget.id)
            assertTrue(firstRepo.listTargets().isEmpty())
            firstJob.cancelAndJoin()

            val secondJob = SupervisorJob()
            val secondScope = CoroutineScope(secondJob + Dispatchers.IO)
            try {
                val secondDs = PreferenceDataStoreFactory.create(scope = secondScope, produceFile = { file })
                val secondRepo = DataStoreTargetRepository(
                    dataStore = secondDs,
                    scope = secondScope,
                    deviceIdProvider = { "client-phone-x-should-not-use" },
                )
                val engine2 = createEngine(
                    targetRepo = secondRepo,
                    clientDeviceIdStore = secondRepo,
                    tokenStore = tokenStore,
                    endpointUrl = server.baseUrl(),
                    uuidProvider = { "target-2-new" },
                )
                val thirdTarget = engine2.pair(qr, "Phone X").getOrThrow()
                assertEquals("client-phone-x-1", thirdTarget.deviceId)
                assertEquals(listOf("client-phone-x-1", "client-phone-x-1", "client-phone-x-1"), capturedDeviceIds.toList())
                assertEquals("tok-3", tokenStore.getToken(thirdTarget.id))
            } finally {
                secondJob.cancelAndJoin()
            }
        } finally {
            firstJob.cancelAndJoin()
            server.shutdown()
        }
    }

    @Test
    fun pairMatchesSameHostAndPortInPlaceAndPreservesSettingsAndDayOneState() = runTest {
        val server = startPairServer(
            receiverName = "Living Room Mac Renamed",
            onPair = { "tok-refreshed" },
        )
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val existing = Target(
                id = "t-existing",
                name = "Old Receiver Name",
                lanHost = "192.168.1.20",
                tailscaleHost = "100.64.0.10",
                port = 8787,
                deviceId = "client-phone-x",
                dayOneModeCompleted = true,
                usesLocalBaseline = true,
                baselineEntryCount = 42,
                selectedFolders = setOf("DCIM/Camera", "Pictures/Trip"),
                stripMotionPhotoVideo = true,
                skipRawDng = false,
                backgroundSyncEnabled = true,
                lastSyncAt = "2026-12-01T00:00:00Z",
                lastSyncedCount = 17,
                lastError = "previous error",
            )
            targetRepo.upsertTarget(existing)
            tokenStore.saveToken("t-existing", "tok-old")

            val engine = createEngine(
                targetRepo = targetRepo,
                clientDeviceIdStore = InMemoryClientDeviceIdStore { "client-phone-x" },
                tokenStore = tokenStore,
                endpointUrl = server.baseUrl(),
                uuidProvider = { "should-not-create-new-id" },
            )
            val qr = pairJson(
                name = "Different Payload Name",
                lanHost = "192.168.1.20",
                tailscaleHost = "100.64.0.10",
                port = 8787,
            )

            val updated = engine.pair(qr, "Phone X").getOrThrow()
            assertEquals("t-existing", updated.id)
            assertEquals(1, targetRepo.listTargets().size)
            assertEquals("Living Room Mac Renamed", updated.name)
            assertEquals("192.168.1.20", updated.lanHost)
            assertEquals("100.64.0.10", updated.tailscaleHost)
            assertEquals(8787, updated.port)
            assertEquals("client-phone-x", updated.deviceId)
            assertNull(updated.lastError)
            assertEquals("tok-refreshed", tokenStore.getToken("t-existing"))

            assertTrue(updated.dayOneModeCompleted)
            assertTrue(updated.usesLocalBaseline)
            assertEquals(42, updated.baselineEntryCount)
            assertEquals(setOf("DCIM/Camera", "Pictures/Trip"), updated.selectedFolders)
            assertTrue(updated.stripMotionPhotoVideo)
            assertEquals(false, updated.skipRawDng)
            assertTrue(updated.backgroundSyncEnabled)
            assertEquals("2026-12-01T00:00:00Z", updated.lastSyncAt)
            assertEquals(17, updated.lastSyncedCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun pairMatchesSameNameAndSameHostWhenPortChanges() = runTest {
        val server = startPairServer(
            receiverName = "LIVING ROOM MAC",
            onPair = { "tok-port-change" },
        )
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val existing = Target(
                id = "t-port",
                name = "  living room mac  ",
                lanHost = "192.168.1.20",
                tailscaleHost = null,
                port = 8787,
                deviceId = "client-phone-x",
                dayOneModeCompleted = true,
                selectedFolders = setOf("DCIM/Camera", "DCIM/Screenshots"),
                stripMotionPhotoVideo = true,
            )
            targetRepo.upsertTarget(existing)
            tokenStore.saveToken("t-port", "tok-old")

            val engine = createEngine(
                targetRepo = targetRepo,
                clientDeviceIdStore = InMemoryClientDeviceIdStore { "client-phone-x" },
                tokenStore = tokenStore,
                endpointUrl = server.baseUrl(),
                uuidProvider = { "unused-id" },
            )
            val qr = pairJson(
                name = "Temporary Name",
                lanHost = "192.168.1.20",
                port = 9898,
            )
            val updated = engine.pair(qr, "Phone X").getOrThrow()
            assertEquals("t-port", updated.id)
            assertEquals(1, targetRepo.listTargets().size)
            assertEquals(9898, updated.port)
            assertTrue(updated.dayOneModeCompleted)
            assertEquals(setOf("DCIM/Camera", "DCIM/Screenshots"), updated.selectedFolders)
            assertTrue(updated.stripMotionPhotoVideo)
            assertEquals("tok-port-change", tokenStore.getToken("t-port"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun pairMatchesByTailscaleHostAndKeepsDifferentHostsSeparate() = runTest {
        val tokenSeq = AtomicInteger(0)
        val server = startPairServer(
            receiverName = "Living Room Mac",
            onPair = { "tok-${tokenSeq.incrementAndGet()}" },
        )
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val tailscaleTarget = Target(
                id = "t-ts",
                name = "Living Room Mac",
                lanHost = "192.168.1.20",
                tailscaleHost = "Living-Room-Mac.ts.net",
                port = 8787,
                deviceId = "client-phone-x",
                dayOneModeCompleted = true,
            )
            val blankTailscaleTarget = Target(
                id = "t-blank-ts",
                name = "Living Room Mac",
                lanHost = "192.168.1.21",
                tailscaleHost = "   ",
                port = 8787,
                deviceId = "client-phone-x",
            )
            targetRepo.upsertTarget(tailscaleTarget)
            targetRepo.upsertTarget(blankTailscaleTarget)

            val engine = createEngine(
                targetRepo = targetRepo,
                clientDeviceIdStore = InMemoryClientDeviceIdStore { "client-phone-x" },
                tokenStore = tokenStore,
                endpointUrl = server.baseUrl(),
                uuidProvider = { "t-new-host" },
            )

            // Same Tailscale host (case-insensitive) merges even if LAN IP changed.
            val merged = engine.pair(
                pairJson(
                    name = "Living Room Mac",
                    lanHost = "192.168.1.50",
                    tailscaleHost = "living-room-mac.ts.net",
                    port = 8787,
                ),
                "Phone X",
            ).getOrThrow()
            assertEquals("t-ts", merged.id)
            assertEquals("192.168.1.50", merged.lanHost)
            assertTrue(merged.dayOneModeCompleted)
            assertEquals(2, targetRepo.listTargets().size)

            // Different LAN host with blank tailscale_host must NOT merge even with same name and port.
            val separate = engine.pair(
                pairJson(
                    name = "Living Room Mac",
                    lanHost = "192.168.1.22",
                    tailscaleHost = "",
                    port = 8787,
                ),
                "Phone X",
            ).getOrThrow()
            assertEquals("t-new-host", separate.id)
            assertNotEquals("t-ts", separate.id)
            assertNotEquals("t-blank-ts", separate.id)
            assertEquals(3, targetRepo.listTargets().size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun concurrentPairCallsSerializeAndDoNotCreateDuplicates() = runTest {
        val tokenSeq = AtomicInteger(0)
        val server = startPairServer(
            receiverName = "Living Room Mac",
            delayMs = 80L,
            onPair = { "tok-${tokenSeq.incrementAndGet()}" },
        )
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val idSeq = AtomicInteger(0)
            val engine = createEngine(
                targetRepo = targetRepo,
                clientDeviceIdStore = InMemoryClientDeviceIdStore { "client-phone-x" },
                tokenStore = tokenStore,
                endpointUrl = server.baseUrl(),
                uuidProvider = { "target-${idSeq.incrementAndGet()}" },
            )
            val qr = pairJson(name = "Living Room Mac", lanHost = "192.168.1.20", port = 8787)
            val results = (1..4).map {
                async(Dispatchers.IO) { engine.pair(qr, "Phone X") }
            }.awaitAll()

            assertTrue(results.all { it.isSuccess })
            val ids = results.map { it.getOrThrow().id }.toSet()
            assertEquals(1, ids.size)
            assertEquals(1, targetRepo.listTargets().size)
            assertEquals("tok-${tokenSeq.get()}", tokenStore.getToken(ids.single()))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun upsertFailureOnNewTargetDeletesSavedToken() = runTest {
        val server = startPairServer(receiverName = "Living Room Mac", onPair = { "tok-new" })
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val engine = createEngine(
                targetRepo = targetRepo,
                clientDeviceIdStore = InMemoryClientDeviceIdStore { "client-phone-x" },
                tokenStore = tokenStore,
                endpointUrl = server.baseUrl(),
                uuidProvider = { "new-target-1" },
            )
            val qr = pairJson(name = "Living Room Mac", lanHost = "192.168.1.20", port = 8787)

            targetRepo.upsertFailure = RuntimeException("disk full")
            val result = engine.pair(qr, "Phone X")
            assertTrue(result.isFailure)
            assertNull(tokenStore.getToken("new-target-1"))
            assertTrue(targetRepo.listTargets().isEmpty())

            targetRepo.upsertFailure = CancellationException("cancelled")
            try {
                engine.pair(qr, "Phone X")
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // Expected.
            }
            assertNull(tokenStore.getToken("new-target-1"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun upsertFailureOnMatchedTargetRestoresPreviousToken() = runTest {
        val server = startPairServer(receiverName = "Living Room Mac", onPair = { "tok-new" })
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val existing = Target(
                id = "t-existing",
                name = "Living Room Mac",
                lanHost = "192.168.1.20",
                port = 8787,
                deviceId = "client-phone-x",
                dayOneModeCompleted = true,
            )
            targetRepo.upsertTarget(existing)
            tokenStore.saveToken("t-existing", "tok-original")

            val engine = createEngine(
                targetRepo = targetRepo,
                clientDeviceIdStore = InMemoryClientDeviceIdStore { "client-phone-x" },
                tokenStore = tokenStore,
                endpointUrl = server.baseUrl(),
                uuidProvider = { "should-not-be-used" },
            )
            val qr = pairJson(name = "Living Room Mac", lanHost = "192.168.1.20", port = 8787)

            targetRepo.upsertFailure = RuntimeException("disk full")
            assertTrue(engine.pair(qr, "Phone X").isFailure)
            assertEquals("tok-original", tokenStore.getToken("t-existing"))

            targetRepo.upsertFailure = CancellationException("cancelled")
            try {
                engine.pair(qr, "Phone X")
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // Expected.
            }
            assertEquals("tok-original", tokenStore.getToken("t-existing"))

            // When matched target had no prior token, failure deletes the newly saved token.
            tokenStore.deleteToken("t-existing")
            targetRepo.upsertFailure = RuntimeException("disk full")
            assertTrue(engine.pair(qr, "Phone X").isFailure)
            assertNull(tokenStore.getToken("t-existing"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun pairUsesListTargetsInsteadOfUnemittedStateFlow() = runTest {
        val server = startPairServer(receiverName = "Living Room Mac", onPair = { "tok-refreshed" })
        try {
            val existing = Target(
                id = "t-cold",
                name = "Living Room Mac",
                lanHost = "192.168.1.20",
                port = 8787,
                deviceId = "client-phone-x",
                dayOneModeCompleted = true,
            )
            val tokenStore = InMemoryTokenStore()
            tokenStore.saveToken("t-cold", "tok-old")
            val staleFlowRepo = object : TargetRepository {
                private val stored = mutableListOf(existing)
                private val emptyFlow = MutableStateFlow<List<Target>>(emptyList())
                override val targets: StateFlow<List<Target>> = emptyFlow.asStateFlow()
                override val targetsLoaded: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
                override suspend fun listTargets(): List<Target> = stored.toList()
                override suspend fun getTarget(targetId: String): Target? = stored.firstOrNull { it.id == targetId }
                override suspend fun upsertTarget(target: Target) {
                    val idx = stored.indexOfFirst { it.id == target.id }
                    if (idx >= 0) stored[idx] = target else stored.add(target)
                }
                override suspend fun updateTarget(targetId: String, transform: (Target) -> Target): Target? = null
                override suspend fun deleteTarget(targetId: String) {
                    stored.removeAll { it.id == targetId }
                }
            }
            val engine = createEngine(
                targetRepo = staleFlowRepo,
                clientDeviceIdStore = InMemoryClientDeviceIdStore { "client-phone-x" },
                tokenStore = tokenStore,
                endpointUrl = server.baseUrl(),
                uuidProvider = { "duplicate-id" },
            )

            val updated = engine.pair(
                pairJson(name = "Living Room Mac", lanHost = "192.168.1.20", port = 8787),
                "Phone X",
            ).getOrThrow()
            assertEquals("t-cold", updated.id)
            assertEquals(1, staleFlowRepo.listTargets().size)
            assertTrue(updated.dayOneModeCompleted)
            assertEquals("tok-refreshed", tokenStore.getToken("t-cold"))
        } finally {
            server.shutdown()
        }
    }

    private fun MockWebServer.baseUrl(): String = "http://127.0.0.1:$port"

    private fun pairJson(
        name: String,
        lanHost: String,
        port: Int,
        tailscaleHost: String = "",
    ): String {
        return """
            {
              "v": 1,
              "name": "$name",
              "lan_host": "$lanHost",
              "tailscale_host": "$tailscaleHost",
              "port": $port,
              "pairing_token": "pair-tok-xyz"
            }
        """.trimIndent()
    }

    private fun startPairServer(
        receiverName: String,
        delayMs: Long = 0L,
        onPair: (deviceId: String) -> String,
    ): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/v1/health" -> ok("""{"status":"ok","version":"0.1","receiver_name":"$receiverName"}""")
                    "/api/v1/pair" -> {
                        if (delayMs > 0L) Thread.sleep(delayMs)
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val devId = body["device_id"]!!.jsonPrimitive.content
                        val token = onPair(devId)
                        ok("""{"device_id":"$devId","device_token":"$token","receiver_name":"$receiverName"}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        return server
    }

    private fun ok(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .addHeader("Content-Type", "application/json; charset=utf-8")
        .setBody(body)

    private fun createEngine(
        targetRepo: TargetRepository,
        clientDeviceIdStore: ClientDeviceIdStore,
        tokenStore: TokenStore,
        endpointUrl: String,
        uuidProvider: () -> String,
    ): SyncEngine {
        return SyncEngine(
            targetRepository = targetRepo,
            tokenStore = tokenStore,
            checkpointStore = NoOpCheckpointStore(),
            mediaScanner = EmptyMediaScanner,
            motionPhotoProcessor = NoOpMotionPhotoProcessor,
            transport = HttpReceiverTransport(),
            endpointResolver = object : EndpointResolver {
                override suspend fun resolveReachableBaseUrl(target: Target): String = endpointUrl
            },
            deviceNameProvider = { "Phone X" },
            uuidProvider = uuidProvider,
            clientDeviceIdStore = clientDeviceIdStore,
        )
    }

    private object EmptyMediaScanner : MediaScanner {
        override suspend fun scanIndex(selectedFolders: Set<String>, skipRawDng: Boolean): List<MediaIndexEntry> = emptyList()
        override suspend fun probeAndPair(
            entries: List<MediaIndexEntry>,
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaCandidate> = emptyList()
        override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
    }

    private object NoOpMotionPhotoProcessor : MotionPhotoProcessor {
        override fun inspectAndMaybeStrip(file: MediaFileRef, stripVideo: Boolean): MotionPhotoResult =
            MotionPhotoResult(isMotionPhoto = false)
    }

    private class InMemoryTargetRepo : TargetRepository {
        private val _targets = MutableStateFlow<List<Target>>(emptyList())
        override val targets: StateFlow<List<Target>> = _targets.asStateFlow()
        override val targetsLoaded: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
        @Volatile
        var upsertFailure: Throwable? = null

        override suspend fun listTargets(): List<Target> = _targets.value

        override suspend fun getTarget(targetId: String): Target? =
            _targets.value.firstOrNull { it.id == targetId }

        override suspend fun upsertTarget(target: Target) {
            upsertFailure?.let { failure ->
                upsertFailure = null
                throw failure
            }
            _targets.update { list ->
                val idx = list.indexOfFirst { it.id == target.id }
                if (idx >= 0) list.toMutableList().apply { set(idx, target) } else list + target
            }
        }

        override suspend fun updateTarget(targetId: String, transform: (Target) -> Target): Target? {
            var updated: Target? = null
            _targets.update { list ->
                val idx = list.indexOfFirst { it.id == targetId }
                if (idx < 0) {
                    list
                } else {
                    val next = transform(list[idx]).copy(id = targetId)
                    updated = next
                    list.toMutableList().apply { set(idx, next) }
                }
            }
            return updated
        }

        override suspend fun deleteTarget(targetId: String) {
            _targets.update { list -> list.filterNot { it.id == targetId } }
        }
    }

    private class InMemoryTokenStore : TokenStore {
        private val lock = Any()
        private val map = mutableMapOf<String, String>()
        override suspend fun getToken(targetId: String): String? = synchronized(lock) { map[targetId] }
        override suspend fun saveToken(targetId: String, token: String) {
            synchronized(lock) { map[targetId] = token }
        }
        override suspend fun deleteToken(targetId: String) {
            synchronized(lock) { map.remove(targetId) }
        }
    }

    private class NoOpCheckpointStore : UploadCheckpointStore {
        override suspend fun get(targetId: String, originalSha256: String): UploadCheckpoint? = null
        override suspend fun save(targetId: String, checkpoint: UploadCheckpoint) = Unit
        override suspend fun remove(targetId: String, originalSha256: String) = Unit
        override suspend fun clearForTarget(targetId: String) = Unit
    }
}
