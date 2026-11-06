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
import com.signal.receiver.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
     */
    fun stopRecording() {
        _ui.update { it.copy(recording = false) }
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
        UnlockGestureStore.save(app, gesture)
        recordBuf.clear()
        _ui.update {
            it.copy(
                recording = false, recordStepCount = 0,
                lastAction = "Saved \"${gesture.name}\" (${gesture.steps.size} steps) — " +
                    "replay it from Unlock Replay.",
            )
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

    /** Append one landed command to the recording (called on send success). */
    private fun recordStep(build: (dtMs: Long) -> RecordedStep) {
        if (!_ui.value.recording) return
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
        // v1.23.22 hygiene: a leftover unsaved recording from a PREVIOUS
        // session must never silently keep growing into the next one —
        // the save dialog only exists while live, so the trail dies here.
        discardRecording()
        _ui.update {
            it.copy(
                active = true, phase = "connecting", error = false,
                statusText = "Waking the other phone (push 1/${Constants.WAKE_RETRY_MAX_PUSHES}) and connecting directly…",
                frame = null, lastAction = "",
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
            client.start(
                sid, RealtimeService.KIND_CONTROL,
                wakeTimeoutMs = rtWakeBudgetMs(),
                listener = object : RealtimeClient.Listener {
                    override fun onPhase(phase: String, message: String) {
                        if (phase != "connecting") phoneAnswered.set(true)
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
                                )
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
                        viewModelScope.launch(Dispatchers.Default) {
                            val bmp = runCatching {
                                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                            }.getOrNull()
                            if (bmp != null) _ui.update { it.copy(frame = bmp) }
                        }
                    }

                    override fun onVideoTrack(track: org.webrtc.VideoTrack) { /* control has no video track */ }

                    override fun onRtt(roundTripMs: Long) { /* measured on the check, not here */ }

                    override fun onControlAck(seq: Long, outcome: String, detail: String) {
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
                },
            )
            rtWakeRetryLoop(sid) { phoneAnswered.get() }
        }
    }

    fun stopControl() {
        // v1.23.22: ending the session kills any unsaved recording —
        // the save dialog cannot be reached after this.
        discardRecording()
        rtClient?.stop(byOwner = true)
        rtClient = null
        _ui.update { it.copy(active = false, phase = "stopped", statusText = "Session ended.") }
    }

    override fun onCleared() {
        // Audit A pattern: byOwner=true writes status=stop so the KID tears
        // down NOW (display lock-back included) instead of burning its
        // 10-minute cap with the screen lit.
        rtClient?.stop(byOwner = true)
        rtClient = null
        super.onCleared()
    }

    // ------------------------------------------------------------ commands

    fun setMode(mode: String) {
        _ui.update { it.copy(mode = mode) }
    }

    /** TOUCH mode tap. nx/ny are normalized 0..1 against the feed. */
    fun sendTap(nx: Double, ny: Double) {
        val c = rtClient ?: return
        if (c.sendControl(ControlProtocol.tapJson(nextSeq(), nx, ny))) {
            recordStep { dt -> RecordedStep("tap", nx = nx, ny = ny, dtMs = dt) }
        } else {
            noteNotLive()
        }
    }

    /** TOUCH mode drag — one straight stroke from start to end. */
    fun sendSwipe(nx1: Double, ny1: Double, nx2: Double, ny2: Double, durationMs: Long) {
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
        val c = rtClient ?: return
        if (c.sendControl(ControlProtocol.keyJson(nextSeq(), action))) {
            recordStep { dt -> RecordedStep("key", action = action, dtMs = dt) }
        } else {
            noteNotLive()
        }
    }

    private fun noteNotLive() {
        _ui.update {
            it.copy(lastAction = "Not connected yet — the tap was NOT sent.")
        }
    }

    // ------------------------------------------------------------- plumbing

    /** Fresh short session id (no dashes — friendly to Firestore doc ids). */
    private fun newRtSessionId(): String =
        java.util.UUID.randomUUID().toString().replace("-", "").take(20)

    /** Create the signaling doc + wake the kid. False = cannot even start. */
    private suspend fun rtSetupOk(sessionId: String): Boolean {
        // v1.22.3 (audit H1): the session doc records its TARGET device so
        // the rules can bind kid access to exactly that phone.
        val target = _ui.value.targetDeviceId
        if (RealtimeSignaling.createSession(sessionId, RealtimeService.KIND_CONTROL, target).isFailure) {
            return false
        }
        val sent = withTimeoutOrNull(10_000L) {
            app.firestoreRepository.sendSignal(
                title = "Screen control session",
                message = sessionId,
                type = SignalType.rt_control,
                targetDeviceId = _ui.value.targetDeviceId,
            )
        }
        if (sent == null || sent.isFailure) {
            runCatching { RealtimeSignaling.deleteSession(sessionId) }
            return false
        }
        return true
    }

    /**
     * The cold-wake retry loop (same pattern as the Sender's rt_* sessions):
     * a deeply frozen phone can take minutes to deliver the FIRST push, and
     * each fresh push is another chance to be the one that lands while
     * fresh. Stops the moment the phone answers (offer seen / ended).
     */
    private suspend fun rtWakeRetryLoop(sessionId: String, answered: () -> Boolean) {
        var pushes = 1
        while (pushes < Constants.WAKE_RETRY_MAX_PUSHES) {
            delay(Constants.WAKE_RETRY_INTERVAL_MS)
            if (answered()) return
            if (!_ui.value.active) return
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
                        "${Constants.WAKE_RETRY_MAX_PUSHES} sent (a deeply sleeping phone " +
                        "can take a couple of minutes; this keeps trying)…"
                )
            }
        }
    }

    /** Total no-answer budget: last push + the standard response window. */
    private fun rtWakeBudgetMs(): Long =
        (Constants.WAKE_RETRY_MAX_PUSHES - 1) * Constants.WAKE_RETRY_INTERVAL_MS +
            Constants.RT_CHECK_TIMEOUT_MS
}
