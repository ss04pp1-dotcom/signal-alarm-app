package com.signal.receiver.realtime

import android.content.Context
import android.util.Log
import com.signal.receiver.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
    private const val FETCH_TIMEOUT_MS = 4_000L
    /** v1.14.0: retries for one cold fetch (see [iceServersJson]). */
    private const val FETCH_ATTEMPTS = 3
    private const val CACHE_TTL_MS = 10 * 60 * 60 * 1000L // 10 h (creds live 12 h)

    @Volatile
    private var memoryCache: String? = null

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
        memoryCache?.let { return@withContext it }
        val cached = readCache(context)
        if (cached != null) {
            memoryCache = cached
            return@withContext cached
        }
        var fetched: String? = null
        var attempt = 0
        while (fetched == null && attempt < FETCH_ATTEMPTS) {
            attempt++
            fetched = withTimeoutOrNull(FETCH_TIMEOUT_MS) { fetchFresh() }
            if (fetched == null && attempt < FETCH_ATTEMPTS) delay(800)
        }
        if (fetched != null) {
            memoryCache = fetched
            writeCache(context, fetched)
        } else {
            Log.w(TAG, "TURN credentials unavailable after $attempt attempts — falling back to STUN-only")
        }
        fetched
    }

    // ---------------------------------------------------------------- cache

    private fun readCache(context: Context): String? = runCatching {
        val f = File(context.filesDir, CACHE_FILE)
        if (!f.exists()) return null
        val obj = JSONObject(f.readText())
        val fetchedAt = obj.optLong("fetchedAt", 0L)
        val json = obj.optString("iceServers", "")
        if (System.currentTimeMillis() - fetchedAt < CACHE_TTL_MS && json.isNotBlank()) json else null
    }.getOrNull()

    private fun writeCache(context: Context, json: String) {
        runCatching {
            File(context.filesDir, CACHE_FILE).writeText(
                JSONObject()
                    .put("fetchedAt", System.currentTimeMillis())
                    .put("iceServers", json)
                    .toString()
            )
        }.onFailure { Log.w(TAG, "TURN cache write failed: ${it.message}") }
    }

    // ---------------------------------------------------------------- fetch

    private fun fetchFresh(): String? = runCatching {
        val conn = URL(Constants.PUSH_TURN_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 4_000
            conn.readTimeout = 4_000
            conn.setRequestProperty("X-Turn-Client", "signal-alarm")
            val code = conn.responseCode
            if (code != 200) {
                Log.i(TAG, "/api/turn responded $code — not using TURN this session")
                return null
            }
            val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val parsed = JSONObject(body)
            val servers = parsed.optJSONArray("iceServers") ?: return null
            if (servers.length() == 0) return null
            JSONObject().put("iceServers", servers).toString()
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}
