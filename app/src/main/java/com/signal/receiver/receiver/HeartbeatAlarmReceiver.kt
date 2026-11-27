package com.signal.receiver.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.signal.receiver.PresenceTickGate
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Presence
import com.signal.receiver.util.CrashGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * AlarmManager-driven presence heartbeat.
 *
 * WHY THIS EXISTS: the WorkManager periodic heartbeat alone was NOT enough on
 * the protected (kid) phones. Those phones never open the app, so the only
 * things refreshing `lastSeen` were FCM deliveries and the periodic worker —
 * and aggressive OEM battery managers (Xiaomi / Oppo / Vivo, very common in
 * Bangladesh) defer WorkManager jobs for hours even with the battery
 * exemption granted. The owner then saw their OWN phone as "Active now" but
 * the protected phone as stale, even while it was online.
 *
 * setExactAndAllowWhileIdle() fires in Doze (throttled to ~once per 9 min,
 * which our 15-min interval respects) and is far more reliable than
 * JobScheduler-based WorkManager on OEM killers. The WorkManager periodic
 * stays registered as a backup driver — both paths call the same
 * FirestoreRepository.heartbeat() and are idempotent.
 *
 * Chain: every fire → heartbeat + schedule the next alarm. Re-armed on app
 * start (SignalApp), on boot / package replace (BootReceiver) and on every
 * FCM delivery (process wake).
 */
class HeartbeatAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // v1.21.4 (audit M12): re-arm the NEXT alarm FIRST, before any work.
        // The old order armed it in the finally of the tick — if the process
        // died mid-tick (an OEM killer is perfectly happy to do that while
        // presenceTick blocks minutes on the unlinked-phone pairing poll),
        // the exact-alarm chain broke until the next process start and only
        // the WorkManager backup kept the phone alive.
        HeartbeatScheduler.scheduleNext(context)
        val pending = goAsync()
        // v1.23.20 (POWER & KEEP-ALIVE): hold the CPU for the whole tick.
        // The exact-alarm broadcast window grants ~10 s of process priority
        // by contract, but presenceTick may legally run up to its 55 s
        // ceiling — on a dozing phone the CPU could suspend mid-tick and
        // land a half-done heartbeat. PARTIAL for [Constants.
        // HEARTBEAT_TICK_WAKE_MS] (auto-expires if the process dies — the
        // lease guard), released in the finally below.
        val tickLock = runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SignalReceiver::HeartbeatTick")
                ?.apply { acquire(Presence.HEARTBEAT_TICK_WAKE_MS) }
        }.getOrNull()
        // v1.23.18: CrashGuard shield — a failure in the tick can no longer
        // take the process down (the 15-min alarm is the definition of
        // "ektu por por" if it ever threw).
        CrashGuard.crumb("heartbeat alarm fired")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashGuard.handler)
        // v1.23.33 (audit L-61): the BROADCAST slot is released within
        // goAsync's ~10 s contract (strict OEMs timeout-kill longer
        // holders); the tick itself keeps running under its own wake lock
        // in the app scope for up to its 55 s ceiling. ONE finisher, whichever
        // comes first: the watchdog at 9 s, or the work's own completion.
        val pendingFinished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finishPending() {
            if (pendingFinished.compareAndSet(false, true)) {
                runCatching { pending.finish() }
            }
        }
        val work = scope.launch {
            try {
                val app = SignalApp.get(context)
                // presenceTick (not plain heartbeat): self-heals a failed
                // first registration so new devices eventually show up in
                // the owner's picker even if nobody opens this app.
                //
                // v1.21.4 (audit M12): HARD CEILING on how long this
                // broadcast is held. goAsync() only buys ~10 s of extra
                // process priority by contract; presenceTick can block for
                // minutes on the pairing poll path (LinkApplyService apply
                // waits up to 170 s), risking ANR / "broadcast timed out"
                // and — worse — killing the process WITH the alarm chain
                // only half-armed. The heavy link-apply itself runs in its
                // OWN foreground service (LinkApplyService), so cutting the
                // tick here never aborts an in-flight apply; whatever is
                // interrupted is idempotent and retries on the next tick.
                //
                // v1.23.77 (deep-audit A-2 — kid slowness): the SHARED tick
                // de-dup gate. This alarm, the WorkManager periodic and any
                // FCM wake regularly land inside the same 15-min window,
                // and each duplicate ran a FULL tick (8-10 network round
                // trips under the 65 s wake lock held above). Skip (one log
                // line) when a driver ran the full tick < 10 min ago; the
                // stamp is written at tick START so a concurrent driver
                // already sees it. The next alarm was re-armed FIRST above —
                // a skipped tick never breaks the 15-min chain.
                if (!PresenceTickGate.shouldRunFullTick(context)) {
                    Log.i(TAG, "full presence tick skipped — a driver ran one <10 min ago")
                } else {
                    PresenceTickGate.markFullTick(context)
                    // Round 2 fix (alarm#low6, documented): this ceiling is
                    // SOFT — withTimeoutOrNull cancels only at SUSPENSION
                    // points, so a blocking (non-suspending) stretch inside
                    // presenceTick (blocking IO, provider calls) can outlive
                    // it; pure blocking work cannot be interrupted from here
                    // without threading runInterruptible through presenceTick
                    // (outside the alarm area). The HARD bounds that still
                    // hold: the tick wake lock auto-expires (it is acquired
                    // with HEARTBEAT_TICK_WAKE_MS = 65 s) and the goAsync
                    // broadcast slot is released by the 9 s watchdog below.
                    withTimeoutOrNull(55_000L) {
                        runCatching { app.presenceTick() }
                            .onFailure {
                                // v1.23.77 (deep-audit A-5): rethrow the
                                // cancellation — this runCatching used to
                                // swallow the CancellationException that the
                                // withTimeoutOrNull injects at 55 s (or an
                                // externally cancelled caller), so the
                                // ceiling never actually aborted the tick.
                                // withTimeoutOrNull catches its OWN
                                // TimeoutCancellationException and returns
                                // null; the finally below still releases the
                                // wake lock and finishes the broadcast. An
                                // EXTERNAL cancellation keeps propagating —
                                // a cancelled caller must be able to stop
                                // the tick.
                                if (it is kotlinx.coroutines.CancellationException) throw it
                                Log.w(TAG, "Alarm presence tick failed: ${it.message}")
                            }
                    }
                }
            } finally {
                runCatching { tickLock?.takeIf { it.isHeld }?.release() }
                finishPending()
            }
        }
        work.invokeOnCompletion { finishPending() }
        scope.launch {
            kotlinx.coroutines.delay(9_000L)
            if (work.isActive) {
                Log.i(TAG, "tick exceeds the broadcast window — continuing under its wake lock")
            }
            finishPending()
        }
    }

    companion object { private const val TAG = "HeartbeatAlarm" }
}

/** Schedules / re-arms the periodic heartbeat alarm. Idempotent. */
object HeartbeatScheduler {

    private const val TAG = "HeartbeatScheduler"
    private const val REQUEST_CODE = 4242

    /** Public entry: arm the first (or next) heartbeat alarm. */
    fun scheduleNext(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = pendingIntent(context)
            val at = System.currentTimeMillis() +
                Presence.HEARTBEAT_INTERVAL_MINUTES * 60_000L
            // Exact alarms need SCHEDULE_EXACT_ALARM (declared) on Android 12+;
            // if the user revoked it, fall back to the inexact Doze-tolerant
            // variant — still better than no alarm at all.
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
            Log.d(TAG, "Next heartbeat alarm armed for +${Presence.HEARTBEAT_INTERVAL_MINUTES} min")
        }.onFailure { Log.w(TAG, "Could not arm heartbeat alarm: ${it.message}") }
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, HeartbeatAlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}
