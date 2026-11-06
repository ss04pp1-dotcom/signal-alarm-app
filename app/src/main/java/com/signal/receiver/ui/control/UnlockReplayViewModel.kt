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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    val frame: Bitmap? = null,
    val error: Boolean = false,
    val gestures: List<UnlockGesture> = emptyList(),
    val replayingGestureName: String = "",
    val replayStep: Int = 0,
    val replayTotal: Int = 0,
    val replayLog: String = "",
)

class UnlockReplayViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {

    private val _ui = MutableStateFlow(ReplayUiState())
    val ui: StateFlow<ReplayUiState> = _ui

    private var rtClient: RealtimeClient? = null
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
        val list = UnlockGestureStore.list(app)
        _ui.update { it.copy(gestures = list) }
    }

    fun deleteGesture(id: String) {
        UnlockGestureStore.delete(app, id)
        refreshGestures()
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
        _ui.update {
            it.copy(
                active = true, phase = "connecting", error = false,
                statusText = "Waking the other phone (push 1/${Constants.WAKE_RETRY_MAX_PUSHES}) " +
                    "and connecting directly…",
                frame = null, replayLog = "",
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
                        pendingAcks.remove(seq)?.complete(outcome)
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
                client.stop(byOwner = true)
                if (rtClient === client) rtClient = null
                return@launch
            }

            // ---- the replay itself
            delay(settleMs)
            _ui.update { it.copy(phase = "replaying") }
            var okCount = 0
            var failCount = 0
            var slowCount = 0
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
                    null -> slowCount++
                    "ok" -> okCount++
                    "cancelled" -> okCount++ // superseded is normal; the touch landed
                    else -> failCount++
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
            val done = _ui.value.replayStep
            _ui.update {
                it.copy(
                    phase = "live",
                    statusText = "Replay \"${gesture.name}\" finished — $done/${steps.size} steps " +
                        "sent ($okCount ok, $failCount failed, $slowCount slow). " +
                        "WATCH THE FEED BELOW: the home screen appearing = the phone is " +
                        "unlocked; still black = it did not unlock (wrong trail or the " +
                        "PIN / pattern changed).",
                )
            }
        }
    }

    fun stopSession() {
        rtClient?.stop(byOwner = true)
        rtClient = null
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
        rtClient?.stop(byOwner = true)
        rtClient = null
        super.onCleared()
    }

    // ------------------------------------------------------------- plumbing

    /** Rebuild one recorded step as a live control command JSON. */
    private fun buildStepJson(seq: Long, step: RecordedStep): String = when (step.kind) {
        "tap" -> ControlProtocol.tapJson(seq, step.nx, step.ny)
        "swipe" -> ControlProtocol.swipeJson(seq, step.nx, step.ny, step.nx2, step.ny2, step.durMs)
        "path" -> ControlProtocol.pathJson(
            seq,
            step.points.take(ControlProtocol.MAX_PATH_POINTS)
                .map { ControlProtocol.Pt(it.first, it.second) },
            step.durMs,
        )
        else -> ControlProtocol.keyJson(seq, step.action)
    }

    /** Fresh short session id (no dashes — friendly to Firestore doc ids). */
    private fun newRtSessionId(): String =
        java.util.UUID.randomUUID().toString().replace("-", "").take(20)

    /** Create the signaling doc + wake the kid. False = cannot even start. */
    private suspend fun rtSetupOk(sessionId: String): Boolean {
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
     * The cold-wake retry loop (same pattern as every rt_* session): a
     * deeply frozen phone can take minutes to deliver the FIRST push.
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
                        "can take a couple of minutes; this keeps trying)…",
                )
            }
        }
    }

    /** Total no-answer budget: last push + the standard response window. */
    private fun rtWakeBudgetMs(): Long =
        (Constants.WAKE_RETRY_MAX_PUSHES - 1) * Constants.WAKE_RETRY_INTERVAL_MS +
            Constants.RT_CHECK_TIMEOUT_MS
}
