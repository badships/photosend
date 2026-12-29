package com.photosend.android.protocol

import com.photosend.android.network.PrivateNetworkGuard
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

object ProtocolConstants {
    const val PROTOCOL_VERSION = "0.1"
    const val PAIRING_PAYLOAD_VERSION = 1

    const val MAX_FINGERPRINT_BATCH_SIZE = 1000
    const val MAX_UPLOAD_ID_LENGTH = 128
    const val SHA256_HEX_LENGTH = 64

    const val MIN_PORT = 1
    const val MAX_PORT = 65535

    const val CONTENT_TYPE_JSON = "application/json; charset=utf-8"
    const val CONTENT_TYPE_OCTET_STREAM = "application/octet-stream"
    const val API_PREFIX = "/api/v1"
}

@OptIn(ExperimentalSerializationApi::class)
val ProtocolJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
enum class MediaType(val wireValue: String) {
    @SerialName("photo")
    PHOTO("photo"),

    @SerialName("video")
    VIDEO("video"),

    @SerialName("motion_photo")
    MOTION_PHOTO("motion_photo"),

    @SerialName("live_photo_pair")
    LIVE_PHOTO_PAIR("live_photo_pair"),
}

@Serializable
enum class UploadPart(val wireValue: String) {
    @SerialName("primary")
    PRIMARY("primary"),

    @SerialName("companion")
    COMPANION("companion"),
}

@Serializable
enum class CommitStatus(val wireValue: String) {
    @SerialName("imported")
    IMPORTED("imported"),

    @SerialName("duplicate")
    DUPLICATE("duplicate"),
}

@Serializable
enum class DestinationKind(val wireValue: String) {
    @SerialName("apple_photos")
    APPLE_PHOTOS("apple_photos"),

    @SerialName("local_folder")
    LOCAL_FOLDER("local_folder"),
}

@Serializable
enum class ErrorCode(val wireValue: String) {
    @SerialName("unauthorized")
    UNAUTHORIZED("unauthorized"),

    @SerialName("invalid_request")
    INVALID_REQUEST("invalid_request"),

    @SerialName("offset_mismatch")
    OFFSET_MISMATCH("offset_mismatch"),

    @SerialName("checksum_mismatch")
    CHECKSUM_MISMATCH("checksum_mismatch"),

    @SerialName("quota_exceeded")
    QUOTA_EXCEEDED("quota_exceeded"),

    @SerialName("not_found")
    NOT_FOUND("not_found"),

    @SerialName("destination_error")
    DESTINATION_ERROR("destination_error"),

    @SerialName("internal_error")
    INTERNAL_ERROR("internal_error"),
}

@Serializable
data class ErrorDetail(
    val code: ErrorCode,
    val message: String,
    @SerialName("received_bytes")
    val receivedBytes: Long? = null,
)

@Serializable
data class ErrorResponse(
    val error: ErrorDetail,
)

@Serializable
data class PairingPayload(
    val v: Int,
    val name: String,
    @SerialName("lan_host")
    val lanHost: String,
    @SerialName("tailscale_host")
    val tailscaleHost: String = "",
    val port: Int,
    @SerialName("pairing_token")
    val pairingToken: String,
)

@Serializable
data class HealthResponse(
    val status: String,
    val version: String,
    @SerialName("receiver_name")
    val receiverName: String,
)

@Serializable
data class PairRequest(
    @SerialName("pairing_token")
    val pairingToken: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("device_name")
    val deviceName: String,
)

@Serializable
data class PairResponse(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("device_token")
    val deviceToken: String,
    @SerialName("receiver_name")
    val receiverName: String,
)

@Serializable
data class FingerprintCheckRequest(
    val hashes: List<String>,
)

@Serializable
data class FingerprintCheckResponse(
    val existing: List<String> = emptyList(),
    val missing: List<String> = emptyList(),
)

/**
 * Single asset entry for Day-1 baseline registration.
 * [companionOriginalSha256] must be omitted (null) for non-`live_photo_pair` media types.
 */
@Serializable
data class BaselineItem(
    @SerialName("original_sha256")
    val originalSha256: String,
    @SerialName("companion_original_sha256")
    val companionOriginalSha256: String? = null,
    @SerialName("media_type")
    val mediaType: MediaType,
    @SerialName("taken_at")
    val takenAt: String,
    val filename: String,
)

@Serializable
data class BaselineRequest(
    val items: List<BaselineItem>,
)

@Serializable
data class BaselineResponse(
    val recorded: Int,
    @SerialName("already_existed")
    val alreadyExisted: Int,
)

@Serializable
data class UploadStatusResponse(
    @SerialName("upload_id")
    val uploadId: String,
    @SerialName("primary_received_bytes")
    val primaryReceivedBytes: Long,
    @SerialName("companion_received_bytes")
    val companionReceivedBytes: Long,
)

@Serializable
data class ChunkUploadResponse(
    @SerialName("upload_id")
    val uploadId: String,
    val part: UploadPart,
    @SerialName("received_bytes")
    val receivedBytes: Long,
)

@Serializable
data class GpsCoordinates(
    val latitude: Double,
    val longitude: Double,
    val altitude: Double? = null,
)

/**
 * Commit payload for a staged upload.
 * [originalSha256] always identifies the unstripped source file in the anti-resurrection ledger.
 * When [strippedStatic] is true, [payloadSha256] holds the hash of the stripped static image bytes
 * and legitimately differs from [originalSha256].
 * Companion fields must all be present for [MediaType.LIVE_PHOTO_PAIR] and omitted (null) otherwise.
 */
@Serializable
data class CommitRequest(
    @SerialName("media_type")
    val mediaType: MediaType,
    val filename: String,
    @SerialName("original_sha256")
    val originalSha256: String,
    @SerialName("payload_sha256")
    val payloadSha256: String,
    @SerialName("companion_filename")
    val companionFilename: String? = null,
    @SerialName("companion_original_sha256")
    val companionOriginalSha256: String? = null,
    @SerialName("companion_payload_sha256")
    val companionPayloadSha256: String? = null,
    @SerialName("taken_at")
    val takenAt: String,
    val gps: GpsCoordinates? = null,
    @SerialName("device_name")
    val deviceName: String,
    @SerialName("stripped_static")
    val strippedStatic: Boolean = false,
)

@Serializable
data class CommitResponse(
    val status: CommitStatus,
    @SerialName("original_sha256")
    val originalSha256: String,
    val destination: DestinationKind? = null,
    @SerialName("degraded_static")
    val degradedStatic: Boolean? = null,
)

object ProtocolValidator {
    private val RFC3339_REGEX = Regex(
        """^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?(Z|[+-]\d{2}:\d{2})$""",
    )
    private val STRICT_RFC3339_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern(
        "uuuu-MM-dd'T'HH:mm:ss[.[SSSSSSSSS][SSSSSSSS][SSSSSSS][SSSSSS][SSSSS][SSSS][SSS][SS][S]]XXX",
    ).withResolverStyle(ResolverStyle.STRICT)

    fun validateSha256Hex(hash: String) {
        if (hash.length != ProtocolConstants.SHA256_HEX_LENGTH) {
            throw IllegalArgumentException(
                "sha256 hex must be ${ProtocolConstants.SHA256_HEX_LENGTH} characters, got ${hash.length}",
            )
        }
        for (i in hash.indices) {
            val c = hash[i]
            val valid = (c in '0'..'9') || (c in 'a'..'f')
            if (!valid) {
                throw IllegalArgumentException("sha256 hex contains invalid character at index $i")
            }
        }
    }

    fun validateTakenAt(raw: String): OffsetDateTime {
        if (raw.isEmpty()) {
            throw IllegalArgumentException("taken_at must not be empty")
        }
        if (!RFC3339_REGEX.matches(raw)) {
            throw IllegalArgumentException("taken_at must be RFC 3339 with explicit timezone offset or Z")
        }
        return try {
            OffsetDateTime.parse(raw, STRICT_RFC3339_FORMATTER)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid taken_at RFC 3339 timestamp: ${e.message}", e)
        }
    }

    fun validateFilename(name: String) {
        if (name.isEmpty()) {
            throw IllegalArgumentException("filename must not be empty")
        }
        if (name.isBlank()) {
            throw IllegalArgumentException("filename must not be whitespace only")
        }
        if (name == "." || name == "..") {
            throw IllegalArgumentException("filename \"$name\" is not allowed")
        }
        for (ch in name) {
            if (ch == '/' || ch == '\\') {
                throw IllegalArgumentException("filename must not contain path separator '$ch'")
            }
            if (Character.isISOControl(ch)) {
                throw IllegalArgumentException("filename must not contain control characters")
            }
        }
    }

    fun validateUploadId(id: String) {
        if (id.isEmpty() || id.length > ProtocolConstants.MAX_UPLOAD_ID_LENGTH) {
            throw IllegalArgumentException(
                "upload_id length must be between 1 and ${ProtocolConstants.MAX_UPLOAD_ID_LENGTH}, got ${id.length}",
            )
        }
        for (i in id.indices) {
            val c = id[i]
            val valid = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '_' || c == '-'
            if (!valid) {
                throw IllegalArgumentException("upload_id contains invalid character at index $i")
            }
        }
    }

    fun validateGps(gps: GpsCoordinates) {
        if (!gps.latitude.isFinite() || gps.latitude < -90.0 || gps.latitude > 90.0) {
            throw IllegalArgumentException("gps latitude must be finite and within [-90, 90]")
        }
        if (!gps.longitude.isFinite() || gps.longitude < -180.0 || gps.longitude > 180.0) {
            throw IllegalArgumentException("gps longitude must be finite and within [-180, 180]")
        }
        val alt = gps.altitude
        if (alt != null && !alt.isFinite()) {
            throw IllegalArgumentException("gps altitude must be finite")
        }
    }

    fun validatePairingPayload(payload: PairingPayload) {
        if (payload.v != ProtocolConstants.PAIRING_PAYLOAD_VERSION) {
            throw IllegalArgumentException(
                "pairing payload version must be ${ProtocolConstants.PAIRING_PAYLOAD_VERSION}, got ${payload.v}",
            )
        }
        validateNonEmptyField("name", payload.name)
        PrivateNetworkGuard.validateAllowedPlaintextHost(payload.lanHost)
        if (payload.tailscaleHost.isNotEmpty()) {
            PrivateNetworkGuard.validateAllowedPlaintextHost(payload.tailscaleHost)
        }
        if (payload.port !in ProtocolConstants.MIN_PORT..ProtocolConstants.MAX_PORT) {
            throw IllegalArgumentException(
                "port must be between ${ProtocolConstants.MIN_PORT} and ${ProtocolConstants.MAX_PORT}, got ${payload.port}",
            )
        }
        validateTokenField("pairing_token", payload.pairingToken)
    }

    fun parsePairingPayload(rawJson: String): PairingPayload {
        val payload = try {
            ProtocolJson.decodeFromString(PairingPayload.serializer(), rawJson)
        } catch (e: Exception) {
            throw IllegalArgumentException("Failed to decode pairing payload: ${e.message}", e)
        }
        validatePairingPayload(payload)
        return payload
    }

    fun validatePairRequest(request: PairRequest) {
        validateTokenField("pairing_token", request.pairingToken)
        validateTokenField("device_id", request.deviceId)
        validateNonEmptyField("device_name", request.deviceName)
    }

    fun validateFingerprintCheckRequest(request: FingerprintCheckRequest) {
        if (request.hashes.isEmpty() || request.hashes.size > ProtocolConstants.MAX_FINGERPRINT_BATCH_SIZE) {
            throw IllegalArgumentException(
                "hashes count must be between 1 and ${ProtocolConstants.MAX_FINGERPRINT_BATCH_SIZE}, got ${request.hashes.size}",
            )
        }
        request.hashes.forEachIndexed { index, hash ->
            try {
                validateSha256Hex(hash)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("hashes[$index]: ${e.message}", e)
            }
        }
    }

    fun validateBaselineItem(item: BaselineItem) {
        try {
            validateSha256Hex(item.originalSha256)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("original_sha256: ${e.message}", e)
        }
        validateTakenAt(item.takenAt)
        validateFilename(item.filename)
        val companion = item.companionOriginalSha256
        if (item.mediaType == MediaType.LIVE_PHOTO_PAIR) {
            if (companion != null) {
                try {
                    validateSha256Hex(companion)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("companion_original_sha256: ${e.message}", e)
                }
            }
        } else if (companion != null) {
            throw IllegalArgumentException(
                "companion_original_sha256 is not allowed for media_type '${item.mediaType.wireValue}'",
            )
        }
    }

    fun validateBaselineRequest(request: BaselineRequest) {
        if (request.items.isEmpty() || request.items.size > ProtocolConstants.MAX_FINGERPRINT_BATCH_SIZE) {
            throw IllegalArgumentException(
                "items count must be between 1 and ${ProtocolConstants.MAX_FINGERPRINT_BATCH_SIZE}, got ${request.items.size}",
            )
        }
        request.items.forEachIndexed { index, item ->
            try {
                validateBaselineItem(item)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("items[$index]: ${e.message}", e)
            }
        }
    }

    fun validateCommitRequest(request: CommitRequest) {
        validateFilename(request.filename)
        try {
            validateSha256Hex(request.originalSha256)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("original_sha256: ${e.message}", e)
        }
        try {
            validateSha256Hex(request.payloadSha256)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("payload_sha256: ${e.message}", e)
        }
        validateTakenAt(request.takenAt)
        request.gps?.let(::validateGps)
        validateNonEmptyField("device_name", request.deviceName)

        if (request.mediaType == MediaType.LIVE_PHOTO_PAIR) {
            val compName = request.companionFilename
                ?: throw IllegalArgumentException("companion_filename is required for live_photo_pair")
            try {
                validateFilename(compName)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("companion_filename: ${e.message}", e)
            }
            val compOrig = request.companionOriginalSha256
                ?: throw IllegalArgumentException("companion_original_sha256 is required for live_photo_pair")
            try {
                validateSha256Hex(compOrig)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("companion_original_sha256: ${e.message}", e)
            }
            val compPayload = request.companionPayloadSha256
                ?: throw IllegalArgumentException("companion_payload_sha256 is required for live_photo_pair")
            try {
                validateSha256Hex(compPayload)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("companion_payload_sha256: ${e.message}", e)
            }
            return
        }

        if (request.companionFilename != null ||
            request.companionOriginalSha256 != null ||
            request.companionPayloadSha256 != null
        ) {
            throw IllegalArgumentException(
                "companion fields are not allowed for media_type '${request.mediaType.wireValue}'",
            )
        }
    }

    private fun validateNonEmptyField(field: String, value: String) {
        if (value.isBlank()) {
            throw IllegalArgumentException("$field must not be empty")
        }
        for (ch in value) {
            if (Character.isISOControl(ch)) {
                throw IllegalArgumentException("$field must not contain control characters")
            }
        }
    }

    private fun validateTokenField(field: String, value: String) {
        if (value.isEmpty()) {
            throw IllegalArgumentException("$field must not be empty")
        }
        for (ch in value) {
            if (ch.isWhitespace() || Character.isISOControl(ch)) {
                throw IllegalArgumentException("$field must not contain whitespace or control characters")
            }
        }
    }
}
