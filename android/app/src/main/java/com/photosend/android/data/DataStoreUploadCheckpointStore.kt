package com.photosend.android.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.photosend.android.model.UploadCheckpoint
import com.photosend.android.model.UploadCheckpointStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.IOException

private val Context.checkpointsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "photosend_upload_checkpoints",
)

/**
 * Preferences DataStore-backed [UploadCheckpointStore] partitioning checkpoints
 * per `targetId` as JSON maps (`originalSha256 -> UploadCheckpoint`).
 */
class DataStoreUploadCheckpointStore(
    private val dataStore: DataStore<Preferences>,
) : UploadCheckpointStore {

    constructor(context: Context) : this(context.applicationContext.checkpointsDataStore)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mapSerializer = MapSerializer(String.serializer(), UploadCheckpoint.serializer())
    private val writeMutex = Mutex()

    override suspend fun get(targetId: String, originalSha256: String): UploadCheckpoint? {
        val prefs = dataStore.data
            .catch { cause ->
                if (cause is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw cause
                }
            }
            .first()
        return decodeMap(prefs[targetKey(targetId)])[originalSha256]
    }

    override suspend fun save(targetId: String, checkpoint: UploadCheckpoint) {
        writeMutex.withLock {
            dataStore.edit { prefs ->
                val key = targetKey(targetId)
                val updated = decodeMap(prefs[key]).toMutableMap().apply {
                    put(checkpoint.originalSha256, checkpoint)
                }
                prefs[key] = json.encodeToString(mapSerializer, updated)
            }
        }
    }

    override suspend fun remove(targetId: String, originalSha256: String) {
        writeMutex.withLock {
            dataStore.edit { prefs ->
                val key = targetKey(targetId)
                val current = decodeMap(prefs[key])
                if (!current.containsKey(originalSha256)) return@edit
                val updated = current.toMutableMap().apply {
                    remove(originalSha256)
                }
                if (updated.isEmpty()) {
                    prefs.remove(key)
                } else {
                    prefs[key] = json.encodeToString(mapSerializer, updated)
                }
            }
        }
    }

    override suspend fun clearForTarget(targetId: String) {
        writeMutex.withLock {
            dataStore.edit { prefs ->
                prefs.remove(targetKey(targetId))
            }
        }
    }

    private fun targetKey(targetId: String): Preferences.Key<String> {
        return stringPreferencesKey("cp_$targetId")
    }

    private fun decodeMap(raw: String?): Map<String, UploadCheckpoint> {
        if (raw.isNullOrEmpty()) return emptyMap()
        return try {
            json.decodeFromString(mapSerializer, raw)
        } catch (_: Exception) {
            emptyMap()
        }
    }
}
