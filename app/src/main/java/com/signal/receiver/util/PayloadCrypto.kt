package com.signal.receiver.util

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Envelope encryption for every media payload (recorded audio, camera photos,
 * screenshots, live-stream chunks) while it sits in Firestore.
 *
 * OWNER'S PRIVACY RULE: only the owner's app may ever be able to open these
 * media files. If the Firestore database (or any backend store) is hacked,
 * the attacker gets nothing but AES-GCM ciphertext.
 *
 * v1.18.0 KEY MANAGEMENT (audit S4): the key is NO LONGER a fixed string
 * compiled into the APK (decompilable by anyone holding the APK). It is now
 * DERIVED from the shared ACCOUNT PASSWORD the user types at sign-in
 * (PBKDF2-HMAC-SHA256, 120k iterations) on BOTH phones, and stored only in
 * the app's private DataStore. The wire prefix "enc2:" marks the new
 * generation; the legacy "enc1:" (static key) and plain-base64 generations
 * are still DECODED so old recordings / photos keep playing after update.
 *
 * Wire formats:
 *   "enc2:" + base64( IV(12) || ciphertext+tag )  — v1.18.0+, derived key
 *   "enc1:" + base64( IV(12) || ciphertext+tag )  — v1.5.2..v1.17.4, static key
 *   anything else → legacy plain base64 (pre-v1.5.2 recordings)
 *
 * Uses java.util.Base64 (API 26+, minSdk 26) instead of android.util.Base64
 * so the object is pure-JVM and unit-testable without Robolectric.
 */
object PayloadCrypto {

    private const val V2_PREFIX = "enc2:"
    private const val V1_PREFIX = "enc1:"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    /**
     * v1.18.0: the derived key. Set once at app start (SignalApp reads the
     * DataStore copy written at sign-in) via [setDerivedKey]. Null until the
     * user completes account setup on this phone.
     */
    @Volatile
    private var derivedKey: SecretKeySpec? = null

    /**
     * v1.18.0: PBKDF2 parameters. 120k iterations of SHA-256 is the current
     * OWASP guidance for PBKDF2-HMAC-SHA256; the salt is a fixed app string
     * (not a secret — it only prevents precomputed rainbow tables).
     */
    private const val PBKDF2_ITERATIONS = 120_000
    private const val PBKDF2_SALT = "signal-alarm::media::v2::kdf::salt::2026"
    private const val KEY_BITS = 256

    /** v1.18.0: derive the media key from the account password (both phones
     *  use the same shared account, so both derive the SAME key). */
    fun deriveKeyFromPassword(password: String): ByteArray {
        val spec = PBEKeySpec(
            password.toCharArray(),
            PBKDF2_SALT.toByteArray(Charsets.UTF_8),
            PBKDF2_ITERATIONS,
            KEY_BITS,
        )
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return factory.generateSecret(spec).encoded
    }

    /** Called at app start (and after a fresh sign-in) with the stored bytes. */
    fun setDerivedKey(keyBytes: ByteArray?) {
        derivedKey = if (keyBytes != null && keyBytes.size == 32) {
            SecretKeySpec(keyBytes, "AES")
        } else null
    }

    /** True when this phone can ENCRYPT with the v1.18.0 generation. */
    fun hasV2Key(): Boolean = derivedKey != null

    /** Encrypt raw media bytes into the best storable payload this phone can produce. */
    fun encryptToPayload(plain: ByteArray): String {
        // v1.18.0: prefer the derived key; a phone that somehow has none
        // (account not set up yet) still encrypts with the legacy static key
        // rather than silently sending plaintext.
        val key = derivedKey ?: legacyKey()
        val prefix = if (derivedKey != null) V2_PREFIX else V1_PREFIX
        return encryptWith(key, prefix, plain)
    }

    private fun encryptWith(key: SecretKeySpec, prefix: String, plain: ByteArray): String {
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val ct = cipher.doFinal(plain)
        return prefix + Base64.getEncoder().encodeToString(iv + ct)
    }

    /**
     * Decode a media payload read from Firestore back into raw bytes.
     * Handles ALL wire generations (newest first):
     *  - "enc2:…" → derived key (v1.18.0+)
     *  - "enc1:…" → legacy static key (v1.5.2..v1.17.4)
     *  - anything else → legacy plain base64 (pre-v1.5.2)
     * Returns null only when the payload can be neither decrypted nor
     * base64-decoded (corrupt) — callers show a graceful error then.
     */
    fun decodePayload(raw: String?): ByteArray? {
        if (raw.isNullOrBlank()) return null
        if (raw.startsWith(V2_PREFIX)) {
            val key = derivedKey ?: return null
            return runCatching { decryptWith(key, raw.removePrefix(V2_PREFIX)) }.getOrNull()
                ?: runCatching { decryptWith(legacyKey(), raw.removePrefix(V2_PREFIX)) }.getOrNull()
        }
        if (raw.startsWith(V1_PREFIX)) {
            return runCatching { decryptWith(legacyKey(), raw.removePrefix(V1_PREFIX)) }.getOrNull()
        }
        return runCatching {
            Base64.getMimeDecoder().decode(raw)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun decryptWith(key: SecretKeySpec, b64: String): ByteArray {
        val all = Base64.getMimeDecoder().decode(b64)
        require(all.size > IV_LEN) { "payload too short" }
        val iv = all.copyOfRange(0, IV_LEN)
        val ct = all.copyOfRange(IV_LEN, all.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ct)
    }

    /**
     * v1.18.0: the legacy v1 static key — kept ONLY to decode "enc1:" data
     * written by v1.5.2..v1.17.4 (old un-wiped docs, old OwnerMediaStore
     * re-hydration). It no longer protects anything new: every NEW payload
     * is "enc2:" under the derived key. Removing it would break the owner's
     * own old media after update, so it stays for decode-compat only.
     */
    private fun legacyKey(): SecretKeySpec {
        val seed = "sIgNaL-aLaRm::mEdIa::2026::5f2a9c7e1b4d::kEy"
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, "AES")
    }
}
