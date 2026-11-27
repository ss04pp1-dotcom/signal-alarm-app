package com.signal.receiver.storage

import android.content.Context
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.appcheck.FirebaseAppCheck
import com.signal.receiver.util.Constants
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * v1.21.0 (security fix 2) — server-managed PER-DEVICE media keys.
 *
 * WHY: the media key used to be derived from the shared account password
 * (v1.18.0) — one key for every phone, so a compromised kid phone could
 * decrypt ANY device's stored media, and a weak account password meant weak
 * encryption. Now every device gets its OWN 32-byte AES-256 key generated on
 * the Worker (/api/key, stored in config/media_keys — clients have no rules
 * access to that collection), and only the OWNER phone fetches them all.
 *
 * THE KID PHONE: fetches its own key once (memory -> disk cache -> /api/key),
 * then every payload it writes is "enc3:<its keyId>:…" under a key that
 * decrypts nothing but its own media.
 *
 * THE OWNER PHONE: additionally fetches did=all (one call, every device key)
 * so it can decode every kid's enc3 payloads.
 *
 * OFFLINE / FIRST LAUNCH: memory -> Keystore-wrapped disk cache -> network.
 * If all three fail, PayloadCrypto falls back to the enc2/enc1 generations
 * for this launch — exactly the pre-v1.21.0 behavior — and the next
 * presence tick retries. Nothing breaks while the Worker answers 5xx.
 *
 * Cache-at-rest: the whole key map is one file wrapped with an
 * AndroidKeyStore AES-GCM key (never leaves the hardware-backed store).
 * v1.23.77: if the Keystore is broken on some device, NOTHING is
 * persisted — keys stay in memory for that launch and the next launch
 * re-fetches from /api/key. (The old behavior degraded to a plaintext
 * noBackupFilesDir file; on the owner phone that file held EVERY
 * device's key.)
 */
class MediaKeyStore(
    private val context: Context,
    private val settingsStore: SettingsStore,
) {

    private val cacheFile: File
        get() = File(context.noBackupFilesDir, CACHE_NAME)

    // --- Android Keystore wrap key ----------------------------------------

    @Volatile
    private var keystoreFailed = false

    private fun obtainWrapKey(): SecretKey? {
        if (keystoreFailed) return null
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val spec = android.security.keystore.KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            val gen = KeyGenerator.getInstance(
                android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
            )
            gen.init(spec)
            gen.generateKey()
        } catch (t: Throwable) {
            Log.w(TAG, "Keystore unavailable — degrading to plain cache file")
            keystoreFailed = true
            null
        }
    }

    // --- public API --------------------------------------------------------

    /**
     * THIS phone's own device key: memory -> cache -> /api/key?did=<deviceId>.
     * Registers it as PayloadCrypto's primary (enc3 write key).
     * Retried on every presence tick until it sticks.
     */
    suspend fun ensureOwnKey(deviceId: String): Result<Boolean> = runCatching {
        if (deviceId.isBlank()) return@runCatching false

        // v1.23.33 (audit M-53): DAILY revalidation. A cache hit used to
        // short-circuit FOREVER — if the Worker rotated the keys, this kid
        // kept encrypting to a stale keyId the owner could never decode.
        // Once a day the live doc is re-read; a keyId mismatch re-registers.
        val dueForRevalidation = System.currentTimeMillis() - lastKeyRevalidatedAtMs >
            KEY_REVALIDATE_INTERVAL_MS

        if (PayloadCrypto.hasV3Key() && !dueForRevalidation) return@runCatching true

        if (dueForRevalidation) {
            runCatching {
                val fetched = fetchKeys(wantAll = false, did = deviceId)
                fetched.keys[deviceId]?.let { fresh ->
                    if (fresh.keyId != PayloadCrypto.primaryKeyId()) {
                        Log.w(
                            TAG,
                            "media key rotated (had ${PayloadCrypto.primaryKeyId()}, " +
                                "now ${fresh.keyId}) — re-registering"
                        )
                        PayloadCrypto.setPrimaryServerKey(fresh.keyId, fresh.raw)
                        // v1.23.33 (audit L-67 follow-through): the load+merge
                        // +persist runs under the same cache mutex as
                        // ensureAllKeys, so a concurrent owner-side refresh
                        // can't have its merge dropped by this write.
                        cacheMutex.withLock {
                            persistToCache((loadFromCache() ?: emptyMap()) + (deviceId to fresh))
                        }
                    }
                    lastKeyRevalidatedAtMs = System.currentTimeMillis()
                }
            }.onFailure {
                // Offline etc. — retry on the next tick.
                Log.i(TAG, "key revalidation deferred: ${it.message}")
            }
        }

        if (PayloadCrypto.hasV3Key()) return@runCatching true

        loadFromCache()?.let { keys ->
            keys[deviceId]?.let { own ->
                PayloadCrypto.setPrimaryServerKey(own.keyId, own.raw)
                // Owner phones also hold every other device's key already.
                registerAll(keys)
                return@runCatching true
            }
        }

        val fetched = fetchKeys(wantAll = false, did = deviceId)
        fetched.keys[deviceId]?.let { own ->
            PayloadCrypto.setPrimaryServerKey(own.keyId, own.raw)
            // v1.23.57 (full audit F-4): merge under the cache mutex like the
            // revalidation path above — this cold-start persist used to run
            // bare, so a concurrent ensureAllKeys merge could be DROPPED by
            // this single-key write and the owner's disk cache lost every
            // other device's key (in-memory keys survived; self-healing, but
            // offline-start decode was degraded until the next re-fetch).
            cacheMutex.withLock {
                persistToCache((loadFromCache() ?: emptyMap()) + (deviceId to own))
            }
            true
        } ?: false
    }

    /**
     * OWNER phone: fetch did=all in one call (get-or-creates a key for every
     * device doc on the Worker) and register each as a decode-only key.
     * Safe to call repeatedly; offline or 5xx returns Result.failure
     * (next tick retries) — v1.23.71: a refused Worker no longer reports
     * success the way the flattened empty-map used to.
     */
    suspend fun ensureAllKeys(): Result<Boolean> = runCatching {
        // v1.23.33 (audit L-67): load + merge + persist now run INSIDE the
        // cache mutex — parallel calls (presence tick + owner app open)
        // used to race their merges and DROP each other's freshly fetched
        // keys. The network fetch stays OUTSIDE the lock (nothing shared
        // about it); only the read-modify-write of the cache is critical.
        val fresh = fetchKeys(wantAll = true, did = null)
        cacheMutex.withLock {
            val cached = loadFromCache() ?: emptyMap()
            val merged = cached + fresh.keys
            // Also keep THIS phone's own primary from the merged set.
            merged[ownDeviceId()]?.let { PayloadCrypto.setPrimaryServerKey(it.keyId, it.raw) }
            registerAll(merged)
            if (fresh.keys.isNotEmpty()) persistToCache(merged)
            true
        }
    }

    // --- cache -------------------------------------------------------------

    // v1.23.33 (audit L-67): one lock for the whole cache read-modify-write
    // (load -> merge -> persist). persistMutex below only serializes the
    // physical write; THIS one keeps concurrent callers' merges from
    // clobbering each other.
    private val cacheMutex = Mutex()

    // v1.23.33 (audit M-53): last successful daily revalidation of this
    // device's keyId against the live Worker doc (0 = never; first call
    // after a cold start revalidates once).
    @Volatile
    private var lastKeyRevalidatedAtMs = 0L

    private data class DevKey(val keyId: String, val raw: ByteArray)

    /**
     * deviceId -> { keyId, keyB64 } from the on-disk cache (null if none).
     *
     * Round 2 fix (spine#1): suspend + IO-confined. This read (and the
     * persist below) used to run their blocking file work on the CALLER's
     * dispatcher while the caller holds cacheMutex — a Main-dispatcher
     * caller (SenderCaptureController's ViewModel-scope decode retry) did
     * main-thread disk reads/writes + fsync (jank/ANR class on slow flash)
     * and blocked every other key caller's thread. The coroutine mutex is
     * held across the withContext hop, so the read-modify-write stays
     * atomic; waiters SUSPEND instead of blocking their threads.
     */
    private suspend fun loadFromCache(): Map<String, DevKey>? = withContext(Dispatchers.IO) {
        runCatching {
            val f = cacheFile
            if (!f.exists() || f.length() < 6) return@runCatching null
            val blob = f.readBytes()
            val plain = when (blob[0].toInt()) {
                WRAP_KEYSTORE -> {
                    val wk = obtainWrapKey() ?: return@runCatching null
                    val iv = blob.copyOfRange(1, 13)
                    val ct = blob.copyOfRange(13, blob.size)
                    val c = Cipher.getInstance("AES/GCM/NoPadding")
                    c.init(Cipher.DECRYPT_MODE, wk, GCMParameterSpec(128, iv))
                    c.doFinal(ct)
                }
                WRAP_PLAIN -> blob.copyOfRange(1, blob.size)
                else -> return@runCatching null
            }
            val json = JSONObject(String(plain, Charsets.UTF_8))
            val out = mutableMapOf<String, DevKey>()
            // org.json.Iterator loop (keys() since API 1) — keySet() for-in hit
            // an ambiguous-iterator resolution on the CI compiler.
            val kit = json.keys()
            while (kit.hasNext()) {
                val did = kit.next()
                val e = json.optJSONObject(did) ?: continue
                val keyId = e.optString("keyId")
                val b64 = e.optString("key")
                if (keyId.isBlank() || b64.isBlank()) continue
                val raw = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: continue
                if (raw.size != 32) continue
                out[did] = DevKey(keyId, raw)
            }
            out
        }.getOrNull()
    }

    private val persistMutex = Any()

    // Round 2 fix (spine#1): suspend + IO-confined — same rationale as
    // loadFromCache above: the AtomicWrite chain is fsync-backed BLOCKING
    // I/O and used to run on the caller's dispatcher inside cacheMutex;
    // a Main-scope caller wrote disk ON the main thread. cacheMutex (a
    // coroutine mutex) is held across the hop, so concurrent merges stay
    // serialized exactly as before — waiters park coroutines, not threads.
    private suspend fun persistToCache(keys: Map<String, DevKey>) {
        // v1.23.77 (deep-audit plaintext ring): a latched Keystore failure
        // must not persist the key map AT ALL. The old fallback wrote the
        // WHOLE ring as WRAP_PLAIN plaintext into noBackupFilesDir — on the
        // OWNER phone that file held EVERY device's media key, defeating
        // the per-device enc3 design for one broken-Keystore phone. Keys
        // stay in-memory for this launch; the server /api/key re-fetch on
        // the next launch repopulates them (a missing cache is the everyday
        // first-launch path — the Worker is the source of truth and
        // get-or-creates keys, so it is fully recoverable). A cold
        // re-fetch beats an all-keys plaintext file.
        if (keystoreFailed) {
            Log.w(
                TAG,
                "Keystore broken — key-cache persist SKIPPED (in-memory only; " +
                    "will re-fetch from /api/key on next launch)"
            )
            return
        }
        // v1.22.14 (audit): serialized + atomic (tmp + rename). ensureOwnKey
        // and ensureAllKeys can persist from different threads (startup
        // chain vs owner refresh), and a crash mid-write used to leave a
        // truncated cache — recoverable (loadFromCache null → re-fetch) but
        // avoidable; concurrent writes could also interleave. The Signal/
        // History stores have had this exact treatment since v1.22.3.
        withContext(Dispatchers.IO) {
            synchronized(persistMutex) {
                runCatching {
                    val json = JSONObject()
                    for ((did, k) in keys) {
                        json.put(did, JSONObject().put("keyId", k.keyId).put("key", Base64.getEncoder().encodeToString(k.raw)))
                    }
                    val plain = json.toString().toByteArray(Charsets.UTF_8)
                    val wk = obtainWrapKey()
                    val out = if (wk != null) {
                        // v1.22.23 (audit): AndroidKeyStore keys are generated
                        // with setRandomizedEncryptionRequired(true) (the
                        // DEFAULT — we never disable it), so the Keystore itself
                        // creates and cryptographically binds a fresh random IV
                        // on every encryption init. A CALLER-supplied
                        // GCMParameterSpec IV is rejected with
                        // InvalidAlgorithmParameterException ("Caller-provided
                        // IV not permitted") — the old code hit exactly that on
                        // EVERY persist, and this runCatching swallowed it, so
                        // media_keys.bin was NEVER written: every cold start
                        // re-fetched over the network and an OFFLINE cold start
                        // downgraded new captures to the weaker enc2/enc1 keys.
                        // PendingAudioCrypto had the correct pattern all along:
                        // init WITHOUT an IV, then read the Keystore's own
                        // c.iv back and store it — the load path's [flag][12
                        // bytes iv][ct] layout already expects exactly this.
                        val c = Cipher.getInstance("AES/GCM/NoPadding")
                        c.init(Cipher.ENCRYPT_MODE, wk)
                        val iv = c.iv
                        byteArrayOf(WRAP_KEYSTORE.toByte()) + iv + c.doFinal(plain)
                    } else {
                        // v1.23.77 (deep-audit plaintext ring, race backstop):
                        // obtainWrapKey() just failed for the FIRST time (the
                        // latch was still false when the guard above passed) —
                        // same rule as the guard: write NOTHING rather than the
                        // whole key map in plaintext.
                        Log.w(
                            TAG,
                            "Keystore unavailable mid-persist — key cache NOT written " +
                                "(in-memory only; /api/key re-fetches on next launch)"
                        )
                        return@runCatching
                    }
                    cacheFile.parentFile?.mkdirs()
                    // v1.23.33 (audit M-62): the shared atomic write owns the
                    // tmp+rename dance; the mutex above still serializes CALLS.
                    if (!AtomicWrite.writeBytes(cacheFile, out)) {
                        Log.w(TAG, "cache persist failed (atomic write refused)")
                    }
                }.onFailure { Log.w(TAG, "cache persist failed: ${it.message}") }
            }
        }
    }

    private fun registerAll(keys: Map<String, DevKey>) {
        for ((_, k) in keys) PayloadCrypto.addServerKey(k.keyId, k.raw)
    }

    private suspend fun ownDeviceId(): String =
        runCatching { settingsStore.data.first().deviceId }.getOrNull().orEmpty()

    // --- network -----------------------------------------------------------

    private data class FetchedKeys(val keys: Map<String, DevKey>)

    /**
     * GET /api/key — with the Firebase ID token + App Check headers.
     * did=all (owner) -> { keys: { did: {keyId, key} } }
     * did=<deviceId>   -> { keyId, key }  (normalized into a one-entry map)
     */
    private suspend fun fetchKeys(wantAll: Boolean, did: String?): FetchedKeys =
        withContext(Dispatchers.IO) {
            val url = URL(
                if (wantAll) "${Constants.PUSH_BASE_URL}/api/key?did=all"
                else "${Constants.PUSH_BASE_URL}/api/key?did=${did.orEmpty().trim()}"
            )
            val conn = url.openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "GET"
                attachAuthHeaders(conn)
                val code = conn.responseCode
                if (code != 200) {
                    // v1.23.71 (audit follow-through): a non-200 is an ERROR,
                    // not "no keys". The old flattening into an empty map made
                    // ensureAllKeys return TRUE on a 5xx — the owner phone
                    // believed its key ring was ensured when the Worker had
                    // just refused, and the revalidation path logged the same
                    // "deferred" line as an offline phone. Throwing routes
                    // every caller down the honest Result.failure path
                    // (SignalApp logs "deferred", SenderCaptureController
                    // still retries the decode once, the kid falls back to
                    // the enc2/enc1 generations for this launch) — exactly
                    // the same retry-next-tick behavior, now with a truthful
                    // signal. A 200 whose JSON simply carries no usable key
                    // entry STILL returns empty — that is the genuine
                    // "no keys" verdict and keeps its old meaning.
                    throw IllegalStateException("/api/key responded $code")
                }
                // v1.23.57 (full audit F-9): close the response-body reader
                // (readText does NOT close it; disconnect only releases the
                // socket later).
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val out = mutableMapOf<String, DevKey>()
                val all = json.optJSONObject("keys")
                if (all != null) {
                    val ait = all.keys()
                    while (ait.hasNext()) {
                        val d = ait.next()
                        val e = all.optJSONObject(d) ?: continue
                        val keyId = e.optString("keyId")
                        val raw = runCatching { Base64.getDecoder().decode(e.optString("key")) }.getOrNull()
                        if (keyId.isNotBlank() && raw != null && raw.size == 32) {
                            out[d] = DevKey(keyId, raw)
                        }
                    }
                } else {
                    val keyId = json.optString("keyId")
                    val raw = runCatching { Base64.getDecoder().decode(json.optString("key")) }.getOrNull()
                    val d = did.orEmpty().trim()
                    if (keyId.isNotBlank() && raw != null && raw.size == 32 && d.isNotBlank()) {
                        out[d] = DevKey(keyId, raw)
                    }
                }
                FetchedKeys(out)
            } finally {
                conn.disconnect()
            }
        }

    /** Bearer ID token + X-Firebase-AppCheck (both best-effort). */
    private suspend fun attachAuthHeaders(conn: HttpURLConnection) {
        runCatching {
            FirebaseAuth.getInstance().currentUser?.getIdToken(false)?.await()?.token
        }.getOrNull()?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
        runCatching {
            FirebaseAppCheck.getInstance().getAppCheckToken(false).await().token
        }.getOrNull()?.let { conn.setRequestProperty("X-Firebase-AppCheck", it) }
    }

    companion object {
        private const val TAG = "MediaKeyStore"
        private const val CACHE_NAME = "media_keys.bin"
        private const val KEY_ALIAS = "media_key_wrap_v1"
        // v1.23.33 (audit M-53): re-read the live key doc at most once a day
        // (and on the first call after process start) instead of trusting
        // the disk cache forever.
        private const val KEY_REVALIDATE_INTERVAL_MS = 24L * 60 * 60 * 1000
        // Int (not Byte): the when-subject in loadFromCache is Int.
        private const val WRAP_KEYSTORE = 1
        private const val WRAP_PLAIN = 2
    }
}
