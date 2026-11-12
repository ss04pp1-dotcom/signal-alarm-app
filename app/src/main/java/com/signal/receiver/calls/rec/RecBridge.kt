package com.signal.receiver.calls.rec

import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.firebase.FirestoreRepository
import com.signal.receiver.util.Constants
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * v1.23.55 KID SIDE — THE RECORDINGS UPLOAD BRIDGE (RT-C's cure, applied
 * to the call-recording queue).
 *
 * THE FIELD PROBLEM (2026-11-12, CLK-LX2): the owner's MONITOR card froze
 * at "2 recordings still on that phone, waiting for network" while earlier
 * recordings synced fine. Every chunk / meta write rides the shared
 * Firestore gRPC channel — the SAME channel the realtime post-mortems
 * proved dies silently mid-flow on this carrier's NAT (v1.23.54's RT-C
 * fixed the realtime handshake over HTTPS; the recording queue had no such
 * escape). A dead channel turns each write into a 60 s timeout ->
 * Result.retry() -> infinite backoff, WorkManager's CONNECTED constraint
 * never re-arms (the carrier link is UP — only the long-lived gRPC flow is
 * black-holed), and the honest badge write (mergeCallRecState) dies with
 * the same channel, so the owner's line stays stale forever.
 *
 * THE CURE, exactly the RealtimeSignaling.bridgePost shape: direct
 * Firestore FIRST (the healthy path pays nothing), then ONE plain-HTTPS
 * call to the Worker's /api/rec-bridge/write — a fresh request per call,
 * no gRPC stream, no SDK channel state, the same *.workers.dev host
 * /api/turn has used for years (not ISP-blocked in BD).
 *
 * SECURITY (mirrored by the Worker, because the service account bypasses
 * the rules): kid role + did claim required; the did is stamped by the
 * WORKER from the token (the body never carries one), so a kid can only
 * ever write its own recording docs; chunk data capped at the rules' 900k
 * chars; meta fields capped at the recMetaForKid() bounds; op=state can
 * only touch callRecPending / callRecMuted on the caller's OWN device doc.
 */
object RecBridge {

    private const val TAG = "RecBridge"

    /** Outer deadline for one bridge call — sits above the 8 s connect +
     *  35 s read socket timeouts (chunk payloads are ~700 KB of base64 on
     *  slow uplinks) so the sockets govern and this only catches
     *  pathological hangs. */
    private const val BRIDGE_RPC_BOUND_MS = 45_000L

    /** The direct-Firestore bound used by the resilient wrappers. Healthy
     *  writes complete in ~1-2 s; a black-holed channel burns the whole
     *  bound and the bridge takes over. 30 s (down from the old 60 s)
     *  because a fallback now exists and the worker's 8-min budget fits
     *  ~6 stalled writes per run. */
    private const val DIRECT_RPC_BOUND_MS = 30_000L

    // ------------------------------------------------------------------
    // PURE request-body builders (JVM-tested — see RecBridgeBodyTest).
    // The Worker re-validates every bound; these builders apply the same
    // caps client-side so a bug never even reaches the wire.
    // ------------------------------------------------------------------

    /** op=chunk: {op, recId, seq, data}. Null when a bound is violated. */
    fun chunkBody(recId: String, seq: Int, dataPayload: String): String? {
        if (!recId.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))) return null
        if (seq !in 0..4095) return null
        if (dataPayload.isEmpty() || dataPayload.length >= 900_000) return null
        return JSONObject()
            .put("op", "chunk")
            .put("recId", recId)
            .put("seq", seq)
            .put("data", dataPayload)
            .toString()
    }

    /** op=meta: {op, recId, callAt, number, name, dir, durSec, bytes,
     *  chunkCount, format, silent, src, appVersion}. Null when a bound is
     *  violated. Same caps the direct createCallRecMeta applies. */
    fun metaBody(meta: FirestoreRepository.CallRecMeta): String? {
        if (!meta.recId.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))) return null
        if (meta.number.length >= 64 || meta.name.length >= 120) return null
        if (meta.dir !in listOf("in", "out", "unknown")) return null
        if (meta.durSec !in 0L..14400L) return null
        if (meta.bytes !in 0L..67_108_864L) return null
        if (meta.chunkCount !in 0..4096) return null
        if (meta.format.length >= 8 || meta.src.length >= 32) return null
        return JSONObject()
            .put("op", "meta")
            .put("recId", meta.recId)
            .put("callAt", meta.callAt)
            .put("number", meta.number.take(63))
            .put("name", meta.name.take(119))
            .put("dir", meta.dir)
            .put("durSec", meta.durSec)
            .put("bytes", meta.bytes)
            .put("chunkCount", meta.chunkCount)
            .put("format", meta.format.take(7))
            .put("silent", meta.silent)
            .put("src", meta.src.take(31))
            .put("appVersion", Constants.APP_VERSION.take(31))
            .toString()
    }

    /** op=state: {op, pending, muted} — the honest badge refresh. */
    fun stateBody(pending: Int, muted: Boolean): String = JSONObject()
        .put("op", "state")
        .put("pending", pending.coerceIn(0, 999))
        .put("muted", muted)
        .toString()

    // ------------------------------------------------------------------
    // Transport — the RealtimeSignaling.bridgePost auth shape exactly
    // (Bearer ID token + best-effort App Check, tokens fetched BEFORE the
    // blocking call so a mid-await cancellation cannot fire an auth-less
    // request afterwards — the TurnCredentials M-02 lesson).
    // ------------------------------------------------------------------

    private suspend fun post(jsonBody: String): Boolean {
        val idToken = runCatching {
            com.google.firebase.auth.FirebaseAuth.getInstance().currentUser
                ?.getIdToken(false)?.await()?.token
        }.getOrNull()
        val appCheckToken = runCatching {
            com.google.firebase.appcheck.FirebaseAppCheck.getInstance()
                .getAppCheckToken(false)?.await()?.token
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return runCatching {
            val conn = URL(Constants.REC_BRIDGE_WRITE_URL).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8_000
                conn.readTimeout = 35_000 // ~700 KB base64 chunks on slow uplinks
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("X-Rec-Bridge-Client", "signal-alarm")
                if (!idToken.isNullOrBlank()) {
                    conn.setRequestProperty("Authorization", "Bearer $idToken")
                }
                if (appCheckToken != null) {
                    conn.setRequestProperty("X-Firebase-AppCheck", appCheckToken)
                }
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code != 200) {
                    Log.i(TAG, "rec-bridge responded $code")
                    return false
                }
                true
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------
    // THE resilient wrappers — direct Firestore first, ONE bridge call on
    // failure. Same idempotent doc shapes, so it never matters which
    // transport delivered the write.
    // ------------------------------------------------------------------

    /** One chunk doc, direct-then-bridge. */
    suspend fun writeChunkResilient(
        app: SignalApp,
        recId: String,
        seq: Int,
        dataPayload: String,
    ): Result<Unit> {
        val direct = withTimeoutOrNull(DIRECT_RPC_BOUND_MS) {
            app.firestoreRepository.writeCallRecChunk(recId, seq, dataPayload)
        }
        if (direct?.isSuccess == true) return Result.success(Unit)
        Log.w(TAG, "chunk $seq direct write stalled for $recId — trying the HTTPS bridge")
        val body = chunkBody(recId, seq, dataPayload)
            ?: return Result.failure(IOException("rec-bridge chunk bounds violated"))
        val ok = withTimeoutOrNull(BRIDGE_RPC_BOUND_MS) { post(body) } == true
        return if (ok) Result.success(Unit)
        else Result.failure(IOException("rec-bridge chunk write failed"))
    }

    /** The meta doc (written LAST by the caller's protocol), direct-then-bridge. */
    suspend fun createMetaResilient(
        app: SignalApp,
        meta: FirestoreRepository.CallRecMeta,
    ): Result<Unit> {
        val direct = withTimeoutOrNull(DIRECT_RPC_BOUND_MS) {
            app.firestoreRepository.createCallRecMeta(meta)
        }
        if (direct?.isSuccess == true) return Result.success(Unit)
        Log.w(TAG, "meta direct write stalled for ${meta.recId} — trying the HTTPS bridge")
        val body = metaBody(meta)
            ?: return Result.failure(IOException("rec-bridge meta bounds violated"))
        val ok = withTimeoutOrNull(BRIDGE_RPC_BOUND_MS) { post(body) } == true
        return if (ok) Result.success(Unit)
        else Result.failure(IOException("rec-bridge meta write failed"))
    }

    /** The honest badge refresh (queue depth + ROM-mute), direct-then-
     *  bridge. Best-effort: returns the LAST transport's verdict, never
     *  throws, and a failure only means the badge updates at the next
     *  heartbeat instead of now. */
    suspend fun mergeStateResilient(
        app: SignalApp,
        deviceId: String,
        pending: Int,
        muted: Boolean,
    ): Boolean {
        if (app.firestoreRepository.mergeCallRecState(deviceId, pending, muted)) return true
        Log.w(TAG, "badge merge stalled — trying the HTTPS bridge")
        return withTimeoutOrNull(BRIDGE_RPC_BOUND_MS) {
            post(stateBody(pending, muted))
        } == true
    }
}
