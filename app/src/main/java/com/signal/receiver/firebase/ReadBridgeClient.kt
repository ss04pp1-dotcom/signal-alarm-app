package com.signal.receiver.firebase

import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * v1.23.61 (RT-F) — THE OWNER-SIDE READ BRIDGE.
 *
 * THE HOLE THIS CLOSES: every out-of-band lane from RT-C (v1.23.54)
 * through RT-E (v1.23.60) rescued the KID's writes and polls — but the
 * OWNER's reads stayed gRPC-only (snapshot listeners + the one-shot
 * last-chance reads). The owner rides the SAME BD carrier NAT: when the
 * owner's Firestore channel black-holes, an ALREADY-UPLOLOADED
 * screenshot dies as "capture lost" (the last-chance read stalls on the
 * same dead channel), the kid's LIVE VIEW answer never arrives (the
 * offer poll's readSession is direct-only), and the LIVE card freezes
 * mid-stream while the kid's chunks sit on the server. The 2026-11-13
 * post-mortems kept proving the kid side; this is the mirror.
 *
 * THE CURE — the same shape as every lane before it: ONE plain-HTTPS
 * POST to the Worker's /api/read-bridge/get carrying a doc path from a
 * fixed family (signals/<id> — command or live chunk — rt_sessions/<id>,
 * devices/<did>), answered by the service account with the collection's
 * read whitelist. Ownership is bound server-side exactly like the write
 * lanes (owner-role reads its command docs + every session it created;
 * a kid reads only docs that target it / its own device doc), missing
 * and foreign answer the same 404, App Check + per-identity rate limit
 * apply. The result feeds each caller's EXISTING idempotent consume
 * path — it never matters which transport delivered the read.
 *
 * FALLBACK-ONLY: every call site runs this AFTER a direct read failed
 * or stalled; a healthy phone never pays the hop.
 */
object ReadBridgeClient {
    private const val TAG = "ReadBridgeClient"

    /**
     * One bounded doc read. Null = the bridge could not answer (network /
     * auth / shape / rate gate / the doc is missing-or-foreign — the
     * route's same-shape 404 makes those indistinguishable BY DESIGN, no
     * oracle). The returned JSONObject is the doc's whitelisted field map
     * (unwrapped primitives: strings, numbers, booleans, ISO timestamp
     * strings, arrays).
     */
    suspend fun getDoc(
        app: SignalApp,
        path: String,
    ): JSONObject? = withContext(Dispatchers.IO) {
        runCatching {
            val token = currentIdToken() ?: return@runCatching null
            val body = JSONObject().put("path", path)
            val resp = BridgeTransport.postJson(Constants.READ_BRIDGE_GET_URL, token, body)
            if (!resp.optBoolean("ok", false)) return@runCatching null
            resp.optJSONObject("doc") ?: return@runCatching null
        }.getOrNull()
    }

    /**
     * The owner's out-of-band session read — feeds the exact same
     * [com.signal.receiver.realtime.RtSession] the kid-bridge parse
     * produces (one shared field mapping, RealtimeSignaling.parseSessionDoc).
     */
    suspend fun getSession(app: SignalApp, sessionId: String):
        com.signal.receiver.realtime.RtSession? {
        val doc = getDoc(app, "rt_sessions/" + sessionId) ?: return null
        return runCatching {
            com.signal.receiver.realtime.RealtimeSignaling.parseSessionDoc(doc)
        }.getOrNull()
    }

    /**
     * The owner's out-of-band signal-result read — the last rung of the
     * v1.23.37/40 last-chance ladders (a starved listener AND a stalled
     * one-shot get used to lose an already-uploaded screenshot).
     */
    suspend fun getSignalResult(
        app: SignalApp,
        signalId: String,
    ): FirestoreRepository.SignalResultOnce? {
        val doc = getDoc(app, "signals/" + signalId) ?: return null
        return parseSignalResultDoc(doc)
    }

    /**
     * One live chunk over the bridge — the starved-poller's fetch inside
     * FirestoreRepository.observeLiveChunks. Returns (kind, data) where
     * data is the ALREADY-ENCRYPTED envelope string, byte-identical to
     * what the listener path delivers. Null = missing / unreadable.
     */
    suspend fun getLiveChunk(
        app: SignalApp,
        streamSignalId: String,
        seq: Int,
    ): Pair<String, String>? {
        val doc = getDoc(app, "signals/" + streamSignalId + "__c" + seq) ?: return null
        return parseLiveChunkDoc(doc)
    }

    /**
     * The owner's out-of-band device read — the CHECK diagnostic's
     * fallback when peekDeviceStatus's direct get stalls. Returns the
     * liveness/status whitelist as a plain map (same shape
     * DocumentSnapshot.data gives the direct path).
     */
    suspend fun getDevice(app: SignalApp, deviceId: String): Map<String, Any?>? {
        val doc = getDoc(app, "devices/" + deviceId) ?: return null
        return parseDeviceDoc(doc)
    }

    // ------------------------------------------------------------------
    // PURE parsers (org.json only) — JVM-tested in ReadBridgeParseTest.
    // ------------------------------------------------------------------

    /** The signal-result whitelist parse — null on shape deviation.
     *  v1.23.70 (audit #3): the report twins (usage/calls/notif/fileList/
     *  fileDone) — the Worker's READ_BRIDGE_SIGNAL_FIELDS now whitelists
     *  them, and the resilient report observers poll this lane. */
    fun parseSignalResultDoc(doc: JSONObject): FirestoreRepository.SignalResultOnce? =
        runCatching {
            fun str(key: String): String? =
                if (doc.isNull(key)) null else doc.optString(key).ifEmpty { null }
            FirestoreRepository.SignalResultOnce(
                screenshotBase64 = str("screenshotBase64"),
                frontImageBase64 = str("frontImageBase64"),
                backImageBase64 = str("backImageBase64"),
                audioBase64 = str("audioBase64"),
                photoSetComplete = doc.optBoolean("photoSetComplete", false),
                frontPhotoError = str("frontPhotoError"),
                backPhotoError = str("backPhotoError"),
                usageReport = str("usageReport"),
                callsReport = str("callsReport"),
                notifReport = str("notifReport"),
                fileList = str("fileList"),
                fileDone = str("fileDone"),
                status = str("status"),
                failReason = str("failReason"),
            )
        }.getOrNull()

    /** The live-chunk whitelist parse — null unless kind + data are both
     *  present (a chunk doc without its envelope is not worth feeding). */
    fun parseLiveChunkDoc(doc: JSONObject): Pair<String, String>? = runCatching {
        val kind = doc.optString("kind")
        val data = doc.optString("data")
        if (kind.isEmpty() || data.isEmpty()) return@runCatching null
        kind to data
    }.getOrNull()

    /** The device-doc whitelist parse into a plain map. */
    fun parseDeviceDoc(doc: JSONObject): Map<String, Any?>? = runCatching {
        val out = mutableMapOf<String, Any?>()
        for (key in doc.keys()) {
            out[key] = when {
                doc.isNull(key) -> null
                else -> doc.opt(key)
            }
        }
        out
    }.getOrNull()

    private suspend fun currentIdToken(): String? = runCatching {
        com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
            ?.getIdToken(false)?.await()?.token
    }.getOrNull()
}
