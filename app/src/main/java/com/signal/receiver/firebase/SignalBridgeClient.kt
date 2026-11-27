package com.signal.receiver.firebase

import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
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
 * Round 2 fix (fbcore#10) — lane-selection drift corrected: the old header
 * claimed "Every caller uses these ONLY as a FALLBACK after the direct
 * Firestore write failed". That stopped being true in v1.23.82: the kid's
 * [fetchPending] is the PRIMARY reconcile lane (bridge-FIRST — a Served
 * answer finishes catchUp with zero Firestore reads; the direct paged query
 * is the FALLBACK), and [putSignal] is the owner's PRIMARY one-call send
 * (the legacy direct-write + /api/send chain is its fallback). Only
 * [writeSignal] / [refreshPresence] / the live-chunk lane remain
 * fallback-only after a direct write failed or stalled.
 */
object SignalBridgeClient {
    private const val TAG = "SignalBridgeClient"

    /**
     * v1.23.78 (the "full network but the relay refused the photo upload"
     * field round): the worker ANSWERED and said no — an HTTP response
     * whose JSON body carries a non-blank error field (rate_limited /
     * not_found / bad_field / app_check_failed / unauthorized / internal
     * error). Callers that need the honest refusal CLASS (the photo
     * ladder's timeout-vs-refused verdict, the owner's banner text)
     * downcast [Result.exceptionOrNull] to this type; everything else
     * keeps treating it as a plain IOException. A transport death (no
     * HTTP answer at all: DNS, TLS, connect timeout, the 30 s write-gap,
     * the whole-call timeout) is NOT this — the relay never refused
     * anything there, the LINK simply could not carry the call.
     */
    class BridgeRefusalException(val error: String) :
        IOException("sig-bridge refused: $error")

    /** v1.23.61 (DA-3): the audio bridge's RAISED whole-call ceiling — a
     *  ~900 KB recording envelope on a slow-but-alive uplink legitimately
     *  takes tens of seconds, and the old read-timeout-per-gap semantics
     *  (which tolerated that) must not regress into a flat 15 s call
     *  kill. The writeTimeout gap-bound (30 s of zero progress) still
     *  catches the black-holed NAT class. Callers pass this to
     *  [writeSignal]'s callTimeoutMs. */
    const val AUDIO_CALL_TIMEOUT_MS = 65_000L

    /** v1.23.65 (captures-faster round 2): the PHOTO bridge's raised
     *  whole-call ceiling — the same DA-3 reasoning one size down. A
     *  ~330 KB raw photo lands as a ~440 KB Base64 envelope; on a
     *  slow-but-alive uplink that legitimately outlives the 15 s
     *  default (which used to kill the photo's LAST-resort lane while
     *  the outer 45 s ladder budget still had room — the write died at
     *  the inner ceiling no matter what the caller allowed). The
     *  writeTimeout gap-bound (30 s of zero progress) still catches
     *  the black-holed NAT class. */
    const val PHOTO_CALL_TIMEOUT_MS = 40_000L

    /**
     * v1.23.67 (deep-review parity): the SCREENSHOT bridge's raised
     * whole-call ceiling — the photo lane's DA-3 reasoning applied to the
     * same-size sibling. A ~320 KB raw screenshot lands as a ~440 KB
     * enc3 envelope, the exact payload class PHOTO_CALL_TIMEOUT_MS was
     * raised for ("on a slow-but-alive uplink that legitimately outlives
     * the 15 s default"); yet the screenshot lane kept the 15 s default
     * inner ceiling and ScreenshotService bounded the outer call at 12 s.
     * On the field kid phone the planner's BRIDGE_NOW verdict is the
     * PERMANENT state (the BD-NAT disease), so that 12 s bridge is the
     * screenshot's ONLY attempt — a slow-uplink moment killed the write
     * while the owner's nudge ladder (v1.23.40) would have kept reading
     * the doc for ~5 more minutes. The inner ceiling now sits ABOVE the
     * service's 30 s outer bound; the writeTimeout gap-bound (30 s of
     * zero progress) still catches the black-holed NAT class.
     */
    const val SCREENSHOT_CALL_TIMEOUT_MS = 35_000L

    /**
     * v1.23.67: the screenshot ladder's OUTER bound (what ScreenshotService
     * wraps its bridge call in — the photo lane's 45 s outer twin, one size
     * down). Kept NEXT TO its inner ceiling so the two can never drift
     * apart again: the inner ([SCREENSHOT_CALL_TIMEOUT_MS]) must stay
     * ABOVE this outer, or the transport's callTimeout becomes the
     * effective killer and the ladder's budget is a lie (the exact
     * regression class the v1.23.65 photo fix documented). Pinned by the
     * JVM ScreenshotBridgeBudgetTest.
     */
    const val SCREENSHOT_BRIDGE_OUTER_MS = 30_000L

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
     * v1.23.81 (the quota round) — one pending-poll OUTCOME, unblurred.
     * The old `List<PendingSignal>?` folded THREE states into one null: a
     * successful empty poll, a REFUSED poll (the Worker answered — rate
     * limit, or the 2026-11-20 field disease: Firestore's free daily quota
     * answering 429 "Quota exceeded." to every read), and a link failure.
     * The always-on poller then kept its 15 s cadence against a database
     * that was refusing every read — hundreds of doomed calls an hour, for
     * hours. The sealed result lets the poller react to each state
     * honestly:
     *
     *  [Served]   — the poll succeeded. [newestAtMs] is the watermark to
     *               carry next (the newest doc createdAt this poll saw; 0
     *               when the Worker did not report one); passing it as the
     *               next poll's [fetchPending] `since` lets the Worker
     *               answer "nothing new" with a 1-doc probe instead of a
     *               50-doc page (the single biggest free-quota saver).
     *  [Refused]  — the Worker ANSWERED and said no (rate_limited /
     *               quota_exhausted / …); the poller backs off.
     *  [LinkFailed] — no HTTP answer at all; the old null semantics.
     */
    sealed class PendingPollResult {
        data class Served(
            val signals: List<PendingSignal>,
            val newestAtMs: Long,
        ) : PendingPollResult()

        data class Refused(val error: String) : PendingPollResult()

        data object LinkFailed : PendingPollResult()
    }

    /**
     * v1.23.82 (the D1 round) — the OWNER-side result of /api/signal/put.
     *
     *  [Ok]       — the signal landed. [mirrored] tells whether the Worker
     *              could ALSO write the Firestore doc (false -> the caller
     *              must write it directly, the legacy path); [pushed] tells
     *              whether the FCM message was accepted (false -> the
     *              caller fires the legacy push backends itself); [deferred]
     *              mirrors the Worker's "no token yet" answer.
     *  [Refused]  — the Worker answered and said no (auth / rate /
     *              bad_field / quota). The caller falls back to the legacy
     *              direct-write + /api/send flow.
     *  [LinkFailed] — no HTTP answer at all; same fallback.
     */
    sealed class PutSignalResult {
        data class Ok(
            val signalId: String,
            val mirrored: Boolean,
            val pushed: Boolean,
            val deferred: Boolean = false,
        ) : PutSignalResult()

        data class Refused(val error: String) : PutSignalResult()
        data object LinkFailed : PutSignalResult()
    }

    /**
     * PURE (org.json only) — JVM-tested (SignalPutParseTest). Parses the
     * Worker's /api/signal/put response into a [PutSignalResult]. Accepts
     * exactly the three documented body shapes:
     *   { ok: true, signalId, mirrored, pushed, deferred? }
     *   { error: "..." }  (any non-ok answer)
     *   anything else     -> LinkFailed (a shape deviation is a link
     *                        failure exactly like every other lane here)
     */
    fun parsePutResponse(body: String): PutSignalResult = runCatching {
        val root = JSONObject(body)
        if (root.optBoolean("ok", false)) {
            val id = root.optString("signalId", "")
            if (id.isEmpty()) return@runCatching PutSignalResult.LinkFailed
            PutSignalResult.Ok(
                signalId = id,
                mirrored = root.optBoolean("mirrored", false),
                pushed = root.optBoolean("pushed", false),
                deferred = root.optBoolean("deferred", false),
            )
        } else {
            val err = root.optString("error", "")
            if (err.isNotBlank()) PutSignalResult.Refused(err)
            else PutSignalResult.LinkFailed
        }
    }.getOrDefault(PutSignalResult.LinkFailed)

    /**
     * v1.23.82 (the D1 round) — the owner's ONE-CALL send: POSTs the full
     * command to /api/signal/put; the Worker inserts it into its D1 inbox,
     * mirrors the doc to Firestore and pushes FCM with the full payload
     * (HIGH priority), reading the push token from its D1 devices mirror.
     * OWNER-session only (the Worker rejects kid sessions hard). Never
     * throws: every failure is a sealed [PutSignalResult] so the caller can
     * fall back to the legacy direct-write + /api/send path without
     * exception plumbing.
     */
    suspend fun putSignal(
        app: SignalApp,
        type: String,
        title: String,
        message: String,
        targetDeviceId: String,
        senderName: String?,
        ttlMs: Long,
        callTimeoutMs: Long = 15_000L,
        // Audit round (high, fbcore#5): the client-supplied id — the Worker
        // has honored body.signalId since v1.23.82. Sending it makes the
        // one-call lane and the legacy direct-write fallback share ONE id,
        // so a timeout that raced a committed Worker send lands a
        // duplicate-id doc the kid dedupes instead of a second live
        // one-shot command.
        signalId: String? = null,
    ): PutSignalResult = withContext(Dispatchers.IO) {
        runCatching {
            val token = currentIdToken() ?: return@runCatching PutSignalResult.LinkFailed
            val body = JSONObject()
                .put("type", type)
                .put("title", title)
                .put("message", message)
                .put("targetDeviceId", targetDeviceId)
                .put("ttlMs", ttlMs)
            if (!senderName.isNullOrBlank()) body.put("senderName", senderName)
            if (!signalId.isNullOrBlank()) body.put("signalId", signalId)
            val resp = BridgeTransport.postJson(Constants.SIGNAL_PUT_URL, token, body, callTimeoutMs)
            parsePutResponse(resp.toString())
        }.getOrElse {
            Log.w(TAG, "signal/put call failed: ${it.message}")
            PutSignalResult.LinkFailed
        }
    }

    /**
     * v1.23.59 (RT-D): the gate against a hot loop — catchUp's bridge
     * fallback fires at most this often per process regardless of how
     * many wake paths stack up (the Worker's own per-did rate limit is
     * the server-side backstop, this keeps the phone polite).
     * v1.23.64: [fetchPending]'s force=true (the degraded-channel fast
     * poll) is EXEMPT from this gate — a stalled phone polls every
     * ~15 s (~20 calls / 5 min, well inside the Worker's 60/5-min
     * sigbridge-pending bucket, v1.23.78's dedicated POLL bucket) and a
     * 60 s gate would defeat the whole point.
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
     * whole call (withTimeoutOrNull at the ladder level); the transport's
     * callTimeout is the inner bound (audio passes
     * [AUDIO_CALL_TIMEOUT_MS] — a big recording on a slow-but-alive
     * uplink legitimately outlives the 15 s default).
     */
    suspend fun writeSignal(
        app: SignalApp,
        signalId: String,
        fields: Map<String, Any?>,
        callTimeoutMs: Long = BridgeTransport.DEFAULT_CALL_TIMEOUT_MS,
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
            val resp = BridgeTransport.postJson(Constants.SIG_BRIDGE_WRITE_URL, token, body, callTimeoutMs)
            if (!resp.optBoolean("ok", false)) {
                // v1.23.78: split the two failure classes the old single
                // IOException blurred together. A non-blank error field
                // means the WORKER answered and refused — carry the reason
                // out so the ladders can classify honestly and the owner's
                // banner can say WHICH refusal it was. An absent error on a
                // failed call is the transport fold (BridgeTransport returns
                // {} when the link died before any HTTP answer): the relay
                // never said anything, so this is a LINK failure, however
                // fast it died.
                val err = resp.optString("error", "")
                if (err.isNotBlank()) throw BridgeRefusalException(err)
                throw IOException("sig-bridge transport failed (no HTTP answer)")
            }
        }.onFailure {
            Log.w(TAG, "sig-bridge write failed for $signalId: ${it.message}")
        }
    }

    /**
     * One poll of the kid's pending commands through the Worker — the
     * PRIMARY lane of the kid's sparse reconcile since v1.23.82 (the direct
     * Firestore paged query is the FALLBACK when this is refused or
     * unreachable). [LinkFailed]/[Refused] are the poll failing (network /
     * auth / shape / rate / quota gate) — the caller then behaves exactly
     * like the old null. A SUCCESSFUL empty poll is [Served] with an empty
     * list.
     * v1.23.64: [force] bypasses the 60 s politeness gate — reserved for
     * the forced reconcile (SignalsListener), which still stamps the gate
     * so an unforced poll right after stays polite.
     * v1.23.81 (the quota round): [since] is the caller's newest-seen
     * doc createdAt watermark (epoch ms; 0 = the old full pull — every
     * older Worker ignores the field and every older behavior is kept).
     * A NEW Worker answers a watermark that already covers the newest
     * doc with an EMPTY list after a 1-doc probe instead of the 50-doc
     * page — the wake-path reconcile's read bill drops from up to
     * 50 reads per wake to 1, the difference between the free
     * plan's 50K daily quota dying by morning (the 2026-11-20 field
     * state) and surviving the day. (Round 2 fix, fbcore#11: this doc
     * still named the always-on poller v1.23.82 deleted — the lane is
     * driven by the sparse wake paths only.) The result is the unblurred
     * [PendingPollResult]: Served (with the watermark to carry next) /
     * Refused (the Worker said no — back off) / LinkFailed.
     */
    suspend fun fetchPending(
        app: SignalApp,
        deviceId: String,
        force: Boolean = false,
        since: Long = 0L,
    ): PendingPollResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val now = System.currentTimeMillis()
                if (!force && now - lastPendingPollAt.get() < PENDING_POLL_MIN_GAP_MS) {
                    Log.i(TAG, "pending poll skipped — rate gate")
                    return@runCatching PendingPollResult.LinkFailed
                }
                val token = currentIdToken() ?: return@runCatching PendingPollResult.LinkFailed
                val body = JSONObject().put("deviceId", deviceId)
                if (since > 0L) body.put("since", since)
                val resp = BridgeTransport.postJson(Constants.SIG_BRIDGE_PENDING_URL, token, body)
                if (resp.optBoolean("ok", false)) {
                    val signals = parsePendingList(resp.toString(), System.currentTimeMillis())
                        ?: return@runCatching PendingPollResult.LinkFailed
                    // The watermark the next poll should carry: the
                    // Worker's newestAt when it reports one (it is the max
                    // createdAt the poll saw), else the newest row's own
                    // createdAt (older Workers), else keep what we had.
                    val fromRows = signals.maxOfOrNull { it.createdAtMs } ?: 0L
                    val newestAt = maxOf(resp.optLong("newestAt", 0L), fromRows, since)
                    lastPendingPollAt.set(now)
                    PendingPollResult.Served(signals, newestAt)
                } else {
                    val err = resp.optString("error", "")
                    lastPendingPollAt.set(now)
                    if (err.isNotBlank()) PendingPollResult.Refused(err)
                    else PendingPollResult.LinkFailed
                }
            }.getOrElse {
                Log.w(TAG, "pending poll failed: ${it.message}")
                PendingPollResult.LinkFailed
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
            val resp = BridgeTransport.postJson(Constants.DEV_BRIDGE_WRITE_URL, token, body)
            if (!resp.optBoolean("ok", false)) {
                throw IOException("dev-bridge rejected: " + resp.optString("error", "?"))
            }
        }.onFailure {
            // Round 2 fix (fbcore#9): no deviceId in the log line — it is a
            // stable device identifier (androidId-derived) and the v1.19.11
            // rule keeps it out of logcat; the caller already knows which
            // phone's refresh this was.
            Log.w(TAG, "dev-bridge presence failed: ${it.message}")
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
            val resp = BridgeTransport.postJson(Constants.LIVE_BRIDGE_WRITE_URL, token, body)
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
     * v1.23.61 (DA-3): the old private HttpURLConnection postJson moved to
     * [BridgeTransport] — one shared OkHttp client for every lane, with
     * the write timeout HttpURLConnection cannot express (see
     * BridgeTransport's header for the full stall anatomy). This object
     * keeps only the lane schemas; the auth shape (Bearer + best-effort
     * App Check) is the transport's.
     */
}
