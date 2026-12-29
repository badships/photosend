package com.photosend.android.model

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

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
 * Persistent multi-target configuration store isolated per [Target.id].
 */
interface TargetRepository {
    val targets: StateFlow<List<Target>>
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
    suspend fun scanCandidates(
        selectedFolders: Set<String>,
        skipRawDng: Boolean,
    ): List<MediaCandidate>

    suspend fun listFolders(): List<MediaFolderInfo>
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
 * High-level orchestration entry point shared by Compose UI, foreground service, and background worker.
 */
interface SyncCoordinator {
    val progress: StateFlow<Map<String, SyncProgress>>
    suspend fun pair(rawPayloadJson: String, deviceName: String): Result<Target>
    suspend fun applyDayOneChoice(targetId: String, choice: DayOneChoice): SyncResult
    suspend fun syncTarget(targetId: String): SyncResult
    suspend fun syncAllEligible(): Map<String, SyncResult>
    suspend fun deleteTarget(targetId: String)
}
