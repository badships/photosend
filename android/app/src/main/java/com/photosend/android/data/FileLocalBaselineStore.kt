package com.photosend.android.data

import com.photosend.android.media.MediaPairingEngine
import com.photosend.android.model.LocalBaselineEntry
import com.photosend.android.model.LocalBaselineException
import com.photosend.android.model.LocalBaselineStore
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Fail-Closed, per-target NDJSON [LocalBaselineStore] persisted under `noBackupFilesDir/baselines/`.
 *
 * Each target is stored in its own `<targetId>.ndjson` file with strict path-traversal guards.
 * Writes stage to `<targetId>.ndjson.tmp`, flush + `fsync`, and atomically rename into place.
 */
class FileLocalBaselineStore(
    private val baseDir: File,
) : LocalBaselineStore {

    private val json = Json {
        ignoreUnknownKeys = true
    }
    private val targetLocks = ConcurrentHashMap<String, Any>()

    override fun load(targetId: String): List<LocalBaselineEntry>? {
        val targetFile = resolveTargetFile(targetId)
        synchronized(lockFor(targetId)) {
            if (!targetFile.exists()) {
                return null
            }
            if (!targetFile.isFile) {
                throw LocalBaselineException("Local baseline path is not a regular file for target '$targetId'")
            }
            val entries = ArrayList<LocalBaselineEntry>()
            try {
                targetFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    var lineNumber = 0
                    for (line in lines) {
                        lineNumber += 1
                        if (line.isBlank()) {
                            throw LocalBaselineException(
                                "Corrupted empty line in local baseline for target '$targetId' at line $lineNumber",
                            )
                        }
                        val decoded = try {
                            json.decodeFromString(LocalBaselineEntry.serializer(), line)
                        } catch (e: SerializationException) {
                            throw LocalBaselineException(
                                "Corrupted JSON in local baseline for target '$targetId' at line $lineNumber",
                                cause = e,
                            )
                        } catch (e: IllegalArgumentException) {
                            throw LocalBaselineException(
                                "Invalid record in local baseline for target '$targetId' at line $lineNumber",
                                cause = e,
                            )
                        }
                        entries.add(validateAndNormalizeEntry(decoded, targetId, lineNumber))
                    }
                }
            } catch (e: LocalBaselineException) {
                throw e
            } catch (e: IOException) {
                throw LocalBaselineException(
                    "Unable to read local baseline for target '$targetId'",
                    cause = e,
                )
            } catch (e: SecurityException) {
                throw LocalBaselineException(
                    "Permission denied reading local baseline for target '$targetId'",
                    cause = e,
                )
            }
            return entries
        }
    }

    override fun save(targetId: String, entries: List<LocalBaselineEntry>) {
        val targetFile = resolveTargetFile(targetId)
        val tempFile = tempFileFor(targetFile)
        val normalizedUnique = normalizeAndDeduplicate(entries, targetId)

        synchronized(lockFor(targetId)) {
            if (targetFile.exists() && !targetFile.isFile) {
                throw IOException("Local baseline destination is not a regular file for target '$targetId'")
            }
            val parent = baseDir.absoluteFile
            if (parent.exists() && !parent.isDirectory) {
                throw IOException("Local baseline directory path is not a directory")
            }
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("Failed to create local baseline directory")
            }

            try {
                FileOutputStream(tempFile).use { fos ->
                    val writer = fos.bufferedWriter(Charsets.UTF_8)
                    for (entry in normalizedUnique) {
                        writer.write(json.encodeToString(LocalBaselineEntry.serializer(), entry))
                        writer.newLine()
                    }
                    writer.flush()
                    fos.flush()
                    fos.fd.sync()
                }
                atomicReplace(tempFile, targetFile)
            } catch (e: Exception) {
                cleanupTempFile(tempFile)
                throw e
            }
        }
    }

    override fun delete(targetId: String) {
        val targetFile = resolveTargetFile(targetId)
        val tempFile = tempFileFor(targetFile)
        synchronized(lockFor(targetId)) {
            deleteQuietly(tempFile)
            deleteQuietly(targetFile)
        }
    }

    internal fun fileFor(targetId: String): File = resolveTargetFile(targetId)

    internal fun tempFileForTarget(targetId: String): File = tempFileFor(resolveTargetFile(targetId))

    private fun resolveTargetFile(targetId: String): File {
        if (!VALID_TARGET_ID_REGEX.matches(targetId) || targetId.contains("..")) {
            throw LocalBaselineException("Invalid target ID for local baseline storage")
        }
        val basePath = baseDir.toPath().toAbsolutePath().normalize()
        val resolvedPath = basePath.resolve("$targetId$FILE_EXTENSION").normalize()
        if (resolvedPath.parent != basePath) {
            throw LocalBaselineException("Resolved local baseline path escapes storage directory")
        }
        return resolvedPath.toFile()
    }

    private fun normalizeAndDeduplicate(
        entries: List<LocalBaselineEntry>,
        targetId: String,
    ): List<LocalBaselineEntry> {
        val result = ArrayList<LocalBaselineEntry>(entries.size)
        val seen = HashSet<LocalBaselineEntry>(entries.size)
        entries.forEachIndexed { index, entry ->
            val normalized = validateAndNormalizeEntry(entry, targetId, lineNumber = index + 1)
            if (seen.add(normalized)) {
                result.add(normalized)
            }
        }
        return result
    }

    private fun validateAndNormalizeEntry(
        entry: LocalBaselineEntry,
        targetId: String,
        lineNumber: Int,
    ): LocalBaselineEntry {
        val normalizedFolder = MediaPairingEngine.normalizeRelativeFolder(entry.relativeFolder)
        val displayName = entry.displayName.trim()
        val uriString = entry.uriString.trim()
        if (normalizedFolder.isEmpty()) {
            throw LocalBaselineException(
                "Invalid relativeFolder in local baseline for target '$targetId' at line $lineNumber",
            )
        }
        if (displayName.isEmpty()) {
            throw LocalBaselineException(
                "Invalid displayName in local baseline for target '$targetId' at line $lineNumber",
            )
        }
        if (uriString.isEmpty()) {
            throw LocalBaselineException(
                "Invalid uriString in local baseline for target '$targetId' at line $lineNumber",
            )
        }
        if (entry.sizeBytes <= 0L) {
            throw LocalBaselineException(
                "Invalid sizeBytes in local baseline for target '$targetId' at line $lineNumber",
            )
        }
        if (entry.dateModifiedSeconds < 0L) {
            throw LocalBaselineException(
                "Invalid dateModifiedSeconds in local baseline for target '$targetId' at line $lineNumber",
            )
        }
        return entry.copy(
            relativeFolder = normalizedFolder,
            displayName = displayName,
            uriString = uriString,
        )
    }

    private fun lockFor(targetId: String): Any = targetLocks.computeIfAbsent(targetId) { Any() }

    private fun tempFileFor(targetFile: File): File = File(targetFile.parentFile, "${targetFile.name}.tmp")

    private fun atomicReplace(source: File, target: File) {
        val sourcePath = source.toPath()
        val targetPath = target.toPath()
        try {
            Files.move(
                sourcePath,
                targetPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                sourcePath,
                targetPath,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun cleanupTempFile(tempFile: File) {
        deleteQuietly(tempFile)
    }

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists()) {
                file.delete()
            }
        } catch (_: SecurityException) {
            // Best-effort cleanup only.
        }
    }

    companion object {
        const val DEFAULT_DIR_NAME = "baselines"
        private const val FILE_EXTENSION = ".ndjson"
        private val VALID_TARGET_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    }
}
