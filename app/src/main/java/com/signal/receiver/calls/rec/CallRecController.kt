package com.signal.receiver.calls.rec

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.signal.receiver.SignalApp
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.flow.first

/**
 * v1.23.0 KID SIDE — the persistent call-state watcher.
 *
 * Registered whenever the call-recording flag is on (owner toggles it
 * remotely via callrec_toggle / the callRecOn device-doc field, synced at
 * every heartbeat). OFFHOOK starts [CallRecService]; IDLE stops it. A call
 * answered while the process was dead is caught too: registering a call
 * listener always replays the CURRENT state, so the next presence tick
 * mid-call re-arms the recording from that moment.
 *
 * ISOLATION (the owner's "completely independent feature" rule): every
 * entry point is wrapped — a crash anywhere in this file can never take
 * the monitoring stack, the FCM path or the heartbeat down with it.
 */
object CallRecController {

    private const val TAG = "CallRecController"

    @Volatile private var listening = false
    @Volatile private var appContext: Context? = null
    @Volatile private var currentRecId: String? = null
    @Volatile private var lastMuted = false

    /** Audit round (high, callrec#12): when the CURRENT call's RING started
     *  (0 = no ring seen — outgoing calls, or the process recycled
     *  mid-ring). AOSP stamps an INCOMING call's CallLog.Calls.DATE at
     *  ring START, not at answer, so the finalize query's window must
     *  reach back to here — the old 3 s window missed every incoming call
     *  that rang longer than 3 s before being answered (blank number,
     *  dir=unknown despite the audio uploading). Snapshot+cleared in
     *  [beginRecording] so a stale stamp never leaks into the next call. */
    @Volatile private var ringStartedAt = 0L

    // TelephonyCallback (31+) / PhoneStateListener (<31) references.
    private var telephonyCallback: TelephonyCallback? = null
    private var phoneStateListener: PhoneStateListener? = null

    /** Register the call-state listener (idempotent). Call only when the
     *  feature flag is ON and READ_PHONE_STATE + RECORD_AUDIO are held. */
    fun start(context: Context) {
        if (listening) return
        if (!AppMode.KID) return
        val ctx = context.applicationContext
        if (!hasPermissions(ctx)) {
            Log.w(TAG, "call-state watch deferred — phone/mic permission missing")
            return
        }
        runCatching {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                ?: return
            appContext = ctx
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        onState(state)
                    }
                }
                tm.registerTelephonyCallback(ctx.mainExecutor, cb)
                telephonyCallback = cb
            } else {
                @Suppress("DEPRECATION")
                val pl = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, incomingNumber: String?) {
                        // v1.23.0: the number is matched from the CallLog at
                        // finalize (works for BOTH directions); the callback
                        // argument is ignored.
                        onState(state)
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(pl, PhoneStateListener.LISTEN_CALL_STATE)
                phoneStateListener = pl
            }
            listening = true
            Log.i(TAG, "call-state watcher registered")
        }.onFailure {
            Log.e(TAG, "call-state watcher failed to register: ${it.message}")
        }
    }

    /** Unregister (idempotent). Also ends any in-flight recording. */
    fun stop() {
        // v1.23.46 (full-project audit F-08): END THE RECORDING FIRST. The
        // old order nulled [appContext] ahead of this call, and
        // endCurrentRecording()'s `appContext ?: return` then silently
        // skipped the stop — a disable landing mid-call left the recorder
        // + its 125 s wake lock + the decoy FGS running to the 2-hour /
        // 32 MB cap with currentRecId already cleared (so even the next
        // IDLE event could never stop it). The context is captured before
        // any clearing now.
        endCurrentRecording()
        runCatching {
            val ctx = appContext
            if (ctx != null) {
                val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                telephonyCallback?.let { tm?.unregisterTelephonyCallback(it) }
                @Suppress("DEPRECATION")
                phoneStateListener?.let { tm?.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        }
        telephonyCallback = null
        phoneStateListener = null
        listening = false
        appContext = null
        Log.i(TAG, "call-state watcher unregistered")
    }

    /** Is a recording currently in flight? (diagnostics only) */
    fun isRecording(): Boolean = currentRecId != null

    /**
     * The every-wake-path hook (SignalApp.presenceTick, kid flavor):
     *  1. nudge the upload worker FIRST (v1.23.55 reorder — it is local +
     *     idempotent, so a stalled device-doc read below can no longer
     *     eat the tick's whole 20 s budget and starve the upload re-arm);
     *  2. sync the local flag from the owner's callRecOn device-doc field
     *     (the slow path that survives a missed/offline toggle signal —
     *     v1.23.55: the read is BOUNDED at 8 s, the BD-NAT stall class);
     *  3. (un)register the watcher accordingly;
     *  4. report the queue depth + ROM-mute diagnostic into the device doc
     *     so the owner's Call Recordings card stays honest — with the
     *     /api/rec-bridge HTTPS fallback when the direct write stalls
     *     (the badge-freeze half of the 2026-11-12 stuck-recording report).
     * Never throws; bounded by the caller's withTimeoutOrNull.
     */
    suspend fun ensure(app: SignalApp, deviceId: String) {
        if (!AppMode.KID) return
        runCatching {
            // (1) upload nudge FIRST — cheap, local, always safe.
            val enabledBefore = app.settingsStore.data.first().callRecEnabled
            if (enabledBefore) CallRecUploadWorker.enqueue(app)

            // (2) owner's desired state — applied only when the field is
            // present; absent means the owner never toggled it. Bounded so
            // a black-holed read cannot starve steps (3)+(4).
            val desired = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                app.firestoreRepository.readDeviceCallRecOn(deviceId)
            }
            if (desired != null) {
                val s = app.settingsStore.data.first()
                if (s.callRecEnabled != desired) {
                    app.settingsStore.setCallRecEnabled(desired)
                    Log.i(TAG, "call-recording flag synced from device doc: $desired")
                }
            }
            val enabled = app.settingsStore.data.first().callRecEnabled

            // (3) watcher state follows the flag.
            if (enabled) start(app) else stop()

            if (enabled) {
                // (1-again) upload nudge — idempotent; covers the case the
                // flag just flipped on.
                CallRecUploadWorker.enqueue(app)
                // (4) honest state for the owner's card (direct-then-bridge).
                val pending = CallRecStore.pendingCount(app)
                CallRecStore.sweepOrphans(app)
                // v1.23.33 (audit M-43): pref-backed (a fresh process used
                // to reset the badge to "not muted" until the next call).
                lastMuted = mutedFromPrefs(app)
                RecBridge.mergeStateResilient(app, deviceId, pending, lastMuted)
            }
        }.onFailure {
            Log.w(TAG, "ensure failed (non-fatal): ${it.message}")
        }
    }

    // ----------------------------------------------------------------- core

    private fun onState(state: Int) {
        runCatching {
            val ctx = appContext ?: return
            when (state) {
                TelephonyManager.CALL_STATE_OFFHOOK -> beginRecording(ctx)
                TelephonyManager.CALL_STATE_IDLE -> endCurrentRecording()
                TelephonyManager.CALL_STATE_RINGING -> {
                    // Audit round (high, callrec#12): remember the ring
                    // start — see [ringStartedAt]. Still just "wait for
                    // off-hook" for the recording itself.
                    ringStartedAt = System.currentTimeMillis()
                }
            }
        }.onFailure {
            Log.e(TAG, "call-state handling failed (recording skipped): ${it.message}")
        }
    }

    private fun beginRecording(ctx: Context) {
        if (currentRecId != null) return // already recording this call
        if (!hasPermissions(ctx)) return
        val recId = CallRecStore.newRecId()
        val startedAt = System.currentTimeMillis()
        currentRecId = recId
        // Audit round (high, callrec#12): the ring start rides the start
        // intent (0 when none was seen); consumed by the finalize query's
        // window. Snapshot + clear.
        val ringStart = ringStartedAt
        ringStartedAt = 0L
        val intent = Intent(ctx, CallRecService::class.java).apply {
            action = CallRecService.ACTION_START
            putExtra(CallRecService.EXTRA_REC_ID, recId)
            putExtra(CallRecService.EXTRA_STARTED_AT, startedAt)
            putExtra(CallRecService.EXTRA_RING_STARTED_AT, ringStart)
        }
        runCatching {
            ContextCompat.startForegroundService(ctx, intent)
        }.onFailure {
            // Android 12+ background-start refusal — the plain-service
            // fallback keeps whatever survives (may be killed early).
            runCatching { ctx.startService(intent) }
                .onFailure { e2 ->
                    Log.w(TAG, "could not start the recording service: ${e2.message}")
                    currentRecId = null
                }
        }
    }

    private fun endCurrentRecording() {
        val recId = currentRecId ?: return
        currentRecId = null
        // v1.23.46 (audit F-08): capture the context BEFORE anything else —
        // stop() used to clear it first and this early-return then skipped
        // the whole stop (see the note there). The in-process instance path
        // needs no context at all; only the intent fallback does.
        val ctx = appContext
        // v1.23.33 (audit M-44): the instance path first — a background-
        // restricted IDLE phone used to refuse ctx.startService with
        // IllegalStateException, the STOP never reached the service, and the
        // recorder kept burning to the 2-hour cap. The direct in-process
        // call cannot be refused; the intent is only the fallback.
        val svc = CallRecService.instance
        if (svc != null) {
            runCatching { svc.stopRecordingAndFinalize() }
                .onFailure {
                    Log.w(TAG, "direct stop failed (${it.message}) — intent fallback")
                    if (ctx != null) sendStopIntent(ctx, recId)
                }
        } else if (ctx != null) {
            sendStopIntent(ctx, recId)
        } else {
            // v1.23.46 (audit F-08): the one shape that can no longer silently
            // leak — no context AND no live service instance. Say it.
            Log.e(TAG, "cannot stop recording $recId — no context and no service instance")
        }
    }

    private fun sendStopIntent(ctx: Context, recId: String) {
        runCatching {
            ctx.startService(
                Intent(ctx, CallRecService::class.java).apply {
                    action = CallRecService.ACTION_STOP
                    putExtra(CallRecService.EXTRA_REC_ID, recId)
                }
            )
        }.onFailure {
            Log.e(TAG, "could not stop the recording service: ${it.message}")
        }
    }

    /**
     * v1.23.33 (audit M-43): the service reports its finalize-time silence
     * verdict — the "ROM mutes the microphone" badge on the owner's card
     * used to be a field that nothing ever wrote (always false, a dead
     * promise). The heartbeat's mergeCallRecState carries [lastMuted] to
     * the cloud within ~15 min; the pref survives process restarts.
     */
    fun onRecordingFinalized(silent: Boolean) {
        lastMuted = silent
        val ctx = appContext ?: return
        runCatching {
            ctx.getSharedPreferences("callrec_state", Context.MODE_PRIVATE)
                .edit().putBoolean("lastMuted", silent).apply()
        }
    }

    /** v1.23.33 (audit M-43): the persisted verdict (restart-safe). */
    fun mutedFromPrefs(ctx: Context): Boolean =
        ctx.getSharedPreferences("callrec_state", Context.MODE_PRIVATE)
            .getBoolean("lastMuted", false)

    /**
     * Round 2 fix (callrec#5): the service's onDestroy reports a mid-call
     * death (system kill) here. The controller's currentRecId used to stay
     * set with NO live service behind it — a later OFFHOOK without an
     * intervening IDLE then skipped beginRecording for the next call, and
     * the eventual IDLE relaunched the dead service for a pointless
     * ACTION_STOP. Clearing the id keeps the controller honest; the
     * recorder itself is already released by the service and the partial
     * file goes to the orphan sweep exactly as before.
     */
    fun onServiceDiedMidCall() {
        if (currentRecId != null) {
            Log.w(TAG, "recording service died mid-call — controller state cleared")
            currentRecId = null
        }
    }

    private fun hasPermissions(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}
