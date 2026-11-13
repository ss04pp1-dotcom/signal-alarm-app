package com.signal.receiver.firebase

import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

/**
 * v1.23.59 (RT-D) — THE SIGNALS + PRESENCE HTTPS BRIDGE CLIENT.
 *
 * The 2026-11-13 field report on v1.23.58 proved the remaining hole is
 * the same one RT-C closed for realtime sessions, now on the SIGNALS
 * path: the kid's Firestore gRPC channel dies silently on the BD carrier
 * NAT, a screenshot/photo capture completes in 1-3 s locally, and then
 * the RESULT write rides the dead channel — 25 s stall -> kick -> 10 s
 * stall -> screenshot_upload_timeout, while the JPEG sits in the kid's
 * memory and the owner's card shows failure. Catch-up's page-0 query is
 * direct-only (an FCM-held ROM waits for the 15-min heartbeat), and the
 * heartbeat's lastSeen write has NO fallback lane at all when the device
 * doc exists in paired state (pair/register 409s device_exists BY
 * DESIGN) — so lastSeen froze and the owner's CHECK banner reported
 * "phone is deeply asleep" while the phone was awake.
 *
 * This object is the app-side half of the Worker's three new routes
 * (same host, same auth shape as /api/turn and the rt-bridge — Bearer
 * ID token + best-effort App Check header, one fresh HTTPS request per
 * call, no gRPC stream, no SDK channel state):
 *
 *   [writeSignal]     -> /api/sig-bridge/write — the kid's result fields
 *                        on ITS OWN command doc (already-ENCRYPTED payload
 *                        strings; the bridge relays ciphertext exactly
 *                        like rec-bridge).
 *   [fetchPending]    -> /api/sig-bridge/pending — the newest 50 commands
 *                        addressed to this did, dispatch fields only.
 *   [refreshPresence] -> /api/dev-bridge/write — liveness fields on the
 *                        caller's OWN device doc, lastSeen SERVER-stamped
 *                        (identity/pairing fields are not in the Worker's
 *                        schema at all).
 *
 * Every caller uses these ONLY as a FALLBACK after the direct Firestore
 * write failed, so a healthy phone never pays the extra hop.
 */
object SignalBridgeClient {
    private const val TAG = "SignalBridgeClient"
    private const val CONNECT_MS = 4_000
    private const val READ_MS = 10_000

    /**
     * v1.23.59: one row of /api/sig-bridge/pending — exactly the fields
     * SignalsListener's parse + dispatch funnel consume. [createdAtMs] is
     * the doc's createdAt as epoch millis (parsed from the Worker's
     * RFC3339 string); [status] is the raw doc status or null.
     */
    data class PendingSignal(
        val signalId: String,
        val type: String,
        val title: String,
        val message: String,
        val senderName: String?,
        val createdAtMs: Long,
        val status: String?,
    )

    /**
     * v1.23.59 (RT-D): the gate against a hot loop — catchUp's bridge
     * fallback fires at most this often per process regardless of how
     * many wake paths stack up (the Worker's own per-did rate limit is
     * the server-side backstop, this keeps the phone polite).
     */
    private val lastPendingPollAt = AtomicLong(0L)
    private const val PENDING_POLL_MIN_GAP_MS = 60_000L

    /**
     * PURE (only org.json + java.time) — covered by the JVM
     * SignalBridgeParseTest. Parses the Worker's /api/sig-bridge/pending
     * response. Null on any shape deviation; an absent createdAt maps to
     * the caller's "now" (the same tolerance SignalsListener.parse gives
     * a doc with no timestamp — a command that cannot be dated is still
     * dispatched, the dedupe + terminal gates do the real filtering).
     */
    fun parsePendingList(body: String, nowMs: Long): List<PendingSignal>? = runCatching {
        val root = JSONObject(body)
        if (!root.optBoolean("ok", false)) return@runCatching null
        val arr = root.optJSONArray("signals") ?: return@runCatching null
        buildList<PendingSignal> {
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val id = s.optString("signalId")
                if (id.isEmpty()) continue
                val createdRaw = s.optString("createdAt", "")
                val createdAtMs = runCatching {
                    if (createdRaw.isNotEmpty()) java.time.Instant.parse(createdRaw).toEpochMilli()
                    else nowMs
                }.getOrElse { nowMs }
                add(
                    PendingSignal(
                        signalId = id,
                        type = s.optString("type"),
                        title = s.optString("title"),
                        message = s.optString("message"),
                        senderName = if (s.isNull("senderName")) null
                        else s.optString("senderName").ifEmpty { null },
                        createdAtMs = createdAtMs,
                        status = if (s.isNull("status")) null
                        else s.optString("status").ifEmpty { null },
                    )
                )
            }
        }
    }.getOrNull()

    /**
     * Write the kid's result fields on ITS OWN command doc through the
     * Worker. [fields] values must be String or Boolean — the Worker's
     * schema accepts exactly the kid-writable result fields with the
     * rules' caps (mediaFieldsBounded). Payload values are the app's
     * ENCRYPTED envelope strings, never plaintext. The caller bounds the
     * whole call (withTimeoutOrNull at the ladder level); the socket
     * timeouts below are the inner bound.
     */
    suspend fun writeSignal(
        app: SignalApp,
        signalId: String,
        fields: Map<String, Any?>,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val token = currentIdToken() ?: throw IOException("no id token")
            val body = JSONObject().put("signalId", signalId)
            for ((k, v) in fields) {
                when (v) {
                    is String -> body.put(k, v)
                    is Boolean -> body.put(k, v)
                    else -> throw IOException("unsupported bridge field type: $k")
                }
            }
            val resp = postJson(Constants.SIG_BRIDGE_WRITE_URL, token, body)
            if (!resp.optBoolean("ok", false)) {
                throw IOException("sig-bridge rejected: " + resp.optString("error", "?"))
            }
        }.onFailure {
            Log.w(TAG, "sig-bridge write failed for $signalId: ${it.message}")
        }
    }

    /**
     * One poll of the kid's pending commands through the Worker — the
     * D3 lane catchUp falls back to when its page-0 direct query times
     * out. Null = the poll itself failed (network / auth / shape / rate
     * gate) — the caller then behaves exactly like the old catch-up
     * failure. An EMPTY list is a SUCCESSFUL empty poll.
     */
    suspend fun fetchPending(app: SignalApp, deviceId: String): List<PendingSignal>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val now = System.currentTimeMillis()
                if (now - lastPendingPollAt.get() < PENDING_POLL_MIN_GAP_MS) {
                    Log.i(TAG, "pending poll skipped — rate gate")
                    return@runCatching null
                }
                val token = currentIdToken() ?: return@runCatching null
                val body = JSONObject().put("deviceId", deviceId)
                val resp = postJson(Constants.SIG_BRIDGE_PENDING_URL, token, body)
                if (!resp.optBoolean("ok", false)) return@runCatching null
                lastPendingPollAt.set(now)
                parsePendingList(resp.toString(), System.currentTimeMillis())
            }.getOrElse {
                Log.w(TAG, "pending poll failed: ${it.message}")
                null
            }
        }

    /**
     * Refresh the caller's OWN device-doc liveness through the Worker —
     * the D4 lane the heartbeat falls back to when BOTH the direct write
     * and the pairing channel refuse (the paired-doc 409). [fields] may
     * carry appVersion / net / wifi / batt / chg / perm — the Worker
     * stamps lastSeen + updatedAt itself and its schema has no identity
     * fields at all, so this can never race or forge the pairing state.
     */
    suspend fun refreshPresence(
        app: SignalApp,
        deviceId: String,
        fields: Map<String, Any?>,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val token = currentIdToken() ?: throw IOException("no id token")
            val body = JSONObject().put("deviceId", deviceId)
            for ((k, v) in fields) {
                when (v) {
                    is String -> body.put(k, v)
                    is Boolean -> body.put(k, v)
                    is Int -> body.put(k, v)
                    is Long -> body.put(k, v)
                    is Map<*, *> -> {
                        val perm = JSONObject()
                        @Suppress("UNCHECKED_CAST")
                        for ((pk, pv) in (v as Map<String, Boolean>)) perm.put(pk, pv)
                        body.put(k, perm)
                    }
                    else -> throw IOException("unsupported presence field type: $k")
                }
            }
            val resp = postJson(Constants.DEV_BRIDGE_WRITE_URL, token, body)
            if (!resp.optBoolean("ok", false)) {
                throw IOException("dev-bridge rejected: " + resp.optString("error", "?"))
            }
        }.onFailure {
            Log.w(TAG, "dev-bridge presence failed for $deviceId: ${it.message}")
        }
    }

    /**
     * v1.23.60 (RT-E): ONE live chunk over the Worker's
     * /api/live-bridge/write — the out-of-band lane
     * writeLiveChunkResilient escalates to when the direct .set() rides
     * a dead gRPC channel (the LIVE fallback streams + the file
     * manager's chunked downloads). [data] is the ALREADY-ENCRYPTED
     * PayloadCrypto envelope — the bridge relays ciphertext exactly like
     * every other lane; the Worker stamps did/createdAt/expiresAt from
     * its own authority and pins the hybrid doc shape server-side.
     * Client-side caps mirror the Worker's (and the rules'): a stream id
     * outside the chunk alphabet or an envelope at the 900k cap fails
     * fast instead of burning a round trip.
     */
    suspend fun writeLiveChunk(
        app: SignalApp,
        streamId: String,
        seq: Int,
        kind: String,
        data: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!streamId.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))) {
                throw IOException("bad streamId for live-bridge")
            }
            if (seq < 0 || seq > 4095) throw IOException("bad seq for live-bridge")
            if (data.isEmpty() || data.length >= 900_000) {
                throw IOException("bad data length for live-bridge")
            }
            val token = currentIdToken() ?: throw IOException("no id token")
            val body = JSONObject()
                .put("streamId", streamId)
                .put("seq", seq)
                .put("kind", kind)
                .put("data", data)
            val resp = postJson(Constants.LIVE_BRIDGE_WRITE_URL, token, body)
            if (!resp.optBoolean("ok", false)) {
                throw IOException("live-bridge rejected: " + resp.optString("error", "?"))
            }
        }.onFailure {
            Log.w(TAG, "live-bridge write failed for $streamId seq=$seq: ${it.message}")
        }
    }

    /**
     * The caller's Firebase ID token — the same self-contained fetch
     * RealtimeSignaling.bridgePost uses (tokens FIRST, then the request,
     * so a mid-await cancellation never fires an auth-less call).
     */
    private suspend fun currentIdToken(): String? = runCatching {
        com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
            ?.getIdToken(false)?.await()?.token
    }.getOrNull()

    /**
     * One plain-HTTPS POST — mirrors PairLinkClient.postJson (proven on
     * the pairing routes since v1.19.1) plus the App Check header the
     * rt-bridge carries (best-effort: the Worker is in observation mode).
     * The response body is parsed as JSON ({} on blank / unparseable);
     * HTTP errors are logged and RETURNED as the parsed body so callers
     * can surface the Worker's honest error.
     */
    private suspend fun postJson(urlStr: String, bearer: String, body: JSONObject): JSONObject {
        val appCheckToken = runCatching {
            com.google.firebase.appcheck.FirebaseAppCheck.getInstance()
                .getAppCheckToken(false)?.await()?.token
        }.getOrNull()?.takeIf { it.isNotBlank() }
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = CONNECT_MS
            conn.readTimeout = READ_MS
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Sig-Bridge-Client", "signal-alarm")
            conn.setRequestProperty("Authorization", "Bearer $bearer")
            if (appCheckToken != null) {
                conn.setRequestProperty("X-Firebase-AppCheck", appCheckToken)
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                Log.w(TAG, "$urlStr -> $code $text")
            }
            if (text.isBlank()) JSONObject()
            else runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        } finally {
            conn.disconnect()
        }
    }
}
