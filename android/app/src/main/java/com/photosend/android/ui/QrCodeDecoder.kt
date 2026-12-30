package com.photosend.android.ui

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

/**
 * Lightweight, reusable QR decoder decoupled from CameraX ImageProxy.
 *
 * Uses [QRCodeReader] directly with reusable luma/row buffers, center-ROI-first
 * scanning (68% of the shorter dimension), and alternating fallback passes for
 * full-frame and inverted QR codes.
 *
 * Not thread-safe: invoke from a single analyzer executor thread.
 */
class QrCodeDecoder(
    private val reader: QRCodeReader = QRCodeReader(),
) {
    private val fastHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    private val invertedHardHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.CHARACTER_SET to "UTF-8",
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.ALSO_INVERTED to true,
    )

    private var lumaBuffer: ByteArray = ByteArray(0)
    private var rowBuffer: ByteArray = ByteArray(0)
    private var frameCounter: Int = 0

    fun decode(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): String? {
        if (!extractLuma(buffer, width, height, rowStride, pixelStride)) {
            return null
        }
        return decodeCurrentLuma(width, height)
    }

    fun decode(
        bytes: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): String? {
        if (bytes.isEmpty()) return null
        return decode(ByteBuffer.wrap(bytes), width, height, rowStride, pixelStride)
    }

    fun resetCycle() {
        frameCounter = 0
    }

    private fun decodeCurrentLuma(width: Int, height: Int): String? {
        val shortSide = minOf(width, height)
        val roiSize = (shortSide * ROI_RATIO).toInt().coerceIn(1, shortSide)
        val roiLeft = (width - roiSize) / 2
        val roiTop = (height - roiSize) / 2

        val roiSource = PlanarYUVLuminanceSource(
            lumaBuffer,
            width,
            height,
            roiLeft,
            roiTop,
            roiSize,
            roiSize,
            false,
        )
        decodeSource(roiSource, fastHints)?.let {
            frameCounter = 0
            return it
        }

        val fallbackPass = frameCounter and 3
        frameCounter = (frameCounter + 1) and 3

        val fallbackResult = when (fallbackPass) {
            0, 2 -> {
                val fullSource = PlanarYUVLuminanceSource(
                    lumaBuffer,
                    width,
                    height,
                    0,
                    0,
                    width,
                    height,
                    false,
                )
                decodeSource(fullSource, fastHints)
            }
            1 -> {
                // ZXing 3.5.3 QRCodeReader ignores ALSO_INVERTED directly, so invert luminance explicitly.
                decodeSource(roiSource.invert(), invertedHardHints)
            }
            else -> {
                val fullSource = PlanarYUVLuminanceSource(
                    lumaBuffer,
                    width,
                    height,
                    0,
                    0,
                    width,
                    height,
                    false,
                )
                decodeSource(fullSource.invert(), invertedHardHints)
            }
        }

        if (fallbackResult != null) {
            frameCounter = 0
        }
        return fallbackResult
    }

    private fun decodeSource(
        source: LuminanceSource,
        hints: Map<DecodeHintType, Any>,
    ): String? {
        return try {
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            reader.decode(bitmap, hints).text?.takeIf { it.isNotBlank() }
        } catch (_: NotFoundException) {
            null
        } catch (_: Exception) {
            null
        } finally {
            reader.reset()
        }
    }

    private fun extractLuma(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): Boolean {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) {
            return false
        }
        if (width > Int.MAX_VALUE / height) {
            return false
        }
        val pixelCount = width * height
        if (lumaBuffer.size < pixelCount) {
            lumaBuffer = ByteArray(pixelCount)
        }

        buffer.rewind()
        val available = buffer.remaining()
        if (available <= 0) {
            return false
        }

        if (pixelStride == 1 && rowStride == width) {
            val toRead = minOf(pixelCount, available)
            buffer.get(lumaBuffer, 0, toRead)
            if (toRead < pixelCount) {
                lumaBuffer.fill(0, toRead, pixelCount)
            }
            return true
        }

        if (pixelStride == 1) {
            if (!buffer.hasArray() && rowBuffer.size < rowStride) {
                rowBuffer = ByteArray(rowStride)
            }
            for (y in 0 until height) {
                val remaining = buffer.remaining()
                val outOffset = y * width
                if (remaining <= 0) {
                    lumaBuffer.fill(0, outOffset, pixelCount)
                    break
                }
                val bytesToRead = minOf(rowStride, remaining)
                val copyCount = minOf(width, bytesToRead)
                if (buffer.hasArray()) {
                    val srcPos = buffer.arrayOffset() + buffer.position()
                    System.arraycopy(buffer.array(), srcPos, lumaBuffer, outOffset, copyCount)
                    buffer.position(buffer.position() + bytesToRead)
                } else {
                    buffer.get(rowBuffer, 0, bytesToRead)
                    System.arraycopy(rowBuffer, 0, lumaBuffer, outOffset, copyCount)
                }
                if (copyCount < width) {
                    lumaBuffer.fill(0, outOffset + copyCount, outOffset + width)
                }
            }
            return true
        }

        if (rowBuffer.size < rowStride) {
            rowBuffer = ByteArray(rowStride)
        }
        for (y in 0 until height) {
            val remaining = buffer.remaining()
            val outOffset = y * width
            if (remaining <= 0) {
                lumaBuffer.fill(0, outOffset, pixelCount)
                break
            }
            val bytesToRead = minOf(rowStride, remaining)
            buffer.get(rowBuffer, 0, bytesToRead)
            for (x in 0 until width) {
                val srcIndex = x * pixelStride
                lumaBuffer[outOffset + x] = if (srcIndex < bytesToRead) rowBuffer[srcIndex] else 0
            }
        }
        return true
    }

    companion object {
        const val ROI_RATIO: Float = 0.68f
    }
}
