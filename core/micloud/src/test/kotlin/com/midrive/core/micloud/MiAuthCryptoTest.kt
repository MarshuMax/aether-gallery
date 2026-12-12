package com.midrive.core.micloud

import com.midrive.core.micloud.auth.MiAuthCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class MiAuthCryptoTest {

    @Test
    fun `encryptPhoneForSms encrypts phone with AES-128-CBC and builds valid EUI header`() {
        val phone = "13800138000"
        val keyOverride = "AbCd1234!@#\$5678"

        val (encryptedUser, euiHeader) = MiAuthCrypto.encryptPhoneForSms(
            phone11 = phone,
            keyOverride = keyOverride,
        )

        // Verify AES-128-CBC ciphertext decrypts back to exact phone number
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyOverride.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec("0102030405060708".toByteArray(Charsets.UTF_8)),
        )
        val decrypted = String(cipher.doFinal(Base64.getDecoder().decode(encryptedUser)), Charsets.UTF_8)
        assertEquals(phone, decrypted)

        // Verify EUI structure: Base64(RSA-PKCS1v1.5(Base64(K))) + "." + Base64("user")
        val parts = euiHeader.split('.')
        assertEquals(2, parts.size)
        assertEquals("dXNlcg==", parts[1])

        // 1024-bit RSA output must be exactly 128 bytes
        val rsaCipherBytes = Base64.getDecoder().decode(parts[0])
        assertEquals(128, rsaCipherBytes.size)
    }

    @Test
    fun `encryptPhoneForSms uses randomized PKCS1v15 RSA padding while AES stays deterministic for same key`() {
        val phone = "13912345678"
        val keyOverride = "QwEr5678%^&*9012"

        val (user1, eui1) = MiAuthCrypto.encryptPhoneForSms(phone, keyOverride)
        val (user2, eui2) = MiAuthCrypto.encryptPhoneForSms(phone, keyOverride)

        assertEquals(user1, user2)
        assertNotEquals(eui1, eui2)
        assertTrue(eui1.endsWith(".dXNlcg=="))
        assertTrue(eui2.endsWith(".dXNlcg=="))
    }

    @Test
    fun `generateRandomKey uses only allowed Xiaomi charset and length 16`() {
        val allowed = MiAuthCrypto.KEY_CHARSET.toSet()
        repeat(50) {
            val key = MiAuthCrypto.generateRandomKey()
            assertEquals(16, key.length)
            assertEquals(16, key.toByteArray(Charsets.UTF_8).size)
            assertTrue("Key contains unexpected char: $key", key.all { it in allowed })
        }
    }

    @Test
    fun `generateDeviceId and generateDeviceFingerprint match Xiaomi client format`() {
        val deviceId = MiAuthCrypto.generateDeviceId()
        assertTrue(deviceId.startsWith("wb_"))
        assertTrue(deviceId.length > 10)

        val fp = MiAuthCrypto.generateDeviceFingerprint()
        assertEquals(32, fp.length)
        assertTrue(fp.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test(expected = IllegalArgumentException::class)
    fun `encryptPhoneForSms rejects blank phone`() {
        MiAuthCrypto.encryptPhoneForSms("   ")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `encryptPhoneForSms rejects non-16-byte keyOverride`() {
        MiAuthCrypto.encryptPhoneForSms("13800138000", keyOverride = "short_key")
    }
}
