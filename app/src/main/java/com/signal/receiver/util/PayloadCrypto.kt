package com.signal.receiver.util

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.util.concurrent.ConcurrentHashMap

/**
 * Envelope encryption for every media payload (recorded audio, camera photos,
 * screenshots, live-stream chunks) while it sits in Firestore.
 *
 * OWNER'S PRIVACY RULE: only the owner's app may ever be able to open these
 * media files. If the Firestore database (or any backend store) is hacked,
 * the attacker gets AES-GCM ciphertext.
 *
 * WIRE GENERATIONS (decode order — newest first):
 *   "enc3:<keyId>:<iv||ct>" — v1.21.0+, PER-DEVICE server key from /api/key.
 *                            The keyId ("<deviceId>#<hex8>") travels inside
 *                            every blob, so the owner knows exactly WHICH
 *                            device's key a blob needs. The keys live in
 *                            config/media_key_{did} docs (server-only; clients get them
 *                            from the Worker, never from Firestore).
 *   "enc2:<iv||ct>"         — v1.18.0..v1.20.4, key derived from the shared
 *                            account password (PBKDF2). Decode-compat kept.
 *   "enc1:<iv||ct>"         — v1.5.2..v1.17.4, static key in the APK.
 *                            Decode-compat kept (LEGACY — see FIX 4 note).
 *   anything else            — legacy plain base64 (pre-v1.5.2).
 *
 * WHY PER-DEVICE KEYS (v1.21.0, security fix 2): a key shared by every phone
 * means a compromised kid phone can decrypt ANOTHER device's stored media.
 * Each device now encrypts under its OWN key (the owner phone holds them
 * all, fetched via /api/key?did=all), so a leaked kid key decrypts nothing
 * but that kid's own payloads.
 *
 * FIX 4 (legacy keys) — REMOVAL TRIGGER, both blocks marked below:
 *   1. Wait until every phone runs v1.21.0+ (all NEW writes are enc3) and
 *      scripts/count-legacy-payloads.js reports ZERO enc1/enc2/plain blobs.
 *   2. Then delete [legacyKey] + the enc2/enc1/plain decode branches + the
 *      enc2/enc1 write fallbacks. Until then DO NOT remove: every stored
 *      v1.5.2..v1.20.4 blob would become permanently unreadable.
 *
 * Uses java.util.Base64 (API 26+, minSdk 26) so the object is pure-JVM and
 * unit-testable without Robolectric.
 */
object PayloadCrypto {

    private const val V3_PREFIX = "enc3:"
    private const val V2_PREFIX = "enc2:"
    private const val V1_PREFIX = "enc1:"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    // ------------------------------------------------------------------
    // v1.21.0: server-managed per-device keys (enc3). primary = THIS
    // phone's own device key (used for every NEW payload this phone
    // writes); the map additionally holds every OTHER device's key on the
    // owner phone (decode-only) so the owner can open any kid's media.
    // ------------------------------------------------------------------
    data class ServerKey(val keyId: String, val aes: SecretKeySpec)

    @Volatile
    private var primaryServerKey: ServerKey? = null

    private val serverKeys = ConcurrentHashMap<String, ServerKey>()

    /** Register THIS device's key (memory). Idempotent. */
    fun setPrimaryServerKey(keyId: String, rawKey: ByteArray) {
        if (keyId.isBlank() || rawKey.size != 32) return
        val sk = ServerKey(keyId, SecretKeySpec(rawKey, "AES"))
        primaryServerKey = sk
        serverKeys[keyId] = sk
        // v1.23.12 (audit 12): if weak enc1 writes happened while no key was
        // loaded, say so once — the operator can then judge whether any
        // stored blob needs attention (and run count-legacy-payloads).
        val weak = enc1Writes.get()
        if (weak > 0) {
            java.util.logging.Logger.getLogger("PayloadCrypto").warning(
                "enc3 key loaded AFTER $weak legacy enc1 write(s) — those blobs " +
                    "are only static-key encrypted"
            )
        }
    }

    /** Register another device's key (owner phone, decode-only). */
    fun addServerKey(keyId: String, rawKey: ByteArray) {
        if (keyId.isBlank() || rawKey.size != 32) return
        serverKeys[keyId] = ServerKey(keyId, SecretKeySpec(rawKey, "AES"))
    }

    // Round 2 fix (spine#9): hasServerKey() REMOVED — zero callers repo-wide
    // after MediaKeyStore's v1.23.33 revalidation moved to primaryKeyId().
    // (The legacyKey/enc1/enc2 decode branches below are NOT touched — their
    // DO-NOT-REMOVE contract until count-legacy-payloads.js reports zero
    // stands.)

    /** True when this phone can ENCRYPT with the v1.21.0 generation. */
    fun hasV3Key(): Boolean = primaryServerKey != null

    /**
     * v1.23.33 (audit M-53): the active enc3 keyId ("" while none is
     * registered) — lets MediaKeyStore's daily revalidation compare the
     * cached keyId against the live Worker doc and detect rotation.
     */
    fun primaryKeyId(): String = primaryServerKey?.keyId.orEmpty()

    /**
     * v1.23.33 (audit M-59): TEST-ONLY reset — the object outlives every
     * unit test, so the enc3 suite needs a clean key state between cases.
     * Never call from app code (a production caller resetting keys would
     * silently downgrade its next write to enc2/enc1).
     */
    fun resetForTest() {
        primaryServerKey = null
        serverKeys.clear()
        derivedKey = null
        legacyDerivedKey = null
        pre600Primary = null
        pre600Legacy = null
    }

    // ------------------------------------------------------------------
    // v1.18.0: PBKDF2-derived key (enc2). LEGACY WRITE FALLBACK ONLY —
    // FIX 4 removal block #1 (see header).
    // ------------------------------------------------------------------
    @Volatile
    private var derivedKey: SecretKeySpec? = null

    // v1.23.33 (audit L-90): the legacy constant-salt derived key (decode
    // fallback for enc2 blobs written before the account-bound salt).
    @Volatile
    private var legacyDerivedKey: SecretKeySpec? = null

    // v1.23.46 (full-project audit F-15): the PRE-600K twins — a stash of
    // the keys this phone derived while PBKDF2_ITERATIONS was 120,000,
    // kept (decode-only) so the first re-sign-in after the bump to 600k
    // does not orphan every old enc2 blob this phone encrypted. Registered
    // from SettingsStore's persisted stash at startup and at sign-in.
    @Volatile private var pre600Primary: SecretKeySpec? = null
    @Volatile private var pre600Legacy: SecretKeySpec? = null

    // v1.23.12 (audit 12): visibility for the last-resort enc1 write path
    // (see encryptToPayload). JUL, not android.util.Log — this object is
    // deliberately pure-JVM so the unit tests run without Robolectric.
    private val enc1Writes = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var lastEnc1LogAt = 0L

    private const val PBKDF2_ITERATIONS = 600_000

    // v1.23.46 (audit F-15): the iteration count BEFORE this build — kept
    // as a documented constant because the pre600 twin keys ARE the 120k
    // derivations, stashed at re-sign-in time (see [setPre600Twins]).

    // v1.23.33 (audit L-90): the salt is ACCOUNT-BOUND now — the shared
    // account's email rides the KDF input. The v1.18.0 CONSTANT salt let
    // anyone holding the APK precompute ONE password→key table that served
    // every installation; per-account salts force the table to be rebuilt
    // per victim. The constant stays ONLY as the legacy decode derivation
    // (old enc2 blobs must stay readable — the twin key is derived at
    // sign-in and persisted for exactly that).
    private const val PBKDF2_SALT_PREFIX = "signal-alarm::media::v2::kdf::salt::"
    private const val LEGACY_PBKDF2_SALT = "signal-alarm::media::v2::kdf::salt::2026"
    private const val KEY_BITS = 256

    /**
     * Derive the enc2 media key from the shared account password.
     * [accountEmail] binds the salt to the account (L-90); null/blank keeps
     * the legacy constant-salt derivation (decode-compat twin + the
     * pre-L-90 unit tests).
     */
    fun deriveKeyFromPassword(password: String, accountEmail: String? = null): ByteArray {
        val salt = (
            if (accountEmail.isNullOrBlank()) LEGACY_PBKDF2_SALT
            else PBKDF2_SALT_PREFIX + accountEmail.trim().lowercase()
        ).toByteArray(Charsets.UTF_8)
        val spec = PBEKeySpec(
            password.toCharArray(),
            salt,
            PBKDF2_ITERATIONS,
            KEY_BITS,
        )
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return factory.generateSecret(spec).encoded
    }

    fun setDerivedKey(keyBytes: ByteArray?) {
        derivedKey = if (keyBytes != null && keyBytes.size == 32) {
            SecretKeySpec(keyBytes, "AES")
        } else null
    }

    /**
     * v1.23.33 (audit L-90): the LEGACY constant-salt twin of the primary
     * derived key — decode-compat ONLY (old enc2 blobs predate the
     * account-bound salt). Set alongside [setDerivedKey] at sign-in and
     * restored from SettingsStore at startup; never used to ENCRYPT.
     */
    fun setLegacyDerivedKey(keyBytes: ByteArray?) {
        legacyDerivedKey = if (keyBytes != null && keyBytes.size == 32) {
            SecretKeySpec(keyBytes, "AES")
        } else null
    }

    /**
     * v1.23.46 (audit F-15): register the PRE-600K decode twins (the keys
     * persisted by an earlier build's 120k-iteration derivation). Never
     * used to ENCRYPT — see [PBKDF2_ITERATIONS].
     */
    fun setPre600Twins(primaryB64: String?, legacyB64: String?) {
        pre600Primary = fromB64(primaryB64)
        pre600Legacy = fromB64(legacyB64)
    }

    private fun fromB64(b64: String?): SecretKeySpec? =
        if (b64.isNullOrBlank()) null
        else runCatching { java.util.Base64.getDecoder().decode(b64) }
            .getOrNull()?.takeIf { it.size == 32 }
            ?.let { SecretKeySpec(it, "AES") }

    fun hasV2Key(): Boolean = derivedKey != null

    /** Encrypt raw media bytes into the best storable payload this phone can produce. */
    fun encryptToPayload(plain: ByteArray): String {
        // v1.21.0: prefer this device's own server key (enc3). A phone that
        // has none yet (first launch before /api/key answered) falls back to
        // the derived key (enc2), then the legacy static key (enc1) — never
        // plaintext.
        primaryServerKey?.let { return encryptWith(it.aes, V3_PREFIX + it.keyId + ":", plain) }
        derivedKey?.let { return encryptWith(it, V2_PREFIX, plain) }
        // v1.23.12 (audit 12): the enc1 static-key branch is the LAST-resort
        // write path — it fires only on a phone with NEITHER a server key
        // NOR a derived key (a fresh install whose /api/key fetch has not
        // succeeded yet). Anyone holding the APK can derive this key, so a
        // blob it writes is obfuscated, not secure. The branch STAYS (failing
        // here would silently LOSE the capture — strictly worse, and the
        // window is bounded by the startup-chain / presence-tick retries),
        // but every write is now LOUD: counted, logged at most once a minute
        // (v1.23.46, audit F-01: android.util.Log so it reaches logcat under
        // the app tag — java.util.logging is invisible there on Android;
        // the runCatching keeps the JVM unit tests mock-free), and the next
        // successful key load reports the total — a phone stuck on weak
        // payloads is visible in any field-report logcat.
        val n = enc1Writes.incrementAndGet()
        val now = System.currentTimeMillis()
        if (now - lastEnc1LogAt > 60_000L) {
            lastEnc1LogAt = now
            val msg = "NO enc3/enc2 media key available — writing LEGACY enc1 " +
                "payload (total #$n); media is only obfuscated until /api/key " +
                "succeeds (audit F-01)"
            runCatching { android.util.Log.w("PayloadCrypto", msg) }
                .onFailure { java.util.logging.Logger.getLogger("PayloadCrypto").warning(msg) }
        }
        return encryptWith(legacyKey(), V1_PREFIX, plain)
    }

    /**
     * v1.23.46 (audit F-01): bounded wait for a REAL key (enc3 or enc2)
     * before a capture caller commits its result doc. The startup chain's
     * /api/key fetch is normally already in flight when a command-triggered
     * capture lands, so a short poll here closes the enc1 window in
     * practice — without any new queue machinery and without ever losing
     * the capture (the audit's queue-on-no-key end state, reached by making
     * the no-key window vanish instead of buffering). Suspend-safe; callers
     * already run on Dispatchers.IO.
     *
     * v1.23.77 (deep-audit): the ceiling is 10 s now (was 2.5 s). The wait
     * only BITES when the /api/key fetch is SLOW — exactly the captures on
     * a slow-but-alive network that would otherwise be PERMANENTLY enc1
     * (a written blob never re-encrypts). A healthy phone still returns
     * from here in one 250 ms poll; only the enc1-fallback window grew.
     */
    suspend fun awaitRealKey(timeoutMs: Long = 10_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (primaryServerKey != null || derivedKey != null) return
            kotlinx.coroutines.delay(250L)
        }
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
     * Handles ALL wire generations (newest first). Returns null only when
     * the payload can be neither decrypted nor base64-decoded (corrupt, or
     * an enc3 blob naming a key this phone does not hold yet) — callers
     * show a graceful error then.
     */
    fun decodePayload(raw: String?): ByteArray? {
        if (raw.isNullOrBlank()) return null
        if (raw.startsWith(V3_PREFIX)) return decodeV3(raw)
        if (raw.startsWith(V2_PREFIX)) return decodeV2(raw)
        if (raw.startsWith(V1_PREFIX)) return decodeV1(raw)
        return runCatching {
            Base64.getMimeDecoder().decode(raw)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    // --- enc3: per-device server key ------------------------------------

    private fun decodeV3(raw: String): ByteArray? {
        // "enc3:<keyId>:<iv||ct>"; keyId = "<deviceId>#<hex8>" (no ':').
        val body = raw.removePrefix(V3_PREFIX)
        val sep = body.indexOf(':')
        if (sep <= 0) return null
        val keyId = body.substring(0, sep)
        val sk = serverKeys[keyId] ?: return null
        return runCatching { decryptWith(sk.aes, body.substring(sep + 1)) }.getOrNull()
    }

    // --- enc2: derived key — FIX 4 removal block #2 -----------------------

    private fun decodeV2(raw: String): ByteArray? {
        // v1.23.33 (audit L-90) + v1.23.46 (audit F-15): primary
        // (account-bound salt) -> the PRE-600K twins (same derivations at
        // the old 120k iteration count) -> legacy constant-salt twin ->
        // the enc1 static key. Old blobs keep decoding across BOTH the
        // salt change and the iteration bump.
        val body = raw.removePrefix(V2_PREFIX)
        val candidates = listOfNotNull(
            derivedKey, pre600Primary, pre600Legacy, legacyDerivedKey, legacyKey()
        )
        for (key in candidates) {
            runCatching { decryptWith(key, body) }.getOrNull()?.let { return it }
        }
        return null
    }

    // --- enc1: static key — FIX 4 removal block #3 ------------------------

    private fun decodeV1(raw: String): ByteArray? {
        return runCatching { decryptWith(legacyKey(), raw.removePrefix(V1_PREFIX)) }.getOrNull()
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
     * LEGACY (FIX 4): the v1 static key — decode-compat ONLY for "enc1:"
     * blobs written by v1.5.2..v1.17.4 and the enc2 fallback path. Every
     * NEW payload from v1.21.0 is enc3; once the census script reports
     * zero legacy blobs this whole block (plus decodeV1/decodeV2 and the
     * enc1/enc2 write fallbacks above) gets deleted.
     */
    private fun legacyKey(): SecretKeySpec {
        val seed = "sIgNaL-aLaRm::mEdIa::2026::5f2a9c7e1b4d::kEy"
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, "AES")
    }
}
