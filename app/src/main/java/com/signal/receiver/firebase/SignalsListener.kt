package com.signal.receiver.firebase

import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.signal.receiver.SignalApp
import com.signal.receiver.handler.SignalHandler
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.Constants
import com.signal.receiver.util.CrashGuard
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

/** v1.25.02: the rt_ catch-up verdict (JVM-tested — see
 *  SignalsListenerRtDecisionTest). Extracted from dispatchFromCatchUp so
 *  the skip semantics are pin-able without Firebase on the classpath. */
internal enum class RtCatchUpDecision { DISPATCH, SKIP_AND_MARK, SKIP_SILENT }

/**
 * v1.25.02 (the "phone jege nai" round): the rt_ wake's catch-up verdict.
 *
 *  - Found + terminal ("failed"/"stop")  -> SKIP_AND_MARK (the session is
 *    OVER — a fact; the wake was processed and correctly declined, so
 *    delivered is the honest terminal, exactly the SignalHandler branch's
 *    v1.22.3 doctrine)
 *  - Missing (session ran + doc deleted at its end) -> SKIP_AND_MARK
 *    (same fact-based terminal; the old silent skip left the row
 *    'pushed' forever in the D1 inbox, re-served by every poll)
 *  - Unknown / read-throw + AGE within the owner's patience window
 *    (youngOptimisticMs) -> DISPATCH optimistically (v1.23.70: the
 *    bridge-served reconcile serves commands exactly when this read
 *    answers Unknown; a young wake gets its chance)
 *  - Unknown / read-throw + too old -> SKIP_SILENT (never proven dead —
 *    a terminal would be a guess; the row ages out via the TTL sweep)
 *  - Found + non-terminal -> DISPATCH (the owner is still waiting)
 */
internal fun rtCatchUpDecision(
    found: Boolean?,
    sessionStatus: String?,
    ageMs: Long,
    youngOptimisticMs: Long,
): RtCatchUpDecision = when {
    found == true && (sessionStatus == "failed" || sessionStatus == "stop") ->
        RtCatchUpDecision.SKIP_AND_MARK
    found == false -> RtCatchUpDecision.SKIP_AND_MARK
    found == true -> RtCatchUpDecision.DISPATCH
    // found == null: Unknown or the read threw — age decides.
    ageMs <= youngOptimisticMs -> RtCatchUpDecision.DISPATCH
    else -> RtCatchUpDecision.SKIP_SILENT
}

/**
 * v1.23.82 — THE PUSH-WAKE ROUND ("emi signal pathale app jagbe; app shob
 * shomoy jege thakbe na").
 *
 * WHAT THIS OBJECT USED TO BE (v1.7.3 → v1.23.81): TWO always-on loops —
 * (a) a direct Firestore snapshot LISTENER re-attached for the whole
 * process lifetime, and (b) a pending POLL coroutine (the kid flavor's
 * always-on 45 s ladder, the degraded-channel 15 s fast poll). Together
 * they kept the process permanently warm with an open gRPC stream and
 * burned the free plan's 50K daily Firestore reads BY THEMSELVES (the
 * 2026-11-20 quota death, proven live: 5,760 polls/day x up to 50 reads,
 * plus every re-attach's fresh snapshot + catch-up sweep).
 *
 * WHAT IT IS NOW: NEITHER loop exists. The delivery architecture is
 * exactly what the owner asked for:
 *
 *   1. FCM PUSH is THE wake path — the Worker sends a HIGH-priority data
 *      message carrying the FULL command payload the moment a signal is
 *      written (/api/signal/put or /api/send). Google Play Services holds
 *      that connection (not our process): the app sleeps until the
 *      message arrives, then FcmService dispatches instantly. This lane
 *      survived even the quota-death day — it was the ONLY lane that
 *      worked.
 *   2. [catchUp] is the sparse safety net — bridge-FIRST (the Worker's
 *      D1 inbox, quota-free) on every wake path: the ~15-min heartbeat
 *      alarm/worker, connectivity regain, app resume, post-signal sweeps
 *      and the account-link poke. A missed FCM lands within one heartbeat
 *      (~15 min worst case) instead of never — at ~96 cheap D1 probes/day
 *      instead of 5,760 Firestore pages.
 *   3. The direct Firestore paged query remains as the FALLBACK when the
 *      bridge is refused/unreachable (the no-D1 deployment, an Worker
 *      outage) — the exact v1.23.81 query, unchanged.
 *
 * SAFETY (all the old gates are kept — they live in [dispatchFromCatchUp]):
 * terminal statuses never re-dispatch, expired signals drop, stale
 * account_link docs skip over a healthy session, dead rt_ sessions skip,
 * and everything funnels through SignalHandler's mutex-protected dedupe —
 * FCM + reconcile double delivery still triggers exactly ONE dispatch.
 */
object SignalsListener {
    private const val TAG = "SignalsListener"

    /** v1.23.57 (full audit F-1): the catch-up query's hard deadline —
     *  mirrors FirestoreRepository.SIGNAL_RPC_BOUND_MS (private there). */
    private const val SIGNAL_RPC_BOUND_MS = 8_000L

    /**
     * v1.23.81 (the quota round) → v1.23.82 (kept): a forced FULL pull at
     * least this often is the safety net for what the `since` watermark
     * cannot express: two docs created in the same millisecond (the
     * probe's newest == the watermark hides the second), or a doc that
     * landed while the app was mid-poll. 10 min; the reconcile is
     * wake-driven (~15-min heartbeats + FCM + sweeps), so in practice
     * every other run is a full pull and every D1 pull is cheap — the
     * gate only matters on the Firestore FALLBACK, where it keeps the
     * no-D1 deployment exactly as frugal as v1.23.81.
     */
    private const val FULL_PULL_EVERY_MS = 10 * 60_000L

    @Volatile private var started = false
    @Volatile private var lastCatchUpAt = 0L

    /**
     * v1.23.58: stamp of the last FORCED catch-up run (post-signal sweeps
     * + the wake-nudge handler + pokes). Independent from [lastCatchUpAt]
     * on purpose — see [catchUpGateDecision].
     */
    @Volatile private var lastForcedCatchUpAt = 0L

    /** v1.23.58: the pending delayed post-signal sweep job, if any —
     * see [schedulePostSignalSweep]. */
    @Volatile private var postSweepJob: Job? = null

    /**
     * v1.23.82 (the push-wake round): the app reference for [poke]'s
     * forced reconcile (AccountLinker calls poke() with no arguments).
     */
    @Volatile private var appRef: SignalApp? = null

    /**
     * v1.23.82: the pending poll's watermark — the newest doc createdAt a
     * Served poll saw, carried as the next poll's `since` so the Worker's
     * D1 probe (or, on the fallback, the Firestore since-gate) answers
     * "nothing new" with a 1-doc probe instead of a 50-doc page. 0 = full
     * pull (process start, or the periodic FULL_PULL_EVERY_MS safety net).
     */
    @Volatile private var pendingSinceMs = 0L

    /** v1.23.82: when the last full pull ran (see [FULL_PULL_EVERY_MS]). */
    @Volatile private var lastFullPullAt = 0L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashGuard.handler)

    /**
     * v1.23.48 (audit F-18): the catch-up dispatch gate. A deeply backed-up
     * queue (a phone frozen for hours coming back online) can carry dozens
     * of non-terminal docs, and an unbounded launch-per-doc threw 150
     * CONCURRENT SignalHandler.handle coroutines at once. Eight concurrent
     * dispatches bound the burst while keeping every doc dispatched (the
     * semaphore is FIFO — nothing is dropped, and the catch-up is a
     * recovery path, not a latency-critical one).
     */
    private val catchUpDispatchGate = Semaphore(8)

    /**
     * v1.21.4 (audit F1): statuses that must NEVER be (re-)dispatched by a
     * delivery path. "delivered" joined the terminal set because a
     * successfully executed signal's doc lives on for 24 h (SIGNAL_TTL_MS)
     * while the dedupe window is only 30 min (DEDUP_WINDOW_MS). "sent"
     * (and the worker's "pushed") stay dispatchable on purpose: those are
     * the missed-signal recovery cases catch-up exists for.
     */
    private fun isTerminalForDispatch(status: String?): Boolean =
        status == "stopped" || status == "failed" || status == "expired" ||
            status == "delivered"

    /**
     * v1.23.82: wake any in-flight wait and run ONE forced reconcile.
     * AccountLinker calls this the moment the phone links (the queries are
     * allowed from that moment) — the old flag consumed by the deleted
     * listener loop, now a direct forced catch-up.
     */
    fun poke() {
        val app = appRef ?: return
        scope.launch {
            runCatching { catchUp(app, force = true) }
                .onFailure { Log.w(TAG, "poke reconcile failed: ${it.message}") }
        }
    }

    /**
     * Idempotent — call from [SignalApp.onCreate]. v1.23.82 (the
     * push-wake round): starts NO loops anymore (the always-on listener
     * and the always-on poll are gone — see the object header). It stores
     * the app reference for [poke] and runs ONE initial reconcile (after
     * registration has had a moment to produce a deviceId) so a cold
     * process start still picks up anything that landed while the phone
     * was dead. The recurring reconcile rides the existing wake paths
     * (heartbeat alarm ~15 min, WorkManager, connectivity sweep, FCM
     * delivery, activity resume) through SignalApp.presenceTick.
     */
    fun ensureStarted(app: SignalApp) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            appRef = app
            scope.launch {
                // Registration (startupChain step 3) creates the deviceId;
                // wait politely for it, bounded — a fresh install offline
                // simply reconciles on its first heartbeat instead.
                var waited = 0L
                while (currentDeviceId(app).isBlank() && waited < 60_000L) {
                    delay(5_000L)
                    waited += 5_000L
                }
                runCatching { catchUp(app, force = true) }
                    .onFailure { Log.w(TAG, "initial reconcile failed: ${it.message}") }
            }
        }
    }

    /**
     * v1.23.58 — the POST-SIGNAL SWEEP. Call after ANY signal has been
     * dispatched (SignalHandler does it, covering every delivery path).
     * One delayed forced catch-up: a follow-up command written while the
     * previous one was being processed is exactly the signal a sparse
     * reconcile could otherwise leave until the next heartbeat (the
     * "screenshot ashar shathe shathe abar pathale ar ashe na" bug).
     * Coalesced (one pending job max) and rate-bounded by the forced slot
     * in [catchUp]. Safe to call from any thread; duplicates never reach
     * it (handle()'s step-1 dedupe returns first), so it cannot self-loop.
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
     * v1.10.1 → v1.23.82 — THE SPARSE RECONCILE (was: the paginated
     * Firestore catch-up). Runs from SignalApp.presenceTick() on EVERY
     * wake path (exact heartbeat alarm every ~15 min, WorkManager backup,
     * FCM delivery, connectivity regain, activity resume) plus the forced
     * callers (post-signal sweep, poke, initial start).
     *
     * v1.23.82 ORDER (the push-wake round):
     *  1. KID FLAVOR, BRIDGE FIRST: one /api/sig-bridge/pending poll
     *     (the Worker's D1 inbox — quota-free; the `since` watermark makes
     *     an idle answer a 1-doc probe). A Served answer — even an EMPTY
     *     one — finishes the reconcile with ZERO Firestore reads: the
     *     healthy steady state is 1 D1 probe per wake, ~96/day.
     *  2. FALLBACK: the exact v1.23.81 paginated Firestore query (3 pages
     *     x CATCHUP_QUERY_LIMIT, 8 s bound per page) — served when the
     *     bridge is refused/unreachable (no-D1 Worker, outage, owner
     *     flavor where the pending lane is kid-only).
     *
     * SAFETY (why this can never re-fire an already-run signal): the
     * terminal-status gate, the TTL gate, the stale account_link skip and
     * the rt_ session gate all live in [dispatchFromCatchUp]; double
     * delivery with FCM is impossible (SignalHandler's mutex dedupe).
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
        // [catchUpGateDecision] (JVM-tested): a FORCED run is allowed
        // through the much shorter FORCED_CATCHUP_MIN_GAP_MS since the
        // last FORCED run. A successful run of either kind consumes the
        // 4-min slot; the forced slot is only ever set by a forced run.
        synchronized(this) {
            if (!catchUpGateDecision(now, lastCatchUpAt, lastForcedCatchUpAt, force)) return
            lastCatchUpAt = now
            if (force) lastForcedCatchUpAt = now
        }
        // v1.23.82: THE BRIDGE-FIRST HALF (kid flavor only — the pending
        // lane is kid-session-scoped; the owner flavor receives results,
        // not commands, and keeps the direct query below).
        if (com.signal.receiver.util.AppMode.KID) {
            var since = pendingSinceMs
            if (force || now - lastFullPullAt >= FULL_PULL_EVERY_MS) {
                since = 0L
                lastFullPullAt = now
            }
            val viaBridge = runCatching {
                withTimeoutOrNull(12_000L) {
                    SignalBridgeClient.fetchPending(app, deviceId, force = true, since = since)
                }
            }.getOrNull()
            val served = viaBridge as? SignalBridgeClient.PendingPollResult.Served
            if (served != null) {
                pendingSinceMs = served.newestAtMs
                if (served.signals.isNotEmpty()) {
                    // Round 2 fix (fbcore#9): no deviceId in the log line —
                    // it is a stable androidId-derived device identifier the
                    // v1.19.11 rule keeps out of logcat; the count is the
                    // diagnostic that matters here.
                    Log.i(
                        TAG,
                        "reconcile: bridge served ${served.signals.size} command(s)",
                    )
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
                }
                // A Served poll (empty or not) IS the successful run —
                // zero Firestore reads on the healthy path.
                return
            }
            // Refused / LinkFailed / timeout -> the Firestore fallback
            // below (the old throttle-reset rules apply there).
        }
        // v1.22.14 (audit B2): PAGINATED catch-up. The old single 15-doc
        // window was SMALLER than one failed realtime session's wake-retry
        // storm (~8 non-terminal docs per attempt) — two owner retries
        // pushed every OLDER undelivered signal out of the window and a
        // deeply frozen phone could never recover them (permanently lost
        // commands). Pages of CATCHUP_QUERY_LIMIT, up to three (the 24 h
        // TTL bounds the real worst case), newest first; a partial page
        // means this device's queue is exhausted.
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
                // failing keeps everything already collected.)
                if (pageNum == 0) {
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
        // v1.23.82: warm the bridge watermark with the newest createdAt the
        // direct query saw, so the NEXT bridge poll's since-gate starts
        // from a real high-water mark.
        for (doc in allDocs) {
            val ts = doc.getTimestamp(Constants.FS_FIELD_CREATED_AT)
            val ms = ts?.toDate()?.time ?: 0L
            if (ms > pendingSinceMs) pendingSinceMs = ms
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
     * sig-bridge/pending reconcile. [data] uses the SAME field shapes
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
        // linked, and the real-time FCM path delivers fresh links
        // regardless of this catch-up skip.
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
            // The bridge-served reconcile serves commands exactly when
            // the Firestore channel is stalled — the same condition that
            // makes this read answer Unknown — so the bridge-served
            // rt_start / rt_check wakes were ALL dropped on the very path
            // built for them. A wake younger than the owner's whole
            // patience window (RT_CHECK_TIMEOUT 45 s + one poll gap
            // 60 s) now dispatches OPTIMISTICALLY: worst case (the owner
            // already gave up and the session doc is gone) the kid-side
            // engine's own watchdogs reap it in ~40-60 s. An Unknown
            // older than that window stays a skip.
            val youngOptimisticMs =
                com.signal.receiver.util.Realtime.RT_CHECK_TIMEOUT_MS + 60_000L
            val sess = runCatching {
                com.signal.receiver.realtime.RealtimeSignaling.readSessionDocStatus(
                    // v1.25.02: SHORT budget — the catch-up often runs
                    // inside an FCM unfreeze window on the freeze-class
                    // ROM; the bridge fallback inside covers a stalled
                    // direct channel (see the SignalHandler twin).
                    sid, budgetMs = 3_000L,
                )
            }.getOrNull()
            // v1.25.02 (the "phone jege nai" round): the decision is
            // extracted (JVM-tested, see rtCatchUpDecision) and the two
            // FACT-based skips (session terminal / session gone) now
            // write the honest delivered terminal — the SAME doctrine the
            // SignalHandler rt branch has had since v1.22.3 ("the wake
            // WAS processed — correctly declined — delivered is the
            // honest terminal"). The old silent return left those rows
            // 'pushed' FOREVER in the D1 inbox: every later poll re-served
            // them, and the owner's history never resolved.
            val decision = rtCatchUpDecision(
                found = when (sess) {
                    null -> null
                    is com.signal.receiver.realtime.RealtimeSignaling.SessionDocStatus.Found -> true
                    is com.signal.receiver.realtime.RealtimeSignaling.SessionDocStatus.Missing -> false
                    is com.signal.receiver.realtime.RealtimeSignaling.SessionDocStatus.Unknown -> null
                },
                sessionStatus = (sess as? com.signal.receiver.realtime
                    .RealtimeSignaling.SessionDocStatus.Found)?.status,
                ageMs = com.signal.receiver.util.SignalClock.nowMs() - signal.createdAt,
                youngOptimisticMs = youngOptimisticMs,
            )
            when (decision) {
                RtCatchUpDecision.DISPATCH -> Unit // fall through to the dispatch below
                RtCatchUpDecision.SKIP_AND_MARK -> {
                    Log.i(
                        TAG,
                        "rt_ signal ${signal.signalId}: session already over — marking " +
                            "delivered (the wake was processed: correctly declined)",
                    )
                    scope.launch {
                        runCatching {
                            app.firestoreRepository.markSignalDelivered(signal.signalId)
                        }.onFailure {
                            Log.w(TAG, "dead-session delivered-mark failed: ${it.message}")
                        }
                    }
                    return
                }
                RtCatchUpDecision.SKIP_SILENT -> {
                    Log.i(
                        TAG,
                        "rt_ signal ${signal.signalId}: session unreadable and too old — skipping",
                    )
                    return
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
     * local clock, so healthy phones behave exactly as before.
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

    /** Firestore document -> [Signal] (mirrors the push payload's
     *  FCM_KEY_* shapes — sent by the Worker since v1.23.82; Round 2 fix,
     *  fbcore#12: still named the Cloud Function). */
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
