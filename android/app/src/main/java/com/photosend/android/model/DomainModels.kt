package com.photosend.android.model

import com.photosend.android.protocol.GpsCoordinates
import com.photosend.android.protocol.MediaType
import kotlinx.serialization.Serializable
import java.io.InputStream

val DEFAULT_SELECTED_FOLDERS: Set<String> = setOf("DCIM/Camera")

/**
 * Persisted receiver pairing metadata (never contains device_token; tokens live in TokenStore).
 */
@Serializable
data class Target(
    val id: String,
    val name: String,
    val lanHost: String,
    val tailscaleHost: String? = null,
    val port: Int,
    val deviceId: String,
    val dayOneModeCompleted: Boolean = false,
    val usesLocalBaseline: Boolean = false,
    val baselineEntryCount: Int = 0,
    val selectedFolders: Set<String> = DEFAULT_SELECTED_FOLDERS,
    val stripMotionPhotoVideo: Boolean = false,
    val skipRawDng: Boolean = true,
    val backgroundSyncEnabled: Boolean = false,
    val lastSyncAt: String? = null,
    val lastSyncedCount: Int = 0,
    val lastError: String? = null,
)

enum class DayOneChoice {
    NEW_ONLY,
    ALL_EXISTING,
}

data class MediaFolderInfo(
    val relativePath: String,
    val displayName: String,
    val itemCount: Int = 0,
)

/**
 * Streamable reference to a local media file.
 * Works for both JVM test fixtures and Android ContentResolver URIs (with setRequireOriginal).
 * Callers must close the stream returned by [openInputStream].
 */
data class MediaFileRef(
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
    val relativeFolder: String,
    val uriString: String,
    val openInputStream: () -> InputStream,
    val dateModifiedSeconds: Long = 0L,
)

/**
 * Lightweight physical media index row collected during Stage 1 without opening file streams.
 */
data class MediaIndexEntry(
    val file: MediaFileRef,
    val isVideo: Boolean,
    val durationMs: Long = 0L,
    val fallbackTimestampMs: Long? = null,
) {
    val filename: String get() = file.filename
    val relativeFolder: String get() = file.relativeFolder
    val mimeType: String get() = file.mimeType
    val sizeBytes: Long get() = file.sizeBytes
    val dateModifiedSeconds: Long get() = file.dateModifiedSeconds
}

/**
 * Physical file snapshot record persisted per target for zero-read Day-1 and incremental pruning.
 */
@Serializable
data class LocalBaselineEntry(
    val relativeFolder: String,
    val displayName: String,
    val uriString: String,
    val sizeBytes: Long,
    val dateModifiedSeconds: Long,
)

/**
 * Logical sync item discovered by [MediaScanner].
 * For [MediaType.LIVE_PHOTO_PAIR], [companion] holds the paired short video.
 */
data class MediaCandidate(
    val primary: MediaFileRef,
    val companion: MediaFileRef? = null,
    val mediaType: MediaType,
    val takenAt: String,
    val gps: GpsCoordinates? = null,
    val relativeFolder: String,
)

enum class SyncPhase {
    IDLE,
    PROBING,
    SCANNING,
    BASELINING,
    CHECKING,
    UPLOADING,
    COMPLETED,
    FAILED,
}

data class SyncProgress(
    val targetId: String,
    val phase: SyncPhase = SyncPhase.IDLE,
    val currentIndex: Int = 0,
    val totalCount: Int = 0,
    val currentFilename: String? = null,
    val bytesSent: Long = 0L,
    val bytesTotal: Long = 0L,
    val message: String? = null,
) {
    val fraction: Float
        get() = when {
            phase == SyncPhase.COMPLETED -> 1f
            totalCount <= 0 -> 0f
            else -> (currentIndex.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
        }
}

data class SyncSummary(
    val targetId: String,
    val scannedCount: Int = 0,
    val uploadedCount: Int = 0,
    val duplicateCount: Int = 0,
    val baselineRecordedCount: Int = 0,
    val baselineAlreadyExistedCount: Int = 0,
    val failedCount: Int = 0,
    val endpointUsed: String? = null,
    val completedAt: String? = null,
)

sealed interface SyncResult {
    data class Success(val summary: SyncSummary) : SyncResult
    data class Failure(
        val message: String,
        val cause: Throwable? = null,
        val partialSummary: SyncSummary? = null,
    ) : SyncResult
}
