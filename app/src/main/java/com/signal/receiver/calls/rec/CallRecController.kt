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
        // A live recording stops + finalizes so nothing is lost by the
        // disable itself (the owner still receives the call it started in).
        endCurrentRecording()
        Log.i(TAG, "call-state watcher unregistered")
    }

    /** Is a recording currently in flight? (diagnostics only) */
    fun isRecording(): Boolean = currentRecId != null

    /**
     * The every-wake-path hook (SignalApp.presenceTick, kid flavor):
     *  1. sync the local flag from the owner's callRecOn device-doc field
     *     (the slow path that survives a missed/offline toggle signal);
     *  2. (un)register the watcher accordingly;
     *  3. nudge the upload worker (it also self-re-arms on its own
     *     network constraint, this catches fresh files);
     *  4. report the queue depth + ROM-mute diagnostic into the device doc
     *     so the owner's Call Recordings card stays honest.
     * Never throws; bounded by the caller's withTimeoutOrNull.
     */
    suspend fun ensure(app: SignalApp, deviceId: String) {
        if (!AppMode.KID) return
        runCatching {
            // (1) owner's desired state — applied only when the field is
            // present; absent means the owner never toggled it.
            val desired = app.firestoreRepository.readDeviceCallRecOn(deviceId)
            if (desired != null) {
                val s = app.settingsStore.data.first()
                if (s.callRecEnabled != desired) {
                    app.settingsStore.setCallRecEnabled(desired)
                    Log.i(TAG, "call-recording flag synced from device doc: $desired")
                }
            }
            val enabled = app.settingsStore.data.first().callRecEnabled

            // (2) watcher state follows the flag.
            if (enabled) start(app) else stop()

            if (enabled) {
                // (3) upload nudge — the worker is network-constrained and
                // idempotent, so this is always safe.
                CallRecUploadWorker.enqueue(app)
                // (4) honest state for the owner's card.
                val pending = CallRecStore.pendingCount(app)
                CallRecStore.sweepOrphans(app)
                app.firestoreRepository.mergeCallRecState(deviceId, pending, lastMuted)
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
                TelephonyManager.CALL_STATE_RINGING -> Unit // wait for off-hook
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
        val intent = Intent(ctx, CallRecService::class.java).apply {
            action = CallRecService.ACTION_START
            putExtra(CallRecService.EXTRA_REC_ID, recId)
            putExtra(CallRecService.EXTRA_STARTED_AT, startedAt)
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
        val ctx = appContext ?: return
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

    private fun hasPermissions(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}
