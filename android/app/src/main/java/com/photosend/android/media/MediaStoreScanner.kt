package com.photosend.android.media

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.photosend.android.model.DEFAULT_SELECTED_FOLDERS
import com.photosend.android.model.InMemoryMediaProbeCache
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MediaFolderInfo
import com.photosend.android.model.MediaIndexEntry
import com.photosend.android.model.MediaProbeCache
import com.photosend.android.model.MediaProbeCacheEntry
import com.photosend.android.model.MediaScanner
import com.photosend.android.model.MotionPhotoProcessor
import com.photosend.android.protocol.GpsCoordinates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/**
 * Read-only Android [MediaStore] scanner.
 *
 * Strictly never inserts, updates, or deletes user media.
 * Prefers [MediaStore.setRequireOriginal] when opening streams so EXIF GPS coordinates
 * remain intact when `ACCESS_MEDIA_LOCATION` is granted, falling back safely to the plain
 * content URI when denied or unsupported.
 */
class MediaStoreScanner(
    private val context: Context,
    private val motionPhotoProcessor: MotionPhotoProcessor = MotionPhotoParser(),
    private val exifMetadataReader: ExifMetadataReader = ExifMetadataReader(),
    private val videoMetadataReader: VideoMetadataReader = VideoMetadataReader(),
    private val probeCache: MediaProbeCache = InMemoryMediaProbeCache(),
    private val pairingEngine: MediaPairingEngine = MediaPairingEngine(
        motionPhotoProcessor = motionPhotoProcessor,
        probeCache = probeCache,
    ),
) : MediaScanner {

    override suspend fun scanIndex(
        selectedFolders: Set<String>,
        skipRawDng: Boolean,
    ): List<MediaIndexEntry> = withContext(Dispatchers.IO) {
        val allowedFolders = selectedFolders
            .map(MediaPairingEngine::normalizeRelativeFolder)
            .filter { it.isNotEmpty() }
            .toSet()
        if (allowedFolders.isEmpty()) {
            return@withContext emptyList()
        }

        val resolver = context.contentResolver
        val entries = mutableListOf<MediaIndexEntry>()
        entries.addAll(queryImageIndex(resolver, allowedFolders, skipRawDng))
        entries.addAll(queryVideoIndex(resolver, allowedFolders))
        entries
    }

    override suspend fun probeAndPair(
        entries: List<MediaIndexEntry>,
        selectedFolders: Set<String>,
        skipRawDng: Boolean,
    ): List<MediaCandidate> = withContext(Dispatchers.IO) {
        probeAndPairEntries(
            entries = entries,
            selectedFolders = selectedFolders,
            skipRawDng = skipRawDng,
            exifMetadataReader = exifMetadataReader,
            probeCache = probeCache,
            pairingEngine = pairingEngine,
            videoGpsReader = { fileRef ->
                videoMetadataReader.readGps(context, Uri.parse(fileRef.uriString))
            },
        )
    }

    override suspend fun scanCandidates(
        selectedFolders: Set<String>,
        skipRawDng: Boolean,
    ): List<MediaCandidate> {
        val index = scanIndex(selectedFolders, skipRawDng)
        return probeAndPair(index, selectedFolders, skipRawDng)
    }

    override suspend fun listFolders(): List<MediaFolderInfo> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val counts = LinkedHashMap<String, Int>()
        collectFolderCounts(resolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, counts)
        collectFolderCounts(resolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, counts)

        counts.entries
            .map { (path, count) ->
                MediaFolderInfo(
                    relativePath = path,
                    displayName = path,
                    itemCount = count,
                )
            }
            .sortedWith(
                compareBy<MediaFolderInfo>(
                    { if (it.relativePath in DEFAULT_SELECTED_FOLDERS) 0 else 1 },
                    { it.relativePath.lowercase() },
                ),
            )
    }

    private fun queryImageIndex(
        resolver: ContentResolver,
        allowedFolders: Set<String>,
        skipRawDng: Boolean,
    ): List<MediaIndexEntry> {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val baseProjection = listOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.MediaColumns.IS_PENDING,
        )
        val entries = mutableListOf<MediaIndexEntry>()
        val cursor = queryWithSelectionAndTrashedFallback(
            baseProjection = baseProjection,
            selectionBuilder = { includeTrashed -> buildFolderSelection(includeTrashed = includeTrashed) },
            tryIncludeTrashed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        ) { projection, selection ->
            resolver.query(collection, projection.toTypedArray(), selection, null, null)
        } ?: return entries

        cursor.use { c ->
            val idIdx = c.getColumnIndex(MediaStore.Images.Media._ID)
            val nameIdx = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
            val sizeIdx = c.getColumnIndex(MediaStore.Images.Media.SIZE)
            val folderIdx = c.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
            val takenIdx = c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
            val addedIdx = c.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
            val modifiedIdx = c.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
            val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val trashedIdx = c.getColumnIndex(COLUMN_IS_TRASHED)

            while (c.moveToNext()) {
                val id = if (idIdx >= 0) c.getLong(idIdx) else continue
                val row = RawCursorMediaRow(
                    id = id,
                    displayName = if (nameIdx >= 0 && !c.isNull(nameIdx)) c.getString(nameIdx) else null,
                    mimeType = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null,
                    sizeBytes = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L,
                    relativePath = if (folderIdx >= 0 && !c.isNull(folderIdx)) c.getString(folderIdx) else null,
                    dateTakenMs = if (takenIdx >= 0 && !c.isNull(takenIdx)) c.getLong(takenIdx) else 0L,
                    dateAddedSec = if (addedIdx >= 0 && !c.isNull(addedIdx)) c.getLong(addedIdx) else 0L,
                    dateModifiedSec = if (modifiedIdx >= 0 && !c.isNull(modifiedIdx)) c.getLong(modifiedIdx) else 0L,
                    isPending = if (pendingIdx >= 0 && !c.isNull(pendingIdx)) c.getInt(pendingIdx) else 0,
                    isTrashed = if (trashedIdx >= 0 && !c.isNull(trashedIdx)) c.getInt(trashedIdx) else 0,
                )
                val contentUri = ContentUris.withAppendedId(collection, id)
                buildIndexEntry(
                    row = row,
                    isVideo = false,
                    allowedFolders = allowedFolders,
                    skipRawDng = skipRawDng,
                    uriString = contentUri.toString(),
                    openInputStream = { openOriginalOrFallback(resolver, contentUri) },
                )?.let(entries::add)
            }
        }
        return entries
    }

    private fun queryVideoIndex(
        resolver: ContentResolver,
        allowedFolders: Set<String>,
    ): List<MediaIndexEntry> {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val baseProjection = listOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.RELATIVE_PATH,
            MediaStore.Video.Media.DATE_TAKEN,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DURATION,
            MediaStore.MediaColumns.IS_PENDING,
        )
        val entries = mutableListOf<MediaIndexEntry>()
        val cursor = queryWithSelectionAndTrashedFallback(
            baseProjection = baseProjection,
            selectionBuilder = { includeTrashed -> buildFolderSelection(includeTrashed = includeTrashed) },
            tryIncludeTrashed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        ) { projection, selection ->
            resolver.query(collection, projection.toTypedArray(), selection, null, null)
        } ?: return entries

        cursor.use { c ->
            val idIdx = c.getColumnIndex(MediaStore.Video.Media._ID)
            val nameIdx = c.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(MediaStore.Video.Media.MIME_TYPE)
            val sizeIdx = c.getColumnIndex(MediaStore.Video.Media.SIZE)
            val folderIdx = c.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
            val takenIdx = c.getColumnIndex(MediaStore.Video.Media.DATE_TAKEN)
            val addedIdx = c.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
            val modifiedIdx = c.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
            val durationIdx = c.getColumnIndex(MediaStore.Video.Media.DURATION)
            val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val trashedIdx = c.getColumnIndex(COLUMN_IS_TRASHED)

            while (c.moveToNext()) {
                val id = if (idIdx >= 0) c.getLong(idIdx) else continue
                val row = RawCursorMediaRow(
                    id = id,
                    displayName = if (nameIdx >= 0 && !c.isNull(nameIdx)) c.getString(nameIdx) else null,
                    mimeType = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null,
                    sizeBytes = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L,
                    relativePath = if (folderIdx >= 0 && !c.isNull(folderIdx)) c.getString(folderIdx) else null,
                    dateTakenMs = if (takenIdx >= 0 && !c.isNull(takenIdx)) c.getLong(takenIdx) else 0L,
                    dateAddedSec = if (addedIdx >= 0 && !c.isNull(addedIdx)) c.getLong(addedIdx) else 0L,
                    dateModifiedSec = if (modifiedIdx >= 0 && !c.isNull(modifiedIdx)) c.getLong(modifiedIdx) else 0L,
                    durationMs = if (durationIdx >= 0 && !c.isNull(durationIdx)) c.getLong(durationIdx) else 0L,
                    isPending = if (pendingIdx >= 0 && !c.isNull(pendingIdx)) c.getInt(pendingIdx) else 0,
                    isTrashed = if (trashedIdx >= 0 && !c.isNull(trashedIdx)) c.getInt(trashedIdx) else 0,
                )
                val contentUri = ContentUris.withAppendedId(collection, id)
                buildIndexEntry(
                    row = row,
                    isVideo = true,
                    allowedFolders = allowedFolders,
                    skipRawDng = false,
                    uriString = contentUri.toString(),
                    openInputStream = { openOriginalOrFallback(resolver, contentUri) },
                )?.let(entries::add)
            }
        }
        return entries
    }

    private fun collectFolderCounts(
        resolver: ContentResolver,
        collection: Uri,
        counts: MutableMap<String, Int>,
    ) {
        val baseProjection = listOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.IS_PENDING,
        )
        val cursor = queryWithSelectionAndTrashedFallback(
            baseProjection = baseProjection,
            selectionBuilder = { includeTrashed -> buildFolderSelection(includeTrashed = includeTrashed) },
            tryIncludeTrashed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        ) { projection, selection ->
            resolver.query(collection, projection.toTypedArray(), selection, null, null)
        } ?: return

        cursor.use { c ->
            val folderIdx = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val trashedIdx = c.getColumnIndex(COLUMN_IS_TRASHED)
            if (folderIdx < 0) return
            while (c.moveToNext()) {
                val rawFolder = if (!c.isNull(folderIdx)) c.getString(folderIdx) else null
                val sizeBytes = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
                val isPending = if (pendingIdx >= 0 && !c.isNull(pendingIdx)) c.getInt(pendingIdx) else 0
                val isTrashed = if (trashedIdx >= 0 && !c.isNull(trashedIdx)) c.getInt(trashedIdx) else 0
                accumulateFolderCount(
                    counts = counts,
                    relativePath = rawFolder,
                    sizeBytes = sizeBytes,
                    isPending = isPending,
                    isTrashed = isTrashed,
                )
            }
        }
    }

    internal fun probeImageRecord(
        fileRef: MediaFileRef,
        fallbackTimestampMs: Long?,
    ): RawMediaRecord = probeImageRecord(
        fileRef = fileRef,
        fallbackTimestampMs = fallbackTimestampMs,
        exifMetadataReader = exifMetadataReader,
        probeCache = probeCache,
    )

    internal class SinglePassProbeInputStream(
        private val delegate: InputStream,
        private val probe: MotionPhotoParser.StreamProbe,
    ) : InputStream() {
        private var skipBuffer: ByteArray? = null
        private var readFailed: Boolean = false
        private var reachedEof: Boolean = false

        val hasFailed: Boolean get() = readFailed
        val isEofReached: Boolean get() = reachedEof

        override fun read(): Int {
            if (reachedEof) return -1
            return try {
                val value = delegate.read()
                if (value == -1) {
                    reachedEof = true
                } else {
                    probe.update(value)
                }
                value
            } catch (e: IOException) {
                readFailed = true
                throw e
            } catch (e: RuntimeException) {
                readFailed = true
                throw e
            }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) {
                throw IndexOutOfBoundsException()
            }
            if (len == 0) return 0
            if (reachedEof) return -1
            return try {
                val count = delegate.read(b, off, len)
                if (count == -1) {
                    reachedEof = true
                } else if (count > 0) {
                    probe.update(b, off, count)
                }
                count
            } catch (e: IOException) {
                readFailed = true
                throw e
            } catch (e: RuntimeException) {
                readFailed = true
                throw e
            }
        }

        override fun skip(n: Long): Long {
            if (n <= 0L || reachedEof) return 0L
            var remaining = n
            var skipped = 0L
            val buffer = skipBuffer ?: ByteArray(SKIP_BUFFER_SIZE).also { skipBuffer = it }
            while (remaining > 0L) {
                val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                val count = read(buffer, 0, toRead)
                if (count <= 0) {
                    break
                }
                skipped += count
                remaining -= count
            }
            return skipped
        }

        override fun markSupported(): Boolean = false

        override fun mark(readlimit: Int) = Unit

        override fun reset() {
            throw IOException("mark/reset not supported")
        }

        override fun available(): Int = delegate.available()

        fun drainToEof() {
            if (readFailed) {
                throw IOException("Stream read failed before EOF")
            }
            if (reachedEof) return
            val buffer = ByteArray(DRAIN_BUFFER_SIZE)
            while (!reachedEof) {
                val count = read(buffer, 0, buffer.size)
                if (count < 0) {
                    break
                }
                if (count == 0 && read() < 0) {
                    break
                }
            }
        }

        override fun close() {
            delegate.close()
        }

        companion object {
            private const val SKIP_BUFFER_SIZE = 8 * 1024
            private const val DRAIN_BUFFER_SIZE = 64 * 1024
        }
    }

    internal class NonClosingInputStream(
        private val delegate: InputStream,
    ) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun skip(n: Long): Long = delegate.skip(n)
        override fun available(): Int = delegate.available()
        override fun markSupported(): Boolean = delegate.markSupported()
        override fun mark(readlimit: Int) = delegate.mark(readlimit)
        override fun reset() = delegate.reset()
        override fun close() = Unit
    }

    internal data class RawCursorMediaRow(
        val id: Long,
        val displayName: String?,
        val mimeType: String?,
        val sizeBytes: Long,
        val relativePath: String?,
        val dateTakenMs: Long = 0L,
        val dateAddedSec: Long = 0L,
        val dateModifiedSec: Long = 0L,
        val durationMs: Long = 0L,
        val isPending: Int = 0,
        val isTrashed: Int = 0,
    )

    companion object {
        internal const val COLUMN_SIZE = "_size"
        internal const val COLUMN_IS_PENDING = "is_pending"
        internal const val COLUMN_RELATIVE_PATH = "relative_path"
        internal const val COLUMN_IS_TRASHED = "is_trashed"

        internal fun isEligibleMediaRow(
            sizeBytes: Long,
            isPending: Int,
            isTrashed: Int,
        ): Boolean = sizeBytes > 0L && isPending == 0 && isTrashed == 0

        internal fun buildFolderSelection(
            includeTrashed: Boolean,
            trashedColumn: String = COLUMN_IS_TRASHED,
        ): String {
            val base = "$COLUMN_SIZE > 0 AND $COLUMN_IS_PENDING = 0 AND $COLUMN_RELATIVE_PATH IS NOT NULL"
            return if (includeTrashed) "$base AND $trashedColumn = 0" else base
        }

        internal fun <T> queryWithSelectionAndTrashedFallback(
            baseProjection: List<String>,
            selectionBuilder: (includeTrashed: Boolean) -> String?,
            trashedColumn: String = COLUMN_IS_TRASHED,
            tryIncludeTrashed: Boolean,
            executeQuery: (projection: List<String>, selection: String?) -> T?,
        ): T? {
            if (tryIncludeTrashed) {
                try {
                    return executeQuery(baseProjection + trashedColumn, selectionBuilder(true))
                } catch (_: IllegalArgumentException) {
                    // Provider does not support IS_TRASHED; fall back without it.
                } catch (_: SecurityException) {
                    return null
                }
            }
            return try {
                executeQuery(baseProjection, selectionBuilder(false))
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        internal fun <T> queryWithTrashedFallback(
            baseProjection: List<String>,
            trashedColumn: String = COLUMN_IS_TRASHED,
            tryIncludeTrashed: Boolean,
            executeQuery: (List<String>) -> T?,
        ): T? = queryWithSelectionAndTrashedFallback(
            baseProjection = baseProjection,
            selectionBuilder = { null },
            trashedColumn = trashedColumn,
            tryIncludeTrashed = tryIncludeTrashed,
            executeQuery = { projection, _ -> executeQuery(projection) },
        )

        internal fun resolveFallbackTimestampMs(
            dateTakenMs: Long,
            dateModifiedSec: Long,
            dateAddedSec: Long,
        ): Long? {
            return when {
                dateTakenMs > 0L -> dateTakenMs
                dateModifiedSec > 0L -> dateModifiedSec * 1000L
                dateAddedSec > 0L -> dateAddedSec * 1000L
                else -> null
            }
        }

        internal fun buildIndexEntry(
            row: RawCursorMediaRow,
            isVideo: Boolean,
            allowedFolders: Set<String>,
            skipRawDng: Boolean,
            uriString: String,
            openInputStream: () -> InputStream,
        ): MediaIndexEntry? {
            if (!isEligibleMediaRow(row.sizeBytes, row.isPending, row.isTrashed)) return null
            val filename = row.displayName?.trim()
            if (filename.isNullOrEmpty()) return null

            val normalizedFolder = MediaPairingEngine.normalizeRelativeFolder(row.relativePath.orEmpty())
            if (normalizedFolder !in allowedFolders) return null

            if (!isVideo && skipRawDng && MediaPairingEngine.extensionOf(filename) == "dng") return null

            val fallbackMime = if (isVideo) "video/*" else "image/*"
            val mimeType = row.mimeType?.takeIf { it.isNotBlank() } ?: fallbackMime
            val dateModifiedSec = row.dateModifiedSec.coerceAtLeast(0L)
            val durationMs = if (isVideo) row.durationMs.coerceAtLeast(0L) else 0L
            val fallbackTimestampMs = resolveFallbackTimestampMs(
                dateTakenMs = row.dateTakenMs.coerceAtLeast(0L),
                dateModifiedSec = dateModifiedSec,
                dateAddedSec = row.dateAddedSec.coerceAtLeast(0L),
            )

            val fileRef = MediaFileRef(
                filename = filename,
                mimeType = mimeType,
                sizeBytes = row.sizeBytes,
                relativeFolder = normalizedFolder,
                uriString = uriString,
                openInputStream = openInputStream,
                dateModifiedSeconds = dateModifiedSec,
            )
            return MediaIndexEntry(
                file = fileRef,
                isVideo = isVideo,
                durationMs = durationMs,
                fallbackTimestampMs = fallbackTimestampMs,
            )
        }

        internal fun accumulateFolderCount(
            counts: MutableMap<String, Int>,
            relativePath: String?,
            sizeBytes: Long,
            isPending: Int,
            isTrashed: Int,
        ) {
            if (!isEligibleMediaRow(sizeBytes, isPending, isTrashed)) return
            val normalized = MediaPairingEngine.normalizeRelativeFolder(relativePath.orEmpty())
            if (normalized.isEmpty()) return
            counts[normalized] = (counts[normalized] ?: 0) + 1
        }

        internal fun probeAndPairEntries(
            entries: List<MediaIndexEntry>,
            selectedFolders: Set<String>,
            skipRawDng: Boolean,
            exifMetadataReader: ExifMetadataReader,
            probeCache: MediaProbeCache,
            pairingEngine: MediaPairingEngine,
            videoGpsReader: (MediaFileRef) -> GpsCoordinates?,
        ): List<MediaCandidate> {
            val allowedFolders = selectedFolders
                .map(MediaPairingEngine::normalizeRelativeFolder)
                .filter { it.isNotEmpty() }
                .toSet()
            if (allowedFolders.isEmpty() || entries.isEmpty()) {
                return emptyList()
            }

            val records = ArrayList<RawMediaRecord>(entries.size)
            for (entry in entries) {
                val normalizedFolder = MediaPairingEngine.normalizeRelativeFolder(entry.relativeFolder)
                if (normalizedFolder !in allowedFolders) continue
                if (!entry.isVideo && skipRawDng && MediaPairingEngine.extensionOf(entry.filename) == "dng") {
                    continue
                }
                val normalizedFile = if (entry.file.relativeFolder == normalizedFolder) {
                    entry.file
                } else {
                    entry.file.copy(relativeFolder = normalizedFolder)
                }
                if (entry.isVideo) {
                    records.add(
                        probeVideoRecord(
                            fileRef = normalizedFile,
                            durationMs = entry.durationMs,
                            fallbackTimestampMs = entry.fallbackTimestampMs,
                            exifMetadataReader = exifMetadataReader,
                            probeCache = probeCache,
                            videoGpsReader = videoGpsReader,
                        ),
                    )
                } else {
                    records.add(
                        probeImageRecord(
                            fileRef = normalizedFile,
                            fallbackTimestampMs = entry.fallbackTimestampMs,
                            exifMetadataReader = exifMetadataReader,
                            probeCache = probeCache,
                        ),
                    )
                }
            }

            return pairingEngine.filterAndPair(
                records = records,
                selectedFolders = allowedFolders,
                skipRawDng = skipRawDng,
                detectMotionPhotos = true,
            )
        }

        internal fun probeVideoRecord(
            fileRef: MediaFileRef,
            durationMs: Long,
            fallbackTimestampMs: Long?,
            exifMetadataReader: ExifMetadataReader,
            probeCache: MediaProbeCache,
            videoGpsReader: (MediaFileRef) -> GpsCoordinates?,
        ): RawMediaRecord {
            val cached = probeCache.get(
                uriString = fileRef.uriString,
                sizeBytes = fileRef.sizeBytes,
                dateModifiedSeconds = fileRef.dateModifiedSeconds,
            )
            val takenAt: String
            val gps: GpsCoordinates?
            if (cached != null && cached.metadataProbed && cached.takenAt != null) {
                takenAt = cached.takenAt
                gps = cached.gps
            } else {
                takenAt = exifMetadataReader.formatTakenAtFromEpochMs(fallbackTimestampMs)
                gps = videoGpsReader(fileRef)
                probeCache.update(
                    uriString = fileRef.uriString,
                    sizeBytes = fileRef.sizeBytes,
                    dateModifiedSeconds = fileRef.dateModifiedSeconds,
                ) { existing ->
                    val base = existing ?: MediaProbeCacheEntry(
                        sizeBytes = fileRef.sizeBytes,
                        dateModifiedSeconds = fileRef.dateModifiedSeconds,
                    )
                    base.copy(
                        isMotionPhoto = false,
                        takenAt = takenAt,
                        gps = gps,
                        metadataProbed = true,
                    )
                }
            }

            return RawMediaRecord(
                file = fileRef,
                isVideo = true,
                durationMs = durationMs,
                takenAt = takenAt,
                gps = gps,
                isMotionPhoto = false,
            )
        }

        internal fun probeImageRecord(
            fileRef: MediaFileRef,
            fallbackTimestampMs: Long?,
            exifMetadataReader: ExifMetadataReader,
            probeCache: MediaProbeCache,
        ): RawMediaRecord {
            val cached = probeCache.get(
                uriString = fileRef.uriString,
                sizeBytes = fileRef.sizeBytes,
                dateModifiedSeconds = fileRef.dateModifiedSeconds,
            )
            if (cached != null && cached.metadataProbed && cached.takenAt != null) {
                return RawMediaRecord(
                    file = fileRef,
                    isVideo = false,
                    durationMs = 0L,
                    takenAt = cached.takenAt,
                    gps = cached.gps,
                    isMotionPhoto = cached.isMotionPhoto,
                )
            }

            val isJpeg = MediaPairingEngine.isJpegFile(fileRef.filename, fileRef.mimeType)
            val probe = MotionPhotoParser.StreamProbe(detectMotionPhoto = isJpeg)
            return try {
                val exif = SinglePassProbeInputStream(fileRef.openInputStream(), probe).use { probeStream ->
                    val readExif = BufferedInputStream(NonClosingInputStream(probeStream)).use { buffered ->
                        exifMetadataReader.read(buffered, fallbackTimestampMs = fallbackTimestampMs)
                    }
                    probeStream.drainToEof()
                    if (probeStream.hasFailed || !probeStream.isEofReached) {
                        throw IOException("Incomplete probe stream read for ${fileRef.uriString}")
                    }
                    readExif
                }
                val probeResult = probe.finish()
                val isMotionPhoto = if (isJpeg) probeResult.isMotionPhoto else false
                val sha256 = probeResult.originalSha256?.takeIf { it.isNotEmpty() }
                probeCache.update(
                    uriString = fileRef.uriString,
                    sizeBytes = fileRef.sizeBytes,
                    dateModifiedSeconds = fileRef.dateModifiedSeconds,
                ) { existing ->
                    val base = existing ?: MediaProbeCacheEntry(
                        sizeBytes = fileRef.sizeBytes,
                        dateModifiedSeconds = fileRef.dateModifiedSeconds,
                    )
                    base.copy(
                        sha256 = sha256 ?: base.sha256,
                        isMotionPhoto = isMotionPhoto,
                        takenAt = exif.takenAt,
                        gps = exif.gps,
                        metadataProbed = true,
                    )
                }
                RawMediaRecord(
                    file = fileRef,
                    isVideo = false,
                    durationMs = 0L,
                    takenAt = exif.takenAt,
                    gps = exif.gps,
                    isMotionPhoto = isMotionPhoto,
                )
            } catch (_: Exception) {
                RawMediaRecord(
                    file = fileRef,
                    isVideo = false,
                    durationMs = 0L,
                    takenAt = exifMetadataReader.formatTakenAtFromEpochMs(fallbackTimestampMs),
                    gps = null,
                    isMotionPhoto = null,
                )
            }
        }

        internal fun openOriginalOrFallback(
            resolver: ContentResolver,
            contentUri: Uri,
        ): InputStream {
            val originalUri = try {
                MediaStore.setRequireOriginal(contentUri)
            } catch (_: SecurityException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }

            if (originalUri != null) {
                try {
                    val stream = resolver.openInputStream(originalUri)
                    if (stream != null) return stream
                } catch (_: SecurityException) {
                    // Fall back to plain contentUri.
                } catch (_: UnsupportedOperationException) {
                    // Fall back to plain contentUri.
                }
            }

            return resolver.openInputStream(contentUri)
                ?: throw FileNotFoundException("Unable to open read-only stream for $contentUri")
        }
    }
}
