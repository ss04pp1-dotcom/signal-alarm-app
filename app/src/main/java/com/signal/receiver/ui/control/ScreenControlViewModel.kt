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

/**
 * v1.22.0 SCREEN CONTROL — the OWNER side of the control feature.
 *
 * A completely standalone ViewModel (the user asked for the feature as its
 * own independent tab, not a Sender sub-card): it picks the target phone,
 * creates the rt_control session (same signaling + wake-retry pipeline the
 * Sender's rt_* sessions use), renders the live JPEG feed, and turns the
 * owner's own finger on that feed into control commands:
 *
 *   TOUCH mode  — tap = tap, drag = swipe (the everyday driving mode)
 *   DRAW mode   — drag = one multi-point path stroke (pattern / PIN unlock
 *                 and anything that needs the WHOLE trail, not just ends)
 *   + Home / Back / Recents / Notifs / Lock quick keys
 *
 * Every command carries a sequence number; the kid acks each one
 * (ctl_ok / ctl_cancel / ctl_fail) and the UI shows the last outcome so
 * the owner always knows whether their hand actually landed.
 */
data class ControlUiState(
    val loading: Boolean = true,
    val devices: List<DeviceInfo> = emptyList(),
    val ownDeviceId: String = "",
    val targetDeviceId: String = "",
    val active: Boolean = false,
    /** idle | connecting | live | stopped | failed */
    val phase: String = "idle",
    val statusText: String = "",
    val frame: Bitmap? = null,
    val lastAction: String = "",
    /** touch (tap+swipe driving) | draw (full path strokes) */
    val mode: String = "touch",
    val error: Boolean = false,
    /** v1.23.22 UNLOCK REPLAY: RECORD is ON — every command that lands on
     *  the other phone is being captured (with its pacing) for a later
     *  one-press replay. */
    val recording: Boolean = false,
    /** How many steps the current recording holds (visible until saved /
     *  discarded, so the owner can confirm before naming it). */
    val recordStepCount: Int = 0,
    /** v1.23.22: faint PIN-pad guide over the (black) keyguard feed —
     *  approximate digit positions to aim blind taps at. */
    val pinGuide: Boolean = false,
    /** v1.23.28: a PULL UNLOCK is running over the live session (the
     *  button is disabled while true). */
    val pulling: Boolean = false,
    /** v1.23.28: the pull+unlock flow's own progress line ("step 3/6…"). */
    val pullStatus: String = "",
    /** v1.23.28: REAL keyguard digit positions learned from that phone's
     *  recorded trails — the GUIDE overlay draws these instead of the
     *  approximate grid for every digit it knows. */
    val guideDigits: Map<String, Pair<Double, Double>> = emptyMap(),
    /** v1.23.56: LOCAL playback mute — the control session carries the
     *  other phone's microphone (kid v1.22.16+), and the owner's clarified
     *  rule is "I may want to watch without hearing". true = THIS phone's
     *  speaker is silent while the session (feed + driving) keeps running.
     *  Defaults false; every NEW session starts audible. */
    val muted: Boolean = false,
    /** v1.23.64: the other phone's display DIM state as this owner last
     *  set it — the session's DEFAULT is normal brightness (the kid sees
     *  an ordinary phone, "na hole kono poriborton kid er pabe na");
     *  true only after the owner pressed DIM (near-black stealth) and
     *  until they press LIGHT or end the session. Mirrored locally from
     *  the owner's own button presses (the kid's ack confirms each). */
    val displayDimmed: Boolean = false,
    /**
     *  v1.23.86 (advanced touch): the ONE-SHOT armed gesture for the
     *  next tap on the feed — "" (a plain tap), "long" (long-press),
     *  "dtap" (double tap), "pinch_out" (zoom in), "pinch_in" (zoom
     *  out). Arming is one press on a chip; the next tap fires it and
     *  disarms (a latched mode would silently eat every later tap).
     *  LONG-PRESS also works the native way — hold a finger on the feed.
     */
    val armed: String = "",
    /** v1.25.06 (round-10, the "control er fps / manage device" round):
     *  wall clock of the last DECODED frame — the LIVE freshness line
     *  over the feed (the kid's display is near-black by design, so a
     *  live feed and a dead one look identical without it). 0 = none. */
    val frameAtMs: Long = 0L,
)

class ScreenControlViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {

    private val _ui = MutableStateFlow(ControlUiState())
    val ui: StateFlow<ControlUiState> = _ui

    private var rtClient: RealtimeClient? = null
    private var userPickedTarget = false

    /** Monotonic command sequence — every control message carries one. */
    private val seqCounter = java.util.concurrent.atomic.AtomicLong(0)
    private fun nextSeq(): Long = seqCounter.incrementAndGet()

    /**
     * v1.23.28: ack futures for the commands this ViewModel awaits itself
     * (the ugpull ask and every replayed step of a PULL UNLOCK). The
     * listener completes them; anything not in here keeps the plain
     * lastAction treatment.
     */
    private val pendingAcks = java.util.concurrent.ConcurrentHashMap<Long, CompletableDeferred<String>>()

    /** v1.23.28: ids this phone already holds — the in-session pull skips
     * them (a re-pull is a cheap delta). Rebuilt at every pull start. */
    private val pullKnownIds =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** v1.23.28: trails imported by the pull currently in flight. */
    private val pullImported = java.util.concurrent.atomic.AtomicInteger(0)

    // ------------------------------------------------- v1.23.22 recording

    /** The in-progress recording (empty when not recording). */
    private val recordBuf = ArrayList<RecordedStep>()

    /** Wall clock of the last recorded step — the source of dtMs. */
    private var recordLastAtMs = 0L

    /**
     * v1.23.22 UNLOCK REPLAY: start capturing. Every command that ACTUALLY
     * LANDS on the other phone from now on (sendControl == true) is stored
     * with its normalized coordinates and the pause that preceded it.
     */
    fun startRecording() {
        recordBuf.clear()
        recordLastAtMs = System.currentTimeMillis()
        _ui.update { it.copy(recording = true, recordStepCount = 0) }
    }

    /**
     * Stop capturing. The captured steps stay visible (recordStepCount)
     * until the owner saves or discards — the UI offers the name dialog
     * when there is anything to save.
     *
     * v1.23.33 (audit L-27): returns whether anything was captured — the
     * SCREEN used to read its composition-captured `ui.recordStepCount`
     * for the save-dialog decision, so a step that landed after the last
     * recomposition was invisible to the click and its save dialog was
     * skipped (the trail was silently discarded). The decision now reads
     * the LIVE VM buffer, which cannot be stale.
     */
    fun stopRecording(): Boolean {
        _ui.update { it.copy(recording = false) }
        return recordBuf.isNotEmpty()
    }

    /** Persist the captured steps under [name]; false when nothing to save. */
    fun saveRecording(name: String): Boolean {
        if (recordBuf.isEmpty()) {
            _ui.update { it.copy(recording = false, recordStepCount = 0) }
            return false
        }
        val gesture = UnlockGesture(
            id = java.util.UUID.randomUUID().toString().replace("-", "").take(20),
            name = UnlockGestureStore.cleanName(name),
            createdAtMs = System.currentTimeMillis(),
            targetDeviceId = _ui.value.targetDeviceId,
            steps = recordBuf.take(UnlockGestureStore.MAX_STEPS)
                .map { UnlockGestureStore.clampStep(it) },
        )
        // v1.23.33 (audit M-24): the SAVE button's disk write used to run
        // ON THE MAIN THREAD with NO catching — an IOException here was an
        // uncaught crash in the feature's PRIMARY action. Async on IO now;
        // the honest message only claims the save when it happened.
        // Round 2 fix (control#4): the buffer used to be dropped BEFORE the
        // write ran, so a FAILED save destroyed the only copy of the trail
        // while the message said "try again" — impossible. On failure the
        // steps are restored and recording RESUMES (unless a fresh
        // recording started meanwhile), so ■ STOP REC → SAVE retries with
        // the same trail. recordBuf stays main-confined: the restore runs
        // on the VM's main dispatcher after the withContext hop.
        recordBuf.clear()
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { UnlockGestureStore.save(app, gesture) }.isSuccess
            }
            if (ok) {
                _ui.update {
                    it.copy(
                        recording = false, recordStepCount = 0,
                        lastAction = "Saved \"${gesture.name}\" (${gesture.steps.size} steps) — " +
                            "replay it from Unlock Replay.",
                    )
                }
            } else if (!_ui.value.recording && recordBuf.isEmpty()) {
                recordBuf.addAll(gesture.steps)
                recordLastAtMs = System.currentTimeMillis()
                _ui.update {
                    it.copy(
                        recording = true, recordStepCount = recordBuf.size,
                        lastAction = "Could NOT save \"${gesture.name}\" (storage problem) — " +
                            "recording RESUMED with your ${gesture.steps.size} step(s); " +
                            "press ■ STOP REC and SAVE to retry.",
                    )
                }
            } else {
                _ui.update {
                    it.copy(
                        lastAction = "Could NOT save \"${gesture.name}\" (storage problem) — " +
                            "that trail was lost (a new recording is already running).",
                    )
                }
            }
        }
        return true
    }

    /** Throw the captured steps away (also used after a save). */
    fun discardRecording() {
        recordBuf.clear()
        _ui.update { it.copy(recording = false, recordStepCount = 0) }
    }

    /** v1.23.22: toggle the approximate PIN-pad guide over the feed. */
    fun togglePinGuide() {
        _ui.update { it.copy(pinGuide = !it.pinGuide) }
    }

    /**
     * v1.23.56: LOCAL playback mute for the control session — the owner's
     * clarified rule applied to the one other screen that plays the other
     * phone's sound ("jodi chai kono shobdo dhunbo na shudhu dekhbo"):
     * silence THIS phone's speaker while the feed and the driving keep
     * running. The kid keeps sending; the speaker/earpiece route choice
     * survives; a NEW session always starts audible.
     */
    fun setMuted(muted: Boolean) {
        _ui.update { it.copy(muted = muted) }
        rtClient?.setRemoteAudioMuted(muted)
    }

    /** Append one landed command to the recording (called on send success). */
    private fun recordStep(build: (dtMs: Long) -> RecordedStep) {
        if (!_ui.value.recording) return
        // Round 2 fix (control#3): the buffer is capped at the store's own
        // ceiling LIVE, not only at save time — an owner who leaves REC on
        // through a long session used to grow recordBuf without bound, and
        // the save dialog's "N recorded step(s)" promised steps the save
        // then silently truncated to MAX_STEPS anyway.
        if (recordBuf.size >= UnlockGestureStore.MAX_STEPS) return
        val now = System.currentTimeMillis()
        val dt = (now - recordLastAtMs).coerceIn(40L, UnlockGestureStore.MAX_DT_MS)
        recordLastAtMs = now
        recordBuf.add(build(dt))
        _ui.update { it.copy(recordStepCount = recordBuf.size) }
    }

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
            // v1.25.01 (the correct-PIN round): one-shot backfill of the
            // trails this phone already holds — annotate label-less digit
            // taps from each phone's learned keypad, extend trail names
            // that now carry more digits, and demote degenerate
            // "unlocked" fragments (fingerprint-era) that AUTO-UNLOCK must
            // never type. Owner-side grouping: blank-target trails are
            // owner-recorded and stay untouched. The marker file inside
            // the store makes it run exactly once.
            withContext(Dispatchers.IO) {
                runCatching {
                    UnlockGestureStore.migrateDigitAnnotations(app, includeBlankTargetGroup = false)
                }
            }
        }
    }

    // ------------------------------------------------------------- devices

    private fun loadDevices() {
        viewModelScope.launch {
            val devs = withTimeoutOrNull(10_000L) { app.firestoreRepository.getDevices() }
                ?.getOrDefault(emptyList())
                ?: emptyList()
            val sorted = devs.sortedByDescending { it.lastSeen }
            // Same auto-select rule as the Sender (audit M2): when exactly
            // ONE other phone exists, that is obviously the intended target.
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

    fun refreshDevices() = loadDevices()

    fun pickTarget(deviceId: String) {
        userPickedTarget = true
        _ui.update { it.copy(targetDeviceId = deviceId) }
    }

    // ------------------------------------------------------------- session

    /** Start a control session: create the doc, wake the kid, connect. */
    fun startControl() {
        if (_ui.value.targetDeviceId.isBlank()) return
        if (_ui.value.active) return
        // v1.23.52 (CT-2): this session's target, frozen for its whole
        // lifetime — see [sessionTargetDeviceId].
        sessionTargetDeviceId = _ui.value.targetDeviceId
        pullExpectedTotal = null
        // v1.23.22 hygiene: a leftover unsaved recording from a PREVIOUS
        // session must never silently keep growing into the next one —
        // the save dialog only exists while live, so the trail dies here.
        discardRecording()
        _ui.update {
            it.copy(
                active = true, phase = "connecting", error = false,
                statusText = "Waking the other phone (push 1/${FileTransfer.WAKE_RETRY_MAX_PUSHES}) and connecting directly…",
                frame = null, frameAtMs = 0L, lastAction = "", pullStatus = "", guideDigits = emptyMap(),
                // v1.23.56: every NEW session starts audible — the previous
                // session's mute must not leak into the next one.
                muted = false,
                // v1.23.57 (full audit U-3): the PIN guide too — it is a
                // keyguard-aiming tool, not a persistent preference; a
                // session that starts on an UNLOCKED phone must not open
                // with digit rings painted over the live home screen.
                pinGuide = false,
                // v1.23.64: the display starts at NORMAL brightness (the
                // owner's no-change rule for the kid) — a previous
                // session's DIM must not leak into the next one.
                displayDimmed = false,
                // v1.23.86: a previous session's armed gesture must not
                // eat the first tap of the next one.
                armed = "",
            )
        }
        viewModelScope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid)) {
                _ui.update {
                    it.copy(
                        active = false, phase = "failed", error = true,
                        statusText = "Could not start the control session — network problem. Try again.",
                    )
                }
                return@launch
            }
            // v1.22.25 (audit 2.1): cancelled while the session doc was being
            // created (stopControl found rtClient == null and did nothing) —
            // tear the doc down so the already-sent wake signal dead-ends at
            // the kid instead of waking it into a 45 s timeout.
            if (!_ui.value.active) {
                runCatching { RealtimeSignaling.deleteSession(sid) }
                return@launch
            }
            val phoneAnswered = java.util.concurrent.atomic.AtomicBoolean(false)
            val client = RealtimeClient(app)
            rtClient = client
            liveRtSessionId = sid
            client.start(
                sid, RealtimeService.KIND_CONTROL,
                wakeTimeoutMs = rtWakeBudgetMs(),
                listener = object : RealtimeClient.Listener {
                    override fun onPhase(phase: String, message: String) {
                        if (phase != "connecting") phoneAnswered.set(true)
                        // Round 2 fix (control#2): phases from a client this
                        // VM no longer owns are dropped — in a stop→start gap
                        // the OLD client's late "stopped"/"failed" callback
                        // used to overwrite the NEW session's connecting
                        // state (stale "Session ended" UI over a live wake
                        // loop, and a confused owner could stack a second
                        // client on top of the still-connecting one).
                        if (rtClient !== client) return
                        _ui.update { cur ->
                            when (phase) {
                                "live" -> cur.copy(
                                    phase = "live", active = true, error = false,
                                    statusText = "Live — your taps land on the other phone. " +
                                        "Draw its PIN / pattern on the feed to unlock it. " +
                                        // v1.22.16: the control session now carries the kid's
                                        // microphone (when its app is v1.22.16+ AND its start
                                        // went through the overlay trampoline) — the sound
                                        // plays on THIS phone's loud speaker automatically.
                                        "You also HEAR the phone's surroundings (kid app v1.22.16+; " +
                                        "if silent, update that phone).",
                                ).also {
                                    // v1.23.28: the moment the session is live, the
                                    // GUIDE can already know that phone's real digit
                                    // positions from previously pulled trails.
                                    refreshGuideDigits()
                                }
                                "stopped" -> cur.copy(
                                    active = false, phase = "stopped",
                                    statusText = message.ifBlank { "Session ended." },
                                )
                                "failed" -> cur.copy(
                                    active = false, phase = "failed", error = true,
                                    statusText = message.ifBlank {
                                        "The control session failed."
                                    },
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
                        // v1.23.57 (full audit U-7): serialize decode+publish
                        // through a fair mutex — each frame used to spawn an
                        // INDEPENDENT Default-dispatcher coroutine, and two
                        // decodes could complete out of order, making the
                        // feed jump one frame backwards (visible glitch at
                        // ~2 fps, worse on a slow CPU). The mutex is FIFO,
                        // so publish order == arrival order.
                        viewModelScope.launch(Dispatchers.Default) {
                            frameDecodeMutex.withLock {
                                val bmp = runCatching {
                                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                                }.getOrNull()
                                // v1.25.06: stamp the frame's arrival clock
                                // with the bitmap — the freshness line over
                                // the feed reads this (a near-black stealth
                                // feed must be answerable at a glance).
                                if (bmp != null) _ui.update {
                                    it.copy(frame = bmp, frameAtMs = System.currentTimeMillis())
                                }
                            }
                        }
                    }

                    override fun onVideoTrack(track: org.webrtc.VideoTrack) { /* control has no video track */ }

                    override fun onRtt(roundTripMs: Long) { /* measured on the check, not here */ }

                    override fun onUnlockTotal(count: Int) {
                        // v1.23.52 (UG-6): the kid's pre-stream trail count.
                        // Round 2 fix (control#2): a superseded client does
                        // not speak for the live session's loss verdict.
                        if (rtClient !== client) return
                        pullExpectedTotal = count
                    }

                    override fun onControlAck(seq: Long, outcome: String, detail: String) {
                        // v1.23.28: complete an awaited command first (the
                        // pull ask / a replayed step), then the usual feed.
                        // v1.23.52 (UG-2): a failed ack carries its REASON
                        // into the deferred — the lockq gate (and the pull
                        // verdicts) need "failed:not_locked" / "…:store_corrupt"
                        // specifically, not a bare "failed".
                        pendingAcks.remove(seq)?.complete(
                            if (outcome == "failed" && detail.isNotBlank()) {
                                "failed:$detail"
                            } else outcome
                        )
                        _ui.update { cur ->
                            cur.copy(
                                lastAction = when (outcome) {
                                    "ok" -> "✓ #${seq}: done"
                                    "cancelled" -> "~ #${seq}: interrupted (superseded)"
                                    else -> "✗ #${seq}: $detail"
                                }
                            )
                        }
                    }

                    override fun onUnlockRecords(gesture: UnlockGesture) {
                        // Round 2 fix (control#2): a trail arriving from a
                        // superseded client belongs to a session that already
                        // ended — importing it here would tag it with THIS
                        // session's frozen target (the CT-2 mis-tag race).
                        if (rtClient !== client) return
                        // v1.23.28 IN-SESSION PULL: one COMPLETE trail the
                        // other phone just streamed. Import it tagged with
                        // the phone it came from (the GUIDE overlay and the
                        // best-trail pick are per-phone), skipping ids we
                        // already hold.
                        if (!pullKnownIds.add(gesture.id)) return
                        // v1.23.52 (CT-2): the SESSION's target, not the
                        // picker's current value.
                        val target = sessionTargetDeviceId.ifBlank { _ui.value.targetDeviceId }
                        // v1.23.33 (audit M-24): this callback lands on a
                        // WEBRTC thread — the save hops to IO and the
                        // import counter only counts real writes.
                        viewModelScope.launch(Dispatchers.IO) {
                            // v1.25.01: savePulled stamps the source phone
                            // AND annotates label-less digit taps from the
                            // keypad geometry already learned for THAT
                            // phone — a gap-free digit run in the list even
                            // when the kid's ROM hides some labels.
                            val ok = runCatching {
                                UnlockGestureStore.savePulled(app, gesture, target)
                            }.isSuccess
                            if (!ok) pullKnownIds.remove(gesture.id)
                            else pullImported.incrementAndGet()
                        }
                        refreshGuideDigits()
                        _ui.update {
                            it.copy(
                                pullStatus = "${pullImported.get()} trail(s) arrived — " +
                                    "digits ${UnlockGestureStore.digitsHint(gesture.steps)}",
                            )
                        }
                    }
                },
            )
            rtWakeRetryLoop(sid) { phoneAnswered.get() }
        }
    }

    fun stopControl() {
        // v1.23.22: ending the session kills any unsaved recording —
        // the save dialog cannot be reached after this.
        discardRecording()
        // v1.23.47 (full-project audit F-21): complete("cancelled"), never
        // cancel() — the L-28 fix UnlockReplayViewModel has carried since
        // v1.23.33, un-ported here. cancel() KILLS the coroutine awaiting
        // the ack (the CancellationException propagates out of
        // ack.await()), so a mid-replay coroutine died between its own
        // pendingAcks.remove and its UI update instead of observing the
        // stop; "cancelled" is a VALUE the await already knows how to
        // read (the replay loop counts it as "superseded still landed").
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
        _ui.update {
            it.copy(
                active = false, phase = "stopped", statusText = "Session ended.",
                pulling = false,
            )
        }
    }

    override fun onCleared() {
        // Audit A pattern: byOwner=true writes status=stop so the KID tears
        // down NOW (display lock-back included) instead of burning its
        // 10-minute cap with the screen lit.
        // Round 2 fix (control#2): retire-then-stop — see stopControl.
        val c = rtClient
        rtClient = null
        c?.stop(byOwner = true)
        super.onCleared()
    }

    // ------------------------------------------------------------ commands

    fun setMode(mode: String) {
        _ui.update { it.copy(mode = mode) }
    }

    /**
     * v1.23.86 (advanced touch): arm (or disarm) the one-shot gesture for
     * the NEXT tap on the feed. Arming always switches to TOUCH mode —
     * the armed gesture fires from the tap detector, which only runs
     * there (a DRAW-mode drag stays a full stroke either way).
     */
    fun armGesture(g: String) {
        _ui.update {
            val next = if (it.armed == g) "" else g
            it.copy(armed = next, mode = "touch")
        }
    }

    /**
     * v1.23.86: the feed's tap, routed through the armed gesture (if
     * any). Firing consumes the arm — one chip press = one gesture, then
     * plain taps again.
     */
    fun tapArmed(nx: Double, ny: Double) {
        when (_ui.value.armed) {
            "long" -> {
                _ui.update { it.copy(armed = "") }
                sendLong(nx, ny)
            }
            "dtap" -> {
                _ui.update { it.copy(armed = "") }
                sendDtap(nx, ny)
            }
            "pinch_out" -> {
                _ui.update { it.copy(armed = "") }
                sendPinch(nx, ny, spread = true)
            }
            "pinch_in" -> {
                _ui.update { it.copy(armed = "") }
                sendPinch(nx, ny, spread = false)
            }
            else -> sendTap(nx, ny)
        }
    }

    /**
     * Round 2 fix (control#1): while a PULL UNLOCK / AUTO-UNLOCK job is
     * typing over this session, every owner INPUT command is refused. The
     * control protocol CANCELS the in-flight gesture the moment a newer
     * command arrives, so a mid-replay tap chopped the replayed pattern
     * stroke in half and landed garbage on the keyguard (a burned
     * wrong-attempt) while the job ground on for seconds — the owner's
     * finger was effectively dead for that whole window. Display-only
     * commands (DIM / LIGHT) and END SESSION stay available; the honest
     * abort for a stuck replay is END SESSION, not a competing tap.
     */
    private fun replayJobOwnsInput(): Boolean {
        if (!_ui.value.pulling) return false
        _ui.update {
            it.copy(
                lastAction = "Replay in progress — your input is paused until it " +
                    "finishes (END SESSION aborts).",
            )
        }
        return true
    }

    /** TOUCH mode tap. nx/ny are normalized 0..1 against the feed. */
    fun sendTap(nx: Double, ny: Double) {
        if (replayJobOwnsInput()) return // Round 2 fix (control#1)
        val c = rtClient ?: return
        if (c.sendControl(ControlProtocol.tapJson(nextSeq(), nx, ny))) {
            recordStep { dt -> RecordedStep("tap", nx = nx, ny = ny, dtMs = dt) }
        } else {
            noteNotLive()
        }
    }

    /** TOUCH mode drag — one straight stroke from start to end. */
    fun sendSwipe(nx1: Double, ny1: Double, nx2: Double, ny2: Double, durationMs: Long) {
        if (replayJobOwnsInput()) return // Round 2 fix (control#1)
        val c = rtClient ?: return
        if (c.sendControl(ControlProtocol.swipeJson(nextSeq(), nx1, ny1, nx2, ny2, durationMs))) {
            recordStep { dt ->
                RecordedStep("swipe", nx = nx1, ny = ny1, nx2 = nx2, ny2 = ny2,
                    durMs = durationMs, dtMs = dt)
            }
        } else {
            noteNotLive()
        }
    }

    /** DRAW mode stroke — the whole trail (pattern / PIN / signature). */
    fun sendPath(points: List<Pair<Double, Double>>, durationMs: Long) {
        if (replayJobOwnsInput()) return // Round 2 fix (control#1)
        if (points.size < ControlProtocol.MIN_PATH_POINTS) return
        val c = rtClient ?: return
        val pts = points.take(ControlProtocol.MAX_PATH_POINTS)
            .map { ControlProtocol.Pt(it.first, it.second) }
        if (c.sendControl(ControlProtocol.pathJson(nextSeq(), pts, durationMs))) {
            recordStep { dt ->
                RecordedStep("path", points = pts.map { it.nx to it.ny },
                    durMs = durationMs, dtMs = dt)
            }
        } else {
            noteNotLive()
        }
    }

    /** Quick navigation key: home | back | recents | notifs | lock. */
    fun sendKey(action: String) {
        if (replayJobOwnsInput()) return // Round 2 fix (control#1)
        val c = rtClient ?: return
        if (c.sendControl(ControlProtocol.keyJson(nextSeq(), action))) {
            recordStep { dt -> RecordedStep("key", action = action, dtMs = dt) }
        } else {
            noteNotLive()
        }
    }

    /**
     * v1.23.86 (advanced touch): a LONG-PRESS at (nx, ny) — hold an app
     * icon for its menu, start a text selection, drag-and-drop's first
     * half. Also fires NATIVELY from a held finger on the feed.
     */
    fun sendLong(nx: Double, ny: Double, holdMs: Long = ControlProtocol.DEFAULT_LONG_MS) {
        if (replayJobOwnsInput()) return // Round 2 fix (control#1)
        val c = rtClient ?: return
        if (c.sendControl(ControlProtocol.longJson(nextSeq(), nx, ny, holdMs))) {
            recordStep { dt ->
                RecordedStep("long", nx = nx, ny = ny, durMs = holdMs, dtMs = dt)
            }
        } else {
            noteNotLive()
        }
    }

    /**
     * v1.23.86 (advanced touch): a DOUBLE TAP at (nx, ny) — zoom into a
     * map / photo, select a word. Both presses ride ONE command, so the
     * phone sees them inside the system's double-tap window no matter
     * how slow the link is.
     */
    fun sendDtap(nx: Double, ny: Double) {
        if (replayJobOwnsInput()) return // Round 2 fix (control#1)
        val c = rtClient ?: return
        if (c.sendControl(ControlProtocol.dtapJson(nextSeq(), nx, ny))) {
            recordStep { dt -> RecordedStep("dtap", nx = nx, ny = ny, dtMs = dt) }
        } else {
            noteNotLive()
        }
    }

    /**
     * v1.23.86 (advanced touch): a two-finger PINCH centered on the
     * tapped point — [spread]=true zooms IN (fingers apart), false zooms
     * OUT. Works in maps, photos, the browser, any zoomable UI.
     */
    fun sendPinch(nx: Double, ny: Double, spread: Boolean) {
        if (replayJobOwnsInput()) return // Round 2 fix (control#1)
        val c = rtClient ?: return
        if (c.sendControl(ControlProtocol.pinchJson(nextSeq(), nx, ny, spread))) {
            recordStep { dt ->
                RecordedStep(
                    "pinch", nx = nx, ny = ny,
                    action = if (spread) "out" else "in",
                    durMs = ControlProtocol.DEFAULT_PINCH_MS, dtMs = dt,
                )
            }
        } else {
            noteNotLive()
        }
    }

    /**
     * v1.23.64 — the owner's DIM button ("ami chaile alo kome jabe
     * button chaple"): the other phone's display drops to the
     * near-black stealth treatment (the pre-v1.23.64 session default)
     * while the feed and the driving keep working underneath.
     * [lightScreenNow] is the way back; ending the session also resets
     * it.
     */
    fun dimScreenNow() {
        val c = rtClient ?: return
        // Round 2 fix (control#5): the DIM mirror flips only on the kid's
        // OK ack — it used to flip on mere send success, so a refused dim
        // left the toolbar offering LIGHT (un-dim) over a phone that never
        // dimmed. Same treatment for LIGHT and the post-unlock brighten
        // (the kid answers ctl_fail when no control session owns the
        // display — that answer is the truth, the send is not).
        viewModelScope.launch {
            val seq = nextSeq()
            val ack = CompletableDeferred<String>()
            pendingAcks[seq] = ack
            val sent = c.sendControl(ControlProtocol.keyJson(seq, "dim"))
            val out = if (sent) withTimeoutOrNull(stepAckTimeoutMs) { ack.await() } else null
            pendingAcks.remove(seq)
            if (out == "ok") {
                _ui.update { it.copy(displayDimmed = true) }
            } else {
                _ui.update {
                    it.copy(
                        lastAction = if (!sent) {
                            "Not connected yet — the DIM was NOT sent."
                        } else {
                            "DIM not confirmed by the other phone ($out) — the display state is unchanged."
                        },
                    )
                }
            }
        }
    }

    /**
     * v1.23.64 — the owner's LIGHT button: back to normal brightness
     * (the same "bright" key AUTO-UNLOCK sends at the end of its
     * replay).
     */
    fun lightScreenNow() {
        val c = rtClient ?: return
        // Round 2 fix (control#5): ack-gated mirror — see dimScreenNow.
        viewModelScope.launch {
            val seq = nextSeq()
            val ack = CompletableDeferred<String>()
            pendingAcks[seq] = ack
            val sent = c.sendControl(ControlProtocol.keyJson(seq, "bright"))
            val out = if (sent) withTimeoutOrNull(stepAckTimeoutMs) { ack.await() } else null
            pendingAcks.remove(seq)
            if (out == "ok") {
                _ui.update { it.copy(displayDimmed = false) }
            } else {
                _ui.update {
                    it.copy(
                        lastAction = if (!sent) {
                            "Not connected yet — the LIGHT was NOT sent."
                        } else {
                            "LIGHT not confirmed by the other phone ($out) — the display state is unchanged."
                        },
                    )
                }
            }
        }
    }

    private fun noteNotLive() {
        _ui.update {
            it.copy(lastAction = "Not connected yet — the tap was NOT sent.")
        }
    }

    // ------------------------------------------------- v1.23.28 pull & unlock

    /** The kid may stream up to 20 trails x several chunks — be patient. */
    private val pullAckTimeoutMs = 45_000L

    /** One replayed step must ack within this or it counts as slow. */
    private val stepAckTimeoutMs = 3_000L

    /** A beat after LIVE before the first command (the kid settles). */
    private val settleMs = 800L

    /**
     * v1.23.52 (realtime audit CT-2): the target THIS session was started
     * against — captured at startControl and used by every import / pick /
     * AUTO-UNLOCK decision afterwards. Reading _ui.value.targetDeviceId at
     * ARRIVAL time meant a mid-pull target switch (or a stale read racing
     * the picker) imported phone-A's trails tagged as phone-B's — the
     * GUIDE overlay and one-press PULL UNLOCK then replayed B's positions
     * onto A's keyguard: wrong digits, burned attempts.
     */
    private val frameDecodeMutex = Mutex()

    @Volatile private var sessionTargetDeviceId: String = ""

    /**
     * v1.23.52 (UG-6): the trail count the kid announced for the CURRENT
     * pull ("ugtotal:{n}", null = old kid that does not send it). The
     * verdict compares it against the imported count.
     */
    @Volatile private var pullExpectedTotal: Int? = null

    /**
     * v1.23.52 (UG-2 + UG-8): the pre-replay keyguard gate — one lockq
     * round-trip; "failed:not_locked" blocks the replay (the digits would
     * land in whatever app is open), everything else (Ok, timeout, old
     * kid's bad_message) proceeds. Returns true when the replay may run.
     */
    private suspend fun keyguardGate(c: RealtimeClient): Boolean {
        val seq = nextSeq()
        val ack = CompletableDeferred<String>()
        pendingAcks[seq] = ack
        val sent = c.sendControl(ControlProtocol.lockqJson(seq))
        val outcome = if (sent) withTimeoutOrNull(2_000L) { ack.await() } else null
        pendingAcks.remove(seq)
        if (outcome == "failed:not_locked") {
            _ui.update {
                it.copy(
                    pullStatus = "That phone is NOT on its lock screen — its keyguard " +
                        "is already unlocked (Smart Lock, or it was never locked). " +
                        "An unlock trail would type its digits into whatever app is " +
                        "open. Lock the phone first (the lock key in the toolbar), " +
                        "then pull again.",
                )
            }
            return false
        }
        return true
    }

    /**
     * v1.23.28 PULL UNLOCK — the red-circle button the owner asked for:
     * one press, over the LIVE session (no second connection), that
     *   1. asks the other phone for the unlock trails its own lock
     *      screen recorded (ugpull — the holder's REAL presses, digits
     *      named, positions and pacing exact),
     *   2. imports every trail that arrives (tagged with that phone, so
     *      GUIDE learns its real digit positions),
     *   3. picks the best trail (newest proven "unlocked" one) and
     *      replays it step by step, each ack-gated — so with the phone
     *      sitting on its lock screen this one press unlocks it.
     * v1.23.31: the replay + the closing brighten now live in the shared
     * helpers ([replayTrail] / [brightenAfterUnlock]) — the same closing
     * "screen comes back from black" treatment AUTO-UNLOCK gives.
     * The live feed stays the judge: home screen appearing = unlocked.
     */
    fun pullAndUnlock() {
        val c = rtClient ?: return
        if (_ui.value.phase != "live" || _ui.value.pulling) return
        _ui.update {
            it.copy(
                pulling = true,
                pullStatus = "Asking that phone for its recorded unlock trails…",
            )
        }
        viewModelScope.launch {
            try {
                // Ids already held, BEFORE the kid can start streaming.
                pullKnownIds.clear()
                pullImported.set(0)
                withContext(Dispatchers.IO) {
                    pullKnownIds.addAll(UnlockGestureStore.list(app).map { it.id })
                }

                // ---- 1. the ask
                delay(settleMs)
                val seq = nextSeq()
                val ack = CompletableDeferred<String>()
                pendingAcks[seq] = ack
                val sent = c.sendControl(ControlProtocol.ugpullJson(seq))
                val outcome = if (sent) withTimeoutOrNull(pullAckTimeoutMs) { ack.await() } else null
                pendingAcks.remove(seq)

                if (!sent) {
                    _ui.update {
                        it.copy(pullStatus = "The pull could not be sent — the channel closed. Try again.")
                    }
                    return@launch
                }
                if (outcome != "ok" && pullImported.get() == 0) {
                    _ui.update {
                        it.copy(
                            // v1.23.52 (UG-14): store_corrupt gets its own
                            // honest text — "refused" was hiding data loss.
                            pullStatus = if (outcome == null) {
                                "That phone never finished answering (very slow link) — nothing arrived. Try again."
                            } else if (outcome == "failed:store_corrupt") {
                                "That phone's saved trails are UNREADABLE — its Keystore key " +
                                    "was lost (factory reset / credential clear). Re-link that " +
                                    "phone and let its holder unlock once to record fresh trails."
                            } else {
                                "That phone refused the pull ($outcome). If it runs an app older than v1.23.27, update it first."
                            },
                        )
                    }
                    return@launch
                }

                // ---- 2. pick the best trail THIS phone holds for THAT phone
                // v1.23.33 (audit L-26): import quiescence. The pull ACK can
                // arrive BEFORE the last ugrec chunk has been assembled and
                // saved (the ack rides the reliable lane, chunks may trail on
                // the lossy one) — picking immediately then replayed a STALE
                // stored trail while the fresh one was still landing. Wait
                // for the import counter to stop moving first.
                // v1.23.52 (CT-2): the SESSION's frozen target.
                val target = sessionTargetDeviceId.ifBlank { _ui.value.targetDeviceId }
                var lastImported = pullImported.get()
                for (i in 0 until 12) { // up to ~2.4 s of quiet
                    delay(200L)
                    val nowImported = pullImported.get()
                    if (nowImported == lastImported) break
                    lastImported = nowImported
                }
                // v1.23.52 (UG-6): the honest verdict count — AFTER the
                // ladder, so trails that landed during the quiet window are
                // counted (the pre-ladder snapshot was always a low count).
                val got = pullImported.get()
                val trails = withContext(Dispatchers.IO) {
                    UnlockGestureStore.list(app).filter { it.targetDeviceId == target }
                }
                refreshGuideDigits()
                val best = UnlockGestureStore.bestUnlockTrail(trails)
                if (best == null || best.steps.isEmpty()) {
                    // v1.25.01: distinguish "nothing recorded" from "only
                    // degenerate fragments" (fingerprint-era partials the
                    // replayShaped gate refuses to type).
                    _ui.update {
                        it.copy(
                            pullStatus = if (trails.isNotEmpty()) {
                                "${trails.size} trail(s) arrived, but NONE is a usable unlock — " +
                                    "all are too short to be the PIN (that phone was unlocked " +
                                    "by fingerprint / smart lock, not by those digits — shown " +
                                    "as \"partial\"). Update that phone to v1.25.01+, let its " +
                                    "holder unlock once WITH the PIN, then pull again."
                            } else {
                                "That phone has no recorded unlock trails yet — nothing " +
                                    "to replay. It records them automatically whenever its holder " +
                                    "unlocks with a PIN (v1.23.27+) or a pattern (v1.23.29+, " +
                                    "AOSP-style pads); update that phone and let its holder unlock " +
                                    "once."
                            },
                        )
                    }
                    return@launch
                }

                // ---- 3. replay it over this live session, ack-gated,
                //     then bring the screen back from black.
                // v1.23.52 (UG-2): the keyguard gate first — see
                // [keyguardGate].
                if (!keyguardGate(c)) return@launch
                _ui.update {
                    it.copy(pullStatus = "Replaying ${trailLabel(best)} — step 0/${best.steps.size}…")
                }
                val counts = replayTrail(c, best)
                val done = minOf(best.steps.size, counts.ok + counts.failed + counts.slow + counts.aborted)
                val label = trailLabel(best)
                // v1.23.52 (UG-6): the kid's announced count vs what actually
                // assembled — an honest incomplete verdict over silent loss.
                // v1.23.70 (audit #24): the final status is written BEFORE
                // brightenAfterUnlock — the brighten's refused-warning APPENDS
                // to pullStatus, and the old order let this whole-block
                // update overwrite it a moment later (the warning vanished).
                val expected = pullExpectedTotal
                val lossNote = if (expected != null && expected > got) {
                    " WARNING: that phone holds $expected trail(s) but only $got " +
                        "arrived complete — some were lost in transit. PULL AGAIN " +
                        "to fetch the rest."
                } else ""
                _ui.update {
                    it.copy(
                        pullStatus = "Pulled ${if (got > 0) "$got new trail(s); " else ""}" +
                            "replayed $label — $done/${best.steps.size} steps sent " +
                            "(${counts.ok} ok, ${counts.failed} failed, ${counts.slow} slow" +
                            (if (counts.aborted > 0) ", ${counts.aborted} aborted" else "") + "). " +
                            lossNote +
                            "WATCH THE FEED: home screen = unlocked; still black = it did not " +
                            "unlock (wrong trail or the PIN changed).",
                    )
                }
                // v1.23.70 (audit #24): AFTER the final status — its
                // "(screen brighten refused: ...)" append now survives.
                brightenAfterUnlock(c)
            } finally {
                _ui.update { it.copy(pulling = false) }
            }
        }
    }

    /**
     * v1.23.31 AUTO-UNLOCK — the owner's one-press flow, exactly as asked:
     * control open, the phone sits on its lock screen with the display
     * near-black; ONE press and the app itself types the correct PIN /
     * draws the pattern (the newest PROVEN trail for that phone), then
     * the screen "comes back from black" at normal brightness so the
     * unlocked phone is visible in the feed.
     *
     * Fast path first: a trail this phone already holds is replayed with
     * no pull round-trip. When NOTHING is held yet, it falls back to the
     * v1.23.28 pull (that phone may hold trails we never imported) and
     * then replays — the whole flow stays one press.
     */
    fun autoUnlock() {
        val c = rtClient ?: return
        if (_ui.value.phase != "live" || _ui.value.pulling) return
        _ui.update {
            it.copy(
                pulling = true,
                pullStatus = "AUTO-UNLOCK: opening that phone's saved unlock trail…",
            )
        }
        viewModelScope.launch {
            try {
                // v1.23.52 (CT-2): the SESSION's frozen target.
                val target = sessionTargetDeviceId.ifBlank { _ui.value.targetDeviceId }
                var trails = withContext(Dispatchers.IO) {
                    UnlockGestureStore.list(app).filter { it.targetDeviceId == target }
                }
                var best = UnlockGestureStore.bestUnlockTrail(trails)

                if (best == null || best.steps.isEmpty()) {
                    // Nothing held — pull once (still one press), then re-pick.
                    pullKnownIds.clear()
                    pullImported.set(0)
                    withContext(Dispatchers.IO) { pullKnownIds.addAll(trails.map { it.id }) }
                    _ui.update {
                        it.copy(
                            pullStatus = "AUTO-UNLOCK: no saved trail on this phone yet — " +
                                "pulling from that phone…",
                        )
                    }
                    delay(settleMs)
                    val seq = nextSeq()
                    val ack = CompletableDeferred<String>()
                    pendingAcks[seq] = ack
                    val sent = c.sendControl(ControlProtocol.ugpullJson(seq))
                    if (sent) withTimeoutOrNull(pullAckTimeoutMs) { ack.await() }
                    pendingAcks.remove(seq)
                    // v1.23.52 (UG-5, the L-26 quiescence ladder the pull-
                    // unlock path has had since v1.23.33): the ack can beat
                    // the last chunks off the lossy lane, and the import
                    // writes are async — re-listing IMMEDIATELY used to miss
                    // every trail of this very pull (the fallback then said
                    // "NO recorded unlock trail" on a phone full of them).
                    var lastImported = pullImported.get()
                    for (i in 0 until 12) { // up to ~2.4 s of quiet
                        delay(200L)
                        val nowImported = pullImported.get()
                        if (nowImported == lastImported) break
                        lastImported = nowImported
                    }
                    trails = withContext(Dispatchers.IO) {
                        UnlockGestureStore.list(app).filter { it.targetDeviceId == target }
                    }
                    refreshGuideDigits()
                    best = UnlockGestureStore.bestUnlockTrail(trails)
                }

                val trail = best
                if (trail == null || trail.steps.isEmpty()) {
                    // v1.25.01: two honest cases — truly nothing recorded,
                    // or only degenerate fragments (fingerprint-era
                    // "partial" trails too short to type as a PIN; the
                    // replayShaped gate refuses to type garbage and burn
                    // that phone's failed-attempt counter).
                    val held = withContext(Dispatchers.IO) {
                        UnlockGestureStore.list(app).count { it.targetDeviceId == target }
                    }
                    _ui.update {
                        it.copy(
                            pullStatus = if (held > 0) {
                                "AUTO-UNLOCK: that phone holds $held trail(s) but NONE is a " +
                                    "usable unlock — they are too short to be the PIN (the " +
                                    "phone was unlocked by fingerprint / smart lock, not by " +
                                    "those digits — shown as \"partial\"). Update that phone " +
                                    "to v1.25.01+, let its holder unlock ONCE with the PIN " +
                                    "itself, then PULL again: the full trail will arrive and " +
                                    "this button will use it."
                            } else {
                                "AUTO-UNLOCK: that phone has NO recorded unlock trail " +
                                    "yet — nothing to type. It records one automatically the first " +
                                    "time its holder unlocks with a PIN (v1.23.27+) or a pattern " +
                                    "(v1.23.29+); update that phone and let its holder unlock once, " +
                                    "then this button works forever."
                            },
                        )
                    }
                    return@launch
                }

                // Replay the proven trail, then bring the screen back.
                // v1.23.52 (UG-2): the keyguard gate first — see
                // [keyguardGate].
                if (!keyguardGate(c)) return@launch
                _ui.update {
                    it.copy(
                        pullStatus = "AUTO-UNLOCK: typing ${trailLabel(trail)} — " +
                            "step 0/${trail.steps.size}…",
                    )
                }
                val counts = replayTrail(c, trail)
                // v1.23.70 (audit #24 — TWO bugs in one line): the status is
                // written FIRST (the brighten's refused-warning append must
                // survive, not be overwritten a beat later), and the broken
                // "$counts.ok} ok" interpolation — which printed the raw
                // object ("TrailCounts@...") into the AUTO-UNLOCK status —
                // is now "${counts.ok} ok".
                _ui.update {
                    it.copy(
                        pullStatus = "AUTO-UNLOCK: sent ${trailLabel(trail)} " +
                            "(${counts.ok + counts.failed + counts.slow + counts.aborted}/${trail.steps.size} steps — " +
                            "${counts.ok} ok, ${counts.failed} failed, ${counts.slow} slow" +
                            (if (counts.aborted > 0) ", ${counts.aborted} aborted" else "") + ") and brought the " +
                            "screen back to normal brightness. WATCH THE FEED: home screen = " +
                            "unlocked; still the lock screen = the trail is stale (the PIN " +
                            "changed) — pull again after its holder unlocks once more.",
                    )
                }
                brightenAfterUnlock(c)
            } finally {
                _ui.update { it.copy(pulling = false) }
            }
        }
    }

    /** The display label of a trail in the progress lines. */
    private fun trailLabel(best: UnlockGesture): String {
        val digits = UnlockGestureStore.digitsHint(best.steps)
        return "\"${best.name}\"" + if (digits.isNotBlank()) " (digits $digits)" else ""
    }

    /** v1.23.52 (CT-1): the replay verdict — aborted counted separately. */
    data class TrailCounts(
        val ok: Int,
        val failed: Int,
        val slow: Int,
        /** v1.23.52 (UG-7/CT-1): 'cancelled' acks — a newer gesture
         *  superseding mid-sequence is normal, but the OWNER's stop
         *  force-completes pending acks with the same word and NOTHING
         *  landed. Never counted as ok anymore. */
        val aborted: Int,
    )

    /**
     * v1.23.31: the shared ack-gated replay of one trail (PULL UNLOCK and
     * AUTO-UNLOCK both run exactly this). Returns the four counts.
     */
    private suspend fun replayTrail(
        c: RealtimeClient,
        best: UnlockGesture,
    ): TrailCounts {
        var okCount = 0
        var failCount = 0
        var slowCount = 0
        var abortCount = 0
        // v1.23.52 (UG-8): 3 consecutive failed/no-ack steps = the kid is
        // refusing (display_off / not_locked) or the channel is dead —
        // grinding through the remaining steps kept the owner watching a
        // "replaying" bar for minutes with every step failing. Abort with
        // an honest note instead.
        var consecutiveBad = 0
        val label = trailLabel(best)
        for ((i, step) in best.steps.withIndex()) {
            if (!_ui.value.active) break
            delay(step.dtMs.coerceIn(UnlockGestureStore.MIN_DT_MS, UnlockGestureStore.MAX_DT_MS))
            if (!_ui.value.active) break
            val s2 = nextSeq()
            val a2 = CompletableDeferred<String>()
            pendingAcks[s2] = a2
            val sentOk = c.sendControl(ControlProtocol.commandForStep(s2, step))
            val out2 = if (sentOk) withTimeoutOrNull(stepAckTimeoutMs) { a2.await() } else null
            pendingAcks.remove(s2)
            when {
                !sentOk -> {
                    // v1.23.33 (audit M-20): the channel is DEAD — STOP the
                    // replay. The old loop ground through every remaining
                    // step with the button disabled; the UnlockReplay engine
                    // has always broken here (the two engines had drifted —
                    // M-20 is exactly that drift).
                    failCount += best.steps.size - i
                    break
                }
                out2 == null -> {
                    slowCount++
                    if (++consecutiveBad >= 3) {
                        _ui.update {
                            it.copy(pullStatus = "Replaying $label — aborted at step ${i + 1}: " +
                                "3 steps in a row got no answer (the channel died or the " +
                                "kid refuses). The unlock did NOT complete — watch the feed.")
                        }
                        break
                    }
                }
                out2 == "ok" -> { okCount++; consecutiveBad = 0 }
                // v1.23.52 (UG-7/CT-1): superseded is NOT ok — count it
                // honestly as aborted.
                out2 == "cancelled" -> { abortCount++; consecutiveBad = 0 }
                else -> {
                    failCount++
                    if (++consecutiveBad >= 3) {
                        _ui.update {
                            it.copy(pullStatus = "Replaying $label — aborted at step ${i + 1}: " +
                                "3 steps in a row failed ($out2). The unlock did NOT " +
                                "complete — watch the feed.")
                        }
                        break
                    }
                }
            }
            _ui.update {
                it.copy(pullStatus = "Replaying $label — step ${i + 1}/${best.steps.size}…")
            }
        }
        return TrailCounts(okCount, failCount, slowCount, abortCount)
    }

    /**
     * v1.23.31: the closing "screen comes back from black" — after the
     * replay the kid drops its near-black overlay and lights the display
     * at normal brightness (the "bright" key). Best-effort: a refused or
     * slow brighten never fails the unlock itself.
     */
    private suspend fun brightenAfterUnlock(c: RealtimeClient) {
        // Let the unlock animation settle before the panel lights up.
        delay(800L)
        if (!_ui.value.active) return
        val bs = nextSeq()
        val ba = CompletableDeferred<String>()
        pendingAcks[bs] = ba
        val sent = c.sendControl(ControlProtocol.keyJson(bs, "bright"))
        val out = if (sent) withTimeoutOrNull(stepAckTimeoutMs) { ba.await() } else null
        pendingAcks.remove(bs)
        // v1.23.64: the brighten also clears this VM's DIM mirror — the
        // owner's LIGHT state and AUTO-UNLOCK's closing step agree.
        // Round 2 fix (control#5): the mirror clears only on the kid's OK
        // ack — it used to clear on mere send success, so a refused
        // brighten left the toolbar showing DIM (stealth) over a phone
        // that was still near-black (and the refused-warning appended a
        // beat later contradicted the button).
        if (out == "ok") _ui.update { it.copy(displayDimmed = false) }
        if (out != null && out != "ok") {
            _ui.update {
                it.copy(pullStatus = it.pullStatus + " (screen brighten refused: $out)")
            }
        }
    }

    /**
     * v1.23.28: rebuild the GUIDE's real digit map from everything this
     * phone holds for the CURRENT target (pulled just now or earlier).
     */
    private fun refreshGuideDigits() {
        val target = _ui.value.targetDeviceId
        if (target.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val trails = UnlockGestureStore.list(app).filter { it.targetDeviceId == target }
            val map = UnlockGestureStore.digitPositions(trails)
            _ui.update { it.copy(guideDigits = map) }
        }
    }

    // ------------------------------------------------------------- plumbing

    /** Fresh short session id (no dashes — friendly to Firestore doc ids). */
    private fun newRtSessionId(): String =
        java.util.UUID.randomUUID().toString().replace("-", "").take(20)

    /** Create the signaling doc + wake the kid. False = cannot even start.
     *  v1.23.33 (audit M-27): the shared RealtimeSignaling.setupWake —
     *  this used to be a private drift-prone copy of the Sender's. */
    private suspend fun rtSetupOk(sessionId: String): Boolean =
        RealtimeSignaling.setupWake(
            sessionId = sessionId,
            kind = RealtimeService.KIND_CONTROL,
            targetDeviceId = _ui.value.targetDeviceId,
            wakeTitle = "Screen control session",
            wakeType = SignalType.rt_control,
        ) { title, message, type, target ->
            app.firestoreRepository.sendSignal(
                title = title,
                message = message,
                type = type,
                targetDeviceId = target,
            )
        }

    /**
     * v1.23.33 (audit L-32): the wake loop's OWN session token. The loop used
     * to check the SHARED `_ui.value.active` flag — a stop→start race let the
     * OLD session's loop keep pushing wakes for the NEW session. The loop now
     * stops unless ITS session is still the live one.
     */
    @Volatile private var liveRtSessionId: String? = null

    /**
     * The cold-wake retry loop (same pattern as the Sender's rt_* sessions):
     * a deeply frozen phone can take minutes to deliver the FIRST push, and
     * each fresh push is another chance to be the one that lands while
     * fresh. Stops the moment the phone answers (offer seen / ended).
     */
    private suspend fun rtWakeRetryLoop(sessionId: String, answered: () -> Boolean) {
        // v1.23.70 (audit #24): the target is FROZEN at loop start. The old
        // read at push time picked up a mid-session device-picker change —
        // every retry push after that went to the WRONG phone (the session
        // was with A; the pushes woke B), and A's answer never came while
        // B's phone lit up for nothing. The session's own frozen target
        // (CT-2) is the truth; the picker value is only the pre-session
        // fallback, exactly as every other in-session decision reads it.
        val target = sessionTargetDeviceId.ifBlank { _ui.value.targetDeviceId }
        var pushes = 1
        while (pushes < FileTransfer.WAKE_RETRY_MAX_PUSHES) {
            delay(FileTransfer.WAKE_RETRY_INTERVAL_MS)
            if (answered()) return
            // v1.23.33 (audit L-32): session-scoped, not the shared flag.
            if (liveRtSessionId != sessionId) return
            pushes++
            val sent = withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Screen control session (wake retry)",
                    message = sessionId,
                    type = SignalType.rt_control,
                    targetDeviceId = target,
                )
            }
            if (sent?.isSuccess != true) continue
            _ui.update {
                it.copy(
                    statusText = "Still waking the other phone — push $pushes/" +
                        "${FileTransfer.WAKE_RETRY_MAX_PUSHES} sent (a deeply sleeping phone " +
                        "can take a couple of minutes; this keeps trying)…"
                )
            }
        }
    }

    /** Total no-answer budget: last push + the standard response window. */
    private fun rtWakeBudgetMs(): Long =
        (FileTransfer.WAKE_RETRY_MAX_PUSHES - 1) * FileTransfer.WAKE_RETRY_INTERVAL_MS +
            Realtime.RT_CHECK_TIMEOUT_MS
}
