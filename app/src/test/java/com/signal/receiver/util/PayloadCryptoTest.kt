package com.signal.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * v1.18.0 (audit D6): unit tests for the media envelope encryption.
 * PayloadCrypto is pure JVM since v1.18.0 (java.util.Base64 instead of
 * android.util.Base64), so these run without Robolectric.
 */
class PayloadCryptoTest {

    private val keyA = PayloadCrypto.deriveKeyFromPassword("correct horse battery staple")
    private val keyB = PayloadCrypto.deriveKeyFromPassword("correct horse battery staplE")

    @Test
    fun `derivation is deterministic for the same password`() {
        val a1 = PayloadCrypto.deriveKeyFromPassword("alpha-pass-123")
        val a2 = PayloadCrypto.deriveKeyFromPassword("alpha-pass-123")
        assertTrue(java.util.Arrays.equals(a1, a2))
        assertEquals(32, a1.size) // 256-bit key
    }

    @Test
    fun `derivation differs for different passwords`() {
        val b = PayloadCrypto.deriveKeyFromPassword("beta-pass-456")
        assertFalse(java.util.Arrays.equals(keyA, b))
    }

    @Test
    fun `enc2 round trip with the derived key`() {
        PayloadCrypto.setDerivedKey(keyA)
        val plain = "hello media".toByteArray()
        val payload = PayloadCrypto.encryptToPayload(plain)
        assertTrue(payload.startsWith("enc2:"))
        val back = PayloadCrypto.decodePayload(payload)
        assertNotNull(back)
        assertTrue(java.util.Arrays.equals(plain, back))
        PayloadCrypto.setDerivedKey(null)
    }

    @Test
    fun `a different password cannot decrypt enc2`() {
        PayloadCrypto.setDerivedKey(keyA)
        val payload = PayloadCrypto.encryptToPayload("secret photo bytes".toByteArray())
        PayloadCrypto.setDerivedKey(keyB) // wrong password
        val back = PayloadCrypto.decodePayload(payload)
        // The envelope refuses (GCM auth fails) — no plaintext leak.
        assertNull(back)
        PayloadCrypto.setDerivedKey(null)
    }

    @Test
    fun `encryption without a key produces the legacy enc1 format`() {
        PayloadCrypto.setDerivedKey(null)
        val plain = "legacy era".toByteArray()
        val payload = PayloadCrypto.encryptToPayload(plain)
        assertTrue(payload.startsWith("enc1:"))
        assertNotNull(PayloadCrypto.decodePayload(payload))
    }

    @Test
    fun `legacy enc1 payloads still decode with the static key`() {
        PayloadCrypto.setDerivedKey(null)
        val payload = PayloadCrypto.encryptToPayload("old era media".toByteArray())
        assertTrue(payload.startsWith("enc1:"))
        val back = PayloadCrypto.decodePayload(payload)
        assertNotNull(back)
        assertEquals("old era media", String(back!!))
    }

    @Test
    fun `plain base64 legacy payloads still decode`() {
        val legacy = Base64.getEncoder().encodeToString("pre-v1.5.2 audio".toByteArray())
        val back = PayloadCrypto.decodePayload(legacy)
        assertNotNull(back)
        assertEquals("pre-v1.5.2 audio", String(back!!))
    }

    @Test
    fun `garbage returns null instead of throwing`() {
        assertNull(PayloadCrypto.decodePayload("enc2:not-base64!!"))
        assertNull(PayloadCrypto.decodePayload("enc1:$$$"))
        assertNull(PayloadCrypto.decodePayload(null))
        assertNull(PayloadCrypto.decodePayload(""))
    }

    @Test
    fun `two encryptions of the same plaintext differ (random IV)`() {
        PayloadCrypto.setDerivedKey(keyA)
        val p1 = PayloadCrypto.encryptToPayload("x".toByteArray())
        val p2 = PayloadCrypto.encryptToPayload("x".toByteArray())
        assertFalse(p1 == p2)
        PayloadCrypto.setDerivedKey(null)
    }
}
