package com.photosend.android.data

import com.photosend.android.model.MediaProbeCache
import com.photosend.android.model.MediaProbeCacheEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * NDJSON-backed [MediaProbeCache] persisted outside cloud backup (e.g., `noBackupFilesDir`).
 *
 * Updates are merged in memory and appended as single-line NDJSON records. Once redundant lines
 * reach [compactionThreshold], the file is rewritten to a sibling `.tmp` file and atomically moved
 * into place. Corrupted lines and disk I/O errors are tolerated without crashing callers.
 */
class FileMediaProbeCache(
    private val file: File,
    private val compactionThreshold: Int = DEFAULT_COMPACTION_THRESHOLD,
) : MediaProbeCache {

    @Serializable
    private data class CacheRecord(
        val uri: String,
        val entry: MediaProbeCacheEntry,
    )

    private val effectiveCompactionThreshold = compactionThreshold.coerceAtLeast(1)
    private val json = Json {
        ignoreUnknownKeys = true
    }
    private val entries = ConcurrentHashMap<String, MediaProbeCacheEntry>()
    private val writeLock = Any()

    private var totalLines: Int = 0
    private var needsLeadingNewline: Boolean = false

    init {
        loadFromDisk()
    }

    override fun get(
        uriString: String,
        sizeBytes: Long,
        dateModifiedSeconds: Long,
    ): MediaProbeCacheEntry? {
        val entry = entries[uriString] ?: return null
        return if (entry.sizeBytes == sizeBytes && entry.dateModifiedSeconds == dateModifiedSeconds) {
            entry
        } else {
            null
        }
    }

    override fun update(
        uriString: String,
        sizeBytes: Long,
        dateModifiedSeconds: Long,
        transform: (MediaProbeCacheEntry?) -> MediaProbeCacheEntry,
    ): MediaProbeCacheEntry {
        synchronized(writeLock) {
            val existing = entries[uriString]
            val current = existing?.takeIf {
                it.sizeBytes == sizeBytes && it.dateModifiedSeconds == dateModifiedSeconds
            }
            val next = transform(current).copy(
                sizeBytes = sizeBytes,
                dateModifiedSeconds = dateModifiedSeconds,
            )
            entries[uriString] = next
            persistUpdateLocked(uriString, next)
            return next
        }
    }

    private fun loadFromDisk() {
        synchronized(writeLock) {
            if (!file.exists() || !file.isFile) {
                return
            }
            var loadedLines = 0
            try {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        loadedLines += 1
                        if (line.isBlank()) {
                            continue
                        }
                        try {
                            val record = json.decodeFromString(CacheRecord.serializer(), line)
                            if (record.uri.isNotEmpty()) {
                                entries[record.uri] = record.entry
                            }
                        } catch (_: SerializationException) {
                            // Skip corrupted line.
                        } catch (_: IllegalArgumentException) {
                            // Skip malformed line.
                        }
                    }
                }
                needsLeadingNewline = hasMissingTrailingNewline(file)
            } catch (_: IOException) {
                // Keep whatever valid entries were already loaded.
            } catch (_: SecurityException) {
                // Keep whatever valid entries were already loaded.
            }
            totalLines = loadedLines
        }
    }

    private fun persistUpdateLocked(uriString: String, entry: MediaProbeCacheEntry) {
        val redundantAfterAppend = (totalLines + 1 - entries.size).coerceAtLeast(0)
        if (redundantAfterAppend >= effectiveCompactionThreshold) {
            compactLocked()
            return
        }
        if (appendLineLocked(uriString, entry)) {
            totalLines += 1
        }
    }

    private fun appendLineLocked(uriString: String, entry: MediaProbeCacheEntry): Boolean {
        return try {
            val parent = file.absoluteFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val prefix = if (needsLeadingNewline) "\n" else ""
            val bytes = (prefix + encodeRecord(uriString, entry) + "\n").toByteArray(Charsets.UTF_8)
            FileOutputStream(file, true).use { fos ->
                fos.write(bytes)
                fos.flush()
            }
            needsLeadingNewline = false
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun compactLocked(): Boolean {
        val tempFile = tempFileFor(file)
        return try {
            val parent = tempFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            FileOutputStream(tempFile).use { fos ->
                val writer = fos.bufferedWriter(Charsets.UTF_8)
                for ((uri, entry) in entries) {
                    writer.write(encodeRecord(uri, entry))
                    writer.newLine()
                }
                writer.flush()
                fos.fd.sync()
            }
            atomicReplace(tempFile, file)
            totalLines = entries.size
            needsLeadingNewline = false
            true
        } catch (_: IOException) {
            cleanupTempFile(tempFile)
            false
        } catch (_: SecurityException) {
            cleanupTempFile(tempFile)
            false
        } catch (_: UnsupportedOperationException) {
            cleanupTempFile(tempFile)
            false
        }
    }

    private fun encodeRecord(uriString: String, entry: MediaProbeCacheEntry): String {
        return json.encodeToString(
            CacheRecord.serializer(),
            CacheRecord(uri = uriString, entry = entry),
        )
    }

    private fun hasMissingTrailingNewline(target: File): Boolean {
        val length = target.length()
        if (length <= 0L) {
            return false
        }
        return RandomAccessFile(target, "r").use { raf ->
            raf.seek(length - 1L)
            raf.read() != '\n'.code
        }
    }

    private fun tempFileFor(target: File): File {
        val parent = target.absoluteFile.parentFile
        return if (parent != null) {
            File(parent, "${target.name}.tmp")
        } else {
            File("${target.name}.tmp")
        }
    }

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
        try {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        } catch (_: SecurityException) {
            // Best-effort cleanup only.
        }
    }

    companion object {
        const val DEFAULT_FILE_NAME = "media_probe_cache.ndjson"
        const val DEFAULT_COMPACTION_THRESHOLD = 512
    }
}
