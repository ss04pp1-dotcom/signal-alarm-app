package com.signal.receiver.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * v1.23.69 (stability round) — the legacy-ambiguity gate that closes the
 * marker-less envelope window in PendingAudioCrypto.
 *
 * THE HISTORY THIS GUARDS: a queue file written by v1.21.5–v1.22.12 is a
 * marker-less [IV + GCM ciphertext] envelope. After a Keystore key loss
 * (OTA, backup-restore, credential clear) its decrypt fails, and the old
 * readEnvelope contract said "when it does not open, the only remaining
 * possibility is plaintext" — the PendingAudioWorker then read the raw
 * CIPHERTEXT as the base64 audio payload and uploaded garbage to the cloud
 * as the recording, silently losing the real one. v1.22.13's marker fixed
 * NEW writes; v1.23.69's gate closes the old-file window: the plaintext
 * fallback now requires PLAUSIBLE plaintext (printable ASCII + tab/CR/LF —
 * every legacy form this object ever guarded is base64/JSON/PEM), and a
 * high-entropy binary blob that will not decrypt is Corrupt, which every
 * caller already treats as "drop / refetch / re-derive, never upload".
 */
class PendingAudioLegacyGateTest {

    private val rng = SecureRandom()

    @Test
    fun base64QueuePayloadPassesTheGate() {
        val legacyAudio = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVphYmNkZWZnaGlqa2xtbm9wcXJzdHV2d3h5ejAxMjM0NTY3ODk="
        assertTrue(
            PendingAudioCrypto.looksLikeLegacyPlaintext(legacyAudio.toByteArray(Charsets.US_ASCII)),
        )
    }

    @Test
    fun jsonCachePayloadPassesTheGate() {
        val legacyJson = """{"fetchedAt":1731000000000,"ttlMs":3600000,"servers":""" +
            """[{"urls":["turn:turn.example.com:3478?transport=tcp"],"username":"u","credential":"p"}]}"""
        assertTrue(PendingAudioCrypto.looksLikeLegacyPlaintext(legacyJson.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun pemKeyPayloadPassesTheGate() {
        val pem = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----\n"
        assertTrue(PendingAudioCrypto.looksLikeLegacyPlaintext(pem.toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun emptyPayloadCountsAsPlaintext() {
        // Preserves the old short-file behavior: an empty file was
        // NotEncrypted, and every caller's empty handling already copes.
        assertTrue(PendingAudioCrypto.looksLikeLegacyPlaintext(ByteArray(0)))
    }

    @Test
    fun tabCrLfWhitespacePassesTheGate() {
        val withWhitespace = "line1\tvalue\r\nline2\tvalue\r\n"
        assertTrue(PendingAudioCrypto.looksLikeLegacyPlaintext(withWhitespace.toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun highEntropyCiphertextFailsTheGate() {
        // 1000 random binary blobs the size class of a real envelope — a
        // single ASCII-looking fluke across all of them would be ~2^-8000.
        repeat(1000) {
            val blob = ByteArray(2048)
            rng.nextBytes(blob)
            assertFalse(
                "random binary passed the plaintext gate on iteration $it",
                PendingAudioCrypto.looksLikeLegacyPlaintext(blob),
            )
        }
    }

    @Test
    fun markerlessEnvelopeShapeFailsTheGate() {
        // The exact shape at issue: a 12-byte random IV followed by GCM
        // ciphertext — indistinguishable from random bytes, which is the
        // point of the encryption.
        val envelope = ByteArray(12 + 512)
        rng.nextBytes(envelope)
        assertFalse(PendingAudioCrypto.looksLikeLegacyPlaintext(envelope))
    }

    @Test
    fun aSingleHighByteKillsTheGate() {
        // One non-ASCII byte anywhere in an otherwise-ASCII payload means
        // it is not a legacy plaintext form this object ever wrote.
        val mostlyAscii = "aGVsbG8gd29ybGQ=".toByteArray(Charsets.US_ASCII).toMutableList()
        mostlyAscii[5] = 0x7F.toByte() // DEL — impossible in legacy plaintext
        assertFalse(PendingAudioCrypto.looksLikeLegacyPlaintext(mostlyAscii.toByteArray()))
    }
}
