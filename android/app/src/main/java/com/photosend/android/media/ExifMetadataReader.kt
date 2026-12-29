package com.photosend.android.media

import androidx.exifinterface.media.ExifInterface
import com.photosend.android.model.MediaFileRef
import com.photosend.android.protocol.GpsCoordinates
import com.photosend.android.protocol.ProtocolValidator
import java.io.InputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

data class ExifMetadata(
    val takenAt: String,
    val gps: GpsCoordinates? = null,
)

/**
 * Reads capture timestamp (RFC 3339 with explicit offset) and raw GPS coordinates from an
 * [InputStream] via AndroidX [ExifInterface]. Safe to use with both ContentResolver streams
 * (opened with `MediaStore.setRequireOriginal`) and JVM test streams.
 */
class ExifMetadataReader(
    private val defaultZoneId: () -> ZoneId = { ZoneId.systemDefault() },
) {
    fun readFromFile(
        file: MediaFileRef,
        fallbackTimestampMs: Long? = null,
        zoneId: ZoneId = defaultZoneId(),
    ): ExifMetadata {
        return try {
            file.openInputStream().use { stream ->
                read(stream, fallbackTimestampMs = fallbackTimestampMs, zoneId = zoneId)
            }
        } catch (_: Exception) {
            ExifMetadata(
                takenAt = formatTakenAtFromEpochMs(fallbackTimestampMs, zoneId),
                gps = null,
            )
        }
    }

    fun read(
        inputStream: InputStream,
        fallbackTimestampMs: Long? = null,
        zoneId: ZoneId = defaultZoneId(),
    ): ExifMetadata {
        val exif = try {
            ExifInterface(inputStream)
        } catch (_: Exception) {
            return ExifMetadata(
                takenAt = formatTakenAtFromEpochMs(fallbackTimestampMs, zoneId),
                gps = null,
            )
        } catch (_: LinkageError) {
            // Pure-JVM unit tests without Robolectric hit android.util.Log.isLoggable inside ExifInterface.<clinit>.
            return ExifMetadata(
                takenAt = formatTakenAtFromEpochMs(fallbackTimestampMs, zoneId),
                gps = null,
            )
        }

        val takenAt = extractTakenAt(exif, fallbackTimestampMs, zoneId)
        val gps = extractGps(exif)
        return ExifMetadata(takenAt = takenAt, gps = gps)
    }

    fun formatTakenAtFromEpochMs(
        epochMs: Long?,
        zoneId: ZoneId = defaultZoneId(),
    ): String {
        val instant = if (epochMs != null && epochMs > 0L) {
            Instant.ofEpochMilli(epochMs)
        } else {
            Instant.now()
        }
        val formatted = instant.atZone(zoneId).toOffsetDateTime().format(RFC3339_SECONDS_FORMATTER)
        ProtocolValidator.validateTakenAt(formatted)
        return formatted
    }

    fun formatTakenAt(
        localDateTime: LocalDateTime,
        offset: ZoneOffset,
    ): String {
        val formatted = OffsetDateTime.of(localDateTime, offset).format(RFC3339_SECONDS_FORMATTER)
        ProtocolValidator.validateTakenAt(formatted)
        return formatted
    }

    private fun extractTakenAt(
        exif: ExifInterface,
        fallbackTimestampMs: Long?,
        zoneId: ZoneId,
    ): String {
        val rawDateTime = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
        val localDateTime = parseExifDateTime(rawDateTime)
        if (localDateTime != null) {
            val offset = parseExifOffset(exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
                ?: parseExifOffset(exif.getAttribute(ExifInterface.TAG_OFFSET_TIME))
                ?: localDateTime.atZone(zoneId).offset
            return formatTakenAt(localDateTime, offset)
        }
        return formatTakenAtFromEpochMs(fallbackTimestampMs, zoneId)
    }

    private fun extractGps(exif: ExifInterface): GpsCoordinates? {
        val latLong = try {
            exif.latLong
        } catch (_: Exception) {
            null
        } ?: return null

        if (latLong.size < 2) {
            return null
        }

        val rawAltitude = try {
            exif.getAltitude(Double.NaN)
        } catch (_: Exception) {
            Double.NaN
        }
        return sanitizeGps(latLong[0], latLong[1], rawAltitude)
    }

    companion object {
        private val RFC3339_SECONDS_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssXXX")
                .withResolverStyle(ResolverStyle.STRICT)

        private val EXIF_DATE_FORMATTERS: List<DateTimeFormatter> = listOf(
            DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss")
                .withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
                .withResolverStyle(ResolverStyle.STRICT),
        )

        private val COMPACT_OFFSET_REGEX = Regex("""^([+-])(\d{2})(\d{2})$""")

        internal fun parseExifDateTime(raw: String?): LocalDateTime? {
            val cleaned = raw?.trim()?.trim('\u0000')?.takeIf { it.isNotEmpty() } ?: return null
            for (formatter in EXIF_DATE_FORMATTERS) {
                try {
                    return LocalDateTime.parse(cleaned, formatter)
                } catch (_: Exception) {
                    // Try next format.
                }
            }
            return null
        }

        internal fun parseExifOffset(raw: String?): ZoneOffset? {
            val cleaned = raw?.trim()?.trim('\u0000')?.takeIf { it.isNotEmpty() } ?: return null
            if (cleaned.equals("Z", ignoreCase = true)) {
                return ZoneOffset.UTC
            }
            val normalized = COMPACT_OFFSET_REGEX.matchEntire(cleaned)?.let { match ->
                "${match.groupValues[1]}${match.groupValues[2]}:${match.groupValues[3]}"
            } ?: cleaned
            return try {
                ZoneOffset.of(normalized)
            } catch (_: Exception) {
                null
            }
        }

        fun sanitizeGps(
            latitude: Double,
            longitude: Double,
            rawAltitude: Double = Double.NaN,
        ): GpsCoordinates? {
            if (!latitude.isFinite() || latitude < -90.0 || latitude > 90.0) {
                return null
            }
            if (!longitude.isFinite() || longitude < -180.0 || longitude > 180.0) {
                return null
            }
            val altitude = rawAltitude.takeIf { it.isFinite() }
            val coords = GpsCoordinates(
                latitude = latitude,
                longitude = longitude,
                altitude = altitude,
            )
            return try {
                ProtocolValidator.validateGps(coords)
                coords
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
