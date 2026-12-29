package com.photosend.android.sync

import com.photosend.android.media.MotionPhotoParser
import com.photosend.android.media.MotionPhotoParserTest
import com.photosend.android.model.DEFAULT_SELECTED_FOLDERS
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SyncEngineTest {

    @Test
    fun pairStoresTokenAndCreatesTargetWithDayOneIncomplete() = runTest {
        val server = MockWebServer()
        var capturedPairBody = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/v1/health" -> jsonResponse("""{"status":"ok","version":"0.1","receiver_name":"Living Room Mac"}""")
                    "/api/v1/pair" -> {
                        capturedPairBody = request.body.readUtf8()
                        val req = Json.parseToJsonElement(capturedPairBody).jsonObject
                        val devId = req["device_id"]!!.jsonPrimitive.content
                        jsonResponse(
                            """{"device_id":"$devId","device_token":"tok-issued-123","receiver_name":"Living Room Mac"}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val engine = createEngine(targetRepo, tokenStore, InMemoryCheckpointStore(), emptyList())

            val qrJson = """
                {
                  "v": 1,
                  "name": "Living Room Mac",
                  "lan_host": "127.0.0.1",
                  "tailscale_host": "100.64.0.10",
                  "port": ${server.port},
                  "pairing_token": "pair-tok-xyz"
                }
            """.trimIndent()

            val result = engine.pair(qrJson, "Pixel 9")
            assertTrue("Expected success, got $result", result.isSuccess)
            val target = result.getOrThrow()
            assertEquals("Living Room Mac", target.name)
            assertEquals("127.0.0.1", target.lanHost)
            assertEquals("100.64.0.10", target.tailscaleHost)
            assertEquals(server.port, target.port)
            assertFalse(target.dayOneModeCompleted)
            assertEquals(DEFAULT_SELECTED_FOLDERS, target.selectedFolders)
            assertFalse(target.stripMotionPhotoVideo)
            assertTrue(target.skipRawDng)
            assertFalse(target.backgroundSyncEnabled)
            assertEquals("tok-issued-123", tokenStore.getToken(target.id))

            val pairJson = Json.parseToJsonElement(capturedPairBody).jsonObject
            assertEquals("pair-tok-xyz", pairJson["pairing_token"]!!.jsonPrimitive.content)
            assertEquals("Pixel 9", pairJson["device_name"]!!.jsonPrimitive.content)
            assertEquals(target.deviceId, pairJson["device_id"]!!.jsonPrimitive.content)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun syncDeduplicatesChunksAndRecoversFrom409OffsetMismatch() = runTest {
        val receiver = FakeReceiverServer(
            injectMismatchOnceAt = 1024L to 512L,
        )
        receiver.server.start()
        try {
            val dupBytes = "already-on-receiver".toByteArray()
            val dupHash = HashUtils.sha256Hex(dupBytes)
            receiver.ledger.add(dupHash)

            val newBytes = ByteArray(2500) { i -> (i % 251).toByte() }
            val newHash = HashUtils.sha256Hex(newBytes)

            val candidates = listOf(
                photoCandidate("DUP.jpg", dupBytes),
                photoCandidate("NEW.jpg", newBytes),
            )

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val checkpointStore = InMemoryCheckpointStore()
            val target = Target(
                id = "t1",
                name = "R1",
                lanHost = "127.0.0.1",
                port = receiver.server.port,
                deviceId = "d1",
                dayOneModeCompleted = true,
            )
            targetRepo.upsertTarget(target)
            tokenStore.saveToken("t1", "tok-1")

            val engine = createEngine(
                targetRepo = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = checkpointStore,
                candidates = candidates,
                chunkSizeBytes = 1024,
            )

            val result = engine.syncTarget("t1")
            assertTrue("Expected Success, got $result", result is SyncResult.Success)
            val summary = (result as SyncResult.Success).summary
            assertEquals(2, summary.scannedCount)
            assertEquals(1, summary.uploadedCount)
            assertEquals(1, summary.duplicateCount)
            assertEquals(0, summary.failedCount)

            // Duplicate item was never uploaded; only newBytes uploaded and matches byte-for-byte.
            assertEquals(1, receiver.commits.size)
            val commit = receiver.commits[0]
            assertEquals(newHash, commit["original_sha256"]!!.jsonPrimitive.content)
            assertEquals(newHash, commit["payload_sha256"]!!.jsonPrimitive.content)
            assertFalse(commit.containsKey("companion_filename"))
            assertFalse(commit.containsKey("companion_original_sha256"))
            assertFalse(commit.containsKey("companion_payload_sha256"))

            val staged = receiver.committedPrimaryBytes[newHash]
            assertNotNull(staged)
            assertArrayEquals(newBytes, staged)
            assertTrue("Expected 409 mismatch to have occurred", receiver.mismatchInjected.get())
            assertTrue(receiver.chunkContentTypes.all { it == "application/octet-stream" })

            // Checkpoint cleared after successful commit.
            assertNull(checkpointStore.get("t1", newHash))
            assertEquals(1, targetRepo.getTarget("t1")!!.lastSyncedCount)
            assertNull(targetRepo.getTarget("t1")!!.lastError)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun offsetMismatchRetriesAreBoundedAndKeepCheckpoint() = runTest {
        val server = MockWebServer()
        val chunkAttempts = AtomicInteger(0)
        val payload = ByteArray(100) { 0x42 }
        val hash = HashUtils.sha256Hex(payload)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/v1/health" -> jsonResponse("""{"status":"ok","version":"0.1","receiver_name":"R"}""")
                    path == "/api/v1/fingerprints/check" -> jsonResponse("""{"existing":[],"missing":["$hash"]}""")
                    path.contains("/chunks?") -> {
                        chunkAttempts.incrementAndGet()
                        MockResponse()
                            .setResponseCode(409)
                            .addHeader("Content-Type", "application/json; charset=utf-8")
                            .setBody("""{"error":{"code":"offset_mismatch","message":"mismatch","received_bytes":0}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val checkpointStore = InMemoryCheckpointStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-loop",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "d-loop",
                    dayOneModeCompleted = true,
                ),
            )
            tokenStore.saveToken("t-loop", "tok-loop")

            val engine = createEngine(targetRepo, tokenStore, checkpointStore, listOf(photoCandidate("A.jpg", payload)))
            val result = engine.syncTarget("t-loop")
            assertTrue("Expected Failure on repeated 409", result is SyncResult.Failure)
            // Initial attempt + MAX_OFFSET_MISMATCH_RETRIES (5) = 6 total.
            assertEquals(SyncEngine.MAX_OFFSET_MISMATCH_RETRIES + 1, chunkAttempts.get())
            // Checkpoint preserved for retry.
            assertNotNull(checkpointStore.get("t-loop", hash))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun resumesViaGetUploadStatusAndStartsFreshOn404() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val fileA = ByteArray(2048) { i -> (i % 199).toByte() }
            val hashA = HashUtils.sha256Hex(fileA)
            val fileB = ByteArray(1024) { i -> (i % 157).toByte() }
            val hashB = HashUtils.sha256Hex(fileB)

            // Seed server staging session for upload-existing with first 1024 bytes already received.
            receiver.seedSession("upload-existing", primaryBytes = fileA.copyOfRange(0, 1024))

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val checkpointStore = InMemoryCheckpointStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-resume",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-resume",
                    dayOneModeCompleted = true,
                ),
            )
            tokenStore.saveToken("t-resume", "tok-resume")

            checkpointStore.save(
                "t-resume",
                UploadCheckpoint(
                    uploadId = "upload-existing",
                    originalSha256 = hashA,
                    payloadSha256 = hashA,
                ),
            )
            checkpointStore.save(
                "t-resume",
                UploadCheckpoint(
                    uploadId = "upload-expired",
                    originalSha256 = hashB,
                    payloadSha256 = hashB,
                ),
            )

            val engine = createEngine(
                targetRepo = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = checkpointStore,
                candidates = listOf(photoCandidate("A.jpg", fileA), photoCandidate("B.jpg", fileB)),
                chunkSizeBytes = 1024,
            )

            val result = engine.syncTarget("t-resume")
            assertTrue("Expected Success, got $result", result is SyncResult.Success)
            assertEquals(2, (result as SyncResult.Success).summary.uploadedCount)

            // Verify fileA resumed at offset 1024 (did not re-send offset 0).
            val offsetsA = receiver.chunkOffsetsByUploadId["upload-existing"].orEmpty()
            assertEquals(listOf("primary:1024"), offsetsA)
            assertArrayEquals(fileA, receiver.committedPrimaryBytes[hashA])

            // Verify fileB got 404 on upload-expired and uploaded under a new upload_id from offset 0.
            assertTrue(receiver.statusQueries.contains("upload-existing"))
            assertTrue(receiver.statusQueries.contains("upload-expired"))
            assertArrayEquals(fileB, receiver.committedPrimaryBytes[hashB])
            assertNull(checkpointStore.get("t-resume", hashA))
            assertNull(checkpointStore.get("t-resume", hashB))
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun uploadsLivePhotoPairWithBothPartsAndCompanionCommitFields() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val primaryBytes = "heic-primary-bytes".toByteArray()
            val companionBytes = "mov-companion-bytes".toByteArray()
            val primaryHash = HashUtils.sha256Hex(primaryBytes)
            val companionHash = HashUtils.sha256Hex(companionBytes)

            val candidate = MediaCandidate(
                primary = MediaFileRef(
                    filename = "IMG_LIVE.heic",
                    mimeType = "image/heic",
                    sizeBytes = primaryBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://live/1",
                    openInputStream = { ByteArrayInputStream(primaryBytes) },
                ),
                companion = MediaFileRef(
                    filename = "IMG_LIVE.mov",
                    mimeType = "video/quicktime",
                    sizeBytes = companionBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://live/1_mov",
                    openInputStream = { ByteArrayInputStream(companionBytes) },
                ),
                mediaType = MediaType.LIVE_PHOTO_PAIR,
                takenAt = "2026-01-02T15:05:10+08:00",
                relativeFolder = "DCIM/Camera",
            )

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-live",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-live",
                    dayOneModeCompleted = true,
                ),
            )
            tokenStore.saveToken("t-live", "tok-live")

            val engine = createEngine(targetRepo, tokenStore, InMemoryCheckpointStore(), listOf(candidate))
            val result = engine.syncTarget("t-live")
            assertTrue("Expected Success, got $result", result is SyncResult.Success)

            assertArrayEquals(primaryBytes, receiver.committedPrimaryBytes[primaryHash])
            assertArrayEquals(companionBytes, receiver.committedCompanionBytes[primaryHash])

            val commit = receiver.commits.single()
            assertEquals("live_photo_pair", commit["media_type"]!!.jsonPrimitive.content)
            assertEquals("IMG_LIVE.heic", commit["filename"]!!.jsonPrimitive.content)
            assertEquals(primaryHash, commit["original_sha256"]!!.jsonPrimitive.content)
            assertEquals(primaryHash, commit["payload_sha256"]!!.jsonPrimitive.content)
            assertEquals("IMG_LIVE.mov", commit["companion_filename"]!!.jsonPrimitive.content)
            assertEquals(companionHash, commit["companion_original_sha256"]!!.jsonPrimitive.content)
            assertEquals(companionHash, commit["companion_payload_sha256"]!!.jsonPrimitive.content)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun motionPhotoUnstrippedAndStrippedModesPreserveOriginalHashContract() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val mp4Tail = MotionPhotoParserTest.buildFakeMp4Bytes(payloadSize = 96)
            val xmp = """
                <x:xmpmeta xmlns:x="adobe:ns:meta/">
                  <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                    <rdf:Description rdf:about=""
                      xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                      GCamera:MicroVideo="1"
                      GCamera:MicroVideoVersion="1"
                      GCamera:MicroVideoOffset="${mp4Tail.size}"/>
                  </rdf:RDF>
                </x:xmpmeta>
            """.trimIndent()
            val fullMotionBytes = MotionPhotoParserTest.buildSyntheticJpeg(xmpXml = xmp) + mp4Tail
            val origHash = HashUtils.sha256Hex(fullMotionBytes)
            val realParser = MotionPhotoParser()

            val candidate = photoCandidate("MVIMG_001.jpg", fullMotionBytes)
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            tokenStore.saveToken("t-keep", "tok-keep")
            tokenStore.saveToken("t-strip", "tok-strip")
            targetRepo.upsertTarget(
                Target(
                    id = "t-keep",
                    name = "Keep",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-keep",
                    dayOneModeCompleted = true,
                    stripMotionPhotoVideo = false,
                ),
            )
            targetRepo.upsertTarget(
                Target(
                    id = "t-strip",
                    name = "Strip",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-strip",
                    dayOneModeCompleted = true,
                    stripMotionPhotoVideo = true,
                ),
            )

            val engine = createEngine(
                targetRepo = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                candidates = listOf(candidate),
                motionPhotoProcessor = realParser,
            )

            // 1. Unstripped mode.
            val keepResult = engine.syncTarget("t-keep")
            assertTrue("Expected Success, got $keepResult", keepResult is SyncResult.Success)
            val keepCommit = receiver.commits.last()
            assertEquals("motion_photo", keepCommit["media_type"]!!.jsonPrimitive.content)
            assertFalse(keepCommit["stripped_static"]!!.jsonPrimitive.boolean)
            assertEquals(origHash, keepCommit["original_sha256"]!!.jsonPrimitive.content)
            assertEquals(origHash, keepCommit["payload_sha256"]!!.jsonPrimitive.content)
            assertArrayEquals(fullMotionBytes, receiver.committedPrimaryBytes[origHash])

            // Clear ledger so stripped target uploads the same original hash again.
            receiver.ledger.clear()

            // 2. Stripped mode using real MotionPhotoParser.
            val stripResult = engine.syncTarget("t-strip")
            assertTrue("Expected Success, got $stripResult", stripResult is SyncResult.Success)
            val stripCommit = receiver.commits.last()
            val uploadedStripped = receiver.committedPrimaryBytes[origHash]!!
            val expectedStrippedHash = HashUtils.sha256Hex(uploadedStripped)
            assertEquals("motion_photo", stripCommit["media_type"]!!.jsonPrimitive.content)
            assertTrue(stripCommit["stripped_static"]!!.jsonPrimitive.boolean)
            assertEquals(origHash, stripCommit["original_sha256"]!!.jsonPrimitive.content)
            assertEquals(expectedStrippedHash, stripCommit["payload_sha256"]!!.jsonPrimitive.content)
            assertNotEquals(origHash, expectedStrippedHash)
            // Uploaded bytes must be a valid stripped JPEG ending in FF D9 without trailing MP4.
            assertEquals(0xFF, uploadedStripped[0].toInt() and 0xFF)
            assertEquals(0xD8, uploadedStripped[1].toInt() and 0xFF)
            assertEquals(0xFF, uploadedStripped[uploadedStripped.size - 2].toInt() and 0xFF)
            assertEquals(0xD9, uploadedStripped[uploadedStripped.size - 1].toInt() and 0xFF)
            assertTrue(uploadedStripped.size < fullMotionBytes.size)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun multiTargetSyncAndDeleteAreCompletelyIsolated() = runTest {
        val receiverA = FakeReceiverServer(expectedToken = "tok-A")
        val receiverB = FakeReceiverServer(expectedToken = "tok-B")
        receiverA.server.start()
        receiverB.server.start()
        try {
            val bytes = "shared-phone-photo".toByteArray()
            val hash = HashUtils.sha256Hex(bytes)
            // Already exists on receiverA, missing on receiverB.
            receiverA.ledger.add(hash)

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val checkpointStore = InMemoryCheckpointStore()
            targetRepo.upsertTarget(
                Target(
                    id = "target-A",
                    name = "Receiver A",
                    lanHost = "127.0.0.1",
                    port = receiverA.server.port,
                    deviceId = "dev-A",
                    dayOneModeCompleted = true,
                ),
            )
            targetRepo.upsertTarget(
                Target(
                    id = "target-B",
                    name = "Receiver B",
                    lanHost = "127.0.0.1",
                    port = receiverB.server.port,
                    deviceId = "dev-B",
                    dayOneModeCompleted = true,
                ),
            )
            tokenStore.saveToken("target-A", "tok-A")
            tokenStore.saveToken("target-B", "tok-B")
            checkpointStore.save("target-A", UploadCheckpoint("up-a", hash, hash))
            checkpointStore.save("target-B", UploadCheckpoint("up-b", "deadbeef".repeat(8), "deadbeef".repeat(8)))

            val engine = createEngine(targetRepo, tokenStore, checkpointStore, listOf(photoCandidate("S.jpg", bytes)))
            val results = engine.syncAllEligible()
            val resA = results["target-A"] as SyncResult.Success
            val resB = results["target-B"] as SyncResult.Success

            assertEquals(0, resA.summary.uploadedCount)
            assertEquals(1, resA.summary.duplicateCount)
            assertEquals(1, resB.summary.uploadedCount)
            assertEquals(0, resB.summary.duplicateCount)

            // Deleting target-A removes only target-A's metadata, token, and checkpoints.
            engine.deleteTarget("target-A")
            assertNull(targetRepo.getTarget("target-A"))
            assertNull(tokenStore.getToken("target-A"))
            assertNull(checkpointStore.get("target-A", hash))

            assertNotNull(targetRepo.getTarget("target-B"))
            assertEquals("tok-B", tokenStore.getToken("target-B"))
            assertNotNull(checkpointStore.get("target-B", "deadbeef".repeat(8)))
        } finally {
            receiverA.server.shutdown()
            receiverB.server.shutdown()
        }
    }

    @Test
    fun concurrentSyncOnSameTargetIsRejectedByMutex() = runTest {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                Thread.sleep(200)
                return jsonResponse("""{"status":"ok","version":"0.1","receiver_name":"R"}""")
            }
        }
        server.start()
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-mutex",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "d-mutex",
                    dayOneModeCompleted = true,
                ),
            )
            tokenStore.saveToken("t-mutex", "tok-mutex")

            val engine = createEngine(targetRepo, tokenStore, InMemoryCheckpointStore(), emptyList())
            val results = listOf(
                async { engine.syncTarget("t-mutex") },
                async { engine.syncTarget("t-mutex") },
            ).awaitAll()

            val successes = results.count { it is SyncResult.Success }
            val failures = results.count { it is SyncResult.Failure }
            assertEquals(1, successes)
            assertEquals(1, failures)
        } finally {
            server.shutdown()
        }
    }

    private fun createEngine(
        targetRepo: TargetRepository,
        tokenStore: TokenStore,
        checkpointStore: UploadCheckpointStore,
        candidates: List<MediaCandidate>,
        motionPhotoProcessor: MotionPhotoProcessor = NoOpMotionPhotoProcessor,
        chunkSizeBytes: Int = SyncEngine.DEFAULT_CHUNK_SIZE_BYTES,
    ): SyncEngine {
        val transport = HttpReceiverTransport()
        return SyncEngine(
            targetRepository = targetRepo,
            tokenStore = tokenStore,
            checkpointStore = checkpointStore,
            mediaScanner = FakeMediaScanner(candidates),
            motionPhotoProcessor = motionPhotoProcessor,
            transport = transport,
            endpointResolver = DefaultEndpointResolver(transport),
            deviceNameProvider = { "Pixel 9" },
            chunkSizeBytes = chunkSizeBytes,
        )
    }

    private fun photoCandidate(filename: String, bytes: ByteArray): MediaCandidate {
        return MediaCandidate(
            primary = MediaFileRef(
                filename = filename,
                mimeType = "image/jpeg",
                sizeBytes = bytes.size.toLong(),
                relativeFolder = "DCIM/Camera",
                uriString = "content://media/$filename",
                openInputStream = { ByteArrayInputStream(bytes) },
            ),
            mediaType = MediaType.PHOTO,
            takenAt = "2026-01-02T15:04:05+08:00",
            relativeFolder = "DCIM/Camera",
        )
    }

    private fun jsonResponse(body: String): MockResponse {
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body)
    }

    private class FakeReceiverServer(
        private val expectedToken: String? = null,
        private val injectMismatchOnceAt: Pair<Long, Long>? = null,
    ) {
        val server = MockWebServer()
        val ledger = ConcurrentHashMap.newKeySet<String>()
        val commits = CopyOnWriteArrayList<kotlinx.serialization.json.JsonObject>()
        val committedPrimaryBytes = ConcurrentHashMap<String, ByteArray>()
        val committedCompanionBytes = ConcurrentHashMap<String, ByteArray>()
        val chunkContentTypes = CopyOnWriteArrayList<String>()
        val chunkOffsetsByUploadId = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
        val statusQueries = CopyOnWriteArrayList<String>()
        val mismatchInjected = AtomicBoolean(false)

        private val primaryStages = ConcurrentHashMap<String, ByteArrayOutputStream>()
        private val companionStages = ConcurrentHashMap<String, ByteArrayOutputStream>()

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val reqUrl = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    val path = reqUrl.encodedPath
                    if (path == "/api/v1/health") {
                        return ok("""{"status":"ok","version":"0.1","receiver_name":"Fake"}""")
                    }
                    if (expectedToken != null && request.getHeader("Authorization") != "Bearer $expectedToken") {
                        return err(401, "unauthorized", "invalid token")
                    }
                    return when {
                        path == "/api/v1/fingerprints/check" -> {
                            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            val hashes = body["hashes"]!!.jsonArray.map { it.jsonPrimitive.content }.distinct()
                            val existing = hashes.filter { it in ledger }
                            val missing = hashes.filterNot { it in ledger }
                            val existingJson = existing.joinToString(",") { "\"$it\"" }
                            val missingJson = missing.joinToString(",") { "\"$it\"" }
                            ok("""{"existing":[$existingJson],"missing":[$missingJson]}""")
                        }

                        path.startsWith("/api/v1/uploads/") && request.method == "GET" -> {
                            val uploadId = path.removePrefix("/api/v1/uploads/")
                            statusQueries.add(uploadId)
                            val p = primaryStages[uploadId]
                            val c = companionStages[uploadId]
                            if (p == null && c == null) {
                                err(404, "not_found", "unknown upload_id")
                            } else {
                                ok(
                                    """{"upload_id":"$uploadId","primary_received_bytes":${p?.size() ?: 0},"companion_received_bytes":${c?.size() ?: 0}}""",
                                )
                            }
                        }

                        path.startsWith("/api/v1/uploads/") && path.endsWith("/chunks") && request.method == "PUT" -> {
                            val uploadId = path.removePrefix("/api/v1/uploads/").removeSuffix("/chunks")
                            val part = reqUrl.queryParameter("part") ?: "primary"
                            val offset = reqUrl.queryParameter("offset")?.toLongOrNull() ?: -1L
                            request.getHeader("Content-Type")?.let { chunkContentTypes.add(it) }
                            val chunk = request.body.readByteArray()

                            val stages = if (part == "companion") companionStages else primaryStages
                            val buf = stages.computeIfAbsent(uploadId) { ByteArrayOutputStream() }

                            val currentBytes = synchronized(buf) { buf.toByteArray() }
                            if (injectMismatchOnceAt != null &&
                                part == "primary" &&
                                offset == injectMismatchOnceAt.first &&
                                mismatchInjected.compareAndSet(false, true)
                            ) {
                                val rewindTo = injectMismatchOnceAt.second.toInt()
                                synchronized(buf) {
                                    buf.reset()
                                    buf.write(currentBytes, 0, rewindTo)
                                }
                                return MockResponse()
                                    .setResponseCode(409)
                                    .addHeader("Content-Type", "application/json; charset=utf-8")
                                    .setBody(
                                        """{"error":{"code":"offset_mismatch","message":"offset mismatch","received_bytes":$rewindTo}}""",
                                    )
                            }

                            chunkOffsetsByUploadId
                                .computeIfAbsent(uploadId) { CopyOnWriteArrayList() }
                                .add("$part:$offset")

                            val received = synchronized(buf) {
                                if (offset != buf.size().toLong()) {
                                    return MockResponse()
                                        .setResponseCode(409)
                                        .addHeader("Content-Type", "application/json; charset=utf-8")
                                        .setBody(
                                            """{"error":{"code":"offset_mismatch","message":"offset mismatch","received_bytes":${buf.size()}}}""",
                                        )
                                }
                                buf.write(chunk)
                                buf.size().toLong()
                            }
                            ok("""{"upload_id":"$uploadId","part":"$part","received_bytes":$received}""")
                        }

                        path.startsWith("/api/v1/uploads/") && path.endsWith("/commit") && request.method == "POST" -> {
                            val uploadId = path.removePrefix("/api/v1/uploads/").removeSuffix("/commit")
                            val commit = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            val origHash = commit["original_sha256"]!!.jsonPrimitive.content
                            val payloadHash = commit["payload_sha256"]!!.jsonPrimitive.content
                            if (origHash in ledger) {
                                return ok("""{"status":"duplicate","original_sha256":"$origHash"}""")
                            }
                            val pBytes = primaryStages.remove(uploadId)?.toByteArray()
                                ?: return err(404, "not_found", "missing staging")
                            if (HashUtils.sha256Hex(pBytes) != payloadHash) {
                                return err(422, "checksum_mismatch", "primary checksum mismatch")
                            }
                            committedPrimaryBytes[origHash] = pBytes

                            if (commit["media_type"]!!.jsonPrimitive.content == "live_photo_pair") {
                                val compPayloadHash = commit["companion_payload_sha256"]!!.jsonPrimitive.content
                                val cBytes = companionStages.remove(uploadId)?.toByteArray()
                                    ?: return err(404, "not_found", "missing companion staging")
                                if (HashUtils.sha256Hex(cBytes) != compPayloadHash) {
                                    return err(422, "checksum_mismatch", "companion checksum mismatch")
                                }
                                committedCompanionBytes[origHash] = cBytes
                                ledger.add(commit["companion_original_sha256"]!!.jsonPrimitive.content)
                            }
                            ledger.add(origHash)
                            commits.add(commit)
                            ok(
                                """{"status":"imported","original_sha256":"$origHash","destination":"local_folder","degraded_static":false}""",
                            )
                        }

                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        }

        fun seedSession(uploadId: String, primaryBytes: ByteArray) {
            val out = ByteArrayOutputStream()
            out.write(primaryBytes)
            primaryStages[uploadId] = out
        }

        private fun ok(body: String): MockResponse = MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body)

        private fun err(code: Int, errCode: String, msg: String): MockResponse = MockResponse()
            .setResponseCode(code)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .setBody("""{"error":{"code":"$errCode","message":"$msg"}}""")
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
