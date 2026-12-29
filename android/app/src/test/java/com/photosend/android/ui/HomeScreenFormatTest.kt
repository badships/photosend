package com.photosend.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

class HomeScreenFormatTest {

    private val shanghai: ZoneId = ZoneId.of("Asia/Shanghai")
    private val utc: ZoneId = ZoneId.of("UTC")
    private val losAngeles: ZoneId = ZoneId.of("America/Los_Angeles")

    @Test
    fun formatsUtcMicrosecondTimestampAcrossZonesAndDayBoundary() {
        val raw = "2026-12-29T16:26:52.238013Z"

        assertEquals("12-30 00:26", formatSyncTimestamp(raw, shanghai))
        assertEquals("12-29 16:26", formatSyncTimestamp(raw, utc))
        assertEquals("12-29 08:26", formatSyncTimestamp(raw, losAngeles))
    }

    @Test
    fun formatsUtcTimestampWithoutFractionalSecondsAndWithNanoseconds() {
        assertEquals("12-30 00:26", formatSyncTimestamp("2026-12-29T16:26:52Z", shanghai))
        assertEquals("12-29 16:26", formatSyncTimestamp("2026-12-29T16:26:52.123456789Z", utc))
    }

    @Test
    fun formatsExplicitOffsetTimestampsIncludingNegativeOffsetCrossDay() {
        val positive = "2026-12-29T16:26:52+08:00"
        assertEquals("12-29 16:26", formatSyncTimestamp(positive, shanghai))
        assertEquals("12-29 08:26", formatSyncTimestamp(positive, utc))

        val negative = "2026-12-29T20:05:00.500-07:00"
        assertEquals("12-30 03:05", formatSyncTimestamp(negative, utc))
        assertEquals("12-30 11:05", formatSyncTimestamp(negative, shanghai))
    }

    @Test
    fun trimsWhitespaceAroundValidTimestamp() {
        assertEquals("12-30 00:26", formatSyncTimestamp("  2026-12-29T16:26:52.238013Z \n\t", shanghai))
    }

    @Test
    fun handlesEmptyBlankMissingZoneAndInvalidInputsSafely() {
        assertEquals("", formatSyncTimestamp("", shanghai))
        assertEquals("", formatSyncTimestamp("   ", shanghai))
        assertEquals("not-a-timestamp", formatSyncTimestamp("not-a-timestamp", shanghai))
        assertEquals("2026-12-29", formatSyncTimestamp(" 2026-12-29 ", shanghai))
        assertEquals("2026-12-29T16:26:52", formatSyncTimestamp("2026-12-29T16:26:52", shanghai))
    }

    @Test
    fun outputsAsciiDigitsRegardlessOfDefaultLocale() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
            assertEquals("12-30 00:26", formatSyncTimestamp("2026-12-29T16:26:52.238013Z", shanghai))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }
}
