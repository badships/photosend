package com.photosend.android.data

import com.photosend.android.model.InMemoryMediaProbeCache
import com.photosend.android.model.MediaProbeCacheEntry
import com.photosend.android.protocol.GpsCoordinates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class FileMediaProbeCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun inMemoryCacheChecksMetadataAndOverwritesOnMismatch() {
        val cache = InMemoryMediaProbeCache()
        val uri = "content://media/external/images/media/1"

        assertNull(cache.get(uri, sizeBytes = 100L, dateModifiedSeconds = 1000L))

        val saved = cache.update(uri, sizeBytes = 100L, dateModifiedSeconds = 1000L) { existing ->
            assertNull(existing)
            MediaProbeCacheEntry(
                sizeBytes = 100L,
                dateModifiedSeconds = 1000L,
                sha256 = "hash-v1",
                isMotionPhoto = true,
                takenAt = "2026-01-01T12:00:00Z",
                gps = GpsCoordinates(37.7749, -122.4194, 15.0),
                metadataProbed = true,
            )
        }
        assertEquals(saved, cache.get(uri, sizeBytes = 100L, dateModifiedSeconds = 1000L))
        assertNull(cache.get(uri, sizeBytes = 101L, dateModifiedSeconds = 1000L))
        assertNull(cache.get(uri, sizeBytes = 100L, dateModifiedSeconds = 1001L))

        var seenExisting: MediaProbeCacheEntry? = saved
        cache.update(uri, sizeBytes = 100L, dateModifiedSeconds = 1001L) { existing ->
            seenExisting = existing
            MediaProbeCacheEntry(
                sizeBytes = 100L,
                dateModifiedSeconds = 1001L,
                sha256 = "hash-v2",
            )
        }
        assertNull(seenExisting)
        assertNull(cache.get(uri, sizeBytes = 100L, dateModifiedSeconds = 1000L))
        val updated = cache.get(uri, sizeBytes = 100L, dateModifiedSeconds = 1001L)
        assertNotNull(updated)
        assertEquals("hash-v2", updated!!.sha256)
        assertNull(updated.takenAt)
        assertFalse(updated.metadataProbed)
    }

    @Test
    fun persistsEntriesAcrossRestartAndHitsOnlyOnExactMetadata() {
        val cacheFile = File(tempFolder.root, FileMediaProbeCache.DEFAULT_FILE_NAME)
        val uri = "content://media/external/images/media/42"
        val gps = GpsCoordinates(latitude = 35.6762, longitude = 139.6503, altitude = 40.5)

        val first = FileMediaProbeCache(cacheFile)
        first.update(uri, sizeBytes = 2048L, dateModifiedSeconds = 1_700_000_000L) {
            MediaProbeCacheEntry(
                sizeBytes = 2048L,
                dateModifiedSeconds = 1_700_000_000L,
                sha256 = "abc123",
                isMotionPhoto = false,
                takenAt = "2026-02-03T04:05:06Z",
                gps = gps,
                metadataProbed = true,
            )
        }

        val reloaded = FileMediaProbeCache(cacheFile)
        val hit = reloaded.get(uri, sizeBytes = 2048L, dateModifiedSeconds = 1_700_000_000L)
        assertNotNull(hit)
        assertEquals("abc123", hit!!.sha256)
        assertEquals(false, hit.isMotionPhoto)
        assertEquals("2026-02-03T04:05:06Z", hit.takenAt)
        assertEquals(gps, hit.gps)
        assertTrue(hit.metadataProbed)

        assertNull(reloaded.get(uri, sizeBytes = 2049L, dateModifiedSeconds = 1_700_000_000L))
        assertNull(reloaded.get(uri, sizeBytes = 2048L, dateModifiedSeconds = 1_700_000_001L))
    }

    @Test
    fun invalidationOnSizeOrDateModifiedOverwritesOldEntryAcrossRestart() {
        val cacheFile = File(tempFolder.root, "invalidation.ndjson")
        val uri = "content://media/external/videos/media/9"

        val cache = FileMediaProbeCache(cacheFile)
        cache.update(uri, sizeBytes = 500L, dateModifiedSeconds = 100L) {
            MediaProbeCacheEntry(
                sizeBytes = 500L,
                dateModifiedSeconds = 100L,
                sha256 = "sha-old",
                isMotionPhoto = true,
                takenAt = "2026-01-01T00:00:00Z",
                gps = GpsCoordinates(10.0, 20.0),
                metadataProbed = true,
            )
        }

        var passedOnSizeChange: MediaProbeCacheEntry? = cache.get(uri, 500L, 100L)
        cache.update(uri, sizeBytes = 501L, dateModifiedSeconds = 100L) { existing ->
            passedOnSizeChange = existing
            MediaProbeCacheEntry(
                sizeBytes = 501L,
                dateModifiedSeconds = 100L,
                sha256 = "sha-size-changed",
            )
        }
        assertNull(passedOnSizeChange)

        var passedOnMtimeChange: MediaProbeCacheEntry? = cache.get(uri, 501L, 100L)
        cache.update(uri, sizeBytes = 501L, dateModifiedSeconds = 200L) { existing ->
            passedOnMtimeChange = existing
            MediaProbeCacheEntry(
                sizeBytes = 501L,
                dateModifiedSeconds = 200L,
                sha256 = "sha-mtime-changed",
            )
        }
        assertNull(passedOnMtimeChange)

        val reloaded = FileMediaProbeCache(cacheFile)
        assertNull(reloaded.get(uri, sizeBytes = 500L, dateModifiedSeconds = 100L))
        assertNull(reloaded.get(uri, sizeBytes = 501L, dateModifiedSeconds = 100L))
        val latest = reloaded.get(uri, sizeBytes = 501L, dateModifiedSeconds = 200L)
        assertNotNull(latest)
        assertEquals("sha-mtime-changed", latest!!.sha256)
        assertNull(latest.isMotionPhoto)
        assertNull(latest.takenAt)
        assertNull(latest.gps)
        assertFalse(latest.metadataProbed)
    }

    @Test
    fun updateMergesMetadataAndSha256WithoutOverwriting() {
        val cacheFile = File(tempFolder.root, "merge.ndjson")
        val uri = "content://media/external/images/media/77"
        val size = 4096L
        val mtime = 1_700_000_777L
        val gps = GpsCoordinates(48.8566, 2.3522, 35.0)

        val cache = FileMediaProbeCache(cacheFile)
        cache.update(uri, size, mtime) { existing ->
            (existing ?: MediaProbeCacheEntry(size, mtime)).copy(
                isMotionPhoto = true,
                takenAt = "2026-05-06T07:08:09Z",
                gps = gps,
                metadataProbed = true,
            )
        }

        cache.update(uri, size, mtime) { existing ->
            (existing ?: MediaProbeCacheEntry(size, mtime)).copy(
                sha256 = "deadbeef",
            )
        }

        cache.update(uri, size, mtime) { existing ->
            (existing ?: MediaProbeCacheEntry(size, mtime)).copy(
                takenAt = "2026-05-06T07:08:10Z",
            )
        }

        val reloaded = FileMediaProbeCache(cacheFile)
        val merged = reloaded.get(uri, size, mtime)
        assertNotNull(merged)
        assertEquals("deadbeef", merged!!.sha256)
        assertEquals(true, merged.isMotionPhoto)
        assertEquals("2026-05-06T07:08:10Z", merged.takenAt)
        assertEquals(gps, merged.gps)
        assertTrue(merged.metadataProbed)
    }

    @Test
    fun skipsBlankCorruptedAndTruncatedTailLinesSafely() {
        val cacheFile = File(tempFolder.root, "corrupt.ndjson")
        val validLine1 = """{"uri":"content://media/1","entry":{"sizeBytes":10,"dateModifiedSeconds":20,"sha256":"h1"}}"""
        val validLine2 = """{"uri":"content://media/2","entry":{"sizeBytes":30,"dateModifiedSeconds":40,"metadataProbed":true}}"""
        val truncatedTail = """{"uri":"content://media/broken","entry":{"sizeBytes":99"""
        // Intentionally omit trailing newline to simulate crash mid-write.
        cacheFile.writeText(
            listOf("", validLine1, "   ", "{not-json", validLine2, truncatedTail).joinToString("\n"),
            Charsets.UTF_8,
        )

        val cache = FileMediaProbeCache(cacheFile)
        assertEquals("h1", cache.get("content://media/1", 10L, 20L)?.sha256)
        assertEquals(true, cache.get("content://media/2", 30L, 40L)?.metadataProbed)
        assertNull(cache.get("content://media/broken", 99L, 0L))

        // Appending after a truncated line without trailing newline must not fuse lines.
        cache.update("content://media/3", 50L, 60L) {
            MediaProbeCacheEntry(50L, 60L, sha256 = "h3")
        }

        val reloaded = FileMediaProbeCache(cacheFile)
        assertEquals("h1", reloaded.get("content://media/1", 10L, 20L)?.sha256)
        assertEquals(true, reloaded.get("content://media/2", 30L, 40L)?.metadataProbed)
        assertEquals("h3", reloaded.get("content://media/3", 50L, 60L)?.sha256)
    }

    @Test
    fun compactsAtomicallyWhenRedundantLinesReachThreshold() {
        val cacheFile = File(tempFolder.root, "compact.ndjson")
        val tempSibling = File(tempFolder.root, "compact.ndjson.tmp")
        val cache = FileMediaProbeCache(cacheFile, compactionThreshold = 3)

        cache.update("content://media/keep", 10L, 1L) {
            MediaProbeCacheEntry(10L, 1L, sha256 = "keep-sha")
        }
        cache.update("content://media/churn", 20L, 1L) {
            MediaProbeCacheEntry(20L, 1L, sha256 = "v1")
        }
        cache.update("content://media/churn", 20L, 2L) {
            MediaProbeCacheEntry(20L, 2L, sha256 = "v2")
        }
        cache.update("content://media/churn", 20L, 3L) {
            MediaProbeCacheEntry(20L, 3L, sha256 = "v3")
        }
        // 4th update on "churn" brings redundant lines to 3 == compactionThreshold.
        cache.update("content://media/churn", 20L, 4L) {
            MediaProbeCacheEntry(20L, 4L, sha256 = "v4")
        }

        assertFalse("Temp compaction file should be moved away", tempSibling.exists())
        val lines = cacheFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        assertEquals(2, lines.size)

        val reloaded = FileMediaProbeCache(cacheFile, compactionThreshold = 3)
        assertEquals("keep-sha", reloaded.get("content://media/keep", 10L, 1L)?.sha256)
        assertNull(reloaded.get("content://media/churn", 20L, 1L))
        assertEquals("v4", reloaded.get("content://media/churn", 20L, 4L)?.sha256)
    }

    @Test
    fun toleratesIoErrorsWithoutCrashing() {
        // Point cache at an existing directory so reads/writes/compaction all raise IOException.
        val dirAsFile = tempFolder.newFolder("not-a-file")
        val cache = FileMediaProbeCache(dirAsFile, compactionThreshold = 2)

        assertNull(cache.get("content://media/io", 100L, 10L))
        cache.update("content://media/io", 100L, 10L) {
            MediaProbeCacheEntry(100L, 10L, sha256 = "mem-1")
        }
        cache.update("content://media/io", 100L, 11L) {
            MediaProbeCacheEntry(100L, 11L, sha256 = "mem-2")
        }
        cache.update("content://media/io", 100L, 12L) {
            MediaProbeCacheEntry(100L, 12L, sha256 = "mem-3")
        }

        assertEquals("mem-3", cache.get("content://media/io", 100L, 12L)?.sha256)
    }

    @Test
    fun handlesConcurrentUpdatesAndCompactionsSafely() {
        val cacheFile = File(tempFolder.root, "concurrent.ndjson")
        val cache = FileMediaProbeCache(cacheFile, compactionThreshold = 8)
        val workerCount = 6
        val updatesPerWorker = 10
        val executor = Executors.newFixedThreadPool(workerCount)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(workerCount)
        val failure = AtomicReference<Throwable?>(null)

        try {
            for (worker in 0 until workerCount) {
                executor.submit {
                    try {
                        startLatch.await()
                        val uri = "content://media/worker/$worker"
                        for (i in 1..updatesPerWorker) {
                            cache.update(uri, sizeBytes = 100L, dateModifiedSeconds = 1000L) { existing ->
                                (existing ?: MediaProbeCacheEntry(100L, 1000L)).copy(
                                    sha256 = "sha-$worker-$i",
                                    metadataProbed = existing?.metadataProbed == true || i == 1,
                                )
                            }
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        assertNull("Unexpected concurrent error: ${failure.get()}", failure.get())
        val reloaded = FileMediaProbeCache(cacheFile, compactionThreshold = 8)
        for (worker in 0 until workerCount) {
            val entry = reloaded.get("content://media/worker/$worker", 100L, 1000L)
            assertNotNull(entry)
            assertEquals("sha-$worker-$updatesPerWorker", entry!!.sha256)
            assertTrue(entry.metadataProbed)
        }
    }
}
