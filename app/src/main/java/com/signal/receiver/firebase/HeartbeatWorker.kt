package com.signal.receiver.firebase

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Presence

/**
 * Periodic presence heartbeat — see FirestoreRepository.heartbeat().
 *
 * Runs every [com.signal.receiver.util.Presence.HEARTBEAT_INTERVAL_MINUTES]
 * minutes (the WorkManager periodic floor) and refreshes this device's
 * Firestore doc so the owner's Sender screen can show an honest
 * "Active now / Seen X ago" state.
 *
 * Why a periodic worker and not just FCM receipts: the target (kid) device
 * may go weeks without receiving a signal, so its `lastSeen` would rot and
 * it would permanently look "Offline" even while online. A 15-minute
 * heartbeat keeps the status truthful without any visible UI — nothing
 * changes for the holder of a protected phone.
 *
 * Failure policy: NEVER retry aggressively. A failed write (no net, Doze
 * deferral, auth not ready) simply waits for the next periodic cycle — the
 * status labels tolerate up to two missed cycles by design.
 */
class HeartbeatWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = SignalApp.get(applicationContext)
        // presenceTick (not plain heartbeat): if this phone's FIRST
        // registration failed at install time, this retries it — otherwise
        // the device would never appear in the owner's picker.
        runCatching { app.presenceTick() }
            .onFailure { Log.w(TAG, "Presence tick skipped/failed: ${it.message}") }
        // success() even on failure — the next periodic cycle retries soon
        // enough, and Result.retry() would back off much longer than 15 min.
        return Result.success()
    }

    companion object {
        private const val TAG = "HeartbeatWorker"
    }
}
