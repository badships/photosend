package com.photosend.android.protocol

/**
 * Decoupled HTTP/1.1 transport contract for PhotoSend Wire Protocol v0.1.
 * All requests made by concrete implementations must pass through PrivateNetworkGuard.
 */
interface ReceiverTransport {
    suspend fun health(
        baseUrl: String,
        timeoutMs: Long = 2_000L,
    ): HealthResponse

    suspend fun pair(
        baseUrl: String,
        request: PairRequest,
    ): PairResponse

    suspend fun checkFingerprints(
        baseUrl: String,
        token: String,
        request: FingerprintCheckRequest,
    ): FingerprintCheckResponse

    suspend fun registerBaseline(
        baseUrl: String,
        token: String,
        request: BaselineRequest,
    ): BaselineResponse

    suspend fun getUploadStatus(
        baseUrl: String,
        token: String,
        uploadId: String,
    ): UploadStatusResponse

    suspend fun uploadChunk(
        baseUrl: String,
        token: String,
        uploadId: String,
        part: UploadPart,
        offset: Long,
        bytes: ByteArray,
        length: Int = bytes.size,
    ): ChunkUploadResponse

    suspend fun commitUpload(
        baseUrl: String,
        token: String,
        uploadId: String,
        request: CommitRequest,
    ): CommitResponse
}

/**
 * Structured HTTP error raised by [ReceiverTransport] implementations on non-2xx responses.
 */
class TransportException(
    val httpStatus: Int,
    val errorCode: ErrorCode?,
    message: String,
    val receivedBytes: Long? = null,
    cause: Throwable? = null,
) : Exception(message, cause)
