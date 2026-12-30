package com.photosend.android.sync

import com.photosend.android.data.FileLocalBaselineStore
import com.photosend.android.data.FileMediaProbeCache
import com.photosend.android.media.MediaPairingEngine
import com.photosend.android.model.DayOneChoice
import com.photosend.android.model.LocalBaselineEntry
import com.photosend.android.model.LocalBaselineException
import com.photosend.android.model.LocalBaselineStore
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.MediaIndexEntry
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class DayOneBaselineTest {

    @Test
    fun newOnlyCreatesLocalSnapshotWithZeroIoZeroCacheAndZeroNetworkIgnoringSkipRawDng() = runTest {
        val server = MockWebServer()
        val anyRequests = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                anyRequests.add("${request.method} ${request.path}")
                return MockResponse().setResponseCode(500)
            }
        }
        server.start()
        val tempDir = Files.createTempDirectory("photosend-dayone-zeroio-").toFile()
        try {
            val probeCacheFile = File(tempDir, FileMediaProbeCache.DEFAULT_FILE_NAME)
            val baselineStore = FileLocalBaselineStore(File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME))
            val streamOpens = AtomicInteger(0)
            val videoProbes = AtomicInteger(0)
            val skipRawFlagsSeen = CopyOnWriteArrayList<Boolean>()

            val indexEntries = buildList {
                // Dual-file live photo pair (primary + companion video)
                add(
                    MediaIndexEntry(
                        file = MediaFileRef(
                            filename = "LIVE_0.heic",
                            mimeType = "image/heic",
                            sizeBytes = 100L,
                            relativeFolder = "DCIM/Camera",
                            uriString = "content://media/live_0",
                            openInputStream = {
                                streamOpens.incrementAndGet()
                                error("NEW_ONLY must not open input stream")
                            },
                            dateModifiedSeconds = 1_700_000_000L,
                        ),
                        isVideo = false,
                    ),
                )
                add(
                    MediaIndexEntry(
                        file = MediaFileRef(
                            filename = "LIVE_0.mov",
                            mimeType = "video/quicktime",
                            sizeBytes = 200L,
                            relativeFolder = "DCIM/Camera",
                            uriString = "content://media/live_0_mov",
                            openInputStream = {
                                streamOpens.incrementAndGet()
                                error("NEW_ONLY must not open companion stream")
                            },
                            dateModifiedSeconds = 1_700_000_000L,
                        ),
                        isVideo = true,
                        durationMs = 2_000L,
                    ),
                )
                // Existing RAW DNG included even though target.skipRawDng == true
                add(
                    MediaIndexEntry(
                        file = MediaFileRef(
                            filename = "RAW_1.dng",
                            mimeType = "image/x-adobe-dng",
                            sizeBytes = 300L,
                            relativeFolder = "DCIM/Camera",
                            uriString = "content://media/raw_1",
                            openInputStream = {
                                streamOpens.incrementAndGet()
                                error("NEW_ONLY must not open dng stream")
                            },
                            dateModifiedSeconds = 1_700_000_001L,
                        ),
                        isVideo = false,
                    ),
                )
                repeat(1003) { i ->
                    add(
                        MediaIndexEntry(
                            file = MediaFileRef(
                                filename = "IMG_$i.jpg",
                                mimeType = "image/jpeg",
                                sizeBytes = (50 + i).toLong(),
                                relativeFolder = "DCIM/Camera",
                                uriString = "content://media/$i",
                                openInputStream = {
                                    streamOpens.incrementAndGet()
                                    error("NEW_ONLY must not open photo stream")
                                },
                                dateModifiedSeconds = 1_700_000_100L + i,
                            ),
                            isVideo = false,
                        ),
                    )
                }
            }

            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t1",
                    name = "Receiver",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "dev-1",
                    dayOneModeCompleted = false,
                    skipRawDng = true,
                ),
            )
            tokenStore.saveToken("t1", "tok-secret-1")

            val scanner = object : MediaScanner {
                override suspend fun scanIndex(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaIndexEntry> {
                    skipRawFlagsSeen.add(skipRawDng)
                    return indexEntries
                }

                override suspend fun probeAndPair(
                    entries: List<MediaIndexEntry>,
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> {
                    videoProbes.incrementAndGet()
                    error("NEW_ONLY must never enter Stage 2 probeAndPair")
                }

                override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
            }

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = scanner,
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel Test" },
                localBaselineStore = baselineStore,
            )

            val result = engine.applyDayOneChoice("t1", DayOneChoice.NEW_ONLY)
            assertTrue("Expected Success, got $result", result is SyncResult.Success)
            val summary = (result as SyncResult.Success).summary
            assertEquals(indexEntries.size, summary.scannedCount)
            assertEquals(indexEntries.size, summary.baselineRecordedCount)
            assertEquals(0, summary.uploadedCount)
            assertNull(summary.endpointUsed)

            assertEquals(listOf(false), skipRawFlagsSeen)
            assertEquals(0, streamOpens.get())
            assertEquals(0, videoProbes.get())
            assertFalse("media_probe_cache.ndjson must not be created", probeCacheFile.exists())
            assertTrue("Expected zero network requests, got $anyRequests", anyRequests.isEmpty())

            val persisted = baselineStore.load("t1")
            assertNotNull(persisted)
            assertEquals(indexEntries.size, persisted!!.size)
            assertTrue(persisted.any { it.displayName == "RAW_1.dng" })
            assertTrue(persisted.any { it.displayName == "LIVE_0.mov" })

            val updatedTarget = targetRepo.getTarget("t1")!!
            assertTrue(updatedTarget.dayOneModeCompleted)
            assertTrue(updatedTarget.usesLocalBaseline)
            assertEquals(indexEntries.size, updatedTarget.baselineEntryCount)
            assertNotNull(updatedTarget.lastSyncAt)
            assertNull(updatedTarget.lastError)
        } finally {
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun newOnlySaveFailureLeavesTargetIncomplete() = runTest {
        val failingStore = object : LocalBaselineStore {
            override fun load(targetId: String): List<LocalBaselineEntry>? = null
            override fun save(targetId: String, entries: List<LocalBaselineEntry>) {
                throw IOException("disk full")
            }
            override fun delete(targetId: String) = Unit
        }

        val targetRepo = InMemoryTargetRepo()
        targetRepo.upsertTarget(
            Target(
                id = "t-save-fail",
                name = "R",
                lanHost = "127.0.0.1",
                port = 8080,
                deviceId = "d-1",
                dayOneModeCompleted = false,
            ),
        )

        val transport = HttpReceiverTransport()
        val engine = SyncEngine(
            targetRepository = targetRepo,
            tokenStore = InMemoryTokenStore(),
            checkpointStore = InMemoryCheckpointStore(),
            mediaScanner = FakeMediaScanner(
                indexEntries = listOf(
                    MediaIndexEntry(
                        file = MediaFileRef(
                            filename = "IMG_1.jpg",
                            mimeType = "image/jpeg",
                            sizeBytes = 100L,
                            relativeFolder = "DCIM/Camera",
                            uriString = "content://media/1",
                            openInputStream = { error("Must not open stream") },
                            dateModifiedSeconds = 1_700_000_000L,
                        ),
                        isVideo = false,
                    ),
                ),
            ),
            motionPhotoProcessor = NoOpMotionPhotoProcessor,
            transport = transport,
            endpointResolver = DefaultEndpointResolver(transport),
            deviceNameProvider = { "Pixel" },
            localBaselineStore = failingStore,
        )

        val result = engine.applyDayOneChoice("t-save-fail", DayOneChoice.NEW_ONLY)
        assertTrue(result is SyncResult.Failure)

        val target = targetRepo.getTarget("t-save-fail")!!
        assertFalse(target.dayOneModeCompleted)
        assertFalse(target.usesLocalBaseline)
        assertEquals(0, target.baselineEntryCount)
        assertNotNull(target.lastError)
    }

    @Test
    fun incrementalSyncSkipsBaselineWithZeroReadsAndAllowsNewEditsAndOldExifAndRawToggle() = runTest {
        val receiver = RecordingReceiver()
        receiver.server.start()
        val tempDir = Files.createTempDirectory("photosend-incremental-").toFile()
        try {
            val baselineStore = FileLocalBaselineStore(File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME))
            val oldStreamOpens = AtomicInteger(0)
            val oldVideoProbes = AtomicInteger(0)

            val oldPhotoBytes = "old-photo".toByteArray()
            val oldDngBytes = "old-dng".toByteArray()
            val oldEditedBytesV1 = "edited-v1".toByteArray()
            val oldEditedBytesV2 = "edited-v2-hdr-final".toByteArray()
            val newBurst1Bytes = "burst-1".toByteArray()
            val newBurst2Bytes = "burst-2".toByteArray()
            val newOldExifBytes = "old-exif-imported".toByteArray()
            val newDngBytes = "new-dng".toByteArray()
            val clockRollbackBytes = "clock-rollback".toByteArray()

            val dayOneEntries = listOf(
                indexEntry("OLD_REBUILT.jpg", "DCIM/Camera", "content://old/1", oldPhotoBytes, 1_700_000_000L, opens = oldStreamOpens),
                indexEntry("OLD_VIDEO.mp4", "DCIM/Camera", "content://old/vid", "old-video-bytes".toByteArray(), 1_700_000_000L, isVideo = true, durationMs = 20_000L, opens = oldStreamOpens),
                indexEntry("OLD_BEFORE_RENAME.jpg", "DCIM/Camera", "content://old/rename", "rename-bytes".toByteArray(), 1_700_000_001L, opens = oldStreamOpens),
                indexEntry("OLD_RAW.dng", "DCIM/Camera", "content://old/dng", oldDngBytes, 1_700_000_002L, mime = "image/x-adobe-dng", opens = oldStreamOpens),
                indexEntry("OLD_EDITED.jpg", "DCIM/Camera", "content://old/edit", oldEditedBytesV1, 1_700_000_003L, opens = oldStreamOpens),
                indexEntry("OLD_DIRTY.jpg", "DCIM/Camera", "content://old/dirty", "dirty-bytes".toByteArray(), 0L, opens = oldStreamOpens),
            )

            var currentEntries = dayOneEntries
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-inc",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-inc",
                    dayOneModeCompleted = false,
                    skipRawDng = true,
                ),
            )
            tokenStore.saveToken("t-inc", "tok-inc")

            val scanner = object : MediaScanner {
                override suspend fun scanIndex(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaIndexEntry> {
                    return if (skipRawDng) {
                        currentEntries.filterNot { it.filename.endsWith(".dng", ignoreCase = true) }
                    } else {
                        currentEntries
                    }
                }

                override suspend fun probeAndPair(
                    entries: List<MediaIndexEntry>,
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> {
                    val out = mutableListOf<MediaCandidate>()
                    for (e in entries) {
                        if (e.isVideo) {
                            oldVideoProbes.incrementAndGet()
                        }
                        val takenAt = if (e.filename == "IMPORTED_OLD_EXIF.jpg") {
                            "2019-03-04T05:06:07Z"
                        } else {
                            "2026-01-02T15:04:05Z"
                        }
                        out.add(
                            MediaCandidate(
                                primary = e.file,
                                mediaType = if (e.isVideo) MediaType.VIDEO else MediaType.PHOTO,
                                takenAt = takenAt,
                                relativeFolder = MediaPairingEngine.normalizeRelativeFolder(e.relativeFolder),
                            ),
                        )
                    }
                    return out
                }

                override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
            }

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = scanner,
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
                localBaselineStore = baselineStore,
            )

            // Step 1: Day-1 NEW_ONLY snapshots everything including OLD_RAW.dng with zero I/O.
            val initRes = engine.applyDayOneChoice("t-inc", DayOneChoice.NEW_ONLY)
            assertTrue("Expected Success, got $initRes", initRes is SyncResult.Success)
            assertEquals(0, oldStreamOpens.get())
            assertEquals(0, oldVideoProbes.get())
            assertEquals(6, targetRepo.getTarget("t-inc")!!.baselineEntryCount)

            // Step 2: Turn off skipRawDng; MediaStore rebuilt (URI changed), in-place rename,
            // post-shot HDR overwrite, same-second bursts, clock rollback, old EXIF import, new DNG.
            targetRepo.updateTarget("t-inc") { it.copy(skipRawDng = false) }
            currentEntries = listOf(
                // Baseline hit via stableKey despite URI change -> 0 reads.
                indexEntry("OLD_REBUILT.jpg", "DCIM/Camera", "content://rebuilt/101", oldPhotoBytes, 1_700_000_000L, opens = oldStreamOpens),
                // Baseline hit -> 0 reads, 0 video probes.
                indexEntry("OLD_VIDEO.mp4", "DCIM/Camera", "content://old/vid", "old-video-bytes".toByteArray(), 1_700_000_000L, isVideo = true, durationMs = 20_000L, opens = oldStreamOpens),
                // Baseline hit via uriKey despite rename -> 0 reads.
                indexEntry("OLD_AFTER_RENAME.jpg", "DCIM/Camera", "content://old/rename", "rename-bytes".toByteArray(), 1_700_000_001L, opens = oldStreamOpens),
                // Old .dng was snapshotted despite skipRawDng=true -> must NOT flood now!
                indexEntry("OLD_RAW.dng", "DCIM/Camera", "content://old/dng", oldDngBytes, 1_700_000_002L, mime = "image/x-adobe-dng", opens = oldStreamOpens),
                // Dirty baseline row (mtime=0) -> still pruned when size matches.
                indexEntry("OLD_DIRTY.jpg", "DCIM/Camera", "content://old/dirty-new", "dirty-bytes".toByteArray(), 1_700_000_010L, opens = oldStreamOpens),
                // Post-shot HDR overwrite (size & mtime changed) -> uploaded.
                indexEntry("OLD_EDITED.jpg", "DCIM/Camera", "content://old/edit", oldEditedBytesV2, 1_700_000_050L),
                // Same-second burst & pairing-instant shot -> uploaded.
                indexEntry("BURST_1.jpg", "DCIM/Camera", "content://new/b1", newBurst1Bytes, 1_700_000_000L),
                indexEntry("BURST_2.jpg", "DCIM/Camera", "content://new/b2", newBurst2Bytes, 1_700_000_000L),
                // System clock rolled back below pairing moment -> uploaded.
                indexEntry("CLOCK_ROLLBACK.jpg", "DCIM/Camera", "content://new/cr", clockRollbackBytes, 1_600_000_000L),
                // Old EXIF takenAt imported newly -> uploaded.
                indexEntry("IMPORTED_OLD_EXIF.jpg", "DCIM/Camera", "content://new/exif", newOldExifBytes, 1_700_000_200L),
                // New DNG after toggling skipRawDng=false -> uploaded.
                indexEntry("NEW_RAW.dng", "DCIM/Camera", "content://new/dng", newDngBytes, 1_700_000_300L, mime = "image/x-adobe-dng"),
            )

            val syncRes = engine.syncTarget("t-inc")
            assertTrue("Expected Success, got $syncRes", syncRes is SyncResult.Success)
            val summary = (syncRes as SyncResult.Success).summary
            assertEquals(6, summary.uploadedCount)
            assertEquals(0, oldStreamOpens.get())
            assertEquals(0, oldVideoProbes.get())
            assertEquals(
                setOf(
                    "OLD_EDITED.jpg",
                    "BURST_1.jpg",
                    "BURST_2.jpg",
                    "CLOCK_ROLLBACK.jpg",
                    "IMPORTED_OLD_EXIF.jpg",
                    "NEW_RAW.dng",
                ),
                receiver.committedFilenames.toSet(),
            )
        } finally {
            receiver.server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncTargetFailsClosedOnMissingCorruptedOrTruncatedBaselineWithZeroNetwork() = runTest {
        val server = MockWebServer()
        val anyRequests = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                anyRequests.add("${request.method} ${request.path}")
                return MockResponse().setResponseCode(500)
            }
        }
        server.start()
        val tempDir = Files.createTempDirectory("photosend-failclosed-").toFile()
        try {
            val baselineStore = FileLocalBaselineStore(File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME))
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = FakeMediaScanner(),
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
                localBaselineStore = baselineStore,
            )

            // 1. Missing file with baselineEntryCount > 0 -> Fail-Closed.
            targetRepo.upsertTarget(
                Target(
                    id = "t-missing",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "d-1",
                    dayOneModeCompleted = true,
                    usesLocalBaseline = true,
                    baselineEntryCount = 2,
                ),
            )
            tokenStore.saveToken("t-missing", "tok-1")
            val missingRes = engine.syncTarget("t-missing")
            assertTrue(missingRes is SyncResult.Failure)
            assertNotNull(targetRepo.getTarget("t-missing")!!.lastError)

            // 2. Corrupted JSON -> Fail-Closed.
            targetRepo.upsertTarget(
                Target(
                    id = "t-corrupt",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "d-2",
                    dayOneModeCompleted = true,
                    usesLocalBaseline = true,
                    baselineEntryCount = 1,
                ),
            )
            tokenStore.saveToken("t-corrupt", "tok-2")
            baselineStore.fileFor("t-corrupt").apply {
                parentFile?.mkdirs()
                writeText("{broken\n")
            }
            val corruptRes = engine.syncTarget("t-corrupt")
            assertTrue(corruptRes is SyncResult.Failure)
            assertNotNull(targetRepo.getTarget("t-corrupt")!!.lastError)

            // 3. Row count < baselineEntryCount -> Fail-Closed.
            targetRepo.upsertTarget(
                Target(
                    id = "t-short",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "d-3",
                    dayOneModeCompleted = true,
                    usesLocalBaseline = true,
                    baselineEntryCount = 2,
                ),
            )
            tokenStore.saveToken("t-short", "tok-3")
            baselineStore.save(
                "t-short",
                listOf(LocalBaselineEntry("DCIM/Camera", "A.jpg", "content://1", 10L, 100L)),
            )
            val shortRes = engine.syncTarget("t-short")
            assertTrue(shortRes is SyncResult.Failure)
            assertNotNull(targetRepo.getTarget("t-short")!!.lastError)

            // 4. baselineEntryCount == 0 and file exists but corrupted -> Fail-Closed.
            targetRepo.upsertTarget(
                Target(
                    id = "t-zero-corrupt",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "d-4",
                    dayOneModeCompleted = true,
                    usesLocalBaseline = true,
                    baselineEntryCount = 0,
                ),
            )
            tokenStore.saveToken("t-zero-corrupt", "tok-4")
            baselineStore.fileFor("t-zero-corrupt").apply {
                parentFile?.mkdirs()
                writeText("not-json\n")
            }
            val zeroCorruptRes = engine.syncTarget("t-zero-corrupt")
            assertTrue(zeroCorruptRes is SyncResult.Failure)
            assertNotNull(targetRepo.getTarget("t-zero-corrupt")!!.lastError)

            assertTrue("Fail-Closed must emit 0 network requests, got $anyRequests", anyRequests.isEmpty())
        } finally {
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun syncTargetAllowsMissingBaselineWhenEntryCountIsZero() = runTest {
        val receiver = RecordingReceiver()
        receiver.server.start()
        val tempDir = Files.createTempDirectory("photosend-empty-baseline-").toFile()
        try {
            val baselineStore = FileLocalBaselineStore(File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME))
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-zero-ok",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "d-0",
                    dayOneModeCompleted = true,
                    usesLocalBaseline = true,
                    baselineEntryCount = 0,
                ),
            )
            tokenStore.saveToken("t-zero-ok", "tok-0")

            val newPhoto = indexEntry("FIRST.jpg", "DCIM/Camera", "content://new/1", "first-bytes".toByteArray(), 1_700_000_000L)
            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = FakeMediaScanner(indexEntries = listOf(newPhoto)),
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
                localBaselineStore = baselineStore,
            )

            val res = engine.syncTarget("t-zero-ok")
            assertTrue("Expected Success, got $res", res is SyncResult.Success)
            assertEquals(1, (res as SyncResult.Success).summary.uploadedCount)
            assertEquals(listOf("FIRST.jpg"), receiver.committedFilenames)
        } finally {
            receiver.server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun enableFolderWithBaselineMergesZeroIoAndFailsClosedWithoutMutatingTarget() = runTest {
        val tempDir = Files.createTempDirectory("photosend-enable-folder-").toFile()
        try {
            val baselineStore = FileLocalBaselineStore(File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME))
            val existing = listOf(
                LocalBaselineEntry("DCIM/Camera", "CAM_1.jpg", "content://cam/1", 100L, 1_700_000_000L),
            )
            baselineStore.save("t-folder", existing)

            val targetRepo = InMemoryTargetRepo()
            targetRepo.upsertTarget(
                Target(
                    id = "t-folder",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = 8080,
                    deviceId = "d-f",
                    dayOneModeCompleted = true,
                    usesLocalBaseline = true,
                    baselineEntryCount = 1,
                    selectedFolders = setOf("DCIM/Camera"),
                    skipRawDng = true,
                ),
            )

            val seenScanArgs = CopyOnWriteArrayList<Pair<Set<String>, Boolean>>()
            val scanner = object : MediaScanner {
                override suspend fun scanIndex(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaIndexEntry> {
                    seenScanArgs.add(selectedFolders to skipRawDng)
                    return listOf(
                        indexEntry("SHOT_1.png", "Pictures/Screenshots/", "content://ss/1", ByteArray(200), 1_700_000_001L, mime = "image/png"),
                        indexEntry("SHOT_2.dng", "Pictures/Screenshots", "content://ss/2", ByteArray(300), 1_700_000_002L, mime = "image/x-adobe-dng"),
                    )
                }

                override suspend fun probeAndPair(
                    entries: List<MediaIndexEntry>,
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> {
                    error("enableFolderWithBaseline must not run Stage 2")
                }

                override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
            }

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = InMemoryTokenStore(),
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = scanner,
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
                localBaselineStore = baselineStore,
            )

            val okRes = engine.enableFolderWithBaseline("t-folder", "/Pictures\\Screenshots/")
            assertTrue("Expected success, got $okRes", okRes.isSuccess)
            val updated = okRes.getOrThrow()
            assertEquals(setOf("DCIM/Camera", "Pictures/Screenshots"), updated.selectedFolders)
            assertEquals(3, updated.baselineEntryCount)
            assertEquals(listOf(setOf("Pictures/Screenshots") to false), seenScanArgs)
            assertEquals(3, baselineStore.load("t-folder")!!.size)

            // Corrupt baseline and verify Fail-Closed does not touch selectedFolders or baselineEntryCount.
            baselineStore.fileFor("t-folder").writeText("{corrupt\n")
            val failRes = engine.enableFolderWithBaseline("t-folder", "Download/Telegram")
            assertTrue(failRes.isFailure)
            assertTrue(failRes.exceptionOrNull() is LocalBaselineException)
            val afterFail = targetRepo.getTarget("t-folder")!!
            assertEquals(setOf("DCIM/Camera", "Pictures/Screenshots"), afterFail.selectedFolders)
            assertEquals(3, afterFail.baselineEntryCount)
            assertNotNull(afterFail.lastError)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deleteTargetRemovesPersistedBaselineFileOnlyForDeletedTarget() = runTest {
        val tempDir = Files.createTempDirectory("photosend-delete-baseline-").toFile()
        try {
            val baselineStore = FileLocalBaselineStore(File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME))
            baselineStore.save("t-del", listOf(LocalBaselineEntry("DCIM/Camera", "A.jpg", "content://1", 10L, 100L)))
            baselineStore.save("t-keep", listOf(LocalBaselineEntry("DCIM/Camera", "B.jpg", "content://2", 20L, 200L)))
            baselineStore.tempFileForTarget("t-del").writeText("leftover")

            val targetRepo = InMemoryTargetRepo()
            targetRepo.upsertTarget(Target("t-del", "Del", "127.0.0.1", port = 8080, deviceId = "d1"))
            targetRepo.upsertTarget(Target("t-keep", "Keep", "127.0.0.1", port = 8080, deviceId = "d2"))

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = InMemoryTokenStore(),
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = FakeMediaScanner(),
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
                localBaselineStore = baselineStore,
            )

            engine.deleteTarget("t-del")
            assertFalse(baselineStore.fileFor("t-del").exists())
            assertFalse(baselineStore.tempFileForTarget("t-del").exists())
            assertTrue(baselineStore.fileFor("t-keep").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun allExistingSkipsBaselineAndUploadsNormally() = runTest {
        val receiver = RecordingReceiver()
        receiver.server.start()
        try {
            val photoBytes = "existing-photo-bytes".toByteArray()
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-all",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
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
                mediaScanner = FakeMediaScanner(candidates = listOf(candidate)),
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
            )

            val result = engine.applyDayOneChoice("t-all", DayOneChoice.ALL_EXISTING)
            assertTrue("Expected Success, got $result", result is SyncResult.Success)
            val summary = (result as SyncResult.Success).summary
            assertEquals(1, summary.uploadedCount)
            assertFalse(receiver.paths.any { it == "/api/v1/fingerprints/baseline" })
            assertTrue(receiver.paths.any { it == "/api/v1/fingerprints/check" })
            assertEquals(listOf("IMG_EXISTING.jpg"), receiver.committedFilenames)
            val updated = targetRepo.getTarget("t-all")!!
            assertTrue(updated.dayOneModeCompleted)
            assertFalse(updated.usesLocalBaseline)
            assertEquals(0, updated.baselineEntryCount)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun newOnlyWithSelectedFoldersNormalizesAndAtomicallyCommitsAllFolders() = runTest {
        val server = MockWebServer()
        val anyRequests = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                anyRequests.add("${request.method} ${request.path}")
                return MockResponse().setResponseCode(500)
            }
        }
        server.start()
        val tempDir = Files.createTempDirectory("photosend-dayone-folders-").toFile()
        try {
            val baselineStore = FileLocalBaselineStore(File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME))
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-multi",
                    name = "Receiver",
                    lanHost = "127.0.0.1",
                    port = server.port,
                    deviceId = "dev-multi",
                    dayOneModeCompleted = false,
                    selectedFolders = setOf("DCIM/Camera"),
                    skipRawDng = true,
                ),
            )
            tokenStore.saveToken("t-multi", "tok-multi")

            val seenScans = CopyOnWriteArrayList<Pair<Set<String>, Boolean>>()
            val scanner = object : MediaScanner {
                override suspend fun scanIndex(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaIndexEntry> {
                    seenScans.add(selectedFolders to skipRawDng)
                    return listOf(
                        indexEntry("CAM_1.jpg", "DCIM/Camera", "content://cam/1", ByteArray(10), 1_700_000_001L),
                        indexEntry("SHOT_1.png", "Pictures/Screenshots", "content://ss/1", ByteArray(20), 1_700_000_002L, mime = "image/png"),
                    )
                }

                override suspend fun probeAndPair(
                    entries: List<MediaIndexEntry>,
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> {
                    error("NEW_ONLY must not run Stage 2")
                }

                override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
            }

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = scanner,
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
                localBaselineStore = baselineStore,
            )

            val result = engine.applyDayOneChoice(
                targetId = "t-multi",
                choice = DayOneChoice.NEW_ONLY,
                selectedFolders = setOf("DCIM/Camera/", "/Pictures\\Screenshots/"),
            )
            assertTrue("Expected Success, got $result", result is SyncResult.Success)
            assertEquals(listOf(setOf("DCIM/Camera", "Pictures/Screenshots") to false), seenScans)
            assertTrue("Expected zero network requests, got $anyRequests", anyRequests.isEmpty())

            val updated = targetRepo.getTarget("t-multi")!!
            assertTrue(updated.dayOneModeCompleted)
            assertTrue(updated.usesLocalBaseline)
            assertEquals(setOf("DCIM/Camera", "Pictures/Screenshots"), updated.selectedFolders)
            assertEquals(2, updated.baselineEntryCount)
            assertNotNull(updated.lastSyncAt)
            assertNull(updated.lastError)
            assertEquals(2, baselineStore.load("t-multi")!!.size)
        } finally {
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun allExistingWithSelectedFoldersUpdatesFoldersAndSyncsSelected() = runTest {
        val receiver = RecordingReceiver()
        receiver.server.start()
        try {
            val targetRepo = InMemoryTargetRepo()
            val tokenStore = InMemoryTokenStore()
            targetRepo.upsertTarget(
                Target(
                    id = "t-all-folders",
                    name = "R",
                    lanHost = "127.0.0.1",
                    port = receiver.server.port,
                    deviceId = "dev-all-folders",
                    dayOneModeCompleted = false,
                    selectedFolders = setOf("DCIM/Camera"),
                    lastError = "old error",
                ),
            )
            tokenStore.saveToken("t-all-folders", "tok-all-folders")

            val seenFolders = CopyOnWriteArrayList<Set<String>>()
            val scanner = object : MediaScanner {
                override suspend fun scanIndex(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaIndexEntry> {
                    seenFolders.add(selectedFolders)
                    return emptyList()
                }

                override suspend fun probeAndPair(
                    entries: List<MediaIndexEntry>,
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> = emptyList()

                override suspend fun scanCandidates(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> {
                    seenFolders.add(selectedFolders)
                    return listOf(
                        MediaCandidate(
                            primary = MediaFileRef(
                                filename = "TRIP_1.jpg",
                                mimeType = "image/jpeg",
                                sizeBytes = 5L,
                                relativeFolder = "Pictures/Trip",
                                uriString = "content://trip/1",
                                openInputStream = { ByteArrayInputStream("hello".toByteArray()) },
                            ),
                            mediaType = MediaType.PHOTO,
                            takenAt = "2026-01-02T15:04:05Z",
                            relativeFolder = "Pictures/Trip",
                        ),
                    )
                }

                override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
            }

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = tokenStore,
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = scanner,
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
            )

            val result = engine.applyDayOneChoice(
                targetId = "t-all-folders",
                choice = DayOneChoice.ALL_EXISTING,
                selectedFolders = setOf("DCIM/Camera", "/Pictures\\Trip/"),
            )
            assertTrue("Expected Success, got $result", result is SyncResult.Success)
            assertEquals(listOf(setOf("DCIM/Camera", "Pictures/Trip")), seenFolders)
            assertEquals(listOf("TRIP_1.jpg"), receiver.committedFilenames)

            val updated = targetRepo.getTarget("t-all-folders")!!
            assertTrue(updated.dayOneModeCompleted)
            assertFalse(updated.usesLocalBaseline)
            assertEquals(setOf("DCIM/Camera", "Pictures/Trip"), updated.selectedFolders)
            assertNull(updated.lastError)
        } finally {
            receiver.server.shutdown()
        }
    }

    @Test
    fun applyDayOneChoiceRejectsEmptyOrBlankSelectedFoldersWithoutMutatingTargetOrBaseline() = runTest {
        val tempDir = Files.createTempDirectory("photosend-empty-folders-").toFile()
        try {
            val baselineStore = FileLocalBaselineStore(File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME))
            val targetRepo = InMemoryTargetRepo()
            val initialTarget = Target(
                id = "t-empty-sel",
                name = "R",
                lanHost = "127.0.0.1",
                port = 47831,
                deviceId = "d-empty",
                dayOneModeCompleted = false,
                selectedFolders = setOf("DCIM/Camera"),
            )
            targetRepo.upsertTarget(initialTarget)

            val scanCalls = AtomicInteger(0)
            val scanner = object : MediaScanner {
                override suspend fun scanIndex(
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaIndexEntry> {
                    scanCalls.incrementAndGet()
                    return emptyList()
                }

                override suspend fun probeAndPair(
                    entries: List<MediaIndexEntry>,
                    selectedFolders: Set<String>,
                    skipRawDng: Boolean,
                ): List<MediaCandidate> = emptyList()

                override suspend fun listFolders(): List<MediaFolderInfo> = emptyList()
            }

            val transport = HttpReceiverTransport()
            val engine = SyncEngine(
                targetRepository = targetRepo,
                tokenStore = InMemoryTokenStore(),
                checkpointStore = InMemoryCheckpointStore(),
                mediaScanner = scanner,
                motionPhotoProcessor = NoOpMotionPhotoProcessor,
                transport = transport,
                endpointResolver = DefaultEndpointResolver(transport),
                deviceNameProvider = { "Pixel" },
                localBaselineStore = baselineStore,
            )

            for (choice in listOf(DayOneChoice.NEW_ONLY, DayOneChoice.ALL_EXISTING)) {
                for (invalid in listOf(emptySet(), setOf("   ", "/"))) {
                    val result = engine.applyDayOneChoice("t-empty-sel", choice, invalid)
                    assertTrue("Expected Failure for $choice / $invalid", result is SyncResult.Failure)
                    assertEquals("请至少勾选 1 个同步目录", (result as SyncResult.Failure).message)
                }
            }

            assertEquals(0, scanCalls.get())
            assertNull(baselineStore.load("t-empty-sel"))
            assertEquals(initialTarget, targetRepo.getTarget("t-empty-sel"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun newOnlyWithSelectedFoldersSaveFailureLeavesFoldersAndCompletionUnchanged() = runTest {
        val failingStore = object : LocalBaselineStore {
            override fun load(targetId: String): List<LocalBaselineEntry>? = null
            override fun save(targetId: String, entries: List<LocalBaselineEntry>) {
                throw IOException("disk full")
            }
            override fun delete(targetId: String) = Unit
        }

        val targetRepo = InMemoryTargetRepo()
        targetRepo.upsertTarget(
            Target(
                id = "t-folder-save-fail",
                name = "R",
                lanHost = "127.0.0.1",
                port = 47831,
                deviceId = "d-fsf",
                dayOneModeCompleted = false,
                selectedFolders = setOf("DCIM/Camera"),
            ),
        )

        val transport = HttpReceiverTransport()
        val engine = SyncEngine(
            targetRepository = targetRepo,
            tokenStore = InMemoryTokenStore(),
            checkpointStore = InMemoryCheckpointStore(),
            mediaScanner = FakeMediaScanner(
                indexEntries = listOf(
                    indexEntry("IMG_1.jpg", "Pictures/Trip", "content://trip/1", ByteArray(10), 1_700_000_000L),
                ),
            ),
            motionPhotoProcessor = NoOpMotionPhotoProcessor,
            transport = transport,
            endpointResolver = DefaultEndpointResolver(transport),
            deviceNameProvider = { "Pixel" },
            localBaselineStore = failingStore,
        )

        val result = engine.applyDayOneChoice(
            targetId = "t-folder-save-fail",
            choice = DayOneChoice.NEW_ONLY,
            selectedFolders = setOf("DCIM/Camera", "Pictures/Trip"),
        )
        assertTrue(result is SyncResult.Failure)

        val target = targetRepo.getTarget("t-folder-save-fail")!!
        assertFalse(target.dayOneModeCompleted)
        assertFalse(target.usesLocalBaseline)
        assertEquals(0, target.baselineEntryCount)
        assertEquals(setOf("DCIM/Camera"), target.selectedFolders)
        assertNotNull(target.lastError)
    }

    private fun indexEntry(
        filename: String,
        folder: String,
        uriString: String,
        bytes: ByteArray,
        dateModifiedSeconds: Long,
        mime: String = "image/jpeg",
        isVideo: Boolean = false,
        durationMs: Long = 0L,
        opens: AtomicInteger? = null,
    ): MediaIndexEntry = MediaIndexEntry(
        file = MediaFileRef(
            filename = filename,
            mimeType = mime,
            sizeBytes = bytes.size.toLong(),
            relativeFolder = folder,
            uriString = uriString,
            openInputStream = {
                opens?.incrementAndGet()
                ByteArrayInputStream(bytes)
            },
            dateModifiedSeconds = dateModifiedSeconds,
        ),
        isVideo = isVideo,
        durationMs = durationMs,
    )

    private class RecordingReceiver {
        val server = MockWebServer()
        val paths = CopyOnWriteArrayList<String>()
        val committedFilenames = CopyOnWriteArrayList<String>()
        private val stagedBytes = ConcurrentHashMap<String, ByteArray>()

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    paths.add(path)
                    return when {
                        path == "/api/v1/health" -> jsonResponse("""{"status":"ok","version":"0.1","receiver_name":"R"}""")
                        path == "/api/v1/fingerprints/check" -> {
                            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            val hashes = body["hashes"]!!.jsonArray.map { it.jsonPrimitive.content }
                            val missingJson = hashes.joinToString(",") { "\"$it\"" }
                            jsonResponse("""{"existing":[],"missing":[$missingJson]}""")
                        }
                        path.startsWith("/api/v1/uploads/") && path.endsWith("/chunks") -> {
                            val uploadId = path.removePrefix("/api/v1/uploads/").removeSuffix("/chunks")
                            val chunk = request.body.readByteArray()
                            val next = (stagedBytes[uploadId] ?: ByteArray(0)) + chunk
                            stagedBytes[uploadId] = next
                            jsonResponse("""{"upload_id":"$uploadId","part":"primary","received_bytes":${next.size}}""")
                        }
                        path.startsWith("/api/v1/uploads/") && path.endsWith("/commit") -> {
                            val commit = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            val hash = commit["original_sha256"]!!.jsonPrimitive.content
                            committedFilenames.add(commit["filename"]!!.jsonPrimitive.content)
                            jsonResponse(
                                """{"status":"imported","original_sha256":"$hash","destination":"local_folder","degraded_static":false}""",
                            )
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        }

        private fun jsonResponse(body: String): MockResponse {
            return MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(body)
        }
    }

    private class FakeMediaScanner(
        private val candidates: List<MediaCandidate> = emptyList(),
        private val indexEntries: List<MediaIndexEntry> = emptyList(),
    ) : MediaScanner {
        override suspend fun scanIndex(
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaIndexEntry> = indexEntries

        override suspend fun probeAndPair(
            entries: List<MediaIndexEntry>,
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaCandidate> = entries.map { entry ->
            MediaCandidate(
                primary = entry.file,
                mediaType = if (entry.isVideo) MediaType.VIDEO else MediaType.PHOTO,
                takenAt = "2026-01-02T15:04:05Z",
                relativeFolder = MediaPairingEngine.normalizeRelativeFolder(entry.relativeFolder),
            )
        }

        override suspend fun scanCandidates(
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
        ): List<MediaCandidate> = candidates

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
