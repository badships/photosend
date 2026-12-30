package com.photosend.android.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.system.measureNanoTime

class QrCodeDecoderTest {

    private val payloadJson = """{"v":1,"name":"My Computer","lan_host":"192.168.1.20","tailscale_host":"100.64.0.10","port":47831,"pairing_token":"test-token"}"""

    @Test
    fun decodesPackedYuvFrameWithRowStrideEqualWidth() {
        val width = 1280
        val height = 720
        val luma = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = 320,
            qrLeft = (width - 320) / 2,
            qrTop = (height - 320) / 2,
        )
        val buffer = toDirectBuffer(luma)
        val decoder = QrCodeDecoder()

        val decoded = decoder.decode(buffer, width, height, rowStride = width, pixelStride = 1)

        assertEquals(payloadJson, decoded)
    }

    @Test
    fun decodesPaddedYuvFrameWithRowStrideGreaterThanWidth() {
        val width = 1280
        val height = 720
        val rowStride = width + 96
        val luma = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = 320,
            qrLeft = (width - 320) / 2,
            qrTop = (height - 320) / 2,
        )
        val padded = packWithStride(
            luma = luma,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = 1,
            omitLastRowTrailingPadding = false,
        )
        val decoder = QrCodeDecoder()

        val decodedDirect = decoder.decode(toDirectBuffer(padded), width, height, rowStride, pixelStride = 1)
        val decodedHeap = decoder.decode(ByteBuffer.wrap(padded), width, height, rowStride, pixelStride = 1)

        assertEquals(payloadJson, decodedDirect)
        assertEquals(payloadJson, decodedHeap)
    }

    @Test
    fun decodesPaddedYuvFrameWithoutTrailingPaddingOnLastRow() {
        val width = 1280
        val height = 720
        val rowStride = width + 128
        val luma = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = 320,
            qrLeft = (width - 320) / 2,
            qrTop = (height - 320) / 2,
        )
        val paddedNoTail = packWithStride(
            luma = luma,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = 1,
            omitLastRowTrailingPadding = true,
        )
        // Confirm the last row genuinely omits trailing padding bytes.
        assertEquals(rowStride * (height - 1) + width, paddedNoTail.size)

        val decoder = QrCodeDecoder()

        val decodedDirect = decoder.decode(toDirectBuffer(paddedNoTail), width, height, rowStride, pixelStride = 1)
        val decodedHeap = decoder.decode(ByteBuffer.wrap(paddedNoTail), width, height, rowStride, pixelStride = 1)

        assertEquals(payloadJson, decodedDirect)
        assertEquals(payloadJson, decodedHeap)
    }

    @Test
    fun decodesTruncatedLastRowWithoutBufferUnderflowException() {
        val width = 640
        val height = 480
        val rowStride = width + 64
        val luma = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = 260,
            qrLeft = (width - 260) / 2,
            qrTop = (height - 260) / 2,
        )
        val full = packWithStride(luma, width, height, rowStride, pixelStride = 1, omitLastRowTrailingPadding = true)
        val truncated = full.copyOf(full.size - 12)

        val decoder = QrCodeDecoder()
        val decoded = decoder.decode(toDirectBuffer(truncated), width, height, rowStride, pixelStride = 1)

        assertEquals(payloadJson, decoded)
    }

    @Test
    fun decodesInterleavedPlaneWithPixelStrideTwoWithoutTrailingPadding() {
        val width = 1280
        val height = 720
        val pixelStride = 2
        val rowStride = width * pixelStride + 32
        val luma = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = 320,
            qrLeft = (width - 320) / 2,
            qrTop = (height - 320) / 2,
        )
        val interleavedNoTail = packWithStride(
            luma = luma,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            omitLastRowTrailingPadding = true,
        )
        assertEquals(rowStride * (height - 1) + ((width - 1) * pixelStride + 1), interleavedNoTail.size)

        val decoder = QrCodeDecoder()
        val decoded = decoder.decode(toDirectBuffer(interleavedNoTail), width, height, rowStride, pixelStride)

        assertEquals(payloadJson, decoded)
    }

    @Test
    fun decodesQrCodeInCenterRoiOnFirstAttempt() {
        val width = 1280
        val height = 720
        val qrSize = 300
        val luma = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = qrSize,
            qrLeft = (width - qrSize) / 2,
            qrTop = (height - qrSize) / 2,
        )
        val decoder = QrCodeDecoder()

        val decoded = decoder.decode(luma, width, height, rowStride = width, pixelStride = 1)

        assertEquals(payloadJson, decoded)
    }

    @Test
    fun decodesOffsetQrCodeOutsideCenterRoi() {
        val width = 1280
        val height = 720
        val qrSize = 260
        // Short side 720 * 0.68 = 489 => center ROI spans x in [395, 884], y in [115, 604].
        // Place the QR code completely outside the center ROI on the left edge.
        val luma = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = qrSize,
            qrLeft = 24,
            qrTop = 40,
        )
        val decoder = QrCodeDecoder()

        val decoded = decodeWithinCycle(decoder, luma, width, height, rowStride = width, pixelStride = 1)

        assertEquals(payloadJson, decoded)
    }

    @Test
    fun decodesInvertedQrCodeCenteredAndOffset() {
        val width = 1280
        val height = 720
        val qrSize = 300

        val centeredInverted = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = qrSize,
            qrLeft = (width - qrSize) / 2,
            qrTop = (height - qrSize) / 2,
            inverted = true,
        )
        val centeredDecoder = QrCodeDecoder()
        val centeredResult = decodeWithinCycle(
            centeredDecoder,
            centeredInverted,
            width,
            height,
            rowStride = width,
            pixelStride = 1,
        )
        assertEquals(payloadJson, centeredResult)

        val offsetInverted = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = qrSize,
            qrLeft = 24,
            qrTop = 24,
            inverted = true,
        )
        val offsetDecoder = QrCodeDecoder()
        val offsetResult = decodeWithinCycle(
            offsetDecoder,
            offsetInverted,
            width,
            height,
            rowStride = width,
            pixelStride = 1,
        )
        assertEquals(payloadJson, offsetResult)
    }

    @Test
    fun decodesFromByteArrayOverloadAndSupportsResizingAndResetCycle() {
        val decoder = QrCodeDecoder()

        val largeLuma = renderQrFrame(
            payload = payloadJson,
            frameWidth = 1280,
            frameHeight = 720,
            qrSize = 320,
            qrLeft = (1280 - 320) / 2,
            qrTop = (720 - 320) / 2,
        )
        assertEquals(payloadJson, decoder.decode(largeLuma, 1280, 720, rowStride = 1280, pixelStride = 1))

        val smallLuma = renderQrFrame(
            payload = payloadJson,
            frameWidth = 640,
            frameHeight = 480,
            qrSize = 240,
            qrLeft = (640 - 240) / 2,
            qrTop = (480 - 240) / 2,
        )
        assertEquals(payloadJson, decoder.decode(smallLuma, 640, 480, rowStride = 640, pixelStride = 1))

        val offsetLuma = renderQrFrame(
            payload = payloadJson,
            frameWidth = 1280,
            frameHeight = 720,
            qrSize = 260,
            qrLeft = 24,
            qrTop = 24,
        )
        decoder.resetCycle()
        assertEquals(payloadJson, decoder.decode(offsetLuma, 1280, 720, rowStride = 1280, pixelStride = 1))
    }

    @Test
    fun returnsNullForBlankFrameAndInvalidDimensions() {
        val decoder = QrCodeDecoder()
        val blank = ByteArray(640 * 480) { 200.toByte() }

        assertNull(decoder.decode(blank, 640, 480, rowStride = 640, pixelStride = 1))
        assertNull(decoder.decode(ByteArray(0), 640, 480, rowStride = 640, pixelStride = 1))
        assertNull(decoder.decode(blank, 0, 480, rowStride = 640, pixelStride = 1))
        assertNull(decoder.decode(blank, 640, 0, rowStride = 640, pixelStride = 1))
        assertNull(decoder.decode(blank, 640, 480, rowStride = 0, pixelStride = 1))
        assertNull(decoder.decode(blank, 640, 480, rowStride = 640, pixelStride = 0))
    }

    @Test
    fun singleFrameDecodeLatencyIsFarBelow300Ms() {
        val width = 1280
        val height = 720
        val rowStride = width + 64
        val centered = renderQrFrame(
            payload = payloadJson,
            frameWidth = width,
            frameHeight = height,
            qrSize = 320,
            qrLeft = (width - 320) / 2,
            qrTop = (height - 320) / 2,
        )
        val paddedCentered = packWithStride(centered, width, height, rowStride, pixelStride = 1, omitLastRowTrailingPadding = true)
        val blank = ByteArray(width * height) { 180.toByte() }
        val decoder = QrCodeDecoder()

        // Warm up JIT before measuring single-frame latency.
        repeat(3) {
            assertEquals(payloadJson, decoder.decode(paddedCentered, width, height, rowStride, pixelStride = 1))
        }

        val maxCenteredMs = (1..10).maxOf {
            var result: String? = null
            val nanos = measureNanoTime {
                result = decoder.decode(paddedCentered, width, height, rowStride, pixelStride = 1)
            }
            assertEquals(payloadJson, result)
            nanos / 1_000_000.0
        }

        val maxMissMs = (1..4).maxOf {
            val nanos = measureNanoTime {
                assertNull(decoder.decode(blank, width, height, rowStride = width, pixelStride = 1))
            }
            nanos / 1_000_000.0
        }

        assertTrue(
            "Expected centered single-frame decode < 100ms (well below 300ms), got ${maxCenteredMs}ms",
            maxCenteredMs < 100.0,
        )
        assertTrue(
            "Expected miss+fallback single-frame decode < 150ms (well below 300ms), got ${maxMissMs}ms",
            maxMissMs < 150.0,
        )
    }

    private fun decodeWithinCycle(
        decoder: QrCodeDecoder,
        luma: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        maxAttempts: Int = 4,
    ): String? {
        repeat(maxAttempts) {
            val decoded = decoder.decode(luma, width, height, rowStride, pixelStride)
            if (decoded != null) return decoded
        }
        return null
    }

    private fun renderQrFrame(
        payload: String,
        frameWidth: Int,
        frameHeight: Int,
        qrSize: Int,
        qrLeft: Int,
        qrTop: Int,
        inverted: Boolean = false,
    ): ByteArray {
        val bg: Byte = if (inverted) 12 else 245.toByte()
        val fg: Byte = if (inverted) 245.toByte() else 12
        val frame = ByteArray(frameWidth * frameHeight) { bg }

        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2,
        )
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, qrSize, qrSize, hints)
        assertNotNull(matrix)

        for (y in 0 until matrix.height) {
            val dstY = qrTop + y
            if (dstY !in 0 until frameHeight) continue
            val rowOffset = dstY * frameWidth
            for (x in 0 until matrix.width) {
                val dstX = qrLeft + x
                if (dstX !in 0 until frameWidth) continue
                frame[rowOffset + dstX] = if (matrix.get(x, y)) fg else bg
            }
        }
        return frame
    }

    private fun packWithStride(
        luma: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        omitLastRowTrailingPadding: Boolean,
    ): ByteArray {
        val lastRowUsefulBytes = if (pixelStride == 1) width else (width - 1) * pixelStride + 1
        val totalSize = if (omitLastRowTrailingPadding) {
            rowStride * (height - 1) + lastRowUsefulBytes
        } else {
            rowStride * height
        }
        val packed = ByteArray(totalSize) { 0x7A }
        for (y in 0 until height) {
            val dstRow = y * rowStride
            val srcRow = y * width
            for (x in 0 until width) {
                packed[dstRow + x * pixelStride] = luma[srcRow + x]
            }
        }
        return packed
    }

    private fun toDirectBuffer(bytes: ByteArray): ByteBuffer {
        return ByteBuffer.allocateDirect(bytes.size).apply {
            put(bytes)
            rewind()
        }
    }
}
