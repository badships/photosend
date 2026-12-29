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
        val inspection = runSinglePassProbe(file) ?: return MotionPhotoResult(isMotionPhoto = false)
        if (!stripVideo || !inspection.isMotionPhoto) {
            return inspection
        }

        val videoStart = inspection.videoOffset ?: return inspection
        val origHash = inspection.originalSha256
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

    private fun runSinglePassProbe(file: MediaFileRef): MotionPhotoResult? {
        return try {
            val probe = StreamProbe(detectMotionPhoto = true)
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            file.openInputStream().use { stream ->
                while (true) {
                    val n = stream.read(buffer)
                    if (n <= 0) break
                    probe.update(buffer, 0, n)
                }
            }
            probe.finish()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Incremental O(1)-memory forward state machine that computes the full-stream SHA-256 and
     * (when [detectMotionPhoto] is enabled) detects single-file Android Motion Photos in one pass:
     * - Parses pre-SOS APP1 XMP segments for candidate `Item:Length` / `MicroVideoOffset` values.
     * - Scans post-SOS entropy-coded data (skipping pre-SOS APPn/EXIF thumbnails and handling
     *   Progressive JPEG intermediate segments) to locate the true main-image `FF D9` EOI end.
     * - Records candidate post-EOI MP4 `ftyp` boxes in a bounded sliding window.
     * - Validates `videoStart = totalLength - tailLength >= mainImageEoiEnd` and box size at EOF.
     */
    internal class StreamProbe(
        private val detectMotionPhoto: Boolean = true,
    ) {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val singleByte = ByteArray(1)

        private var totalLength = 0L
        private var state = if (detectMotionPhoto) ProbeState.SOI_BYTE_0 else ProbeState.HASH_ONLY

        private var currentMarker = 0
        private var pendingLenHi = 0
        private var segmentRemaining = 0
        private var isSosHeader = false

        private var app1PrefixPos = 0
        private var xmpBuffer: ByteArray? = null
        private var xmpLength = 0
        private val candidateTailLengths = LinkedHashSet<Long>()

        private var mainImageEoiEnd: Long? = null

        private var postEoiWindow = 0L
        private var postEoiBytesSeen = 0L
        private var ftypOffsets: LongArray? = null
        private var ftypSizes: LongArray? = null
        private var ftypCandidateCount = 0

        private var finishedResult: MotionPhotoResult? = null

        fun update(byte: Int) {
            if (byte < 0) return
            singleByte[0] = byte.toByte()
            update(singleByte, 0, 1)
        }

        fun update(buffer: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            digest.update(buffer, offset, length)
            val startTotal = totalLength
            totalLength = startTotal + length
            if (state == ProbeState.HASH_ONLY) {
                return
            }

            val end = offset + length
            var i = offset
            while (i < end) {
                when (state) {
                    ProbeState.HASH_ONLY -> return

                    ProbeState.SOI_BYTE_0 -> {
                        val b = buffer[i++].toInt() and 0xFF
                        state = if (b == 0xFF) ProbeState.SOI_BYTE_1 else ProbeState.HASH_ONLY
                    }

                    ProbeState.SOI_BYTE_1 -> {
                        val b = buffer[i++].toInt() and 0xFF
                        state = if (b == 0xD8) ProbeState.PRE_SOS_SEEK_FF else ProbeState.HASH_ONLY
                    }

                    ProbeState.PRE_SOS_SEEK_FF -> {
                        while (i < end && (buffer[i].toInt() and 0xFF) != 0xFF) {
                            i++
                        }
                        if (i < end) {
                            i++
                            state = ProbeState.PRE_SOS_MARKER
                        }
                    }

                    ProbeState.PRE_SOS_MARKER -> {
                        val b = buffer[i++].toInt() and 0xFF
                        when {
                            b == 0xFF -> Unit
                            b == 0x00 || b == 0xD9 -> state = ProbeState.HASH_ONLY
                            b == 0xD8 || b == 0x01 || b in 0xD0..0xD7 -> {
                                state = ProbeState.PRE_SOS_SEEK_FF
                            }
                            else -> {
                                currentMarker = b
                                state = ProbeState.PRE_SOS_LEN_HI
                            }
                        }
                    }

                    ProbeState.PRE_SOS_LEN_HI -> {
                        pendingLenHi = buffer[i++].toInt() and 0xFF
                        state = ProbeState.PRE_SOS_LEN_LO
                    }

                    ProbeState.PRE_SOS_LEN_LO -> {
                        val lenLo = buffer[i++].toInt() and 0xFF
                        val segLen = (pendingLenHi shl 8) or lenLo
                        if (segLen < 2) {
                            state = ProbeState.HASH_ONLY
                        } else {
                            segmentRemaining = segLen - 2
                            if (currentMarker == 0xDA) {
                                isSosHeader = true
                                state = if (segmentRemaining == 0) {
                                    isSosHeader = false
                                    if (candidateTailLengths.isEmpty()) {
                                        ProbeState.HASH_ONLY
                                    } else {
                                        ProbeState.IN_SCAN_DATA
                                    }
                                } else {
                                    ProbeState.SKIP_PRE_SOS_SEGMENT
                                }
                            } else if (currentMarker == 0xE1 &&
                                segmentRemaining >= XMP_HEADER_BYTES.size
                            ) {
                                isSosHeader = false
                                app1PrefixPos = 0
                                xmpLength = 0
                                state = ProbeState.APP1_CHECK_XMP_HEADER
                            } else {
                                isSosHeader = false
                                state = if (segmentRemaining == 0) {
                                    ProbeState.PRE_SOS_SEEK_FF
                                } else {
                                    ProbeState.SKIP_PRE_SOS_SEGMENT
                                }
                            }
                        }
                    }

                    ProbeState.SKIP_PRE_SOS_SEGMENT -> {
                        val step = minOf(segmentRemaining, end - i)
                        segmentRemaining -= step
                        i += step
                        if (segmentRemaining == 0) {
                            state = if (isSosHeader) {
                                isSosHeader = false
                                if (candidateTailLengths.isEmpty()) {
                                    ProbeState.HASH_ONLY
                                } else {
                                    ProbeState.IN_SCAN_DATA
                                }
                            } else {
                                ProbeState.PRE_SOS_SEEK_FF
                            }
                        }
                    }

                    ProbeState.APP1_CHECK_XMP_HEADER -> {
                        val b = buffer[i++].toInt() and 0xFF
                        segmentRemaining--
                        val expected = XMP_HEADER_BYTES[app1PrefixPos].toInt() and 0xFF
                        if (b != expected) {
                            state = if (segmentRemaining == 0) {
                                ProbeState.PRE_SOS_SEEK_FF
                            } else {
                                ProbeState.SKIP_PRE_SOS_SEGMENT
                            }
                        } else {
                            app1PrefixPos++
                            if (app1PrefixPos == XMP_HEADER_BYTES.size) {
                                if (segmentRemaining == 0) {
                                    state = ProbeState.PRE_SOS_SEEK_FF
                                } else {
                                    if (xmpBuffer == null) {
                                        xmpBuffer = ByteArray(MAX_JPEG_SEGMENT_LENGTH)
                                    }
                                    xmpLength = 0
                                    state = ProbeState.APP1_READ_XMP_BODY
                                }
                            }
                        }
                    }

                    ProbeState.APP1_READ_XMP_BODY -> {
                        val xmpBuf = xmpBuffer!!
                        val step = minOf(segmentRemaining, end - i)
                        System.arraycopy(buffer, i, xmpBuf, xmpLength, step)
                        xmpLength += step
                        segmentRemaining -= step
                        i += step
                        if (segmentRemaining == 0) {
                            val xml = String(xmpBuf, 0, xmpLength, StandardCharsets.UTF_8)
                            parseMotionPhotoContainerLength(xml)?.let { len ->
                                if (len > 0L) candidateTailLengths.add(len)
                            }
                            parseMicroVideoOffset(xml)?.let { off ->
                                if (off > 0L) candidateTailLengths.add(off)
                            }
                            xmpLength = 0
                            state = ProbeState.PRE_SOS_SEEK_FF
                        }
                    }

                    ProbeState.IN_SCAN_DATA -> {
                        while (i < end && (buffer[i].toInt() and 0xFF) != 0xFF) {
                            i++
                        }
                        if (i < end) {
                            i++
                            state = ProbeState.IN_SCAN_MARKER
                        }
                    }

                    ProbeState.IN_SCAN_MARKER -> {
                        val b = buffer[i++].toInt() and 0xFF
                        when {
                            b == 0xFF -> Unit
                            b == 0x00 || b == 0x01 || b in 0xD0..0xD7 -> {
                                state = ProbeState.IN_SCAN_DATA
                            }
                            b == 0xD9 -> {
                                mainImageEoiEnd = startTotal + (i - offset)
                                postEoiWindow = 0L
                                postEoiBytesSeen = 0L
                                state = ProbeState.POST_EOI
                            }
                            else -> {
                                // Subsequent SOS or table marker inside Progressive JPEG.
                                state = ProbeState.IN_SCAN_LEN_HI
                            }
                        }
                    }

                    ProbeState.IN_SCAN_LEN_HI -> {
                        pendingLenHi = buffer[i++].toInt() and 0xFF
                        state = ProbeState.IN_SCAN_LEN_LO
                    }

                    ProbeState.IN_SCAN_LEN_LO -> {
                        val lenLo = buffer[i++].toInt() and 0xFF
                        val segLen = (pendingLenHi shl 8) or lenLo
                        if (segLen < 2) {
                            state = ProbeState.HASH_ONLY
                        } else {
                            segmentRemaining = segLen - 2
                            state = if (segmentRemaining == 0) {
                                ProbeState.IN_SCAN_DATA
                            } else {
                                ProbeState.IN_SCAN_SKIP_SEGMENT
                            }
                        }
                    }

                    ProbeState.IN_SCAN_SKIP_SEGMENT -> {
                        val step = minOf(segmentRemaining, end - i)
                        segmentRemaining -= step
                        i += step
                        if (segmentRemaining == 0) {
                            state = ProbeState.IN_SCAN_DATA
                        }
                    }

                    ProbeState.POST_EOI -> {
                        val eoi = mainImageEoiEnd!!
                        while (i < end) {
                            val b = buffer[i++].toLong() and 0xFFL
                            postEoiWindow = (postEoiWindow shl 8) or b
                            postEoiBytesSeen++
                            if (postEoiBytesSeen >= MIN_FTYP_BOX_BYTES &&
                                (postEoiWindow and 0xFFFFFFFFL) == FTYP_FOURCC_LONG
                            ) {
                                val boxStartOffset = startTotal + (i - offset) - MIN_FTYP_BOX_BYTES
                                val boxSize = (postEoiWindow ushr 32) and 0xFFFFFFFFL
                                if (boxStartOffset >= eoi && isPlausibleFtypBoxSize(boxSize)) {
                                    recordFtypCandidate(boxStartOffset, boxSize)
                                }
                            }
                        }
                    }
                }
            }
        }

        fun finish(): MotionPhotoResult {
            finishedResult?.let { return it }
            val origHash = digest.digest().toLowerHex()
            val result = resolveResult(origHash)
            finishedResult = result
            return result
        }

        private fun resolveResult(origHash: String): MotionPhotoResult {
            if (!detectMotionPhoto) {
                return MotionPhotoResult(
                    isMotionPhoto = false,
                    strippedBytes = null,
                    originalSha256 = origHash,
                    payloadSha256 = origHash,
                    videoOffset = null,
                )
            }
            val eoiEnd = mainImageEoiEnd
            if (eoiEnd == null || candidateTailLengths.isEmpty() || ftypCandidateCount == 0) {
                return MotionPhotoResult(
                    isMotionPhoto = false,
                    strippedBytes = null,
                    originalSha256 = origHash,
                    payloadSha256 = origHash,
                    videoOffset = null,
                )
            }

            val offsets = ftypOffsets!!
            val sizes = ftypSizes!!
            for (tailLength in candidateTailLengths) {
                val videoStart = totalLength - tailLength
                if (videoStart < eoiEnd || !isPlausibleVideoStart(videoStart, totalLength)) {
                    continue
                }
                val remainingBytes = totalLength - videoStart
                for (idx in 0 until ftypCandidateCount) {
                    if (offsets[idx] == videoStart &&
                        isValidMp4FtypBoxSize(sizes[idx], remainingBytes)
                    ) {
                        return MotionPhotoResult(
                            isMotionPhoto = true,
                            strippedBytes = null,
                            originalSha256 = origHash,
                            payloadSha256 = origHash,
                            videoOffset = videoStart,
                        )
                    }
                }
            }

            return MotionPhotoResult(
                isMotionPhoto = false,
                strippedBytes = null,
                originalSha256 = origHash,
                payloadSha256 = origHash,
                videoOffset = null,
            )
        }

        private fun recordFtypCandidate(offset: Long, boxSize: Long) {
            if (ftypCandidateCount >= MAX_FTYP_CANDIDATES) return
            val offsets = ftypOffsets ?: LongArray(MAX_FTYP_CANDIDATES).also { ftypOffsets = it }
            val sizes = ftypSizes ?: LongArray(MAX_FTYP_CANDIDATES).also { ftypSizes = it }
            offsets[ftypCandidateCount] = offset
            sizes[ftypCandidateCount] = boxSize
            ftypCandidateCount++
        }

        private enum class ProbeState {
            SOI_BYTE_0,
            SOI_BYTE_1,
            PRE_SOS_SEEK_FF,
            PRE_SOS_MARKER,
            PRE_SOS_LEN_HI,
            PRE_SOS_LEN_LO,
            SKIP_PRE_SOS_SEGMENT,
            APP1_CHECK_XMP_HEADER,
            APP1_READ_XMP_BODY,
            IN_SCAN_DATA,
            IN_SCAN_MARKER,
            IN_SCAN_LEN_HI,
            IN_SCAN_LEN_LO,
            IN_SCAN_SKIP_SEGMENT,
            POST_EOI,
            HASH_ONLY,
        }
    }

    companion object {
        private const val MIN_JPEG_SIZE_BYTES = 4L
        private const val MIN_FTYP_BOX_BYTES = 8L
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val MAX_STRIP_BUFFER_BYTES = 128L * 1024L * 1024L
        private const val MAX_JPEG_SEGMENT_LENGTH = 65535
        private const val MAX_FTYP_CANDIDATES = 64
        private const val FTYP_FOURCC_LONG = 0x66747970L // ASCII "ftyp"

        private fun isPlausibleVideoStart(videoStart: Long, totalLength: Long): Boolean {
            return videoStart > MIN_JPEG_SIZE_BYTES && videoStart + MIN_FTYP_BOX_BYTES <= totalLength
        }

        private fun isPlausibleFtypBoxSize(boxSize: Long): Boolean {
            return boxSize == 0L || boxSize == 1L || boxSize >= MIN_FTYP_BOX_BYTES
        }

        private fun isValidMp4FtypBoxSize(boxSize: Long, remainingBytes: Long): Boolean {
            return when (boxSize) {
                0L -> remainingBytes >= 8L
                1L -> remainingBytes >= 16L
                else -> boxSize >= 8L && boxSize <= remainingBytes
            }
        }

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
