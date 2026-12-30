package com.photosend.android.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.photosend.android.model.ClientDeviceIdStore
import com.photosend.android.model.Target
import com.photosend.android.model.TargetRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.UUID

private val Context.targetsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "photosend_targets",
)

/**
 * Multi-target [TargetRepository] backed by Preferences DataStore with JSON serialization.
 * Each target is keyed and updated independently by [Target.id].
 */
class DataStoreTargetRepository(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val deviceIdProvider: () -> String = { UUID.randomUUID().toString() },
) : TargetRepository, ClientDeviceIdStore {

    constructor(context: Context) : this(context.applicationContext.targetsDataStore)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val listSerializer = ListSerializer(Target.serializer())
    private val writeMutex = Mutex()

    private val _targets = MutableStateFlow<List<Target>>(emptyList())
    override val targets: StateFlow<List<Target>> = _targets.asStateFlow()

    private val _targetsLoaded = MutableStateFlow(false)
    override val targetsLoaded: StateFlow<Boolean> = _targetsLoaded.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { cause ->
                    if (cause is IOException) {
                        emit(emptyPreferences())
                    } else {
                        throw cause
                    }
                }
                .collect { prefs ->
                    _targets.value = decodeTargets(prefs)
                    _targetsLoaded.value = true
                }
        }
    }

    override suspend fun getOrCreateClientDeviceId(): String {
        return writeMutex.withLock {
            var resolvedId = ""
            dataStore.edit { prefs ->
                val existing = prefs[CLIENT_DEVICE_ID_KEY]?.trim().orEmpty()
                if (existing.isNotEmpty()) {
                    resolvedId = existing
                    return@edit
                }
                val legacyId = decodeTargets(prefs)
                    .firstOrNull { it.deviceId.trim().isNotEmpty() }
                    ?.deviceId
                    ?.trim()
                    .orEmpty()
                val chosen = if (legacyId.isNotEmpty()) {
                    legacyId
                } else {
                    deviceIdProvider().trim().ifEmpty { UUID.randomUUID().toString() }
                }
                prefs[CLIENT_DEVICE_ID_KEY] = chosen
                resolvedId = chosen
            }
            resolvedId
        }
    }

    override suspend fun listTargets(): List<Target> {
        return writeMutex.withLock {
            val current = readTargetsFromStore()
            _targets.value = current
            _targetsLoaded.value = true
            current
        }
    }

    override suspend fun getTarget(targetId: String): Target? {
        return writeMutex.withLock {
            val current = readTargetsFromStore()
            _targets.value = current
            _targetsLoaded.value = true
            current.firstOrNull { it.id == targetId }
        }
    }

    override suspend fun upsertTarget(target: Target) {
        writeMutex.withLock {
            var updated: List<Target> = emptyList()
            dataStore.edit { prefs ->
                val current = decodeTargets(prefs)
                val index = current.indexOfFirst { it.id == target.id }
                updated = if (index >= 0) {
                    current.toMutableList().apply { set(index, target) }
                } else {
                    current + target
                }
                prefs[TARGETS_KEY] = json.encodeToString(listSerializer, updated)
            }
            _targets.value = updated
            _targetsLoaded.value = true
        }
    }

    override suspend fun updateTarget(
        targetId: String,
        transform: (Target) -> Target,
    ): Target? {
        return writeMutex.withLock {
            var result: Target? = null
            var updated: List<Target>? = null
            dataStore.edit { prefs ->
                val current = decodeTargets(prefs)
                val index = current.indexOfFirst { it.id == targetId }
                if (index >= 0) {
                    val transformed = transform(current[index]).copy(id = targetId)
                    val list = current.toMutableList().apply { set(index, transformed) }
                    prefs[TARGETS_KEY] = json.encodeToString(listSerializer, list)
                    result = transformed
                    updated = list
                }
            }
            if (updated != null) {
                _targets.value = updated!!
            }
            _targetsLoaded.value = true
            result
        }
    }

    override suspend fun deleteTarget(targetId: String) {
        writeMutex.withLock {
            var updated: List<Target>? = null
            dataStore.edit { prefs ->
                val current = decodeTargets(prefs)
                val filtered = current.filterNot { it.id == targetId }
                if (filtered.size != current.size) {
                    prefs[TARGETS_KEY] = json.encodeToString(listSerializer, filtered)
                    updated = filtered
                }
            }
            if (updated != null) {
                _targets.value = updated!!
            }
            _targetsLoaded.value = true
        }
    }

    private suspend fun readTargetsFromStore(): List<Target> {
        val prefs = dataStore.data
            .catch { cause ->
                if (cause is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw cause
                }
            }
            .first()
        return decodeTargets(prefs)
    }

    private fun decodeTargets(prefs: Preferences): List<Target> {
        val raw = prefs[TARGETS_KEY] ?: return emptyList()
        return try {
            json.decodeFromString(listSerializer, raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private val TARGETS_KEY = stringPreferencesKey("targets_json")
        private val CLIENT_DEVICE_ID_KEY = stringPreferencesKey("client_device_id")
    }
}
