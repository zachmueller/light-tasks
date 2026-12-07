package com.zachmueller.tasks

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TokenStoreTest {
    private class MemoryDataStore : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    /** Reversible stand-in for the Keystore cipher; either direction can be made to fail. */
    private class FakeCipher : TokenCipher {
        var failEncrypt = false
        var failDecrypt = false

        override fun encrypt(plaintext: String): String {
            if (failEncrypt) error("keystore unavailable")
            return "sealed:" + plaintext.reversed()
        }

        override fun decrypt(stored: String): String {
            if (failDecrypt || !stored.startsWith("sealed:")) error("bad tag")
            return stored.removePrefix("sealed:").reversed()
        }
    }

    private val dataStore = MemoryDataStore()
    private val cipher = FakeCipher()
    private val warnings = mutableListOf<String>()
    private val store = TokenStore(dataStore, cipher) { message, _ -> warnings += message }

    private val prefs get() = dataStore.state.value

    private fun putLegacy(token: String) = runBlocking {
        dataStore.edit { it[TodoistPreferences.API_TOKEN] = token }
    }

    @Test
    fun `nothing saved reads as no token`() = runBlocking {
        assertNull(store.read())
    }

    @Test
    fun `save keeps only the encrypted form and reads it back`() = runBlocking {
        store.save("abc123")

        assertEquals("abc123", store.read())
        assertNull(prefs[TodoistPreferences.API_TOKEN])
        val stored = assertNotNull(prefs[TodoistPreferences.API_TOKEN_ENCRYPTED])
        assertFalse("abc123" in stored)
    }

    @Test
    fun `a plaintext token from an older version is encrypted and removed on first read`() = runBlocking {
        putLegacy("abc123")

        assertEquals("abc123", store.read())
        assertNull(prefs[TodoistPreferences.API_TOKEN])
        assertEquals("sealed:321cba", prefs[TodoistPreferences.API_TOKEN_ENCRYPTED])
        assertEquals("abc123", store.read())
    }

    @Test
    fun `if encrypting the old token fails it is still used and kept for the next try`() = runBlocking {
        putLegacy("abc123")
        cipher.failEncrypt = true

        assertEquals("abc123", store.read())
        assertEquals("abc123", prefs[TodoistPreferences.API_TOKEN])
        assertNull(prefs[TodoistPreferences.API_TOKEN_ENCRYPTED])
        assertEquals(1, warnings.size)

        cipher.failEncrypt = false
        assertEquals("abc123", store.read())
        assertNull(prefs[TodoistPreferences.API_TOKEN])
    }

    @Test
    fun `a plaintext copy next to an encrypted token is dropped and the encrypted one wins`() = runBlocking {
        store.save("new-token")
        putLegacy("old-token")

        assertEquals("new-token", store.read())
        assertNull(prefs[TodoistPreferences.API_TOKEN])
    }

    @Test
    fun `an undecryptable token reads as none but isn't deleted`() = runBlocking {
        store.save("abc123")
        cipher.failDecrypt = true

        assertNull(store.read())
        assertNotNull(prefs[TodoistPreferences.API_TOKEN_ENCRYPTED])
        assertEquals(1, warnings.size)

        // a transient Keystore failure: the token is back once it decrypts again
        cipher.failDecrypt = false
        assertEquals("abc123", store.read())
    }

    @Test
    fun `saving a new token replaces an undecryptable one`() = runBlocking {
        dataStore.edit { it[TodoistPreferences.API_TOKEN_ENCRYPTED] = "garbage" }

        assertNull(store.read())
        store.save("fresh")
        assertEquals("fresh", store.read())
    }

    @Test
    fun `saving blank or clearing removes both forms`() = runBlocking {
        store.save("abc123")
        putLegacy("old")

        store.save("  ")

        assertNull(prefs[TodoistPreferences.API_TOKEN])
        assertNull(prefs[TodoistPreferences.API_TOKEN_ENCRYPTED])
        assertNull(store.read())
    }

    @Test
    fun `a failed save throws and leaves the old token in place`() = runBlocking {
        store.save("abc123")
        cipher.failEncrypt = true

        assertTrue(runCatching { store.save("other") }.isFailure)
        assertEquals("abc123", store.read())
    }
}
