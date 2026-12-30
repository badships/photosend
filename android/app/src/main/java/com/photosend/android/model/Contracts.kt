package com.photosend.android.model

import com.photosend.android.protocol.GpsCoordinates
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Secure per-target bearer token store (Android Keystore AES-GCM in production, in-memory in tests).
 * Implementations must never log tokens in plaintext.
 */
interface TokenStore {
    suspend fun getToken(targetId: String): String?
    suspend fun saveToken(targetId: String, token: String)
    suspend fun deleteToken(targetId: String)
}

/**
 * Persistent installation-scoped client device identifier used during pairing.
 */
interface ClientDeviceIdStore {
    suspend fun getOrCreateClientDeviceId(): String
}

/**
 * Thread-safe in-memory [ClientDeviceIdStore] for tests and default fallback wiring.
 */
class InMemoryClientDeviceIdStore(
    private val idProvider: () -> String = { UUID.randomUUID().toString() },
) : ClientDeviceIdStore {
    private val mutex = Mutex()

    @Volatile
    private var cachedId: String? = null

    override suspend fun getOrCreateClientDeviceId(): String {
        cachedId?.let { return it }
        return mutex.withLock {
            cachedId?.let { return@withLock it }
            val generated = idProvider().trim().ifEmpty { UUID.randomUUID().toString() }
            cachedId = generated
            generated
        }
    }
}

/**
 * Persistent multi-target configuration store isolated per [Target.id].
 */
interface TargetRepository {
    val targets: StateFlow<List<Target>>
    val targetsLoaded: StateFlow<Boolean>
    suspend fun listTargets(): List<Target> = targets.value
    suspend fun getTarget(targetId: String): Target?
    suspend fun upsertTarget(target: Target)
    suspend fun updateTarget(targetId: String, transform: (Target) -> Target): Target?
    suspend fun deleteTarget(targetId: String)
}

/**
 * Resumable upload session checkpoint keyed by (targetId, originalSha256).
 */
@Serializable
data class UploadCheckpoint(
    val uploadId: String,
    val originalSha256: String,
    val payloadSha256: String,
    val companionOriginalSha256: String? = null,
    val companionPayloadSha256: String? = null,
    val strippedStatic: Boolean = false,
)

interface UploadCheckpointStore {
    suspend fun get(targetId: String, originalSha256: String): UploadCheckpoint?
    suspend fun save(targetId: String, checkpoint: UploadCheckpoint)
    suspend fun remove(targetId: String, originalSha256: String)
    suspend fun clearForTarget(targetId: String)
}

/**
 * Read-only media discovery and folder listing contract.
 */
interface MediaScanner {
    /**
     * Stage 1: pure metadata index scan without opening file streams or accessing probe cache.
     */
    suspend fun scanIndex(
        selectedFolders: Set<String>,
        skipRawDng: Boolean,
    ): List<MediaIndexEntry>

    /**
     * Stage 2: probe EXIF / MotionPhoto / video metadata for selected index entries and pair them.
     */
    suspend fun probeAndPair(
        entries: List<MediaIndexEntry>,
        selectedFolders: Set<String>,
        skipRawDng: Boolean,
    ): List<MediaCandidate>

    suspend fun scanCandidates(
        selectedFolders: Set<String>,
        skipRawDng: Boolean,
    ): List<MediaCandidate> = probeAndPair(
        entries = scanIndex(selectedFolders, skipRawDng),
        selectedFolders = selectedFolders,
        skipRawDng = skipRawDng,
    )

    suspend fun listFolders(): List<MediaFolderInfo>
}

/**
 * Thrown when a persisted local baseline snapshot is missing, unreadable, non-regular,
 * or contains corrupted/invalid entries (Fail-Closed).
 */
class LocalBaselineException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Per-target physical file snapshot store.
 */
interface LocalBaselineStore {
    /**
     * Loads all entries for [targetId].
     * Returns `null` if no baseline file exists for [targetId].
     * Throws [LocalBaselineException] if the file exists but cannot be read, is not a regular file,
     * or contains any corrupted/truncated/invalid line.
     */
    fun load(targetId: String): List<LocalBaselineEntry>?

    /**
     * Atomically replaces the baseline for [targetId] with [entries].
     * On failure, throws and must leave any prior baseline intact while cleaning up temp files.
     */
    fun save(targetId: String, entries: List<LocalBaselineEntry>)

    /**
     * Deletes the baseline file and any leftover temp file for [targetId].
     */
    fun delete(targetId: String)
}

/**
 * Thread-safe in-memory [LocalBaselineStore] for tests and ephemeral use.
 */
class InMemoryLocalBaselineStore : LocalBaselineStore {
    private val baselines = ConcurrentHashMap<String, List<LocalBaselineEntry>>()

    override fun load(targetId: String): List<LocalBaselineEntry>? {
        return baselines[targetId]?.toList()
    }

    override fun save(targetId: String, entries: List<LocalBaselineEntry>) {
        baselines[targetId] = entries.toList()
    }

    override fun delete(targetId: String) {
        baselines.remove(targetId)
    }
}

/**
 * Outcome of inspecting and optionally stripping a single-file Android Motion Photo.
 */
data class MotionPhotoResult(
    val isMotionPhoto: Boolean,
    val strippedBytes: ByteArray? = null,
    val originalSha256: String? = null,
    val payloadSha256: String? = null,
    val videoOffset: Long? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MotionPhotoResult) return false
        if (isMotionPhoto != other.isMotionPhoto) return false
        if (strippedBytes != null) {
            if (other.strippedBytes == null || !strippedBytes.contentEquals(other.strippedBytes)) {
                return false
            }
        } else if (other.strippedBytes != null) {
            return false
        }
        if (originalSha256 != other.originalSha256) return false
        if (payloadSha256 != other.payloadSha256) return false
        if (videoOffset != other.videoOffset) return false
        return true
    }

    override fun hashCode(): Int {
        var result = isMotionPhoto.hashCode()
        result = 31 * result + (strippedBytes?.contentHashCode() ?: 0)
        result = 31 * result + (originalSha256?.hashCode() ?: 0)
        result = 31 * result + (payloadSha256?.hashCode() ?: 0)
        result = 31 * result + (videoOffset?.hashCode() ?: 0)
        return result
    }
}

interface MotionPhotoProcessor {
    fun inspectAndMaybeStrip(
        file: MediaFileRef,
        stripVideo: Boolean,
    ): MotionPhotoResult
}

/**
 * Probes LAN host (2s timeout) and falls back to Tailscale host when configured.
 */
interface EndpointResolver {
    suspend fun resolveReachableBaseUrl(target: Target): String
}

/**
 * Cached media fingerprint and probe metadata keyed by content URI and invalidated by
 * ([sizeBytes], [dateModifiedSeconds]).
 */
@Serializable
data class MediaProbeCacheEntry(
    val sizeBytes: Long,
    val dateModifiedSeconds: Long,
    val sha256: String? = null,
    val isMotionPhoto: Boolean? = null,
    val takenAt: String? = null,
    val gps: GpsCoordinates? = null,
    val metadataProbed: Boolean = false,
)

/**
 * Persistent or in-memory cache of media hashes and probed metadata.
 * Callers must pass current ([sizeBytes], [dateModifiedSeconds]) so stale entries are ignored.
 */
interface MediaProbeCache {
    fun get(
        uriString: String,
        sizeBytes: Long,
        dateModifiedSeconds: Long,
    ): MediaProbeCacheEntry?

    fun update(
        uriString: String,
        sizeBytes: Long,
        dateModifiedSeconds: Long,
        transform: (MediaProbeCacheEntry?) -> MediaProbeCacheEntry,
    ): MediaProbeCacheEntry
}

/**
 * Thread-safe in-memory [MediaProbeCache] implementation for tests and ephemeral use.
 */
class InMemoryMediaProbeCache : MediaProbeCache {
    private val entries = ConcurrentHashMap<String, MediaProbeCacheEntry>()

    override fun get(
        uriString: String,
        sizeBytes: Long,
        dateModifiedSeconds: Long,
    ): MediaProbeCacheEntry? {
        val entry = entries[uriString] ?: return null
        return if (entry.sizeBytes == sizeBytes && entry.dateModifiedSeconds == dateModifiedSeconds) {
            entry
        } else {
            null
        }
    }

    override fun update(
        uriString: String,
        sizeBytes: Long,
        dateModifiedSeconds: Long,
        transform: (MediaProbeCacheEntry?) -> MediaProbeCacheEntry,
    ): MediaProbeCacheEntry {
        var result: MediaProbeCacheEntry? = null
        entries.compute(uriString) { _, existing ->
            val current = existing?.takeIf {
                it.sizeBytes == sizeBytes && it.dateModifiedSeconds == dateModifiedSeconds
            }
            val next = transform(current).copy(
                sizeBytes = sizeBytes,
                dateModifiedSeconds = dateModifiedSeconds,
            )
            result = next
            next
        }
        return result!!
    }
}

/**
 * High-level orchestration entry point shared by Compose UI, foreground service, and background worker.
 */
interface SyncCoordinator {
    val progress: StateFlow<Map<String, SyncProgress>>
    suspend fun pair(rawPayloadJson: String, deviceName: String): Result<Target>
    suspend fun applyDayOneChoice(
        targetId: String,
        choice: DayOneChoice,
        selectedFolders: Set<String>? = null,
    ): SyncResult
    suspend fun enableFolderWithBaseline(targetId: String, relativeFolder: String): Result<Target>
    suspend fun syncTarget(targetId: String): SyncResult
    suspend fun syncAllEligible(): Map<String, SyncResult>
    suspend fun deleteTarget(targetId: String)
}
