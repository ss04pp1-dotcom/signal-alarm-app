package com.signal.receiver.firebase

import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.QuerySnapshot
import com.signal.receiver.SignalApp
import com.signal.receiver.handler.SignalHandler
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.Constants
import com.signal.receiver.util.CrashGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import com.signal.receiver.util.Presence

/**
 * v1.23.58 — the PURE throttle decision behind SignalsListener.catchUp.
 * Top-level (not inside the object) so the JVM test suite can pin its
 * exact semantics without loading any Firebase/Android class:
 *
 *  - a NORMAL run needs the full 4-min window since the last run of
 *    EITHER kind (a forced run was a real query too);
 *  - a FORCED run (attach sweep / post-signal sweep / wake-nudge handler)
 *    needs only FORCED_CATCHUP_MIN_GAP_MS since the last FORCED run —
 *    this is the whole consecutive-command fix: the slot burned by the
 *    PREVIOUS command's wake must not starve the recovery of the command
 *    that followed it seconds later;
 *  - the forced slot is never touched by a normal run, so a normal run
 *    cannot starve a later forced sweep.
 */
internal fun catchUpGateDecision(
    nowMs: Long,
    lastCatchUpAt: Long,
    lastForcedCatchUpAt: Long,
    force: Boolean,
    normalWindowMs: Long = Presence.CATCHUP_MIN_INTERVAL_MS,
    forcedGapMs: Long = Presence.FORCED_CATCHUP_MIN_GAP_MS,
): Boolean =
    (nowMs - lastCatchUpAt >= normalWindowMs) ||
        (force && nowMs - lastForcedCatchUpAt >= forcedGapMs)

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

    /** v1.23.57 (full audit F-1): the catch-up query's hard deadline —
     *  mirrors FirestoreRepository.SIGNAL_RPC_BOUND_MS (private there). */
    private const val SIGNAL_RPC_BOUND_MS = 8_000L

    /**
     * v1.23.64 (THE "captures still arrive slower" FIX, command half):
     * while this phone's OWN Firestore channel is degraded (a stall
     * detected within the last DEGRADED_WINDOW_MS — the heartbeat keeps
     * stamping it on a long-degraded phone), poll the Worker's
     * /api/sig-bridge/pending at this cadence INSTEAD of waiting for the
     * next FCM push / heartbeat / catch-up window. A command (a capture
     * ask) then lands within ~15 s even when the direct listener is dead
     * and FCM is ROM-throttled — the exact "captures still arrive
     * (slower)" class the owner's screenshot showed. ~20 polls / 5 min
     * stays well inside the Worker's 60/5-min sig-bridge PENDING bucket
     * (v1.23.78: polls and result writes have SEPARATE buckets — the
     * poll cadence can never starve a capture's upload writes again).
     */
    private const val DEGRADED_POLL_CADENCE_MS = 15_000L

    /**
     * v1.23.64: how recent a stall keeps the fast poll armed. Mirrors
     * ScreenshotService's STALL_FAST_LANE_WINDOW_MS (20 min — covers the
     * heartbeat's ~15-min stamping; ages out after two missed stamps so a
     * healthy channel stops paying the polls).
     */
    private const val DEGRADED_WINDOW_MS = 20 * 60_000L

    /**
     * v1.23.64: idle cadence of the degraded-watch loop while the
     * channel looks healthy — cheap enough to run forever, fast enough
     * to arm the 15 s poll within seconds of a fresh stall stamp.
     */
    private const val DEGRADED_POLL_IDLE_MS = 45_000L

    /**
     * v1.23.77 (deep-audit A-1 — kid slowness): the CAP of the adaptive
     * idle backoff ladder the kid flavor's always-on pending poll now
     * climbs (see [nextIdlePollDelayMs]) — 3 x the base cadence.
     */
    private const val DEGRADED_POLL_IDLE_MAX_MS = 180_000L

    /**
     * v1.23.77 (deep-audit A-1): consecutive EMPTY idle polls before the
     * backoff ladder starts stepping (45 s -> 90 s -> 180 s cap).
     */
    private const val EMPTY_POLL_BACKOFF_AFTER = 5

    /**
     * v1.23.81 (the quota round): when the Worker REFUSES the pending
     * poll with quota_exhausted (Firestore's free daily quota is dead —
     * the 2026-11-20 field state, proven live: every read 429'd while the
     * phones sat on a perfect network), hammering it every 15 s is pure
     * waste — the answer cannot change until the Pacific-midnight reset.
     * The poller backs off to this cadence until a poll succeeds again;
     * FCM (the primary command lane) is unaffected, so command latency
     * only degrades for the FCM-lost fallback class.
     */
    private const val QUOTA_POLL_BACKOFF_MS = 5 * 60_000L

    /**
     * v1.23.81 (the quota round): other REFUSALS (rate_limited windows,
     * transient Worker 5xx) back off to this — longer than a settle
     * retry, far shorter than the quota verdict.
     */
    private const val REFUSED_POLL_BACKOFF_MS = 60_000L

    /**
     * v1.23.81 (the quota round): the since-gated poll carries the
     * watermark (newest doc createdAt seen) and the Worker answers
     * "nothing new" with a 1-doc probe instead of the 50-doc page. A
     * forced FULL pull at least this often is the safety net for what the
     * watermark cannot express: two docs created in the same millisecond
     * (the probe's newest == the watermark hides the second), or a doc
     * that landed while the app was mid-poll. 10 min: 144 full pulls/day
     * worst case instead of 5,760 — and each only pays for docs that
     * actually exist.
     */
    private const val FULL_PULL_EVERY_MS = 10 * 60_000L

    /**
     * v1.23.81 (the quota round): the fallback LISTENER's window — the
     * live tail only needs the NEWEST docs (missed older ones are the
     * one-shot catch-up's job, and the ProcessedSignalsStore + terminal
     * filters make anything older a re-read the quota still pays for).
     * The listener had NO limit at all: every re-attach's initial
     * snapshot re-read the day's WHOLE doc set (Firestore bills the reads
     * even though the app skips the snapshot as history) — on the
     * BD-NAT phone's flapping channel that was one of the two burners
     * that killed the free plan's 50K daily reads. 15 newest docs covers
     * every realistic in-flight burst.
     */
    private const val LISTEN_WINDOW_LIMIT = 15L

    /**
     * v1.23.81 (the quota round): the non-denied re-attach BASE. A
     * flapping watch stream (the BD-NAT class) re-attaching every 30 s
     * pays a fresh initial snapshot + an attach-sweep catch-up EVERY
     * cycle — see [LISTEN_WINDOW_LIMIT] for the bill. The degraded
     * phone's command latency is covered by the 15 s bridge poll (that
     * is its entire job), so the listener's re-attach on a QUICK drop
     * (the listener lived < [HEALTHY_LISTEN_MS]) now steps 30 s -> 45 s
     * -> 67 s -> ... -> [REATTACH_BACKOFF_MAX_MS]; a healthy attach
     * resets it.
     */
    private const val REATTACH_BACKOFF_MAX_MS = 3 * 60_000L

    /** v1.23.81: an attach that survives this long is "healthy" — it
     *  resets the flapping backoff ladder in [runLoop]. */
    private const val HEALTHY_LISTEN_MS = 60_000L

    /**
     * v1.19.14 (audit L2): an UNLINKED phone's signals query is refused
     * by the locked rules, so the old fixed 30 s reattach burned a denied
     * query twice a minute for as long as the phone sat pending. On
     * repeated PERMISSION_DENIED the wait now escalates (30 s -> 1 min ->
     * 2 min -> 5 min cap) and resets the moment a listener attaches
     * healthy again. [poke] lets AccountLinker cut the wait short the
     * instant the phone links — the query is allowed from that moment,
     * so the fallback listener returns immediately instead of one
     * backoff step late. The FCM push and presenceTick catch-up paths
     * never depended on this loop.
     */
    private const val DENIED_BACKOFF_MAX_MS = 5 * 60_000L

    @Volatile private var started = false
    @Volatile private var lastCatchUpAt = 0L
    @Volatile private var poked = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashGuard.handler)

    /**
     * v1.23.58: stamp of the last FORCED catch-up run (attach sweeps +
     * post-signal sweeps + the wake-nudge handler). Independent from
     * [lastCatchUpAt] on purpose — see [catchUpGateDecision].
     */
    @Volatile private var lastForcedCatchUpAt = 0L

    /** v1.23.58: the pending delayed post-signal sweep job, if any —
     * see [schedulePostSignalSweep]. */
    @Volatile private var postSweepJob: Job? = null

    /**
     * v1.23.77 (deep-audit A-1 — kid slowness): consecutive EMPTY results
     * of the always-on idle pending poll (pending == null — a timed-out
     * poll included — or an empty list). Only [runDegradedWatch]'s single
     * coroutine ever touches it, so it needs no synchronization.
     */
    private var emptyPollStreak = 0

    /**
     * v1.23.48 (audit F-18): the catch-up dispatch gate. The paginated
     * catch-up can collect up to 150 non-terminal docs (3 pages x 50) and
     * used to fire one unbounded scope.launch PER doc — a deeply backed-up
     * queue (a phone frozen for hours coming back online) threw 150
     * CONCURRENT SignalHandler.handle coroutines at once: 150 Firestore
     * listeners, 150 capture-service start races, 150 notification posts.
     * Eight concurrent dispatches bound the burst while keeping every
     * doc dispatched (the semaphore is FIFO — nothing is dropped, and the
     * catch-up is a recovery path, not a latency-critical one).
     */
    private val catchUpDispatchGate = Semaphore(8)

    /**
     * v1.21.4 (audit F1): doc ids this listener instance already dispatched.
     * WHY: after a Firestore watch-stream reset (resume-token break — a
     * known SDK behavior after prolonged disconnects) the SAME listener can
     * re-deliver pre-existing docs as DocumentChange.Type.ADDED. The
     * ProcessedSignalsStore dedupe only remembers 30 min, so without this
     * set a reset could replay hours of history at once (every alarm
     * re-ringing in a burst). Bounded like the dedupe ring.
     */
    private val seenIds = LinkedHashSet<String>()
    private const val SEEN_MAX_N = 300

    /**
     * v1.21.4 (audit F1): statuses that must NEVER be (re-)dispatched by a
     * delivery path. "delivered" joined the terminal set because a
     * successfully executed signal's doc lives on for 24 h (SIGNAL_TTL_MS)
     * while the dedupe window is only 30 min (DEDUP_WINDOW_MS) — catch-up
     * re-read the doc every ~15 min and re-executed the alarm / lock /
     * capture roughly every 30-45 min for up to 24 h. "sent" (and the
     * worker's "pushed") stay dispatchable on purpose: those are the
     * missed-signal recovery cases catch-up exists for.
     */
    private fun isTerminalForDispatch(status: String?): Boolean =
        status == "stopped" || status == "failed" || status == "expired" ||
            status == "delivered"

    /** v1.19.14: wake a sleeping reattach delay — see DENIED_BACKOFF_MAX_MS.
     *  Safe to call any time, from any thread; one call shortens one wait. */
    fun poke() { poked = true }

    /** Idempotent — call from [SignalApp.onCreate]. v1.23.64: also starts
     *  the degraded-channel fast poll (see [runDegradedWatch]). */
    fun ensureStarted(app: SignalApp) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            scope.launch { runLoop(app) }
            scope.launch { runDegradedWatch(app) }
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
        var deniedDelay = REATTACH_DELAY_MS
        // v1.23.81 (the quota round): the FLAPPING backoff. A watch stream
        // that dies every few seconds (the BD-NAT class) used to re-attach
        // every 30 s and pay a fresh initial snapshot + an attach-sweep
        // catch-up EVERY cycle — one of the two burners that killed the
        // free plan's 50K daily reads (see [LISTEN_WINDOW_LIMIT]). On a
        // QUICK drop (the listener lived < [HEALTHY_LISTEN_MS]) the wait
        // now steps by x1.5 up to [REATTACH_BACKOFF_MAX_MS]; a healthy
        // attach resets it. Command latency on a degraded phone is the
        // 15 s bridge poll's job — the listener is the SECOND net, and a
        // slower second net is the honest price of fitting the free tier.
        var flapDelay = REATTACH_DELAY_MS
        var attachedAt = 0L
        while (true) {
            val dead = CompletableDeferred<Boolean>()
            var firstSnapshot = true
            var attached = false
            var denied = false
            val registration: ListenerRegistration = fs
                .collection(Constants.FS_COLLECTION_SIGNALS)
                .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, deviceId)
                // v1.23.81 (the quota round): the fallback listener's
                // window. It had NO limit — every re-attach's initial
                // snapshot re-read the day's WHOLE doc set (billed reads
                // the app then skipped as history). The live tail only
                // needs the NEWEST docs; anything older is the one-shot
                // catch-up's job. Same indexed shape as the catch-up
                // query (targetDeviceId EQUAL + orderBy createdAt) — no
                // new index.
                .orderBy(Constants.FS_FIELD_CREATED_AT, Query.Direction.DESCENDING)
                .limit(LISTEN_WINDOW_LIMIT)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        // v1.19.14: PERMISSION_DENIED (unlinked phone under
                        // the locked rules) escalates the next wait; any
                        // other drop (network hiccup, Firestore reconnect)
                        // keeps the standard 30 s. Completing `dead` after
                        // these writes makes them visible to the awaiting
                        // side (CompletableDeferred provides the
                        // happens-before edge).
                        denied = (error as? FirebaseFirestoreException)?.code ==
                            FirebaseFirestoreException.Code.PERMISSION_DENIED
                        Log.w(TAG, "Listener dropped: ${error.message} — reattaching soon")
                        dead.complete(true)
                        return@addSnapshotListener
                    }
                    if (snapshot == null) return@addSnapshotListener
                    if (firstSnapshot) {
                        // Existing docs are history — never replay them.
                        firstSnapshot = false
                        attached = true
                        attachedAt = System.currentTimeMillis()
                        Log.i(TAG, "Signals fallback listener attached")
                        // v1.22.16: the fresh attach's own sweep. A signal
                        // written while this listener was DETACHED (network
                        // drop, denied-rules backoff, watch-stream reset) is
                        // INVISIBLE to it — the initial snapshot is skipped
                        // as history above, so the old behavior waited for
                        // the next heartbeat (~15 min) to recover it. The
                        // catch-up query reads the SAME queue through the
                        // request path (no watch stream involved) and is
                        // throttled/dedupe/terminal-protected.
                        // v1.23.58: the sweep now FORCES past the 4-min
                        // throttle (bounded by FORCED_CATCHUP_MIN_GAP_MS) —
                        // a reattach after a drop MUST re-read the queue;
                        // before this, a catch-up that ran < 4 min ago (the
                        // previous command's FCM wake) starved the sweep and
                        // a signal written into the detach window stayed
                        // lost until the next heartbeat.
                        scope.launch {
                            runCatching { catchUp(app, force = true) }
                                .onFailure { Log.w(TAG, "attach sweep failed: ${it.message}") }
                        }
                        return@addSnapshotListener
                    }
                    dispatchNew(app, snapshot)
                }
            // Suspend until Firestore kills the listener, then back off and
            // re-attach (fresh attach skips its initial snapshot again).
            dead.await()
            registration.remove()
            if (attached) deniedDelay = REATTACH_DELAY_MS // healthy — reset
            val livedMs = if (attached) System.currentTimeMillis() - attachedAt else 0L
            val waitMs = if (denied) {
                val w = deniedDelay
                deniedDelay = (deniedDelay * 2).coerceAtMost(DENIED_BACKOFF_MAX_MS)
                w
            } else if (attached && livedMs >= HEALTHY_LISTEN_MS) {
                // A healthy run — reset the flapping ladder.
                flapDelay = REATTACH_DELAY_MS
                REATTACH_DELAY_MS
            } else {
                // A quick drop (or a drop before the first snapshot):
                // step the flapping ladder (30 s -> 45 s -> 67 s -> ... -> cap).
                val w = flapDelay
                flapDelay = ((flapDelay * 3) / 2).coerceAtMost(REATTACH_BACKOFF_MAX_MS)
                w
            }
            // 1 s granularity so poke() (the phone just linked) can cut the
            // wait short at any point; the flag is consumed here so one
            // poke never shortens more than one wait.
            var waited = 0L
            while (waited < waitMs && !poked) {
                val step = minOf(1_000L, waitMs - waited)
                delay(step)
                waited += step
            }
            poked = false
        }
    }

    /**
     * v1.23.64 — THE DEGRADED-CHANNEL FAST POLL (the command half of the
     * "captures still arrive slower" fix). Runs for the whole process
     * lifetime next to [runLoop], but only POLLS while
     * [BridgeTelemetry.stalledRecently] says this phone's direct Firestore
     * channel is degraded (a stall within the last [DEGRADED_WINDOW_MS]).
     *
     * WHY: on the BD-NAT stall class the direct snapshot listener is dead
     * and FCM pushes can be ROM-throttled by minutes — a capture command
     * then sat until the next heartbeat (~15 min) or a lucky catch-up
     * window, which is exactly the "captures still arrive (slower)" line
     * the owner's connection card shows. Polling the Worker's plain-HTTPS
     * /api/sig-bridge/pending every [DEGRADED_POLL_CADENCE_MS] bounds the
     * command delay at ~15 s for as long as the channel stays degraded.
     *
     * v1.23.68 (the 2026-11-17 "83 s wait" field report) — THE ALWAYS-ON
     * SLOW POLL: the 15 s fast poll only arms AFTER a stall has been
     * DETECTED, and detection needs a failed bounded write (heartbeat ~15
     * min, or a capture ladder that already paid its budget). The hole:
     * FCM throttled + listener black-holed + NO stall stamp yet (fresh
     * process whose persisted stamp aged out, or a channel that died
     * between heartbeats) = a command still sits until the 15-min
     * heartbeat. Kid builds now poll at the idle cadence
     * [DEGRADED_POLL_IDLE_MS] (~45 s) REGARDLESS of stall telemetry, so
     * the worst-case command delay is ~45 s + dispatch even in that hole.
     * Owner (full) builds keep the v1.23.64 shape exactly — the pending
     * route is kid-only (a 403 there is pure waste), and the owner
     * receives results, not commands.
     *
     * HONESTY + SAFETY (the same rules every delivery path honors):
     *  - the poll is rate-gated by the Worker's own 60/5-min sig-bridge
     * pending bucket (v1.23.78: dedicated to polls — result writes
     * have their own 90/5-min bucket and can no longer be starved)
     *    bucket (idle ~6-7/5 min, degraded ~20/5 min, writes included)
     *    and self-arms on the kid ONLY from build flavor — an owner's
     *    healthy channel never pays a single poll;
     *  - dispatch rides [dispatchFromCatchUp], so the terminal-status,
     *    TTL, dedupe (SignalHandler's mutex store) and rt-session gates
     *    all apply — a poll can never double-fire a command;
     *  - a failed poll (network/auth) is logged and retried on the next
     *    cadence tick — the loop never crashes the process;
     *  - the loop is a no-op before registration (blank deviceId) and
     *    while the ROM freezes the process (nothing runs — the next FCM
     *    or heartbeat wake re-arms it from the fresh stall stamps).
     */

    /**
     * v1.23.77 (deep-audit A-1 — kid slowness): the ADAPTIVE idle backoff
     * for the kid flavor's always-on pending poll. v1.23.68 made kid builds
     * poll /api/sig-bridge/pending every [DEGRADED_POLL_IDLE_MS] (~45 s)
     * UNCONDITIONALLY — ~1,900 requests/day on a phone whose queue is empty
     * for hours at a time: pure radio / battery / Worker-bucket burn, and a
     * large slice of the v1.23.68+ kid slowness. After
     * [EMPTY_POLL_BACKOFF_AFTER] consecutive empty polls the idle delay now
     * climbs a ladder instead: 45 s -> 90 s -> 180 s
     * ([DEGRADED_POLL_IDLE_MAX_MS] cap). The ladder RESETS to the base 45 s
     * on any non-empty pending result and the moment
     * [com.signal.receiver.util.BridgeTelemetry.stalledRecently] turns
     * true (the degraded lane re-arms the 15 s fast poll by itself).
     *
     * LATENCY TRADEOFF (deliberate): for a phone whose FCM AND fallback
     * listener are BOTH silently dead while the phone is otherwise healthy
     * — the exact hole the v1.23.68 always-on poll exists to cover —
     * worst-case command detection by THIS poll becomes ~3 min (one 180 s
     * idle gap) instead of ~45 s. Every real path stays fast: the 15 s
     * degraded lane is untouched, any real pending result resets the
     * ladder, and a poll that DOES run still serves commands — the streak
     * only slows the EMPTY polling cadence.
     */
    private fun nextIdlePollDelayMs(): Long {
        if (emptyPollStreak < EMPTY_POLL_BACKOFF_AFTER) return DEGRADED_POLL_IDLE_MS
        val shift = (emptyPollStreak - EMPTY_POLL_BACKOFF_AFTER + 1).coerceAtMost(2)
        return (DEGRADED_POLL_IDLE_MS shl shift).coerceAtMost(DEGRADED_POLL_IDLE_MAX_MS)
    }

    private suspend fun runDegradedWatch(app: SignalApp) {
        // v1.23.81 (the quota round): the poller's watermark — the newest
        // doc createdAt a Served poll saw. Carried as the next poll's
        // `since` so a NEW Worker answers "nothing new" with a 1-doc probe
        // instead of the 50-doc page (the free plan's 50K daily reads were
        // dying on exactly those re-reads). 0 = full pull (process start,
        // or the periodic FULL_PULL_EVERY_MS safety net).
        var pendingSinceMs = 0L
        var lastFullPullAt = 0L
        while (true) {
            val degraded = com.signal.receiver.util.BridgeTelemetry
                .stalledRecently(DEGRADED_WINDOW_MS)
            // v1.23.77 (deep-audit A-1): a fresh stall stamp RESETS the
            // idle backoff ladder — the degraded lane below re-arms the
            // 15 s fast poll anyway, so the first idle poll after the
            // stall ages out must return to the full 45 s cadence.
            if (degraded) emptyPollStreak = 0
            val deviceId = currentDeviceId(app)
            if (deviceId.isBlank()) {
                delay(DEGRADED_POLL_IDLE_MS)
                continue
            }
            // v1.23.81: periodically drop the watermark and take one FULL
            // pull — the safety net for same-millisecond doc bursts the
            // probe's newest-vs-watermark comparison cannot see.
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastFullPullAt >= FULL_PULL_EVERY_MS) {
                lastFullPullAt = nowMs
                pendingSinceMs = 0L
            }
            if (degraded || com.signal.receiver.util.AppMode.KID) {
                var refusalBackoffMs = 0L
                runCatching {
                    val outcome = withTimeoutOrNull(12_000L) {
                        SignalBridgeClient.fetchPending(
                            app, deviceId, force = true, since = pendingSinceMs,
                        )
                    }
                    when (outcome) {
                        is SignalBridgeClient.PendingPollResult.Served -> {
                            pendingSinceMs = outcome.newestAtMs
                            if (outcome.signals.isNotEmpty()) {
                                // v1.23.77 (deep-audit A-1): real work just
                                // arrived — reset the idle backoff ladder so
                                // follow-up polls (the owner often sends
                                // bursts) stay at 45 s.
                                emptyPollStreak = 0
                                Log.i(
                                    TAG,
                                    "pending poll served ${outcome.signals.size} " +
                                        "command(s) for $deviceId " +
                                        (if (degraded) "(degraded fast poll)" else "(always-on slow poll)")
                                )
                                for (p in outcome.signals) {
                                    dispatchFromCatchUp(
                                        app, p.signalId,
                                        mapOf(
                                            Constants.FS_FIELD_TYPE to p.type,
                                            "title" to p.title,
                                            "message" to p.message,
                                            "senderName" to p.senderName,
                                            Constants.FS_FIELD_CREATED_AT to p.createdAtMs,
                                        ),
                                        p.status,
                                    )
                                }
                            } else {
                                // v1.23.77: an EMPTY poll steps the idle
                                // backoff ladder (healthy lane only).
                                emptyPollStreak++
                            }
                        }
                        is SignalBridgeClient.PendingPollResult.Refused -> {
                            // v1.23.81 (the quota round): the Worker
                            // ANSWERED and said no. quota_exhausted means
                            // the database refuses every read until the
                            // Pacific-midnight reset — back off HARD (the
                            // old code folded this into null and kept the
                            // 15 s cadence, hundreds of doomed calls an
                            // hour). Other refusals (rate windows) back
                            // off one minute.
                            refusalBackoffMs = if (
                                outcome.error.contains("quota_exhausted")
                            ) QUOTA_POLL_BACKOFF_MS else REFUSED_POLL_BACKOFF_MS
                            Log.w(
                                TAG,
                                "pending poll REFUSED (${outcome.error}) — backing off " +
                                    "${refusalBackoffMs / 1000}s"
                            )
                        }
                        else -> {
                            // LinkFailed / the 12 s timeout — a quiet or
                            // slow network; v1.23.77 counts it as an empty
                            // beat on the idle ladder only.
                            emptyPollStreak++
                        }
                    }
                }.onFailure {
                    Log.w(TAG, "pending poll failed: ${it.message}")
                }
                if (refusalBackoffMs > 0L) {
                    delay(refusalBackoffMs)
                    continue
                }
            }
            // v1.23.77 (deep-audit A-1): the degraded lane keeps its EXACT
            // 15 s cadence; the healthy/idle lane uses the adaptive backoff.
            delay(if (degraded) DEGRADED_POLL_CADENCE_MS else nextIdlePollDelayMs())
        }
    }

    /** Tail new signal documents straight into the normal dispatch path. */
    private fun dispatchNew(app: SignalApp, snapshot: QuerySnapshot) {
        for (change in snapshot.documentChanges) {
            if (change.type != DocumentChange.Type.ADDED) continue
            val doc = change.document
            // v1.21.4 (audit F1): a watch-stream reset re-delivers existing
            // docs as ADDED — filter terminal docs (a delivered/failed/
            // stopped signal must never re-fire) and anything this listener
            // instance already dispatched (seenIds), so a reset is a no-op.
            val status = (doc.data[Constants.FS_FIELD_STATUS] as? String)?.lowercase()
            if (isTerminalForDispatch(status)) continue
            // (K2: no non-local `continue` inside the synchronized lambda —
            // compute the verdict inside, act on it outside.)
            val alreadySeen = synchronized(seenIds) {
                val added = seenIds.add(doc.id)
                if (added) {
                    while (seenIds.size > SEEN_MAX_N) seenIds.remove(seenIds.first())
                }
                !added
            }
            if (alreadySeen) continue
            val signal = parse(doc.id, doc.data) ?: continue
            if (isExpiredSkewSafe(signal)) {
                Log.i(TAG, "Fallback signal ${signal.signalId} expired — ignored")
                continue
            }
            // v1.21.5 (audit N1): same account_link guard catchUp has since
            // v1.21.4 — a watch-stream reset re-delivering a leftover link doc
            // (apply succeeded, its delete still queued offline) must not
            // re-apply credentials over a HEALTHY linked session. Real
            // re-links still process: those phones are NOT linked.
            if (signal.type == SignalType.account_link && isLinkedSession()) {
                Log.i(TAG, "Fallback skipping stale account_link ${signal.signalId} — already linked")
                continue
            }
            Log.i(TAG, "Fallback delivery of ${signal.type} signal ${signal.signalId}")
            // v1.23.58: the FCM path refreshes presence on every delivery —
            // the LISTENER path never did, so a command delivered this way
            // left the kid's lastSeen stale and the owner's CHECK banner
            // said "deeply asleep" about a phone that was actively working
            // seconds ago. Fire-and-forget: never delays the dispatch. The
            // tick's own Firestore traffic also pokes the channel alive.
            scope.launch {
                runCatching { app.presenceTick() }
                    .onFailure { Log.w(TAG, "post-fallback presence tick failed: ${it.message}") }
            }
            scope.launch {
                runCatching { SignalHandler.handle(app, signal) }
                    .onFailure {
                        Log.e(TAG, "Fallback dispatch failed for ${signal.signalId}: ${it.message}")
                    }
            }
        }
    }

    /**
     * v1.23.58 — the POST-SIGNAL SWEEP. Call after ANY signal has been
     * dispatched (SignalHandler does it, covering all three delivery
     * paths). One delayed forced catch-up: a follow-up command written
     * while the previous one was being processed — or while the watch
     * stream bounced during its heavy capture/upload burst — is exactly
     * the signal the listener's blind windows can lose, and before this
     * it waited for the next 15-min heartbeat (the "screenshot ashar
     * shathe shathe abar pathale ar ashe na" bug). Coalesced (one pending
     * job max) and rate-bounded by the forced slot in [catchUp]. Safe to
     * call from any thread; duplicates never reach it (handle()'s step-1
     * dedupe returns first), so it cannot self-loop.
     */
    fun schedulePostSignalSweep(app: SignalApp) {
        if (postSweepJob?.isActive == true) return
        synchronized(this) {
            if (postSweepJob?.isActive == true) return
            postSweepJob = scope.launch {
                delay(Presence.POST_SIGNAL_SWEEP_DELAY_MS)
                runCatching { catchUp(app, force = true) }
                    .onFailure { Log.w(TAG, "post-signal sweep failed: ${it.message}") }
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
     *  - v1.21.4 (audit F1): signals already in a terminal state for
     *    dispatch — stopped / failed / expired / DELIVERED — are skipped
     *    outright. "delivered" is the load-bearing part: a successful
     *    execution leaves the doc alive for 24 h (SIGNAL_TTL_MS) while the
     *    dedupe store only remembers 30 min (DEDUP_WINDOW_MS), so before
     *    this fix every delivered one-shot command (alarm / lock_now /
     *    message / snapshot …) re-fired roughly every 30-45 min for up to
     *    24 h. "sent" / "pushed" stay dispatchable — those are the missed
     *    signals this catch-up exists to recover.
     *  - account_link docs that outlived their apply (the kid deletes the
     *    doc on success; the delete can fail offline) are skipped while
     *    this phone already holds a healthy linked session — a stale link
     *    doc must not re-apply credentials over a working session.
     *  - Signals past the 24 h TTL are skipped, same as the FCM path.
     *  - Double delivery with FCM or the live listener is impossible:
     *    everything funnels through SignalHandler's mutex-protected dedupe.
     *  - The query is the same indexed shape the History screen has used
     *    since v1.4.0 (targetDeviceId + createdAt DESC) — no new index.
     */
    suspend fun catchUp(app: SignalApp, force: Boolean = false) {
        val now = System.currentTimeMillis()
        // v1.21.5 (audit N5): the blank-deviceId check runs BEFORE the
        // throttle slot is consumed — the pre-registration minutes of a
        // fresh install used to burn the 4-min slot on every wake.
        val deviceId = currentDeviceId(app)
        if (deviceId.isBlank()) return
        // Throttle: alarm + FCM + resume can all fire within seconds.
        // v1.23.58: the gate decision lives in the top-level pure function
        // [catchUpGateDecision] (JVM-tested): a FORCED run (attach sweep /
        // post-signal sweep / the wake-nudge handler) is allowed through
        // the much shorter FORCED_CATCHUP_MIN_GAP_MS since the last FORCED
        // run — the 4-min window used to swallow exactly the recovery this
        // function exists for. A successful run of either kind consumes
        // the 4-min slot; the forced slot is only ever set by a forced run.
        synchronized(this) {
            if (!catchUpGateDecision(now, lastCatchUpAt, lastForcedCatchUpAt, force)) return
            lastCatchUpAt = now
            if (force) lastForcedCatchUpAt = now
        }
        // v1.22.14 (audit B2): PAGINATED catch-up. The old single 15-doc
        // window was SMALLER than one failed realtime session's wake-retry
        // storm (~8 non-terminal docs per attempt) — two owner retries
        // pushed every OLDER undelivered signal out of the window and a
        // deeply frozen phone could never recover them (permanently lost
        // commands). Pages of CATCHUP_QUERY_LIMIT (now 50), up to three
        // (150 docs — the 24 h TTL bounds the real worst case), newest
        // first; a partial page means this device's queue is exhausted.
        val allDocs = mutableListOf<DocumentSnapshot>()
        var lastDoc: DocumentSnapshot? = null
        for (pageNum in 0 until 3) {
            val snap = runCatching {
                var q = FirebaseFirestore.getInstance()
                    .collection(Constants.FS_COLLECTION_SIGNALS)
                    .whereEqualTo(Constants.FS_FIELD_TARGET_DEVICE_ID, deviceId)
                    .orderBy(Constants.FS_FIELD_CREATED_AT, Query.Direction.DESCENDING)
                    .limit(Presence.CATCHUP_QUERY_LIMIT)
                lastDoc?.let { q = q.startAfter(it) }
                // v1.23.57 (full audit F-1): the presence-path bound — this
                // runs on every wake; a silently-stalled channel used to
                // park the whole catch-up coroutine forever, freezing the
                // missed-command safety net until process death. Null on
                // timeout flows into the existing throttle-reset path.
                withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) { q.get().await() }
            }.getOrNull()
            if (snap == null) {
                // v1.21.4 (audit B5): the throttle slot is only consumed by
                // a SUCCESSFUL query — an offline moment must not burn the
                // next 4 minutes of missed-signal recovery. (A LATER page
                // failing keeps everything already collected.) v1.23.58:
                // the forced slot gets the same mercy.
                if (pageNum == 0) {
                    // v1.23.59 (RT-D): THE OUT-OF-BAND PENDING POLL. A
                    // page-0 timeout is the signature of the BD-NAT stall
                    // (or an FCM-held ROM whose Firestore channel never
                    // woke) — the exact class the Worker's
                    // /api/sig-bridge/pending exists for: the same
                    // did-bound query, plain HTTPS, one fresh request, no
                    // gRPC stream. Success (even an EMPTY list) counts as
                    // a successful run — the throttle slot stays consumed.
                    // Failure falls through to the old reset-and-return.
                    // v1.23.81: the poll returns the unblurred
                    // [SignalBridgeClient.PendingPollResult] — only a
                    // SERVED poll (empty or not) counts as the successful
                    // run; a REFUSAL (the Worker said no — quota dead,
                    // rate window) is a failure exactly like a link death,
                    // so the throttle slots reset and the next wake
                    // retries. The catch-up always takes the FULL pull
                    // (since=0): it exists to recover MISSED commands, and
                    // it runs on wakes, not on a cadence.
                    val viaBridge = runCatching {
                        withTimeoutOrNull(12_000L) {
                            SignalBridgeClient.fetchPending(app, deviceId, force = true)
                        }
                    }.getOrNull()
                    val served = viaBridge as? SignalBridgeClient.PendingPollResult.Served
                    if (served != null) {
                        if (served.signals.isNotEmpty()) {
                            Log.i(
                                TAG,
                                "Catch-up page-0 timed out — bridge poll served " +
                                    "${served.signals.size} command(s) for $deviceId"
                            )
                        }
                        for (p in served.signals) {
                            dispatchFromCatchUp(
                                app, p.signalId,
                                mapOf(
                                    Constants.FS_FIELD_TYPE to p.type,
                                    "title" to p.title,
                                    "message" to p.message,
                                    "senderName" to p.senderName,
                                    Constants.FS_FIELD_CREATED_AT to p.createdAtMs,
                                ),
                                p.status,
                            )
                        }
                        return
                    }
                    synchronized(this) {
                        lastCatchUpAt = 0L
                        lastForcedCatchUpAt = 0L
                    }
                    return
                }
                break
            }
            allDocs.addAll(snap.documents)
            if (snap.documents.size < Presence.CATCHUP_QUERY_LIMIT) break
            lastDoc = snap.documents.last()
        }
        for (doc in allDocs) {
            // getData() is @Nullable (the doc can vanish between the query
            // snapshot and the read — e.g. the report-wipe cleanup), so
            // extract it once, null-safe.
            val data = doc.data ?: continue
            val status = (data[Constants.FS_FIELD_STATUS] as? String)?.lowercase()
            dispatchFromCatchUp(app, doc.id, data, status)
        }
    }

    /**
     * v1.23.59 (RT-D): the shared catch-up dispatch funnel — the exact
     * gate sequence the Firestore page loop ran inline since v1.10.1
     * (parse -> TTL -> terminal status -> stale account_link -> dead rt_
     * session -> bounded dispatch), now also fed by the HTTPS
     * sig-bridge/pending fallback. [data] uses the SAME field shapes
     * [parse] consumes (createdAt may be a Number — the bridge path
     * supplies epoch millis); [status] is the doc's raw status or null.
     */
    private suspend fun dispatchFromCatchUp(
        app: SignalApp,
        signalId: String,
        data: Map<String, Any?>,
        status: String?,
    ) {
        val signal = parse(signalId, data) ?: return
        if (isExpiredSkewSafe(signal)) return
        // v1.21.4 (audit F1): delivered counts as terminal — see
        // [isTerminalForDispatch].
        if (isTerminalForDispatch(status)) return
        // v1.21.4 (audit F1): a leftover account_link doc (the kid
        // deletes it after a successful apply — the delete can fail
        // offline) must not re-apply credentials over a HEALTHY linked
        // session. Real re-links (password change → dead session →
        // anonymous fallback) still process: those phones are NOT
        // linked, and the real-time FCM/listener paths deliver fresh
        // links regardless of this catch-up skip.
        if (signal.type == SignalType.account_link && isLinkedSession()) {
            Log.i(TAG, "Catch-up skipping stale account_link ${signal.signalId} — already linked")
            return
        }
        // v1.10.7: realtime wake signals are only useful while the owner
        // is still waiting. v1.19.3: the skip is CLOCK-FREE. The owner's
        // client writes a terminal status to the rt_sessions doc when it
        // gives up; a missing doc (deleted at session end) or a terminal
        // one means the session is over — skip. (Catch-up is minutes late
        // by definition, so rt sessions are almost always dead by the
        // time we look.)
                if (signal.type.name.startsWith("rt_")) {
            val sid = signal.message.trim()
            // v1.21.10 (audit F): tri-state doc read. Found+terminal ->
            // skip; Missing (session ran + was deleted at its end) ->
            // skip; Unknown (offline read) -> historically skip too.
            // v1.23.70 (audit #6): Unknown no longer drops a YOUNG wake.
            // The always-on slow poll (v1.23.68) serves commands exactly
            // when the Firestore channel is stalled — the same condition
            // that makes this read (and, now, its bridge fallback in
            // readSessionDocStatus) answer Unknown — so the poll-served
            // rt_start / rt_check wakes were ALL dropped on the very path
            // built for them. A wake younger than the owner's whole
            // patience window (RT_CHECK_TIMEOUT 45 s + one poll gap
            // 60 s) now dispatches OPTIMISTICALLY: worst case (the owner
            // already gave up and the session doc is gone) the kid-side
            // engine's own watchdogs reap it in ~40-60 s — the exact
            // trade the pre-v1.21.10 FCM path made deliberately. An
            // Unknown older than that window stays a skip (catch-up is
            // minutes late by definition there).
            val youngOptimisticMs =
                com.signal.receiver.util.Realtime.RT_CHECK_TIMEOUT_MS + 60_000L
            val sess = runCatching {
                com.signal.receiver.realtime.RealtimeSignaling.readSessionDocStatus(sid)
            }.getOrNull()
            when (sess) {
                // v1.23.70: the read itself THREW (runCatching -> null) — the
                // old `else -> return` shape; a hard read failure is not the
                // poll-stall Unknown case, so it stays a conservative skip
                // when the signal is past the optimistic window (and the
                // young case falls through to the optimistic dispatch
                // below, same as Unknown).
                null -> {
                    val age = com.signal.receiver.util.SignalClock.nowMs() - signal.createdAt
                    if (age > youngOptimisticMs) return
                    Log.i(
                        TAG,
                        "rt_ signal ${signal.signalId}: session read THREW and " +
                            "${age / 1000}s old — young, dispatching optimistically (v1.23.70)",
                    )
                }
                is com.signal.receiver.realtime.RealtimeSignaling.SessionDocStatus.Found ->
                    if (sess.status == "failed" || sess.status == "stop") return
                is com.signal.receiver.realtime.RealtimeSignaling.SessionDocStatus.Missing -> return
                is com.signal.receiver.realtime.RealtimeSignaling.SessionDocStatus.Unknown -> {
                    val age =
                        com.signal.receiver.util.SignalClock.nowMs() - signal.createdAt
                    if (age > youngOptimisticMs) {
                        Log.i(
                            TAG,
                            "rt_ signal ${signal.signalId}: session unreadable (Unknown) " +
                                "and ${age / 1000}s old — past the optimistic window, skipping",
                        )
                        return
                    }
                    Log.i(
                        TAG,
                        "rt_ signal ${signal.signalId}: session unreadable (Unknown) but " +
                            "only ${age / 1000}s old — dispatching optimistically (v1.23.70)",
                    )
                }
            }
        }
Log.i(TAG, "Catch-up dispatch of ${signal.type} signal ${signal.signalId}")
        scope.launch {
            // v1.23.48 (audit F-18): bounded concurrency — see
            // [catchUpDispatchGate]. The permit is held for the whole
            // dispatch (handle is suspend), so at most 8 recovery
            // dispatches run at once; the rest queue in FIFO order.
            catchUpDispatchGate.withPermit {
                runCatching { SignalHandler.handle(app, signal) }
                    .onFailure {
                        Log.e(TAG, "Catch-up dispatch failed for ${signal.signalId}: ${it.message}")
                    }
            }
        }
    }

    /** True when this phone currently holds a non-anonymous (account or
     *  paired) session — cheap local check, used by the account_link skip. */
    private fun isLinkedSession(): Boolean = runCatching {
        FirebaseAuth.getInstance().currentUser?.isAnonymous == false
    }.getOrDefault(false)

    /**
     * v1.23.45 (audit R-6): CLOCK-SKEW-SAFE 24 h TTL verdict for
     * doc-delivered signals. The old signal.isExpired() compared the
     * owner-written createdAt against THIS phone's wall clock — a kid clock
     * >24 h ahead discarded every doc-delivered signal as "expired" too
     * (the same class the FCM path's sentTime check now covers).
     * [SignalClock.nowMs] extrapolates the newest FCM server-time sample
     * with the monotonic clock; before any sample exists it IS the plain
     * local clock, so healthy phones behave exactly as before. Used at
     * both doc delivery sites: the live fallback listener and the
     * catch-up sweep.
     */
    private fun isExpiredSkewSafe(signal: Signal): Boolean =
        com.signal.receiver.util.SignalClock.nowMs() - signal.createdAt >
            Constants.SIGNAL_TTL_MS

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
