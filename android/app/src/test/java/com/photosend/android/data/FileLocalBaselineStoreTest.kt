package com.photosend.android.data

import com.photosend.android.model.LocalBaselineEntry
import com.photosend.android.model.LocalBaselineException
import com.photosend.android.model.Target
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileLocalBaselineStoreTest {

    @Test
    fun saveLoadAndDeleteAreIsolatedPerTargetAndAtomic() {
        val tempDir = Files.createTempDirectory("photosend-baseline-store-").toFile()
        try {
            val baseDir = File(tempDir, FileLocalBaselineStore.DEFAULT_DIR_NAME)
            val store = FileLocalBaselineStore(baseDir)

            assertNull(store.load("target-a"))

            val entry1 = LocalBaselineEntry(
                relativeFolder = " /DCIM\\Camera/ ",
                displayName = "IMG_001.jpg",
                uriString = "content://media/external/images/media/1",
                sizeBytes = 1024L,
                dateModifiedSeconds = 1_700_000_001L,
            )
            val entry1Duplicate = entry1.copy(relativeFolder = "DCIM/Camera")
            val entry2 = LocalBaselineEntry(
                relativeFolder = "DCIM/Camera",
                displayName = "RAW_002.dng",
                uriString = "content://media/external/images/media/2",
                sizeBytes = 4096L,
                dateModifiedSeconds = 1_700_000_002L,
            )
            val targetBEntry = LocalBaselineEntry(
                relativeFolder = "Pictures/Shots",
                displayName = "PIC_1.png",
                uriString = "content://media/external/images/media/3",
                sizeBytes = 512L,
                dateModifiedSeconds = 1_700_000_003L,
            )

            store.save("target-a", listOf(entry1, entry1Duplicate, entry2))
            store.save("target-b", listOf(targetBEntry))

            val fileA = store.fileFor("target-a")
            val tempA = store.tempFileForTarget("target-a")
            assertTrue(fileA.exists() && fileA.isFile)
            assertEquals("target-a.ndjson", fileA.name)
            assertEquals(baseDir.canonicalFile, fileA.parentFile!!.canonicalFile)
            assertFalse("No leftover .tmp file expected", tempA.exists())

            val loadedA = store.load("target-a")
            assertNotNull(loadedA)
            assertEquals(2, loadedA!!.size)
            assertEquals("DCIM/Camera", loadedA[0].relativeFolder)
            assertEquals("IMG_001.jpg", loadedA[0].displayName)
            assertEquals("RAW_002.dng", loadedA[1].displayName)

            // Leave a stray .tmp file and verify delete removes both baseline and .tmp for target-a only.
            tempA.writeText("partial")
            store.delete("target-a")
            assertFalse(fileA.exists())
            assertFalse(tempA.exists())
            assertNull(store.load("target-a"))
            assertEquals(listOf(targetBEntry), store.load("target-b"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rejectsPathTraversalTargetIds() {
        val tempDir = Files.createTempDirectory("photosend-baseline-traversal-").toFile()
        try {
            val store = FileLocalBaselineStore(File(tempDir, "baselines"))
            val badIds = listOf(
                "",
                "   ",
                ".",
                "..",
                "../escape",
                "sub/target",
                "sub\\target",
                "a..b",
                "/etc/passwd",
            )
            for (badId in badIds) {
                assertThrowsLocalBaseline("load should reject '$badId'") { store.load(badId) }
                assertThrowsLocalBaseline("save should reject '$badId'") { store.save(badId, emptyList()) }
                assertThrowsLocalBaseline("delete should reject '$badId'") { store.delete(badId) }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun saveFailureThrowsAndCleansTempFile() {
        val tempDir = Files.createTempDirectory("photosend-baseline-fail-").toFile()
        try {
            val baseDir = File(tempDir, "baselines")
            val store = FileLocalBaselineStore(baseDir)
            val entry = LocalBaselineEntry(
                relativeFolder = "DCIM/Camera",
                displayName = "IMG_1.jpg",
                uriString = "content://media/1",
                sizeBytes = 100L,
                dateModifiedSeconds = 1_700_000_000L,
            )

            // Make target path a directory so saving cannot replace it.
            val targetDirAsFile = store.fileFor("target-dir")
            assertTrue(targetDirAsFile.mkdirs())

            var threw = false
            try {
                store.save("target-dir", listOf(entry))
            } catch (_: Exception) {
                threw = true
            }
            assertTrue("Expected save to throw when destination is a directory", threw)
            assertFalse(store.tempFileForTarget("target-dir").exists())

            // Base path is a regular file so mkdirs fails cleanly without creating .tmp.
            val fileAsBaseDir = File(tempDir, "not-a-dir")
            fileAsBaseDir.writeText("occupied")
            val brokenStore = FileLocalBaselineStore(fileAsBaseDir)
            var threwBase = false
            try {
                brokenStore.save("t1", listOf(entry))
            } catch (_: Exception) {
                threwBase = true
            }
            assertTrue("Expected save to throw when baseDir is a file", threwBase)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun loadFailsClosedOnCorruptedTruncatedInvalidOrNonRegularFiles() {
        val tempDir = Files.createTempDirectory("photosend-baseline-corrupt-").toFile()
        try {
            val store = FileLocalBaselineStore(File(tempDir, "baselines"))
            val validLine = """{"relativeFolder":"DCIM/Camera","displayName":"A.jpg","uriString":"content://1","sizeBytes":10,"dateModifiedSeconds":100}"""

            val cases = listOf(
                "non-json" to "not-valid-json\n",
                "truncated" to """{"relativeFolder":"DCIM/Camera","displayName":"A.jpg",""" + "\n",
                "missing-field" to """{"relativeFolder":"DCIM/Camera","displayName":"A.jpg","uriString":"content://1","sizeBytes":10}""" + "\n",
                "zero-size" to """{"relativeFolder":"DCIM/Camera","displayName":"A.jpg","uriString":"content://1","sizeBytes":0,"dateModifiedSeconds":100}""" + "\n",
                "negative-mtime" to """{"relativeFolder":"DCIM/Camera","displayName":"A.jpg","uriString":"content://1","sizeBytes":10,"dateModifiedSeconds":-1}""" + "\n",
                "blank-folder" to """{"relativeFolder":"   ","displayName":"A.jpg","uriString":"content://1","sizeBytes":10,"dateModifiedSeconds":100}""" + "\n",
                "blank-name" to """{"relativeFolder":"DCIM/Camera","displayName":"","uriString":"content://1","sizeBytes":10,"dateModifiedSeconds":100}""" + "\n",
                "blank-uri" to """{"relativeFolder":"DCIM/Camera","displayName":"A.jpg","uriString":"","sizeBytes":10,"dateModifiedSeconds":100}""" + "\n",
                "blank-line" to "$validLine\n\n$validLine\n",
            )

            for ((id, content) in cases) {
                val file = store.fileFor(id)
                file.parentFile?.mkdirs()
                file.writeText(content)
                assertThrowsLocalBaseline("Expected Fail-Closed for case '$id'") { store.load(id) }
            }

            val dirTarget = store.fileFor("dir-node")
            assertTrue(dirTarget.mkdirs())
            assertThrowsLocalBaseline("Expected Fail-Closed for directory") { store.load("dir-node") }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun legacyTargetsJsonDeserializesWithoutLocalBaselineFields() {
        val legacyJson = """
            [
              {
                "id": "legacy-1",
                "name": "Receiver",
                "lanHost": "192.168.1.20",
                "tailscaleHost": "100.64.0.10",
                "port": 8080,
                "deviceId": "dev-legacy",
                "dayOneModeCompleted": true,
                "selectedFolders": ["DCIM/Camera"],
                "stripMotionPhotoVideo": false,
                "skipRawDng": true,
                "backgroundSyncEnabled": false,
                "lastSyncAt": "2026-01-02T10:00:00Z",
                "lastSyncedCount": 12,
                "lastError": null
              }
            ]
        """.trimIndent()

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val decoded = json.decodeFromString(ListSerializer(Target.serializer()), legacyJson)
        assertEquals(1, decoded.size)
        val target = decoded.single()
        assertEquals("legacy-1", target.id)
        assertTrue(target.dayOneModeCompleted)
        assertFalse(target.usesLocalBaseline)
        assertEquals(0, target.baselineEntryCount)
    }

    private fun assertThrowsLocalBaseline(message: String, block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: LocalBaselineException) {
            threw = true
        }
        assertTrue(message, threw)
    }
}
