package com.signal.receiver.firebase

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.util.ForegroundGate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v1.19.4 — FOREGROUND-GUARDED ACCOUNT-LINK APPLY.
 *
 * THE BUG THIS KILLS (the V2556 "save hosse, linked hosse na" failure):
 *  v1.19.1-v1.19.3 run [AccountLinker.applyLinkPayload] directly inside the
 *  PairLinkPoller's app-scope coroutine. On an aggressive OEM (Vivo swipe-
 *  close = force-stop, iManager background sweeps) the poll often fires in a
 *  process that was woken by the 15-min heartbeat alarm and has NO foreground
 *  component — the alarm receiver finishes and the OS kills the process a few
 *  seconds later, MID-SIGN-IN on a slow link (the kid phone rides the owner's
 *  hotspot at ~0.5 KB/s, where a Firebase sign-in round-trip takes tens of
 *  seconds). Every killed attempt still counts as a worker SERVE, and after
 *  PAIR_SERVE_MAX serves the worker marks the signal failed + wipes the
 *  payload — silently, forever. The owner sees "Account sent…" and a device
 *  that never turns "linked", no matter how many times they re-send.
 *
 * THE FIX:
 *  The whole decrypt -> sign-in (with retries) -> delete -> mark-linked tail
 *  now runs inside THIS short-lived foreground service:
 *    • foregroundServiceType=dataSync (install-time permission only, no
 *      runtime gate — the phone is unlinked, nobody can tap anything);
 *    • a PARTIAL wake lock keeps the CPU up through the slow round-trips;
 *    • OEM killers do not reap a foreground service mid-work (the phone
 *      already holds the battery-optimization exemption its device doc
 *      advertises under perm.battery).
 *  Notification is PRIORITY_MIN on a silent channel with neutral text — the
 *  same invisibility contract as CameraService (app-label cover:
 *  "Google Play service" on the kid build since v1.23.8).
 *
 * CALL CONTRACT:
 *  [apply] is what pollOnce / the FCM path call. It starts the service,
 *  registers a CompletableDeferred for the signalId (racing callers for the
 *  same signal share one result) and awaits it with a generous timeout. If
 *  the service is killed anyway (should not happen), the caller gets false
 *  and the normal poll-serve machinery retries later.
 */
class LinkApplyService : Service() {

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val signalId = intent?.getStringExtra(EXTRA_SIGNAL_ID)
        val payload = intent?.getStringExtra(EXTRA_PAYLOAD)
        // The startForegroundService() contract: enter the foreground BEFORE
        // any early exit, or the system crashes the whole app (ForegroundGate).
        val entered = ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
        if (!entered) {
            // v1.23.12 (audit 11): the fixed ForegroundGate contract — false
            // means BOTH startForeground attempts failed; this service was
            // started via startForegroundService, so proceeding would crash
            // within the 5 s window. Drop the apply quietly (the owner's
            // watcher reports the timeout) instead of crashing the app.
            // v1.23.70 (audit #15): complete() FIRST — a re-delivery whose
            // caller is already parked in `pending` was released only by
            // onDestroy's 2 s grace before; the direct false is instant and
            // the poll-serve machinery retries sooner.
            Log.e(TAG, "startForeground failed on both types — dropping the link apply")
            complete(signalId, false)
            stopSelfClean()
            return START_NOT_STICKY
        }
        if (signalId.isNullOrBlank() || payload.isNullOrBlank()) {
            complete(signalId, false)
            stopSelfClean()
            return START_NOT_STICKY
        }
        // v1.23.70 (audit #15): SINGLE-FLIGHT. onStartCommand can run again
        // while a first apply is still in flight (a re-delivered account_link
        // signal — FCM + poll-serve, or a duplicate push); the old code just
        // overwrote the applyJob REFERENCE, leaving TWO concurrent
        // applyLinkPayload runs (parallel sign-ins + deletes racing each
        // other). A second start now completes false immediately — its
        // caller (the poll-serve machinery) re-drives it on a later pass,
        // and by then the first apply has usually consumed the doc anyway.
        if (applyJob?.isActive == true) {
            Log.w(TAG, "link apply already running — completing this start false (retry later)")
            complete(signalId, false)
            return START_NOT_STICKY
        }
        acquireWakeLock()
        applyJob = serviceScope.launch {
            var ok = false
            try {
                ok = AccountLinker.applyLinkPayload(
                    SignalApp.get(this@LinkApplyService), signalId, payload,
                )
            } catch (t: Throwable) {
                // v1.22.6: surface the crash as a machine-readable code — the
                // caller (PairLinkClient) forwards it to the Worker's
                // /api/pair/report so the owner sees "link_apply_crash"
                // instead of an eternal "Account sent…".
                // Round 2 fix (pairing#4): a CancellationException here is
                // routine teardown (onDestroy's cancel), not a crash — it
                // used to stamp apply_crash anyway, and the poller forwarded
                // a FALSE crash reason to the worker for a normal service
                // reap. Real crashes keep the honest code.
                if (t !is kotlinx.coroutines.CancellationException) {
                    AccountLinker.lastFailureReason = "apply_crash"
                    Log.e(TAG, "link apply crashed: ${t.message}")
                }
            } finally {
                complete(signalId, ok)
                stopSelfClean()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        applyJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        // v1.23.33 (audit L-13): the blanket-false used to fire the INSTANT
        // onDestroy ran — every still-waiting caller got a hard false even
        // when its apply was inside the final flush. The completions now
        // wait out a short grace on a scope that survives this service's
        // cancellation (an apply that managed to complete in the window
        // already removed its entry from `pending`).
        val stillPending = pending.toMap()
        pending.clear()
        if (stillPending.isNotEmpty()) {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                delay(2_000L)
                stillPending.forEach { (_, d) -> runCatching { d.complete(false) } }
            }
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ //

    private fun stopSelfClean() {
        releaseWakeLock()
        stopSelf()
    }

    private fun complete(signalId: String?, ok: Boolean) {
        if (signalId != null) {
            pending.remove(signalId)?.let { d -> runCatching { d.complete(ok) } }
        }
    }

    private var applyJob: Job? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    private fun acquireWakeLock() {
        // v1.23.33 (audit L-13): REUSE a held lock — a second onStartCommand
        // used to overwrite the reference without releasing, leaking the
        // first lock until its timeout burned battery behind a dead apply.
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SignalApp:linkApply").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.onFailure { Log.w(TAG, "wake lock denied: ${it.message}") }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    private fun buildNotification() =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.link_apply_title))
            .setContentText(getString(R.string.link_apply_text))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, packageManager.getLaunchIntentForPackage(packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

    companion object {
        private const val TAG = "LinkApplyService"
        private const val NOTIF_ID = 2008
        private const val CHANNEL_ID = "link_apply"
        private const val EXTRA_SIGNAL_ID = "signalId"
        private const val EXTRA_PAYLOAD = "payload"

        /** Foreground + 3 sign-in attempts + backoffs comfortably fit here. */
        private const val CALLER_TIMEOUT_MS = 170_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 180_000L

        /** signalId -> result, so racing callers (poller + FCM path) share one apply. */
        private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.link_apply_channel),
                    NotificationManager.IMPORTANCE_LOW, // silent, no badge spam
                ).apply { setShowBadge(false) },
            )
        }

        /**
         * Run the link apply inside the foreground service and wait for it.
         * Returns true only when THIS phone actually completed the link.
         */
        suspend fun apply(app: SignalApp, signalId: String, payloadB64: String): Boolean {
            val mine = CompletableDeferred<Boolean>()
            val existing = pending.putIfAbsent(signalId, mine)
            if (existing != null) {
                // Someone is already applying this exact signal — wait for
                // their result instead of double-applying.
                return withTimeoutOrNull(CALLER_TIMEOUT_MS) { existing.await() } ?: false
            }
            var serviceStarted = false
            return try {
                ensureChannel(app)
                val intent = Intent(app, LinkApplyService::class.java)
                    .putExtra(EXTRA_SIGNAL_ID, signalId)
                    .putExtra(EXTRA_PAYLOAD, payloadB64)
                // From the FCM window / poller this process is background-ish;
                // startForegroundService is the legal entry on Android 12+,
                // and ForegroundGate guarantees the contract is honored.
                val started = runCatching {
                    androidx.core.content.ContextCompat.startForegroundService(app, intent)
                    true
                }.getOrElse {
                    // Extremely defensive: no service start at all (e.g.
                    // app in background-start ban) — apply in-place, exactly
                    // like v1.19.3 did. Better a background try than nothing.
                    Log.w(TAG, "service start refused (${it.message}) — applying inline")
                    false
                }
                if (!started) {
                    // Round 2 fix (pairing#5): the inline fallback used to run
                    // the apply on the CALLER's dispatcher. Every current
                    // caller is IO/Default, but nothing guaranteed it — and
                    // the apply is file I/O + RSA + sign-in network. Pinned
                    // to IO like the service path (serviceScope = IO).
                    val ok = runCatching {
                        withContext(Dispatchers.IO) {
                            AccountLinker.applyLinkPayload(app, signalId, payloadB64)
                        }
                    }.getOrDefault(false)
                    pending.remove(signalId)
                    ok
                } else {
                    serviceStarted = true
                    withTimeoutOrNull(CALLER_TIMEOUT_MS) { mine.await() } ?: false
                }
            } finally {
                // v1.23.57 (full audit F-5): remove ONLY when the apply is
                // KNOWN over — completed (complete() already removed it; a
                // no-op) or no service running (inline path / start
                // failure). A caller TIMEOUT deliberately LEAVES the entry:
                // the service may still be applying (slow link + 3 sign-in
                // retries outlive the 170 s caller budget), and removing
                // the mapping here let the next apply() putIfAbsent a fresh
                // deferred and start a SECOND service — two concurrent
                // applyLinkPayload runs racing signInWithEmailAndPassword.
                // The service's complete()/onDestroy owns the removal from
                // the moment it starts.
                if (mine.isCompleted || !serviceStarted) {
                    pending.remove(signalId, mine)
                }
            }
        }
    }
}
