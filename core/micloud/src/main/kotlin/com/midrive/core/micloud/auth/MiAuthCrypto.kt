package com.midrive.core.micloud.auth

import com.midrive.core.micloud.internal.toLowerHex
import java.security.KeyFactory
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Implements Xiaomi Account SMS login encryption for `POST /pass/sendServiceLoginTicket`
 * per live-verified API spec §2.7:
 *
 * - `K` = 16 random chars from `A-Za-z0-9!@#$%^&*`
 * - `user` = Base64(AES-128-CBC(phone, key = UTF-8(K), iv = "0102030405060708", PKCS5Padding))
 * - `EUI` = Base64(RSA/ECB/PKCS1Padding(XIAOMI_PUBLIC_KEY, UTF-8(Base64(K)))) + "." + Base64("user")
 */
object MiAuthCrypto {

    internal const val KEY_CHARSET: String =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!@#\$%^&*"
    internal const val KEY_LENGTH: Int = 16
    internal const val AES_IV_STRING: String = "0102030405060708"

    /** Public 1024-bit X.509 SubjectPublicKeyInfo RSA key from account.xiaomi.com frontend. */
    internal const val XIAOMI_PUBLIC_KEY_BASE64: String =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQCYEVrK/4Mahiv0pUJgTybx4J9P5dUT/Y0PuwMbk+gMU+jrZnBiXGv6/hCH1avIhoBcE535F8nJQQN3UavZdFkYidsoXuEnat3+eVTp3FslyhRwIBDF09v4vDhRtxFOT+R7uH7h/mzmyA2/+lfIMWGIrffXprYizbV76+YQKhoqFQIDAQAB"

    private val aesIvBytes: ByteArray = AES_IV_STRING.toByteArray(Charsets.UTF_8)
    private val encryptedFieldsBase64: String =
        Base64.getEncoder().encodeToString("user".toByteArray(Charsets.UTF_8))
    private val secureRandom: SecureRandom = SecureRandom()

    private val xiaomiPublicKey: PublicKey by lazy {
        val derBytes = Base64.getDecoder().decode(XIAOMI_PUBLIC_KEY_BASE64)
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(derBytes))
    }

    /** Generates a 16-character random AES key from `A-Za-z0-9!@#$%^&*`. */
    fun generateRandomKey(): String {
        val sb = StringBuilder(KEY_LENGTH)
        repeat(KEY_LENGTH) {
            sb.append(KEY_CHARSET[secureRandom.nextInt(KEY_CHARSET.length)])
        }
        return sb.toString()
    }

    /** Generates a persistent client deviceId in Xiaomi's `wb_<uuid>` format. */
    fun generateDeviceId(): String = "wb_${UUID.randomUUID()}"

    /** Generates a persistent random 32-character lowercase hex deviceFingerprint. */
    fun generateDeviceFingerprint(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.toLowerHex()
    }

    /**
     * Encrypts [phone11] and produces the `(encryptedUser, euiHeader)` pair required by
     * `POST https://account.xiaomi.com/pass/sendServiceLoginTicket`.
     *
     * @param phone11 11-digit mainland China phone number (without `+86`).
     * @param keyOverride Optional deterministic 16-byte ASCII key for testing.
     */
    fun encryptPhoneForSms(
        phone11: String,
        keyOverride: String? = null,
    ): Pair<String, String> {
        require(phone11.isNotBlank()) { "手机号不能为空" }
        val key = keyOverride ?: generateRandomKey()
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        require(keyBytes.size == KEY_LENGTH) {
            "AES-128 key must be exactly $KEY_LENGTH UTF-8 bytes, got ${keyBytes.size}"
        }

        val aesCipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        aesCipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            IvParameterSpec(aesIvBytes),
        )
        val encryptedUserBytes = aesCipher.doFinal(phone11.toByteArray(Charsets.UTF_8))
        val encryptedUser = Base64.getEncoder().encodeToString(encryptedUserBytes)

        val keyBase64Bytes = Base64.getEncoder().encode(keyBytes)
        val rsaCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsaCipher.init(Cipher.ENCRYPT_MODE, xiaomiPublicKey)
        val encryptedKeyBytes = rsaCipher.doFinal(keyBase64Bytes)
        val encryptedKeyBase64 = Base64.getEncoder().encodeToString(encryptedKeyBytes)

        val euiHeader = "$encryptedKeyBase64.$encryptedFieldsBase64"
        return encryptedUser to euiHeader
    }
}
