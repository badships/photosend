package com.photosend.android.media

import com.photosend.android.model.MediaFileRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class MotionPhotoParserTest {

    private val parser = MotionPhotoParser()

    @Test
    fun microVideo_preserveOriginal_returnsMatchingHashesAndVideoOffset() {
        val mp4 = buildFakeMp4Bytes(payloadSize = 64)
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                  GCamera:MicroVideo="1"
                  GCamera:MicroVideoVersion="1"
                  GCamera:MicroVideoOffset="${mp4.size}"
                  GCamera:MicroVideoPresentationTimestampUs="100000"/>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val jpeg = buildSyntheticJpeg(xmpXml = xmp)
        val full = jpeg + mp4
        val expectedHash = sha256Hex(full)

        val result = parser.inspectAndMaybeStrip(fileRefOf("MVIMG_001.jpg", full), stripVideo = false)

        assertTrue(result.isMotionPhoto)
        assertNull(result.strippedBytes)
        assertEquals(expectedHash, result.originalSha256)
        assertEquals(expectedHash, result.payloadSha256)
        assertEquals(jpeg.size.toLong(), result.videoOffset)
    }

    @Test
    fun microVideo_stripVideo_keepsExifIgnoresThumbnailEoiAndDropsMp4Tail() {
        val mp4 = buildFakeMp4Bytes(payloadSize = 96)
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                  GCamera:MicroVideo="1"
                  GCamera:MicroVideoVersion="1"
                  GCamera:MicroVideoOffset="${mp4.size}"/>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val exifPayload = buildExifPayloadWithFakeThumbnailEoi()
        val jpeg = buildSyntheticJpeg(exifPayload = exifPayload, xmpXml = xmp)
        val full = jpeg + mp4
        val origHash = sha256Hex(full)

        val result = parser.inspectAndMaybeStrip(fileRefOf("MVIMG_002.jpg", full), stripVideo = true)

        assertTrue(result.isMotionPhoto)
        val stripped = result.strippedBytes
        assertNotNull(stripped)
        stripped!!

        assertEquals(origHash, result.originalSha256)
        assertEquals(sha256Hex(stripped), result.payloadSha256)
        assertNotEquals(result.originalSha256, result.payloadSha256)
        assertEquals(jpeg.size.toLong(), result.videoOffset)
        assertTrue(stripped.size < full.size)

        // Must be a valid JPEG starting with FF D8 and ending with FF D9.
        assertStartsWithSoiAndEndsWithEoi(stripped)
        assertValidJpegStructure(stripped)

        // Must preserve EXIF APP1 (including the embedded thumbnail fake FF D9 bytes).
        assertTrue(containsSubarray(stripped, exifPayload))

        // Must not contain trailing MP4 ftyp signature.
        assertFalse(containsSubarray(stripped, "ftyp".toByteArray(StandardCharsets.US_ASCII)))

        // XMP Motion Photo flags must be neutralized so re-inspection treats it as a static photo.
        val recheck = parser.inspectAndMaybeStrip(fileRefOf("MVIMG_002_static.jpg", stripped), stripVideo = false)
        assertFalse(recheck.isMotionPhoto)
        assertEquals(result.payloadSha256, recheck.originalSha256)
    }

    @Test
    fun motionPhoto1_preserveAndStrip_hashesAndStructureValid() {
        val mp4 = buildFakeMp4Bytes(payloadSize = 128)
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                  xmlns:Container="http://ns.google.com/photos/1.0/container/"
                  xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
                  GCamera:MotionPhoto="1"
                  GCamera:MotionPhotoVersion="1"
                  GCamera:MotionPhotoPresentationTimestampUs="500000">
                  <Container:Directory>
                    <rdf:Seq>
                      <rdf:li rdf:parseType="Resource">
                        <Container:Item
                          Item:Mime="image/jpeg"
                          Item:Semantic="Primary"
                          Item:Length="0"
                          Item:Padding="0"/>
                      </rdf:li>
                      <rdf:li rdf:parseType="Resource">
                        <Container:Item
                          Item:Mime="video/mp4"
                          Item:Semantic="MotionPhoto"
                          Item:Length="${mp4.size}"/>
                      </rdf:li>
                    </rdf:Seq>
                  </Container:Directory>
                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val exifPayload = buildExifPayloadWithFakeThumbnailEoi()
        val jpeg = buildSyntheticJpeg(exifPayload = exifPayload, xmpXml = xmp)
        val full = jpeg + mp4
        val origHash = sha256Hex(full)

        val inspectOnly = parser.inspectAndMaybeStrip(fileRefOf("PXL_001.jpg", full), stripVideo = false)
        assertTrue(inspectOnly.isMotionPhoto)
        assertNull(inspectOnly.strippedBytes)
        assertEquals(origHash, inspectOnly.originalSha256)
        assertEquals(origHash, inspectOnly.payloadSha256)
        assertEquals(jpeg.size.toLong(), inspectOnly.videoOffset)

        val strippedResult = parser.inspectAndMaybeStrip(fileRefOf("PXL_001.jpg", full), stripVideo = true)
        assertTrue(strippedResult.isMotionPhoto)
        val stripped = strippedResult.strippedBytes
        assertNotNull(stripped)
        stripped!!

        assertEquals(origHash, strippedResult.originalSha256)
        assertEquals(sha256Hex(stripped), strippedResult.payloadSha256)
        assertNotEquals(strippedResult.originalSha256, strippedResult.payloadSha256)
        assertStartsWithSoiAndEndsWithEoi(stripped)
        assertValidJpegStructure(stripped)
        assertTrue(containsSubarray(stripped, exifPayload))
        assertFalse(containsSubarray(stripped, "ftyp".toByteArray(StandardCharsets.US_ASCII)))

        val strippedText = String(stripped, StandardCharsets.ISO_8859_1)
        assertFalse(strippedText.contains("""MotionPhoto="1""""))
        assertFalse(strippedText.contains("""Semantic="MotionPhoto""""))
    }

    @Test
    fun motionPhoto2_childElementSyntax_withPaddingBetweenEoiAndMp4_stripsToTrueEoi() {
        val padding = byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55)
        val mp4 = buildFakeMp4Bytes(payloadSize = 80)
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:Camera="http://ns.google.com/photos/1.0/camera/"
                  xmlns:Container="http://ns.google.com/photos/1.0/container/"
                  xmlns:Item="http://ns.google.com/photos/1.0/container/item/">
                  <Camera:MotionPhoto>1</Camera:MotionPhoto>
                  <Container:Directory>
                    <rdf:Seq>
                      <rdf:li rdf:parseType="Resource">
                        <Item:Semantic>Primary</Item:Semantic>
                        <Item:Mime>image/jpeg</Item:Mime>
                        <Item:Length>0</Item:Length>
                        <Item:Padding>${padding.size}</Item:Padding>
                      </rdf:li>
                      <rdf:li rdf:parseType="Resource">
                        <Item:Semantic>MotionPhoto</Item:Semantic>
                        <Item:Mime>video/mp4</Item:Mime>
                        <Item:Length>${mp4.size}</Item:Length>
                      </rdf:li>
                    </rdf:Seq>
                  </Container:Directory>
                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val exifPayload = buildExifPayloadWithFakeThumbnailEoi()
        val jpeg = buildSyntheticJpeg(exifPayload = exifPayload, xmpXml = xmp)
        val full = jpeg + padding + mp4

        val result = parser.inspectAndMaybeStrip(fileRefOf("IMG_MP2.jpg", full), stripVideo = true)

        assertTrue(result.isMotionPhoto)
        val stripped = result.strippedBytes!!
        assertEquals((jpeg.size + padding.size).toLong(), result.videoOffset)
        assertStartsWithSoiAndEndsWithEoi(stripped)
        assertValidJpegStructure(stripped)
        assertTrue(containsSubarray(stripped, exifPayload))
        assertFalse(containsSubarray(stripped, padding))
        assertFalse(containsSubarray(stripped, "ftyp".toByteArray(StandardCharsets.US_ASCII)))
        assertEquals(sha256Hex(full), result.originalSha256)
        assertEquals(sha256Hex(stripped), result.payloadSha256)
        assertNotEquals(result.originalSha256, result.payloadSha256)
    }

    @Test
    fun staticJpeg_returnsNotMotionPhotoWithMatchingHashes() {
        val jpeg = buildSyntheticJpeg(
            exifPayload = buildExifPayloadWithFakeThumbnailEoi(),
            xmpXml = null,
        )
        val expectedHash = sha256Hex(jpeg)

        val result = parser.inspectAndMaybeStrip(fileRefOf("IMG_STATIC.jpg", jpeg), stripVideo = true)

        assertFalse(result.isMotionPhoto)
        assertNull(result.strippedBytes)
        assertNull(result.videoOffset)
        assertEquals(expectedHash, result.originalSha256)
        assertEquals(expectedHash, result.payloadSha256)
    }

    @Test
    fun xmpClaimWithoutValidMp4Ftyp_returnsNotMotionPhoto() {
        val junkTail = ByteArray(48) { 0x42 }
        val xmp = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
                <rdf:Description rdf:about=""
                  xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                  GCamera:MicroVideo="1"
                  GCamera:MicroVideoOffset="${junkTail.size}"/>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent()
        val full = buildSyntheticJpeg(xmpXml = xmp) + junkTail
        val expectedHash = sha256Hex(full)

        val result = parser.inspectAndMaybeStrip(fileRefOf("BROKEN_MV.jpg", full), stripVideo = true)

        assertFalse(result.isMotionPhoto)
        assertNull(result.strippedBytes)
        assertEquals(expectedHash, result.originalSha256)
        assertEquals(expectedHash, result.payloadSha256)
    }

    @Test
    fun nonJpegBytes_returnsNotMotionPhotoWithOriginalHash() {
        val pngHeader = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D,
        )
        val result = parser.inspectAndMaybeStrip(fileRefOf("shot.png", pngHeader, "image/png"), stripVideo = true)

        assertFalse(result.isMotionPhoto)
        assertNull(result.strippedBytes)
        assertEquals(sha256Hex(pngHeader), result.originalSha256)
        assertEquals(result.originalSha256, result.payloadSha256)
    }

    private fun assertStartsWithSoiAndEndsWithEoi(jpeg: ByteArray) {
        assertTrue("JPEG must be at least 4 bytes", jpeg.size >= 4)
        assertEquals(0xFF, jpeg[0].toInt() and 0xFF)
        assertEquals(0xD8, jpeg[1].toInt() and 0xFF)
        assertEquals(0xFF, jpeg[jpeg.size - 2].toInt() and 0xFF)
        assertEquals(0xD9, jpeg[jpeg.size - 1].toInt() and 0xFF)
    }

    private fun assertValidJpegStructure(jpeg: ByteArray) {
        val eoiEnd = MotionPhotoParser.findMainImageEoiEnd(jpeg)
        assertNotNull("Expected valid JPEG EOI after SOS", eoiEnd)
        assertEquals("EOI must terminate at exact end of stripped JPEG", jpeg.size, eoiEnd)
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    companion object {
        internal fun buildExifPayloadWithFakeThumbnailEoi(): ByteArray {
            val out = ByteArrayOutputStream()
            out.write("Exif\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
            // Minimal TIFF little-endian header ("II", 0x002A, IFD0 offset 8).
            out.write(byteArrayOf(0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00))
            // Fake embedded thumbnail containing FF D8 ... FF D9 to ensure parser does not truncate here!
            out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x12, 0x34, 0x56, 0xFF.toByte(), 0xD9.toByte()))
            // Trailing EXIF marker bytes after fake EOI.
            out.write("GPS_TAIL_SENTINEL".toByteArray(StandardCharsets.US_ASCII))
            return out.toByteArray()
        }

        internal fun buildSyntheticJpeg(
            exifPayload: ByteArray = buildExifPayloadWithFakeThumbnailEoi(),
            xmpXml: String? = null,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            // SOI
            out.write(0xFF)
            out.write(0xD8)

            // APP1 EXIF
            writeSegment(out, 0xE1, exifPayload)

            // APP1 XMP (optional)
            if (xmpXml != null) {
                val xmpPayload = MotionPhotoParser.XMP_HEADER_BYTES +
                    xmpXml.toByteArray(StandardCharsets.UTF_8)
                writeSegment(out, 0xE1, xmpPayload)
            }

            // Minimal DQT segment
            writeSegment(out, 0xDB, ByteArray(16) { it.toByte() })

            // Minimal SOF0 segment
            writeSegment(out, 0xC0, byteArrayOf(0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00))

            // SOS segment header
            writeSegment(out, 0xDA, byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x3F, 0x00))

            // Entropy-coded scan data including byte-stuffed FF 00 and restart marker FF D0.
            out.write(
                byteArrayOf(
                    0x10, 0x20,
                    0xFF.toByte(), 0x00,
                    0x30, 0x40,
                    0xFF.toByte(), 0xD0.toByte(),
                    0x50, 0x60, 0x70, 0x80.toByte(),
                ),
            )

            // Real main-image EOI
            out.write(0xFF)
            out.write(0xD9)
            return out.toByteArray()
        }

        internal fun buildFakeMp4Bytes(payloadSize: Int): ByteArray {
            val ftypBox = byteArrayOf(
                0x00, 0x00, 0x00, 0x18, // box size = 24
                'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
                'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte(),
                0x00, 0x00, 0x00, 0x00, // minor version
                'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte(),
                'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            )
            val mdatBodySize = (payloadSize - ftypBox.size).coerceAtLeast(8)
            val mdatBox = ByteArray(mdatBodySize) { i -> (i and 0xFF).toByte() }
            mdatBox[0] = ((mdatBodySize ushr 24) and 0xFF).toByte()
            mdatBox[1] = ((mdatBodySize ushr 16) and 0xFF).toByte()
            mdatBox[2] = ((mdatBodySize ushr 8) and 0xFF).toByte()
            mdatBox[3] = (mdatBodySize and 0xFF).toByte()
            mdatBox[4] = 'm'.code.toByte()
            mdatBox[5] = 'd'.code.toByte()
            mdatBox[6] = 'a'.code.toByte()
            mdatBox[7] = 't'.code.toByte()
            return ftypBox + mdatBox
        }

        private fun writeSegment(out: ByteArrayOutputStream, marker: Int, payload: ByteArray) {
            val len = payload.size + 2
            out.write(0xFF)
            out.write(marker)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(payload)
        }

        private fun fileRefOf(
            filename: String,
            bytes: ByteArray,
            mimeType: String = "image/jpeg",
        ): MediaFileRef {
            return MediaFileRef(
                filename = filename,
                mimeType = mimeType,
                sizeBytes = bytes.size.toLong(),
                relativeFolder = "DCIM/Camera",
                uriString = "content://test/$filename",
                openInputStream = { ByteArrayInputStream(bytes) },
            )
        }

        private fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
