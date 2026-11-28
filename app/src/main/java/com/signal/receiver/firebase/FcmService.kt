package com.signal.receiver.firebase

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.signal.receiver.PresenceTickGate
import com.signal.receiver.SignalApp
import com.signal.receiver.handler.SignalHandler
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.Constants
import com.signal.receiver.util.CrashGuard
import com.signal.receiver.util.SignalClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

// v1.25.02: the post-push backlog sweep uses SignalsListener (same
// package — no import needed): the freeze-class ROM's one wake window
// now recovers the whole pending queue, not just this message.

/**
 * Firebase Cloud Messaging entry point. Receives high-priority data messages
 * sent by the Worker (/api/signal/put or /api/send) when a new signal lands
 * (Round 2 fix, fbcore#12: this header still credited the long-gone Cloud
 * Function — the Worker and its Vercel twin are the push backends now).
 *
 * CRITICAL: This service is instantiated by the system, NOT by us. It runs on
 * the main thread; all real work must happen on a coroutine scope.
 *
 * The payload keys (signalId, type, title, message, sender, ts) are defined
 * in [Constants] under the FCM_KEY_* prefix. The sending backend must use
 * the same keys.
 *
 * Behaviour:
 *  - Parse the data payload defensively. Any malformed payload is dropped
 *    (do not crash the system service).
 *  - Defer to SignalHandler which performs dedupe + dispatch.
 *
 * LIMITATION: FCM does NOT guarantee delivery. If the device is offline for
 * longer than the FCM TTL (default 4 weeks for high priority, but Doze may
 * defer delivery), the message may never arrive. Use Firestore history as the
 * source-of-truth; FCM is the real-time wake-up channel.
 */
class FcmService : FirebaseMessagingService() {

    private val tag = "FcmService"
    // v1.23.48 (audit F-18): the per-instance CoroutineScope is GONE. The
    // system creates a NEW FcmService instance per delivery window and
    // destroys it seconds later — every instance used to mint its own
    // SupervisorJob scope that was NEVER cancelled (a new leak per push),
    // while the in-flight coroutines it hosted had to OUTLIVE the service
    // instance anyway (the FCM window keeps the PROCESS alive, not the
    // service) — the worst of both worlds. The dispatch work now rides
    // SignalApp's process-lifetime appScope (SupervisorJob + CrashGuard,
    // exactly the semantics this class's scope had) with an explicit IO
    // dispatcher; cancelling at onDestroy was NOT an option (it would kill
    // in-flight signal handling the FCM window exists to protect).
    // [scope] kept as a thin lazy alias so the launch sites read unchanged
    // (it shares appScope's SupervisorJob — nothing new to cancel, the
    // wrapper object dies with this service instance).
    private val scope: CoroutineScope by lazy {
        CoroutineScope(SignalApp.get(this).appScope.coroutineContext + Dispatchers.IO)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        if (data.isNullOrEmpty()) {
            Log.w(tag, "Empty data payload; ignoring.")
            return
        }
        CrashGuard.crumb("fcm message ${data[Constants.FCM_KEY_TYPE] ?: "?"}")
        val signal = parse(data) ?: run {
            // v1.23.33 (audit L-09 + L-64): the raw data map used to land in
            // logcat wholesale — the `message` field can carry a set PIN
            // (the H-01 family). Key names + lengths only.
            Log.w(
                tag,
                "Invalid signal payload — keys: ${data.keys.joinToString(",")}, " +
                    "sizes: ${data.values.joinToString(",") { it.length.toString() }}"
            )
            return
        }
        // v1.23.45 (audit R-6): CLOCK-SKEW-SAFE expiry. Signal.isExpired()
        // compares the OWNER-side createdAt against THIS phone's wall clock —
        // a kid clock set >24 h ahead (clock skew is seen in the wild on
        // these phones; the realtime path already went clock-free in
        // v1.19.3 for exactly this class) made now - createdAt > TTL true
        // for EVERY freshly sent signal, and this phone silently dropped
        // its whole command stream as "expired". RemoteMessage.sentTime is
        // the FCM SERVER's clock stamped when the push was accepted — the
        // comparison's two ends (owner-written createdAt, server sentTime)
        // are both healthy clocks, and THIS phone's clock is removed from
        // the verdict entirely. Every sample also re-anchors [SignalClock]
        // so the doc-driven paths (fallback listener + catch-up) can
        // estimate true time the same way. sentTime <= 0 (never in
        // practice) falls back to the anchor-corrected local estimate,
        // which is the plain local clock before the first sample.
        if (message.sentTime > 0L) {
            SignalClock.onServerTime(message.sentTime)
        }
        val expired = if (message.sentTime > 0L) {
            message.sentTime - signal.createdAt > Constants.SIGNAL_TTL_MS
        } else {
            SignalClock.nowMs() - signal.createdAt > Constants.SIGNAL_TTL_MS
        }
        if (expired) {
            Log.w(tag, "Signal ${signal.signalId} expired; dropping.")
            return
        }
        val app = SignalApp.get(this)
        // v1.23.45 (audit R-8): the old "touch singletons early (init on the
        // main thread)" line read app.alarmEngine HERE, on the main thread
        // of a system-instantiated service — but every singleton has been
        // constructed in SignalApp.onCreate() for years, so the touch was a
        // dead field read whose comment implied main-thread init work
        // happens in the FCM window. Removed; everything below already runs
        // on the IO scope.
        // Any FCM delivery proves this device is online RIGHT NOW → refresh
        // presence. Separate coroutine so it never delays signal dispatch.
        scope.launch {
            // v1.23.77 (deep-audit A-2 — kid slowness): every FCM message
            // used to run a FULL presence tick (8-10 network round trips);
            // with the alarm / worker often inside the same 15-min window
            // that was 2+ full ticks per window. ONLY the presence tick is
            // gated here — the signal dispatch coroutine below ALWAYS runs:
            // the command itself must never wait on this de-dup.
            if (PresenceTickGate.shouldRunFullTick(this@FcmService)) {
                PresenceTickGate.markFullTick(this@FcmService)
                runCatching { app.presenceTick() }
                    .onFailure { Log.w(tag, "Post-FCM presence tick failed: ${it.message}") }
            } else {
                Log.i(tag, "full presence tick skipped — a driver ran one <10 min ago")
            }
        }
        // Do NOT block the main thread here. runBlocking caused ANRs when
        // DataStore reads or Firestore writes were slow. Launch async — the
        // high-priority FCM window keeps the process alive long enough to
        // finish the dedupe + dispatch work.
        scope.launch {
            // v1.25.02 (the "phone jege nai" round): BACKLOG SWEEP FIRST.
            // On the field's freeze-class ROM a high-priority push is the
            // ONE moment a frozen cached process runs at all (~10 s
            // unfreeze window), and Android throttles RAPID high-priority
            // pushes to a cached app — the FIRST push of a burst gets
            // through, the rest are deferred while the process refreezes
            // (2026-11-28 D1 evidence: 35/35 first-of-burst screenshots
            // delivered in 7-26 s; the rt_/alarm/stop that followed within
            // a minute sat 'pushed' forever). So the moment ANY push lands
            // we re-read the pending queue too: this one wake window now
            // recovers every command the throttled pushes could not
            // deliver, instead of only the command this message carries.
            // catchUp is internally throttled (4-min gate), dedupe-safe
            // and terminal-protected — safe on every arrival.
            runCatching { SignalsListener.catchUp(app) }
                .onFailure { Log.w(tag, "post-push backlog sweep failed: ${it.message}") }
            // v1.21.5 (audit N2): FCM was the ONE delivery channel with no
            // terminal-status guard. A genuine FCM duplicate redelivered
            // >30 min after execution (past the dedupe ring) could re-fire a
            // one-shot command (alarm / lock / snapshot). The doc's status is
            // the authority — markSignalDelivered writes it AND the local
            // Firestore cache synchronously, so this get() sees it even while
            // offline. A timeout or read failure still dispatches (the dedupe
            // ring keeps protecting the common case).
            val status = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                    app.firestoreRepository.readSignalStatus(signal.signalId)
                }
            }.getOrNull()
            if (status == SignalStatus.delivered || status == SignalStatus.stopped ||
                status == SignalStatus.failed || status == SignalStatus.expired
            ) {
                Log.i(tag, "FCM duplicate of terminal signal ${signal.signalId} ($status) — dropped")
                return@launch
            }
            runCatching { SignalHandler.handle(applicationContext, signal) }
                .onFailure { Log.e(tag, "Failed to handle signal ${signal.signalId}: ${it.message}") }
        }
    }

    /** Token was rotated by the FCM server. Re-publish to Firestore. */
    override fun onNewToken(token: String) {
        Log.i(tag, "FCM token rotated")
        val app = SignalApp.get(this)
        scope.launch {
            runCatching { app.fcmRegistrar.onNewToken(token) }
                .onFailure { Log.w(tag, "Token re-publish failed: ${it.message}") }
        }
    }

    private fun parse(data: Map<String, String>): Signal? {
        val id = data[Constants.FCM_KEY_SIGNAL_ID]?.takeIf { it.isNotBlank() } ?: return null
        val type = SignalType.fromWire(data[Constants.FCM_KEY_TYPE]) ?: return null
        val title = data[Constants.FCM_KEY_TITLE] ?: ""
        val message = data[Constants.FCM_KEY_MESSAGE] ?: ""
        val sender = data[Constants.FCM_KEY_SENDER]
        // v1.23.33 (audit L-10): a push without a parsable ts used to be
        // stamped NOW — TTL-expiry could then never fire for it and it rode
        // the doc-status guard alone. The Worker ALWAYS sends a finite ts
        // (createdAt or send-time), so a ts-less payload is not ours:
        // reject. Cross-device dispatch stays covered by the doc-status
        // read (the N2 guard) — the FCM payload carries no target field.
        val ts = data[Constants.FCM_KEY_TIMESTAMP]?.toLongOrNull() ?: return null
        val targetDeviceId = "" // not required for receiver-side handling
        return Signal(
            signalId = id,
            type = type,
            title = title,
            message = message,
            sender = sender,
            createdAt = ts,
            targetDeviceId = targetDeviceId,
        )
    }
}
