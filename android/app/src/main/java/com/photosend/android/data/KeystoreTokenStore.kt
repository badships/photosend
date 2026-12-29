package com.photosend.android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.photosend.android.model.TokenStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.tokenDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "photosend_tokens",
)

/**
 * Hardware/OS-backed [TokenStore] encrypting per-target bearer tokens with an
 * AES-256-GCM key held in `AndroidKeyStore` and persisting `iv:ciphertext` (Base64)
 * inside a dedicated Preferences DataStore.
 *
 * Tokens are never logged in plaintext or included in exception messages.
 */
class KeystoreTokenStore(
    private val dataStore: DataStore<Preferences>,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : TokenStore {

    constructor(context: Context) : this(context.applicationContext.tokenDataStore)

    private val keyLock = Any()

    override suspend fun getToken(targetId: String): String? {
        val prefs = dataStore.data
            .catch { cause ->
                if (cause is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw cause
                }
            }
            .first()
        val encoded = prefs[tokenKey(targetId)] ?: return null
        return decrypt(encoded)
    }

    override suspend fun saveToken(targetId: String, token: String) {
        require(targetId.isNotBlank()) { "targetId must not be blank" }
        require(token.isNotEmpty()) { "token must not be empty" }
        val encrypted = encrypt(token)
        dataStore.edit { prefs ->
            prefs[tokenKey(targetId)] = encrypted
        }
    }

    override suspend fun deleteToken(targetId: String) {
        dataStore.edit { prefs ->
            prefs.remove(tokenKey(targetId))
        }
    }

    private fun tokenKey(targetId: String): Preferences.Key<String> {
        return stringPreferencesKey("token_$targetId")
    }

    private fun encrypt(plaintext: String): String {
        val secretKey = getOrCreateSecretKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        return "$ivB64:$ctB64"
    }

    private fun decrypt(encoded: String): String? {
        val sep = encoded.indexOf(':')
        if (sep <= 0 || sep >= encoded.lastIndex) return null
        return try {
            val iv = Base64.decode(encoded.substring(0, sep), Base64.NO_WRAP)
            val ciphertext = Base64.decode(encoded.substring(sep + 1), Base64.NO_WRAP)
            val secretKey = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        synchronized(keyLock) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(keyAlias, null) as? SecretKey
            if (existing != null) {
                return existing
            }
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGenerator.init(spec)
            return keyGenerator.generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "photosend_device_token_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val GCM_TAG_BITS = 128
    }
}
