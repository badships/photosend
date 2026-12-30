package com.photosend.android.sync

import com.photosend.android.data.FileMediaProbeCache
import com.photosend.android.media.ExifMetadataReader
import com.photosend.android.media.MediaPairingEngine
import com.photosend.android.media.MediaStoreScanner
import com.photosend.android.media.MotionPhotoParser
import com.photosend.android.media.MotionPhotoParserTest
import com.photosend.android.model.DEFAULT_SELECTED_FOLDERS
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.InMemoryMediaProbeCache
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.MediaIndexEntry
import com.photosend.android.model.MediaProbeCache
import com.photosend.android.model.MediaProbeCacheEntry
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
import com.photosend.android.protocol.GpsCoordinates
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
import kotlinx.serialization.json.double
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
import java.nio.file.Files
import java.time.ZoneOffset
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

    @Test
    fun sharedProbeCacheDeduplicatesReadsAndInvalidatesOnSizeOrDateModifiedChange() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val probeCache = InMemoryMediaProbeCache()
            val photoReads = AtomicInteger(0)
            val motionReads = AtomicInteger(0)
            val livePrimaryReads = AtomicInteger(0)
            val liveCompanionReads = AtomicInteger(0)
            val motionProbeCalls = AtomicInteger(0)

            var photoBytes = "static-photo-v1".toByteArray()
            var photoModified = 1000L
            val motionBytes = "motion-photo-v1".toByteArray()
            val livePrimaryBytes = "live-primary-v1".toByteArray()
            val liveCompanionBytes = "live-companion-v1".toByteArray()

            val countingMotionProcessor = object : MotionPhotoProcessor {
                override fun inspectAndMaybeStrip(
                    file: MediaFileRef,
                    stripVideo: Boolean,
                ): MotionPhotoResult {
                    motionProbeCalls.incrementAndGet()
                    val hash = file.openInputStream().use { HashUtils.sha256Hex(it) }
                    return MotionPhotoResult(
                        isMotionPhoto = false,
                        originalSha256 = hash,
                        payloadSha256 = hash,
                    )
                }
            }

            fun buildCandidates(): List<MediaCandidate> = listOf(
                MediaCandidate(
                    primary = MediaFileRef(
                        filename = "P.jpg",
                        mimeType = "image/jpeg",
                        sizeBytes = photoBytes.size.toLong(),
                        relativeFolder = "DCIM/Camera",
                        uriString = "content://cache/p",
                        openInputStream = {
                            photoReads.incrementAndGet()
                            ByteArrayInputStream(photoBytes)
                        },
                        dateModifiedSeconds = photoModified,
                    ),
                    mediaType = MediaType.PHOTO,
                    takenAt = "2026-01-02T15:04:05+08:00",
                    relativeFolder = "DCIM/Camera",
                ),
                MediaCandidate(
                    primary = MediaFileRef(
                        filename = "M.jpg",
                        mimeType = "image/jpeg",
                        sizeBytes = motionBytes.size.toLong(),
                        relativeFolder = "DCIM/Camera",
                        uriString = "content://cache/m",
                        openInputStream = {
                            motionReads.incrementAndGet()
                            ByteArrayInputStream(motionBytes)
                        },
                        dateModifiedSeconds = 1000L,
                    ),
                    mediaType = MediaType.MOTION_PHOTO,
                    takenAt = "2026-01-02T15:04:06+08:00",
                    relativeFolder = "DCIM/Camera",
                ),
                MediaCandidate(
                    primary = MediaFileRef(
                        filename = "L.heic",
                        mimeType = "image/heic",
                        sizeBytes = livePrimaryBytes.size.toLong(),
                        relativeFolder = "DCIM/Camera",
                        uriString = "content://cache/l",
                        openInputStream = {
                            livePrimaryReads.incrementAndGet()
                            ByteArrayInputStream(livePrimaryBytes)
                        },
                        dateModifiedSeconds = 1000L,
                    ),
                    companion = MediaFileRef(
                        filename = "L.mov",
                        mimeType = "video/quicktime",
                        sizeBytes = liveCompanionBytes.size.toLong(),
                        relativeFolder = "DCIM/Camera",
                        uriString = "content://cache/l_mov",
                        openInputStream = {
                            liveCompanionReads.incrementAndGet()
                            ByteArrayInputStream(liveCompanionBytes)
                        },
                        dateModifiedSeconds = 1000L,
                    ),
                    mediaType = MediaType.LIVE_PHOTO_PAIR,
                    takenAt = "2026-01-02T15:04:07+08:00",
                    relativeFolder = "DCIM/Camera",
                ),
            )

            val mutableCandidates = CopyOnWriteArrayList(buildCandidates())
            val scanner = object : MediaScanner {
                override suspend fun scanIndex(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaIndexEntry> = emptyList()

                override suspend fun probeAndPair(
                    entries: List<MediaIndexEntry>,
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> = mutableCandidates.toList()

                override suspend fun scanCandidates(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> = mutableCandidates.toList()

                override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
            }

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val checkpointStore = InMemoryCheckpointStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-cache",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-cache",
                    dayOneModeCompleted = false,
                    stripMotionPhotoVideo = false,
                ),
            )
            tokenStore.saveToken("t-cache", "tok-cache")

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = checkpointStore,
                mediaScanner = scanner,
                motionPhotoProcessor = countingMotionProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel 9" },
                probeCache = probeCache,
            )

            // 1. First ALL_EXISTING sync against seeded ledger reads every new file once and fills cache.
            receiver.ledger.add(HashUtils.sha256Hex(photoBytes))
            receiver.ledger.add(HashUtils.sha256Hex(motionBytes))
            receiver.ledger.add(HashUtils.sha256Hex(livePrimaryBytes))
            receiver.ledger.add(HashUtils.sha256Hex(liveCompanionBytes))
            val initialRes = engine.applyDayOneChoice("t-cache", DayOneChoice.ALL_EXISTING)
            assertTrue("Expected Success, got $initialRes", initialRes is SyncResult.Success)
            assertEquals(1, photoReads.get())
            assertEquals(1, motionReads.get())
            assertEquals(1, livePrimaryReads.get())
            assertEquals(0, liveCompanionReads.get())
            assertEquals(0, motionProbeCalls.get())

            // 2. Second sync for unchanged files: 0 disk reads and 0 hash recomputations.
            val secondSync = engine.syncTarget("t-cache")
            assertTrue("Expected Success, got $secondSync", secondSync is SyncResult.Success)
            assertEquals(1, photoReads.get())
            assertEquals(1, motionReads.get())
            assertEquals(1, livePrimaryReads.get())
            assertEquals(0, liveCompanionReads.get())
            assertEquals(0, motionProbeCalls.get())

            // 3. Changing sizeBytes invalidates cache entry and triggers recomputation + upload.
            //    Seed metadataProbed/takenAt/gps to verify merge preserves metadata on probe writeback.
            photoBytes = "static-photo-v2-longer".toByteArray()
            val expectedGps = GpsCoordinates(31.2, 121.4, 5.0)
            probeCache.update("content://cache/p", photoBytes.size.toLong(), photoModified) {
                MediaProbeCacheEntry(
                    sizeBytes = photoBytes.size.toLong(),
                    dateModifiedSeconds = photoModified,
                    takenAt = "2026-01-02T15:04:05+08:00",
                    gps = expectedGps,
                    metadataProbed = true,
                )
            }
            mutableCandidates.clear()
            mutableCandidates.addAll(buildCandidates())
            val sizeChangedSync = engine.syncTarget("t-cache")
            assertTrue("Expected Success, got $sizeChangedSync", sizeChangedSync is SyncResult.Success)
            assertEquals(1, (sizeChangedSync as SyncResult.Success).summary.uploadedCount)
            // Read once for hash check, once by motionPhotoProcessor (no cached isMotionPhoto yet), once for upload.
            assertEquals(4, photoReads.get())
            assertEquals(1, motionProbeCalls.get())
            val updatedEntryAfterSize = probeCache.get("content://cache/p", photoBytes.size.toLong(), photoModified)
            assertNotNull(updatedEntryAfterSize)
            assertEquals(HashUtils.sha256Hex(photoBytes), updatedEntryAfterSize!!.sha256)
            assertEquals(false, updatedEntryAfterSize.isMotionPhoto)
            assertEquals(true, updatedEntryAfterSize.metadataProbed)
            assertEquals(expectedGps, updatedEntryAfterSize.gps)

            // 4. Changing dateModifiedSeconds (same sizeBytes) invalidates cache entry and recomputes.
            photoBytes = "static-photo-v3-longer".toByteArray() // exact same length as v2
            photoModified = 2000L
            mutableCandidates.clear()
            mutableCandidates.addAll(buildCandidates())
            val readsBeforeDateChange = photoReads.get()
            val dateChangedSync = engine.syncTarget("t-cache")
            assertTrue("Expected Success, got $dateChangedSync", dateChangedSync is SyncResult.Success)
            assertEquals(1, (dateChangedSync as SyncResult.Success).summary.uploadedCount)
            assertTrue(photoReads.get() > readsBeforeDateChange)
            assertEquals(
                HashUtils.sha256Hex(photoBytes),
                probeCache.get("content://cache/p", photoBytes.size.toLong(), photoModified)?.sha256,
            )

            // 5. Cached PHOTO with isMotionPhoto=true & stripMotionPhotoVideo=false skips probe and uploads as motion_photo.
            val cachedMotionBytes = "photo-flagged-motion".toByteArray()
            val cachedMotionReads = AtomicInteger(0)
            probeCache.update("content://cache/pm", cachedMotionBytes.size.toLong(), 3000L) {
                MediaProbeCacheEntry(
                    sizeBytes = cachedMotionBytes.size.toLong(),
                    dateModifiedSeconds = 3000L,
                    sha256 = HashUtils.sha256Hex(cachedMotionBytes),
                    isMotionPhoto = true,
                    metadataProbed = true,
                )
            }
            mutableCandidates.clear()
            mutableCandidates.add(
                MediaCandidate(
                    primary = MediaFileRef(
                        filename = "PM.jpg",
                        mimeType = "image/jpeg",
                        sizeBytes = cachedMotionBytes.size.toLong(),
                        relativeFolder = "DCIM/Camera",
                        uriString = "content://cache/pm",
                        openInputStream = {
                            cachedMotionReads.incrementAndGet()
                            ByteArrayInputStream(cachedMotionBytes)
                        },
                        dateModifiedSeconds = 3000L,
                    ),
                    mediaType = MediaType.PHOTO,
                    takenAt = "2026-01-02T15:04:08+08:00",
                    relativeFolder = "DCIM/Camera",
                ),
            )
            val probesBeforePm = motionProbeCalls.get()
            val pmSync = engine.syncTarget("t-cache")
            assertTrue("Expected Success, got $pmSync", pmSync is SyncResult.Success)
            assertEquals(probesBeforePm, motionProbeCalls.get())
            assertEquals(1, cachedMotionReads.get()) // only the upload stream itself
            val pmCommit = receiver.commits.last()
            assertEquals("motion_photo", pmCommit["media_type"]!!.jsonPrimitive.content)
            assertFalse(pmCommit["stripped_static"]!!.jsonPrimitive.boolean)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun cachedPhotoFalseAndMotionPhotoSkipProbeWhenNoStripNeeded() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val probeCache = InMemoryMediaProbeCache()
            val probeCalls = AtomicInteger(0)
            val photoBytes = "plain-photo-cached".toByteArray()
            val motionBytes = "motion-photo-cached".toByteArray()

            probeCache.update("content://skip/p", photoBytes.size.toLong(), 10L) {
                MediaProbeCacheEntry(
                    sizeBytes = photoBytes.size.toLong(),
                    dateModifiedSeconds = 10L,
                    sha256 = HashUtils.sha256Hex(photoBytes),
                    isMotionPhoto = false,
                    metadataProbed = true,
                )
            }
            probeCache.update("content://skip/m", motionBytes.size.toLong(), 20L) {
                MediaProbeCacheEntry(
                    sizeBytes = motionBytes.size.toLong(),
                    dateModifiedSeconds = 20L,
                    sha256 = HashUtils.sha256Hex(motionBytes),
                    isMotionPhoto = true,
                    metadataProbed = true,
                )
            }

            val candidates = listOf(
                MediaCandidate(
                    primary = MediaFileRef(
                        filename = "PLAIN.jpg",
                        mimeType = "image/jpeg",
                        sizeBytes = photoBytes.size.toLong(),
                        relativeFolder = "DCIM/Camera",
                        uriString = "content://skip/p",
                        openInputStream = { ByteArrayInputStream(photoBytes) },
                        dateModifiedSeconds = 10L,
                    ),
                    mediaType = MediaType.PHOTO,
                    takenAt = "2026-01-02T15:04:05+08:00",
                    relativeFolder = "DCIM/Camera",
                ),
                MediaCandidate(
                    primary = MediaFileRef(
                        filename = "MOTION.jpg",
                        mimeType = "image/jpeg",
                        sizeBytes = motionBytes.size.toLong(),
                        relativeFolder = "DCIM/Camera",
                        uriString = "content://skip/m",
                        openInputStream = { ByteArrayInputStream(motionBytes) },
                        dateModifiedSeconds = 20L,
                    ),
                    mediaType = MediaType.MOTION_PHOTO,
                    takenAt = "2026-01-02T15:04:06+08:00",
                    relativeFolder = "DCIM/Camera",
                ),
            )

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-skip",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-skip",
                    dayOneModeCompleted = true,
                    stripMotionPhotoVideo = false,
                ),
            )
            tokenStore.saveToken("t-skip", "tok-skip")

            val countingProcessor = object : MotionPhotoProcessor {
                override fun inspectAndMaybeStrip(
                    file: MediaFileRef,
                    stripVideo: Boolean,
                ): MotionPhotoResult {
                    probeCalls.incrementAndGet()
                    return MotionPhotoResult(isMotionPhoto = false)
                }
            }

            val engine = createEngine(
                targetRepo = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                candidates = candidates,
                motionPhotoProcessor = countingProcessor,
                probeCache = probeCache,
            )

            val res = engine.syncTarget("t-skip")
            assertTrue("Expected Success, got $res", res is SyncResult.Success)
            assertEquals(2, (res as SyncResult.Success).summary.uploadedCount)
            assertEquals(0, probeCalls.get())
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun videoCandidateForwardsGpsCoordinatesInCommitJson() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val videoBytes = "synthetic-mp4-bytes".toByteArray()
            val videoHash = HashUtils.sha256Hex(videoBytes)
            val expectedGps = GpsCoordinates(
                latitude = 31.2304,
                longitude = 121.4737,
                altitude = 12.5,
            )

            val candidate = MediaCandidate(
                primary = MediaFileRef(
                    filename = "VID_GPS.mp4",
                    mimeType = "video/mp4",
                    sizeBytes = videoBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://video/gps",
                    openInputStream = { ByteArrayInputStream(videoBytes) },
                ),
                mediaType = MediaType.VIDEO,
                takenAt = "2026-01-02T15:04:05+08:00",
                gps = expectedGps,
                relativeFolder = "DCIM/Camera",
            )

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-gps",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-gps",
                    dayOneModeCompleted = true,
                ),
            )
            tokenStore.saveToken("t-gps", "tok-gps")

            val engine = createEngine(targetRepo, tokenStore, InMemoryCheckpointStore(), listOf(candidate))
            val result = engine.syncTarget("t-gps")
            assertTrue("Expected Success, got $result", result is SyncResult.Success)

            val commit = receiver.commits.single()
            assertEquals("video", commit["media_type"]!!.jsonPrimitive.content)
            assertEquals(videoHash, commit["original_sha256"]!!.jsonPrimitive.content)
            val gpsObj = commit["gps"]!!.jsonObject
            assertEquals(expectedGps.latitude, gpsObj["latitude"]!!.jsonPrimitive.double, 1e-6)
            assertEquals(expectedGps.longitude, gpsObj["longitude"]!!.jsonPrimitive.double, 1e-6)
            assertEquals(expectedGps.altitude!!, gpsObj["altitude"]!!.jsonPrimitive.double, 1e-6)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun livePhotoPairStrippedUploadsStaticPhotoOnlyAndRegistersCompanionInBaselineLedger() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val primaryBytes = "heic-primary-stripped".toByteArray()
            val companionBytes = "mov-companion-skipped".toByteArray()
            val primaryHash = HashUtils.sha256Hex(primaryBytes)
            val companionHash = HashUtils.sha256Hex(companionBytes)

            val pairCandidate = MediaCandidate(
                primary = MediaFileRef(
                    filename = "IMG_LIVE_S.heic",
                    mimeType = "image/heic",
                    sizeBytes = primaryBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://live-strip/1",
                    openInputStream = { ByteArrayInputStream(primaryBytes) },
                ),
                companion = MediaFileRef(
                    filename = "IMG_LIVE_S.mov",
                    mimeType = "video/quicktime",
                    sizeBytes = companionBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://live-strip/1_mov",
                    openInputStream = { ByteArrayInputStream(companionBytes) },
                ),
                mediaType = MediaType.LIVE_PHOTO_PAIR,
                takenAt = "2026-01-02T15:05:10+08:00",
                relativeFolder = "DCIM/Camera",
            )

            val mutableCandidates = CopyOnWriteArrayList(listOf(pairCandidate))
            val scanner = object : MediaScanner {
                override suspend fun scanIndex(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaIndexEntry> = emptyList()

                override suspend fun probeAndPair(
                    entries: List<MediaIndexEntry>,
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> = mutableCandidates.toList()

                override suspend fun scanCandidates(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> = mutableCandidates.toList()

                override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
            }

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val checkpointStore = InMemoryCheckpointStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-live-strip",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-live-strip",
                    dayOneModeCompleted = true,
                    stripMotionPhotoVideo = true,
                ),
            )
            tokenStore.saveToken("t-live-strip", "tok-live-strip")

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = checkpointStore,
                mediaScanner = scanner,
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel 9" },
            )

            // 1. Initial sync: uploads static primary only, no companion part, registers companion in baseline ledger.
            val firstResult = engine.syncTarget("t-live-strip")
            assertTrue("Expected Success, got $firstResult", firstResult is SyncResult.Success)
            val firstSummary = (firstResult as SyncResult.Success).summary
            assertEquals(1, firstSummary.uploadedCount)
            assertEquals(0, firstSummary.failedCount)

            val checkHashes = receiver.fingerprintCheckRequests.single()
            assertTrue("Expected primary hash in check", primaryHash in checkHashes)
            assertTrue("Expected companion hash in check", companionHash in checkHashes)

            val allChunkParts = receiver.chunkOffsetsByUploadId.values.flatten()
            assertTrue(
                "Expected zero companion chunks, got $allChunkParts",
                allChunkParts.none { it.startsWith("companion:") },
            )

            val commit = receiver.commits.single()
            assertEquals("photo", commit["media_type"]!!.jsonPrimitive.content)
            assertTrue(commit["stripped_static"]!!.jsonPrimitive.boolean)
            assertEquals(primaryHash, commit["original_sha256"]!!.jsonPrimitive.content)
            assertEquals(primaryHash, commit["payload_sha256"]!!.jsonPrimitive.content)
            assertFalse(commit.containsKey("companion_filename"))
            assertFalse(commit.containsKey("companion_original_sha256"))
            assertFalse(commit.containsKey("companion_payload_sha256"))
            assertArrayEquals(primaryBytes, receiver.committedPrimaryBytes[primaryHash])
            assertTrue(receiver.committedCompanionBytes.isEmpty())

            assertEquals(1, receiver.baselineRequests.size)
            val baselineItems = receiver.baselineRequests.single()["items"]!!.jsonArray
            assertEquals(1, baselineItems.size)
            val baselineItem = baselineItems[0].jsonObject
            assertEquals("live_photo_pair", baselineItem["media_type"]!!.jsonPrimitive.content)
            assertEquals(primaryHash, baselineItem["original_sha256"]!!.jsonPrimitive.content)
            assertEquals(companionHash, baselineItem["companion_original_sha256"]!!.jsonPrimitive.content)
            assertTrue(primaryHash in receiver.ledger)
            assertTrue(companionHash in receiver.ledger)

            // 2. Subsequent sync while still paired: 0 uploads, 0 baseline calls.
            val pairedResync = engine.syncTarget("t-live-strip")
            assertTrue("Expected Success, got $pairedResync", pairedResync is SyncResult.Success)
            assertEquals(0, (pairedResync as SyncResult.Success).summary.uploadedCount)
            assertEquals(1, receiver.commits.size)
            assertEquals(1, receiver.baselineRequests.size)

            // 3. Primary deleted on phone leaving companion as standalone VIDEO: never mis-uploaded!
            mutableCandidates.clear()
            mutableCandidates.add(
                MediaCandidate(
                    primary = pairCandidate.companion!!,
                    mediaType = MediaType.VIDEO,
                    takenAt = pairCandidate.takenAt,
                    relativeFolder = pairCandidate.relativeFolder,
                ),
            )
            val orphanVideoSync = engine.syncTarget("t-live-strip")
            assertTrue("Expected Success, got $orphanVideoSync", orphanVideoSync is SyncResult.Success)
            assertEquals(0, (orphanVideoSync as SyncResult.Success).summary.uploadedCount)
            assertEquals(1, (orphanVideoSync as SyncResult.Success).summary.duplicateCount)
            assertEquals(1, receiver.commits.size)
            assertEquals(1, receiver.baselineRequests.size)

            // 4. Receiver deleted primary file while anti-resurrection ledger retains both hashes: 0 re-uploads.
            receiver.committedPrimaryBytes.remove(primaryHash)
            mutableCandidates.clear()
            mutableCandidates.add(pairCandidate)
            val afterReceiverDelete = engine.syncTarget("t-live-strip")
            assertTrue("Expected Success, got $afterReceiverDelete", afterReceiverDelete is SyncResult.Success)
            assertEquals(0, (afterReceiverDelete as SyncResult.Success).summary.uploadedCount)
            assertEquals(1, receiver.commits.size)
            assertEquals(1, receiver.baselineRequests.size)

            // 5. Self-heal: primary is already in ledger, companion missing (network dropped before baseline).
            receiver.ledger.remove(companionHash)
            val selfHealSync = engine.syncTarget("t-live-strip")
            assertTrue("Expected Success, got $selfHealSync", selfHealSync is SyncResult.Success)
            assertEquals(0, (selfHealSync as SyncResult.Success).summary.uploadedCount)
            assertEquals(1, (selfHealSync as SyncResult.Success).summary.duplicateCount)
            assertEquals(1, receiver.commits.size)
            assertEquals(2, receiver.baselineRequests.size)
            assertTrue(companionHash in receiver.ledger)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun livePhotoPairStrippedBaselineFailureIsNonFatalAndPrimaryFailureSkipsBaseline() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val primaryA = "pair-a-primary".toByteArray()
            val companionA = "pair-a-companion".toByteArray()
            val primaryAHash = HashUtils.sha256Hex(primaryA)
            val companionAHash = HashUtils.sha256Hex(companionA)

            val candidateA = MediaCandidate(
                primary = MediaFileRef(
                    filename = "A.heic",
                    mimeType = "image/heic",
                    sizeBytes = primaryA.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://fail/a",
                    openInputStream = { ByteArrayInputStream(primaryA) },
                ),
                companion = MediaFileRef(
                    filename = "A.mov",
                    mimeType = "video/quicktime",
                    sizeBytes = companionA.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://fail/a_mov",
                    openInputStream = { ByteArrayInputStream(companionA) },
                ),
                mediaType = MediaType.LIVE_PHOTO_PAIR,
                takenAt = "2026-01-02T15:05:10+08:00",
                relativeFolder = "DCIM/Camera",
            )

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-fail",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-fail",
                    dayOneModeCompleted = true,
                    stripMotionPhotoVideo = true,
                ),
            )
            tokenStore.saveToken("t-fail", "tok-fail")

            val engine = createEngine(targetRepo, tokenStore, InMemoryCheckpointStore(), listOf(candidateA))

            // 1. Primary commit fails -> companion must NOT be sent to /fingerprints/baseline.
            receiver.failNextCommit.set(true)
            val commitFailRes = engine.syncTarget("t-fail")
            assertTrue("Expected Failure on commit error, got $commitFailRes", commitFailRes is SyncResult.Failure)
            assertEquals(1, (commitFailRes as SyncResult.Failure).partialSummary?.failedCount)
            assertEquals(0, receiver.baselineRequests.size)
            assertFalse(primaryAHash in receiver.ledger)
            assertFalse(companionAHash in receiver.ledger)

            // 2. Retry: primary commits, baseline fails once -> partialSummary reports uploadedCount=1, failedCount=1.
            receiver.failNextBaseline.set(true)
            val baselineFailRes = engine.syncTarget("t-fail")
            assertTrue("Expected Failure on baseline error, got $baselineFailRes", baselineFailRes is SyncResult.Failure)
            val partial = (baselineFailRes as SyncResult.Failure).partialSummary!!
            assertEquals(1, partial.uploadedCount)
            assertEquals(1, partial.failedCount)
            assertTrue(primaryAHash in receiver.ledger)
            assertFalse(companionAHash in receiver.ledger)

            // 3. Next sync self-heals without re-uploading primary and records companion into ledger.
            val recoverRes = engine.syncTarget("t-fail")
            assertTrue("Expected Success on recovery, got $recoverRes", recoverRes is SyncResult.Success)
            assertEquals(0, (recoverRes as SyncResult.Success).summary.uploadedCount)
            assertEquals(1, receiver.commits.size)
            assertEquals(1, receiver.baselineRequests.size)
            assertTrue(companionAHash in receiver.ledger)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun livePhotoPairUnstrippedNeverChecksCompanionOrCallsBaseline() = runTest {
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val primaryBytes = "heic-keep-live".toByteArray()
            val companionBytes = "mov-keep-live".toByteArray()
            val primaryHash = HashUtils.sha256Hex(primaryBytes)
            val companionHash = HashUtils.sha256Hex(companionBytes)

            val candidate = MediaCandidate(
                primary = MediaFileRef(
                    filename = "KEEP.heic",
                    mimeType = "image/heic",
                    sizeBytes = primaryBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://keep/1",
                    openInputStream = { ByteArrayInputStream(primaryBytes) },
                ),
                companion = MediaFileRef(
                    filename = "KEEP.mov",
                    mimeType = "video/quicktime",
                    sizeBytes = companionBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://keep/1_mov",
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
                    id = "t-keep-live",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-keep-live",
                    dayOneModeCompleted = true,
                    stripMotionPhotoVideo = false,
                ),
            )
            tokenStore.saveToken("t-keep-live", "tok-keep-live")

            val engine = createEngine(targetRepo, tokenStore, InMemoryCheckpointStore(), listOf(candidate))
            val result = engine.syncTarget("t-keep-live")
            assertTrue("Expected Success, got $result", result is SyncResult.Success)

            assertEquals(listOf(primaryHash), receiver.fingerprintCheckRequests.single())
            assertFalse(companionHash in receiver.fingerprintCheckRequests.single())
            assertTrue(receiver.baselineRequests.isEmpty())
            assertArrayEquals(primaryBytes, receiver.committedPrimaryBytes[primaryHash])
            assertArrayEquals(companionBytes, receiver.committedCompanionBytes[primaryHash])
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun endToEndSinglePassProbeWithFileCachePersistsAcrossRestartAndInvalidatesOnStatChange() = runTest {
        val tempDir = Files.createTempDirectory("photosend-e2e-cache-").toFile()
        val cacheFile = tempDir.resolve(FileMediaProbeCache.DEFAULT_FILE_NAME)
        val receiver = FakeReceiverServer()
        receiver.server.start()
        try {
            val exifReader = ExifMetadataReader { ZoneOffset.ofHours(8) }
            val fallbackMs = 1_767_337_445_000L
            val realParser = MotionPhotoParser()
            val motionProcessorCalls = AtomicInteger(0)
            val countingProcessor = object : MotionPhotoProcessor {
                override fun inspectAndMaybeStrip(
                    file: MediaFileRef,
                    stripVideo: Boolean,
                ): MotionPhotoResult {
                    motionProcessorCalls.incrementAndGet()
                    return realParser.inspectAndMaybeStrip(file, stripVideo)
                }
            }

            var staticBytes = MotionPhotoParserTest.buildSyntheticJpeg(xmpXml = null)
            var staticModified = 1_700_000_000L
            val staticReads = AtomicInteger(0)

            val mp4Tail = MotionPhotoParserTest.buildFakeMp4Bytes(payloadSize = 96)
            val motionXmp = """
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
            var motionBytes = MotionPhotoParserTest.buildSyntheticJpeg(xmpXml = motionXmp) + mp4Tail
            var motionModified = 1_700_000_010L
            val motionReads = AtomicInteger(0)

            val staticHashV1 = HashUtils.sha256Hex(staticBytes)
            val motionHashV1 = HashUtils.sha256Hex(motionBytes)
            // Seed receiver ledger to verify scan + pair + dedup reads each new file strictly once.
            receiver.ledger.add(staticHashV1)
            receiver.ledger.add(motionHashV1)

            fun currentFileRefs(): List<MediaFileRef> = listOf(
                MediaFileRef(
                    filename = "STATIC_E2E.jpg",
                    mimeType = "image/jpeg",
                    sizeBytes = staticBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://e2e/static",
                    openInputStream = {
                        staticReads.incrementAndGet()
                        ByteArrayInputStream(staticBytes)
                    },
                    dateModifiedSeconds = staticModified,
                ),
                MediaFileRef(
                    filename = "MOTION_E2E.jpg",
                    mimeType = "image/jpeg",
                    sizeBytes = motionBytes.size.toLong(),
                    relativeFolder = "DCIM/Camera",
                    uriString = "content://e2e/motion",
                    openInputStream = {
                        motionReads.incrementAndGet()
                        ByteArrayInputStream(motionBytes)
                    },
                    dateModifiedSeconds = motionModified,
                ),
            )

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val checkpointStore = InMemoryCheckpointStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-e2e",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-e2e",
                    dayOneModeCompleted = true,
                    stripMotionPhotoVideo = false,
                ),
            )
            tokenStore.saveToken("t-e2e", "tok-e2e")

            fun buildEngineWithCache(cache: MediaProbeCache): SyncEngine {
                val pairingEngine = MediaPairingEngine(countingProcessor, cache)
                val scanner = object : MediaScanner {
                    override suspend fun scanIndex(
                        selectedFolders: Set<String>,
                        skipRawDng: Boolean,
                    ): List<MediaIndexEntry> = emptyList()

                    override suspend fun probeAndPair(
                        entries: List<MediaIndexEntry>,
                        selectedFolders: Set<String>,
                        skipRawDng: Boolean,
                    ): List<MediaCandidate> = scanCandidates(selectedFolders, skipRawDng)

                    override suspend fun scanCandidates(
                        selectedFolders: Set<String>,
                        skipRawDng: Boolean,
                    ): List<MediaCandidate> {
                        val records = currentFileRefs().map { fileRef ->
                            MediaStoreScanner.probeImageRecord(
                                fileRef = fileRef,
                                fallbackTimestampMs = fallbackMs,
                                exifMetadataReader = exifReader,
                                probeCache = cache,
                            )
                        }
                        return pairingEngine.filterAndPair(
                            records = records,
                            selectedFolders = selectedFolders,
                            skipRawDng = skipRawDng,
                            detectMotionPhotos = true,
                        )
                    }

                    override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
                }
                val transport = HttpReceiverTransport()
                return SyncEngine(
                    targetRepository = targetRepo,
                    tokenStore = tokenStore,
                    checkpointStore = checkpointStore,
                    mediaScanner = scanner,
                    motionPhotoProcessor = countingProcessor,
                    transport = transport,
                    endpointResolver = DefaultEndpointResolver(transport),
                    deviceNameProvider = { "Pixel 9" },
                    probeCache = cache,
                )
            }

            // 1. First scan + pair + dedup sync reads each new file strictly once.
            val firstCache = FileMediaProbeCache(cacheFile)
            val firstEngine = buildEngineWithCache(firstCache)
            val firstResult = firstEngine.syncTarget("t-e2e")
            assertTrue("Expected Success, got $firstResult", firstResult is SyncResult.Success)
            val firstSummary = (firstResult as SyncResult.Success).summary
            assertEquals(2, firstSummary.scannedCount)
            assertEquals(0, firstSummary.uploadedCount)
            assertEquals(2, firstSummary.duplicateCount)
            assertEquals(1, staticReads.get())
            assertEquals(1, motionReads.get())
            assertEquals(0, motionProcessorCalls.get())
            assertEquals(setOf(staticHashV1, motionHashV1), receiver.fingerprintCheckRequests.last().toSet())
            assertTrue("Expected cache file persisted on disk", cacheFile.exists() && cacheFile.length() > 0L)

            val persistedStatic = firstCache.get("content://e2e/static", staticBytes.size.toLong(), staticModified)
            val persistedMotion = firstCache.get("content://e2e/motion", motionBytes.size.toLong(), motionModified)
            assertNotNull(persistedStatic)
            assertNotNull(persistedMotion)
            assertEquals(staticHashV1, persistedStatic!!.sha256)
            assertEquals(false, persistedStatic.isMotionPhoto)
            assertTrue(persistedStatic.metadataProbed)
            assertEquals(motionHashV1, persistedMotion!!.sha256)
            assertEquals(true, persistedMotion.isMotionPhoto)
            assertTrue(persistedMotion.metadataProbed)

            // 2. Simulate app cold restart by rebuilding FileMediaProbeCache from disk -> 0 reads.
            val restartedCache = FileMediaProbeCache(cacheFile)
            val restartedEngine = buildEngineWithCache(restartedCache)
            val secondResult = restartedEngine.syncTarget("t-e2e")
            assertTrue("Expected Success, got $secondResult", secondResult is SyncResult.Success)
            val secondSummary = (secondResult as SyncResult.Success).summary
            assertEquals(2, secondSummary.scannedCount)
            assertEquals(0, secondSummary.uploadedCount)
            assertEquals(2, secondSummary.duplicateCount)
            assertEquals(1, staticReads.get())
            assertEquals(1, motionReads.get())
            assertEquals(0, motionProcessorCalls.get())

            // 3. Changing sizeBytes invalidates static JPEG cache entry, recomputes once, and uploads.
            val updatedStaticBytes = MotionPhotoParserTest.buildSyntheticJpeg(
                xmpXml = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">v2-resized</x:xmpmeta>",
            )
            assertNotEquals(staticBytes.size, updatedStaticBytes.size)
            staticBytes = updatedStaticBytes
            val staticHashV2 = HashUtils.sha256Hex(staticBytes)
            val sizeChangedResult = restartedEngine.syncTarget("t-e2e")
            assertTrue("Expected Success, got $sizeChangedResult", sizeChangedResult is SyncResult.Success)
            val sizeChangedSummary = (sizeChangedResult as SyncResult.Success).summary
            assertEquals(1, sizeChangedSummary.uploadedCount)
            assertEquals(1, sizeChangedSummary.duplicateCount)
            // +1 for single-pass probe/hash, +1 for upload stream; motion file stays untouched.
            assertEquals(3, staticReads.get())
            assertEquals(1, motionReads.get())
            assertEquals(0, motionProcessorCalls.get())
            val staticCommit = receiver.commits.last()
            assertEquals("photo", staticCommit["media_type"]!!.jsonPrimitive.content)
            assertEquals(staticHashV2, staticCommit["original_sha256"]!!.jsonPrimitive.content)
            assertEquals(staticHashV2, staticCommit["payload_sha256"]!!.jsonPrimitive.content)
            assertArrayEquals(staticBytes, receiver.committedPrimaryBytes[staticHashV2])

            // 4. Changing dateModifiedSeconds with identical sizeBytes invalidates Motion Photo and uploads.
            val updatedMotionBytes = motionBytes.copyOf()
            updatedMotionBytes[updatedMotionBytes.size - 1] =
                (updatedMotionBytes[updatedMotionBytes.size - 1].toInt() xor 0x5A).toByte()
            assertEquals(motionBytes.size, updatedMotionBytes.size)
            motionBytes = updatedMotionBytes
            motionModified += 60L
            val motionHashV2 = HashUtils.sha256Hex(motionBytes)
            assertNotEquals(motionHashV1, motionHashV2)

            val dateChangedResult = restartedEngine.syncTarget("t-e2e")
            assertTrue("Expected Success, got $dateChangedResult", dateChangedResult is SyncResult.Success)
            val dateChangedSummary = (dateChangedResult as SyncResult.Success).summary
            assertEquals(1, dateChangedSummary.uploadedCount)
            assertEquals(1, dateChangedSummary.duplicateCount)
            // +1 for single-pass probe/hash, +1 for upload stream; static file stays untouched.
            assertEquals(3, staticReads.get())
            assertEquals(3, motionReads.get())
            assertEquals(0, motionProcessorCalls.get())
            val motionCommit = receiver.commits.last()
            assertEquals("motion_photo", motionCommit["media_type"]!!.jsonPrimitive.content)
            assertFalse(motionCommit["stripped_static"]!!.jsonPrimitive.boolean)
            assertEquals(motionHashV2, motionCommit["original_sha256"]!!.jsonPrimitive.content)
            assertEquals(motionHashV2, motionCommit["payload_sha256"]!!.jsonPrimitive.content)
            assertArrayEquals(motionBytes, receiver.committedPrimaryBytes[motionHashV2])

            // 5. Another cold restart after updates performs 0 reads for both updated files.
            val postUpdateCache = FileMediaProbeCache(cacheFile)
            val postUpdateEngine = buildEngineWithCache(postUpdateCache)
            val finalResult = postUpdateEngine.syncTarget("t-e2e")
            assertTrue("Expected Success, got $finalResult", finalResult is SyncResult.Success)
            assertEquals(0, (finalResult as SyncResult.Success).summary.uploadedCount)
            assertEquals(2, (finalResult as SyncResult.Success).summary.duplicateCount)
            assertEquals(3, staticReads.get())
            assertEquals(3, motionReads.get())
            assertEquals(0, motionProcessorCalls.get())
        } finally {
            receiver.server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    private fun createEngine(
        targetRepo: TargetRepository,
        tokenStore: TokenStore,
        checkpointStore: UploadCheckpointStore,
        candidates: List<MediaCandidate>,
        motionPhotoProcessor: MotionPhotoProcessor = NoOpMotionPhotoProcessor,
        chunkSizeBytes: Int = SyncEngine.DEFAULT_CHUNK_SIZE_BYTES,
        probeCache: MediaProbeCache = InMemoryMediaProbeCache(),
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
            probeCache = probeCache,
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
        val baselineRequests = CopyOnWriteArrayList<kotlinx.serialization.json.JsonObject>()
        val fingerprintCheckRequests = CopyOnWriteArrayList<List<String>>()
        val committedPrimaryBytes = ConcurrentHashMap<String, ByteArray>()
        val committedCompanionBytes = ConcurrentHashMap<String, ByteArray>()
        val chunkContentTypes = CopyOnWriteArrayList<String>()
        val chunkOffsetsByUploadId = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
        val statusQueries = CopyOnWriteArrayList<String>()
        val mismatchInjected = AtomicBoolean(false)
        val failNextCommit = AtomicBoolean(false)
        val failNextBaseline = AtomicBoolean(false)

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
                            fingerprintCheckRequests.add(hashes)
                            val existing = hashes.filter { it in ledger }
                            val missing = hashes.filterNot { it in ledger }
                            val existingJson = existing.joinToString(",") { "\"$it\"" }
                            val missingJson = missing.joinToString(",") { "\"$it\"" }
                            ok("""{"existing":[$existingJson],"missing":[$missingJson]}""")
                        }

                        path == "/api/v1/fingerprints/baseline" && request.method == "POST" -> {
                            if (failNextBaseline.compareAndSet(true, false)) {
                                return err(500, "internal_error", "simulated baseline failure")
                            }
                            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            baselineRequests.add(body)
                            val items = body["items"]!!.jsonArray
                            var recorded = 0
                            var alreadyExisted = 0
                            for (elem in items) {
                                val item = elem.jsonObject
                                val origHash = item["original_sha256"]!!.jsonPrimitive.content
                                val inserted = ledger.add(origHash)
                                if (inserted) {
                                    recorded++
                                } else {
                                    alreadyExisted++
                                }
                                val mediaType = item["media_type"]!!.jsonPrimitive.content
                                val compHash = item["companion_original_sha256"]?.jsonPrimitive?.content
                                if (mediaType == "live_photo_pair" && !compHash.isNullOrEmpty()) {
                                    ledger.add(compHash)
                                }
                            }
                            ok("""{"recorded":$recorded,"already_existed":$alreadyExisted}""")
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
                            if (failNextCommit.compareAndSet(true, false)) {
                                return err(500, "internal_error", "simulated commit failure")
                            }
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
        override suspend fun scanIndex(
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaIndexEntry> = emptyList()

        override suspend fun probeAndPair(
            entries: List<MediaIndexEntry>,
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaCandidate> = items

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
        override val targetsLoaded: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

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
