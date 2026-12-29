package com.photosend.android.media

import com.photosend.android.model.DEFAULT_SELECTED_FOLDERS
import com.photosend.android.model.InMemoryMediaProbeCache
import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MediaProbeCacheEntry
import com.photosend.android.model.MotionPhotoProcessor
import com.photosend.android.model.MotionPhotoResult
import com.photosend.android.protocol.GpsCoordinates
import com.photosend.android.protocol.MediaType
import com.photosend.android.protocol.ProtocolValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

class MediaScannerPairingTest {

    private val engine = MediaPairingEngine(MotionPhotoParser())
    private val exifReader = ExifMetadataReader { ZoneOffset.ofHours(8) }

    @Test
    fun normalizeRelativeFolder_unifiesSlashesAndTrims() {
        assertEquals("DCIM/Camera", MediaPairingEngine.normalizeRelativeFolder("DCIM/Camera/"))
        assertEquals("DCIM/Camera", MediaPairingEngine.normalizeRelativeFolder("/DCIM/Camera/"))
        assertEquals("DCIM/Camera", MediaPairingEngine.normalizeRelativeFolder("\\DCIM\\Camera\\"))
        assertEquals("DCIM/Camera", MediaPairingEngine.normalizeRelativeFolder("  DCIM//Camera/// "))
        assertEquals("", MediaPairingEngine.normalizeRelativeFolder("/"))
        assertEquals("", MediaPairingEngine.normalizeRelativeFolder("   "))
    }

    @Test
    fun defaultFolders_onlyIncludesDcimCameraAndIgnoresScreenshotsAndChats() {
        val records = listOf(
            record("CAM_1.jpg", "DCIM/Camera/", takenAt = "2026-01-02T10:00:00+08:00"),
            record("CAM_2.jpg", "/DCIM/Camera", takenAt = "2026-01-02T10:01:00+08:00"),
            record("SCREEN_1.png", "Pictures/Screenshots/", mime = "image/png", takenAt = "2026-01-02T10:02:00+08:00"),
            record("WX_1.jpg", "Pictures/WeiXin/", takenAt = "2026-01-02T10:03:00+08:00"),
            record("TG_1.jpg", "Download/Telegram/", takenAt = "2026-01-02T10:04:00+08:00"),
            record("SUB_1.jpg", "DCIM/Camera/Subfolder/", takenAt = "2026-01-02T10:05:00+08:00"),
        )

        val candidates = engine.filterAndPair(records, selectedFolders = DEFAULT_SELECTED_FOLDERS)

        assertEquals(listOf("CAM_1.jpg", "CAM_2.jpg"), candidates.map { it.primary.filename })
        assertTrue(candidates.all { it.relativeFolder == "DCIM/Camera" })
        assertTrue(candidates.all { it.mediaType == MediaType.PHOTO })
    }

    @Test
    fun extraSelectedFolders_takesEffectAfterNormalization() {
        val records = listOf(
            record("CAM_1.jpg", "DCIM/Camera/", takenAt = "2026-01-02T10:00:00+08:00"),
            record("SCREEN_1.png", "Pictures/Screenshots/", mime = "image/png", takenAt = "2026-01-02T10:01:00+08:00"),
            record("WX_1.jpg", "Pictures/WeiXin/", takenAt = "2026-01-02T10:02:00+08:00"),
        )

        val candidates = engine.filterAndPair(
            records = records,
            selectedFolders = setOf("DCIM/Camera", "/Pictures\\Screenshots/"),
        )

        assertEquals(listOf("CAM_1.jpg", "SCREEN_1.png"), candidates.map { it.primary.filename })
    }

    @Test
    fun skipRawDng_filtersOrAllowsCaseInsensitiveDngFiles() {
        val records = listOf(
            record("RAW_1.dng", "DCIM/Camera", mime = "image/x-adobe-dng", takenAt = "2026-01-02T10:00:00+08:00"),
            record("RAW_2.DNG", "DCIM/Camera", mime = "image/x-adobe-dng", takenAt = "2026-01-02T10:01:00+08:00"),
            record("JPG_1.jpg", "DCIM/Camera", takenAt = "2026-01-02T10:02:00+08:00"),
        )

        val skipped = engine.filterAndPair(records, skipRawDng = true)
        assertEquals(listOf("JPG_1.jpg"), skipped.map { it.primary.filename })

        val kept = engine.filterAndPair(records, skipRawDng = false)
        assertEquals(listOf("RAW_1.dng", "RAW_2.DNG", "JPG_1.jpg"), kept.map { it.primary.filename })
        assertTrue(kept.all { it.mediaType == MediaType.PHOTO })
    }

    @Test
    fun dualFileLivePhoto_pairsIntoSingleCandidateAndNeverEmitsStandaloneVideo() {
        val primaryGps = GpsCoordinates(latitude = 35.6812, longitude = 139.7671, altitude = 10.0)
        val companionGps = GpsCoordinates(latitude = 35.6800, longitude = 139.7600)
        val records = listOf(
            record(
                "IMG_100.HEIC",
                "DCIM/Camera",
                mime = "image/heic",
                takenAt = "2026-01-02T12:00:00+08:00",
                gps = primaryGps,
            ),
            record(
                "img_100.MOV",
                "DCIM/Camera/",
                mime = "video/quicktime",
                isVideo = true,
                durationMs = 2_400L,
                takenAt = "2026-01-02T12:00:00+08:00",
                gps = companionGps,
            ),
            record(
                "IMG_101.jpg",
                "DCIM/Camera",
                mime = "image/jpeg",
                takenAt = "2026-01-02T12:01:00+08:00",
                gps = null,
            ),
            record(
                "IMG_101.mp4",
                "DCIM/Camera",
                mime = "video/mp4",
                isVideo = true,
                durationMs = 10_000L,
                takenAt = "2026-01-02T12:01:00+08:00",
                gps = companionGps,
            ),
        )

        val candidates = engine.filterAndPair(records)

        assertEquals(2, candidates.size)
        val first = candidates[0]
        assertEquals(MediaType.LIVE_PHOTO_PAIR, first.mediaType)
        assertEquals("IMG_100.HEIC", first.primary.filename)
        assertEquals("img_100.MOV", first.companion?.filename)
        assertEquals(primaryGps, first.gps)

        val second = candidates[1]
        assertEquals(MediaType.LIVE_PHOTO_PAIR, second.mediaType)
        assertEquals("IMG_101.jpg", second.primary.filename)
        assertEquals("IMG_101.mp4", second.companion?.filename)
        assertEquals(companionGps, second.gps)
    }

    @Test
    fun longVideoOverTenSeconds_andDifferentFolder_areNotPaired() {
        val records = listOf(
            record("IMG_200.jpg", "DCIM/Camera", takenAt = "2026-01-02T13:00:00+08:00"),
            record(
                "IMG_200.mp4",
                "DCIM/Camera",
                mime = "video/mp4",
                isVideo = true,
                durationMs = 10_001L,
                takenAt = "2026-01-02T13:00:01+08:00",
            ),
            record("IMG_201.jpg", "DCIM/Camera", takenAt = "2026-01-02T13:01:00+08:00"),
            record(
                "IMG_201.mp4",
                "DCIM/Videos",
                mime = "video/mp4",
                isVideo = true,
                durationMs = 2_000L,
                takenAt = "2026-01-02T13:01:01+08:00",
            ),
        )

        val candidates = engine.filterAndPair(
            records = records,
            selectedFolders = setOf("DCIM/Camera", "DCIM/Videos"),
        )

        assertEquals(4, candidates.size)
        assertEquals(MediaType.PHOTO, candidates[0].mediaType)
        assertNull(candidates[0].companion)
        assertEquals(MediaType.VIDEO, candidates[1].mediaType)
        assertEquals("IMG_200.mp4", candidates[1].primary.filename)
        assertEquals(MediaType.PHOTO, candidates[2].mediaType)
        assertEquals(MediaType.VIDEO, candidates[3].mediaType)
        assertEquals("IMG_201.mp4", candidates[3].primary.filename)
    }

    @Test
    fun singleFileMotionPhoto_detectedAsMotionPhotoWhenEnabled() {
        val mp4 = MotionPhotoParserTest.buildFakeMp4Bytes(64)
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                  GCamera:MicroVideo="1"
                  GCamera:MicroVideoOffset="${mp4.size}"/>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val motionBytes = MotionPhotoParserTest.buildSyntheticJpeg(xmpXml = xmp) + mp4
        val staticBytes = MotionPhotoParserTest.buildSyntheticJpeg(xmpXml = null)

        val records = listOf(
            record("MV_1.jpg", "DCIM/Camera", bytes = motionBytes, takenAt = "2026-01-02T14:00:00+08:00"),
            record("ST_1.jpg", "DCIM/Camera", bytes = staticBytes, takenAt = "2026-01-02T14:01:00+08:00"),
        )

        val detected = engine.filterAndPair(records, detectMotionPhotos = true)
        assertEquals(MediaType.MOTION_PHOTO, detected[0].mediaType)
        assertEquals(MediaType.PHOTO, detected[1].mediaType)

        val skippedDetection = engine.filterAndPair(records, detectMotionPhotos = false)
        assertEquals(MediaType.PHOTO, skippedDetection[0].mediaType)
        assertEquals(MediaType.PHOTO, skippedDetection[1].mediaType)
    }

    @Test
    fun takenAt_alwaysFormattedWithExplicitTimezoneOffsetAndPassesProtocolValidator() {
        val epochMs = 1_767_337_445_000L // 2026-01-02T07:04:05Z
        val utc = exifReader.formatTakenAtFromEpochMs(epochMs, ZoneOffset.UTC)
        val plusEight = exifReader.formatTakenAtFromEpochMs(epochMs, ZoneId.of("Asia/Shanghai"))
        val minusFive = exifReader.formatTakenAt(
            LocalDateTime.of(2026, 1, 2, 2, 4, 5),
            ZoneOffset.ofHours(-5),
        )

        assertEquals("2026-01-02T07:04:05Z", utc)
        assertEquals("2026-01-02T15:04:05+08:00", plusEight)
        assertEquals("2026-01-02T02:04:05-05:00", minusFive)

        ProtocolValidator.validateTakenAt(utc)
        ProtocolValidator.validateTakenAt(plusEight)
        ProtocolValidator.validateTakenAt(minusFive)

        // Fallback read on non-EXIF stream still returns valid offset-bearing RFC 3339 timestamp.
        val fallbackMeta = exifReader.read(ByteArrayInputStream(byteArrayOf(1, 2, 3)), fallbackTimestampMs = epochMs)
        ProtocolValidator.validateTakenAt(fallbackMeta.takenAt)
        assertNull(fallbackMeta.gps)
    }

    @Test
    fun sanitizeGps_filtersInvalidAndNonFiniteCoordinates() {
        assertNull(ExifMetadataReader.sanitizeGps(Double.NaN, 139.0))
        assertNull(ExifMetadataReader.sanitizeGps(35.0, Double.POSITIVE_INFINITY))
        assertNull(ExifMetadataReader.sanitizeGps(90.001, 139.0))
        assertNull(ExifMetadataReader.sanitizeGps(-90.1, 139.0))
        assertNull(ExifMetadataReader.sanitizeGps(35.0, 180.1))
        assertNull(ExifMetadataReader.sanitizeGps(35.0, -180.1))

        val validWithoutFiniteAlt = ExifMetadataReader.sanitizeGps(35.6812, 139.7671, Double.NaN)
        assertNotNull(validWithoutFiniteAlt)
        assertNull(validWithoutFiniteAlt!!.altitude)
        ProtocolValidator.validateGps(validWithoutFiniteAlt)

        val validWithAlt = ExifMetadataReader.sanitizeGps(35.6812, 139.7671, 12.5)
        assertNotNull(validWithAlt)
        assertEquals(12.5, validWithAlt!!.altitude!!, 0.0001)
        ProtocolValidator.validateGps(validWithAlt)
    }

    @Test
    fun singlePassProbeInputStream_withMarkResetSkipAndDrain_matchesHashAndMotionPhoto() {
        val motionBytes = buildMotionPhotoBytes(payloadSize = 128)
        val staticBytes = MotionPhotoParserTest.buildSyntheticJpeg(xmpXml = null)
        val expectedMotionHash = MotionPhotoParser.sha256Hex(motionBytes)
        val expectedStaticHash = MotionPhotoParser.sha256Hex(staticBytes)

        val motionOpenCount = AtomicInteger(0)
        val motionProbe = MotionPhotoParser.StreamProbe(detectMotionPhoto = true)
        val motionStream = MediaStoreScanner.SinglePassProbeInputStream(
            delegate = countingByteStream(motionBytes, motionOpenCount),
            probe = motionProbe,
        )
        motionStream.use { probeStream ->
            assertFalse(probeStream.markSupported())
            BufferedInputStream(MediaStoreScanner.NonClosingInputStream(probeStream), 64).use { buffered ->
                buffered.mark(64)
                val firstHeader = ByteArray(16)
                assertEquals(16, buffered.read(firstHeader))
                buffered.reset()
                val secondHeader = ByteArray(16)
                assertEquals(16, buffered.read(secondHeader))
                assertTrue(firstHeader.contentEquals(secondHeader))
                // Skip past part of the JPEG header/EXIF region through BufferedInputStream.
                assertEquals(32L, buffered.skip(32L))
            }
            // Also exercise direct skip() on SinglePassProbeInputStream.
            assertEquals(20L, probeStream.skip(20L))
            probeStream.drainToEof()
            assertTrue(probeStream.isEofReached)
            assertFalse(probeStream.hasFailed)
        }
        val motionResult = motionProbe.finish()
        assertEquals(1, motionOpenCount.get())
        assertTrue(motionResult.isMotionPhoto)
        assertEquals(expectedMotionHash, motionResult.originalSha256)

        val staticOpenCount = AtomicInteger(0)
        val staticProbe = MotionPhotoParser.StreamProbe(detectMotionPhoto = true)
        MediaStoreScanner.SinglePassProbeInputStream(
            delegate = countingByteStream(staticBytes, staticOpenCount),
            probe = staticProbe,
        ).use { probeStream ->
            BufferedInputStream(MediaStoreScanner.NonClosingInputStream(probeStream), 16).use { buffered ->
                buffered.mark(16)
                buffered.read()
                buffered.reset()
                buffered.skip(4L)
            }
            probeStream.drainToEof()
            assertTrue(probeStream.isEofReached)
        }
        val staticResult = staticProbe.finish()
        assertEquals(1, staticOpenCount.get())
        assertFalse(staticResult.isMotionPhoto)
        assertEquals(expectedStaticHash, staticResult.originalSha256)
    }

    @Test
    fun probeImageRecord_scansOnceCachesMetadataAndInvalidatesOnStatChange() {
        val cache = InMemoryMediaProbeCache()
        val motionBytes = buildMotionPhotoBytes(payloadSize = 96)
        val staticBytes = MotionPhotoParserTest.buildSyntheticJpeg(xmpXml = null)
        val fallbackMs = 1_767_337_445_000L

        val motionOpens = AtomicInteger(0)
        val motionFile = MediaFileRef(
            filename = "MV_CACHE.jpg",
            mimeType = "image/jpeg",
            sizeBytes = motionBytes.size.toLong(),
            relativeFolder = "DCIM/Camera",
            uriString = "content://test/DCIM/Camera/MV_CACHE.jpg",
            openInputStream = { countingByteStream(motionBytes, motionOpens) },
            dateModifiedSeconds = 1_700_000_000L,
        )

        val firstMotion = MediaStoreScanner.probeImageRecord(
            fileRef = motionFile,
            fallbackTimestampMs = fallbackMs,
            exifMetadataReader = exifReader,
            probeCache = cache,
        )
        assertEquals(1, motionOpens.get())
        assertEquals(true, firstMotion.isMotionPhoto)
        val cachedMotion = cache.get(motionFile.uriString, motionFile.sizeBytes, motionFile.dateModifiedSeconds)
        assertNotNull(cachedMotion)
        assertTrue(cachedMotion!!.metadataProbed)
        assertEquals(MotionPhotoParser.sha256Hex(motionBytes), cachedMotion.sha256)
        assertEquals(true, cachedMotion.isMotionPhoto)
        assertEquals(firstMotion.takenAt, cachedMotion.takenAt)

        // Second scan on unchanged file hits cache with 0 disk reads.
        val secondMotion = MediaStoreScanner.probeImageRecord(
            fileRef = motionFile,
            fallbackTimestampMs = fallbackMs,
            exifMetadataReader = exifReader,
            probeCache = cache,
        )
        assertEquals(1, motionOpens.get())
        assertEquals(firstMotion.takenAt, secondMotion.takenAt)
        assertEquals(true, secondMotion.isMotionPhoto)

        // Changing dateModifiedSeconds invalidates cache and re-probes.
        val modifiedMotionFile = motionFile.copy(dateModifiedSeconds = 1_700_000_005L)
        val thirdMotion = MediaStoreScanner.probeImageRecord(
            fileRef = modifiedMotionFile,
            fallbackTimestampMs = fallbackMs,
            exifMetadataReader = exifReader,
            probeCache = cache,
        )
        assertEquals(2, motionOpens.get())
        assertEquals(true, thirdMotion.isMotionPhoto)

        // Changing sizeBytes also invalidates cache and re-probes.
        val staticOpens = AtomicInteger(0)
        val staticFile = MediaFileRef(
            filename = "ST_CACHE.jpg",
            mimeType = "image/jpeg",
            sizeBytes = staticBytes.size.toLong(),
            relativeFolder = "DCIM/Camera",
            uriString = "content://test/DCIM/Camera/ST_CACHE.jpg",
            openInputStream = { countingByteStream(staticBytes, staticOpens) },
            dateModifiedSeconds = 1_700_000_010L,
        )
        val firstStatic = MediaStoreScanner.probeImageRecord(
            fileRef = staticFile,
            fallbackTimestampMs = fallbackMs,
            exifMetadataReader = exifReader,
            probeCache = cache,
        )
        assertEquals(1, staticOpens.get())
        assertEquals(false, firstStatic.isMotionPhoto)

        val resizedStaticFile = staticFile.copy(sizeBytes = staticFile.sizeBytes + 1L)
        MediaStoreScanner.probeImageRecord(
            fileRef = resizedStaticFile,
            fallbackTimestampMs = fallbackMs,
            exifMetadataReader = exifReader,
            probeCache = cache,
        )
        assertEquals(2, staticOpens.get())

        // Stream failure must not pollute cache and falls back safely.
        val brokenUri = "content://test/DCIM/Camera/BROKEN.jpg"
        val brokenFile = MediaFileRef(
            filename = "BROKEN.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 64L,
            relativeFolder = "DCIM/Camera",
            uriString = brokenUri,
            openInputStream = {
                object : InputStream() {
                    override fun read(): Int = throw IOException("simulated read error")
                }
            },
            dateModifiedSeconds = 1_700_000_020L,
        )
        val brokenRecord = MediaStoreScanner.probeImageRecord(
            fileRef = brokenFile,
            fallbackTimestampMs = fallbackMs,
            exifMetadataReader = exifReader,
            probeCache = cache,
        )
        assertNull(brokenRecord.isMotionPhoto)
        assertNull(cache.get(brokenUri, brokenFile.sizeBytes, brokenFile.dateModifiedSeconds))
    }

    @Test
    fun pairingEngine_reusesRecordOrCacheAndWritesOriginalSha256OnMiss() {
        val processorCalls = AtomicInteger(0)
        val fakeHash = "a".repeat(64)
        val fakeProcessor = object : MotionPhotoProcessor {
            override fun inspectAndMaybeStrip(
                file: MediaFileRef,
                stripVideo: Boolean,
            ): MotionPhotoResult {
                processorCalls.incrementAndGet()
                return MotionPhotoResult(
                    isMotionPhoto = true,
                    originalSha256 = fakeHash,
                    payloadSha256 = fakeHash,
                )
            }
        }
        val cache = InMemoryMediaProbeCache()
        val pairingEngine = MediaPairingEngine(
            motionPhotoProcessor = fakeProcessor,
            probeCache = cache,
        )

        val recordWithFlag = record(
            "FROM_RECORD.jpg",
            "DCIM/Camera",
            takenAt = "2026-01-02T15:00:00+08:00",
            isMotionPhoto = true,
        )
        val fromRecordResult = pairingEngine.filterAndPair(listOf(recordWithFlag), detectMotionPhotos = true)
        assertEquals(MediaType.MOTION_PHOTO, fromRecordResult.single().mediaType)
        assertEquals(0, processorCalls.get())

        val preCached = record(
            "FROM_CACHE.jpg",
            "DCIM/Camera",
            takenAt = "2026-01-02T15:01:00+08:00",
            dateModifiedSeconds = 100L,
        )
        cache.update(
            uriString = preCached.file.uriString,
            sizeBytes = preCached.file.sizeBytes,
            dateModifiedSeconds = preCached.file.dateModifiedSeconds,
        ) {
            MediaProbeCacheEntry(
                sizeBytes = preCached.file.sizeBytes,
                dateModifiedSeconds = preCached.file.dateModifiedSeconds,
                isMotionPhoto = false,
                metadataProbed = true,
                takenAt = preCached.takenAt,
            )
        }
        val fromCacheResult = pairingEngine.filterAndPair(listOf(preCached), detectMotionPhotos = true)
        assertEquals(MediaType.PHOTO, fromCacheResult.single().mediaType)
        assertEquals(0, processorCalls.get())

        val cacheMiss = record(
            "MISS.jpg",
            "DCIM/Camera",
            takenAt = "2026-01-02T15:02:00+08:00",
            dateModifiedSeconds = 200L,
        )
        val gps = GpsCoordinates(latitude = 31.2304, longitude = 121.4737)
        cache.update(
            uriString = cacheMiss.file.uriString,
            sizeBytes = cacheMiss.file.sizeBytes,
            dateModifiedSeconds = cacheMiss.file.dateModifiedSeconds,
        ) {
            MediaProbeCacheEntry(
                sizeBytes = cacheMiss.file.sizeBytes,
                dateModifiedSeconds = cacheMiss.file.dateModifiedSeconds,
                takenAt = cacheMiss.takenAt,
                gps = gps,
                metadataProbed = true,
            )
        }

        val missResult = pairingEngine.filterAndPair(listOf(cacheMiss), detectMotionPhotos = true)
        assertEquals(MediaType.MOTION_PHOTO, missResult.single().mediaType)
        assertEquals(1, processorCalls.get())

        val updatedEntry = cache.get(
            uriString = cacheMiss.file.uriString,
            sizeBytes = cacheMiss.file.sizeBytes,
            dateModifiedSeconds = cacheMiss.file.dateModifiedSeconds,
        )
        assertNotNull(updatedEntry)
        assertEquals(true, updatedEntry!!.isMotionPhoto)
        assertEquals(fakeHash, updatedEntry.sha256)
        assertEquals(cacheMiss.takenAt, updatedEntry.takenAt)
        assertEquals(gps, updatedEntry.gps)
        assertTrue(updatedEntry.metadataProbed)

        // Second classification pass reuses cached isMotionPhoto and does not invoke processor again.
        val secondMissResult = pairingEngine.filterAndPair(listOf(cacheMiss), detectMotionPhotos = true)
        assertEquals(MediaType.MOTION_PHOTO, secondMissResult.single().mediaType)
        assertEquals(1, processorCalls.get())
    }

    private fun buildMotionPhotoBytes(payloadSize: Int): ByteArray {
        val mp4 = MotionPhotoParserTest.buildFakeMp4Bytes(payloadSize)
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                  GCamera:MicroVideo="1"
                  GCamera:MicroVideoOffset="${mp4.size}"/>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        return MotionPhotoParserTest.buildSyntheticJpeg(xmpXml = xmp) + mp4
    }

    private fun countingByteStream(bytes: ByteArray, openCount: AtomicInteger): InputStream {
        openCount.incrementAndGet()
        return ByteArrayInputStream(bytes)
    }

    private fun record(
        filename: String,
        folder: String,
        mime: String = "image/jpeg",
        isVideo: Boolean = false,
        durationMs: Long = 0L,
        takenAt: String,
        gps: GpsCoordinates? = null,
        bytes: ByteArray = byteArrayOf(0x01, 0x02, 0x03),
        dateModifiedSeconds: Long = 0L,
        isMotionPhoto: Boolean? = null,
    ): RawMediaRecord {
        return RawMediaRecord(
            file = MediaFileRef(
                filename = filename,
                mimeType = mime,
                sizeBytes = bytes.size.toLong(),
                relativeFolder = folder,
                uriString = "content://test/$folder/$filename",
                openInputStream = { ByteArrayInputStream(bytes) },
                dateModifiedSeconds = dateModifiedSeconds,
            ),
            isVideo = isVideo,
            durationMs = durationMs,
            takenAt = takenAt,
            gps = gps,
            isMotionPhoto = isMotionPhoto,
        )
    }
}
