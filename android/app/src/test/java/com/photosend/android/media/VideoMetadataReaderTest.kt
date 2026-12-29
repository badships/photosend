package com.photosend.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VideoMetadataReaderTest {

    @Test
    fun parseIso6709_positiveAndNegativeLatLon_withTrailingSlash() {
        val nw = VideoMetadataReader.parseIso6709Location("+37.7749-122.4194/")
        assertNotNull(nw)
        assertEquals(37.7749, nw!!.latitude, 1e-9)
        assertEquals(-122.4194, nw.longitude, 1e-9)
        assertNull(nw.altitude)

        val se = VideoMetadataReader.parseIso6709Location("-33.8688+151.2093/")
        assertNotNull(se)
        assertEquals(-33.8688, se!!.latitude, 1e-9)
        assertEquals(151.2093, se.longitude, 1e-9)
        assertNull(se.altitude)

        val sw = VideoMetadataReader.parseIso6709Location("-22.9068-043.1729/")
        assertNotNull(sw)
        assertEquals(-22.9068, sw!!.latitude, 1e-9)
        assertEquals(-43.1729, sw.longitude, 1e-9)
        assertNull(sw.altitude)
    }

    @Test
    fun parseIso6709_positiveAndNegativeAltitude() {
        val above = VideoMetadataReader.parseIso6709Location("+37.7749-122.4194+015.25/")
        assertNotNull(above)
        assertEquals(37.7749, above!!.latitude, 1e-9)
        assertEquals(-122.4194, above.longitude, 1e-9)
        assertEquals(15.25, above.altitude!!, 1e-9)

        val below = VideoMetadataReader.parseIso6709Location("+31.5000+035.4800-413.5/")
        assertNotNull(below)
        assertEquals(31.5, below!!.latitude, 1e-9)
        assertEquals(35.48, below.longitude, 1e-9)
        assertEquals(-413.5, below.altitude!!, 1e-9)
    }

    @Test
    fun parseIso6709_integerDegreesAndOptionalTrailingSlash() {
        val intNoSlash = VideoMetadataReader.parseIso6709Location("+37-122")
        assertNotNull(intNoSlash)
        assertEquals(37.0, intNoSlash!!.latitude, 1e-9)
        assertEquals(-122.0, intNoSlash.longitude, 1e-9)
        assertNull(intNoSlash.altitude)

        val intWithAlt = VideoMetadataReader.parseIso6709Location("-34+151+12/")
        assertNotNull(intWithAlt)
        assertEquals(-34.0, intWithAlt!!.latitude, 1e-9)
        assertEquals(151.0, intWithAlt.longitude, 1e-9)
        assertEquals(12.0, intWithAlt.altitude!!, 1e-9)

        val decimalNoSlash = VideoMetadataReader.parseIso6709Location("+35.6762+139.6503+40.0")
        assertNotNull(decimalNoSlash)
        assertEquals(35.6762, decimalNoSlash!!.latitude, 1e-9)
        assertEquals(139.6503, decimalNoSlash.longitude, 1e-9)
        assertEquals(40.0, decimalNoSlash.altitude!!, 1e-9)
    }

    @Test
    fun parseIso6709_crsWgs84Suffix() {
        val withSlash = VideoMetadataReader.parseIso6709Location("+37.7749-122.4194CRSWGS_84/")
        assertNotNull(withSlash)
        assertEquals(37.7749, withSlash!!.latitude, 1e-9)
        assertEquals(-122.4194, withSlash.longitude, 1e-9)
        assertNull(withSlash.altitude)

        val withAltNoSlash = VideoMetadataReader.parseIso6709Location("+37.7749-122.4194+12.3CRSWGS_84")
        assertNotNull(withAltNoSlash)
        assertEquals(37.7749, withAltNoSlash!!.latitude, 1e-9)
        assertEquals(-122.4194, withAltNoSlash.longitude, 1e-9)
        assertEquals(12.3, withAltNoSlash.altitude!!, 1e-9)
    }

    @Test
    fun parseIso6709_validBoundariesAndWhitespaceTrim() {
        val minMax = VideoMetadataReader.parseIso6709Location(" -90.0+180.0/ \u0000")
        assertNotNull(minMax)
        assertEquals(-90.0, minMax!!.latitude, 1e-9)
        assertEquals(180.0, minMax.longitude, 1e-9)

        val maxMin = VideoMetadataReader.parseIso6709Location("+90-180/")
        assertNotNull(maxMin)
        assertEquals(90.0, maxMin!!.latitude, 1e-9)
        assertEquals(-180.0, maxMin.longitude, 1e-9)

        val zero = VideoMetadataReader.parseIso6709Location("+0+0+0/")
        assertNotNull(zero)
        assertEquals(0.0, zero!!.latitude, 1e-9)
        assertEquals(0.0, zero.longitude, 1e-9)
        assertEquals(0.0, zero.altitude!!, 1e-9)
    }

    @Test
    fun parseIso6709_missingMalformedAndOutOfRange_returnsNull() {
        val invalidInputs = listOf(
            null,
            "",
            "   ",
            "\u0000",
            "invalid",
            "37.7749-122.4194/",
            "+37.7749, -122.4194",
            "+37.-122./",
            "+37.7749-122.4194+/",
            "+37.7749-122.4194//",
            "+37.7749-122.4194CRSOTHER/",
            "+90.0001+0.0/",
            "-90.1+0.0/",
            "+0.0+180.0001/",
            "+0.0-180.1/",
            "+999.0-999.0/",
        )
        for (input in invalidInputs) {
            assertNull("Expected null for input: $input", VideoMetadataReader.parseIso6709Location(input))
        }
    }

    @Test
    fun parseIso6709_nonFiniteAltitude_dropsAltitudeAndKeepsValidCoords() {
        val overflowAlt = "+37.7749-122.4194+1" + "0".repeat(400) + "/"
        val parsed = VideoMetadataReader.parseIso6709Location(overflowAlt)
        assertNotNull(parsed)
        assertEquals(37.7749, parsed!!.latitude, 1e-9)
        assertEquals(-122.4194, parsed.longitude, 1e-9)
        assertNull(parsed.altitude)
    }
}
