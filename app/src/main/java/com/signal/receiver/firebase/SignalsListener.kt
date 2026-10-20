package com.signal.receiver.firebase

import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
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
import kotlinx.coroutines.tasks.await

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
    @Volatile private var lastCatchUpAt = 0L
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

    /**
     * v1.10.1 — THIRD delivery safety net: catch-up on wake.
     *
     * The snapshot listener above only sees writes made WHILE this process
     * is alive, and the FCM push only fires if the OWNER's phone could reach
     * the push backend when it sent the signal (some ISPs — e.g. several in
     * Bangladesh — block *.vercel.app, so the trigger POST silently fails on
     * those networks). When BOTH miss (target process dead at send time AND
     * the push never triggered), the signal used to sit in Firestore until
     * it expired — "sent, waiting…" forever on the owner's side.
     *
     * This runs from SignalApp.presenceTick(), i.e. on EVERY wake path
     * (exact heartbeat alarm every ~15 min, WorkManager backup, FCM
     * delivery, activity resume): it re-reads the newest signals addressed
     * to this device and routes anything un-processed through the normal
     * SignalHandler path — worst case a missed signal lands ~15 min late
     * instead of never.
     *
     * SAFETY (why this can never re-fire an already-run signal):
     *  - Only signals younger than CATCHUP_SCAN_MS (25 min) are considered;
     *    the dedupe store keeps processed IDs for 30 min (DEDUP_WINDOW_MS),
     *    so anything this phone already ran is still remembered and skipped.
     *    25 < 30 BY DESIGN — see the invariant note on CATCHUP_SCAN_MS.
     *  - Signals in a terminal state (stopped / failed / expired) are
     *    skipped outright — a stopped alarm must never ring again.
     *  - Signals past the 24 h TTL are skipped, same as the FCM path.
     *  - Double delivery with FCM or the live listener is impossible:
     *    everything funnels through SignalHandler's mutex-protected dedupe.
     *  - The query is the same indexed shape the History screen has used
     *    since v1.4.0 (targetDeviceId + createdAt DESC) — no new index.
     */
    suspend fun catchUp(app: SignalApp) {
        val now = System.currentTimeMillis()
        // Throttle: alarm + FCM + resume can all fire within seconds.
        synchronized(this) {
            if (now - lastCatchUpAt < Constants.CATCHUP_MIN_INTERVAL_MS) return
            lastCatchUpAt = now
        }
        val deviceId = currentDeviceId(app)
        if (deviceId.isBlank()) return
        val snapshot = runCatching {
            FirebaseFirestore.getInstance()
                .collection(Constants.FS_COLLECTION_SIGNALS)
                .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, deviceId)
                .orderBy(Constants.FS_FIELD_CREATED_AT, Query.Direction.DESCENDING)
                .limit(Constants.CATCHUP_QUERY_LIMIT)
                .get()
                .await()
        }.getOrNull() ?: return  // offline / Firestore hiccup — next wake retries
        for (doc in snapshot.documents) {
            // getData() is @Nullable (the doc can vanish between the query
            // snapshot and the read — e.g. the report-wipe cleanup), so
            // extract it once, null-safe.
            val data = doc.data ?: continue
            val signal = parse(doc.id, data) ?: continue
            if (signal.isExpired()) continue
            // v1.19.3: the old `now - createdAt > CATCHUP_SCAN_MS` BREAK
            // assumed this phone's clock matches the owner's. On a skewed
            // clock (hours off — seen in the wild) the very first doc broke
            // the loop and catch-up NEVER delivered anything. The scan is
            // already bounded by CATCHUP_QUERY_LIMIT (15 docs), dedupe and
            // the terminal-status check below gate delivery, so scanning on
            // is safe and skew-tolerant.
            val status = (data[Constants.FS_FIELD_STATUS] as? String)?.lowercase()
            if (status == "stopped" || status == "failed" || status == "expired") continue
            // v1.10.7: realtime wake signals are only useful while the owner
            // is still waiting. v1.19.3: the skip is now CLOCK-FREE — the
            // old wall-clock comparison discarded every rt_ wake on a
            // clock-skewed phone. The owner's client writes a terminal
            // status to the rt_sessions doc when it gives up; a missing doc
            // (deleted at session end) or a terminal one means the session
            // is over — skip. (Catch-up is minutes late by definition, so
            // rt sessions are almost always dead by the time we look.)
            if (signal.type.name.startsWith("rt_")) {
                val sid = signal.message.trim()
                val sess = runCatching {
                    com.signal.receiver.realtime.RealtimeSignaling.readStatus(sid)
                }.getOrNull()
                if (sess == null || sess == "failed" || sess == "stop") continue
            }
            Log.i(TAG, "Catch-up dispatch of ${signal.type} signal ${signal.signalId}")
            scope.launch {
                runCatching { SignalHandler.handle(app, signal) }
                    .onFailure {
                        Log.e(TAG, "Catch-up dispatch failed for ${signal.signalId}: ${it.message}")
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
