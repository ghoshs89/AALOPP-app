package com.puzzlequest.app.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
data class AuthSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochSec: Long,
    val userEmail: String? = null,
)

@Serializable
data class PendingPkce(
    val codeVerifier: String,
    val createdAtMs: Long,
)

interface TokenStore {
    fun loadSession(): AuthSession?
    fun saveSession(session: AuthSession?)
    fun loadPendingPkce(): PendingPkce?
    fun savePendingPkce(pkce: PendingPkce?)
}

class InMemoryTokenStore : TokenStore {
    private var session: AuthSession? = null
    private var pkce: PendingPkce? = null
    override fun loadSession(): AuthSession? = session
    override fun saveSession(session: AuthSession?) {
        this.session = session
    }
    override fun loadPendingPkce(): PendingPkce? = pkce
    override fun savePendingPkce(pkce: PendingPkce?) {
        this.pkce = pkce
    }
}

class SecureTokenStore(context: Context) : TokenStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    override fun loadSession(): AuthSession? {
        val encrypted = prefs.getString(KEY_SESSION, null) ?: return null
        val plain = decrypt(encrypted) ?: return null
        return runCatching { json.decodeFromString<AuthSession>(plain) }.getOrNull()
    }

    @Synchronized
    override fun saveSession(session: AuthSession?) {
        if (session == null) {
            prefs.edit().remove(KEY_SESSION).apply()
            return
        }
        val plain = json.encodeToString(session)
        val encrypted = encrypt(plain)
        prefs.edit().putString(KEY_SESSION, encrypted).apply()
    }

    @Synchronized
    override fun loadPendingPkce(): PendingPkce? {
        val raw = prefs.getString(KEY_PKCE, null) ?: return null
        val plain = decrypt(raw) ?: return null
        return runCatching { json.decodeFromString<PendingPkce>(plain) }.getOrNull()
    }

    @Synchronized
    override fun savePendingPkce(pkce: PendingPkce?) {
        if (pkce == null) {
            prefs.edit().remove(KEY_PKCE).apply()
            return
        }
        val plain = json.encodeToString(pkce)
        prefs.edit().putString(KEY_PKCE, encrypt(plain)).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        return "$FORMAT_PREFIX$ivB64:$ctB64"
    }

    private fun decrypt(encoded: String): String? {
        if (!encoded.startsWith(FORMAT_PREFIX)) return null
        val rest = encoded.removePrefix(FORMAT_PREFIX)
        val parts = rest.split(':')
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    companion object {
        private const val PREFS_NAME = "puzzle_quest_sync_auth"
        private const val KEY_SESSION = "session_v1"
        private const val KEY_PKCE = "pkce_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "puzzle_quest_sync_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_PREFIX = "v1:"
        private const val GCM_TAG_BITS = 128
    }
}
