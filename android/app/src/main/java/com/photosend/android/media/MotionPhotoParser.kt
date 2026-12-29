package com.photosend.android.media

import com.photosend.android.model.MediaFileRef
import com.photosend.android.model.MotionPhotoProcessor
import com.photosend.android.model.MotionPhotoResult
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure-JVM parser and safe static-image stripper for single-file Android Motion Photos.
 *
 * Supports:
 * - Legacy Google MicroVideo (`GCamera:MicroVideo="1"` + `GCamera:MicroVideoOffset`)
 * - Motion Photo 1.0/2.0 (`MotionPhoto="1"` + `Container:Directory` `Item:Semantic="MotionPhoto"` + `Item:Length`)
 *
 * Always computes `originalSha256` from the complete unstripped input stream first.
 * When stripping, locates the true main-image JPEG EOI (`FF D9`) strictly after `SOS`
 * (skipping APPn/EXIF thumbnails so embedded thumbnail `FF D9` bytes are never truncated),
 * verifies the embedded MP4 `ftyp` header at `videoOffset`, drops all bytes after the main EOI,
 * and safely neutralizes Motion Photo markers inside the APP1 XMP segment.
 */
class MotionPhotoParser : MotionPhotoProcessor {

    override fun inspectAndMaybeStrip(
        file: MediaFileRef,
        stripVideo: Boolean,
    ): MotionPhotoResult {
        val pass1 = try {
            file.openInputStream().use { scanHeaderAndHash(it) }
        } catch (_: Exception) {
            return MotionPhotoResult(isMotionPhoto = false)
        }

        val origHash = pass1.originalSha256
        if (!pass1.isJpeg || pass1.xmpSegments.isEmpty()) {
            return MotionPhotoResult(
                isMotionPhoto = false,
                strippedBytes = null,
                originalSha256 = origHash,
                payloadSha256 = origHash,
                videoOffset = null,
            )
        }

        val candidateOffsets = collectCandidateVideoOffsets(pass1.xmpSegments, pass1.totalLength)
        if (candidateOffsets.isEmpty()) {
            return MotionPhotoResult(
                isMotionPhoto = false,
                strippedBytes = null,
                originalSha256 = origHash,
                payloadSha256 = origHash,
                videoOffset = null,
            )
        }

        val videoStart = findValidMp4VideoStart(file, candidateOffsets, pass1.totalLength)
            ?: return MotionPhotoResult(
                isMotionPhoto = false,
                strippedBytes = null,
                originalSha256 = origHash,
                payloadSha256 = origHash,
                videoOffset = null,
            )

        if (!stripVideo) {
            val hasValidEoi = try {
                file.openInputStream().use { hasMainImageEoiBeforeOrAt(it, videoStart) }
            } catch (_: Exception) {
                false
            }
            if (!hasValidEoi) {
                return MotionPhotoResult(
                    isMotionPhoto = false,
                    strippedBytes = null,
                    originalSha256 = origHash,
                    payloadSha256 = origHash,
                    videoOffset = null,
                )
            }
            return MotionPhotoResult(
                isMotionPhoto = true,
                strippedBytes = null,
                originalSha256 = origHash,
                payloadSha256 = origHash,
                videoOffset = videoStart,
            )
        }

        if (videoStart > MAX_STRIP_BUFFER_BYTES) {
            return MotionPhotoResult(
                isMotionPhoto = false,
                strippedBytes = null,
                originalSha256 = origHash,
                payloadSha256 = origHash,
                videoOffset = null,
            )
        }

        val headBytes = try {
            file.openInputStream().use { readExact(it, videoStart.toInt()) }
        } catch (_: Exception) {
            null
        } ?: return MotionPhotoResult(
            isMotionPhoto = false,
            strippedBytes = null,
            originalSha256 = origHash,
            payloadSha256 = origHash,
            videoOffset = null,
        )

        val eoiEnd = findMainImageEoiEnd(headBytes, headBytes.size)
            ?: return MotionPhotoResult(
                isMotionPhoto = false,
                strippedBytes = null,
                originalSha256 = origHash,
                payloadSha256 = origHash,
                videoOffset = null,
            )

        val rawStill = headBytes.copyOfRange(0, eoiEnd)
        val stripped = neutralizeMotionPhotoXmp(rawStill)
        val strippedHash = sha256Hex(stripped)
        return MotionPhotoResult(
            isMotionPhoto = true,
            strippedBytes = stripped,
            originalSha256 = origHash,
            payloadSha256 = strippedHash,
            videoOffset = videoStart,
        )
    }

    private data class XmpSegment(
        val xmpXml: String,
    )

    private data class Pass1Result(
        val isJpeg: Boolean,
        val totalLength: Long,
        val originalSha256: String,
        val xmpSegments: List<XmpSegment>,
    )

    private fun scanHeaderAndHash(stream: InputStream): Pass1Result {
        val digest = MessageDigest.getInstance("SHA-256")
        val counting = HashingInputStream(stream, digest)
        val xmpSegments = mutableListOf<XmpSegment>()

        val b0 = counting.readByte()
        val b1 = counting.readByte()
        val isJpeg = (b0 == 0xFF && b1 == 0xD8)

        if (isJpeg) {
            parsePreSosXmpSegments(counting, xmpSegments)
        }

        counting.drainRemaining()
        return Pass1Result(
            isJpeg = isJpeg,
            totalLength = counting.bytesRead,
            originalSha256 = digest.digest().toLowerHex(),
            xmpSegments = xmpSegments,
        )
    }

    private fun parsePreSosXmpSegments(
        input: HashingInputStream,
        outXmp: MutableList<XmpSegment>,
    ) {
        while (true) {
            var b = input.readByte()
            if (b < 0) return
            while (b != 0xFF) {
                b = input.readByte()
                if (b < 0) return
            }
            var marker = input.readByte()
            while (marker == 0xFF) {
                marker = input.readByte()
            }
            if (marker < 0 || marker == 0x00 || marker == 0xD9) {
                return
            }
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
                continue
            }
            // Start Of Scan marks the start of entropy-coded image data; stop header scan.
            if (marker == 0xDA) {
                return
            }
            val lenHi = input.readByte()
            val lenLo = input.readByte()
            if (lenHi < 0 || lenLo < 0) return
            val segmentLength = (lenHi shl 8) or lenLo
            if (segmentLength < 2) return
            val payloadLength = segmentLength - 2

            if (marker == 0xE1 && payloadLength >= XMP_HEADER_BYTES.size) {
                val payload = input.readNBytesCompat(payloadLength) ?: return
                if (startsWithBytes(payload, XMP_HEADER_BYTES)) {
                    val xml = String(
                        payload,
                        XMP_HEADER_BYTES.size,
                        payload.size - XMP_HEADER_BYTES.size,
                        StandardCharsets.UTF_8,
                    )
                    outXmp.add(XmpSegment(xml))
                }
            } else {
                if (!input.skipExactly(payloadLength.toLong())) return
            }
        }
    }

    private fun collectCandidateVideoOffsets(
        xmpSegments: List<XmpSegment>,
        totalLength: Long,
    ): List<Long> {
        val offsets = LinkedHashSet<Long>()
        for (segment in xmpSegments) {
            val xml = segment.xmpXml
            parseMotionPhotoContainerLength(xml)?.let { length ->
                val start = totalLength - length
                if (isPlausibleVideoStart(start, totalLength)) {
                    offsets.add(start)
                }
            }
            parseMicroVideoOffset(xml)?.let { offset ->
                val start = totalLength - offset
                if (isPlausibleVideoStart(start, totalLength)) {
                    offsets.add(start)
                }
            }
        }
        return offsets.toList()
    }

    private fun isPlausibleVideoStart(videoStart: Long, totalLength: Long): Boolean {
        return videoStart > MIN_JPEG_SIZE_BYTES && videoStart + MIN_FTYP_BOX_BYTES <= totalLength
    }

    private fun findValidMp4VideoStart(
        file: MediaFileRef,
        candidateOffsets: List<Long>,
        totalLength: Long,
    ): Long? {
        for (videoStart in candidateOffsets) {
            val valid = try {
                file.openInputStream().use { stream ->
                    if (!skipFully(stream, videoStart)) {
                        false
                    } else {
                        val header = readExact(stream, 12) ?: return@use false
                        isValidMp4FtypBox(header, totalLength - videoStart)
                    }
                }
            } catch (_: Exception) {
                false
            }
            if (valid) {
                return videoStart
            }
        }
        return null
    }

    private fun hasMainImageEoiBeforeOrAt(stream: InputStream, limit: Long): Boolean {
        if (limit > MAX_STRIP_BUFFER_BYTES) {
            return hasMainImageEoiStreaming(stream, limit)
        }
        val bytes = readExact(stream, limit.toInt()) ?: return false
        return findMainImageEoiEnd(bytes, bytes.size) != null
    }

    private fun hasMainImageEoiStreaming(stream: InputStream, limit: Long): Boolean {
        val buf = LimitedByteReader(stream, limit)
        if (buf.read() != 0xFF || buf.read() != 0xD8) return false
        var inScan = false
        while (true) {
            val b = buf.read()
            if (b < 0) return false
            if (!inScan) {
                if (b != 0xFF) continue
                var marker = buf.read()
                while (marker == 0xFF) marker = buf.read()
                if (marker < 0 || marker == 0x00 || marker == 0xD9) return false
                if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
                val lenHi = buf.read()
                val lenLo = buf.read()
                if (lenHi < 0 || lenLo < 0) return false
                val segLen = (lenHi shl 8) or lenLo
                if (segLen < 2) return false
                if (!buf.skip((segLen - 2).toLong())) return false
                if (marker == 0xDA) {
                    inScan = true
                }
            } else {
                if (b != 0xFF) continue
                var marker = buf.read()
                while (marker == 0xFF) marker = buf.read()
                if (marker < 0) return false
                if (marker == 0x00 || marker in 0xD0..0xD7 || marker == 0x01) continue
                if (marker == 0xD9) return true
                // Progressive JPEG may contain subsequent SOS or table segments before final EOI.
                val lenHi = buf.read()
                val lenLo = buf.read()
                if (lenHi < 0 || lenLo < 0) return false
                val segLen = (lenHi shl 8) or lenLo
                if (segLen < 2) return false
                if (!buf.skip((segLen - 2).toLong())) return false
            }
        }
    }

    private fun isValidMp4FtypBox(header: ByteArray, remainingBytes: Long): Boolean {
        if (header.size < 8) return false
        // Bytes 4..7 must be ASCII "ftyp".
        if (header[4] != 'f'.code.toByte() ||
            header[5] != 't'.code.toByte() ||
            header[6] != 'y'.code.toByte() ||
            header[7] != 'p'.code.toByte()
        ) {
            return false
        }
        val boxSize = ((header[0].toLong() and 0xFF) shl 24) or
            ((header[1].toLong() and 0xFF) shl 16) or
            ((header[2].toLong() and 0xFF) shl 8) or
            (header[3].toLong() and 0xFF)
        return when (boxSize) {
            0L -> remainingBytes >= 8L
            1L -> remainingBytes >= 16L
            else -> boxSize >= 8L && boxSize <= remainingBytes
        }
    }

    private class LimitedByteReader(
        private val stream: InputStream,
        private val limit: Long,
    ) {
        private var pos = 0L
        private val buffer = ByteArray(16 * 1024)
        private var bufPos = 0
        private var bufLen = 0

        fun read(): Int {
            if (pos >= limit) return -1
            if (bufPos >= bufLen) {
                val toRead = minOf(buffer.size.toLong(), limit - pos).toInt()
                val n = stream.read(buffer, 0, toRead)
                if (n <= 0) return -1
                bufPos = 0
                bufLen = n
            }
            pos++
            return buffer[bufPos++].toInt() and 0xFF
        }

        fun skip(count: Long): Boolean {
            var remaining = count
            while (remaining > 0L) {
                val avail = bufLen - bufPos
                if (avail > 0) {
                    val step = minOf(avail.toLong(), remaining).toInt()
                    bufPos += step
                    pos += step
                    remaining -= step
                } else {
                    if (pos >= limit) return false
                    val toRead = minOf(buffer.size.toLong(), remaining, limit - pos).toInt()
                    val n = stream.read(buffer, 0, toRead)
                    if (n <= 0) return false
                    pos += n
                    remaining -= n
                }
            }
            return true
        }
    }

    private class HashingInputStream(
        private val delegate: InputStream,
        private val digest: MessageDigest,
    ) {
        private val buffer = ByteArray(64 * 1024)
        private var bufPos = 0
        private var bufLen = 0
        var bytesRead: Long = 0L
            private set

        fun readByte(): Int {
            if (bufPos >= bufLen) {
                if (!refill()) return -1
            }
            bytesRead++
            return buffer[bufPos++].toInt() and 0xFF
        }

        fun readNBytesCompat(count: Int): ByteArray? {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val avail = bufLen - bufPos
                if (avail <= 0) {
                    if (!refill()) return null
                    continue
                }
                val step = minOf(avail, count - offset)
                System.arraycopy(buffer, bufPos, out, offset, step)
                bufPos += step
                offset += step
                bytesRead += step
            }
            return out
        }

        fun skipExactly(count: Long): Boolean {
            var remaining = count
            while (remaining > 0L) {
                val avail = bufLen - bufPos
                if (avail <= 0) {
                    if (!refill()) return false
                    continue
                }
                val step = minOf(avail.toLong(), remaining).toInt()
                bufPos += step
                bytesRead += step
                remaining -= step
            }
            return true
        }

        fun drainRemaining() {
            while (bufPos < bufLen || refill()) {
                val step = bufLen - bufPos
                bufPos = bufLen
                bytesRead += step
            }
        }

        private fun refill(): Boolean {
            val n = delegate.read(buffer)
            if (n <= 0) return false
            digest.update(buffer, 0, n)
            bufPos = 0
            bufLen = n
            return true
        }
    }

    companion object {
        private const val MIN_JPEG_SIZE_BYTES = 4L
        private const val MIN_FTYP_BOX_BYTES = 8L
        private const val MAX_STRIP_BUFFER_BYTES = 128L * 1024L * 1024L
        private const val MAX_JPEG_SEGMENT_LENGTH = 65535

        internal val XMP_HEADER_BYTES: ByteArray =
            "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(StandardCharsets.US_ASCII)

        private val MICRO_VIDEO_FLAG_ATTR =
            Regex("""(?:[A-Za-z0-9_]+:)?MicroVideo\s*=\s*["']1["']""")
        private val MICRO_VIDEO_FLAG_ELEM =
            Regex("""<((?:[A-Za-z0-9_]+:)?)MicroVideo>\s*1\s*</\1MicroVideo>""")
        private val MICRO_VIDEO_OFFSET_ATTR =
            Regex("""((?:[A-Za-z0-9_]+:)?MicroVideoOffset\s*=\s*["'])(\d+)(["'])""")
        private val MICRO_VIDEO_OFFSET_ELEM =
            Regex("""(<((?:[A-Za-z0-9_]+:)?)MicroVideoOffset>\s*)(\d+)(\s*</\2MicroVideoOffset>)""")

        private val MOTION_PHOTO_FLAG_ATTR =
            Regex("""(?:[A-Za-z0-9_]+:)?MotionPhoto\s*=\s*["']1["']""")
        private val MOTION_PHOTO_FLAG_ELEM =
            Regex("""<((?:[A-Za-z0-9_]+:)?)MotionPhoto>\s*1\s*</\1MotionPhoto>""")

        private val CONTAINER_DIRECTORY_REGEX = Regex(
            """<((?:[A-Za-z0-9_]+:)?)Directory\b[^>]*>.*?</\1Directory>""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        private val RDF_LI_REGEX = Regex(
            """<rdf:li\b[^>]*>.*?</rdf:li>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val ITEM_SEMANTIC_MOTION_PHOTO_ATTR =
            Regex("""(?:[A-Za-z0-9_]+:)?Semantic\s*=\s*["']MotionPhoto["']""")
        private val ITEM_SEMANTIC_MOTION_PHOTO_ELEM =
            Regex("""<((?:[A-Za-z0-9_]+:)?)Semantic>\s*MotionPhoto\s*</\1Semantic>""")
        private val ITEM_LENGTH_ATTR =
            Regex("""(?:[A-Za-z0-9_]+:)?Length\s*=\s*["'](\d+)["']""")
        private val ITEM_LENGTH_ELEM =
            Regex("""<((?:[A-Za-z0-9_]+:)?)Length>\s*(\d+)\s*</\1Length>""")

        private val MICRO_VIDEO_FLAG_ATTR_REPLACE =
            Regex("""((?:[A-Za-z0-9_]+:)?MicroVideo\s*=\s*["'])1(["'])""")
        private val MOTION_PHOTO_FLAG_ATTR_REPLACE =
            Regex("""((?:[A-Za-z0-9_]+:)?MotionPhoto\s*=\s*["'])1(["'])""")
        private val MICRO_VIDEO_FLAG_ELEM_REPLACE =
            Regex("""(<((?:[A-Za-z0-9_]+:)?)MicroVideo>\s*)1(\s*</\2MicroVideo>)""")
        private val MOTION_PHOTO_FLAG_ELEM_REPLACE =
            Regex("""(<((?:[A-Za-z0-9_]+:)?)MotionPhoto>\s*)1(\s*</\2MotionPhoto>)""")

        internal fun parseMicroVideoOffset(xml: String): Long? {
            val isMicroVideo = MICRO_VIDEO_FLAG_ATTR.containsMatchIn(xml) ||
                MICRO_VIDEO_FLAG_ELEM.containsMatchIn(xml)
            if (!isMicroVideo) return null

            val attrOffset = MICRO_VIDEO_OFFSET_ATTR.find(xml)?.groupValues?.get(2)?.toLongOrNull()
            val elemOffset = MICRO_VIDEO_OFFSET_ELEM.find(xml)?.groupValues?.get(3)?.toLongOrNull()
            val offset = attrOffset ?: elemOffset ?: return null
            return offset.takeIf { it > 0L }
        }

        internal fun parseMotionPhotoContainerLength(xml: String): Long? {
            val isMotionPhoto = MOTION_PHOTO_FLAG_ATTR.containsMatchIn(xml) ||
                MOTION_PHOTO_FLAG_ELEM.containsMatchIn(xml)
            if (!isMotionPhoto) return null

            val directory = CONTAINER_DIRECTORY_REGEX.find(xml)?.value ?: return null
            for (liMatch in RDF_LI_REGEX.findAll(directory)) {
                val itemBlock = liMatch.value
                val isMotionPhotoItem = ITEM_SEMANTIC_MOTION_PHOTO_ATTR.containsMatchIn(itemBlock) ||
                    ITEM_SEMANTIC_MOTION_PHOTO_ELEM.containsMatchIn(itemBlock)
                if (!isMotionPhotoItem) continue

                val attrLength = ITEM_LENGTH_ATTR.find(itemBlock)?.groupValues?.get(1)?.toLongOrNull()
                val elemLength = ITEM_LENGTH_ELEM.find(itemBlock)?.groupValues?.get(2)?.toLongOrNull()
                val length = attrLength ?: elemLength ?: continue
                if (length > 0L) {
                    return length
                }
            }
            return null
        }

        /**
         * Returns the exclusive byte index immediately after the main image's real `FF D9` EOI
         * marker within `bytes[0, limit)`. Skips all pre-SOS segment bodies (including APP1 EXIF
         * thumbnails) by their declared 2-byte length so embedded thumbnail `FF D9` markers are
         * never mistaken for the main image end.
         */
        internal fun findMainImageEoiEnd(bytes: ByteArray, limit: Int = bytes.size): Int? {
            if (limit < 4) return null
            if ((bytes[0].toInt() and 0xFF) != 0xFF || (bytes[1].toInt() and 0xFF) != 0xD8) {
                return null
            }

            var pos = 2
            var inScan = false
            while (pos < limit) {
                val b = bytes[pos].toInt() and 0xFF
                if (!inScan) {
                    if (b != 0xFF) {
                        pos++
                        continue
                    }
                    pos++
                    while (pos < limit && (bytes[pos].toInt() and 0xFF) == 0xFF) {
                        pos++
                    }
                    if (pos >= limit) return null
                    val marker = bytes[pos++].toInt() and 0xFF
                    if (marker == 0x00 || marker == 0xD9) return null
                    if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
                    if (pos + 2 > limit) return null
                    val segLen = ((bytes[pos].toInt() and 0xFF) shl 8) or
                        (bytes[pos + 1].toInt() and 0xFF)
                    if (segLen < 2 || pos + segLen > limit) return null
                    pos += segLen
                    if (marker == 0xDA) {
                        inScan = true
                    }
                } else {
                    if (b != 0xFF) {
                        pos++
                        continue
                    }
                    val markerStart = pos
                    pos++
                    while (pos < limit && (bytes[pos].toInt() and 0xFF) == 0xFF) {
                        pos++
                    }
                    if (pos >= limit) return null
                    val marker = bytes[pos++].toInt() and 0xFF
                    if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD7) {
                        continue
                    }
                    if (marker == 0xD9) {
                        return pos // Exclusive index after FF D9.
                    }
                    // Subsequent scan or table marker inside progressive JPEG.
                    if (pos + 2 > limit) {
                        return if (markerStart + 2 <= limit) null else null
                    }
                    val segLen = ((bytes[pos].toInt() and 0xFF) shl 8) or
                        (bytes[pos + 1].toInt() and 0xFF)
                    if (segLen < 2 || pos + segLen > limit) return null
                    pos += segLen
                }
            }
            return null
        }

        /**
         * Safely neutralizes Motion Photo / MicroVideo XMP flags and removes the `MotionPhoto`
         * item from `Container:Directory` while updating the APP1 segment length accurately.
         * Leaves APP1 EXIF and all other JPEG segments byte-for-byte untouched.
         */
        internal fun neutralizeMotionPhotoXmp(jpegBytes: ByteArray): ByteArray {
            if (jpegBytes.size < 4 ||
                (jpegBytes[0].toInt() and 0xFF) != 0xFF ||
                (jpegBytes[1].toInt() and 0xFF) != 0xD8
            ) {
                return jpegBytes
            }

            val out = ByteArrayOutputStream(jpegBytes.size)
            out.write(0xFF)
            out.write(0xD8)

            var pos = 2
            var modified = false
            while (pos < jpegBytes.size) {
                val markerStart = pos
                if ((jpegBytes[pos].toInt() and 0xFF) != 0xFF) {
                    out.write(jpegBytes, pos, jpegBytes.size - pos)
                    break
                }
                pos++
                while (pos < jpegBytes.size && (jpegBytes[pos].toInt() and 0xFF) == 0xFF) {
                    pos++
                }
                if (pos >= jpegBytes.size) {
                    out.write(jpegBytes, markerStart, jpegBytes.size - markerStart)
                    break
                }
                val marker = jpegBytes[pos++].toInt() and 0xFF
                if (marker == 0xDA || marker == 0xD9) {
                    // Copy SOS header + scan data + EOI verbatim.
                    out.write(jpegBytes, markerStart, jpegBytes.size - markerStart)
                    break
                }
                if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7 || marker == 0x00) {
                    out.write(jpegBytes, markerStart, pos - markerStart)
                    continue
                }
                if (pos + 2 > jpegBytes.size) {
                    out.write(jpegBytes, markerStart, jpegBytes.size - markerStart)
                    break
                }
                val segLen = ((jpegBytes[pos].toInt() and 0xFF) shl 8) or
                    (jpegBytes[pos + 1].toInt() and 0xFF)
                val segEnd = pos + segLen
                if (segLen < 2 || segEnd > jpegBytes.size) {
                    out.write(jpegBytes, markerStart, jpegBytes.size - markerStart)
                    break
                }

                val payloadStart = pos + 2
                val payloadLen = segLen - 2
                if (marker == 0xE1 &&
                    payloadLen >= XMP_HEADER_BYTES.size &&
                    startsWithBytes(jpegBytes, XMP_HEADER_BYTES, payloadStart)
                ) {
                    val xmlStart = payloadStart + XMP_HEADER_BYTES.size
                    val xmlLen = payloadLen - XMP_HEADER_BYTES.size
                    val origXml = String(jpegBytes, xmlStart, xmlLen, StandardCharsets.UTF_8)
                    val cleanedXml = neutralizeXmpXml(origXml)
                    if (cleanedXml != origXml) {
                        val cleanedBytes = cleanedXml.toByteArray(StandardCharsets.UTF_8)
                        val newSegLen = 2 + XMP_HEADER_BYTES.size + cleanedBytes.size
                        if (newSegLen in 2..MAX_JPEG_SEGMENT_LENGTH) {
                            out.write(0xFF)
                            out.write(0xE1)
                            out.write((newSegLen ushr 8) and 0xFF)
                            out.write(newSegLen and 0xFF)
                            out.write(XMP_HEADER_BYTES)
                            out.write(cleanedBytes)
                            modified = true
                            pos = segEnd
                            continue
                        }
                    }
                }

                out.write(jpegBytes, markerStart, segEnd - markerStart)
                pos = segEnd
            }

            return if (modified) out.toByteArray() else jpegBytes
        }

        private fun neutralizeXmpXml(xml: String): String {
            var updated = xml
            updated = MOTION_PHOTO_FLAG_ATTR_REPLACE.replace(updated) { m ->
                "${m.groupValues[1]}0${m.groupValues[2]}"
            }
            updated = MOTION_PHOTO_FLAG_ELEM_REPLACE.replace(updated) { m ->
                "${m.groupValues[1]}0${m.groupValues[3]}"
            }
            updated = MICRO_VIDEO_FLAG_ATTR_REPLACE.replace(updated) { m ->
                "${m.groupValues[1]}0${m.groupValues[2]}"
            }
            updated = MICRO_VIDEO_FLAG_ELEM_REPLACE.replace(updated) { m ->
                "${m.groupValues[1]}0${m.groupValues[3]}"
            }
            updated = MICRO_VIDEO_OFFSET_ATTR.replace(updated) { m ->
                "${m.groupValues[1]}0${m.groupValues[3]}"
            }
            updated = MICRO_VIDEO_OFFSET_ELEM.replace(updated) { m ->
                "${m.groupValues[1]}0${m.groupValues[4]}"
            }
            updated = CONTAINER_DIRECTORY_REGEX.replace(updated) { dirMatch ->
                RDF_LI_REGEX.replace(dirMatch.value) { liMatch ->
                    val block = liMatch.value
                    val isMotionItem = ITEM_SEMANTIC_MOTION_PHOTO_ATTR.containsMatchIn(block) ||
                        ITEM_SEMANTIC_MOTION_PHOTO_ELEM.containsMatchIn(block)
                    if (isMotionItem) "" else block
                }
            }
            return updated
        }

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(bytes).toLowerHex()
        }

        fun sha256Hex(stream: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
            return digest.digest().toLowerHex()
        }

        private fun ByteArray.toLowerHex(): String {
            val hexChars = "0123456789abcdef"
            val result = CharArray(size * 2)
            for (i in indices) {
                val v = this[i].toInt() and 0xFF
                result[i * 2] = hexChars[v ushr 4]
                result[i * 2 + 1] = hexChars[v and 0x0F]
            }
            return String(result)
        }

        private fun startsWithBytes(
            source: ByteArray,
            prefix: ByteArray,
            offset: Int = 0,
        ): Boolean {
            if (offset + prefix.size > source.size) return false
            for (i in prefix.indices) {
                if (source[offset + i] != prefix[i]) return false
            }
            return true
        }

        private fun skipFully(stream: InputStream, count: Long): Boolean {
            var remaining = count
            val discard = ByteArray(8 * 1024)
            while (remaining > 0L) {
                val skipped = stream.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                    continue
                }
                val toRead = minOf(discard.size.toLong(), remaining).toInt()
                val n = stream.read(discard, 0, toRead)
                if (n <= 0) return false
                remaining -= n
            }
            return true
        }

        private fun readExact(stream: InputStream, count: Int): ByteArray? {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val n = stream.read(out, offset, count - offset)
                if (n <= 0) return null
                offset += n
            }
            return out
        }
    }
}
