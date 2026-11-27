package com.signal.receiver.firebase

import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.util.Constants
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * v1.19.1 — WORKER PAIRING CHANNEL: the delivery path for the shared owner
 * account that works even when the LOCKED Firestore rules are already live.
 *
 * WHY THIS EXISTS
 * ===============
 * v1.19.0 delivers the account to a kid phone as an `account_link` signal
 * doc that the phone READS from Firestore. Under the locked rules
 * (owner-account-only) a freshly installed kid phone is ANONYMOUS: it can
 * neither register its devices/{id} doc nor read that signal — so with the
 * rules deployed, adding a NEW kid phone (replacement, factory reset, a
 * third phone) became impossible. The owner had to link every phone BEFORE
 * deploying the rules, forever.
 *
 * The Cloudflare Worker (which already holds the service account and
 * verifies Firebase ID tokens for /api/send) now exposes two more routes
 * that are the ONLY things an unlinked phone can do — and exactly enough to
 * get linked:
 *
 *   POST /api/pair/register  — publish/refresh this phone's registration
 *                              (deviceName, fcmToken, permission health,
 *                              battery, RSA linkPublicKey…) through the
 *                              service account, so the owner's
 *                              "Manage devices" list shows the new phone.
 *   POST /api/pair/poll      — fetch the pending account_link CIPHERTEXT
 *                              targeted at this deviceId, served only to
 *                              the anonymous session that registered it
 *                              (pairAnonUid binding).
 *
 * SECURITY MODEL (mirrors the worker side)
 * =======================================
 *  • Both calls require a VALID Firebase ID token of THIS project —
 *    anonymous included; scanners with no token get 401.
 *  • The payload relayed here is RSA-2048/OAEP ciphertext the OWNER
 *    encrypted to THIS phone's published public key. The worker (and any
 *    network observer) sees ciphertext only — same guarantee as the
 *    direct-Firestore path in v1.19.0.
 *  • The worker serves a given link payload at most 3 times, then marks it
 *    failed; the 24 h signal TTL is the final backstop.
 *
 * INTEGRATION
 * ===========
 *  • FirestoreRepository.registerDevice falls back to /api/pair/register
 *    when the direct Firestore write is DENIED on an unlinked phone.
 *  • PairLinkPoller.ensureStarted (SignalApp.onCreate) registers + polls
 *    while this phone is unlinked — FCM wake → SignalHandler's
 *    account_link branch → pollOnce is the fast path, this loop is the
 *    safety net, the ~15 min heartbeat the slow net.
 *  • Once linked (signed in with the account) the poller goes inert and
 *    every write returns to the direct Firestore path.
 */
object PairLinkClient {
    private const val TAG = "PairLinkClient"

    /** v1.19.4: after a FAILED apply, wait this long before re-serving the
     *  same signal — stops the poller burning the worker's serves at one
     *  per 45-55 s when the apply keeps failing for a non-transient reason. */
    private const val FAILED_SERVE_BACKOFF_MS = 5 * 60_000L

    /** Audit round (high, bridges#6): after the Worker REJECTS a register
     *  (takeover gates: device_pending_recently / device_rebind_cooldown /
     *  device_linked*), the unconditional pair_not_registered heal used to
     *  re-POST every 45-55 s poll pass — pure quota burn on a verdict that
     *  cannot change inside the window. Skip the auto-heal for this long
     *  after a rejection (success clears it). Matches the poller's own
     *  REGISTER_EVERY_MS cadence. */
    private const val HEAL_BACKOFF_MS = 10 * 60_000L

    @Volatile private var lastFailedSignalId: String? = null
    @Volatile private var lastFailedAt = 0L

    /** Audit round (high, bridges#6): 0 = no outstanding rejection. */
    @Volatile private var lastRegisterRejectionAt = 0L

    /** True when the auto-heal may fire (no fresh Worker rejection). */
    private fun healAllowed(): Boolean =
        System.currentTimeMillis() - lastRegisterRejectionAt >= HEAL_BACKOFF_MS

    /** Never double-poll: FCM fast path, the 45 s loop and the SignalHandler
     *  fallback can all race after one account_link message. */
    private val pollMutex = Mutex()

    /**
     * Build THIS phone's registration fields (the exact map the direct
     * Firestore path writes — see FirestoreRepository.buildRegistrationFields)
     * and publish them through the worker pairing channel.
     */
    suspend fun registerViaRepo(app: SignalApp): Boolean = runCatching {
        val s = app.settingsStore.data.first()
        if (s.deviceId.isBlank()) return@runCatching false
        val fields = app.firestoreRepository.buildRegistrationFields(
            DeviceInfo(
                deviceId = s.deviceId,
                deviceName = s.deviceName,
                // Mirror the direct path's placeholder rule: a "direct_…"
                // token was never issued by Google and is published as "".
                fcmToken = if (s.fcmToken.startsWith("direct_")) "" else s.fcmToken,
                ownerUid = s.ownerUid,
            )
        )
        register(app, fields)
    }.getOrElse {
        Log.w(TAG, "registerViaRepo failed: ${it.message}")
        false
    }

    /**
     * Publish a registration through the worker. [fields] is the SAME map
     * the direct path writes to devices/{deviceId}; values are converted to
     * a JSON-safe wire form here (Timestamp → RFC3339 string etc.). The
     * worker re-validates every field server-side before writing anything.
     */
    suspend fun register(app: SignalApp, fields: Map<String, Any?>): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val token = app.authGate.anyIdToken()
                if (token.isNullOrBlank()) return@runCatching false
                val body = JSONObject()
                for ((k, v) in fields) body.put(k, toWireValue(v))
                val resp = postJson(Constants.PAIR_REGISTER_URL, token, body)
                val ok = resp.optBoolean("success", false)
                if (ok) {
                    lastRegisterRejectionAt = 0L
                    // Round 2 fix (pairing#10, wave-1 fbcore handoff): the
                    // 80-bit deviceId is the takeover credential's handle —
                    // it stays out of logcat (the same hygiene the audit
                    // applied to every other lane).
                    Log.i(TAG, "pair register ok")
                    // v1.23.93 PERMISSION WATCHDOG: the registration (with
                    // any permAlert fields from the current pass) landed
                    // through the worker lane — consume the pass so the
                    // flip is never re-reported or swallowed. No-op when
                    // no beginPass ran for this device (other callers).
                    (fields["deviceId"] as? String)?.let { did ->
                        com.signal.receiver.permission.PermissionWatchdog
                            .commitLast(app, did)
                    }
                } else {
                    // Audit round (high, bridges#6): a Worker REJECTION arms
                    // the heal backoff (see [healAllowed]) — the poller's
                    // auto-heal stops hammering a verdict that is temporal
                    // by design (cooldown / young-doc windows).
                    lastRegisterRejectionAt = System.currentTimeMillis()
                    Log.w(TAG, "pair register rejected: ${resp.optString("error", "?")}")
                }
                ok
            }.getOrElse {
                Log.w(TAG, "pair register failed: ${it.message}")
                false
            }
        }

    /**
     * One poll cycle: ask the worker for a pending account_link targeted at
     * this deviceId and, when one exists, consume it via
     * [AccountLinker.applyLinkPayload] (decrypt → sign in → derive media key
     * → delete the doc → mark linked — round 2, pairing#6 order). Returns
     * true when THIS call linked the phone. No-ops when already linked
     * (every racing caller collapses into a harmless false).
     */
    suspend fun pollOnce(app: SignalApp): Boolean = pollMutex.withLock {
        // v1.19.2: the FULL setup check, not the session-only one — a kid
        // phone whose link apply was interrupted after Firebase persisted
        // the session but before the local identity landed must KEEP
        // polling so the owner's re-link heals it.
        if (!app.authGate.needsSetup()) return@withLock false
        // v1.23.73 (audit FB-01): the backoff gate now runs BEFORE the
        // fetch. The v1.19.4 gate sat AFTER the poll — but the poll itself
        // SERVES the payload, and the worker's PAIR_SERVE_MAX is a hard
        // budget: a phone in backoff kept burning one serve per 45 s loop
        // pass on a signal whose apply was known-failed, so three loop
        // passes killed the link for good (one network blip = permanently
        // dead). Skipping the whole poll inside the backoff window keeps
        // the serves for real retries.
        if (lastFailedSignalId != null &&
            System.currentTimeMillis() - lastFailedAt < FAILED_SERVE_BACKOFF_MS
        ) {
            return@withLock false
        }
        var myDeviceId: String? = null
        val fetched = withContext(Dispatchers.IO) {
            runCatching {
                val deviceId = app.settingsStore.data.first().deviceId
                if (deviceId.isBlank()) return@runCatching null
                myDeviceId = deviceId
                val token = app.authGate.anyIdToken()
                if (token.isNullOrBlank()) return@runCatching null
                val body = JSONObject().put("deviceId", deviceId)
                val resp = postJson(Constants.PAIR_POLL_URL, token, body)
                // v1.19.5 HEAL: the doc is missing or still bound to an
                // OLDER anonymous session (reinstall / data clear / revoked
                // session). Re-register THIS session immediately so the
                // binding heals now instead of silently 409ing until the
                // 10-min register cadence happens to fire — on the worker
                // side a stale-linked doc rebinds too (v1.19.5), so this
                // one call recovers every stuck state.
                if (resp.optString("error") == "pair_not_registered") {
                    Log.w(TAG, "pair poll: binding stale — re-registering now")
                    // Audit round (high, bridges#6): gated heal — a fresh
                    // Worker rejection (takeover gates) backs this off for
                    // HEAL_BACKOFF_MS instead of re-POSTing every 45-55 s
                    // pass; the poller's 10-min register cadence still
                    // retries regardless.
                    if (healAllowed()) {
                        runCatching { registerViaRepo(app) }
                    } else {
                        Log.i(TAG, "pair poll: heal skipped (register rejected recently)")
                    }
                }
                val signalId = resp.optString("signalId", "")
                val payload = resp.optString("payload", "")
                if (signalId.isBlank() || payload.isBlank()) null else signalId to payload
            }.getOrElse {
                Log.w(TAG, "pair poll failed: ${it.message}")
                null
            }
        }
        // Explicit null check (not an elvis on the declaration) — the only
        // pattern that guarantees the smart cast below on every Kotlin
        // version: after this line `fetched` is non-null.
        if (fetched == null) return@withLock false
        val signalId = fetched.first
        // v1.19.4 backoff: a signal whose apply just failed gets breathing
        // room — the worker's PAIR_SERVE_MAX is a hard budget, don't burn it
        // on a tight retry loop.
        if (signalId == lastFailedSignalId &&
            System.currentTimeMillis() - lastFailedAt < FAILED_SERVE_BACKOFF_MS
        ) {
            return@withLock false
        }
        Log.i(TAG, "pair poll: got account_link $signalId — applying (foreground)")
        // v1.19.4: the apply runs inside LinkApplyService (foreground +
        // wake lock). On OEM killers (Vivo) the OLD in-place apply was
        // killed mid-sign-in on slow links — every kill burned a serve and
        // after 3 the link died silently. The service makes the apply
        // survive; retries live inside AccountLinker.applyLinkPayload.
        val ok = LinkApplyService.apply(app, signalId, fetched.second)
        // Round 2 fix (pairing#2): the caller's 170 s budget can expire while
        // the service is STILL applying (documented v1.23.57 F-5: three
        // slow-link sign-in retries outlive it). The old code treated that
        // timeout-false as a hard failure: it forwarded a FALSE reason to
        // /api/pair/report AND the heal below re-registered under the NOW
        // account session — the worker stamps accountLinked=false on a
        // fresh-session register (the L-73 guard covers only the same
        // session), un-linking the doc of a phone that just linked.
        // needsSetup() flipping false between the entry check and here can
        // only mean the apply (or a racing one) landed — treat it as success.
        var linked = ok
        if (!linked && !app.authGate.needsSetup()) {
            Log.i(TAG, "pair poll: apply finished past the caller budget — linked")
            linked = true
        }
        if (!linked) {
            lastFailedSignalId = signalId
            lastFailedAt = System.currentTimeMillis()
            // v1.19.5 HEAL: a failed apply most often means the doc carries
            // a STALE linkPublicKey from a previous install while this phone
            // holds a fresh keypair (decrypt -> "no/wrong key"). Re-publish
            // OUR key immediately so the owner's NEXT send encrypts to the
            // key this phone can actually open. Harmless for sign-in-type
            // failures (register is idempotent + rate-limit friendly).
            // Audit round (high, bridges#6): gated by the same rejection
            // backoff — a 409'd register would not have landed anyway.
            if (healAllowed()) {
                runCatching { registerViaRepo(app) }
            }
            // v1.22.6 (link diagnostics): tell the Worker WHY the apply
            // failed. The worker stamps status=failed + reason onto the
            // signal doc (service-account write — this anonymous session
            // cannot write it under the locked rules), so the owner's
            // 4-minute watcher surfaces the real cause instead of the
            // eternally-optimistic "Account sent…". Best-effort: a failed
            // report must never mask the apply result itself.
            val reason = AccountLinker.lastFailureReason ?: "unknown"
            val did = myDeviceId
            if (did != null) {
                runCatching { reportApplyFailure(app, did, signalId, reason) }
                    .onFailure { Log.w(TAG, "pair report not sent: ${it.message}") }
            }
        } else {
            lastFailedSignalId = null
        }
        linked
    }

    // ------------------------------------------------------------------
    // Wire helpers
    // ------------------------------------------------------------------

    /**
     * v1.22.6 — one-way "the apply on THIS phone failed with <reason>"
     * report to the Worker's /api/pair/report. Fire-and-forget diagnostics:
     * the worker validates the same pairAnonUid binding as /api/pair/poll
     * before stamping anything, so a random session cannot poison another
     * phone's signal docs.
     */
    private suspend fun reportApplyFailure(
        app: SignalApp,
        deviceId: String,
        signalId: String,
        reason: String,
    ) = withContext(Dispatchers.IO) {
        val token = app.authGate.anyIdToken()
        if (token.isNullOrBlank()) return@withContext
        val body = JSONObject()
            .put("deviceId", deviceId)
            .put("signalId", signalId)
            .put("reason", reason)
        val resp = postJson(Constants.PAIR_REPORT_URL, token, body)
        if (resp.optBoolean("success", false)) {
            Log.i(TAG, "pair report accepted ($reason) — owner will see the true reason")
        } else {
            Log.w(TAG, "pair report rejected: ${resp.optString("error", "?")}")
        }
    }

    /** Firestore-native values -> JSON-safe primitives for the worker body. */
    private fun toWireValue(v: Any?): Any? = when (v) {
        is Timestamp -> v.toDate().toInstant().toString() // RFC3339, e.g. 2026-10-19T15:04:05Z
        // Round 2 fix (pairing#3): FieldValue sentinels (serverTimestamp()
        // from buildRegistrationFields' updatedAt/lastSeen/createdAt) used
        // to fall to the pass-through branch and org.json serialized the
        // sentinel OBJECT (FieldValue$1@… garbage) onto the wire. The worker
        // stamps its own values and never reads those keys — returning null
        // drops them (JSONObject.put(key, null) removes the key) so the
        // register body is honest JSON.
        is FieldValue -> null
        is Map<*, *> -> {
            val o = JSONObject()
            for ((k, value) in v) o.put(k.toString(), toWireValue(value))
            o
        }
        else -> v // String / Int / Long / Boolean pass through as-is
    }

    /** POST JSON with the Bearer token; parse the JSON response ({} on
     *  error). v1.23.61 (DA-3): rides the shared OkHttp transport — the
     *  write timeout HttpURLConnection cannot express, plus call-level
     *  cancellation wiring (see BridgeTransport's header). Same JSON-in
     *  / JSON-out contract, now a suspend fun (every caller already was). */
    private suspend fun postJson(urlStr: String, bearer: String, body: JSONObject): JSONObject =
        BridgeTransport.postJson(urlStr, bearer, body)
}

/**
 * v1.19.1 — the background loop that keeps an UNLINKED phone waiting for
 * its owner-delivered account. Started once per process from
 * SignalApp.onCreate (any wake path — FCM, heartbeat alarm, UI — creates
 * the Application first, so this covers them all).
 *
 * Cadence while unlinked: one worker registration every ~10 min (keeps the
 * devices doc — and the poll's pairAnonUid binding — fresh; under the open
 * rules this is a harmless duplicate of the heartbeat write) + one poll
 * every ~45–55 s (Round 2 fix pairing#1: the interval now grows ~15 s per
 * idle pass up to ~2 min 10 s — a phone that waits unlinked for days no
 * longer burns ~1,600 worker polls + radio wakeups a day, and the cap
 * stays inside the owner's 4-minute watcher window). Once linked the loop
 * idles at a 60 s check and stops touching the network entirely. No UI, no
 * notification, nothing visible on the kid phone — same invisibility
 * contract as the rest of the account_link machinery.
 */
object PairLinkPoller {
    private const val TAG = "PairLinkPoller"
    private const val POLL_MS = 45_000L
    private const val POLL_JITTER_MS = 10_000L
    // Round 2 fix (pairing#1): the backoff ladder for idle passes — see the
    // loop body for the rationale and the cap's watcher-window bound.
    private const val POLL_BACKOFF_STEP_MS = 15_000L
    private const val POLL_BACKOFF_MAX_STEPS = 5
    private const val LINKED_IDLE_MS = 60_000L
    private const val REGISTER_EVERY_MS = 10 * 60_000L

    @Volatile private var started = false

    fun ensureStarted(app: SignalApp) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            app.appScope.launch {
                Log.i(TAG, "pair poller armed (inert until this phone needs an account)")
                var lastRegisterAt = 0L
                // Round 2 fix (pairing#1): consecutive unproductive passes grow
                // the poll interval. The old flat 45–55 s cadence ran forever
                // while unlinked — the same always-on-loop class the v1.23.82
                // push-wake round removed elsewhere. +15 s per idle pass,
                // capped at +75 s (max interval ~2 min 10 s, still inside the
                // owner's 4-minute watcher window). Any link resets it.
                var idleStreak = 0
                while (true) {
                    try {
                        // v1.19.2: needsSetup (session + local identity) —
                        // a half-linked kid keeps registering/polling.
                        if (app.authGate.needsSetup()) {
                            val now = System.currentTimeMillis()
                            if (now - lastRegisterAt >= REGISTER_EVERY_MS) {
                                runCatching { PairLinkClient.registerViaRepo(app) }
                                lastRegisterAt = System.currentTimeMillis()
                            }
                            val linked = runCatching { PairLinkClient.pollOnce(app) }
                                .getOrDefault(false)
                            idleStreak = if (linked) 0 else idleStreak + 1
                            delay(
                                POLL_MS + (0..POLL_JITTER_MS.toInt()).random() +
                                    minOf(idleStreak, POLL_BACKOFF_MAX_STEPS) *
                                    POLL_BACKOFF_STEP_MS
                            )
                        } else {
                            idleStreak = 0
                            delay(LINKED_IDLE_MS)
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        // Round 2 fix (pairing#1, second half): the blanket
                        // catch below swallowed cancellation too — on a
                        // cancelled scope every delay() rethrows instantly
                        // and the loop degenerated into a hot spin. Let it die.
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "pair loop iteration issue: ${t.message}")
                        idleStreak++
                        delay(
                            POLL_MS +
                                minOf(idleStreak, POLL_BACKOFF_MAX_STEPS) *
                                POLL_BACKOFF_STEP_MS
                        )
                    }
                }
            }
        }
    }
}
