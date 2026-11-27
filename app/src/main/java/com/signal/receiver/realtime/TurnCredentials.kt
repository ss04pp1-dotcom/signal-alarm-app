package com.signal.receiver.realtime

import android.content.Context
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.signal.receiver.util.Constants
import com.signal.receiver.util.SignalClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * v1.10.7 REALTIME — dynamic TURN relay credentials, fetched from the
 * Cloudflare Worker's /api/turn endpoint.
 *
 * WHY THIS EXISTS
 * ===============
 * Realtime (WebRTC) sessions between the two phones kept FAILING even when
 * the signaling completed perfectly: the ICE exchange only ever produced
 * host + srflx candidates — never a relay candidate — because the app's
 * only TURN server, the free openrelay.metered.ca, is DEAD (its DNS now
 * resolves to a TEST-NET placeholder address). Two phones behind BD carrier
 * NATs / an AP-isolated WiFi cannot reach each other without a relay, so
 * every session died in ICE.
 *
 * The fix: the Worker (same Cloudflare account that already pushes the FCM
 * signals) mints short-lived credentials for Cloudflare's own anycast TURN
 * fleet (turn.cloudflare.com, UDP 3478/443 + TCP 80/443 — reachable from
 * BD). Both sides fetch them right before building their PeerConnection.
 *
 * FAILURE IS NON-FATAL: when the endpoint is not configured (503), the
 * network is down, or the fetch is slow, callers fall back to the static
 * STUN list — realtime then behaves exactly like v1.10.6 (works only on
 * friendly NATs) instead of being broken outright.
 *
 * Caching: credentials live 12 h server-side; this cache keeps them 10 h
 * in memory + on disk, so a realtime session adds at most one tiny HTTP
 * request every 10 hours — never on the critical path twice.
 */
object TurnCredentials {

    private const val TAG = "TurnCredentials"
    private const val CACHE_FILE = "turn_ice_servers.json"
    /** v1.23.47 (full-project audit F-23): the Keystore alias that seals
     *  the credential cache at rest. */
    private const val TURN_CACHE_ALIAS = "turn_cred_wrap"
    private const val FETCH_TIMEOUT_MS = 4_000L
    /** v1.14.0: retries for one cold fetch (see [iceServersJson]). */
    private const val FETCH_ATTEMPTS = 3
    private const val CACHE_TTL_MS = 10 * 60 * 60 * 1000L // 10 h (creds live 12 h)
    /** v1.15.2: safety margin subtracted from a credential's REAL expiry
     *  before trusting it for caching — clock skew + in-flight time. */
    private const val EXPIRY_SAFETY_MS = 30 * 60 * 1000L
    /** v1.15.2: when a SHARED credential JSON carries no expiresAt (old
     *  worker), assume the worst case — it was minted at the very start of
     *  the worker's serving window, so only ~1 h of life is provable. */
    private const val SHARED_FALLBACK_TTL_MS = 60 * 60 * 1000L

    @Volatile
    private var memoryCache: String? = null

    /**
     * Round 2 fix (rtclient#5): single-flight for the cold fetch. The
     * session-start fetch and the SignalApp presence-tick prewarm can both
     * cold-miss at once; both used to run the full 3 x 4 s fetch ladder in
     * parallel and write the cache twice. The second caller now waits for
     * the first and reuses the winner's result.
     */
    private val fetchMutex = Mutex()

    /**
     * Round 2 fix (rtclient#4): is this cached credential JSON already dead
     * by its OWN server-declared expiry (evaluated on the skew-safe
     * [SignalClock] now)? A wall clock stepped BACKWARD (NTP correcting a
     * phone that ran hours ahead — the documented wild skew class) inflated
     * every ttl computation and the caches served 401-ing credentials for
     * hours (the round-1 "cached-forever credentials" theme: expired creds
     * = failed relay retry loops). On a healthy clock this NEVER fires — the
     * ttl was already expiresAt minus a 30 min safety margin — so it is
     * purely the skew/dead-credential safety net and never contradicts the
     * cacheTtlFor "a dying cred is still better than none" clamp.
     */
    private fun credentialDead(json: String, now: Long): Boolean {
        val expiresAt = runCatching { JSONObject(json).optLong("expiresAt", 0L) }.getOrDefault(0L)
        return expiresAt > 0L && now >= expiresAt
    }

    /**
     * v1.17.3 (audit F3): when the IN-MEMORY copy expires. The kid phone's
     * process lives for DAYS (persistent foreground service + heartbeat
     * worker), and the old memoryCache was served FOREVER once set: after
     * ~12 h of uptime every new session built its PeerConnection with
     * DEAD credentials, gathered relay=0 and could only connect on
     * NAT-friendly networks (the "realtime worked yesterday, fails today
     * until I restart the app" failure). The disk cache always had a
     * TTL — now the memory one dies with it.
     */
    @Volatile
    private var memoryCacheExpiresAt = 0L

    /**
     * v1.17.3 (audit F3): put a credential JSON into the memory cache with
     * its REAL remaining life (from expiresAt when the worker reports it,
     * otherwise [fallbackMs] — for a disk hit that is the disk entry's own
     * remaining life, so memory never outlives disk).
     */
    private fun rememberInMemory(json: String, fallbackMs: Long = CACHE_TTL_MS) {
        memoryCache = json
        // Round 2 fix (rtclient#4): the expiry stamp rides the skew-safe
        // clock — a wall clock stepped backward mid-process must not extend
        // the memory cache past the credential's real life (see
        // [credentialDead]).
        memoryCacheExpiresAt = SignalClock.nowMs() + cacheTtlFor(json, fallbackMs)
    }

    /**
     * The raw `{"iceServers":[...]}` JSON (cached), or null when no
     * credentials are available right now. Always cheap: disk/memory cache
     * first, network only on a miss.
     *
     * v1.14.0: the fetch now RETRIES (3 attempts, 800 ms apart). A single
     * 4 s attempt was too fragile: on the user's same-WiFi network the one
     * request that decides whether the session can relay at all sometimes
     * lost the race — and a session without relay candidates is exactly
     * the "both phones on one WiFi can never connect" failure.
     */
    suspend fun iceServersJson(context: Context): String? = withContext(Dispatchers.IO) {
        // v1.17.3 (audit F3): the memory copy now EXPIRES like the disk one.
        // Round 2 fix (rtclient#4): every "now" is the skew-safe SignalClock
        // and a credential past its own server-declared expiry is refused —
        // see [credentialDead].
        val now = SignalClock.nowMs()
        val mem = memoryCache
        if (mem != null && (now >= memoryCacheExpiresAt || credentialDead(mem, now))) {
            Log.i(TAG, "in-memory TURN credentials expired — refetching")
            memoryCache = null
            memoryCacheExpiresAt = 0L
        } else if (mem != null) {
            return@withContext mem
        }
        val cached = readCache(context)
        if (cached != null) {
            // The memory entry dies exactly when the DISK entry dies (its
            // own remaining life) — never later.
            rememberInMemory(cached.first, cached.second)
            return@withContext cached.first
        }
        // Round 2 fix (rtclient#5): single-flight fetch (see [fetchMutex]) —
        // the cache is re-checked INSIDE the lock so a caller that waited
        // for the winner reuses its result instead of re-running the ladder.
        // A cache-derived result keeps its own bookkeeping (the disk entry's
        // remaining life); only a genuinely fresh fetch writes the caches.
        var fresh = false
        val fetched = fetchMutex.withLock {
            val mem2 = memoryCache
            if (mem2 != null) return@withLock mem2
            val disk = readCache(context)
            if (disk != null) {
                rememberInMemory(disk.first, disk.second)
                return@withLock disk.first
            }
            fresh = true
            fetchWithRetries()
        }
        if (fetched != null && fresh) {
            rememberInMemory(fetched)
            // v1.15.2: cache by the credential's REAL remaining life when the
            // worker reports expiresAt — never a blind 10 h over an expiry.
            writeCache(context, fetched, cacheTtlFor(fetched))
        } else if (fetched == null) {
            Log.w(TAG, "TURN credentials unavailable after $FETCH_ATTEMPTS attempts — falling back to STUN-only")
        }
        fetched
    }

    /**
     * v1.14.0: the cold fetch RETRIES (3 attempts, 800 ms apart). A single
     * 4 s attempt was too fragile: on the user's same-WiFi network the one
     * request that decides whether the session can relay at all sometimes
     * lost the race — and a session without relay candidates is exactly
     * the "both phones on one WiFi can never connect" failure.
     * Round 2 fix (rtclient#5): extracted so the single-flight mutex can
     * wrap it; behavior unchanged.
     */
    private suspend fun fetchWithRetries(): String? {
        var fetched: String? = null
        var attempt = 0
        while (fetched == null && attempt < FETCH_ATTEMPTS) {
            attempt++
            fetched = withTimeoutOrNull(FETCH_TIMEOUT_MS) { fetchFresh() }
            if (fetched == null && attempt < FETCH_ATTEMPTS) delay(800)
        }
        return fetched
    }

    // ---------------------------------------------------------------- cache

    /**
     * v1.15.2: the cache entry carries its own ttlMs. Entries written by
     * older versions (and by the plain own-fetch path when the worker did
     * not report an expiry) have no ttlMs and default to [CACHE_TTL_MS] —
     * byte-compatible with every cache file already on a phone.
     * v1.17.3 (audit F3): returns the json PLUS the entry's REMAINING
     * life, so the memory cache (see [rememberInMemory]) expires together
     * with the disk entry instead of living forever.
     */
    private fun readCache(context: Context): Pair<String, Long>? = runCatching {
        val f = File(context.filesDir, CACHE_FILE)
        if (!f.exists()) return null
        // v1.23.47 (full-project audit F-23): the cache file is a SEALED
        // envelope (MARKER+IV+GCM under [TURN_CACHE_ALIAS]). It used to be
        // a plaintext JSON holding the live TURN username+credential for
        // up to 10 h — a rooted-phone reader could burn the owner's TURN
        // quota or redirect relay traffic the whole window. Legacy
        // plaintext caches (pre-v1.23.47) still read; the next write
        // seals them. A Corrupt envelope (rotated/lost Keystore key) drops
        // the cache — the caller sees a plain cache miss and re-fetches.
        val text = when (
            val r = com.signal.receiver.audio.PendingAudioCrypto
                .readEnvelope(f, TURN_CACHE_ALIAS)
        ) {
            is com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Decrypted ->
                r.bytes.toString(Charsets.UTF_8)
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.NotEncrypted ->
                f.readText()
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Corrupt -> {
                Log.w(TAG, "TURN cache corrupt (Keystore key lost?) — refetching")
                runCatching { f.delete() }
                return null
            }
            // Round 2 fix (callrec handoff): transient Keystore — the
            // cache file stays (it may decrypt next time); plain miss now.
            com.signal.receiver.audio.PendingAudioCrypto.ReadResult.KeyUnavailable -> {
                Log.w(TAG, "Keystore busy — TURN cache kept, refetching")
                return null
            }
        }
        val obj = JSONObject(text)
        val fetchedAt = obj.optLong("fetchedAt", 0L)
        val ttlMs = obj.optLong("ttlMs", CACHE_TTL_MS)
        val json = obj.optString("iceServers", "")
        // Round 2 fix (rtclient#4): skew-safe now + the dead-credential gate
        // (see [credentialDead]). Entries written before this fix carry a
        // plain-wall-clock stamp — both approximate true time, and the
        // expiresAt gate bounds any disagreement.
        val now = SignalClock.nowMs()
        val remaining = ttlMs - (now - fetchedAt)
        if (remaining > 0 && json.isNotBlank() && !credentialDead(json, now)) {
            json to remaining
        } else null
    }.getOrNull()

    private fun writeCache(context: Context, json: String, ttlMs: Long = CACHE_TTL_MS) {
        // v1.23.47 (audit F-23): sealed write (see readCache). A Keystore
        // refusal drops the CACHE, never the session — the caller treats a
        // cache miss as a plain re-fetch (~1 s), and the v1.23.45 R-1
        // share-through-the-session-doc path still covers the kid.
        val payload = JSONObject()
            // Round 2 fix (rtclient#4): the stamp rides the skew-safe clock so
            // the ttl math reads the same time base on the way back in
            // [readCache].
            .put("fetchedAt", SignalClock.nowMs())
            .put("ttlMs", ttlMs)
            .put("iceServers", json)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val ok = com.signal.receiver.audio.PendingAudioCrypto.writeEncrypted(
            File(context.filesDir, CACHE_FILE), payload, TURN_CACHE_ALIAS
        )
        if (!ok) {
            Log.w(TAG, "sealed TURN cache write failed — not caching this fetch (audit F-23)")
        }
    }

    /**
     * v1.15.2: how long a credential JSON may be cached, from its optional
     * expiresAt (epoch ms, served by worker v1.15.2+). No expiresAt -> the
     * classic 10 h (an own fresh fetch — the worker's window trims the
     * worst case). Otherwise: remaining life minus a safety margin, never
     * more than 10 h and never below 5 min (a dying cred is still better
     * than none for the session that is starting right now).
     */
    private fun cacheTtlFor(json: String, fallbackMs: Long = CACHE_TTL_MS): Long {
        val expiresAt = runCatching {
            JSONObject(json).optLong("expiresAt", 0L)
        }.getOrDefault(0L)
        if (expiresAt <= 0L) return fallbackMs
        val remaining = expiresAt - SignalClock.nowMs() - EXPIRY_SAFETY_MS
        return remaining.coerceIn(5 * 60 * 1000L, CACHE_TTL_MS)
    }

    // ---------------------------------------------------------------- fetch

    private suspend fun fetchFresh(): String? {
        // v1.23.33 (audit M-02): the two token fetches below are the ONLY
        // suspension points. The old single runCatching swallowed the
        // TimeoutCancellationException that withTimeoutOrNull delivers
        // mid-await, so the block kept running in a CANCELLED state —
        // straight into the blocking HTTP call, now WITHOUT the auth
        // header (the interrupted await returned null), hogging an IO
        // thread for up to 8 s (connect+read timeouts). Tokens are now
        // fetched FIRST and an ensureActive() gate stands in front of
        // the HTTP section — a cancelled caller can no longer fire a
        // doomed, auth-less request.
        val idToken = runCatching {
            FirebaseAuth.getInstance().currentUser
                ?.getIdToken(false)?.await()?.token
        }.getOrNull()
        val appCheckToken = runCatching {
            com.google.firebase.appcheck.FirebaseAppCheck.getInstance()
                .getAppCheckToken(false)?.await()?.token
        }.getOrNull()?.takeIf { it.isNotBlank() }
        // A cancelled/timed-out caller must not start the request at all.
        currentCoroutineContext().ensureActive()
        return runCatching {
        val conn = URL(Constants.PUSH_TURN_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 4_000
            conn.readTimeout = 4_000
            conn.setRequestProperty("X-Turn-Client", "signal-alarm")
            if (!idToken.isNullOrBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $idToken")
            }
            if (appCheckToken != null) {
                conn.setRequestProperty("X-Firebase-AppCheck", appCheckToken)
            }
            val code = conn.responseCode
            if (code != 200) {
                Log.i(TAG, "/api/turn responded $code — not using TURN this session")
                return null
            }
            val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val parsed = JSONObject(body)
            val servers = parsed.optJSONArray("iceServers") ?: return null
            if (servers.length() == 0) return null
            // v1.15.2: preserve expiresAt (worker v1.15.2+) — it rides along
            // to the disk cache decision AND to any phone this JSON is shared
            // with, so every holder caches by the credential's REAL life.
            val out = JSONObject().put("iceServers", servers)
            val expiresAt = parsed.optLong("expiresAt", 0L)
            if (expiresAt > 0L) out.put("expiresAt", expiresAt)
            out.toString()
        } finally {
            conn.disconnect()
        }
        }.getOrNull()
    }

    /**
     * v1.23.17: drop every cached credential (memory + disk). Called when a
     * relay-capable session still produced ZERO relay candidates on THIS
     * phone — the signature of a DEAD credential: the Worker's pre-v1.23.17
     * cache could serve an already-expired credential with a fresh-looking
     * expiresAt (it stamped serve-time + 12 h on a credential minted hours
     * earlier), and this cache then honored that lie for up to 10 MORE
     * hours — every relay allocation 401'd and realtime died on carrier
     * NATs until the app was restarted. Invalidating costs the NEXT session
     * one fresh fetch (~1 s); it only ever runs after a session already
     * failed, so a live session is never disturbed. A false positive (TURN
     * merely blocked by the network, credential fine) loses nothing but
     * that same single re-fetch.
     */
    fun invalidate(context: Context) {
        memoryCache = null
        memoryCacheExpiresAt = 0L
        runCatching { File(context.filesDir, CACHE_FILE).delete() }
            .onFailure { Log.w(TAG, "TURN cache delete failed: ${it.message}") }
        Log.i(TAG, "TURN credential cache invalidated — this side produced 0 relay candidates")
    }

    /**
     * v1.15.2 KID-SIDE SEEDING: cache a credential JSON that arrived via the
     * session doc (the owner's copy — see RealtimeService). Without this,
     * a kid whose own network blocks the credential endpoint re-fails its
     * 3-attempt fetch (~13.6 s) and re-polls the doc on EVERY session; with
     * it, the next session resolves credentials instantly from disk.
     * The TTL honors expiresAt when present; without it (old worker) only
     * 1 h is provably safe, because the owner's copy may be near the end of
     * the worker's serving window.
     */
    fun seedFromShared(context: Context, json: String?) {
        if (json.isNullOrBlank()) return
        runCatching {
            val servers = JSONObject(json).optJSONArray("iceServers")
            if (servers == null || servers.length() == 0) return
            rememberInMemory(json, SHARED_FALLBACK_TTL_MS)
            writeCache(context, json, cacheTtlFor(json, SHARED_FALLBACK_TTL_MS))
            Log.i(TAG, "seeded TURN cache from owner-shared credentials")
        }.onFailure { Log.w(TAG, "TURN seed failed: ${it.message}") }
    }
}
