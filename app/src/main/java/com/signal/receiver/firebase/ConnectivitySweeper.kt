package com.signal.receiver.firebase

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * v1.23.30 CONNECTIVITY-REGAIN SWEEP (kid build only) — the weak-network
 * command-reception fix.
 *
 * THE FIELD SHAPE THIS ANSWERS (owner report: "olpo network thakleu kaj
 * kore amar command thik vabe receive kore" — even on a thin network the
 * commands must be received properly):
 *
 *  A kid phone on a weak/2G-ish link spends minutes at a time OFFLINE —
 *  the Firestore listener drops, FCM goes quiet, the heartbeat write
 *  fails. Commands sent during those gaps sit in Firestore untouched
 *  until the NEXT wake path fires: the ~15-min heartbeat alarm (a full
 *  quarter hour of dead air on a phone whose process is alive and merely
 *  disconnected — absurd, but that was the only timer running).
 *
 *  THE FIX: a ConnectivityManager.NetworkCallback registered for the
 *  process lifetime. The moment ANY network becomes AVAILABLE (2G back,
 *  Wi-Fi re-associated), run one [SignalApp.presenceTick] after a short
 *  settle delay: startup chain (auth/pair/keys), heartbeat write, the
 *  missed-signal catch-up, the admin-power ensure — the whole every-wake
 *  safety net, seconds after the link returns instead of minutes.
 *
 *  Firestore's own SDK reconnect logic only re-establishes the WATCH
 *  STREAM; it never re-runs the request-path catch-up, and FCM redelivers
 *  only what it still holds. This sweep is the piece that makes a
 *  returning link mean "commands land now".
 *
 * COST / SAFETY:
 *  - Registering a NetworkCallback holds no wake lock and no radio — the
 *    system calls it when a network transition already happened.
 *  - onAvailable can fire in bursts (Wi-Fi + cell flapping); the sweep is
 *    throttled to one per [SWEEP_MIN_INTERVAL_MS] and skipped entirely
 *    while the callback registration itself fails (ROM quirk).
 *  - Every path it runs is idempotent + throttled by design (presenceTick
 *    serializes on the startup mutex; catchUp has its own 4-min slot).
 *  - Full (owner) flavor: never registered — the owner phone sends
 *    commands with the app in the foreground and its own network path
 *    handles that side.
 */
object ConnectivitySweeper {

    private const val TAG = "ConnectivitySweeper"

    /** One sweep per 90 s at most — a flapping link must not spam
     *  presenceTick (which itself is cheap, but it does several Firestore
     *  reads + one write per run). */
    private const val SWEEP_MIN_INTERVAL_MS = 90_000L

    /** Settle delay after onAvailable: the link's first routable moment
     *  comes a beat after the callback — give DNS + the radio a moment
     *  before the Firestore traffic starts. */
    private const val SETTLE_DELAY_MS = 2_500L

    @Volatile private var started = false

    // v1.23.69 (stability round): atomic — see the CAS in onAvailable.
    private val lastSweepAt = java.util.concurrent.atomic.AtomicLong(0L)

    /** Idempotent — call from [SignalApp.onCreate]. Kid build only. */
    fun ensureStarted(app: SignalApp) {
        if (!AppMode.KID) return
        if (started) return
        synchronized(this) {
            if (started) return
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val ok = runCatching {
                cm.registerNetworkCallback(
                    request,
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            // v1.23.69 (stability round): CAS instead of
                            // check-then-set — a burst of onAvailable
                            // callbacks could BOTH pass the gap check and
                            // BOTH launch a sweep (the tick serializes on
                            // the startup mutex, but the duplicate work
                            // and its log noise were real).
                            val now = SystemClock.elapsedRealtime()
                            val prev = lastSweepAt.get()
                            if (now - prev < SWEEP_MIN_INTERVAL_MS) return
                            if (!lastSweepAt.compareAndSet(prev, now)) return
                            Log.i(TAG, "network available — sweeping for missed commands")
                            app.appScope.launch(Dispatchers.IO) {
                                runCatching { delay(SETTLE_DELAY_MS) }
                                runCatching { app.presenceTick() }
                                    .onFailure {
                                        Log.w(TAG, "sweep tick failed: ${it.message}")
                                    }
                            }
                        }
                    },
                )
            }.isSuccess
            if (ok) {
                started = true
                Log.i(TAG, "connectivity sweep armed (kid)")
            } else {
                Log.w(TAG, "connectivity sweep NOT armed — ROM refused the callback")
            }
        }
    }
}
