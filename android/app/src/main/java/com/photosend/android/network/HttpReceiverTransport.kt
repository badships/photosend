package com.photosend.android.network

import com.photosend.android.protocol.BaselineRequest
import com.photosend.android.protocol.BaselineResponse
import com.photosend.android.protocol.ChunkUploadResponse
import com.photosend.android.protocol.CommitRequest
import com.photosend.android.protocol.CommitResponse
import com.photosend.android.protocol.ErrorCode
import com.photosend.android.protocol.ErrorResponse
import com.photosend.android.protocol.FingerprintCheckRequest
import com.photosend.android.protocol.FingerprintCheckResponse
import com.photosend.android.protocol.HealthResponse
import com.photosend.android.protocol.PairRequest
import com.photosend.android.protocol.PairResponse
import com.photosend.android.protocol.ProtocolConstants
import com.photosend.android.protocol.ProtocolJson
import com.photosend.android.protocol.ProtocolValidator
import com.photosend.android.protocol.ReceiverTransport
import com.photosend.android.protocol.TransportException
import com.photosend.android.protocol.UploadPart
import com.photosend.android.protocol.UploadStatusResponse
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.KSerializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Concrete HTTP/1.1 [ReceiverTransport] implementation backed by OkHttp.
 *
 * Security invariants:
 * - Redirects (`followRedirects`, `followSslRedirects`) are unconditionally disabled.
 * - Every request is validated by [PrivateNetworkGuard.validateUrl] before building the call
 *   and re-checked by [PrivateNetworkGuard.interceptor] before any socket is opened.
 * - `Authorization` headers and `pairing_token` / `device_token` values are never logged.
 */
class HttpReceiverTransport(
    baseClient: OkHttpClient? = null,
) : ReceiverTransport {

    private val client: OkHttpClient = (baseClient?.newBuilder() ?: OkHttpClient.Builder()
        .connectTimeout(DEFAULT_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(DEFAULT_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(DEFAULT_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS))
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(PrivateNetworkGuard.interceptor())
        .build()

    override suspend fun health(
        baseUrl: String,
        timeoutMs: Long,
    ): HealthResponse {
        require(timeoutMs > 0L) { "timeoutMs must be positive" }
        val url = buildValidatedUrl(baseUrl, "/health")
        val request = Request.Builder()
            .url(url)
            .get()
            .build()
        val probeClient = client.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        return executeJson(probeClient, request, HealthResponse.serializer())
    }

    override suspend fun pair(
        baseUrl: String,
        request: PairRequest,
    ): PairResponse {
        ProtocolValidator.validatePairRequest(request)
        val url = buildValidatedUrl(baseUrl, "/pair")
        val body = ProtocolJson.encodeToString(PairRequest.serializer(), request)
            .toRequestBody(JSON_MEDIA_TYPE)
        val httpRequest = Request.Builder()
            .url(url)
            .post(body)
            .build()
        return executeJson(client, httpRequest, PairResponse.serializer())
    }

    override suspend fun checkFingerprints(
        baseUrl: String,
        token: String,
        request: FingerprintCheckRequest,
    ): FingerprintCheckResponse {
        requireValidBearerToken(token)
        ProtocolValidator.validateFingerprintCheckRequest(request)
        val url = buildValidatedUrl(baseUrl, "/fingerprints/check")
        val body = ProtocolJson.encodeToString(FingerprintCheckRequest.serializer(), request)
            .toRequestBody(JSON_MEDIA_TYPE)
        val httpRequest = Request.Builder()
            .url(url)
            .header(HEADER_AUTHORIZATION, "Bearer $token")
            .post(body)
            .build()
        return executeJson(client, httpRequest, FingerprintCheckResponse.serializer())
    }

    override suspend fun registerBaseline(
        baseUrl: String,
        token: String,
        request: BaselineRequest,
    ): BaselineResponse {
        requireValidBearerToken(token)
        ProtocolValidator.validateBaselineRequest(request)
        val url = buildValidatedUrl(baseUrl, "/fingerprints/baseline")
        val body = ProtocolJson.encodeToString(BaselineRequest.serializer(), request)
            .toRequestBody(JSON_MEDIA_TYPE)
        val httpRequest = Request.Builder()
            .url(url)
            .header(HEADER_AUTHORIZATION, "Bearer $token")
            .post(body)
            .build()
        return executeJson(client, httpRequest, BaselineResponse.serializer())
    }

    override suspend fun getUploadStatus(
        baseUrl: String,
        token: String,
        uploadId: String,
    ): UploadStatusResponse {
        requireValidBearerToken(token)
        ProtocolValidator.validateUploadId(uploadId)
        val url = buildValidatedUrl(baseUrl, "/uploads/$uploadId")
        val httpRequest = Request.Builder()
            .url(url)
            .header(HEADER_AUTHORIZATION, "Bearer $token")
            .get()
            .build()
        return executeJson(client, httpRequest, UploadStatusResponse.serializer())
    }

    override suspend fun uploadChunk(
        baseUrl: String,
        token: String,
        uploadId: String,
        part: UploadPart,
        offset: Long,
        bytes: ByteArray,
        length: Int,
    ): ChunkUploadResponse {
        requireValidBearerToken(token)
        ProtocolValidator.validateUploadId(uploadId)
        require(offset >= 0L) { "offset must be non-negative, got $offset" }
        require(length in 0..bytes.size) { "length must be in 0..${bytes.size}, got $length" }

        val baseValidated = buildValidatedUrl(baseUrl, "/uploads/$uploadId/chunks")
        val url = baseValidated.newBuilder()
            .addQueryParameter("part", part.wireValue)
            .addQueryParameter("offset", offset.toString())
            .build()
        PrivateNetworkGuard.validateHttpUrl(url)

        val body = bytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE, offset = 0, byteCount = length)
        val httpRequest = Request.Builder()
            .url(url)
            .header(HEADER_AUTHORIZATION, "Bearer $token")
            .put(body)
            .build()
        return executeJson(client, httpRequest, ChunkUploadResponse.serializer())
    }

    override suspend fun commitUpload(
        baseUrl: String,
        token: String,
        uploadId: String,
        request: CommitRequest,
    ): CommitResponse {
        requireValidBearerToken(token)
        ProtocolValidator.validateUploadId(uploadId)
        ProtocolValidator.validateCommitRequest(request)
        val url = buildValidatedUrl(baseUrl, "/uploads/$uploadId/commit")
        val body = ProtocolJson.encodeToString(CommitRequest.serializer(), request)
            .toRequestBody(JSON_MEDIA_TYPE)
        val httpRequest = Request.Builder()
            .url(url)
            .header(HEADER_AUTHORIZATION, "Bearer $token")
            .post(body)
            .build()
        return executeJson(client, httpRequest, CommitResponse.serializer())
    }

    private fun buildValidatedUrl(baseUrl: String, endpointPath: String): HttpUrl {
        val trimmed = baseUrl.trimEnd('/')
        return PrivateNetworkGuard.validateUrl("$trimmed${ProtocolConstants.API_PREFIX}$endpointPath")
    }

    private fun requireValidBearerToken(token: String) {
        if (token.isEmpty()) {
            throw IllegalArgumentException("device token must not be empty")
        }
        for (ch in token) {
            if (ch.isWhitespace() || Character.isISOControl(ch)) {
                throw IllegalArgumentException("device token must not contain whitespace or control characters")
            }
        }
    }

    private suspend fun <T> executeJson(
        targetClient: OkHttpClient,
        request: Request,
        serializer: KSerializer<T>,
    ): T {
        val call = targetClient.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { resp ->
                            val rawBody = try {
                                resp.body?.string().orEmpty()
                            } catch (e: IOException) {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(e)
                                }
                                return
                            }

                            if (!resp.isSuccessful) {
                                val error = parseErrorResponse(resp.code, rawBody)
                                if (continuation.isActive) {
                                    continuation.resumeWithException(error)
                                }
                                return
                            }

                            try {
                                val parsed = ProtocolJson.decodeFromString(serializer, rawBody)
                                if (continuation.isActive) {
                                    continuation.resume(parsed)
                                }
                            } catch (e: Exception) {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(
                                        TransportException(
                                            httpStatus = resp.code,
                                            errorCode = ErrorCode.INTERNAL_ERROR,
                                            message = "Failed to decode receiver response",
                                            cause = e,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                },
            )
        }
    }

    private fun parseErrorResponse(httpStatus: Int, rawBody: String): TransportException {
        val decoded = try {
            if (rawBody.isNotBlank()) {
                ProtocolJson.decodeFromString(ErrorResponse.serializer(), rawBody)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
        return if (decoded != null) {
            TransportException(
                httpStatus = httpStatus,
                errorCode = decoded.error.code,
                message = decoded.error.message,
                receivedBytes = decoded.error.receivedBytes,
            )
        } else {
            TransportException(
                httpStatus = httpStatus,
                errorCode = null,
                message = "HTTP $httpStatus",
            )
        }
    }

    companion object {
        private const val HEADER_AUTHORIZATION = "Authorization"
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
        private const val DEFAULT_READ_TIMEOUT_MS = 60_000L
        private const val DEFAULT_WRITE_TIMEOUT_MS = 60_000L

        private val JSON_MEDIA_TYPE = ProtocolConstants.CONTENT_TYPE_JSON.toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = ProtocolConstants.CONTENT_TYPE_OCTET_STREAM.toMediaType()
    }
}
