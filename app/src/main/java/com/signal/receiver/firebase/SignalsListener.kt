package com.signal.receiver.firebase

import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.QuerySnapshot
import com.signal.receiver.SignalApp
import com.signal.receiver.handler.SignalHandler
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.Constants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * v1.7.3 — SECOND delivery path for incoming signals (FCM bypass).
 *
 * WHY THIS EXISTS
 * ===============
 * The normal wake-up chain is: owner writes a signal -> Cloud Function sends a
 * high-priority FCM message -> Google Play Services wakes this process ->
 * SignalHandler dispatches. On aggressive Chinese ROMs (vivo / Honor / Oppo /
 * Xiaomi) that chain breaks in exactly the state a protected phone lives in:
 *
 *  - App swiped away from Recents -> vivo/Honor ROMs treat the swipe like a
 *    force-stop: FCM messages are then NOT delivered at all (not even late)
 *    until the app is opened again. This is the #1 cause of "CHECK REALTIME
 *    says the other phone did not respond".
 *  - Screen off for a while -> the OEM power manager freezes background apps
 *    and throttles their FCM delivery ("battery saver", "smart power").
 *
 * But while THIS PROCESS is alive (accessibility service bound, heartbeat
 * alarm just fired, user just opened the app), the process has full network
 * access — so a direct Firestore listener on the signals addressed to this
 * device receives new signals instantly, no matter what the ROM does to FCM.
 *
 * SAFETY
 * ======
 *  - The FIRST snapshot (existing docs = history) is skipped, so signals are
 *    never replayed on process start — the listener only tails NEW writes.
 *  - Every event still goes through SignalHandler, whose ProcessedSignalsStore
 *    dedupes by signalId (mutex-protected, disk-backed) — so FCM + listener
 *    double delivery still triggers exactly ONE dispatch.
 *  - Expired signals (older than the TTL) are dropped, same as the FCM path.
 *  - On Firestore connection loss the listener re-attaches with a backoff; a
 *    fresh attach skips the initial snapshot again, so nothing replays.
 */
object SignalsListener {
    private const val TAG = "SignalsListener"
    private const val REATTACH_DELAY_MS = 30_000L
    private const val DEVICE_ID_POLL_MS = 5_000L

    @Volatile private var started = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Idempotent — call from [SignalApp.onCreate]. */
    fun ensureStarted(app: SignalApp) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            scope.launch { runLoop(app) }
        }
    }

    private suspend fun runLoop(app: SignalApp) {
        // Registration may not have produced a deviceId yet (fresh install or
        // no network at boot). Poll quietly until it exists, then keep ONE
        // listener attached for the rest of the process lifetime.
        var deviceId = currentDeviceId(app)
        while (deviceId.isBlank()) {
            delay(DEVICE_ID_POLL_MS)
            deviceId = currentDeviceId(app)
        }

        val fs = FirebaseFirestore.getInstance()
        while (true) {
            val dead = CompletableDeferred<Boolean>()
            var firstSnapshot = true
            val registration: ListenerRegistration = fs
                .collection(Constants.FS_COLLECTION_SIGNALS)
                .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, deviceId)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(TAG, "Listener dropped: ${error.message} — reattaching soon")
                        dead.complete(true)
                        return@addSnapshotListener
                    }
                    if (snapshot == null) return@addSnapshotListener
                    if (firstSnapshot) {
                        // Existing docs are history — never replay them.
                        firstSnapshot = false
                        Log.i(TAG, "Signals fallback listener attached")
                        return@addSnapshotListener
                    }
                    dispatchNew(app, snapshot)
                }
            // Suspend until Firestore kills the listener, then back off and
            // re-attach (fresh attach skips its initial snapshot again).
            dead.await()
            registration.remove()
            delay(REATTACH_DELAY_MS)
        }
    }

    /** Tail new signal documents straight into the normal dispatch path. */
    private fun dispatchNew(app: SignalApp, snapshot: QuerySnapshot) {
        for (change in snapshot.documentChanges) {
            if (change.type != DocumentChange.Type.ADDED) continue
            val doc = change.document
            val signal = parse(doc.id, doc.data) ?: continue
            if (signal.isExpired()) {
                Log.i(TAG, "Fallback signal ${signal.signalId} expired — ignored")
                continue
            }
            Log.i(TAG, "Fallback delivery of ${signal.type} signal ${signal.signalId}")
            scope.launch {
                runCatching { SignalHandler.handle(app, signal) }
                    .onFailure {
                        Log.e(TAG, "Fallback dispatch failed for ${signal.signalId}: ${it.message}")
                    }
            }
        }
    }

    /** Current deviceId from settings ("" while registration hasn't run). */
    private suspend fun currentDeviceId(app: SignalApp): String = try {
        app.settingsStore.data.first().deviceId
    } catch (t: Throwable) {
        Log.w(TAG, "deviceId read deferred: ${t.message}")
        ""
    }

    /** Firestore document -> [Signal] (mirrors the Cloud Function payload). */
    private fun parse(signalId: String, data: Map<String, Any?>): Signal? {
        val type = SignalType.fromWire(data[Constants.FS_FIELD_TYPE] as? String) ?: run {
            Log.w(TAG, "Fallback signal $signalId has unknown type — ignored")
            return null
        }
        val createdAt = when (val ts = data[Constants.FS_FIELD_CREATED_AT]) {
            is Timestamp -> ts.toDate().time
            is Number -> ts.toLong()
            else -> System.currentTimeMillis()
        }
        return Signal(
            signalId = signalId,
            type = type,
            title = (data["title"] as? String).orEmpty(),
            message = (data["message"] as? String).orEmpty(),
            sender = data["senderName"] as? String,
            createdAt = createdAt,
            targetDeviceId = (data[Constants.FS_FIELD_TARGET_DEVICE_ID] as? String).orEmpty(),
        )
    }
}
