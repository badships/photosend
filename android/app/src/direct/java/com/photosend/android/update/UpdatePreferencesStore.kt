package com.photosend.android.update

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import java.io.IOException

private val Context.updatePreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "photosend_updates",
)

interface UpdatePreferencesStore {
    suspend fun getLastCheckEpochMs(): Long?
    suspend fun setLastCheckEpochMs(epochMs: Long)
    suspend fun getDismissedVersion(): String?
    suspend fun setDismissedVersion(version: String?)
}

class DataStoreUpdatePreferencesStore(
    private val dataStore: DataStore<Preferences>,
) : UpdatePreferencesStore {

    constructor(context: Context) : this(context.applicationContext.updatePreferencesDataStore)

    override suspend fun getLastCheckEpochMs(): Long? {
        return readPreferences()[LAST_CHECK_KEY]
    }

    override suspend fun setLastCheckEpochMs(epochMs: Long) {
        dataStore.edit { prefs ->
            prefs[LAST_CHECK_KEY] = epochMs
        }
    }

    override suspend fun getDismissedVersion(): String? {
        return readPreferences()[DISMISSED_VERSION_KEY]?.takeIf { it.isNotBlank() }
    }

    override suspend fun setDismissedVersion(version: String?) {
        dataStore.edit { prefs ->
            if (version.isNullOrBlank()) {
                prefs.remove(DISMISSED_VERSION_KEY)
            } else {
                prefs[DISMISSED_VERSION_KEY] = version
            }
        }
    }

    private suspend fun readPreferences(): Preferences {
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw cause
                }
            }
            .first()
    }

    companion object {
        private val LAST_CHECK_KEY = longPreferencesKey("last_update_check_epoch_ms")
        private val DISMISSED_VERSION_KEY = stringPreferencesKey("dismissed_version")
    }
}
