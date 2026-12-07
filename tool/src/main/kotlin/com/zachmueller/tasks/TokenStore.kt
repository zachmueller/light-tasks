package com.zachmueller.tasks

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.first

private const val TAG = "TokenStore"

/** Turns the token into what's written to disk and back. Swapped for a fake in tests (no Keystore on the JVM). */
internal interface TokenCipher {
    fun encrypt(plaintext: String): String

    /** Throws if [stored] can't be decrypted (e.g. the Keystore key is gone). */
    fun decrypt(stored: String): String
}

/**
 * AES-256-GCM with a key that lives in the Android Keystore and can't be read out of it, the same
 * approach as the SDK's authenticator example (`TotpKeystore` / `TotpSecretCipher`). A copy of the
 * tool's files taken off the phone is useless without the key. Stored as Base64 of IV + ciphertext.
 */
internal class KeystoreTokenCipher(private val keyAlias: String = KEY_ALIAS) : TokenCipher {
    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + ciphertext)
    }

    override fun decrypt(stored: String): String {
        val blob = Base64.getDecoder().decode(stored)
        require(blob.size > GCM_IV_LENGTH) { "stored token is too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            existingKey() ?: error("token key '$keyAlias' is missing"),
            GCMParameterSpec(GCM_TAG_LENGTH_BITS, blob, 0, GCM_IV_LENGTH),
        )
        val plaintext = cipher.doFinal(blob, GCM_IV_LENGTH, blob.size - GCM_IV_LENGTH)
        return String(plaintext, StandardCharsets.UTF_8)
    }

    private fun existingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    // locked so the UI and a background job can't both create one, the second replacing the first
    private fun key(): SecretKey = synchronized(KEY_LOCK) {
        existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    // no user-auth or unlocked-device requirement: background sync runs while locked
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        const val KEY_ALIAS = "todoist_token_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private val KEY_LOCK = Any()
    }
}

/**
 * The one place the Todoist token is read and written. It's kept encrypted under
 * [TodoistPreferences.API_TOKEN_ENCRYPTED]; a plaintext token saved by an older version
 * ([TodoistPreferences.API_TOKEN]) is encrypted and the plaintext removed the first time it's read.
 */
class TokenStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val warn: (String, Throwable) -> Unit = { message, error -> Log.w(TAG, message, error) },
) {
    constructor(dataStore: DataStore<Preferences>) : this(dataStore, KeystoreTokenCipher())

    /**
     * The saved token, or null if there's none or it can't be decrypted (the home screen then asks
     * for it; saving a new one replaces the undecryptable copy).
     */
    suspend fun read(): String? {
        val prefs = runCatching { dataStore.data.first() }.getOrNull() ?: return null
        val legacy = prefs[TodoistPreferences.API_TOKEN]
        if (legacy != null) {
            runCatching { encryptLegacy() }.onFailure { warn("couldn't encrypt the saved token", it) }
            // if that failed, keep using it this session; it's retried on the next read
            if (prefs[TodoistPreferences.API_TOKEN_ENCRYPTED] == null) return legacy.takeIf { it.isNotBlank() }
        }
        val stored = prefs[TodoistPreferences.API_TOKEN_ENCRYPTED] ?: return null
        return runCatching { cipher.decrypt(stored) }
            .onFailure { warn("couldn't decrypt the saved token", it) }
            .getOrNull()?.takeIf { it.isNotBlank() }
    }

    // one transaction, so it can't overwrite a token saved meanwhile (e.g. by the UI while a job reads)
    private suspend fun encryptLegacy() {
        dataStore.edit { prefs ->
            val plaintext = prefs[TodoistPreferences.API_TOKEN] ?: return@edit
            if (prefs[TodoistPreferences.API_TOKEN_ENCRYPTED] == null && plaintext.isNotBlank()) {
                prefs[TodoistPreferences.API_TOKEN_ENCRYPTED] = cipher.encrypt(plaintext)
            }
            prefs.remove(TodoistPreferences.API_TOKEN)
        }
    }

    /** Saves [token] encrypted (and drops any plaintext copy); a blank token clears it. Throws if encryption fails. */
    suspend fun save(token: String) {
        if (token.isBlank()) return clear()
        val stored = cipher.encrypt(token)
        dataStore.edit { prefs ->
            prefs[TodoistPreferences.API_TOKEN_ENCRYPTED] = stored
            prefs.remove(TodoistPreferences.API_TOKEN)
        }
    }

    suspend fun clear() {
        runCatching {
            dataStore.edit { prefs ->
                prefs.remove(TodoistPreferences.API_TOKEN_ENCRYPTED)
                prefs.remove(TodoistPreferences.API_TOKEN)
            }
        }
    }
}
