package com.photosend.android.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class UpdateNetworkException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

data class UpdateDownloadResult(
    val sha256Hex: String,
    val bytesWritten: Long,
)

interface UpdateTransport {
    suspend fun fetchLatestReleaseJson(): String
    suspend fun fetchChecksumText(url: String): String
    suspend fun downloadToFile(
        url: String,
        destination: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): UpdateDownloadResult
}

/**
 * Isolated OkHttp transport for `direct` release checks and APK downloads.
 * Disables automatic redirects and manually validates every redirect hop against the allowlist.
 */
class OkHttpUpdateTransport internal constructor(
    baseClient: OkHttpClient,
    private val userAgent: String,
    private val apiUrl: String = UpdateNetworkGuard.LATEST_RELEASE_API_URL,
    private val apiUrlValidator: (String) -> HttpUrl = UpdateNetworkGuard::validateApiUrl,
    private val downloadUrlValidator: (String) -> HttpUrl = UpdateNetworkGuard::validateDownloadUrl,
    private val apiRedirectResolver: (HttpUrl, String) -> HttpUrl = { current, loc ->
        UpdateNetworkGuard.resolveRedirectUrl(current, loc, UpdateNetworkGuard::validateApiUrl)
    },
    private val redirectResolver: (HttpUrl, String) -> HttpUrl = { current, loc ->
        UpdateNetworkGuard.resolveRedirectUrl(current, loc, UpdateNetworkGuard::validateDownloadUrl)
    },
    private val maxRedirects: Int = UpdateNetworkGuard.MAX_REDIRECTS,
    private val maxApiBytes: Long = UpdateNetworkGuard.MAX_API_BYTES,
    private val maxChecksumBytes: Long = UpdateNetworkGuard.MAX_CHECKSUM_BYTES,
    private val maxApkBytes: Long = UpdateNetworkGuard.MAX_APK_BYTES,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : UpdateTransport {

    constructor(appVersion: String) : this(
        baseClient = defaultSecureClient(),
        userAgent = "PhotoSend-Android/$appVersion",
    )

    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    override suspend fun fetchLatestReleaseJson(): String = withContext(ioDispatcher) {
        val startUrl = apiUrlValidator(apiUrl)
        executeWithRedirects(
            initialUrl = startUrl,
            headers = mapOf(
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to GITHUB_API_VERSION,
                "User-Agent" to userAgent,
            ),
            hopResolver = apiRedirectResolver,
        ) { response ->
            if (!response.isSuccessful) {
                throw UpdateNetworkException("更新服务器返回异常状态 (${response.code})")
            }
            readBodyTextCapped(response, maxApiBytes, "更新信息")
        }
    }

    override suspend fun fetchChecksumText(url: String): String = withContext(ioDispatcher) {
        val startUrl = downloadUrlValidator(url)
        executeWithRedirects(
            initialUrl = startUrl,
            headers = mapOf("User-Agent" to userAgent),
        ) { response ->
            if (!response.isSuccessful) {
                throw UpdateNetworkException("校验文件下载失败 (${response.code})")
            }
            readBodyTextCapped(response, maxChecksumBytes, "校验文件")
        }
    }

    override suspend fun downloadToFile(
        url: String,
        destination: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): UpdateDownloadResult = withContext(ioDispatcher) {
        val startUrl = downloadUrlValidator(url)
        try {
            executeWithRedirects(
                initialUrl = startUrl,
                headers = mapOf("User-Agent" to userAgent),
            ) { response ->
                if (!response.isSuccessful) {
                    throw UpdateNetworkException("安装包下载失败 (${response.code})")
                }
                streamBodyToFile(response, destination, maxApkBytes, onProgress)
            }
        } catch (t: Throwable) {
            destination.delete()
            if (t is CancellationException) throw t
            throw t
        }
    }

    private suspend fun <T> executeWithRedirects(
        initialUrl: HttpUrl,
        headers: Map<String, String>,
        hopResolver: (HttpUrl, String) -> HttpUrl = redirectResolver,
        handler: suspend (Response) -> T,
    ): T {
        var currentUrl = initialUrl
        var redirectsFollowed = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val reqBuilder = Request.Builder().url(currentUrl).get()
            for ((k, v) in headers) {
                reqBuilder.header(k, v)
            }
            val call = client.newCall(reqBuilder.build())
            val response = call.execute()
            response.use { resp ->
                if (resp.code in REDIRECT_CODES) {
                    if (redirectsFollowed >= maxRedirects) {
                        throw UpdateNetworkException("更新请求重定向次数过多")
                    }
                    val location = resp.header("Location")
                        ?: throw UpdateNetworkException("重定向缺少目标地址")
                    currentUrl = hopResolver(currentUrl, location)
                    redirectsFollowed++
                } else {
                    return handler(resp)
                }
            }
        }
    }

    private suspend fun readBodyTextCapped(
        response: Response,
        maxBytes: Long,
        label: String,
    ): String {
        val body = response.body ?: throw UpdateNetworkException("${label}响应为空")
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw UpdateNetworkException("${label}超出大小限制")
        }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE_BYTES)
        var total = 0L
        body.byteStream().use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw UpdateNetworkException("${label}超出大小限制")
                }
                output.write(buffer, 0, read)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private suspend fun streamBodyToFile(
        response: Response,
        destination: File,
        maxBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): UpdateDownloadResult {
        val body = response.body ?: throw UpdateNetworkException("安装包响应为空")
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw UpdateNetworkException("安装包超出大小限制")
        }
        destination.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE_BYTES)
        var totalRead = 0L
        var lastReportedBytes = -1L

        body.byteStream().use { input ->
            FileOutputStream(destination).use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    totalRead += read
                    if (totalRead > maxBytes) {
                        throw UpdateNetworkException("安装包超出大小限制")
                    }
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    if (totalRead - lastReportedBytes >= PROGRESS_STEP_BYTES || (contentLength > 0 && totalRead == contentLength)) {
                        onProgress(totalRead, contentLength.coerceAtLeast(0L))
                        lastReportedBytes = totalRead
                    }
                }
                output.flush()
            }
        }

        if (totalRead == 0L) {
            throw UpdateNetworkException("安装包内容为空")
        }
        if (lastReportedBytes != totalRead) {
            onProgress(totalRead, contentLength.coerceAtLeast(totalRead))
        }
        return UpdateDownloadResult(
            sha256Hex = digest.digest().toLowerHex(),
            bytesWritten = totalRead,
        )
    }

    private fun ByteArray.toLowerHex(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    companion object {
        private const val GITHUB_API_VERSION = "2022-11-28"
        private const val BUFFER_SIZE_BYTES = 64 * 1024
        private const val PROGRESS_STEP_BYTES = 64L * 1024L
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private fun defaultSecureClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }
}
