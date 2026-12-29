package com.photosend.android.sync

import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.MediaScanner
import com.photosend.android.model.MotionPhotoProcessor
import com.photosend.android.model.MotionPhotoResult
import com.photosend.android.model.SyncResult
import com.photosend.android.model.Target
import com.photosend.android.model.TargetRepository
import com.photosend.android.model.TokenStore
import com.photosend.android.model.UploadCheckpoint
import com.photosend.android.model.UploadCheckpointStore
import com.photosend.android.network.DefaultEndpointResolver
import com.photosend.android.network.HttpReceiverTransport
import com.photosend.android.protocol.MediaType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList

class DayOneBaselineTest {

    @Test
    fun newOnlyBatchesOver1000ItemsWithCompanionHashAndZeroMediaUploads() = runTest {
        val server = MockWebServer()
        val baselineRequests = CopyOnWriteArrayList<RecordedRequest>()
        val baselineBodies = CopyOnWriteArrayList<String>()
        val otherPaths = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/v1/health" -> MockResponse()
                        .addHeader("Content-Type", "application/json; charset=utf-8")
                        .setBody("""{"status":"ok","version":"0.1","receiver_name":"Receiver"}""")

                    "/api/v1/fingerprints/baseline" -> {
                        baselineRequests.add(request)
                        val rawBody = request.body.readUtf8()
                        baselineBodies.add(rawBody)
                        val bodyJson = Json.parseToJsonElement(rawBody).jsonObject
                        val count = bodyJson["items"]!!.jsonArray.size
                        MockResponse()
                            .addHeader("Content-Type", "application/json; charset=utf-8")
                            .setBody("""{"recorded":$count,"already_existed":0}""")
                    }

                    else -> {
                        otherPaths.add(request.path.orEmpty())
                        MockResponse().setResponseCode(500)
                    }
                }
            }
        }
        server.start()
        try {
            val totalCount = 1005
            val candidates = (0 until totalCount).map { i ->
                val primaryBytes = "primary-item-$i".toByteArray()
                if (i == 0) {
                    val companionBytes = "companion-video-$i".toByteArray()
                    MediaCandidate(
                        primary = MediaFileRef(
                            filename = "LIVE_$i.heic",
                            mimeType = "image/heic",
                            sizeBytes = primaryBytes.size.toLong(),
                            relativeFolder = "DCIM/Camera",
                            uriString = "content://media/$i",
                            openInputStream = { ByteArrayInputStream(primaryBytes) },
                        ),
                        companion = MediaFileRef(
                            filename = "LIVE_$i.mov",
                            mimeType = "video/quicktime",
                            sizeBytes = companionBytes.size.toLong(),
                            relativeFolder = "DCIM/Camera",
                            uriString = "content://media/${i}_mov",
                            openInputStream = { ByteArrayInputStream(companionBytes) },
                        ),
                        mediaType = MediaType.LIVE_PHOTO_PAIR,
                        takenAt = "2026-01-02T15:04:05+08:00",
                        relativeFolder = "DCIM/Camera",
                    )
                } else {
                    MediaCandidate(
                        primary = MediaFileRef(
                            filename = "IMG_$i.jpg",
                            mimeType = "image/jpeg",
                            sizeBytes = primaryBytes.size.toLong(),
                            relativeFolder = "DCIM/Camera",
                            uriString = "content://media/$i",
                            openInputStream = { ByteArrayInputStream(primaryBytes) },
                        ),
                        mediaType = if (i == 1) MediaType.MOTION_PHOTO else MediaType.PHOTO,
                        takenAt = "2026-01-02T15:04:05+08:00",
                        relativeFolder = "DCIM/Camera",
                    )
                }
            }

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val checkpointStore = InMemoryCheckpointStore()
            val target = Target(
                id = "t1",
                name = "Receiver",
                lanHost = "127.0.0.1",
                port = server.port,
                deviceId = "dev-1",
                dayOneModeCompleted = false,
            )
            targetRepo.upsertTarget(target)
            tokenStore.saveToken("t1", "tok-secret-1")

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = checkpointStore,
                mediaScanner = FakeMediaScanner(candidates),
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel Test" },
            )

            val result = engine.applyDayOneChoice("t1", DayOneChoice.NEW_ONLY)
            assertTrue("Expected Success, got $result", result is SyncResult.Success)
            val summary = (result as SyncResult.Success).summary
            assertEquals(totalCount, summary.scannedCount)
            assertEquals(totalCount, summary.baselineRecordedCount)
            assertEquals(0, summary.uploadedCount)

            // Zero uploads or other endpoints hit.
            assertTrue("Unexpected requests: $otherPaths", otherPaths.isEmpty())
            assertEquals(2, baselineRequests.size)

            assertEquals("Bearer tok-secret-1", baselineRequests[0].getHeader("Authorization"))
            assertEquals("Bearer tok-secret-1", baselineRequests[1].getHeader("Authorization"))

            val batch1 = Json.parseToJsonElement(baselineBodies[0])
                .jsonObject["items"]!!.jsonArray
            val batch2 = Json.parseToJsonElement(baselineBodies[1])
                .jsonObject["items"]!!.jsonArray
            assertEquals(1000, batch1.size)
            assertEquals(5, batch2.size)

            // First item is live_photo_pair and carries companion_original_sha256.
            val liveItem = batch1[0].jsonObject
            assertEquals("live_photo_pair", liveItem["media_type"]!!.jsonPrimitive.content)
            assertEquals(
                HashUtils.sha256Hex("primary-item-0".toByteArray()),
                liveItem["original_sha256"]!!.jsonPrimitive.content,
            )
            assertEquals(
                HashUtils.sha256Hex("companion-video-0".toByteArray()),
                liveItem["companion_original_sha256"]!!.jsonPrimitive.content,
            )

            // Non-live_photo_pair items must NOT contain companion_original_sha256.
            val motionItem = batch1[1].jsonObject
            assertEquals("motion_photo", motionItem["media_type"]!!.jsonPrimitive.content)
            assertFalse(motionItem.containsKey("companion_original_sha256"))

            val photoItem = batch1[2].jsonObject
            assertEquals("photo", photoItem["media_type"]!!.jsonPrimitive.content)
            assertFalse(photoItem.containsKey("companion_original_sha256"))

            val updatedTarget = targetRepo.getTarget("t1")
            assertNotNull(updatedTarget)
            assertTrue(updatedTarget!!.dayOneModeCompleted)
            assertNotNull(updatedTarget.lastSyncAt)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun allExistingSkipsBaselineAndUploadsNormally() = runTest {
        val server = MockWebServer()
        val paths = CopyOnWriteArrayList<String>()
        val photoBytes = "existing-photo-bytes".toByteArray()
        val photoHash = HashUtils.sha256Hex(photoBytes)
        var receivedBytes = ByteArray(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths.add(path)
                return when {
                    path == "/api/v1/health" -> jsonResponse("""{"status":"ok","version":"0.1","receiver_name":"R"}""")
                    path == "/api/v1/fingerprints/check" -> jsonResponse(
                        """{"existing":[],"missing":["$photoHash"]}""",
                    )
                    path.startsWith("/api/v1/uploads/") && path.contains("/chunks?") -> {
                        val chunk = request.body.readByteArray()
                        receivedBytes += chunk
                        val uploadId = path.removePrefix("/api/v1/uploads/").substringBefore("/")
                        jsonResponse(
                            """{"upload_id":"$uploadId","part":"primary","received_bytes":${receivedBytes.size}}""",
                        )
                    }
                    path.startsWith("/api/v1/uploads/") && path.endsWith("/commit") -> jsonResponse(
                        """{"status":"imported","original_sha256":"$photoHash","destination":"local_folder","degraded_static":false}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-all",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "dev-all",
                    dayOneModeCompleted = false,
                ),
            )
            tokenStore.saveToken("t-all", "tok-all")

            val candidate = MediaCandidate(
                primary = MediaFileRef(
                    filename = "IMG_EXISTING.jpg",
                    mimeType = "image/jpeg",
                    sizeBytes = photoBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://media/existing",
                    openInputStream = { ByteArrayInputStream(photoBytes) },
                ),
                mediaType = MediaType.PHOTO,
                takenAt = "2026-01-02T15:04:05Z",
                relativeFolder = "DCIM/Camera",
            )

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = FakeMediaScanner(listOf(candidate)),
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
            )

            val result = engine.applyDayOneChoice("t-all", DayOneChoice.ALL_EXISTING)
            assertTrue("Expected Success, got $result", result is SyncResult.Success)
            val summary = (result as SyncResult.Success).summary
            assertEquals(1, summary.uploadedCount)
            assertFalse(paths.any { it == "/api/v1/fingerprints/baseline" })
            assertTrue(paths.any { it == "/api/v1/fingerprints/check" })
            assertTrue(photoBytes.contentEquals(receivedBytes))
            assertTrue(targetRepo.getTarget("t-all")!!.dayOneModeCompleted)
        } finally {
            server.shutdown()
        }
    }

    private fun jsonResponse(body: String): MockResponse {
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body)
    }

    private class FakeMediaScanner(
        private val items: List<MediaCandidate>,
    ) : MediaScanner {
        override suspend fun scanCandidates(
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaCandidate> = items

        override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
    }

    private object NoOpMotionPhotoProcessor : MotionPhotoProcessor {
        override fun inspectAndMaybeStrip(
            file: MediaFileRef,
            stripVideo: Boolean,
        ): MotionPhotoResult = MotionPhotoResult(isMotionPhoto = false)
    }

    private class InMemoryTargetRepo : TargetRepository {
        private val _targets = MutableStateFlow<List<Target>>(emptyList())
        override val targets: StateFlow<List<Target>> = _targets.asStateFlow()

        override suspend fun getTarget(targetId: String): Target? =
            _targets.value.firstOrNull { it.id == targetId }

        override suspend fun upsertTarget(target: Target) {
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
        private val map = mutableMapOf<String, String>()
        override suspend fun getToken(targetId: String): String? = map[targetId]
        override suspend fun saveToken(targetId: String, token: String) {
            map[targetId] = token
        }
        override suspend fun deleteToken(targetId: String) {
            map.remove(targetId)
        }
    }

    private class InMemoryCheckpointStore : UploadCheckpointStore {
        private val map = mutableMapOf<Pair<String, String>, UploadCheckpoint>()
        override suspend fun get(targetId: String, originalSha256: String): UploadCheckpoint? =
            map[targetId to originalSha256]

        override suspend fun save(targetId: String, checkpoint: UploadCheckpoint) {
            map[targetId to checkpoint.originalSha256] = checkpoint
        }

        override suspend fun remove(targetId: String, originalSha256: String) {
            map.remove(targetId to originalSha256)
        }

        override suspend fun clearForTarget(targetId: String) {
            map.keys.removeAll { it.first == targetId }
        }
    }
}
