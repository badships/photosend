package com.photosend.android.sync

import java.io.InputStream
import java.security.MessageDigest

/**
 * Streaming SHA-256 helpers producing 64-character lowercase hex digests
 * aligned with PhotoSend Wire Protocol v0.1.
 */
object HashUtils {
    private const val BUFFER_SIZE_BYTES = 64 * 1024
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /**
     * Streams [input] in 64 KiB chunks to avoid loading large videos into memory.
     * Callers are responsible for closing [input].
     */
    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().toLowerHex()
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes)
        return digest.digest().toLowerHex()
    }

    fun sha256Hex(bytes: ByteArray, offset: Int, length: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes, offset, length)
        return digest.digest().toLowerHex()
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
}
