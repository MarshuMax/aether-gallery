package com.midrive.gallery.data.auth

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.midrive.core.micloud.model.MiAuthSession
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore (AES-256-GCM) backed storage for [MiAuthSession] and stable device identifiers.
 *
 * Security invariants:
 * - Master key lives inside `AndroidKeyStore` under alias [KEY_ALIAS] and never leaves Keystore.
 * - Sensitive tokens (`passToken`, `serviceToken`, `slh`, `ph`) are NEVER logged.
 * - Corrupted or invalidated ciphertext fails closed (clears ciphertext and returns `null`).
 */
class SecureTokenStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    fun getOrCreateDeviceId(): String = synchronized(lock) {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) {
            return existing
        }
        val created = "wb_${UUID.randomUUID()}"
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        created
    }

    fun getOrCreateDeviceFingerprint(): String = synchronized(lock) {
        val existing = prefs.getString(KEY_DEVICE_FINGERPRINT, null)
        if (!existing.isNullOrBlank() && existing.length == 32) {
            return existing
        }
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val hex = buildString(32) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
        prefs.edit().putString(KEY_DEVICE_FINGERPRINT, hex).apply()
        hex
    }

    fun saveSession(session: MiAuthSession) = synchronized(lock) {
        val plainJson = json.encodeToString(MiAuthSession.serializer(), session)
        val encrypted = encrypt(plainJson.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(KEY_ENCRYPTED_SESSION, encrypted).apply()
    }

    fun loadSession(): MiAuthSession? = synchronized(lock) {
        val payload = prefs.getString(KEY_ENCRYPTED_SESSION, null) ?: return null
        return try {
            val plainBytes = decrypt(payload)
            json.decodeFromString(MiAuthSession.serializer(), plainBytes.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            // Fail closed on keystore invalidation or corrupt payload without logging secrets.
            prefs.edit().remove(KEY_ENCRYPTED_SESSION).apply()
            null
        }
    }

    fun clearSession() = synchronized(lock) {
        prefs.edit().remove(KEY_ENCRYPTED_SESSION).apply()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingEntry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existingEntry != null) {
            return existingEntry.secretKey
        }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun regenerateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        runCatching {
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encrypt(plainBytes: ByteArray): String {
        val secretKey = try {
            getOrCreateSecretKey()
        } catch (_: Exception) {
            regenerateSecretKey()
        }
        return try {
            encryptWithKey(secretKey, plainBytes)
        } catch (_: Exception) {
            // Keystore key may have been invalidated by OS/lock-screen change: regenerate once and retry.
            encryptWithKey(regenerateSecretKey(), plainBytes)
        }
    }

    private fun encryptWithKey(secretKey: SecretKey, plainBytes: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainBytes)
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val dataB64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        return "$ivB64$PAYLOAD_DELIMITER$dataB64"
    }

    private fun decrypt(payload: String): ByteArray {
        val delimiterIndex = payload.indexOf(PAYLOAD_DELIMITER)
        require(delimiterIndex > 0 && delimiterIndex < payload.length - 1) {
            "Malformed encrypted session payload"
        }
        val iv = Base64.decode(payload.substring(0, delimiterIndex), Base64.NO_WRAP)
        val cipherBytes = Base64.decode(payload.substring(delimiterIndex + 1), Base64.NO_WRAP)
        val secretKey = getOrCreateSecretKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(cipherBytes)
    }

    companion object {
        private const val PREFS_NAME = "midrive_secure_token_store"
        private const val KEY_ALIAS = "midrive_gallery_session_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PAYLOAD_DELIMITER = ':'

        private const val KEY_ENCRYPTED_SESSION = "encrypted_session_v1"
        private const val KEY_DEVICE_ID = "stable_device_id"
        private const val KEY_DEVICE_FINGERPRINT = "stable_device_fingerprint"
        private const val HEX_CHARS = "0123456789abcdef"
    }
}
