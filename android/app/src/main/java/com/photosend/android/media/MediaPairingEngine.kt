package com.photosend.android.media

import com.photosend.android.model.DEFAULT_SELECTED_FOLDERS
import com.photosend.android.model.InMemoryMediaProbeCache
import com.photosend.android.model.LocalBaselineEntry
import com.photosend.android.model.MediaCandidate
import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MediaIndexEntry
import com.photosend.android.model.MediaProbeCache
import com.photosend.android.model.MediaProbeCacheEntry
import com.photosend.android.model.MotionPhotoProcessor
import com.photosend.android.protocol.GpsCoordinates
import com.photosend.android.protocol.MediaType
import com.photosend.android.protocol.ProtocolValidator
import java.time.Instant
import java.util.Locale

data class RawMediaRecord(
    val file: MediaFileRef,
    val isVideo: Boolean,
    val durationMs: Long = 0L,
    val takenAt: String,
    val gps: GpsCoordinates? = null,
    val isMotionPhoto: Boolean? = null,
) {
    val filename: String get() = file.filename
    val relativeFolder: String get() = file.relativeFolder
    val mimeType: String get() = file.mimeType
    val sizeBytes: Long get() = file.sizeBytes
}

/**
 * Pure-JVM media filtering, dual-file live photo pairing, and single-file Motion Photo
 * classification engine.
 */
class MediaPairingEngine(
    private val motionPhotoProcessor: MotionPhotoProcessor? = MotionPhotoParser(),
    private val probeCache: MediaProbeCache = InMemoryMediaProbeCache(),
) {
    fun filterAndPair(
        records: List<RawMediaRecord>,
        selectedFolders: Set<String> = DEFAULT_SELECTED_FOLDERS,
        skipRawDng: Boolean = true,
        detectMotionPhotos: Boolean = true,
    ): List<MediaCandidate> {
        val allowedFolders = selectedFolders
            .map(::normalizeRelativeFolder)
            .filter { it.isNotEmpty() }
            .toSet()
        if (allowedFolders.isEmpty()) {
            return emptyList()
        }

        val filtered = records.mapNotNull { record ->
            val normalizedFolder = normalizeRelativeFolder(record.relativeFolder)
            if (normalizedFolder !in allowedFolders) {
                return@mapNotNull null
            }
            val ext = extensionOf(record.filename)
            if (skipRawDng && ext == RAW_DNG_EXTENSION) {
                return@mapNotNull null
            }
            NormalizedRecord(
                raw = record,
                normalizedFolder = normalizedFolder,
                extension = ext,
                baseNameKey = baseNameOf(record.filename),
            )
        }

        val grouped = filtered.groupBy { it.normalizedFolder to it.baseNameKey }
        val candidates = mutableListOf<MediaCandidate>()

        for ((groupKey, items) in grouped) {
            val (folder, _) = groupKey
            val pairableImages = items
                .filter { !it.raw.isVideo && it.extension in PAIRABLE_IMAGE_EXTENSIONS }
                .sortedBy { it.raw.filename.lowercase(Locale.ROOT) }
            val pairableVideos = items
                .filter {
                    it.raw.isVideo &&
                        it.extension in PAIRABLE_VIDEO_EXTENSIONS &&
                        it.raw.durationMs in 0L..MAX_LIVE_PHOTO_VIDEO_DURATION_MS
                }
                .sortedBy { it.raw.filename.lowercase(Locale.ROOT) }

            val pairedCount = minOf(pairableImages.size, pairableVideos.size)
            val consumed = HashSet<NormalizedRecord>()

            for (i in 0 until pairedCount) {
                val image = pairableImages[i]
                val video = pairableVideos[i]
                consumed.add(image)
                consumed.add(video)
                candidates.add(
                    MediaCandidate(
                        primary = image.raw.file.copy(relativeFolder = folder),
                        companion = video.raw.file.copy(relativeFolder = folder),
                        mediaType = MediaType.LIVE_PHOTO_PAIR,
                        takenAt = image.raw.takenAt,
                        gps = image.raw.gps ?: video.raw.gps,
                        relativeFolder = folder,
                    ),
                )
            }

            for (item in items) {
                if (item in consumed) continue
                val mediaType = when {
                    item.raw.isVideo -> MediaType.VIDEO
                    detectMotionPhotos && isJpegCandidate(item) && isMotionPhoto(item.raw) ->
                        MediaType.MOTION_PHOTO
                    else -> MediaType.PHOTO
                }
                candidates.add(
                    MediaCandidate(
                        primary = item.raw.file.copy(relativeFolder = folder),
                        companion = null,
                        mediaType = mediaType,
                        takenAt = item.raw.takenAt,
                        gps = item.raw.gps,
                        relativeFolder = folder,
                    ),
                )
            }
        }

        return candidates.sortedWith(CANDIDATE_COMPARATOR)
    }

    private fun isJpegCandidate(item: NormalizedRecord): Boolean {
        return item.extension in JPEG_EXTENSIONS ||
            item.raw.mimeType.equals("image/jpeg", ignoreCase = true)
    }

    private fun isMotionPhoto(record: RawMediaRecord): Boolean {
        record.isMotionPhoto?.let { return it }
        val file = record.file
        val cached = probeCache.get(
            uriString = file.uriString,
            sizeBytes = file.sizeBytes,
            dateModifiedSeconds = file.dateModifiedSeconds,
        )
        cached?.isMotionPhoto?.let { return it }

        val processor = motionPhotoProcessor ?: return false
        return try {
            val result = processor.inspectAndMaybeStrip(file, stripVideo = false)
            probeCache.update(
                uriString = file.uriString,
                sizeBytes = file.sizeBytes,
                dateModifiedSeconds = file.dateModifiedSeconds,
            ) { existing ->
                val base = existing ?: MediaProbeCacheEntry(
                    sizeBytes = file.sizeBytes,
                    dateModifiedSeconds = file.dateModifiedSeconds,
                )
                base.copy(
                    sha256 = result.originalSha256?.takeIf { it.isNotEmpty() } ?: base.sha256,
                    isMotionPhoto = result.isMotionPhoto,
                )
            }
            result.isMotionPhoto
        } catch (_: Exception) {
            false
        }
    }

    private class NormalizedRecord(
        val raw: RawMediaRecord,
        val normalizedFolder: String,
        val extension: String,
        val baseNameKey: String,
    )

    companion object {
        const val MAX_LIVE_PHOTO_VIDEO_DURATION_MS: Long = 10_000L

        private const val RAW_DNG_EXTENSION = "dng"
        private val JPEG_EXTENSIONS = setOf("jpg", "jpeg")
        private val PAIRABLE_IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "heic", "heif")
        private val PAIRABLE_VIDEO_EXTENSIONS = setOf("mp4", "mov")
        private val MULTI_SLASH_REGEX = Regex("""/+""")

        /**
         * O(1) physical-file double-key pruning executed between Stage 1 and Stage 2.
         *
         * Dual-file live photo pairs where both sides match the baseline are pruned completely.
         * If only one side of a pairable group (`durationMs in 0..10_000`) misses the baseline,
         * all pairable siblings in that group are retained for Stage 2 so `LIVE_PHOTO_PAIR`
         * semantics stay intact, while non-pairable videos (>10s) that match stay pruned.
         */
        fun pruneWithLocalBaseline(
            entries: List<MediaIndexEntry>,
            baselineEntries: List<LocalBaselineEntry>,
        ): List<MediaIndexEntry> {
            if (entries.isEmpty()) return emptyList()
            if (baselineEntries.isEmpty()) return entries

            val matcher = LocalBaselineMatcher(baselineEntries)
            val grouped = entries.groupBy { entry ->
                normalizeRelativeFolder(entry.relativeFolder) to baseNameOf(entry.filename)
            }
            val kept = ArrayList<MediaIndexEntry>()

            for ((_, items) in grouped) {
                val isUnpruned = BooleanArray(items.size)
                val isPairableImage = BooleanArray(items.size)
                val isPairableVideo = BooleanArray(items.size)
                var anyUnpruned = false
                var hasPairableImage = false
                var hasPairableVideo = false
                var hasUnprunedPairableImage = false
                var hasUnprunedPairableVideo = false

                for (i in items.indices) {
                    val item = items[i]
                    val ext = extensionOf(item.filename)
                    val pairableImg = !item.isVideo && ext in PAIRABLE_IMAGE_EXTENSIONS
                    val pairableVid = item.isVideo &&
                        ext in PAIRABLE_VIDEO_EXTENSIONS &&
                        item.durationMs in 0L..MAX_LIVE_PHOTO_VIDEO_DURATION_MS
                    val unpruned = !matcher.matches(item.file)

                    isPairableImage[i] = pairableImg
                    isPairableVideo[i] = pairableVid
                    isUnpruned[i] = unpruned

                    if (pairableImg) hasPairableImage = true
                    if (pairableVid) hasPairableVideo = true
                    if (unpruned) {
                        anyUnpruned = true
                        if (pairableImg) hasUnprunedPairableImage = true
                        if (pairableVid) hasUnprunedPairableVideo = true
                    }
                }

                if (!anyUnpruned) {
                    continue
                }

                val keepPairableSiblings =
                    (hasUnprunedPairableImage && hasPairableVideo) ||
                        (hasUnprunedPairableVideo && hasPairableImage)

                for (i in items.indices) {
                    if (isUnpruned[i] || (keepPairableSiblings && (isPairableImage[i] || isPairableVideo[i]))) {
                        kept.add(items[i])
                    }
                }
            }

            return kept
        }

        private val CANDIDATE_COMPARATOR: Comparator<MediaCandidate> = Comparator { a, b ->
            val instantA = parseInstantOrNull(a.takenAt)
            val instantB = parseInstantOrNull(b.takenAt)
            val timeCmp = if (instantA != null && instantB != null) {
                instantA.compareTo(instantB)
            } else {
                a.takenAt.compareTo(b.takenAt)
            }
            if (timeCmp != 0) return@Comparator timeCmp

            val folderCmp = a.relativeFolder.compareTo(b.relativeFolder, ignoreCase = true)
            if (folderCmp != 0) return@Comparator folderCmp

            val nameCmp = a.primary.filename.compareTo(b.primary.filename, ignoreCase = true)
            if (nameCmp != 0) return@Comparator nameCmp

            a.primary.filename.compareTo(b.primary.filename)
        }

        fun normalizeRelativeFolder(raw: String): String {
            return raw
                .trim()
                .replace('\\', '/')
                .replace(MULTI_SLASH_REGEX, "/")
                .trim('/')
        }

        internal fun isJpegFile(filename: String, mimeType: String): Boolean {
            return extensionOf(filename) in JPEG_EXTENSIONS ||
                mimeType.equals("image/jpeg", ignoreCase = true)
        }

        internal fun extensionOf(filename: String): String {
            val dot = filename.lastIndexOf('.')
            if (dot <= 0 || dot == filename.length - 1) return ""
            return filename.substring(dot + 1).lowercase(Locale.ROOT)
        }

        internal fun baseNameOf(filename: String): String {
            val dot = filename.lastIndexOf('.')
            val rawBase = if (dot > 0) filename.substring(0, dot) else filename
            return rawBase.lowercase(Locale.ROOT)
        }

        private fun parseInstantOrNull(takenAt: String): Instant? {
            return try {
                ProtocolValidator.validateTakenAt(takenAt).toInstant()
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    /**
     * Strict OR double-key matcher with no timestamp watermark.
     *
     * Normal baseline rows (`sizeBytes > 0 && dateModifiedSeconds > 0`) match on:
     * - `stableKey = (normalizedRelativeFolder, displayName, sizeBytes, dateModifiedSeconds)`
     * - `uriKey = (uriString, sizeBytes, dateModifiedSeconds)`
     *
     * Only dirty baseline rows (`dateModifiedSeconds == 0 && sizeBytes > 0`) degrade to
     * ignoring `mtime`, and `sizeBytes <= 0` never matches.
     */
    internal class LocalBaselineMatcher(entries: List<LocalBaselineEntry>) {
        private data class StableKey(
            val normalizedRelativeFolder: String,
            val displayName: String,
            val sizeBytes: Long,
            val dateModifiedSeconds: Long,
        )

        private data class UriKey(
            val uriString: String,
            val sizeBytes: Long,
            val dateModifiedSeconds: Long,
        )

        private data class DegradedStableKey(
            val normalizedRelativeFolder: String,
            val displayName: String,
            val sizeBytes: Long,
        )

        private data class DegradedUriKey(
            val uriString: String,
            val sizeBytes: Long,
        )

        private val stableKeys = HashSet<StableKey>(entries.size)
        private val uriKeys = HashSet<UriKey>(entries.size)
        private val degradedStableKeys = HashSet<DegradedStableKey>()
        private val degradedUriKeys = HashSet<DegradedUriKey>()

        init {
            for (entry in entries) {
                if (entry.sizeBytes <= 0L) continue
                val folder = normalizeRelativeFolder(entry.relativeFolder)
                if (entry.dateModifiedSeconds > 0L) {
                    stableKeys.add(
                        StableKey(folder, entry.displayName, entry.sizeBytes, entry.dateModifiedSeconds),
                    )
                    uriKeys.add(
                        UriKey(entry.uriString, entry.sizeBytes, entry.dateModifiedSeconds),
                    )
                } else if (entry.dateModifiedSeconds == 0L) {
                    degradedStableKeys.add(
                        DegradedStableKey(folder, entry.displayName, entry.sizeBytes),
                    )
                    degradedUriKeys.add(
                        DegradedUriKey(entry.uriString, entry.sizeBytes),
                    )
                }
            }
        }

        fun matches(file: MediaFileRef): Boolean {
            if (file.sizeBytes <= 0L) return false
            val folder = normalizeRelativeFolder(file.relativeFolder)
            if (file.dateModifiedSeconds > 0L) {
                if (StableKey(folder, file.filename, file.sizeBytes, file.dateModifiedSeconds) in stableKeys) {
                    return true
                }
                if (UriKey(file.uriString, file.sizeBytes, file.dateModifiedSeconds) in uriKeys) {
                    return true
                }
            }
            if (DegradedStableKey(folder, file.filename, file.sizeBytes) in degradedStableKeys) {
                return true
            }
            if (DegradedUriKey(file.uriString, file.sizeBytes) in degradedUriKeys) {
                return true
            }
            return false
        }
    }
}
