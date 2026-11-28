package com.signal.receiver.ui.control

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.model.SignalType
import com.signal.receiver.realtime.ControlProtocol
import com.signal.receiver.realtime.RealtimeClient
import com.signal.receiver.realtime.RealtimeService
import com.signal.receiver.realtime.RealtimeSignaling
import com.signal.receiver.util.FileTransfer
import com.signal.receiver.util.Realtime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * v1.23.22 UNLOCK REPLAY — the OWNER side of the replay feature, its own
 * standalone screen exactly as the user asked ("akdom alada screen e
 * alada feature").
 *
 * WHY THIS WORKS AT ALL: the owner's screen-control session CAN drive the
 * other phone's LOCK screen — the accessibility gesture channel lands on
 * the keyguard even while the feed shows black (the keyguard can never be
 * captured, but injected taps are trusted there; the owner proved it by
 * unlocking the phone blind). A replay is nothing more than the owner
 * sending the SAME ctl: commands again, one by one, waiting for each ack
 * — which is why this feature needs ZERO wire, ZERO kid-side, ZERO
 * manifest and ZERO rules changes: it is pure owner-side automation of
 * the existing v1.22.0 control protocol.
 *
 * The engine:
 *   1. Start a CONTROL session (the exact pipeline the Screen Control tab
 *      uses: session doc + rt_control wake push + cold-wake retry ladder).
 *   2. Wait for LIVE.
 *   3. For every recorded step: wait its recorded pause, send the command,
 *      WAIT FOR THE KID'S ACK (ok / cancelled / failed — each advances; a
 *      slow keyguard gets a grace timeout), then the next. Waiting matters:
 *      a new gesture cancels the in-flight one, so a burst would eat its
 *      own tail.
 *   4. Keep the session LIVE afterwards so the owner WATCHES the verdict:
 *      the feed turning from black to the home screen = unlocked.
 *
 * v1.23.27 PULL: the kid phone now records its OWN holder's unlock trails
 * (UnlockRecorder on its keyguard), and this screen can FETCH them: a pull
 * is a short control session that sends ONE ugpull command, collects the
 * ugrec chunks the kid streams back, imports every complete trail into
 * this phone's own store, and ends itself. A pulled trail replays exactly
 * like an owner-recorded one.
 */
data class ReplayUiState(
    val loading: Boolean = true,
    val devices: List<DeviceInfo> = emptyList(),
    val ownDeviceId: String = "",
    val targetDeviceId: String = "",
    val active: Boolean = false,
    /** idle | connecting | live | replaying | stopped | failed */
    val phase: String = "idle",
    val statusText: String = "",
    // v1.23.33 (audit L-33): the live JPEG frame MOVED OUT — it changed at
    // the stream cadence and every bump copied the whole ReplayUiState,
    // recomposing the entire replay screen per frame. It now rides the
    // dedicated [UnlockReplayViewModel.liveFrame] flow (same treatment as
    // H-17's audio counter / v1.22.3's SenderScreen frame).
    val error: Boolean = false,
    val gestures: List<UnlockGesture> = emptyList(),
    val replayingGestureName: String = "",
    val replayStep: Int = 0,
    val replayTotal: Int = 0,
    val replayLog: String = "",
    /** v1.23.27 PULL: how many trails arrived complete so far this pull. */
    val pullCount: Int = 0,
)

class UnlockReplayViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {

    private val _ui = MutableStateFlow(ReplayUiState())
    val ui: StateFlow<ReplayUiState> = _ui

    /** v1.23.33 (audit L-33): frames tick at stream cadence — own flow, so
     *  only the frame card subscribes and the rest of the screen stays put. */
    private val _liveFrame = MutableStateFlow<Bitmap?>(null)
    val liveFrame: StateFlow<Bitmap?> = _liveFrame

    private var rtClient: RealtimeClient? = null

    /** v1.23.47 (full-project audit F-22): this VM's wake-loop session
     *  token — the L-32 fix the control screen got in v1.23.33, un-ported
     *  here. The loop below used to consult the SHARED `_ui.value.active`
     *  flag, so a stop→start race let the OLD session's loop keep pushing
     *  wakes for the NEW session; the loop now stops unless ITS session
     *  is still the live one. */
    @Volatile private var liveRtSessionId: String? = null
    private var userPickedTarget = false

    /** Monotonic command sequence — every control message carries one. */
    private val seqCounter = java.util.concurrent.atomic.AtomicLong(0)
    private fun nextSeq(): Long = seqCounter.incrementAndGet()

    /**
     * Replay ack registry: seq -> a completable "ok" | "cancelled" |
     * "failed" the listener resolves the moment the kid's ack arrives.
     */
    private val pendingAcks = ConcurrentHashMap<Long, CompletableDeferred<String>>()

    /** How long one step may take to be acked before the replay moves on. */
    private val ackTimeoutMs = 3_000L

    /** Grace after LIVE before the first step (channel + keyguard settle). */
    private val settleMs = 800L

    /**
     * v1.23.52 (realtime audit CT-2): the phone THIS session/pull was
     * started against — frozen at start, so a mid-flight picker change can
     * never mis-tag imported trails.
     */
    private val frameDecodeMutex = Mutex()

    @Volatile private var sessionTargetDeviceId: String = ""

    /** v1.23.52 (UG-6): the kid's announced trail count (null = old kid). */
    @Volatile private var pullExpectedTotal: Int? = null

    /**
     * v1.23.27: how long the kid may take to stream every saved trail +
     * the final ack. The kid-side cap is 20 gestures x 4 chunks of < 1.5 KB
     * — seconds on any usable link; 45 s tolerates a very cold one.
     */
    private val pullAckTimeoutMs = 45_000L

    init {
        viewModelScope.launch {
            val s = app.settingsStore.data.first()
            _ui.update {
                it.copy(
                    ownDeviceId = s.deviceId,
                    targetDeviceId = s.deviceId,
                    loading = true,
                )
            }
            loadDevices()
            // v1.25.01 (the correct-PIN round): one-shot backfill — see
            // UnlockGestureStore.migrateDigitAnnotations. Annotates
            // label-less digit taps, extends short digit runs in trail
            // names, demotes degenerate "unlocked" fragments. Runs again
            // first so the list below renders the corrected trails.
            withContext(Dispatchers.IO) {
                runCatching {
                    UnlockGestureStore.migrateDigitAnnotations(app, includeBlankTargetGroup = false)
                }
            }
            refreshGestures()
        }
    }

    // ------------------------------------------------------------- devices

    private fun loadDevices() {
        viewModelScope.launch {
            val devs = withTimeoutOrNull(10_000L) { app.firestoreRepository.getDevices() }
                ?.getOrDefault(emptyList())
                ?: emptyList()
            val sorted = devs.sortedByDescending { it.lastSeen }
            val own = _ui.value.ownDeviceId
            _ui.update { it.copy(devices = sorted, loading = false) }
            if (!userPickedTarget && own.isNotBlank() && _ui.value.targetDeviceId == own) {
                val others = sorted.filter { d -> d.deviceId != own }
                if (others.size == 1) {
                    _ui.update { it.copy(targetDeviceId = others.first().deviceId) }
                }
            }
        }
    }

    fun refreshDevices() {
        loadDevices()
        refreshGestures()
    }

    fun pickTarget(deviceId: String) {
        userPickedTarget = true
        _ui.update { it.copy(targetDeviceId = deviceId) }
    }

    // ------------------------------------------------------------- gestures

    fun refreshGestures() {
        // v1.23.33 (audit M-24): list() reads every gesture file — disk I/O
        // off the main thread (StrictMode/ANR territory on a full store).
        viewModelScope.launch(Dispatchers.IO) {
            val list = runCatching { UnlockGestureStore.list(app) }.getOrDefault(emptyList())
            _ui.update { it.copy(gestures = list) }
        }
    }

    fun deleteGesture(id: String) {
        // v1.23.33 (audit M-24): same — delete on IO, then refresh.
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { UnlockGestureStore.delete(app, id) }
            refreshGestures()
        }
    }

    // ------------------------------------------------------------- replay

    /**
     * Replay one saved recording: wake the other phone, connect, then send
     * every recorded step with its recorded pacing, each ack-gated.
     */
    fun replay(gesture: UnlockGesture) {
        if (_ui.value.active) return
        if (gesture.steps.isEmpty()) return
        if (_ui.value.targetDeviceId.isBlank() ||
            _ui.value.targetDeviceId == _ui.value.ownDeviceId
        ) return
        // v1.23.52 (realtime audit UG-1): a trail's positions are THE
        // PHONE THEY WERE RECORDED ON — keyguard layouts differ between
        // models, so replaying phone-A's trail while phone-B is selected
        // types the wrong digits in the wrong places and burns B's
        // failed-attempt counter (some ROMs escalate to lockout/wipe).
        // Blank target = an old owner-recorded trail (pre-v1.23.28) —
        // allowed, nothing better is knowable.
        if (gesture.targetDeviceId.isNotBlank() &&
            gesture.targetDeviceId != _ui.value.targetDeviceId
        ) {
            _ui.update {
                it.copy(
                    active = false, phase = "failed", error = true,
                    statusText = "That trail was recorded on a DIFFERENT phone " +
                        "(its keyguard layout does not match the selected one) — " +
                        "replaying it would type a wrong PIN. Pull trails from " +
                        "the selected phone first, or switch the target back.",
                )
            }
            return
        }
        _liveFrame.value = null   // L-33: a fresh session starts frame-less
        _ui.update {
            it.copy(
                active = true, phase = "connecting", error = false,
                statusText = "Waking the other phone (push 1/${FileTransfer.WAKE_RETRY_MAX_PUSHES}) " +
                    "and connecting directly…",
                replayLog = "", pullCount = 0,
                replayingGestureName = gesture.name,
                replayStep = 0, replayTotal = gesture.steps.size,
            )
        }
        viewModelScope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid)) {
                _ui.update {
                    it.copy(
                        active = false, phase = "failed", error = true,
                        statusText = "Could not start the replay session — network problem. Try again.",
                    )
                }
                return@launch
            }
            if (!_ui.value.active) {
                runCatching { RealtimeSignaling.deleteSession(sid) }
                return@launch
            }
            // v1.23.52 (CT-2): freeze this session's target.
            sessionTargetDeviceId = _ui.value.targetDeviceId
            pullExpectedTotal = null
            // v1.23.47 (audit F-22): this session owns the wake loop from
            // here until stopSession/onCleared.
            liveRtSessionId = sid
            val phoneAnswered = java.util.concurrent.atomic.AtomicBoolean(false)
            val liveSignal = CompletableDeferred<Boolean>()
            val client = RealtimeClient(app)
            rtClient = client
            client.start(
                sid, RealtimeService.KIND_CONTROL,
                wakeTimeoutMs = rtWakeBudgetMs(),
                listener = object : RealtimeClient.Listener {
                    override fun onPhase(phase: String, message: String) {
                        if (phase != "connecting") phoneAnswered.set(true)
                        if (phase == "live") liveSignal.complete(true)
                        if (phase == "failed" || phase == "stopped") liveSignal.complete(false)
                        // Round 2 fix (control#2): phases from a client this
                        // VM no longer owns are dropped — in a stop→start gap
                        // the OLD client's late "stopped"/"failed" callback
                        // used to overwrite the NEW session's connecting
                        // state (stale UI, and a confused owner could stack
                        // a second live client on top). The liveSignal
                        // bookkeeping above stays unguarded: the awaiting
                        // coroutine of THAT session still needs its answer.
                        if (rtClient !== client) return
                        _ui.update { cur ->
                            when (phase) {
                                "live" -> cur.copy(
                                    phase = if (cur.phase == "replaying") "replaying" else "live",
                                    active = true, error = false,
                                    statusText = message.ifBlank { cur.statusText },
                                )
                                "stopped" -> cur.copy(
                                    active = false, phase = "stopped",
                                    statusText = message.ifBlank { "Session ended." },
                                )
                                "failed" -> cur.copy(
                                    active = false, phase = "failed", error = true,
                                    statusText = message.ifBlank { "The replay session failed." },
                                )
                                else -> cur.copy(
                                    phase = "connecting",
                                    statusText = message.ifBlank { cur.statusText },
                                )
                            }
                        }
                    }

                    override fun onFrame(jpeg: ByteArray) {
                        if (jpeg.isEmpty()) return
                        // v1.23.57 (full audit U-7): same fair-mutex ordering
                        // as ScreenControlViewModel — no out-of-order frames.
                        viewModelScope.launch(Dispatchers.Default) {
                            frameDecodeMutex.withLock {
                                val bmp = runCatching {
                                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                                }.getOrNull()
                                if (bmp != null) _liveFrame.value = bmp
                            }
                        }
                    }

                    override fun onVideoTrack(track: org.webrtc.VideoTrack) { /* control has no video track */ }

                    override fun onRtt(roundTripMs: Long) { /* measured on the check, not here */ }

                    override fun onControlAck(seq: Long, outcome: String, detail: String) {
                        // v1.23.52 (UG-2): failed acks carry their reason —
                        // the lockq gate needs "failed:not_locked".
                        pendingAcks.remove(seq)?.complete(
                            if (outcome == "failed" && detail.isNotBlank()) {
                                "failed:$detail"
                            } else outcome
                        )
                    }
                },
            )
            rtWakeRetryLoop(sid) { phoneAnswered.get() }

            // ---- wait for LIVE within the wake budget
            val live = withTimeoutOrNull(rtWakeBudgetMs() + 10_000L) { liveSignal.await() }
            if (live != true) {
                _ui.update {
                    it.copy(
                        active = false, phase = "failed", error = true,
                        statusText = "The other phone did not connect — it may be offline " +
                            "or deeply asleep. Try again.",
                    )
                }
                // Round 2 fix (control#2): retire the client BEFORE
                // stopping it — its own teardown phase then always finds a
                // non-current rtClient and can never clobber the failed
                // state written just above.
                if (rtClient === client) rtClient = null
                client.stop(byOwner = true)
                return@launch
            }

            // ---- the replay itself
            delay(settleMs)
            // v1.23.52 (UG-2): the keyguard gate — the kid answers
            // ctl_fail:not_locked when the phone is already unlocked; an
            // old kid answers bad_message and a dead channel times out —
            // only the EXPLICIT not_locked blocks (typing a PIN trail on an
            // unlocked phone lands its digits in whatever app is open).
            run {
                val qseq = nextSeq()
                val qack = CompletableDeferred<String>()
                pendingAcks[qseq] = qack
                val qsent = client.sendControl(ControlProtocol.lockqJson(qseq))
                val qout = if (qsent) withTimeoutOrNull(2_000L) { qack.await() } else null
                pendingAcks.remove(qseq)
                if (qout == "failed:not_locked") {
                    _ui.update {
                        it.copy(
                            active = false, phase = "failed", error = true,
                            statusText = "That phone is NOT on its lock screen — its " +
                                "keyguard is already unlocked (Smart Lock, or it was " +
                                "never locked). The trail would type its digits into " +
                                "whatever app is open. Lock the phone first, then " +
                                "replay.",
                        )
                    }
                    // Round 2 fix (control#2): retire-then-stop — see the
                    // not-live branch above (the failed state must survive
                    // this client's own teardown phase).
                    if (rtClient === client) rtClient = null
                    client.stop(byOwner = true)
                    return@launch
                }
            }
            _ui.update { it.copy(phase = "replaying") }
            var okCount = 0
            var failCount = 0
            var slowCount = 0
            // v1.23.52 (UG-7/CT-1): 'cancelled' acks counted HONESTLY as
            // aborted — the owner's own stop force-completes pending acks
            // with that word and NOTHING landed; the old okCount++ made a
            // mid-replay stop look like a flawless finish.
            var abortCount = 0
            // v1.23.52 (UG-8): 3 consecutive failed/no-ack steps = the kid
            // refuses or the channel is dead — stop grinding the remaining
            // steps (up to 5.5 min of 'replaying' over failures).
            var consecutiveBad = 0
            var abortedEarly = false
            val steps = gesture.steps
            for ((i, step) in steps.withIndex()) {
                if (!_ui.value.active) break
                delay(step.dtMs.coerceIn(UnlockGestureStore.MIN_DT_MS, UnlockGestureStore.MAX_DT_MS))
                if (!_ui.value.active) break
                val seq = nextSeq()
                val json = buildStepJson(seq, step)
                val ack = CompletableDeferred<String>()
                pendingAcks[seq] = ack
                val sent = client.sendControl(json)
                if (!sent) {
                    pendingAcks.remove(seq)
                    _ui.update {
                        it.copy(
                            replayStep = i + 1,
                            replayLog = "#${i + 1}: not sent — channel closed.",
                        )
                    }
                    break
                }
                val outcome = withTimeoutOrNull(ackTimeoutMs) { ack.await() }
                pendingAcks.remove(seq)
                when (outcome) {
                    null -> {
                        slowCount++
                        if (++consecutiveBad >= 3) abortedEarly = true
                    }
                    "ok" -> { okCount++; consecutiveBad = 0 }
                    "cancelled" -> { abortCount++; consecutiveBad = 0 }
                    else -> {
                        failCount++
                        if (++consecutiveBad >= 3) abortedEarly = true
                    }
                }
                if (abortedEarly) {
                    _ui.update {
                        it.copy(
                            replayStep = i + 1,
                            replayLog = "#${i + 1}/${steps.size}: aborted — 3 steps in a " +
                                "row failed or went unanswered (kid refuses or the " +
                                "channel died).",
                        )
                    }
                    break
                }
                _ui.update {
                    it.copy(
                        replayStep = i + 1,
                        replayLog = "#${i + 1}/${steps.size}: " +
                            (outcome ?: "no ack in ${ackTimeoutMs / 1000}s (continued)"),
                    )
                }
            }

            // ---- verdict: the feed is the judge
            // v1.23.57 (full audit U-5): the session may have been ENDED
            // mid-replay — stopSession() already set phase="stopped", hid
            // the feed and force-completed the pending ack that broke this
            // loop. Regressing to "live" here resurrected live styling and
            // a "WATCH THE FEED BELOW" instruction pointing at a feed (and
            // END button) that no longer exist. Only a still-ACTIVE session
            // gets the verdict.
            if (_ui.value.active) {
                val done = _ui.value.replayStep
                _ui.update {
                    it.copy(
                        phase = "live",
                        statusText = (if (abortedEarly) "Replay ABORTED — " else "") +
                            "Replay \"${gesture.name}\" finished — $done/${steps.size} steps " +
                            "sent ($okCount ok, $failCount failed, $slowCount slow" +
                            (if (abortCount > 0) ", $abortCount aborted" else "") + "). " +
                            "WATCH THE FEED BELOW: the home screen appearing = the phone is " +
                            "unlocked; still black = it did not unlock (wrong trail or the " +
                            "PIN / pattern changed).",
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------- pull (v1.23.27)

    /**
     * v1.23.27 PULL — fetch the unlock trails the OTHER phone recorded on
     * its own lock screen (the holder's real fingers — see UnlockRecorder)
     * into this phone's store. One short control session: wake, connect,
     * send ONE ugpull, collect the kid's ugrec chunks as they reassemble
     * into complete trails (imported the moment each completes — ids we
     * already hold are skipped, so a re-pull is a cheap no-op), then end
     * the session. The final status is the honest verdict: 0 trails =
     * nothing recorded on that phone yet (an empty answer, not an error).
     */
    fun pullFromPhone() {
        if (_ui.value.active) return
        if (_ui.value.targetDeviceId.isBlank() ||
            _ui.value.targetDeviceId == _ui.value.ownDeviceId
        ) return
        _ui.update {
            it.copy(
                active = true, phase = "connecting", error = false,
                pullCount = 0,
                statusText = "Waking the other phone (push 1/${FileTransfer.WAKE_RETRY_MAX_PUSHES}) " +
                    "to fetch its recorded unlocks…",
            )
        }
        viewModelScope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid)) {
                _ui.update {
                    it.copy(
                        active = false, phase = "failed", error = true,
                        statusText = "Could not start the pull session — network problem. Try again.",
                    )
                }
                return@launch
            }
            if (!_ui.value.active) {
                runCatching { RealtimeSignaling.deleteSession(sid) }
                return@launch
            }
            // v1.23.47 (audit F-22): the pull session's wake-loop token too.
            liveRtSessionId = sid
            // v1.23.57 (full audit U-1/U-4): freeze THIS pull's target exactly
            // like replay() does — sessionTargetDeviceId used to keep the
            // PREVIOUS replay's phone forever (never cleared by stopSession),
            // so every trail pulled here was tagged with the WRONG phone:
            // under the pulled phone's own selection its fresh trails showed
            // "OTHER PHONE" and replay was refused (UG-1), under the stale
            // phone's selection they became replayable against the WRONG
            // keyguard. pullExpectedTotal resets too, so an older pull's
            // announced count cannot fabricate a "trails lost" warning for
            // a phone that never announces (pre-v1.23.52 kids).
            sessionTargetDeviceId = _ui.value.targetDeviceId
            pullExpectedTotal = null
            // Ids this phone already holds — computed once, before the kid
            // can start streaming (the import path stays a pure lookup).
            // Concurrent set: the client's two channel lanes may deliver
            // assembled trails on different WebRTC threads.
            val knownIds = withContext(Dispatchers.IO) {
                java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply {
                    addAll(UnlockGestureStore.list(app).map { it.id })
                }
            }
            val phoneAnswered = java.util.concurrent.atomic.AtomicBoolean(false)
            val liveSignal = CompletableDeferred<Boolean>()
            val imported = java.util.concurrent.atomic.AtomicInteger(0)
            // The pull's own verdict is final — the session teardown that
            // follows must not overwrite it with "Session ended."
            val pullDone = java.util.concurrent.atomic.AtomicBoolean(false)
            val client = RealtimeClient(app)
            rtClient = client
            client.start(
                sid, RealtimeService.KIND_CONTROL,
                wakeTimeoutMs = rtWakeBudgetMs(),
                listener = object : RealtimeClient.Listener {
                    override fun onPhase(phase: String, message: String) {
                        if (phase != "connecting") phoneAnswered.set(true)
                        if (phase == "live") liveSignal.complete(true)
                        if (phase == "failed" || phase == "stopped") liveSignal.complete(false)
                        // Round 2 fix (control#2): phases from a superseded
                        // client are dropped — a stop→start gap used to let
                        // the OLD client's teardown callback overwrite the
                        // NEW session's state. The pullDone "go quiet" branch
                        // below stays for the flow's OWN ordered stop.
                        if (rtClient !== client) return
                        _ui.update { cur ->
                            when (phase) {
                                "live" -> cur.copy(
                                    phase = if (cur.phase == "pulling") "pulling" else "live",
                                    active = true, error = false,
                                    statusText = message.ifBlank { cur.statusText },
                                )
                                "stopped" -> if (pullDone.get()) {
                                    // Our verdict stands; just go quiet.
                                    cur.copy(active = false, phase = "stopped")
                                } else {
                                    cur.copy(
                                        active = false, phase = "stopped",
                                        statusText = message.ifBlank { "Session ended." },
                                    )
                                }
                                "failed" -> if (pullDone.get()) {
                                    cur.copy(active = false, phase = "stopped")
                                } else {
                                    cur.copy(
                                        active = false, phase = "failed", error = true,
                                        statusText = message.ifBlank { "The pull session failed." },
                                    )
                                }
                                else -> cur.copy(
                                    phase = "connecting",
                                    statusText = message.ifBlank { cur.statusText },
                                )
                            }
                        }
                    }

                    override fun onFrame(jpeg: ByteArray) { /* the pull needs no feed */ }

                    override fun onVideoTrack(track: org.webrtc.VideoTrack) { /* control has no video track */ }

                    override fun onRtt(roundTripMs: Long) { /* measured on the check, not here */ }

                    override fun onControlAck(seq: Long, outcome: String, detail: String) {
                        // v1.23.52 (UG-2): failed acks carry their reason —
                        // the lockq gate needs "failed:not_locked".
                        pendingAcks.remove(seq)?.complete(
                            if (outcome == "failed" && detail.isNotBlank()) {
                                "failed:$detail"
                            } else outcome
                        )
                    }

                    override fun onUnlockTotal(count: Int) {
                        // v1.23.52 (UG-6): the kid's pre-stream trail count.
                        // Round 2 fix (control#2): a superseded client does
                        // not speak for the live session's loss verdict.
                        if (rtClient !== client) return
                        pullExpectedTotal = count
                    }

                    override fun onUnlockRecords(gesture: UnlockGesture) {
                        // Round 2 fix (control#2): a trail arriving from a
                        // superseded client belongs to a session that already
                        // ended — importing it here would tag it with THIS
                        // pull's frozen target after its verdict was written.
                        if (rtClient !== client) return
                        // One COMPLETE trail. Skip ids we already hold (a
                        // re-pull after new recordings is a cheap delta);
                        // first writer wins on a duplicate gid.
                        if (!knownIds.add(gesture.id)) return
                        // v1.23.28: tag it with the phone it came from —
                        // the control screen's GUIDE overlay and its
                        // one-press PULL UNLOCK pick trails PER PHONE.
                        // v1.23.52 (CT-2): the SESSION's frozen target,
                        // not the picker's current value.
                        // v1.23.33 (audit M-24): WebRTC-callback thread —
                        // the save hops to IO; only real writes count.
                        // v1.25.01: savePulled does the tag AND annotates
                        // label-less digit taps from that phone's learned
                        // keypad geometry (gap-free digit run in the list
                        // even when the kid's ROM hides some labels).
                        val target = sessionTargetDeviceId
                            .ifBlank { _ui.value.targetDeviceId }
                        viewModelScope.launch(Dispatchers.IO) {
                            val ok = runCatching {
                                UnlockGestureStore.savePulled(app, gesture, target)
                            }.isSuccess
                            if (!ok) {
                                knownIds.remove(gesture.id)
                            } else {
                                imported.incrementAndGet()
                                _ui.update { it.copy(pullCount = imported.get()) }
                            }
                        }
                    }
                },
            )
            rtWakeRetryLoop(sid) { phoneAnswered.get() }

            // ---- wait for LIVE within the wake budget
            val live = withTimeoutOrNull(rtWakeBudgetMs() + 10_000L) { liveSignal.await() }
            if (live != true) {
                _ui.update {
                    it.copy(
                        active = false, phase = "failed", error = true,
                        statusText = "The other phone did not connect — it may be offline " +
                            "or deeply asleep. Try again.",
                    )
                }
                // Round 2 fix (control#2): retire-then-stop — see the replay
                // flow's not-live branch (the failed state written above
                // must survive this client's own teardown phase).
                if (rtClient === client) rtClient = null
                client.stop(byOwner = true)
                return@launch
            }

            // ---- the pull itself: ONE command, then wait for the kid to
            // stream everything and ack. Trails import as they complete.
            delay(settleMs)
            _ui.update {
                it.copy(
                    phase = "pulling",
                    statusText = "Asking that phone for its recorded unlock trails…",
                )
            }
            val seq = nextSeq()
            val ack = CompletableDeferred<String>()
            pendingAcks[seq] = ack
            val sent = client.sendControl(ControlProtocol.ugpullJson(seq))
            val outcome = if (sent) withTimeoutOrNull(pullAckTimeoutMs) { ack.await() } else null
            pendingAcks.remove(seq)
            // v1.23.52 (realtime audit UG-5 — the L-26 quiescence ladder
            // ScreenControlViewModel has had since v1.23.33): the ack can
            // beat the last chunks off the lossy lane and the import writes
            // are async — stopping/verdicting IMMEDIATELY lost the trailing
            // trails (the status said "pull complete" over silently missing
            // data, and client.stop() destroyed the assembler before the
            // last chunk landed).
            var lastImported = imported.get()
            for (i in 0 until 12) { // up to ~2.4 s of quiet
                delay(200L)
                val nowImported = imported.get()
                if (nowImported == lastImported) break
                lastImported = nowImported
            }
            val got = imported.get()
            refreshGestures()

            // ---- verdict + self-ending session (this phone's display has
            // no reason to stay lit; the kid tears down the moment we stop).
            // v1.23.52 (UG-6): the kid's announced count vs what assembled.
            val expected = pullExpectedTotal
            val lossNote = if (outcome == "ok" && expected != null && expected > got) {
                " WARNING: that phone holds $expected trail(s) but only $got arrived " +
                    "complete — some were lost in transit. PULL AGAIN to fetch the rest."
            } else ""
            pullDone.set(true)
            // Round 2 fix (control#2): retire-then-stop — the teardown phase
            // always finds a non-current rtClient and can never clobber the
            // verdict this block is about to write (the pullDone "go quiet"
            // branch stays as a belt-and-braces for the ordered-stop flow).
            if (rtClient === client) rtClient = null
            client.stop(byOwner = true)
            when {
                !sent -> _ui.update {
                    it.copy(
                        active = false, phase = "failed", error = true,
                        statusText = "The pull could not be sent — the channel closed. " +
                            "Try again.",
                    )
                }
                outcome == null -> _ui.update {
                    it.copy(
                        active = false, phase = "failed", error = true,
                        statusText = "That phone never finished answering (very slow link). " +
                            (if (got > 0) "$got trail(s) still arrived and were saved." else "Nothing arrived — try again."),
                    )
                }
                outcome != "ok" -> _ui.update {
                    it.copy(
                        active = false, phase = "failed", error = true,
                        statusText = if (outcome == "failed:store_corrupt") {
                            "That phone's saved trails are UNREADABLE — its Keystore " +
                                "key was lost (factory reset / credential clear). " +
                                "Re-link that phone and let its holder unlock once to " +
                                "record fresh trails."
                        } else {
                            "That phone refused the pull ($outcome). Try again."
                        },
                    )
                }
                got == 0 -> _ui.update {
                    it.copy(
                        active = false, phase = "stopped",
                        statusText = "That phone has no recorded unlock trails yet. It records " +
                            "them automatically whenever its holder unlocks with a PIN — " +
                            "nothing to fetch until then.",
                    )
                }
                else -> _ui.update {
                    it.copy(
                        active = false, phase = "stopped",
                        statusText = "Pulled $got trail(s) from that phone — they are in the " +
                            "list above, ready to REPLAY." + lossNote,
                    )
                }
            }
        }
    }

    fun stopSession() {
        // v1.23.33 (audit L-28): every pending ack is failed FAST — a
        // stopped session used to leave its awaited acks hanging until
        // their individual timeouts (the loop below drained them slowly
        // with the UI still "live").
        pendingAcks.values.forEach { it.complete("cancelled") }
        pendingAcks.clear()
        // Round 2 fix (control#2): retire the client BEFORE stopping it, so
        // its own teardown phase can never race back into the listener and
        // clobber the state written here (the listener drops phases from a
        // non-current client).
        val c = rtClient
        rtClient = null
        c?.stop(byOwner = true)
        liveRtSessionId = null
        // v1.23.57 (full audit U-1): the frozen target dies with its session —
        // the next replay or pull re-freezes its own.
        sessionTargetDeviceId = ""
        _liveFrame.value = null   // L-33: no stale last frame after a stop
        _ui.update {
            it.copy(
                active = false, phase = "stopped",
                statusText = "Session ended.",
                replayingGestureName = "", replayStep = 0, replayTotal = 0,
            )
        }
    }

    override fun onCleared() {
        // byOwner=true so the KID tears down NOW (display lock-back included)
        // instead of burning its 10-minute cap with the screen lit.
        // Round 2 fix (control#2): retire-then-stop — see stopSession.
        val c = rtClient
        rtClient = null
        c?.stop(byOwner = true)
        liveRtSessionId = null
        super.onCleared()
    }

    // ------------------------------------------------------------- plumbing

    /** Rebuild one recorded step as a live control command JSON
     *  (v1.23.28: delegated to the protocol's shared builder — the
     *  control screen's in-session PULL UNLOCK replays with the exact
     *  same choke point). */
    private fun buildStepJson(seq: Long, step: RecordedStep): String =
        ControlProtocol.commandForStep(seq, step)

    /** Fresh short session id (no dashes — friendly to Firestore doc ids). */
    private fun newRtSessionId(): String =
        java.util.UUID.randomUUID().toString().replace("-", "").take(20)

    /** Create the signaling doc + wake the kid. False = cannot even start.
     *  v1.23.47 (full-project audit F-22): the shared
     *  RealtimeSignaling.setupWake — this used to be the last hand-rolled
     *  copy (the M-27 drift class): it never got the isRpcTimeout/
     *  kickChannel medicine, so a stalled Firestore channel failed every
     *  replay/pull start forever on a long-idle phone (the exact shape
     *  setupWake's kick was built to heal). */
    private suspend fun rtSetupOk(sessionId: String): Boolean =
        RealtimeSignaling.setupWake(
            sessionId = sessionId,
            kind = RealtimeService.KIND_CONTROL,
            targetDeviceId = _ui.value.targetDeviceId,
            wakeTitle = "Screen control session",
            wakeType = com.signal.receiver.model.SignalType.rt_control,
        ) { title, message, type, target ->
            app.firestoreRepository.sendSignal(
                title = title,
                message = message,
                type = type,
                targetDeviceId = target,
            )
        }

    /**
     * The cold-wake retry loop (same pattern as every rt_* session): a
     * deeply frozen phone can take minutes to deliver the FIRST push.
     */
    private suspend fun rtWakeRetryLoop(sessionId: String, answered: () -> Boolean) {
        var pushes = 1
        while (pushes < FileTransfer.WAKE_RETRY_MAX_PUSHES) {
            delay(FileTransfer.WAKE_RETRY_INTERVAL_MS)
            if (answered()) return
            // v1.23.47 (audit F-22): session-scoped, not the shared active
            // flag — the L-32 rule. A stop→start race can no longer keep
            // the OLD session's loop pushing wakes at the NEW session.
            if (liveRtSessionId != sessionId) return
            pushes++
            val sent = withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Screen control session (wake retry)",
                    message = sessionId,
                    type = SignalType.rt_control,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            }
            if (sent?.isSuccess != true) continue
            _ui.update {
                it.copy(
                    statusText = "Still waking the other phone — push $pushes/" +
                        "${FileTransfer.WAKE_RETRY_MAX_PUSHES} sent (a deeply sleeping phone " +
                        "can take a couple of minutes; this keeps trying)…",
                )
            }
        }
    }

    /** Total no-answer budget: last push + the standard response window. */
    private fun rtWakeBudgetMs(): Long =
        (FileTransfer.WAKE_RETRY_MAX_PUSHES - 1) * FileTransfer.WAKE_RETRY_INTERVAL_MS +
            Realtime.RT_CHECK_TIMEOUT_MS
}
