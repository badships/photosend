package com.photosend.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemVerTest {

    @Test
    fun parsesValidVersionsWithOptionalPrefixPrereleaseAndBuild() {
        val v1 = SemVer.parseOrNull("v0.2.0")
        assertNotNull(v1)
        assertEquals(0, v1!!.major)
        assertEquals(2, v1.minor)
        assertEquals(0, v1.patch)
        assertEquals("0.2.0", v1.canonical)

        val v2 = SemVer.parseOrNull("V1.10.3-beta.1+build.42")
        assertNotNull(v2)
        assertEquals(1, v2!!.major)
        assertEquals(10, v2.minor)
        assertEquals(3, v2.patch)
        assertEquals(listOf("beta", "1"), v2.prerelease)
        assertEquals("build.42", v2.buildMetadata)
        assertEquals("1.10.3-beta.1", v2.canonical)
    }

    @Test
    fun rejectsInvalidVersionStrings() {
        val invalid = listOf(
            "",
            "   ",
            "v",
            "0.2",
            "0.2.0.1",
            "01.2.0",
            "0.02.0",
            "0.2.00",
            "-1.0.0",
            "0.2.0-",
            "0.2.0+",
            "0.2.0-01",
            "0.2.0-alpha..1",
            "0.2.0-alpha_1",
            "0.2.0+build..1",
            "release-2026",
        )
        for (raw in invalid) {
            assertNull("Expected '$raw' to be rejected", SemVer.parseOrNull(raw))
        }
    }

    @Test
    fun comparesAccordingToSemVerPrecedence() {
        val ordered = listOf(
            "0.1.0-alpha",
            "0.1.0-alpha.1",
            "0.1.0-alpha.beta",
            "0.1.0-beta",
            "0.1.0-beta.2",
            "0.1.0-beta.11",
            "0.1.0-rc.1",
            "0.1.0",
            "0.2.0",
            "0.10.0",
            "1.0.0",
        ).map { SemVer.parseOrNull(it)!! }

        for (i in 0 until ordered.size - 1) {
            assertTrue(
                "Expected ${ordered[i]} < ${ordered[i + 1]}",
                ordered[i] < ordered[i + 1],
            )
        }

        assertEquals(
            0,
            SemVer.parseOrNull("v0.2.0+meta1")!!.compareTo(SemVer.parseOrNull("0.2.0+meta2")!!),
        )
    }
}
