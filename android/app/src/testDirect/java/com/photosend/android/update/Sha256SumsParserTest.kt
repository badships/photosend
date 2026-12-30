package com.photosend.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Sha256SumsParserTest {

    private val hashA = "a".repeat(64)
    private val hashB = "B".repeat(64)

    @Test
    fun parsesStandardBinaryDotSlashAndBareDigestFormats() {
        val sums = """
            $hashA  PhotoSend-0.2.0-android-direct.apk
            $hashB *./PhotoSend-0.2.0-android-play.aab
        """.trimIndent()

        assertEquals(
            hashA,
            Sha256SumsParser.parseExpectedSha256(sums, "PhotoSend-0.2.0-android-direct.apk", allowBareDigest = false),
        )
        assertEquals(
            hashB.lowercase(),
            Sha256SumsParser.parseExpectedSha256(sums, "PhotoSend-0.2.0-android-play.aab", allowBareDigest = false),
        )
        assertEquals(
            hashB.lowercase(),
            Sha256SumsParser.parseExpectedSha256(
                "  $hashB  \n",
                "PhotoSend-0.2.0-android-direct.apk",
                allowBareDigest = true,
            ),
        )
    }

    @Test
    fun rejectsMissingConflictingMalformedAndDisallowedBareFormats() {
        assertIntegrityError {
            Sha256SumsParser.parseExpectedSha256("", "app.apk", allowBareDigest = true)
        }
        assertIntegrityError {
            Sha256SumsParser.parseExpectedSha256(hashA, "app.apk", allowBareDigest = false)
        }
        assertIntegrityError {
            Sha256SumsParser.parseExpectedSha256(
                "$hashA  other.apk\n",
                "app.apk",
                allowBareDigest = false,
            )
        }
        assertIntegrityError {
            Sha256SumsParser.parseExpectedSha256(
                "$hashA  app.apk\n${"c".repeat(64)}  app.apk\n",
                "app.apk",
                allowBareDigest = false,
            )
        }
        assertIntegrityError {
            Sha256SumsParser.parseExpectedSha256(
                "not-a-hash  app.apk\n",
                "app.apk",
                allowBareDigest = false,
            )
        }
        assertIntegrityError {
            Sha256SumsParser.parseExpectedSha256(
                "$hashA  ../app.apk\n",
                "app.apk",
                allowBareDigest = false,
            )
        }
    }

    @Test
    fun constantTimeComparisonHandlesCaseAndInvalidInputs() {
        assertTrue(Sha256SumsParser.constantTimeEquals(hashB, hashB.lowercase()))
        assertFalse(Sha256SumsParser.constantTimeEquals(hashA, hashB))
        assertFalse(Sha256SumsParser.constantTimeEquals("short", "short"))
    }

    private fun assertIntegrityError(block: () -> Unit) {
        try {
            block()
            fail("Expected UpdateIntegrityException")
        } catch (_: UpdateIntegrityException) {
            // Expected.
        }
    }
}
