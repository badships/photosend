package com.photosend.android.media

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import com.photosend.android.protocol.GpsCoordinates

/**
 * Extracts optional GPS coordinates embedded in video container metadata (`METADATA_KEY_LOCATION`,
 * formatted as ISO 6709). Uses [MediaStore.setRequireOriginal] when permitted to avoid Android's
 * location redaction, falling back safely to the plain [Uri] when restricted or unsupported.
 */
open class VideoMetadataReader {

    open fun readGps(context: Context, contentUri: Uri): GpsCoordinates? {
        val originalUri = try {
            MediaStore.setRequireOriginal(contentUri)
        } catch (_: SecurityException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        }

        if (originalUri != null) {
            when (val lookup = tryExtractLocation(context, originalUri)) {
                is LocationLookup.Success -> return parseIso6709Location(lookup.raw)
                LocationLookup.Failed -> {
                    if (originalUri == contentUri) {
                        return null
                    }
                }
            }
        }

        return when (val lookup = tryExtractLocation(context, contentUri)) {
            is LocationLookup.Success -> parseIso6709Location(lookup.raw)
            LocationLookup.Failed -> null
        }
    }

    private fun tryExtractLocation(context: Context, uri: Uri): LocationLookup {
        val retriever = try {
            MediaMetadataRetriever()
        } catch (_: Exception) {
            return LocationLookup.Failed
        }
        return try {
            retriever.setDataSource(context, uri)
            LocationLookup.Success(
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION),
            )
        } catch (_: Exception) {
            LocationLookup.Failed
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
                // Ignore release errors from partially initialized retrievers.
            }
        }
    }

    private sealed interface LocationLookup {
        data class Success(val raw: String?) : LocationLookup
        data object Failed : LocationLookup
    }

    companion object {
        private val ISO_6709_REGEX = Regex(
            """^([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)?(?:CRSWGS_84)?/?$""",
        )

        /**
         * Parses an ISO 6709 location string (e.g. `+37.7749-122.4194/`, `+37.7749-122.4194+015.5/`,
         * `-33.8688+151.2093CRSWGS_84/`, or `+37-122`) into validated [GpsCoordinates], returning
         * `null` for missing, malformed, or out-of-range values.
         */
        fun parseIso6709Location(raw: String?): GpsCoordinates? {
            val cleaned = raw
                ?.trim { it <= ' ' || it == '\u0000' }
                ?.takeIf { it.isNotEmpty() }
                ?: return null
            val match = ISO_6709_REGEX.matchEntire(cleaned) ?: return null
            val latitude = match.groupValues[1].toDoubleOrNull() ?: return null
            val longitude = match.groupValues[2].toDoubleOrNull() ?: return null
            val rawAltitude = match.groupValues[3]
                .takeIf { it.isNotEmpty() }
                ?.toDoubleOrNull()
                ?: Double.NaN
            return ExifMetadataReader.sanitizeGps(latitude, longitude, rawAltitude)
        }
    }
}
