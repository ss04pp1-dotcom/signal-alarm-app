package com.signal.receiver.util

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Envelope encryption for every media payload (recorded audio, camera photos,
 * screenshots, live-stream chunks) while it sits in Firestore.
 *
 * OWNER'S PRIVACY RULE: only the owner's app may ever be able to open these
 * media files. If the Firestore database (or any backend store) is hacked,
 * the attacker gets nothing but AES-GCM ciphertext — audio/photos are
 * unreadable without the app itself. Combined with the owner-side wipe
 * (the payload field is deleted from the doc as soon as the owner's phone
 * has received + saved it locally), the cloud never holds a usable, or a
 * lasting, copy.
 *
 * Wire format: "enc1:" + base64( IV(12) || ciphertext+GCM-tag ).
 * Anything NOT starting with the prefix is treated as a legacy plain-base64
 * payload (recorded by an older app version) and passed through — so a new
 * owner app still plays audio from an old target phone.
 */
object PayloadCrypto {

    private const val PREFIX = "enc1:"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    // App-internal key material (obfuscated on purpose — NOT a user secret).
    // Threat model: the DATABASE is compromised; the key never leaves the app.
    private val KEY by lazy {
        val seed = "sIgNaL-aLaRm::mEdIa::2026::5f2a9c7e1b4d::kEy"
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        SecretKeySpec(digest, "AES")
    }

    /** Encrypt raw media bytes into the storable "enc1:…" payload string. */
    fun encryptToPayload(plain: ByteArray): String {
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, KEY, GCMParameterSpec(TAG_BITS, iv))
        val ct = cipher.doFinal(plain)
        return PREFIX + Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }

    /**
     * Decode a media payload read from Firestore back into raw bytes.
     * Handles BOTH wire generations:
     *  - "enc1:…" → AES-GCM decrypt (this app's format)
     *  - anything else → legacy plain base64 (older app version on the
     *    target phone — keeps old recordings/snapshots playable)
     * Returns null only when the payload can be neither decrypted nor
     * base64-decoded (corrupt) — callers show a graceful error then.
     */
    fun decodePayload(raw: String?): ByteArray? {
        if (raw.isNullOrBlank()) return null
        if (!raw.startsWith(PREFIX)) {
            return runCatching { Base64.decode(raw, Base64.DEFAULT) }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
        }
        return runCatching {
            val all = Base64.decode(raw.removePrefix(PREFIX), Base64.NO_WRAP)
            require(all.size > IV_LEN) { "payload too short" }
            val iv = all.copyOfRange(0, IV_LEN)
            val ct = all.copyOfRange(IV_LEN, all.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, KEY, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ct)
        }.getOrNull()
    }
}
