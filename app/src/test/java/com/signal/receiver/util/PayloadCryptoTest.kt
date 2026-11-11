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

    // ------------------------------------------------------------------
    // v1.23.33 (audit M-59): the CURRENT format (enc3, live since v1.21.0)
    // finally has tests — every prior case pinned enc2/enc1/plain only, so
    // a regression in the server-key path would have shipped silently.
    // ------------------------------------------------------------------

    @org.junit.After
    fun resetKeysAfterEach() {
        PayloadCrypto.resetForTest()
    }

    private val kidRaw = ByteArray(32) { (it + 1).toByte() }
    private val otherRaw = ByteArray(32) { (it + 101).toByte() }
    private val kidKeyId = "dev_KID01#aa11bb22"
    private val otherKeyId = "dev_OWNR2#cc33dd44"

    @Test
    fun `enc3 round trip with this device's server key`() {
        PayloadCrypto.setPrimaryServerKey(kidKeyId, kidRaw)
        assertTrue(PayloadCrypto.hasV3Key())
        assertEquals(kidKeyId, PayloadCrypto.primaryKeyId())
        val plain = "enc3 media bytes".toByteArray()
        val payload = PayloadCrypto.encryptToPayload(plain)
        assertTrue("payload=$payload", payload.startsWith("enc3:$kidKeyId:"))
        val decoded = PayloadCrypto.decodePayload(payload)
        assertNotNull(decoded)
        assertTrue(java.util.Arrays.equals(plain, decoded))
    }

    @Test
    fun `unknown keyId decodes to null instead of throwing`() {
        PayloadCrypto.setPrimaryServerKey(kidKeyId, kidRaw)
        val payload = PayloadCrypto.encryptToPayload("secret".toByteArray())
        // Simulate a phone that never registered the kid's key.
        PayloadCrypto.resetForTest()
        assertNull(PayloadCrypto.decodePayload(payload))
    }

    @Test
    fun `owner phone decodes a kid payload via addServerKey (decode-only)`() {
        PayloadCrypto.setPrimaryServerKey(kidKeyId, kidRaw)
        val plain = "cross-device".toByteArray()
        val payload = PayloadCrypto.encryptToPayload(plain)
        // The OWNER phone holds the kid's key as a DECODE-ONLY key — it must
        // never become the owner's own write key.
        PayloadCrypto.resetForTest()
        PayloadCrypto.addServerKey(kidKeyId, kidRaw)
        PayloadCrypto.setPrimaryServerKey(otherKeyId, otherRaw)
        val decoded = PayloadCrypto.decodePayload(payload)
        assertNotNull(decoded)
        assertTrue(java.util.Arrays.equals(plain, decoded))
        assertEquals(otherKeyId, PayloadCrypto.primaryKeyId())
    }

    @Test
    fun `multi-device keys coexist and route by keyId`() {
        PayloadCrypto.setPrimaryServerKey(kidKeyId, kidRaw)
        PayloadCrypto.addServerKey(otherKeyId, otherRaw)
        val kidPayload = PayloadCrypto.encryptToPayload("kid writes".toByteArray())
        PayloadCrypto.setPrimaryServerKey(otherKeyId, otherRaw)
        val otherPayload = PayloadCrypto.encryptToPayload("other writes".toByteArray())
        assertTrue(kidPayload.startsWith("enc3:$kidKeyId:"))
        assertTrue(otherPayload.startsWith("enc3:$otherKeyId:"))
        // Both decode regardless of which is primary right now.
        assertNotNull(PayloadCrypto.decodePayload(kidPayload))
        assertNotNull(PayloadCrypto.decodePayload(otherPayload))
    }

    @Test
    fun `no v3 key still falls back to enc2 write`() {
        PayloadCrypto.setDerivedKey(keyA)
        val payload = PayloadCrypto.encryptToPayload("fallback".toByteArray())
        assertTrue(payload.startsWith("enc2:"))
    }

    @Test
    fun `malformed enc3 payloads return null`() {
        PayloadCrypto.setPrimaryServerKey(kidKeyId, kidRaw)
        assertNull(PayloadCrypto.decodePayload("enc3:"))
        assertNull(PayloadCrypto.decodePayload("enc3:$kidKeyId:"))
        assertNull(PayloadCrypto.decodePayload("enc3:$kidKeyId:!!!not-base64!!!"))
        assertNull(PayloadCrypto.decodePayload("enc3:$kidKeyId:" + Base64.getEncoder().encodeToString(ByteArray(3))))
    }

    // ------------------------------------------------------------------
    // v1.23.33 (audit L-90): the account-bound enc2 salt. The primary key
    // binds the KDF salt to the account email (one precomputed table can no
    // longer serve every APK holder); the legacy constant-salt twin stays
    // decode-only so old blobs keep reading.
    // ------------------------------------------------------------------

    @Test
    fun `L-90 account-bound salt differs from the legacy constant salt`() {
        val legacy = PayloadCrypto.deriveKeyFromPassword("alpha-pass-123")
        val bound = PayloadCrypto.deriveKeyFromPassword("alpha-pass-123", "owner@account.test")
        assertFalse(java.util.Arrays.equals(legacy, bound))
        assertEquals(32, bound.size)
    }

    @Test
    fun `L-90 different accounts derive different keys`() {
        val a = PayloadCrypto.deriveKeyFromPassword("alpha-pass-123", "one@account.test")
        val b = PayloadCrypto.deriveKeyFromPassword("alpha-pass-123", "two@account.test")
        assertFalse(java.util.Arrays.equals(a, b))
    }

    @Test
    fun `L-90 email normalization - case and surrounding spaces do not matter`() {
        val a = PayloadCrypto.deriveKeyFromPassword("alpha-pass-123", "Owner@Account.Test")
        val b = PayloadCrypto.deriveKeyFromPassword("alpha-pass-123", "  owner@account.test  ")
        assertTrue(java.util.Arrays.equals(a, b))
    }

    @Test
    fun `L-90 old enc2 blobs still decode via the legacy twin after the salt change`() {
        PayloadCrypto.resetForTest()
        // A pre-L-90 phone derived with the CONSTANT salt and wrote a blob...
        val legacyKey = PayloadCrypto.deriveKeyFromPassword("correct horse battery staple")
        PayloadCrypto.setDerivedKey(legacyKey)
        val plain = "pre-L-90 photo".toByteArray()
        val oldPayload = PayloadCrypto.encryptToPayload(plain)
        assertTrue(oldPayload.startsWith("enc2:"))
        // ...this phone re-signed-in after L-90: primary is the account-bound
        // key, the constant-salt twin rides along for decode only.
        val boundKey = PayloadCrypto.deriveKeyFromPassword("correct horse battery staple", "owner@account.test")
        PayloadCrypto.setDerivedKey(boundKey)
        PayloadCrypto.setLegacyDerivedKey(legacyKey)
        val back = PayloadCrypto.decodePayload(oldPayload)
        assertNotNull("old blob must still decode through the legacy twin", back)
        assertTrue(java.util.Arrays.equals(plain, back))
        PayloadCrypto.resetForTest()
    }

    @Test
    fun `L-90 new-salt blobs decode with the primary key`() {
        PayloadCrypto.resetForTest()
        val boundKey = PayloadCrypto.deriveKeyFromPassword("correct horse battery staple", "owner@account.test")
        PayloadCrypto.setDerivedKey(boundKey)
        val plain = "post-L-90 photo".toByteArray()
        val payload = PayloadCrypto.encryptToPayload(plain)
        assertTrue(payload.startsWith("enc2:"))
        assertTrue(java.util.Arrays.equals(plain, PayloadCrypto.decodePayload(payload)))
        PayloadCrypto.resetForTest()
    }

    // ------------------------------------------------------------------
    // v1.23.46 (full-project audit F-15): the PBKDF2 iteration bump
    // (120k -> 600k). A phone that re-signs-in after the bump derives NEW
    // keys; the keys it derived at the OLD count ride along as the pre600
    // decode twins so its old enc2 blobs keep reading.
    // ------------------------------------------------------------------

    @Test
    fun `F-15 old enc2 blobs still decode via the pre600 twins after the iteration bump`() {
        PayloadCrypto.resetForTest()
        // The phone's pre-bump key (whatever derivation produced it — the
        // twin chain is the subject, not the KDF): registered as primary,
        // a blob is written.
        val oldKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest("pre-600k key material".toByteArray())
        PayloadCrypto.setDerivedKey(oldKey)
        val plain = "pre-600k photo".toByteArray()
        val oldPayload = PayloadCrypto.encryptToPayload(plain)
        assertTrue(oldPayload.startsWith("enc2:"))
        // Re-sign-in at 600k: a fresh primary takes over, the old key is
        // stashed as the pre600 twin (the base64 form FirebaseAuthGate
        // persists into SettingsStore).
        val newKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest("post-600k key material".toByteArray())
        PayloadCrypto.setDerivedKey(newKey)
        PayloadCrypto.setPre600Twins(
            Base64.getEncoder().encodeToString(oldKey),
            null,
        )
        val back = PayloadCrypto.decodePayload(oldPayload)
        assertNotNull("old blob must still decode through the pre600 twin", back)
        assertTrue(java.util.Arrays.equals(plain, back))
        PayloadCrypto.resetForTest()
    }

    @Test
    fun `F-15 pre600 twins never encrypt - a blob written after the bump opens with the primary only`() {
        PayloadCrypto.resetForTest()
        val oldKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest("pre-600k key material".toByteArray())
        val newKey = java.security.MessageDigest.getInstance("SHA-256")
            .digest("post-600k key material".toByteArray())
        PayloadCrypto.setDerivedKey(newKey)
        PayloadCrypto.setPre600Twins(Base64.getEncoder().encodeToString(oldKey), null)
        val plain = "new-era photo".toByteArray()
        val payload = PayloadCrypto.encryptToPayload(plain)
        // Fresh writes use the NEW primary; drop it and the blob must NOT
        // fall back to a pre600 twin as if it were current.
        PayloadCrypto.setDerivedKey(oldKey)
        PayloadCrypto.setPre600Twins(null, null)
        assertNull(
            "a post-bump blob must not decode under a stale key",
            PayloadCrypto.decodePayload(payload),
        )
        PayloadCrypto.resetForTest()
    }
}
