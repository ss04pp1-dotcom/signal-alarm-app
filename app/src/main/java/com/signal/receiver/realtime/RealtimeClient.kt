package com.signal.receiver.realtime

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Realtime
import com.signal.receiver.util.CrashGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.SdpObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * v1.7.0 REALTIME — owner-side WebRTC client (the SUBSCRIBER).
 *
 * Waits for the kid phone's SDP offer on the session doc, answers it, and
 * then receives everything DIRECTLY phone-to-phone:
 *  - audio  plays out loud automatically (WebRTC audio device module)
 *  - camera renders through a real video track (SurfaceViewRenderer on the UI side)
 *  - screen JPEG frames arrive as DataChannel messages -> [Listener.onFrame]
 *  - check  measures the round-trip over the data channel -> [Listener.onRtt]
 *
 * The CHECK feature the owner asked for: a check session proves — before
 * starting any stream — whether a direct connection is possible right now,
 * and reports the measured latency.
 */
class RealtimeClient(private val context: Context) {

    interface Listener {
        /** connecting | live | stopped | failed */
        fun onPhase(phase: String, message: String)
        fun onFrame(jpeg: ByteArray)
        fun onVideoTrack(track: VideoTrack)
        fun onRtt(roundTripMs: Long)

        /**
         * v1.15.0: the SELECTED candidate pair once CONNECTED (from
         * pc.getStats) — e.g. "owner: relay via turn:…; kid: relay; rtt 63 ms".
         * Default no-op so existing listeners keep compiling.
         */
        fun onPairInfo(info: String) {}

        /**
         * v1.22.2: the first DECODED video frame's actual resolution and
         * frame rate (from pc.getStats inbound-rtp) — e.g.
         * "Live video: 2048 × 1536 @ 14 fps". Camera kinds only. This is
         * the owner's field-proof that the full-FOV capture change
         * (v1.22.2 fullFovCaptureSize) is really flowing: a cropped
         * sub-mode shows a small size here, the sensor's full 4:3 readout
         * shows a big one. Default no-op so existing listeners keep
         * compiling.
         */
        fun onVideoFormat(info: String) {}

        /**
         * v1.20.0: the kid performed the requested camera swap — side is
         * "front" or "back". The owner un-mirrors the renderer for the back
         * lens (real-world text must not flip) and updates the FLIP label.
         * Default no-op so existing listeners keep compiling.
         */
        fun onCameraSide(side: String) {}

        /** v1.20.0: the kid could not swap (honest reason string). */
        fun onCameraSideFailed(reason: String) {}

        /**
         * v1.20.1: the kid RECEIVED the flip request and has STARTED the
         * lens swap (sent before the slow camera close+reopen). The owner
         * switches its timeout from "no answer = old version" to "still
         * switching, slow camera" waiting. Default no-op for compat.
         */
        fun onCameraSideAck() {}

        /**
         * v1.22.15 WIDE VIEW: the kid applied (or refused) the live
         * full-sensor capture toggle. state is "on" (detail = the new
         * capture mode, e.g. "3264x2448@15"), "off" (back to the normal
         * mode) or "failed" (detail = the honest reason; the session keeps
         * the previous mode). Default no-op for compat.
         */
        fun onCameraWide(state: String, detail: String) {}

        /**
         * v1.22.15: the kid's camera-mode report — "capture=1600x1200@15;
         * native=3264x2448;wide=off". Sent at session start, after every
         * flip and after every wide toggle, so the owner can SEE what the
         * camera is really doing (field-diagnosable without logcat).
         */
        fun onCameraInfo(info: String) {}

        /**
         * v1.22.18 HONEST FRAME METER: what the kid's camera is REALLY
         * delivering ("816x612@7") 2.5 s after every capture start / mode
         * change — measured on the capturer output, before the encoder.
         * Compared with caminfo's "capture=..." (the REQUEST) this exposes
         * a HAL that silently scales/crops a promised mode, and separates
         * camera-side cropping from encoder-side downscaling.
         */
        fun onCameraActual(info: String) {}

        /**
         * v1.22.20 SMOOTH VIDEO / WHOSE NETWORK: the camera phone's 5-second
         * uplink report — level "good|weak|bad" for ITS send capacity (the
         * bandwidth estimate the encoder obeys + RTT), detail
         * "up=310|bw=350|rtt=210|fps=15|816x612". The owner combines it with
         * [onLocalNet] to name whose network is the bottleneck on screen.
         * Default no-op for compat (an old owner ignores the kid's texts;
         * an old kid simply never sends them).
         */
        fun onRemoteNet(level: String, detail: String) {}

        /**
         * v1.22.20: THIS phone's own arrival quality every 5 s — level
         * "good|weak|bad" from inbound loss / freezes / decode fps (what
         * the owner's eyes actually experience; a soft-but-continuous
         * picture is the kid's report to make, not this one), detail
         * "in=2300|loss=0.4|rtt=120|fps=24". Default no-op for compat.
         */
        fun onLocalNet(level: String, detail: String) {}

        /**
         * v1.22.0 SCREEN CONTROL: the kid's per-command ack for one of the
         * owner's ctl: messages. outcome is "ok" (the gesture completed /
         * the key ran), "cancelled" (a newer gesture interrupted it — normal)
         * or "failed" (honest refusal reason, e.g. display_off). Default
         * no-op for compat.
         */
        fun onControlAck(seq: Long, outcome: String, detail: String) {}

        /**
         * v1.23.27 UNLOCK RECORDS PULL: one COMPLETE unlock trail the kid
         * phone recorded on its lock screen (assembled from the ugrec:
         * chunks this client re-orders). Fires once per trail during a
         * pull; the Unlock Replay screen imports it into the owner's own
         * store. Default no-op for compat (an old owner ignores them).
         */
        fun onUnlockRecords(gesture: com.signal.receiver.ui.control.UnlockGesture) {}

        /**
         * v1.23.52 (realtime audit UG-6): the kid's pre-stream trail count
         * ("ugtotal:{n}", sent before the first chunk). The pull verdicts
         * compare it against the imported count — "4 trails were on that
         * phone but only 3 arrived" instead of a green "pull complete"
         * over silently lost data. Default no-op for compat.
         */
        fun onUnlockTotal(count: Int) {}
    }

    companion object {
        private const val TAG = "RealtimeClient"
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val eglBase = EglBase.create()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashGuard.handler)
    private val appliedCandidates = ConcurrentHashMap.newKeySet<String>()

    /**
     * v1.23.77 (deep-audit B-5b): the applied-candidates monitor. The
     * collector thread's `appliedCandidates.add(c)` could land AFTER the
     * relay-rebuild's `clear()` (executor) while its queued executor task
     * then dropped the candidate on the pc identity mismatch — a
     * candidate permanently consumed but never applied, exactly when the
     * retry needs every pair. Every read/write/clear of the set now holds
     * this lock, and the identity-mismatch path REMOVES the candidate
     * under it so the next snapshot re-delivers it to the new pc.
     */
    private val appliedCandidatesLock = Any()

    /** v1.23.27: re-assembles the kid's ugrec: chunks into complete trails. */
    private val ugrecAssembler = com.signal.receiver.ui.control.UnlockGestureStore.WireAssembler()

    /**
     * v1.23.45 (audit R-4): seqs the kid has already acked THIS session —
     * bounded (last 64). A duplicate ctl_ok/ctl_cancel/ctl_fail is consumed
     * silently instead of re-firing [Listener.onControlAck]: the consumers
     * are already idempotent (CompletableDeferred.complete), but the UI's
     * last-action line and any future resend logic must never see the same
     * seq twice. seq 0 (the kid's bad_message refusal) is EXEMPT — several
     * malformed messages each deserve their honest fail line. Synchronized:
     * both channel observers ("rt" + "rtc") run on different WebRTC threads
     * and route their acks through the same choke point.
     */
    private val ackedSeqs = object : LinkedHashMap<Long, Unit>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Unit>) =
            size > 64
    }

    /** v1.21.5 (audit N1): submit a task to the client executor WITHOUT the
     *  RejectedExecutionException risk. The doc collector runs on
     *  Dispatchers.IO and only suspends at await points — a snapshot
     *  processed concurrently with teardown() (executor.shutdown() runs
     *  BEFORE scope.cancel() takes effect on the collector) could hit
     *  execute() after shutdown; the REE then propagated out of the collect
     *  lambda into a SupervisorJob scope with no handler = app crash at
     *  session end. Every collector-path submit goes through here. */
    private fun submitToExecutor(task: () -> Unit) {
        runCatching { executor.execute(task) }
            .onFailure { Log.w(TAG, "executor rejected task (teardown race): ${it.message}") }
    }
    /** v1.20.3: kid candidates that arrived before remoteDescription was
     *  applied on the current pc — flushed on onSetSuccess so early trickle
     *  candidates are never lost. */
    private val pendingRemoteCandidates = ArrayList<String>()
    @Volatile private var remoteDescriptionSet = false

    /** v1.21.10 (audit E): owner-side trickle-candidate buffer — the flush
     *  loop started in [start] carries whole bursts to the session doc in
     *  ONE batched arrayUnion write (Firestore sustains ~1 write/s/doc; one
     *  write per candidate tripped contention on GATHER_CONTINUALLY bursts
     *  and lost candidates silently). UNLIMITED: trySend from the ICE
     *  callback never drops. */
    private val candidateOut = kotlinx.coroutines.channels.Channel<String>(
        kotlinx.coroutines.channels.Channel.UNLIMITED
    )

    /** Exposed so the UI's SurfaceViewRenderer can share the same GL context. */
    val eglContext: EglBase.Context get() = eglBase.eglBaseContext

    // v1.23.12 (audit 13): every field touched from BOTH the executor
    // (createPcAndAnswer / teardown — write + dispose) and the Main thread
    // (flipCamera / toggleWideView / sendControl — read + native calls) is
    // @Volatile. The kid engine got the full volatile/epoch treatment in
    // v1.14.0; this class only volatilized `pc`, so a Main-thread read
    // could observe a STALE non-null channel after teardown already
    // disposed it — dc.send() on freed native memory is a SIGSEGV no
    // runCatching can catch. Volatility closes the staleness window (the
    // senders already capture locals before calling into them).
    @Volatile private var factory: PeerConnectionFactory? = null
    @Volatile private var audioModule: JavaAudioDeviceModule? = null
    private var videoSource: VideoSource? = null
    @Volatile private var surfaceHelper: SurfaceTextureHelper? = null

    @Volatile private var pc: PeerConnection? = null
    @Volatile private var dataChannel: DataChannel? = null

    /**
     * v1.22.1: the kid's RELIABLE control lane ("rtc") — ordered + fully
     * reliable. Control acks arrive here and ctl: commands are sent here
     * preferentially ([sendControl]). Null against pre-v1.22.1 kids —
     * everything then falls back to the frame lane, exactly the v1.22.0
     * behavior.
     */
    // v1.23.12 (audit 13): @Volatile — see the field block above (Main-thread
    // sendControl reads it against executor-side dispose).
    @Volatile private var controlChannel: DataChannel? = null

    /** Audit round (high, rtclient#7/#8): the native-lifecycle lock.
     *  Main-thread callers (sendControl / flipCamera / toggleWideView /
     *  sendPing / setRemoteAudioMuted) capture-and-call the @Volatile
     *  pc/dataChannel/controlChannel/track fields under this lock, and the
     *  disposal sections (teardown's executor turn + the relay-retry
     *  rebuild's old-pc swap) clear/null the fields FIRST and dispose the
     *  captured locals under the SAME lock. Without it, a capture that
     *  landed between a dispose and the field-null held a reference into
     *  freed native memory — a use-after-free window @Volatile narrowed
     *  but never closed, and a SIGSEGV no runCatching can catch. The
     *  locked sections are microseconds (state()/send()/setEnabled) and
     *  the executor is single-threaded, so there is no deadlock and no
     *  meaningful contention. */
    private val nativeAccessLock = Any()

    /** v1.7.5 FIX: superseded in v1.14.0 by the [answeredOffer] check — set
     *  SYNCHRONOUSLY in the collector before any pc exists, so a duplicate
     *  snapshot of the SAME offer can never build twice, while a genuinely
     *  NEW offer (the kid's relay-only retry) is answered exactly once too.
     *  (The old `pc == null` check raced against the slow factory init.) */
    @Volatile private var stopped = false
    @Volatile private var gotRtt = false
    // v1.23.46 (full-project audit F-07): the teardown latch is a CAS now —
    // teardown() is reachable from the observer coroutine, fail()/stop(),
    // AND the WebRTC signaling thread; the old volatile check-then-set let
    // two callers through and the second one double-ran the body (native
    // dispose included). [tornDown] stays as the readable "session is dead"
    // flag; [teardownOnce] is the only gate.
    @Volatile private var tornDown = false
    private val teardownOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    /** v1.17.3 (audit F1): at least one binary DataChannel message (a
     *  screen frame) has arrived — see [startScreenFramesWatchdog]. Screen
     *  frames are the ONLY binary traffic on this channel (ping/pong and
     *  the failure notices are text), so one flag covers both screen kinds. */
    @Volatile private var gotDataChannelFrame = false

    /** v1.17.3 (audit F1): the screen-frames watchdog runs at most ONCE
     *  per client — a relay-retry rebuild can fire CONNECTED twice. */
    @Volatile private var screenWatchdogStarted = false

    /** v1.22.2: the inbound video format (resolution + fps) has been
     *  reported to the listener for the CURRENT pc — re-armed on a
     *  relay-retry rebuild so the retry's first decoded frame reports too. */
    @Volatile private var videoFormatReported = false

    /** v1.22.20: the inbound net-quality monitor runs at most once per
     *  client (re-armed on a relay-retry rebuild like [videoFormatReported]). */
    @Volatile private var netMonitorStarted = false

    /** v1.22.20: deltas for the owner-side receive-rate / loss math —
     *  ONLY the monitor coroutine touches them (single reader/writer,
     *  sequenced by the 5 s delay between rounds). */
    private var netLastInBytes = -1L
    private var netLastInTs = 0L
    private var netLastRecv = -1L
    private var netLastLost = -1L
    private var netLastDecoded = -1L
    private var netLastDropped = -1L
    private var netLastFrozen = -1L

    /** v1.21.4 (audit M10): the SCTP data channel reached OPEN at least
     *  once. In CHECK mode the ping (and its pong watchdog) only arm on
     *  DC-open — a middlebox that keeps RTP alive but drops SCTP left the
     *  check hanging on "CHECKING…" until the kid's 10-min cap. */
    @Volatile private var dcOpened = false

    /** v1.21.4 (audit M10): the CHECK-mode data-channel-open watchdog.
     *  Round 2 fix (rtclient#8): @Volatile per the v1.23.12 (audit 13)
     *  convention — armed on the WebRTC signaling thread, cancelled from
     *  teardown's thread. A stale cancel-read only leaves a body its own
     *  flags already stand down, but the reference follows the file's rule
     *  like every other cross-thread field. */
    @Volatile private var dcWatchdog: Job? = null

    /** v1.14.0: the offer string we last answered. A DIFFERENT string means
     *  the kid rebuilt its engine (relay-only retry) — we rebuild our side.
     *  Set synchronously in the collector; only that coroutine writes it. */
    @Volatile private var answeredOffer: String? = null

    /** v1.14.0: owner-side audio output preference (loud speaker default).
     *  See [RtAudioRoute] — the earpiece-only complaint this fixes. */
    @Volatile private var speakerPref = true

    /** True once [RtAudioRoute] was applied for an audio-bearing session.
     *  v1.23.57 (full audit R-5): written on the client executor, read from
     *  Main (setLoudspeaker), the WebRTC signaling thread (CONNECTED re-apply)
     *  and whichever thread runs teardown() — volatile like every other
     *  cross-thread field here; a stale false in teardown skips
     *  RtAudioRoute.restore() and leaves the phone in MODE_IN_COMMUNICATION. */
    @Volatile private var routedAudio = false

    /**
     * v1.23.56: LOCAL playback mute — the owner's clarified ask ("realtim
     * video chola kalin jodi chai kono shobdo dhunbo na shudhu dekhbo —
     * tokhon jeno mute hoy"). This phone's OWN speaker goes silent while
     * the session (video included) keeps running; the other phone keeps
     * sending, unaware. The REMOTE phone-mute shipped in v1.23.55 silenced
     * the KID's ringer — a different thing entirely; this field is the
     * local-listening half. Applied to every remote AudioTrack as it
     * ARRIVES (a relay-retry rebuild swaps tracks underneath the user —
     * the mute must survive that) and re-applied on toggle.
     */
    @Volatile private var remoteMuted = false

    /** v1.23.70 (audit #9): identity-dedup for inbound tracks. Both
     *  onTrack AND onAddTrack are implemented (which one fires "depends
     *  on the negotiator's mood"), and on some ROM/stack combinations
     *  BOTH fire for the SAME track — the old handlers each ran the
     *  same body, double-adding the audio track to [remoteAudioTracks]
     *  and double-invoking listener.onVideoTrack (a second surface
     *  attach for the same VideoTrack). An identity set (not equals —
     *  native tracks have no meaningful equals) keeps the first arrival
     *  and makes the second a no-op. */
    private val attachedTrackIds =
        java.util.Collections.newSetFromMap(
            java.util.concurrent.ConcurrentHashMap<org.webrtc.MediaStreamTrack, Boolean>()
        )

    /** v1.23.56: the remote AudioTracks currently attached to the live
     *  (or being-negotiated) pc. CopyOnWriteArrayList — written from the
     *  WebRTC signaling thread (onTrack), read/toggled from Main. */
    private val remoteAudioTracks =
        java.util.concurrent.CopyOnWriteArrayList<AudioTrack>()

    /** v1.14.0: not-CONNECTED-within-[Realtime.RT_CONNECT_TIMEOUT_MS]
     *  watchdog. Covers BOTH the first attempt and the relay retry, and it
     *  is what finally ends the "connecting forever" hang: a session that
     *  cannot reach CONNECTED fails honestly instead of dangling.
     *  Round 2 fix (rtclient#8): @Volatile — (re-)armed from the executor,
     *  the WebRTC signaling thread and IO coroutines, cancelled from
     *  teardown's thread (the v1.23.12 audit-13 convention; the deadlineGen
     *  body check keeps a stale reference harmless either way). */
    @Volatile private var connectDeadline: Job? = null

    /** v1.23.41 (the CLK-LX2 stall train, part 3): monotonic generation for
     *  [connectDeadline]. The deadline is now (re-)armed from FIVE places
     *  (createPcAndAnswer, the FAILED branch, the answer-publish ladder,
     *  consumeSnapshot's kid-progress re-arm, teardown's cancel) on three
     *  different threads; two interleaved cancel-then-launch pairs could
     *  otherwise LEAK an armed timer that later kills a LIVE session. Every
     *  scheduled body stands down unless it is still the NEWEST generation
     *  (a stale timer firing late reads a mismatch and returns). */
    private val deadlineGen = java.util.concurrent.atomic.AtomicInteger(0)

    /** v1.23.41: the kid-progress fingerprint of the newest snapshot —
     *  kidDiag + the kid's candidate count. A CHANGE means the kid phone is
     *  ALIVE and still writing the session doc (its diag lands at every
     *  ladder step: "answer received", "attempt 1 dead…", "attempt 2
     *  started…", and its candidate flush batches grow the array). See
     *  [deadlineExtensions]. */
    @Volatile private var kidProgressMark: String = ""

    /** v1.23.41: how many times the connect deadline has been EXTENDED on
     *  kid progress (max [deadlineMaxExtensions]) — the re-arm is bounded
     *  so a kid that keeps writing diag lines can never keep the owner
     *  "connecting" forever; the kid-side watchdogs (40 s answer + the
     *  10-min cap) bound the far end regardless. */
    private val deadlineExtensions = java.util.concurrent.atomic.AtomicInteger(0)

    /** v1.23.41: the extension budget — 3 extra × 35 s on top of the armed
     *  deadline (≈ 140 s of total "connecting" tolerance for a kid that is
     *  demonstrably alive and grinding through its ladders).
     *  v1.23.79 (the realtime field round): 3 -> 5. The 2026-11-19 22:01
     *  field check (relay candidates on BOTH sides, kid answered, verdict
     *  still "network blocked") burned the whole extension budget on the
     *  EARLY marks — the answer diag and the first candidate flushes land
     *  within seconds of each other, so by the time the kid's watchdog-E
     *  relay retry wrote ITS diag lines the budget was gone and the last
     *  armed 35 s window expired mid-rescue. Each mark still only ever
     *  re-arms ONE window; 5 keeps the "kid alive = keep waiting" promise
     *  for the full retry chain (answer → flushes → watchdog E → attempt
     *  2 started → attempt-2 flushes) with ≈ 300 s of hard ceiling. */
    private val deadlineMaxExtensions = 5

    /** v1.23.13 (realtime re-audit): the pc reached CONNECTED at least once
     *  — the mid-stream link-loss watchdog below only applies from then on
     *  (a PRE-connect FAILED is the relay-retry path's business, unchanged). */
    @Volatile private var wasConnected = false
    /**
     * v1.23.43 (all-situations realtime audit, R-EXT): guards the
     * kidProgressMark check-then-set — the 5/15 s poll net and the snapshot
     * listener both run on Dispatchers.IO and could each observe the same
     * kidDiag/candidates change and burn TWO of the three deadline
     * extensions on one kid step (volatile gives visibility, not atomicity).
     */
    private val kidProgressLock = Any()
    /**
     * v1.23.43 (audit R-STOPDOC): the terminal session-doc status THIS client
     * already wrote — stop(byOwner=true) after a failure must not overwrite
     * the honest "failed" with "stop" (the autopsy loses its cause).
     */
    @Volatile private var terminalDocStatus: String? = null

    /** v1.23.13 (realtime re-audit): armed on a post-connect DISCONNECTED /
     *  FAILED, cancelled at the next CONNECTED — see
     *  [Realtime.RT_LINK_LOSS_GRACE_MS] for why this bound exists.
     *  @Volatile: written from WebRTC callback threads, cancelled from the
     *  executor (rebuild) and the teardown thread; the watchdog body's own
     *  CONNECTED re-check makes a stale read benign either way. */
    @Volatile private var linkLossDeadline: Job? = null

    /** v1.14.0: only the CURRENT pc's callbacks count. When a rebuild
     *  disposes the old pc, its late CLOSED/FAILED events must stay silent
     *  — the old shared observer treated them as real session events. */
    private val pcEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * v1.23.77 (deep-audit B-5a): the DC observers' registration epochs —
     * the pc observers have been epoch-guarded since v1.14.0
     * ([pcEpoch], captured per generation in newPcObserver), but the two
     * SHARED DataChannel observer objects were not: their onStateChange
     * read the dataChannel/controlChannel FIELD, and teardown's executor
     * turn disposes the pc (freeing the channels' natives) BEFORE nulling
     * those fields — a state-change callback landing in that window was a
     * native use-after-free, the SIGSEGV class no runCatching can catch.
     * Each registration now stamps the CURRENT pcEpoch (onDataChannel runs
     * under the observer's own epoch check, so the stamp is always the
     * live generation); onStateChange goes silent the moment the epoch
     * moves. No new bump sites needed: teardown (before the executor's
     * dispose), the relay rebuild and the dead-pc drop ALREADY bump
     * pcEpoch before their close/dispose — reusing the same counter
     * inherits all three guards.
     */
    @Volatile private var dcObserverEpoch = -1
    @Volatile private var controlDcObserverEpoch = -1

    /** v1.10.7: dynamic TURN relay servers fetched from the Worker's
     *  /api/turn before the PeerConnection is built — the fix for the
     *  "network is blocking a direct connection" failure between two
     *  carrier-NAT phones (the old openrelay TURN is dead). */
    @Volatile private var dynamicIceServers: List<PeerConnection.IceServer> = emptyList()

    /** v1.21.11 (connection audit): the KID's shared credential JSON
     *  (mirror of the ownerIce share) — parsed once from the session doc.
     *  Used as the ICE server list when OUR own /api/turn fetch came up
     *  empty (this network blocking the endpoint), so the answer still
     *  carries relay candidates instead of the unfixable owner relay=0. */
    @Volatile private var sharedKidIce: List<PeerConnection.IceServer> = emptyList()

    /** v1.15.0: the LATEST pc's OWN gathered candidates — per-pc (cleared at
     *  every rebuild) so a failure diag speaks about the pc that died, not
     *  the one before it. */
    private val ownCandidates = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** v1.15.0: newest session snapshot seen — source of kidDiag + the kid's
     *  candidate counts at failure time. */
    @Volatile private var lastSession: RtSession? = null

    /** v1.23.42: LATCHED — did any kidDiag line we ever observed contain
     *  the kid's "answer received" marker (RealtimeService writes it the
     *  moment it applies this phone's answer, since v1.23.26)? kidDiag is
     *  a ROLLING field (setKidDiag REPLACES the line every step), so the
     *  latest snapshot alone cannot prove the negative — a kid that got
     *  the answer and moved on to "attempt 1 dead…" no longer carries the
     *  marker. Latched at the snapshot consumer, never reset — the honest
     *  verdict in [scheduleConnectDeadline] reads THIS, not the latest
     *  text (the 2026-11-10 stall signature: kidDiag frozen on a
     *  pre-answer line + candidates still growing = the kid never saw
     *  the answer at all). */
    @Volatile private var kidSawAnswerEver = false

    private var listener: Listener? = null
    private var sessionId: String? = null
    private var kind: String = RealtimeService.KIND_CHECK

    // ---------------------------------------------------------------- start

    /**
     * Watch the session doc; when the kid's offer lands, answer it. Works
     * for BOTH the connectivity check and real streams (kind decides what
     * happens after the connection is up).
     *
     * v1.13.0: [wakeTimeoutMs] replaces the fixed RT_CHECK_TIMEOUT_MS — the
     * owner's cold-wake retry keeps re-pushing for up to ~2.5 min, and the
     * "no response" watchdog must cover that whole budget instead of
     * failing at 45 s while pushes are still going out. A NEW phase
     * "negotiating" is emitted the moment the kid's offer arrives, so the
     * owner knows the phone is up (and the retry loop can stop pushing).
     */
    fun start(
        sessionId: String,
        kind: String,
        listener: Listener,
        wakeTimeoutMs: Long = Realtime.RT_CHECK_TIMEOUT_MS,
        speakerOn: Boolean = true,
    ) {
        this.sessionId = sessionId
        this.kind = kind
        this.listener = listener
        this.speakerPref = speakerOn
        // v1.23.20 (POWER & KEEP-ALIVE): the owner's phone stays awake for
        // the whole session too. Before this ONLY the kid side held a wake
        // lock: an owner who pressed power (live audio with the phone in
        // the pocket, the classic nighttime listen) let the ROM freeze the
        // cached process — the stream went silent while the kid side kept
        // sending. PARTIAL keeps the CPU on with the screen off; the Wi-Fi
        // lock keeps the radio out of its screen-off power-save mode
        // (LOW_LATENCY on Android 10+, HIGH_PERF below), which is what
        // stops the choppy-every-few-seconds audio over Wi-Fi. v1.23.53
        // (RT-B): with no session cap, both are now RENEWED every
        // RT_LOCK_RENEW_MS for as long as the session lives (leak guard:
        // a crashed process still loses each lock within one window), and
        // are released in teardown() on every terminal path — stop, fail,
        // every watchdog.
        acquireSessionPower()
        listener.onPhase("connecting", "Waiting for the other phone to wake and connect…")

        scope.launch {
            // v1.21.10 (audit E): owner-side candidate FLUSH LOOP — drain
            // [candidateOut], absorb a 600 ms burst window, push ONE batched
            // arrayUnion. v1.23.33 (audit M-03): the old "one 2 s retry then
            // silently drop the batch" is now the SAME 3-attempt backoff
            // (2 s / 4 s) + CARRY into the next flush the kid side has had
            // since v1.22.5 (R1) — a lost candidate write is a lost ICE pair
            // on this side too, and the asymmetry was pure drift. Dies with
            // the client scope at teardown. Candidates from ALL pc
            // generations ride the same session-doc array (arrayUnion
            // dedupes server-side).
            launch {
                val batch = ArrayList<String>(8)
                var carried: List<String> = emptyList()
                while (true) {
                    if (carried.isEmpty()) {
                        batch.add(candidateOut.receive())
                    } else {
                        // v1.23.33 (M-03): a batch that failed all retries
                        // rides the next flush (prepended) instead of
                        // vanishing.
                        batch.addAll(carried)
                        carried = emptyList()
                    }
                    withTimeoutOrNull(600L) {
                        while (true) batch.add(candidateOut.receive())
                    }
                    var sent = false
                    var attempt = 0
                    while (!sent && attempt < 3) {
                        val sid = sessionId
                        if (sid == null) break // no session doc yet — carry
                        val res = RealtimeSignaling.addOwnerCandidates(sid, batch.toList())
                        sent = res.isSuccess
                        if (!sent) {
                            attempt++
                            Log.w(
                                TAG,
                                "owner candidate batch flush attempt $attempt/3 failed: " +
                                    "${res.exceptionOrNull()?.message}"
                            )
                            if (attempt < 3) delay(2_000L * attempt)
                        }
                    }
                    if (!sent) {
                        if (attempt >= 3) {
                            Log.e(
                                TAG,
                                "owner candidate flush failed 3x — carrying " +
                                    "${batch.size} candidates into the next flush"
                            )
                            // v1.23.47 (audit F-24): the kid-side flush loop
                            // (RealtimeService) has carried this bounded
                            // settle pause since v1.22.5 — the audit caught
                            // this copy drifting: without it a
                            // persistently-offline owner hot-loops the
                            // carry-retry cycle, one write burst per backoff
                            // window against a dead channel. (The sid==null
                            // carry below deliberately does NOT pause — it
                            // paces on the 600 ms absorb window and exits the
                            // moment the session doc exists.)
                            delay(5_000L)
                        }
                        carried = batch.toList()
                    }
                    batch.clear()
                }
            }
            // v1.21.11 (connection audit): the credential fetch now runs
            // CONCURRENTLY with the observer attach. It used to sit
            // SEQUENTIALLY in front of observe() — a cold-miss fetch (3
            // attempts x 4 s + backoffs, up to ~13.6 s on a slow or blocked
            // credential endpoint) left the kid's offer sitting unseen on
            // the session doc: the UI stayed on "waiting for the other
            // phone", the cold-wake retry loop kept burning pushes, and
            // every first-session-of-the-day on such a network felt dead.
            // Now the observer attaches immediately ("negotiating" fires the
            // moment the offer is SEEN, which also stops the retry loop),
            // and only the ANSWER waits for the credentials — the join
            // below, bounded by the fetch's own internal timeouts.
            val credsJob = launch {
                runCatching {
                    TurnCredentials.iceServersJson(context)?.let { json ->
                        RealtimeEngine.parseIceServersJson(json)?.let { dynamicIceServers = it }
                        // v1.15.1: SHARE the credentials through the session doc.
                        // If the kid's network blocks the credential endpoint
                        // (workers.dev), its own fetch fails and it gathers ZERO
                        // relay candidates — every pair dies (the 2026-10-18
                        // 23:49 failure: kid relay=0, owner relay=6). The creds
                        // are not IP-bound and live 12 h, so the kid can use our
                        // copy verbatim. Same trust domain as the SDP/candidates
                        // already on this auth-gated, random-id doc.
                        //
                        // v1.23.45 (audit R-1): the share is no longer ONE
                        // attempt and no longer sits on the ANSWER's critical
                        // path. A single setOwnerIce that silently failed (a
                        // Firestore write loss / a stalled channel) left the
                        // kid with NO fallback when its own fetch also failed
                        // — that session died as "network is blocking" while
                        // the fix (our credential copy) never landed on the
                        // doc. The publish now runs in its OWN coroutine
                        // (credsJob.join() gates the ANSWER, and the share is
                        // not answer-critical: the kid only reads ownerIce
                        // when its own fetch already failed, ~13 s in) with
                        // the same 3-attempt 2 s/4 s backoff the candidate
                        // flush loop has had since v1.23.33, plus one channel
                        // KICK between attempts when a try timed out — a
                        // plain retry over a silently-stalled gRPC channel
                        // fails the same way (see setupWake's rationale).
                        scope.launch {
                            var shareAttempt = 0
                            while (shareAttempt < 3) {
                                val res = RealtimeSignaling.setOwnerIce(sessionId, json)
                                if (res.isSuccess) return@launch
                                shareAttempt++
                                Log.w(
                                    TAG,
                                    "ownerIce share attempt $shareAttempt/3 failed: " +
                                        "${res.exceptionOrNull()?.message}"
                                )
                                if (RealtimeSignaling.isRpcTimeout(res)) {
                                    runCatching { RealtimeSignaling.kickChannel() }
                                }
                                if (shareAttempt < 3) delay(2_000L * shareAttempt)
                            }
                            Log.e(
                                TAG,
                                "ownerIce share failed after 3 attempts — a kid whose own " +
                                    "credential fetch fails will gather ZERO relay candidates"
                            )
                        }
                    }
                }
            }
            // v1.23.26: single-flight offer apply. The observer collector and
            // the OFFER POLLING SAFETY NET below are two coroutines on
            // Dispatchers.IO — the old check-then-set on answeredOffer was
            // single-caller; a Mutex (not synchronized: credsJob.join()
            // inside suspends) makes the apply exactly-once across both.
            val offerMutex = Mutex()

            /**
             * v1.23.26: consume one session snapshot — the body of the old
             * inline collector, extracted so the polling safety net feeds
             * the EXACT same idempotent path as the live listener
             * (terminal status, kidIce capture, offer apply, kid
             * candidates). Every field is guarded (stopped / answeredOffer /
             * appliedCandidates / sharedKidIce emptiness), so a duplicate
             * delivery is a no-op.
             */
            suspend fun consumeSnapshot(session: RtSession) {
                lastSession = session
                // v1.23.42: latch the answer-receipt marker the moment any
                // snapshot carries it (kidDiag is a rolling REPLACED field —
                // see kidSawAnswerEver).
                if (!kidSawAnswerEver) {
                    val d = session.kidDiag ?: ""
                    // v1.23.45 (audit R-2): FALLBACK MARKERS for OLD kids.
                    // "answer received — negotiating ICE" is a v1.23.26+ diag
                    // line; kids on v1.23.25 and older NEVER write it, so a
                    // healthy OLD kid that took the answer and then genuinely
                    // failed ICE was misread as "never received the answer"
                    // and the connect deadline blamed a cloud-link stall that
                    // did not exist. The lines below only exist AFTER an
                    // answer was applied (the relay retry arms post-answer
                    // since v1.17.2; "selected pair" fires post-connect since
                    // v1.15.0), so any one of them is honest answer-receipt
                    // evidence on every kid since diag existed.
                    if (d.contains("answer received") ||
                        d.contains("after the answer") ||
                        d.contains("attempt 2 started") ||
                        d.contains("selected pair")
                    ) {
                        kidSawAnswerEver = true
                    }
                }
                // v1.23.41 (the CLK-LX2 stall train, part 3): KID-PROGRESS
                // DEADLINE EXTENSION. The 35 s connect deadline used to
                // re-arm ONLY on a new offer — but on a stall-prone network
                // the kid can be alive and grinding through its ladders
                // (offer publish 3x ≈ 30 s, then the relay-retry rebuild)
                // WITHOUT a new offer reaching us yet; the deadline then
                // killed a session whose rescue was seconds away (the
                // "realtime bar bar failed" shape of 2026-11-10: kid relay=36
                // candidates flowing, owner verdict "network is blocking").
                // The kid's OWN writes are the liveness proof this side can
                // SEE: kidDiag changes at every ladder step and every
                // candidate flush grows kidCandidates. Each change extends
                // the deadline once, bounded by [deadlineMaxExtensions] (3),
                // and only after we have ANSWERED (before that the wake
                // budget — not this deadline — owns the waiting). CONNECTED
                // still cancels instantly via [cancelConnectDeadline].
                // v1.23.43 (audit R-EXT, two holes in the v1.23.41 extension
                // fix itself):
                //  (a) !wasConnected — a session that already reached CONNECTED
                //      must never re-arm this deadline. The kid's
                //      "connected / selected pair" diag write and a late
                //      GATHER_CONTINUALLY candidate flush land AFTER our local
                //      CONNECTED cancel (cloud latency); the old gate armed a
                //      fresh 35 s timer over the LIVE session and its body
                //      killed it — the "connects, goes live, dies ~35 s in"
                //      shape of the field's "realtime bar bar failed".
                //  (b) the mark check-then-set is now atomic (see
                //      [kidProgressLock]) — one kid step must burn ONE
                //      extension, not two.
                if (answeredOffer != null && !stopped && !gotRtt && !wasConnected) {
                    val mark = (session.kidDiag ?: "") + "#" + session.kidCandidates.size
                    synchronized(kidProgressLock) {
                        if (mark != kidProgressMark) {
                            kidProgressMark = mark
                            if (deadlineExtensions.incrementAndGet() <= deadlineMaxExtensions) {
                                Log.i(
                                    TAG,
                                    "kid progress (diag/candidates changed) — extending " +
                                        "the connect deadline (" +
                                        deadlineExtensions.get() + "/" + deadlineMaxExtensions + ")"
                                )
                                scheduleConnectDeadline()
                            }
                        }
                    }
                }
                // v1.21.11 (connection audit): capture the kid's shared
                // credentials the moment they appear — same pattern as the
                // kid's ownerIceJson. The kid publishes kidIce BEFORE its
                // engine builds, so the snapshot carrying the offer already
                // carries them; createPcAndAnswer falls back to this list
                // when our own fetch came up empty.
                if (sharedKidIce.isEmpty()) {
                    session.kidIce?.let { json ->
                        RealtimeEngine.parseIceServersJson(json)?.let { sharedKidIce = it }
                    }
                }
                if (session.status == "stop" || session.status == "failed") {
                    if (!stopped) {
                        stopped = true
                        listener.onPhase(
                            if (session.status == "failed") "failed" else "stopped",
                            if (session.status == "failed")
                                "The other phone could not start the connection." +
                                    failureDiag()
                            // v1.23.6 (SESSION AUTOPSY): a "stop" used to show
                            // the causeless "The other phone ended the
                            // session." — every teardown (the 10-minute cap, a
                            // ROM-killed service, a replacement command, a
                            // mid-stream link death) looked identical and the
                            // actual reason died with the deleted doc. New
                            // kids write a stopReason next to the status
                            // (RealtimeService.friendlyEndReason); show it,
                            // plus the same kidDiag the "failed" path has
                            // always carried.
                            else buildString {
                                append("The other phone ended the session.")
                                val why = session.stopReason
                                if (!why.isNullOrBlank()) {
                                    append(" Reason: ").append(why)
                                } else {
                                    append(
                                        " No reason was recorded — the receiver " +
                                            "phone's app is an older version, or it " +
                                            "was killed without a chance to report."
                                    )
                                }
                                append(failureDiag())
                            }
                        )
                        teardown()
                    }
                    return
                }
                // First offer -> build PC + answer exactly once (see the
                // v1.7.5/v1.14.0 note above — the answeredOffer check makes
                // double-builds impossible while still allowing a genuinely
                // NEW offer from the kid's relay-only retry).
                val offer = session.offerSdp
                if (offer != null && !stopped && answeredOffer != offer) {
                    offerMutex.withLock {
                        if (!stopped && answeredOffer != offer) {
                            val isRetry = answeredOffer != null
                            answeredOffer = offer
                            // v1.23.41: baseline the kid-progress fingerprint
                            // AT THE ANSWER — the snapshot that carries this
                            // offer also carries the kid's current diag +
                            // candidates; without this baseline the very next
                            // snapshot would burn one of the 3 deadline
                            // extensions on state that predates our answer.
                            kidProgressMark =
                                (session.kidDiag ?: "") + "#" + session.kidCandidates.size
                            // v1.13.0: the phone is UP and offering — tell the owner
                            // (also stops the cold-wake retry loop; further pushes
                            // are pointless once the session exists).
                            listener.onPhase(
                                "negotiating",
                                if (isRetry)
                                    "Direct link blocked — retrying through the TURN relay…"
                                else "The phone is up — setting up the direct link…"
                            )
                            // v1.21.11: the answer must still wait for the credential
                            // fetch (answering STUN-only would regress the relay retry
                            // on every cold-miss network) — but ONLY now, with the
                            // offer in hand, instead of before the observer attached.
                            // Bounded by the fetch's own 3x4 s + backoff timeouts.
                            credsJob.join()
                            // v1.15.0: the kid's relay-only retry only has TURN
                            // candidates; answer it in kind — a host/srflx gathering
                            // on this side would only add pairs that the isolated
                            // router kills anyway.
                            createPcAndAnswer(sessionId, offer, forceRelay = isRetry)
                        }
                    }
                }
                // Trickled kid candidates (applied whenever they arrive).
                // v1.17.4 (audit): only CONSUME a candidate when a pc
                // exists to take it — during the rebuild window (old pc
                // disposed, new one still building on the executor) the
                // old code marked it applied and dropped it forever; the
                // appliedCandidates.clear() above plus this guard lets the
                // next snapshot re-deliver it to the new pc.
                session.kidCandidates.forEach { c ->
                    val p = pc
                    // v1.23.77 (deep-audit B-5b): the consume decision + the
                    // set add are one atomic step under the shared lock — a
                    // bare add could land after the relay rebuild's clear()
                    // and stay consumed while its task drops the candidate.
                    val addedNow = if (p != null && remoteDescriptionSet) {
                        synchronized(appliedCandidatesLock) { appliedCandidates.add(c) }
                    } else {
                        false
                    }
                    if (addedNow) {
                        submitToExecutor {
                            // v1.21.11 (connection audit): re-validate INSIDE
                            // the task. `p` was captured on the collector
                            // thread; a relay-retry offer landing in between
                            // queued createPcAndAnswer — which DISPOSES the
                            // old pc — ahead of this task, so the captured p
                            // can be a dead native peer by the time this runs.
                            // addIceCandidate on a disposed peer is a
                            // use-after-free crash no runCatching can catch
                            // (the audit-D class, in the one candidate path it
                            // missed). Identity-check against the CURRENT pc;
                            // a dropped candidate is re-delivered by the next
                            // snapshot after the rebuild's
                            // appliedCandidates.clear() (v1.17.4 semantics).
                            val cur = pc
                            if (cur != null && cur === p) {
                                runCatching {
                                    RealtimeEngine.stringToCandidate(c)
                                        ?.let { cur.addIceCandidate(it) }
                                }
                            } else {
                                // v1.23.77 (deep-audit B-5b): the pc this
                                // candidate was consumed for is gone (rebuild
                                // / teardown disposed it after our add).
                                // Un-consume it under the lock so the next
                                // snapshot re-delivers it to the new pc — the
                                // old shape could land the add AFTER the
                                // rebuild's clear() while this task dropped
                                // it on the mismatch, permanently eating a
                                // candidate the retry never received.
                                synchronized(appliedCandidatesLock) {
                                    appliedCandidates.remove(c)
                                }
                            }
                        }
                    } else {
                        // v1.23.52 (realtime audit RT-2): pc == null and
                        // pc != null && !remoteDescriptionSet now share ONE
                        // branch — an offer and its first candidates often
                        // arrive in the SAME snapshot while createPcAndAnswer
                        // is still queued on the executor; the old code
                        // silently DROPPED those candidates (nothing queued,
                        // nothing applied) and they only came back on the
                        // NEXT doc write — usually our own answerSdp, but a
                        // quiet channel made it 15 s+ of ICE pairing delay
                        // against the 35 s connect deadline. Queue them
                        // through the executor like the pre-answer case; the
                        // onSetSuccess flush drains pendingRemoteCandidates
                        // the moment the answer lands.
                        // v1.20.4 RACE FIX semantics preserved: re-check
                        // INSIDE the task, serialized with the flush — by
                        // the time this runs, either apply it directly or
                        // genuinely queue it (a still-null pc waits for the
                        // next snapshot exactly like before).
                        submitToExecutor {
                            val cur = pc ?: return@submitToExecutor
                            if (remoteDescriptionSet) {
                                // v1.23.77 (deep-audit B-5b): locked add —
                                // see [appliedCandidatesLock].
                                val took = synchronized(appliedCandidatesLock) {
                                    appliedCandidates.add(c)
                                }
                                if (took) {
                                    RealtimeEngine.stringToCandidate(c)?.let { cand ->
                                        runCatching { cur.addIceCandidate(cand) }
                                    }
                                }
                            } else if (!pendingRemoteCandidates.contains(c)) {
                                pendingRemoteCandidates.add(c)
                            }
                        }
                    }
                }
            }

            // v1.23.26 — OFFER POLLING SAFETY NET (the owner-side mirror of
            // the kid's A3). The snapshot listener is the fast path, but a
            // Firestore listen stream can stall SILENTLY (aggressive NAT:
            // stream stays "established", no error, writes flow, snapshots
            // never arrive) — then the kid's offer sat on the doc unseen and
            // the wake budget burned out as "did not respond". Poll the doc
            // through the same idempotent consume path: 5 s until the first
            // offer is answered, then 15 s for the rest of the session (the
            // kid's relay-retry OFFER and terminal statuses also ride this
            // if the listener is dead). Dies with the client scope.
            launch {
                while (!stopped) {
                    delay(if (answeredOffer == null) 5_000L else 15_000L)
                    if (stopped) break
                    val snap = runCatching { RealtimeSignaling.readSessionResilient(sessionId) }
                        .getOrNull()
                    if (snap != null) {
                        consumeSnapshot(snap)
                        continue
                    }
                    // v1.23.45 (audit R-3): readSession returned null for BOTH
                    // "unreadable right now" AND "the doc is GONE" — and GONE
                    // is terminal news: the kid's teardown deletes the session
                    // doc right after its terminal status write, and a
                    // snapshot listener that missed the terminal write (a
                    // stalled stream, a re-attach landing after the delete)
                    // saw only the vanishing — the old code treated that as
                    // "nothing new" and the live card hung until the pc-level
                    // watchdogs or the user's STOP. Distinguish with the
                    // tri-state read: ONLY a CONFIRMED missing doc (the read
                    // succeeded and the doc does not exist) ends the session,
                    // and only when we had already SEEN the doc once
                    // (lastSession != null — a doc we never saw is the
                    // never-started case the wake timeout already owns).
                    // Unknown (offline / permission / stall) stays "nothing
                    // new", exactly as before.
                    if (lastSession != null) {
                        val st = runCatching {
                            RealtimeSignaling.readSessionDocStatus(sessionId)
                        }.getOrNull()
                        if (st == RealtimeSignaling.SessionDocStatus.Missing && !stopped) {
                            Log.i(
                                TAG,
                                "session doc vanished without a terminal snapshot — " +
                                    "treating the session as ended by the other phone"
                            )
                            consumeSnapshot(
                                RtSession(
                                    status = "stop",
                                    stopReason = "the receiver phone ended the session " +
                                        "and cleaned up its record",
                                )
                            )
                        }
                    }
                }
            }

            // v1.23.12 (audit 14): RE-ATTACH LOOP — same rationale as the kid
            // side: a normal completion of observe() is a HARD listener failure,
            // and the old code just fell out of this coroutine leaving the
            // session running on its watchdogs alone. Re-attach with backoff;
            // before any OFFER was seen, three consecutive losses fail the
            // session honestly instead of burning the whole wake budget —
            // after the offer, media is p2p and pc-level events own the rest.
            var observerLosses = 0
            while (!stopped) {
                RealtimeSignaling.observe(sessionId).collect { session ->
                    if (session == null) return@collect
                    // v1.23.77 (deep-audit B-5c): a healthy snapshot delivery
                    // stands the re-attach backoff DOWN. observerLosses used
                    // to count every flow close since START and was never
                    // reset, so a listener that flapped once early and then
                    // re-attached healthy waited 30 s between further
                    // re-attach attempts FOREVER — long enough for the poll
                    // net's tri-state belt below to miss whole terminal
                    // snapshots. Only consecutive attach failures with no
                    // delivered snapshot in between may accumulate now.
                    observerLosses = 0
                    consumeSnapshot(session)
                }
                // Flow closed on its own — hard listener failure (see header).
                if (stopped) break
                observerLosses++
                Log.w(TAG, "session observer lost (hard failure #" + observerLosses + ")")
                if (answeredOffer == null && observerLosses >= 3) {
                    stopped = true
                    listener.onPhase(
                        "failed",
                        "Lost the connection to the session service before the other " +
                            "phone answered — check your network and try again."
                    )
                    teardown()
                    break
                }
                delay(if (observerLosses < 3) 5_000L else 30_000L)
            }
        }

        // Overall watchdog: if the kid never OFFERS say so clearly, including
        // the REAL cause on Chinese-ROM kid phones (the app force-closed by a
        // swipe, or frozen by the power manager).
        // v1.13.0: timed by [wakeTimeoutMs] so a cold-wake retry budget
        // (multiple pushes over minutes) is not killed at the old 45 s.
        // v1.14.0: the condition is answeredOffer==null ("no offer ever") —
        // `pc == null` no longer matches, because a relay-retry rebuild
        // intentionally spends time with pc disposed between generations.
        scope.launch {
            delay(wakeTimeoutMs)
            if (!stopped && answeredOffer == null) {
                stopped = true
                // v1.23.52 (realtime audit RT-1): this client just wrote the
                // honest terminal "failed" — a later stop(byOwner=true)
                // (owner leaving the failed screen) must NOT overwrite
                // the doc with "stop"; the autopsy keeps its cause.
                terminalDocStatus = "failed"
                listener.onPhase(
                    "failed",
                    "The other phone did not respond — offline, force-closed, " +
                        "blocked by its battery manager, or still on an old " +
                        "app version (needs v1.7.0+)."
                )
                // v1.23.25 (audit W1): the ONE give-up path that never told
                // the kid. Every other abandonment (fail(), stop(byOwner),
                // camfail/capfail, the connect deadline, the DC + frame
                // watchdogs) writes a terminal status to the rt_sessions doc
                // — the wake timeout did not, so the doc stayed "pending"
                // forever after the owner's "did not respond". A LATE
                // delivery of this session's queued wake pushes (FCM
                // redelivery on a frozen ROM, or the kid's catch-up sweep)
                // then read a non-terminal doc and STARTED a session nobody
                // was watching anymore; with two attempts' pushes queued on
                // the kid it even REPLACED the newer, still-watched CHECK
                // session — the owner saw "ended the session — replaced by
                // a newer realtime command" on a phone that HAD woken.
                // Marking the doc failed makes the kid's staleness guard
                // (SignalHandler rt_ tri-state read) skip those late wakes
                // and also ends any kid-side zombie engine burn the moment
                // its status observer sees it. appScope: the write must
                // survive this client's teardown + scope.cancel below.
                val sid = sessionId
                if (sid != null) {
                    SignalApp.get(context).appScope.launch {
                        runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                            .onFailure { Log.w(TAG, "wake-timeout status write failed: ${it.message}") }
                    }
                }
                teardown()
            }
        }
    }

    // ---------------------------------------------------------------- pc

    private fun createPcAndAnswer(sessionId: String, offerSdp: String, forceRelay: Boolean) {
        submitToExecutor {
            if (stopped) return@submitToExecutor
            runCatching {
                // v1.14.0 REBUILD: a NEW offer means the kid replaced its
                // engine (relay-only retry). Invalidate the old observer and
                // dispose the old pc FIRST — its late CLOSED/FAILED events
                // must not be mistaken for this session ending.
                val epoch = pcEpoch.incrementAndGet()
                // v1.23.13 (realtime re-audit): the kid is retrying — stand
                // down any mid-stream loss timer the dead attempt armed; the
                // retry's own CONNECTED (or its 35 s connect deadline) owns
                // the rest of the window.
                linkLossDeadline?.cancel()
                // Audit round (high, rtclient#7 + #8): the old pc's swap
                // now runs under [nativeAccessLock] AND clears the track
                // collections BEFORE the dispose. Before: (a)
                // remoteAudioTracks kept the dead pc's AudioTracks until
                // the next FULL teardown, so setRemoteAudioMuted called
                // setEnabled/setVolume on freed natives after any relay
                // retry — a native crash on the very next mute toggle —
                // and attachedTrackIds pinned every disposed identity per
                // retry; (b) a main-thread sendControl/flipCamera that
                // captured dataChannel just before this swap could call
                // into the freed native mid-swap. The lock pairs with the
                // callers' synchronized sections; the clears go FIRST so
                // a concurrent muted-toggle iterator (snapshot-based on
                // CopyOnWriteArrayList) never sees a disposed native.
                synchronized(nativeAccessLock) {
                    remoteAudioTracks.clear()
                    attachedTrackIds.clear()
                    pc?.let { old ->
                        runCatching { old.close() }
                        runCatching { old.dispose() }
                    }
                    pc = null
                    dataChannel = null
                    controlChannel = null
                }
                // v1.15.0: counts are per-pc — a rebuild resets them so a
                // failure diag describes the pc that actually died.
                ownCandidates.clear()
                // v1.17.4 (audit): appliedCandidates too — the kid's relay
                // retry offer arrives on the SAME session doc, and every kid
                // candidate string we consumed for attempt 1 must become
                // eligible again for the NEW pc: the next snapshot
                // re-delivers the doc's whole candidate array, and without
                // this clear the fresh relay candidates that arrived while
                // pc == null (mid-rebuild window) stay consumed-but-never-
                // applied — exactly the pairs the retry needs. Old attempt-1
                // candidates re-applied to a relay-only pc simply cannot
                // pair (harmless).
                // v1.23.77 (deep-audit B-5b): the rebuild's clear holds the
                // shared lock — a collector add racing this line either
                // lands BEFORE it (and is wiped, correctly re-deliverable) or
                // AFTER it against the new pc's empty set (its task then
                // un-consumes on the identity mismatch).
                synchronized(appliedCandidatesLock) { appliedCandidates.clear() }
                pendingRemoteCandidates.clear()
                remoteDescriptionSet = false
                // v1.20.3: reset screen-frame watchdog flags on rebuild so a
                // relay-retry pc starts a fresh watchdog window when connected.
                screenWatchdogStarted = false
                // v1.22.2: the video-format report re-arms too — the retry
                // pc is a fresh receiver whose first decoded frame must be
                // reported again (the owner's live status line refreshes).
                videoFormatReported = false
                // v1.22.20: the net-quality monitor re-arms the same way,
                // and its rate/loss deltas restart from the new pc's
                // counters (cumulative stats reset with the receiver).
                netMonitorStarted = false
                netLastInBytes = -1L
                netLastInTs = 0L
                netLastRecv = -1L
                netLastLost = -1L
                netLastDecoded = -1L
                netLastDropped = -1L
                netLastFrozen = -1L
                gotDataChannelFrame = false
                // v1.21.5 (audit N3): dcOpened too — after a relay-retry
                // rebuild in CHECK mode the old flag kept
                // startDcOpenWatchdog() a no-op for the NEW pc, so a
                // second-generation blocked-SCTP session hung on "live"
                // until the kid's 10-min cap.
                dcOpened = false

                if (factory == null) {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions.builder(context)
                            .setEnableInternalTracer(false)
                            .createInitializationOptions()
                    )
                    val adm = JavaAudioDeviceModule.builder(context).createAudioDeviceModule()
                    audioModule = adm
                    factory = PeerConnectionFactory.builder()
                        .setAudioDeviceModule(adm)
                        .setVideoEncoderFactory(
                            DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
                        )
                        .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
                        .createPeerConnectionFactory()
                }

                val config = PeerConnection.RTCConfiguration(
                    // v1.21.11 (connection audit): kidIce fallback — when our
                    // own /api/turn fetch came up empty (this network blocking
                    // the endpoint), answer with the KID's shared credentials
                    // instead of STUN-only, so relay-only pairs can still form
                    // (the previously unfixable owner-relay=0 case). Creds are
                    // not IP-bound and live 12 h — the mirror of the kid-side
                    // ownerIce share from v1.15.1.
                    RealtimeEngine.iceServers() +
                        (dynamicIceServers.ifEmpty { sharedKidIce })
                ).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    // v1.15.0: answering the kid's relay-only retry in kind —
                    // host/srflx candidates on this side can never pair
                    // through an isolated same-WiFi router anyway.
                    iceTransportsType = if (forceRelay)
                        PeerConnection.IceTransportsType.RELAY
                    else PeerConnection.IceTransportsType.ALL
                    // v1.19.15 SMOOTHNESS (same trio as the kid engine): keep
                    // gathering candidates all session — when THIS phone's
                    // network changes mid-session, fresh candidates trickle to
                    // the session doc and the kid applies them (its
                    // onRemoteCandidate is dedup-protected), so ICE can switch
                    // to a working pair instead of the session dying. The
                    // receiving side is where the jitter-buffer setting
                    // actually bites: after a network hiccup the audio
                    // re-accelerates to real-time quickly instead of sounding
                    // stretched/robotic for seconds.
                    continualGatheringPolicy =
                        PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                    iceCandidatePoolSize = 4
                    audioJitterBufferFastAccelerate = true
                }
                pc = factory!!.createPeerConnection(config, newPcObserver(epoch))
                    ?: error("createPeerConnection returned null")
                // v1.14.0 AUDIO ROUTING: kinds that carry sound route the
                // output BEFORE the answer, so the very first frame is
                // already on the loud speaker (was: earpiece at call volume).
                // v1.22.16: KIND_CONTROL joins — the control session now
                // ships a microphone track from the kid (when its start was
                // trampoline-legal), so the owner hears the phone while
                // driving it. On a pre-v1.22.16 kid there is simply no
                // audio track to route — the call is harmless.
                // v1.23.86 (the "control e realtime er moto sound bere
                // jay" fix): the CONTROL session routes with
                // volumeFloors=false — NOT ONE volume write. The listen
                // kinds keep the v1.23.84 audibility floors; control is a
                // SCREEN session and must never change what the phone
                // sounds like. (The floors' log line names the shape.)
                if (kind == RealtimeService.KIND_AUDIO ||
                    kind == RealtimeService.KIND_CAM_AUDIO ||
                    kind == RealtimeService.KIND_SCREEN_AUDIO ||
                    kind == RealtimeService.KIND_CONTROL
                ) {
                    // Round 2 fix (rtclient#1): the apply + the routedAudio
                    // flag are ONE atomic step under [nativeAccessLock], and
                    // the flag is only set for a still-live session. Before,
                    // a teardown that read routedAudio on another thread
                    // between this apply and the flag write skipped its
                    // restore() — MODE_IN_COMMUNICATION + the pinned route
                    // stayed hijacked past the session. All apply/restore
                    // decision points now share this lock (setLoudspeaker,
                    // the CONNECTED re-assert, teardown x2), so the flag and
                    // the route effects can never disagree. The locked body
                    // is a few ms of AudioManager binder calls — no deadlock
                    // (RtAudioRoute never calls back).
                    synchronized(nativeAccessLock) {
                        if (!stopped) {
                            RtAudioRoute.apply(
                                context, speakerPref,
                                volumeFloors = kind != RealtimeService.KIND_CONTROL,
                            )
                            routedAudio = true
                        }
                    }
                }

                // v1.14.0: honest failure instead of "connecting" forever —
                // armed here, re-armed on every rebuild, cancelled on CONNECTED.
                scheduleConnectDeadline()

                pc!!.setRemoteDescription(
                    object : SdpObserver {
                        override fun onSetSuccess() {
                            // v1.21.10 (audit D): the ONE collector-path submit
                            // that still used a bare executor.execute — exactly
                            // the N1 class submitToExecutor was built for; a
                            // snapshot processed during teardown() could throw
                            // RejectedExecutionException on the signaling
                            // thread and crash the app.
                            submitToExecutor {
                                remoteDescriptionSet = true
                                val cur = pc
                                if (cur != null && pendingRemoteCandidates.isNotEmpty()) {
                                    val snapshot = ArrayList(pendingRemoteCandidates)
                                    pendingRemoteCandidates.clear()
                                    for (cStr in snapshot) {
                                        // v1.23.77 (deep-audit B-5b): locked
                                        // add — see [appliedCandidatesLock].
                                        val took = synchronized(appliedCandidatesLock) {
                                            appliedCandidates.add(cStr)
                                        }
                                        if (took) {
                                            RealtimeEngine.stringToCandidate(cStr)?.let { cand ->
                                                runCatching { cur.addIceCandidate(cand) }
                                            }
                                        }
                                    }
                                }
                                // v1.21.10 (audit D): capture the pc THIS
                                // answer chain belongs to. The old code used
                                // pc!! in the createAnswer/setLocalDescription
                                // callbacks — a teardown between the callbacks
                                // nulls the field (NPE) or closes the native
                                // handle (use-after-dispose native crash).
                                // runCatching wraps the whole chain the same
                                // way the outer builder does.
                                val answerPc = pc ?: return@submitToExecutor
                                runCatching {
                                    answerPc.createAnswer(object : SdpObserver {
                                        override fun onCreateSuccess(desc: SessionDescription) {
                                            runCatching {
                                                answerPc.setLocalDescription(
                                                    object : SdpObserver {
                                                        override fun onSetSuccess() {
                                                            scope.launch {
                                                                // v1.23.26: the answer write's
                                                                // failure was SILENT — the Result
                                                                // was discarded, so a denied/failed
                                                                // publish left the kid waiting for
                                                                // an answer that would never come
                                                                // while our 35 s connect deadline
                                                                // burned to the misleading "network
                                                                // is blocking the connection"
                                                                // verdict. One retry (the established
                                                                // candidate-flush shape), then the
                                                                // honest failure naming THIS phone's
                                                                // write as the broken link.
                                                                //
                                                                // v1.23.34: the same ladder as the
                                                                // candidate flush (3 attempts, 2 s /
                                                                // 4 s backoff) PLUS a channel KICK
                                                                // after a deadline TIMEOUT. WHY:
                                                                // the 2026-11-07/09 field failures —
                                                                // a silently-stalled Firestore gRPC
                                                                // channel made the FIRST publishAnswer
                                                                // hang forever, so this "retry then
                                                                // fail" NEVER RAN (the coroutine was
                                                                // parked inside .await()); the kid's
                                                                // 40 s watchdog then failed the
                                                                // session as "The other phone could
                                                                // not start the connection" while it
                                                                // was THIS phone's stalled write.
                                                                // publishAnswer is deadline-bounded
                                                                // now (8 s), and after a timeout the
                                                                // kick forces the channel to re-dial
                                                                // so the next attempt rides a fresh
                                                                // connection. Worst ladder: 8+2+8+4+8
                                                                // = 30 s, inside the kid's 40 s.
                                                                var sent = false
                                                                var attempt = 0
                                                                while (!sent && attempt < 3) {
                                                                    val res = RealtimeSignaling.publishAnswer(
                                                                        sessionId, desc.description
                                                                    )
                                                                    sent = res.isSuccess
                                                                    if (sent) break
                                                                    attempt++
                                                                    Log.w(
                                                                        TAG,
                                                                        "answer publish attempt " +
                                                                            "$attempt/3 failed: " +
                                                                            "${res.exceptionOrNull()?.message}"
                                                                    )
                                                                    if (attempt >= 3) break
                                                                    // v1.23.41: the deadline
                                                                    // was armed at pc creation
                                                                    // — 35 s can expire MID-
                                                                    // LADDER (worst ladder:
                                                                    // 8+2+8+4 = 22 s before
                                                                    // the last attempt even
                                                                    // starts) and race this
                                                                    // loop's own honest fail
                                                                    // with the misleading
                                                                    // "network is blocking"
                                                                    // verdict. Re-arm per
                                                                    // attempt (gen-guarded,
                                                                    // see deadlineGen) so
                                                                    // the LADDER's verdict is
                                                                    // the one that lands.
                                                                    scheduleConnectDeadline()
                                                                    if (RealtimeSignaling.isRpcTimeout(res)) {
                                                                        Log.w(
                                                                            TAG,
                                                                            "signaling write timed out — " +
                                                                                "kicking the Firestore channel " +
                                                                                "before the retry"
                                                                        )
                                                                        runCatching {
                                                                            RealtimeSignaling.kickChannel()
                                                                        }
                                                                    }
                                                                    delay(2_000L * attempt)
                                                                }
                                                                if (!sent && !stopped) {
                                                                    fail(
                                                                        "Could not deliver the connection " +
                                                                            "answer to the other phone — a network " +
                                                                            "problem on THIS phone. Try again."
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        override fun onCreateSuccess(p0: SessionDescription?) {}
                                                        override fun onCreateFailure(p0: String?) {}
                                                        override fun onSetFailure(p0: String?) {
                                                            fail("Could not finalize the connection.")
                                                        }
                                                    }, desc
                                                )
                                            }.onFailure {
                                                Log.w(TAG, "setLocalDescription after teardown: ${it.message}")
                                            }
                                        }
                                        override fun onSetSuccess() {}
                                        override fun onCreateFailure(error: String?) {
                                            fail("Could not answer the connection.")
                                        }
                                        override fun onSetFailure(error: String?) {}
                                    }, MediaConstraints())
                                }.onFailure {
                                    Log.w(TAG, "createAnswer after teardown: ${it.message}")
                                }
                            }
                        }
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {
                            fail("Bad connection offer from the other phone.")
                        }
                        override fun onSetFailure(p0: String?) {
                            fail("Bad connection offer from the other phone.")
                        }
                    },
                    SessionDescription(SessionDescription.Type.OFFER, offerSdp),
                )
            }.onFailure {
                Log.e(TAG, "answer setup failed", it)
                fail("Could not set up the direct connection.")
            }
        }
    }

    /**
     * v1.14.0: per-pc observer. `epoch == pcEpoch.get()` only while THIS pc
     * is the current one — a rebuild (new offer) or a FAILED-dispose bumps
     * the epoch and every older observer goes silent, so the pc we disposed
     * ourselves can never report "session ended".
     */
    private fun newPcObserver(epoch: Int): PeerConnection.Observer =
        object : PeerConnection.Observer {
            private fun current() = pcEpoch.get() == epoch

            override fun onIceCandidate(candidate: IceCandidate) {
                if (!current()) return
                ownCandidates.add(candidate.sdp)
                // v1.21.10 (audit E): batched through [candidateOut] — the
                // flush loop pushes whole bursts in one doc write.
                candidateOut.trySend(RealtimeEngine.candidateToString(candidate))
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                if (!current()) return
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        wasConnected = true
                        CrashGuard.crumb("realtime CONNECTED")
                        // v1.23.13 (realtime re-audit): the link is (back) up —
                        // stand down the mid-stream loss watchdog (a self-heal
                        // after a WiFi hand-off, or the kid's relay retry made
                        // it through).
                        linkLossDeadline?.cancel()
                        // v1.23.41: gen-bumped cancel — stands down every
                        // armed deadline body, including any a racing re-arm
                        // leaked (see deadlineGen).
                        cancelConnectDeadline()
                        // Re-assert the output route at media start — some
                        // ROMs reset routing when the audio unit spins up.
                        // v1.23.86: the CONTROL shape keeps its zero-volume
                        // guarantee on every re-assert too.
                        // Round 2 fix (rtclient#1): guard + apply under
                        // [nativeAccessLock] — see createPcAndAnswer's note.
                        synchronized(nativeAccessLock) {
                            if (routedAudio) {
                                RtAudioRoute.apply(
                                    context, speakerPref,
                                    volumeFloors = kind != RealtimeService.KIND_CONTROL,
                                )
                            }
                        }
                        listener?.onPhase("live", "")
                        // v1.15.0: which path actually won (direct vs TURN)
                        // and its measured RTT — the owner's answer to "why
                        // is it a bit slower": a relay detour costs some ms.
                        reportSelectedPair()
                        // v1.17.0: for the camera kinds, watch that video
                        // frames actually arrive — a connected-but-silent
                        // capturer (kid camera never opened, or opened then
                        // froze without ever calling onError) must end as an
                        // honest failure, not a black rectangle.
                        if (kind == RealtimeService.KIND_CAMERA ||
                            kind == RealtimeService.KIND_CAM_AUDIO ||
                            kind == RealtimeService.KIND_BACK_CAMERA
                        ) {
                            startNoFramesWatchdog()
                            // v1.22.2: report the ACTUAL incoming video
                            // resolution + fps once frames decode — the
                            // owner's verification that the full-sensor
                            // 4:3 view (not a cropped sub-mode) is live.
                            startVideoFormatReport()
                            // v1.22.20 SMOOTH VIDEO: watch THIS side's
                            // arrival quality every 5 s (loss / freezes /
                            // decode fps) — the owner-side half of the
                            // "whose network is bad" verdict, next to the
                            // kid's netinfo reports.
                            startNetMonitor()
                        }
                        // v1.17.3 (audit F1): the screen kinds stream JPEGs
                        // over the DATA CHANNEL, so framesDecodedNow() (RTP
                        // stats) sees NOTHING for them — and until now no
                        // watchdog covered them at all: a dead kid-side
                        // capture or a broken channel meant a LIVE black
                        // screen. The kid's 5-streak guard reports most
                        // cases instantly; this is the owner-side safety
                        // net (a silent pump, a channel that opened but
                        // delivers nothing).
                        // v1.22.0: KIND_CONTROL streams the same frames —
                        // the owner's EYES while their injected hand works;
                        // same watchdog, same guarantee.
                        if (kind == RealtimeService.KIND_SCREEN ||
                            kind == RealtimeService.KIND_SCREEN_AUDIO ||
                            kind == RealtimeService.KIND_CONTROL
                        ) startScreenFramesWatchdog()
                        // v1.21.4 (audit M10): in CHECK mode, also verify
                        // the DATA CHANNEL actually opens — see
                        // startDcOpenWatchdog().
                        if (kind == RealtimeService.KIND_CHECK) startDcOpenWatchdog()
                    }
                    PeerConnection.PeerConnectionState.FAILED -> {
                        // v1.23.33 (audit M-01): branch ORDER swapped. The old
                        // `!gotRtt` test came first, and gotRtt only ever turns
                        // true in CHECK mode — so every audio/camera/screen
                        // stream took the relay-retry branch even AFTER a live
                        // connection, and the v1.23.13 link-loss watchdog below
                        // was unreachable for exactly the streams it was built
                        // for (mid-stream death = stuck "live" card, wrong
                        // "network blocking" verdict). wasConnected wins now.
                        if (!stopped && wasConnected) {
                            // v1.23.13 (realtime re-audit): the link DIED
                            // mid-stream (post-connect FAILED = ICE consent
                            // expired — the other phone went silent without a
                            // clean close). Give the kid the full grace window
                            // to relay-retry or self-heal, then end honestly
                            // instead of sitting on a dead "live" card: when
                            // the kid app was KILLED (battery manager / swipe /
                            // plane mode) nothing else on ANY side will ever
                            // end this session — every other owner watchdog
                            // retired at the first frame long ago.
                            armLinkLossDeadline()
                        } else if (!stopped && !gotRtt) {
                            // v1.14.0: do NOT tear the client down — the kid's
                            // relay-only retry is arriving as a fresh offer.
                            // Drop only the dead pc (silently: bump epoch so
                            // its own CLOSED event is ignored) and keep
                            // listening for the retry.
                            pcEpoch.incrementAndGet()
                            pc?.let { dead ->
                                runCatching { dead.close() }
                                runCatching { dead.dispose() }
                            }
                            pc = null
                            dataChannel = null
                            controlChannel = null
                            listener?.onPhase(
                                "negotiating",
                                "Direct link blocked — waiting for the other phone " +
                                    "to retry through the TURN relay…"
                            )
                            scheduleConnectDeadline()
                        }
                    }
                    PeerConnection.PeerConnectionState.DISCONNECTED -> {
                        // v1.23.13 (realtime re-audit): a transient post-connect
                        // hiccup (WiFi hand-off, brief radio loss). Most heal
                        // on their own — continual gathering (v1.19.15) can
                        // even move the link onto a fresh pair. The grace
                        // window below is what decides if it never comes back;
                        // CONNECTED cancels it the moment it does.
                        if (!stopped && wasConnected) armLinkLossDeadline()
                    }
                    PeerConnection.PeerConnectionState.CLOSED -> {
                        if (!stopped) {
                            stopped = true
                            listener?.onPhase("stopped", "The other phone ended the session.")
                            teardown()
                        }
                    }
                    else -> Unit
                }
            }

            override fun onDataChannel(channel: DataChannel?) {
                if (!current()) return
                if (channel == null) return
                if (channel.label() == "rtc") {
                    // v1.22.1: the kid's RELIABLE control lane — per-command
                    // acks and session errors arrive here, safe from the
                    // frame lane's drop-if-stale behavior.
                    controlChannel = channel
                    // v1.23.77 (deep-audit B-5a): stamp the registration's
                    // epoch BEFORE registerObserver, so any callback can only
                    // ever observe a stamp that is already set.
                    controlDcObserverEpoch = epoch
                    channel.registerObserver(controlDcObserver)
                } else {
                    // Kid (offerer) created the "rt" lane — frames / pings.
                    dataChannel = channel
                    // v1.23.77 (deep-audit B-5a): same epoch stamp.
                    dcObserverEpoch = epoch
                    channel.registerObserver(dcObserver)
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                if (!current()) return
                val track = transceiver?.receiver?.track() ?: return
                if (!attachedTrackIds.add(track)) return // v1.23.70 (audit #9): twin-callback dedup
                if (track is VideoTrack) {
                    listener?.onVideoTrack(track)
                } else if (track is AudioTrack) {
                    // v1.23.56 LOCAL MUTE: remember the inbound audio track
                    // so the owner can silence it on THIS phone at any moment
                    // (see [setRemoteAudioMuted]). The mute state is applied
                    // HERE, at arrival — a relay-retry rebuild that swaps the
                    // track mid-session must not blast sound through a mute
                    // the user set a minute ago.
                    track.setEnabled(!remoteMuted)
                    track.setVolume(if (remoteMuted) 0.0 else 1.0)
                    // v1.23.57 (full audit R-8): re-check the epoch RIGHT
                    // before the add — a callback that passed the check above
                    // can still land after teardown()'s clear(), leaving a
                    // disposed native reachable for a later mute toggle.
                    if (current()) remoteAudioTracks.add(track)
                }
            }

            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                if (!current()) return
                val track = receiver?.track() ?: return
                if (!attachedTrackIds.add(track)) return // v1.23.70 (audit #9): twin-callback dedup
                if (track is VideoTrack) listener?.onVideoTrack(track)
                else if (track is AudioTrack) {
                    // v1.23.56: same capture on the legacy callback — which
                    // one fires depends on the negotiator's mood; both must
                    // guard the mute.
                    track.setEnabled(!remoteMuted)
                    track.setVolume(if (remoteMuted) 0.0 else 1.0)
                    // v1.23.57 (full audit R-8): same epoch re-check as
                    // onTrack — never add past a teardown's clear().
                    if (current()) remoteAudioTracks.add(track)
                }
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {}
            override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
        }

    private val dcObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            // v1.23.77 (deep-audit B-5a): epoch guard BEFORE touching the
            // channel field — a callback from a channel whose pc generation
            // was disposed (teardown disposes the pc before nulling the
            // field) must go silent instead of calling state() on freed
            // natives. See [dcObserverEpoch].
            if (pcEpoch.get() != dcObserverEpoch) return
            if (dataChannel?.state() == DataChannel.State.OPEN) {
                // v1.21.4 (audit M10): record the open + retire the
                // CHECK-mode watchdog that guards against a channel that
                // never opens.
                dcOpened = true
                dcWatchdog?.cancel()
                // For the check: ping as soon as the channel opens.
                if (kind == RealtimeService.KIND_CHECK) sendPing()
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            runCatching {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                if (buffer.binary) {
                    gotDataChannelFrame = true
                    listener?.onFrame(bytes)
                } else {
                    val message = String(bytes, Charsets.UTF_8)
                    // v1.17.0 THE BLACK-VIDEO FIX (owner side): the kid's
                    // engine now reports camera failures here. Until v1.16.x
                    // a dead camera on the kid meant a CONNECTED session with
                    // a black rectangle and no error anywhere — this message
                    // turns it into the honest failure the moment it happens,
                    // even while the session is already LIVE.
                    if (message.startsWith("camfail:")) {
                        val reason = message.removePrefix("camfail:").take(140)
                        if (!stopped) {
                            stopped = true
                            // v1.23.52 (RT-1): honest "failed" is terminal — see stop().
                            terminalDocStatus = "failed"
                            listener?.onPhase(
                                "failed",
                                "Connected, but the other phone's CAMERA did not start " +
                                    "($reason). Retry, or use a different camera mode / AUDIO."
                            )
                            val sid = sessionId
                            if (sid != null) {
                                SignalApp.get(context).appScope.launch {
                                    runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                                }
                            }
                            teardown()
                        }
                        return
                    }
                    if (message.startsWith("capfail:")) {
                        val reason = message.removePrefix("capfail:").take(140)
                        if (!stopped) {
                            stopped = true
                            // v1.23.52 (RT-1): honest "failed" is terminal — see stop().
                            terminalDocStatus = "failed"
                            listener?.onPhase(
                                "failed",
                                "Connected, but the other phone's SCREEN capture did not " +
                                    "start or stopped ($reason). Its Accessibility service " +
                                    "may have stopped — retry, or use a different mode / AUDIO."
                            )
                            val sid = sessionId
                            if (sid != null) {
                                SignalApp.get(context).appScope.launch {
                                    runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                                }
                            }
                            teardown()
                        }
                        return
                    }
                    if (message == "camswap_ack") {
                        // v1.20.1: instant ack — the kid is switching lenses
                        // (close+reopen can take 6 s+ on some camera HALs).
                        // Must be checked BEFORE "camswapped:"/failed — it is
                        // a distinct literal, but keeping the family together.
                        listener?.onCameraSideAck()
                        return
                    }
                    if (message.startsWith("camswapped:")) {
                        // v1.20.0: the kid finished the requested front<->back
                        // swap. Old owners never send "camswap" so they never
                        // see this; new owners get it within ~300 ms of the tap.
                        val side = message.removePrefix("camswapped:").take(10)
                        listener?.onCameraSide(side)
                        return
                    }
                    if (message.startsWith("camswap_failed:")) {
                        val reason = message.removePrefix("camswap_failed:").take(140)
                        listener?.onCameraSideFailed(reason)
                        return
                    }
                    // v1.22.15 WIDE VIEW: the kid applied / refused the live
                    // full-sensor capture toggle. "camwide:on 3264x2448@15",
                    // "camwide:off 1600x1200@24", "camwide_failed:<reason>".
                    if (message.startsWith("camwide:")) {
                        val rest = message.removePrefix("camwide:")
                        // v1.23.33 (audit L-04): anything that is neither
                        // "on" nor "off" used to land in a VALID "off" state
                        // — junk is dropped now, not reported.
                        val state = when {
                            rest.startsWith("on") -> "on"
                            rest.startsWith("off") -> "off"
                            else -> null
                        } ?: return
                        val detail = rest.removePrefix("on").removePrefix("off")
                            .trim().take(40)
                        listener?.onCameraWide(state, detail)
                        return
                    }
                    if (message.startsWith("camwide_failed:")) {
                        val reason = message.removePrefix("camwide_failed:").take(140)
                        listener?.onCameraWide("failed", reason)
                        return
                    }
                    // v1.22.15: the kid's camera-mode report (session start,
                    // flip, wide toggle) — shown under the live video so a
                    // "still cropped?" report is answerable from the screen.
                    if (message.startsWith("caminfo:")) {
                        val info = message.removePrefix("caminfo:").take(160)
                        listener?.onCameraInfo(info)
                        return
                    }
                    // v1.22.18: the honest frame meter — the camera's REAL
                    // output for the current mode (see engine FrameMeter).
                    if (message.startsWith("camactual:")) {
                        val info = message.removePrefix("camactual:").take(80)
                        listener?.onCameraActual(info)
                        return
                    }
                    // v1.22.20 SMOOTH VIDEO: the kid's 5 s uplink report —
                    // "netinfo:weak|up=310|bw=350|rtt=210|fps=15|816x612".
                    // The level names the CAMERA phone's send capacity; this
                    // phone's own arrival stats (onLocalNet) complete the
                    // "whose network is bad" verdict on screen.
                    if (message.startsWith("netinfo:")) {
                        val body = message.removePrefix("netinfo:").take(120)
                        val level = body.substringBefore('|')
                        if (level == "good" || level == "weak" || level == "bad") {
                            val detail = if (body.contains('|')) {
                                body.substringAfter('|')
                            } else ""
                            listener?.onRemoteNet(level, detail)
                        }
                        return
                    }
                    // v1.22.0 SCREEN CONTROL: the kid's per-command acks
                    // (v1.22.1: shared with the reliable "rtc" lane — an
                    // ack riding either lane lands the same way).
                    if (handleControlAckMessage(message)) return
                    // v1.23.27 UNLOCK RECORDS: the kid's ugrec chunks (both
                    // lanes — same choke-point rule as the acks).
                    if (handleUnlockRecordsMessage(message)) return
                    // v1.23.52 (UG-6): the kid's trail count — routes to the
                    // pull verdict the same way.
                    ControlProtocol.parseUgTotal(message)?.let {
                        listener?.onUnlockTotal(it)
                        return
                    }
                    // v1.22.0: session-level instant error from the kid
                    // (e.g. its display refused to light). Fail the phase
                    // the moment it arrives instead of waiting for the doc.
                    if (handleControlSessionError(message)) return
                    if (message.startsWith("pong:")) {
                        val sentAt = message.removePrefix("pong:").toLongOrNull() ?: return
                        if (!gotRtt) {
                            gotRtt = true
                            val rtt = SystemClock.elapsedRealtime() - sentAt
                            listener?.onRtt(rtt)
                            if (kind == RealtimeService.KIND_CHECK) {
                                // Check complete — close politely. v1.15.0: also
                                // write status=stop so the KID tears down NOW —
                                // before, its service lingered with a wake lock
                                // until the 10-minute cap for no reason at all.
                                stopped = true
                                listener?.onPhase("stopped", "")
                                val sid = sessionId
                                if (sid != null) {
                                    SignalApp.get(context).appScope.launch {
                                        runCatching { RealtimeSignaling.setStatus(sid, "stop") }
                                    }
                                }
                                teardown()
                            }
                        }
                        // Round 2 fix (rtclient#6): explicit return — the pong
                        // block used to fall out of the text branch as the
                        // last handler; the unknown-opcode trace below must
                        // not catch a consumed pong.
                        return
                    }
                    // Round 2 fix (rtclient#6): an unmatched text opcode used
                    // to vanish in total silence — a kid on a NEWER app
                    // version (or a corrupt line) left no trace in field
                    // logs, and version/opcode mismatches were undiagnosable.
                    // Every current-version line is matched above, so this
                    // cannot spam.
                    Log.i(
                        TAG,
                        "unrecognized rt-lane text (peer on a different app " +
                            "version?): ${message.take(60)}"
                    )
                }
            }.onFailure { Log.w(TAG, "owner DC message failed", it) }
        }
    }

    /**
     * v1.23.27 UNLOCK RECORDS: one choke point for the kid's ugrec: chunk
     * lines (both lanes route here). Assembles multi-chunk trails; a
     * COMPLETE trail fires [Listener.onUnlockRecords] exactly once.
     * Returns true when the message was consumed (even a malformed ugrec
     * line — it is ours, nobody else's business).
     */
    private fun handleUnlockRecordsMessage(message: String): Boolean {
        if (!message.startsWith(ControlProtocol.REC_PREFIX)) return false
        val gesture = runCatching { ugrecAssembler.feed(message) }.getOrNull()
        if (gesture != null) {
            listener?.onUnlockRecords(gesture)
        }
        return true
    }

    /**
     * v1.22.1: the kid's per-command control acks (ctl_ok / ctl_cancel /
     * ctl_fail) — one choke point shared by BOTH channel observers, so an
     * ack riding the reliable "rtc" lane lands exactly like one on "rt".
     * Returns true when the message was consumed.
     */
    private fun handleControlAckMessage(message: String): Boolean {
        val parsed = ControlProtocol.parseAck(message) ?: return false
        val (seq, ack) = parsed
        // v1.23.45 (audit R-4): duplicate acks for an already-acked seq are
        // consumed silently (see [ackedSeqs]) — seq 0 stays exempt.
        if (seq != 0L) {
            val fresh = synchronized(ackedSeqs) {
                val isNew = !ackedSeqs.containsKey(seq)
                if (isNew) ackedSeqs[seq] = Unit
                isNew
            }
            if (!fresh) {
                Log.i(TAG, "duplicate ctl ack seq=$seq — dropped")
                return true
            }
        }
        val outcome = when (ack) {
            ControlProtocol.Ack.Ok -> "ok"
            ControlProtocol.Ack.Cancelled -> "cancelled"
            is ControlProtocol.Ack.Failed -> "failed"
        }
        val detail = when (ack) {
            is ControlProtocol.Ack.Failed -> ack.reason
            else -> ""
        }
        listener?.onControlAck(seq, outcome, detail)
        return true
    }

    /**
     * v1.22.1: session-level instant control error ("ctrlerr:…") — one
     * choke point shared by BOTH channel observers. Fails the phase the
     * moment it arrives instead of waiting for the doc status. Returns
     * true when the message was consumed.
     */
    private fun handleControlSessionError(message: String): Boolean {
        if (!message.startsWith(ControlProtocol.ERR_PREFIX)) return false
        val reason = message.removePrefix(ControlProtocol.ERR_PREFIX).take(140)
        if (!stopped) {
            stopped = true
            // v1.23.52 (RT-1): honest "failed" is terminal — see stop().
            terminalDocStatus = "failed"
            listener?.onPhase(
                "failed",
                "Connected, but the other phone could not light " +
                    "its display for control ($reason). Retry, or use " +
                    "a different mode / AUDIO."
            )
            val sid = sessionId
            if (sid != null) {
                SignalApp.get(context).appScope.launch {
                    runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                }
            }
            teardown()
        }
        return true
    }

    /**
     * v1.22.1: the reliable "rtc" lane's observer — control acks and
     * session errors only (frames and camera chatter stay on "rt").
     */
    private val controlDcObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            // v1.23.77 (deep-audit B-5a): epoch guard — the reliable lane's
            // observer gets the same dispose-window protection as the frame
            // lane's (see [controlDcObserverEpoch]).
            if (pcEpoch.get() != controlDcObserverEpoch) return
            Log.i(TAG, "owner control channel: ${controlChannel?.state()}")
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return // control is text-only by design
            runCatching {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val message = String(bytes, Charsets.UTF_8)
                if (handleControlAckMessage(message)) return
                if (handleUnlockRecordsMessage(message)) return
                // v1.23.52 (UG-6): the kid's trail count rides whichever
                // lane is open — sendControlText PREFERS this reliable one.
                ControlProtocol.parseUgTotal(message)?.let {
                    listener?.onUnlockTotal(it)
                    return
                }
                if (!handleControlSessionError(message)) {
                    // Round 2 fix (rtclient#6): same version/opcode-mismatch
                    // trace as the rt lane — an unknown control-lane line
                    // was dropped in total silence before.
                    Log.i(
                        TAG,
                        "unrecognized rtc-lane text (peer on a different " +
                            "app version?): ${message.take(60)}"
                    )
                }
            }.onFailure { Log.w(TAG, "owner control-lane message failed", it) }
        }
    }

    /**
     * v1.20.0 FLIP CAMERA: ask the kid to switch its live voice+camera
     * lens front<->back. The request and the reply ride the session's own
     * data channel (the kid ignores unknown messages on older versions —
     * the caller's timeout covers that honestly). Returns false when the
     * control channel is not open (not live yet).
     */
    fun flipCamera(): Boolean = synchronized(nativeAccessLock) {
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        runCatching {
            dc.send(
                DataChannel.Buffer(
                    ByteBuffer.wrap("camswap".toByteArray(Charsets.UTF_8)),
                    false,
                )
            )
        }.isSuccess
    }

    /**
     * v1.22.15 WIDE VIEW: ask the kid to TOGGLE its live capture between
     * the normal in-cap mode and the sensor's FULL readout mode (the mode
     * the still-photo pipeline uses — the fix for HALs that center-crop
     * every listed "video" mode). The request rides the session's data
     * channel exactly like camswap; the reply arrives as camwide:on/off/
     * camwide_failed:. A pre-v1.22.15 kid silently ignores the message —
     * the caller's timeout covers that honestly. Returns false when the
     * channel is not open (not live yet).
     */
    fun toggleWideView(): Boolean = synchronized(nativeAccessLock) {
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        runCatching {
            dc.send(
                DataChannel.Buffer(
                    ByteBuffer.wrap("camwide".toByteArray(Charsets.UTF_8)),
                    false,
                )
            )
        }.isSuccess
    }

    /**
     * v1.22.0 SCREEN CONTROL: send one control command JSON to the kid
     * ("ctl:" + the caller's already-built JSON — the builders live in
     * ControlProtocol and the ViewModel picks the shape). Returns false
     * when the control channel is not open (not live yet) — the caller
     * surfaces that honestly instead of silently dropping the tap.
     */
    fun sendControl(commandJson: String): Boolean = synchronized(nativeAccessLock) {
        val payload = (ControlProtocol.MSG_PREFIX + commandJson)
            .toByteArray(Charsets.UTF_8)
        // v1.22.1: prefer the RELIABLE "rtc" lane when open — a tap / PIN
        // stroke can no longer be dropped or reordered by the frame lane's
        // partial reliability on a lossy link. Falls back to "rt" for
        // pre-v1.22.1 kids (same behavior as v1.22.0).
        val cc = controlChannel
        if (cc != null) {
            val open = runCatching { cc.state() == DataChannel.State.OPEN }
                .getOrDefault(false)
            if (open) {
                val sent = runCatching {
                    cc.send(DataChannel.Buffer(ByteBuffer.wrap(payload), false))
                }.getOrDefault(false)
                if (sent) return true
            }
        }
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        return runCatching {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(payload), false))
        }.isSuccess
    }

    // Audit round (high, rtclient#8): sendPing captures-and-calls under
    // [nativeAccessLock] like every other main-thread native touch — the
    // old bare capture could hold a reference across teardown's dispose.
    //
    // Audit round (high, rtclient#9): the CHECK's ping/pong used to be a
    // SINGLE exchange on the kid's LOSSY rt lane (ordered=false,
    // maxRetransmits=2 — RealtimeEngine.kt:697-701): one dropped ping OR
    // pong (2-3% per-message loss in the field) produced a false "the path
    // is half-open" verdict on ~5% of checks, and a dc.send() that returned
    // false or threw skipped the 10 s pong watchdog entirely (runCatching
    // swallowed the whole tail) — the check then hung "live" until the
    // 10-minute cap with no verdict at all. The ping is now sent up to 3
    // times (2.5 s apart) and the watchdog is armed REGARDLESS of any
    // send outcome.
    private fun sendPing() {
        val epochAtPing = synchronized(nativeAccessLock) {
            val dc = dataChannel ?: return
            if (dc.state() != DataChannel.State.OPEN) return
            // v1.23.47 (full-project audit F-20): the pc generation THIS ping
            // belongs to. A watchdog resumed after teardown()/rebuild must
            // stand down before touching a native (epoch bump).
            pcEpoch.get()
        }
        scope.launch {
            // Three attempts on the lossy lane: P(all three pings lost OR
            // every pong lost) at 3% per-message loss is ~0.03% — the false
            // half-open verdict is gone. Each attempt re-reads the field
            // under the lock and re-checks the epoch (a rebuild mid-loop
            // means the new pc arms its own watchdog on its own DC-open).
            for (attempt in 1..3) {
                if (stopped || gotRtt) return@launch
                if (pcEpoch.get() != epochAtPing) return@launch
                val sent = synchronized(nativeAccessLock) {
                    val d = dataChannel ?: return@launch
                    d.state() == DataChannel.State.OPEN && runCatching {
                        d.send(
                            DataChannel.Buffer(
                                ByteBuffer.wrap(
                                    ("ping:" + SystemClock.elapsedRealtime())
                                        .toByteArray(Charsets.UTF_8)
                                ),
                                false,
                            )
                        )
                    }.getOrDefault(false)
                }
                if (!sent) {
                    Log.w(TAG, "CHECK ping send failed (attempt $attempt)")
                }
                delay(2_500L)
            }
            // v1.18.0 (audit R1): the check's own pong timeout — armed now
            // NO MATTER what the sends did (the old runCatching skipped the
            // whole watchdog on a failed send). 3 x 2.5 s attempts + this
            // 2.5 s tail = the same 10 s ceiling as before. The connection
            // can be CONNECTED with the data channel open, yet the echo
            // never comes back (a half-open relay path, a channel that
            // opened but cannot deliver) — 10 s covers the round-trip on
            // any working path (measured: 40-300 ms typical, relay worst
            // cases ~2 s) with a wide margin.
            delay(2_500L)
            if (stopped || gotRtt) return@launch
            // v1.23.47 (audit F-20): our pc was disposed (teardown) or
            // replaced (rebuild) while we waited — stand down WITHOUT
            // touching any native object.
            if (pcEpoch.get() != epochAtPing) return@launch
            if (dataChannel?.state() != DataChannel.State.OPEN) return@launch
            if (pc?.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) return@launch
            stopped = true
            // v1.23.52 (RT-1): honest "failed" is terminal — see stop().
            terminalDocStatus = "failed"
            listener?.onPhase(
                "failed",
                "The connection came up but the round-trip echo never " +
                    "returned — the path is half-open. Try again or use a " +
                    "different network." + failureDiag()
            )
            val sid = sessionId
            if (sid != null) {
                SignalApp.get(context).appScope.launch {
                    runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                }
            }
            teardown()
        }
    }

    // ---------------------------------------------------------------- stop

    /**
     * Ends the session. [byOwner]=true writes status=stop so the kid phone
     * tears down too (used by the STOP button / ViewModel clear).
     */
    fun stop(byOwner: Boolean) {
        if (stopped && !byOwner) return
        stopped = true
        // v1.23.43 (audit R-STOPDOC): the owner leaving the screen after a
        // FAILED session (onCleared -> ownerGone -> stop(byOwner=true)) used
        // to overwrite the honest "failed" doc status with "stop" — the kid
        // was already gone but the session autopsy lost its cause. Only a
        // client that has not already written a terminal status may write
        // "stop".
        if (byOwner && terminalDocStatus == null) {
            val sid = sessionId
            if (sid != null) {
                SignalApp.get(context).appScope.launch {
                    // v1.23.52 (RT-1): same runCatching discipline as every
                    // other doc write — a NotFound on an already-deleted doc
                    // is noise, not a crash path.
                    runCatching { RealtimeSignaling.setStatus(sid, "stop") }
                }
            }
        }
        teardown()
    }

    private fun fail(message: String) {
        if (stopped) return
        stopped = true
        terminalDocStatus = "failed"
        CrashGuard.crumb("realtime failed: ${message.take(80)}")
        listener?.onPhase("failed", message)
        val sid = sessionId
        if (sid != null) {
            SignalApp.get(context).appScope.launch {
                runCatching { RealtimeSignaling.setStatus(sid, "failed") }
            }
        }
        teardown()
    }

    /** v1.14.0: switch this session's audio output — loud speaker <-> earpiece. */
    fun setLoudspeaker(on: Boolean) {
        speakerPref = on
        // v1.23.86: a CONTROL session's speaker switch stays a pure ROUTE
        // change — no volume side effects on any path.
        // Round 2 fix (rtclient#1): guard + apply under [nativeAccessLock] —
        // without the lock a toggle racing teardown could apply the route
        // AFTER teardown's restore, leaving the phone in
        // MODE_IN_COMMUNICATION with the speaker hijacked past the session.
        synchronized(nativeAccessLock) {
            if (routedAudio && !stopped) {
                RtAudioRoute.apply(
                    context, on,
                    volumeFloors = kind != RealtimeService.KIND_CONTROL,
                )
            }
        }
    }

    /**
     * v1.23.56: LOCAL playback mute for the live session — the owner's
     * clarified request. [muted]=true silences THIS phone's playback of the
     * other phone's sound (video keeps rendering, the session keeps
     * running, the other side keeps sending); false restores hearing.
     *
     * Implementation: disable + zero the volume of every remote AudioTrack
     * — the belt-and-braces pair, so even a WebRTC build where setEnabled
     * on a remote track is advisory still goes silent via the volume. The
     * state is remembered in [remoteMuted] so tracks arriving LATER (the
     * kid's relay-retry rebuild) are muted at arrival (see onTrack).
     * Speaker/earpiece routing is deliberately untouched — that choice
     * must survive an unmute instead of resetting to the default.
     */
    fun setRemoteAudioMuted(muted: Boolean) {
        remoteMuted = muted
        // Audit round (high, rtclient#7): the toggle iterates under
        // [nativeAccessLock] — a concurrent rebuild/teardown disposes
        // tracks only after its own locked clear, so this loop can never
        // reach a freed native (the pre-fix rebuild left exactly that
        // crash on the first mute toggle after a relay retry).
        synchronized(nativeAccessLock) {
            for (track in remoteAudioTracks) {
                runCatching {
                    track.setEnabled(!muted)
                    track.setVolume(if (muted) 0.0 else 1.0)
                }
            }
        }
        Log.i(TAG, "remote audio ${if (muted) "MUTED" else "unmuted"} " +
            "(${remoteAudioTracks.size} track(s), local playback only)")
    }

    /**
     * v1.14.0: not-CONNECTED-within-timeout watchdog. Re-armed by every new
     * offer (the kid's relay retry) and by every FAILED dispose; cancelled
     * the moment CONNECTED arrives. This is what finally ends the
     * "connecting forever" hang — the session either connects or fails
     * with the REAL reason.
     *
     * v1.23.41: generation-guarded (see [deadlineGen]) — with the new
     * re-arm sites a stale interleaved timer must never be able to kill a
     * LIVE session; only the NEWEST generation's body runs its verdict.
     */
    private fun scheduleConnectDeadline() {
        val gen = deadlineGen.incrementAndGet()
        connectDeadline?.cancel()
        connectDeadline = scope.launch {
            delay(Realtime.RT_CONNECT_TIMEOUT_MS)
            if (stopped) return@launch
            if (gen != deadlineGen.get()) return@launch // superseded — stand down
            // v1.23.43 (audit R-EXT): the belt the !wasConnected gate wears.
            // If ANY path still re-arms this timer over a live pc (a kid diag
            // write racing our CONNECTED cancel), the body must never shoot
            // a CONNECTED session — the same re-check armLinkLossDeadline
            // has carried since v1.23.13. The old body found stopped==false
            // and a matching gen 35 s later and killed a session that was
            // streaming fine, with the bogus "failed" verdict on top.
            if (wasConnected ||
                pc?.connectionState() == PeerConnection.PeerConnectionState.CONNECTED
            ) {
                Log.i(TAG, "connect deadline fired over a CONNECTED pc — standing down")
                return@launch
            }
            stopped = true
            terminalDocStatus = "failed"
            // v1.23.42: the verdict no longer blanket-blames the router.
            // The 2026-11-10 field report (the owner's screenshot: kid
            // host=3 srflx=4 relay=18, owner host=3 srflx=2 relay=6 — relay
            // allocated on BOTH sides, kidDiag frozen at its first line)
            // is the CLK-LX2 cloud-stall signature, not a phone-to-phone
            // block: the kid's app was alive and writing candidates, but
            // its session READS were stalled so it never even saw this
            // phone's answer. Telling the owner "the router blocks
            // phone-to-phone links, try mobile data" sent them chasing a
            // network problem that was not there. Discriminate on the
            // kid's own diag (written verbatim into the session doc):
            //  - the kid NEVER latched "answer received"
            //    ([kidSawAnswerEver], set by any observed diag carrying the
            //    marker) while its diag is non-blank = the kid wrote its
            //    startup lines, then went deaf — cloud-link stall on the
            //    KID phone. (Blank diag = a pre-v1.15 kid or a totally
            //    dead write path — keep the old verdict.)
            //  - kidDiag WITH "offer publish FAILED" = the kid's retry
            //    offer writes were refused — name it.
            //  - anything else = the old same-WiFi / relay-blocked text,
            //    which remains the honest read of a real P2P block.
            // The marker strings match the kid-side diag literals
            // (RealtimeService: "answer received — negotiating ICE" since
            // v1.23.26, "offer publish FAILED after 3 attempts" since
            // v1.23.40). The answer-receipt check reads the LATCH
            // [kidSawAnswerEver], not the latest text — kidDiag is a
            // rolling REPLACED field and a kid past the answer no longer
            // carries the marker.
            val kidDiag = lastSession?.kidDiag.orEmpty()
            val kidOfferPublishFailed = kidDiag.contains("offer publish FAILED")
            // v1.23.79 (the realtime field round): the 4th, honest branch.
            // When the kid's diag shows the relay-only retry ALREADY ran
            // ("attempt 2 started: relay-only engine" / "attempt 2
            // (relay-only) dead" are written verbatim by RealtimeService at
            // every retry step), the old generic text lied twice: it blamed
            // the SAME-WiFi router block while the kid had PROVEN relay
            // allocation worked (relay=18 candidates), and it never told the
            // owner the strongest lever that exists — the relay path itself
            // was tried and this network refused it on every path. That is
            // a network-level refusal, and the honest advice is the one that
            // fixes it in the field: move ONE phone to mobile data.
            val relayRetryTried = kidDiag.contains("attempt 2")
            val verdict = when {
                !kidSawAnswerEver && kidDiag.isNotBlank() ->
                    "The other phone is awake and its app is working, but it " +
                        "never received this phone's connection answer — its " +
                        "cloud link stalled (its session reads kept timing " +
                        "out). This is NOT the router blocking the phones. " +
                        "Tap the button again; if it keeps happening, restart " +
                        "the app on the other phone or move it to another " +
                        "network."
                kidOfferPublishFailed ->
                    "The other phone could not publish its connection offer " +
                        "(its cloud writes were refused). Tap the button " +
                        "again; if it keeps happening, check the other " +
                        "phone's network."
                relayRetryTried ->
                    "The relay path was tried too (the other phone rebuilt " +
                        "the connection as relay-only) and this network " +
                        "refused it on every path — the relay itself was " +
                        "available on both phones, so this is the network " +
                        "blocking the traffic, not a phone problem. The one " +
                        "fix that works in the field: put ONE phone on " +
                        "mobile data, then tap again."
                else ->
                    "The network is blocking the connection. This happens when BOTH " +
                        "phones are on the SAME WiFi (the router blocks phone-to-phone " +
                        "links) or the relay could not get through either. Try " +
                        "different networks — e.g. one phone on mobile data."
            }
            listener?.onPhase("failed", verdict + failureDiag())
            val sid = sessionId
            if (sid != null) {
                // v1.23.57 (full audit R-3): appScope, not this client's scope
                // — the terminal write must survive teardown + scope.cancel().
                SignalApp.get(context).appScope.launch {
                    runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                }
            }
            teardown()
        }
    }

    /**
     * v1.23.41: cancel the connect deadline AND retire every armed body —
     * bumping the generation stands down any timer a racing re-arm leaked,
     * so a live session can never be shot by a stale deadline (see
     * [deadlineGen]). Called at CONNECTED and at teardown.
     */
    private fun cancelConnectDeadline() {
        deadlineGen.incrementAndGet()
        connectDeadline?.cancel()
        connectDeadline = null
    }

    /**
     * v1.23.13 (realtime re-audit): MID-STREAM link-loss watchdog — the
     * missing owner-side bound. Armed on every post-connect
     * DISCONNECTED/FAILED, cancelled at the next CONNECTED (self-heal or the
     * kid's relay-retry rebuild — [createPcAndAnswer] cancels it too, so a
     * late retry offer never fights a stale timer) and at teardown.
     *
     * WHY: every other owner watchdog is a START-of-stream check —
     * no-frames and screen-frames retire at the FIRST frame, the connect
     * deadline is cancelled at CONNECTED, the net monitor only reports — and
     * a post-connect FAILED used to fall through the (!gotRtt) relay-retry
     * branch with NO other branch, a silent no-op. When the kid phone dies
     * mid-stream (EMUI battery-manager kill, app swiped away, plane mode) it
     * can never write the terminal session status and no retry offer is
     * coming: the owner's card sat on "Direct connection live" over a dead
     * link — silent audio / a frozen frame — until the user tapped STOP.
     * [Realtime.RT_LINK_LOSS_GRACE_MS] (45 s) is long enough for ICE
     * consent expiry (~30 s), a WiFi hand-off self-heal and a full
     * relay-retry rebuild, and far shorter than the kid-side 10-minute cap
     * that used to be the only bound on this scenario.
     */
    private fun armLinkLossDeadline() {
        linkLossDeadline?.cancel()
        linkLossDeadline = scope.launch {
            delay(Realtime.RT_LINK_LOSS_GRACE_MS)
            if (stopped) return@launch
            // Healed after the timer was armed but before this round ran?
            // (CONNECTED normally cancels the timer; this is the belt for a
            // race between the two.) A live pc means keep streaming.
            if (pc?.connectionState() == PeerConnection.PeerConnectionState.CONNECTED) {
                return@launch
            }
            fail(
                "The direct connection was lost mid-stream — the other phone " +
                    "went silent without ending the session (its app was probably " +
                    "closed or killed by the phone's battery manager, or it went " +
                    "offline). Tap the button again to start a new session."
            )
        }
    }

    /**
     * v1.15.0: the diagnosis block appended to every honest failure — the
     * kid's own report from the session doc plus THIS phone's counts. This
     * is what turns "wifi diye kaj kore na" into a one-look answer: which
     * side produced zero relay candidates is written right there.
     */
    private fun failureDiag(): String {
        val s = lastSession
        val kidReport = s?.kidDiag
        val kidCounts = RealtimeEngine.countCandidates(s?.kidCandidates ?: emptyList())
        val own = RealtimeEngine.countCandidates(ownCandidates)
        // v1.23.17 (realtime post-mortem): THIS phone had TURN servers
        // configured (own fetch or the kid's shared copy) yet produced ZERO
        // relay candidates — the dead-credential signature on the owner side
        // (the pre-v1.23.17 Worker could serve an already-expired credential
        // with a fresh-looking expiry, and this phone's cache honored the
        // lie). Drop the cache so the NEXT session re-fetches fresh ones.
        // Only ever reached on a FAILED session's report path, so nothing
        // in-flight is disturbed; a false positive (TURN merely network-
        // blocked) costs one ~1 s re-fetch next session.
        val relayConfigured =
            dynamicIceServers.any { srv -> srv.urls.any { it.startsWith("turn") } } ||
                sharedKidIce.any { srv -> srv.urls.any { it.startsWith("turn") } }
        if (relayConfigured && own.contains("relay=0")) {
            TurnCredentials.invalidate(context)
        }
        return buildString {
            if (!kidReport.isNullOrBlank()) {
                append("\nKid phone: ").append(kidReport)
            }
            append("\nKid candidates seen: ").append(kidCounts)
            append("\nThis phone: ").append(own)
            when {
                own.contains("relay=0") -> append(
                    " — this phone produced NO relay candidates: its network " +
                        "is blocking the TURN relay (or the credential fetch failed)"
                )
                kidCounts.contains("relay=0") -> append(
                    " — the kid phone produced NO relay candidates: its network " +
                        "is blocking the TURN relay"
                )
            }
        }
    }

    /**
     * v1.15.0: pc.getStats -> selected pair. Every layer wrapped in
     * runCatching — diagnostics must never break a live session.
     */
    private fun reportSelectedPair() {
        val p = pc ?: return
        runCatching {
            p.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    runCatching {
                        if (report == null) return
                        val stats = report.getStatsMap() as? Map<String, Any?> ?: return
                        // v1.23.33 (audit L-06): shared scanner — same
                        // predicate + verdict as the kid's netinfo and the
                        // inbound-net snapshot, one place to fix them all.
                        val sp = SelectedPairStats.scan(stats)
                        if (sp.pairId == null) return
                        val info = buildString {
                            append(sp.describeSide("owner", local = true))
                            append("; ")
                            append(sp.describeSide("kid", local = false))
                            if (sp.rttMs != null) {
                                append("; rtt ").append(sp.rttMs!!.toLong()).append(" ms")
                            }
                        }
                        Log.i(TAG, "selected pair: $info")
                        listener?.onPairInfo(info)
                    }.onFailure { Log.w(TAG, "stats parse failed: ${it.message}") }
                }
            })
        }.onFailure { Log.w(TAG, "getStats failed: ${it.message}") }
    }

    /**
     * v1.17.0: connected-but-black-video watchdog (owner side, defense in
     * depth behind the kid's camfail message). Polls pc.getStats every 2 s
     * for up to 10 s: if the inbound video track decoded ZERO frames the
     * whole time while the session is still live, fail honestly — "the
     * other phone's camera did not start". Any decoded frame cancels it.
     * Every layer is runCatching — a diagnostics path can never break a
     * healthy session.
     */
    private fun startNoFramesWatchdog() {
        scope.launch {
            // v1.21.10 (audit H4): UNREADABLE stats are no longer counted as
            // zero-frame evidence. The old loop incremented `polls` on every
            // round — including rounds where getStats itself failed (pc
            // mid-rebuild, native hiccup) — so 5 unreadable rounds in a row
            // (10 s) failed a LIVE session as "camera did not start" when
            // nothing was actually known. Now: only a READABLE zero counts
            // toward the 5-round verdict; 10 unreadable rounds (20 s) retire
            // the watchdog silently (the kid-side camfail message and the
            // CLOSED/FAILED events remain the safety nets).
            var zeroStreak = 0
            var unreadable = 0
            while (zeroStreak < 5 && unreadable < 10 && !stopped) {
                delay(2_000L)
                when (val decoded = framesDecodedNow()) {
                    null -> unreadable++
                    0L -> zeroStreak++
                    else -> return@launch
                }
            }
            if (stopped || zeroStreak < 5) return@launch
            // Still connected with zero decoded frames — but double-check the
            // connection state so a mid-poll disconnect is not misreported.
            val stillLive = pc?.connectionState() ==
                PeerConnection.PeerConnectionState.CONNECTED
            if (!stillLive) return@launch
            stopped = true
            // v1.23.52 (RT-1): honest "failed" is terminal — see stop().
            terminalDocStatus = "failed"
            listener?.onPhase(
                "failed",
                "Connected, but no video frames arrived from the other phone — " +
                    "its camera did not start. Retry, or use a different camera mode / AUDIO."
            )
            val sid = sessionId
            if (sid != null) {
                // v1.23.57 (full audit R-3): appScope, not this client's scope
                // — the terminal write must survive teardown + scope.cancel().
                SignalApp.get(context).appScope.launch {
                    runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                }
            }
            teardown()
        }
    }

    /**
     * v1.21.4 (audit M10): CHECK-mode data-channel watchdog. The ping (and
     * its 10 s pong watchdog) arm only from dcObserver.onStateChange when
     * the SCTP channel OPENS, and the connect deadline is cancelled at
     * CONNECTED — so a session that reaches CONNECTED while a middlebox
     * silently drops SCTP had NO remaining watchdog: "CHECKING…" until the
     * kid's 10-minute cap. If the channel is not open 15 s after CONNECTED,
     * fail honestly instead of hanging.
     */
    private fun startDcOpenWatchdog() {
        if (dcOpened || stopped) return
        dcWatchdog?.cancel()
        dcWatchdog = scope.launch {
            delay(15_000L)
            if (stopped || dcOpened || kind != RealtimeService.KIND_CHECK) return@launch
            // Still CONNECTED with no data channel — voice/video RTP paths
            // may still work, but the CHECK needs the channel. Fail it.
            // v1.23.52 (RT-1): honest "failed" is terminal — see stop().
            terminalDocStatus = "failed"
            listener?.onPhase(
                "failed",
                "Connected, but the data channel never opened — a network " +
                    "middlebox blocked it. Voice/video calls may still work.",
            )
            // v1.21.5 (audit N4): write the failure to the session doc too —
            // this was the ONE owner-side failure path that never told the
            // kid (which then burned its relay retry and stayed hot until the
            // 10-min cap). appScope write survives this client's teardown.
            val sid = sessionId
            if (sid != null) {
                SignalApp.get(context).appScope.launch {
                    runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                }
            }
            stop(byOwner = false)
        }
    }

    /**
     * v1.17.3 (audit F1): connected-but-no-SCREEN-frames watchdog — the
     * data-channel twin of [startNoFramesWatchdog]. The kid's screen pump
     * (v1.20.3) sends one JPEG roughly every 550 ms, so if CONNECTED and
     * NOTHING binary ever arrives for ~10 s, the capture on the other phone
     * is dead or the channel is broken: fail honestly instead of a black
     * rectangle. Any binary message cancels it (screen frames are the only
     * binary traffic on this channel). The kid-side 5-streak guard is the
     * primary fix; this net catches the cases it cannot report.
     */
    private fun startScreenFramesWatchdog() {
        if (screenWatchdogStarted) return
        screenWatchdogStarted = true
        scope.launch {
            var polls = 0
            while (polls < 5 && !stopped) {
                delay(2_000L)
                polls++
                if (gotDataChannelFrame) return@launch
            }
            if (stopped || gotDataChannelFrame) return@launch
            // Still connected with zero frames — but double-check the
            // connection state so a mid-poll disconnect is not misreported.
            val stillLive = pc?.connectionState() ==
                PeerConnection.PeerConnectionState.CONNECTED
            if (!stillLive) return@launch
            stopped = true
            // v1.23.57 (full audit R-3): honest "failed" is terminal — see
            // stop(); this was the one failure path that never set it, so a
            // later owner-side stop() could rewrite the doc to "stop" and
            // destroy the autopsy cause (the exact RT-1 regression class).
            terminalDocStatus = "failed"
            listener?.onPhase(
                "failed",
                "Connected, but no screen frames arrived from the other phone — " +
                    "its screen capture did not start (the Accessibility service may " +
                    "have stopped). Retry, or use a different mode / AUDIO."
            )
            val sid = sessionId
            if (sid != null) {
                // v1.23.57 (full audit R-3): route through appScope like every
                // other terminal write — it must survive this client's
                // teardown + scope.cancel().
                SignalApp.get(context).appScope.launch {
                    runCatching { RealtimeSignaling.setStatus(sid, "failed") }
                }
            }
            teardown()
        }
    }

    /**
     * v1.17.0: total framesDecoded across this pc's inbound RTP video
     * receivers, or null when stats cannot be read. Counting ALL inbound-rtp
     * entries that carry a framesDecoded member naturally ignores the audio
     * receiver (it has none). getStats is ASYNC — a CompletableDeferred
     * bridges the callback; suspendCancellableCoroutine's resume(null)
     * trips Kotlin's resume(value, onCancellation) overload resolution, the
     * deferred sidesteps it entirely.
     */
    private suspend fun framesDecodedNow(): Long? {
        val p = pc ?: return null
        val result = CompletableDeferred<Long?>()
        val queued = runCatching {
            p.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    val value = runCatching {
                        if (report == null) return@runCatching null
                        val stats = report.getStatsMap() as? Map<String, Any?> ?: return@runCatching null
                        var total = 0L
                        var sawVideo = false
                        for (anyS in stats.values) {
                            val s = anyS as? RTCStats ?: continue
                            if (s.getType() != "inbound-rtp") continue
                            val m = s.getMembers() as? Map<String, Any?> ?: continue
                            val fd = m["framesDecoded"] as? Number ?: continue
                            sawVideo = true
                            total += fd.toLong()
                        }
                        if (sawVideo) total else null
                    }.getOrNull()
                    if (result.isActive) result.complete(value)
                }
            })
        }.isSuccess
        if (!queued) result.complete(null)
        return result.await()
    }

    /**
     * v1.22.2 THE FULL-AREA VERIFICATION: poll inbound-rtp stats until the
     * video track has actually DECODED a frame, then hand the owner the
     * real resolution + frame rate — "Live video: 2048 × 1536 @ 14 fps".
     *
     * Why: the v1.22.2 capture change (largest 4:3 mode) is invisible to
     * its own success — a cropped sub-mode and the full readout both look
     * like "a live picture", only the world coverage differs (the user's
     * measured 30-40% vertical loss vs the snapshot). This one line under
     * the live video makes the difference verifiable in the field with no
     * logcat: big numbers = full sensor view flowing; small numbers = the
     * device still serves a cropped mode. Runs at most ~30 s, gives up
     * silently (a diagnostics path can never break a live session), and
     * never races the no-frames watchdog (independent coroutine, own
     * getStats call).
     *
     * v1.25.05 (round-9, "control er fps eto kom kno"): the report used
     * to latch on the FIRST stats read after the first decoded frame —
     * the encoder's RAMP-UP second, when inbound framesPerSecond still
     * reads single digits — and never move again, so a steady 15 fps
     * stream could show "@ 4 fps" for the whole session (and every
     * round-7 rebuild re-sampled a fresh ramp). The loop below now runs
     * in two phases with ONE delay + ONE stats-read call site: 2 s polls
     * until the first decoded frame, then [RtVideoLine.MAX_REFRESHES]
     * 10 s re-reads that move the line only when the ROUNDED truth moves
     * — it converges on the steady state instead of freezing in the
     * ramp. A dip is reported as honestly as the climb (the netinfo
     * line names the side); after the refresh window the line rests at
     * the settled value. (The single-call-site shape is also what keeps
     * this file's kotlinc gate histogram unchanged — the kotlinx-less
     * sandbox classpath turns every extra suspend call site inside a
     * launch block into an error line of the known cascade.)
     */
    private fun startVideoFormatReport() {
        if (videoFormatReported) return
        scope.launch {
            var polls = 0
            var refreshes = 0
            var lastKey: Triple<Int, Int, Int>? = null
            while (!stopped && (
                (lastKey == null && polls < 15) ||
                    (lastKey != null && refreshes < RtVideoLine.MAX_REFRESHES)
                )
            ) {
                delay(if (lastKey == null) 2_000L else 10_000L)
                if (lastKey == null) polls++ else refreshes++
                val fmt = inboundVideoFormatNow() ?: continue
                val (w, h, fps) = fmt
                val key = RtVideoLine.key(w, h, fps) ?: continue
                if (key != lastKey) {
                    if (lastKey == null) videoFormatReported = true
                    lastKey = key
                    Log.i(TAG, "inbound video format: $w x $h @ $fps fps")
                    listener?.onVideoFormat(RtVideoLine.line(w, h, fps))
                }
            }
        }
    }

    /**
     * v1.22.2: the inbound video track's current frame size + decode rate
     * from pc.getStats (inbound-rtp frameWidth/frameHeight/framesPerSecond),
     * or null when stats cannot be read yet. Same callback-bridging pattern
     * as [framesDecodedNow].
     */
    private suspend fun inboundVideoFormatNow(): Triple<Int, Int, Double>? {
        val p = pc ?: return null
        val result = CompletableDeferred<Triple<Int, Int, Double>?>()
        val queued = runCatching {
            p.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    val value = runCatching {
                        if (report == null) return@runCatching null
                        val stats = report.getStatsMap() as? Map<String, Any?> ?: return@runCatching null
                        for (anyS in stats.values) {
                            val s = anyS as? RTCStats ?: continue
                            if (s.getType() != "inbound-rtp") continue
                            val m = s.getMembers() as? Map<String, Any?> ?: continue
                            // Only the VIDEO receiver carries frameWidth.
                            val w = m["frameWidth"] as? Number ?: continue
                            val h = m["frameHeight"] as? Number ?: continue
                            val fps = (m["framesPerSecond"] as? Number)?.toDouble() ?: 0.0
                            return@runCatching Triple(w.toInt(), h.toInt(), fps)
                        }
                        null
                    }.getOrNull()
                    if (result.isActive) result.complete(value)
                }
            })
        }.isSuccess
        if (!queued) result.complete(null)
        return result.await()
    }

    /** v1.22.20: one inbound-video stats snapshot (cumulative counters
     *  where the spec counts cumulatively; -1 = this build does not
     *  expose the member — every consumer must treat -1 as unknown).
     *  v1.22.21: [viaRelay] — the selected candidate pair's ride (true =
     *  TURN relay, false = direct, null = this round could not tell). */
    private data class InboundNetSnapshot(
        val bytesReceived: Long,
        val packetsReceived: Long,
        val packetsLost: Long,
        val framesDecoded: Long,
        val framesDropped: Long,
        val freezeCount: Long,
        val framesPerSecond: Double,
        val rttMs: Double,
        val bwBps: Double,
        val viaRelay: Boolean? = null,
    )

    /**
     * v1.22.20 SMOOTH VIDEO / WHOSE NETWORK — the owner-side half of the
     * verdict. Every 5 s while live, read the inbound video's ARRIVAL
     * quality (packet loss, receive rate, decode fps, dropped frames and
     * freeze counter where this webrtc build exposes them) and hand it to
     * the listener.
     *
     * The level is deliberately EXPERIENCE-based, not capacity-based: a
     * soft-but-continuous picture means the kid's uplink throttled (the
     * kid's own netinfo already says "weak" — its report, its name), so
     * THIS side only cries when packets die ON ARRIVAL or the picture
     * stutters, which is what the owner's eyes actually suffer. That
     * split is what lets the screen name the honest side: clean arrival +
     * weak kid = CAMERA phone; loss/freeze on arrival = THIS phone.
     * Best-effort at every layer — a diagnostics path can never break a
     * live session.
     */
    private fun startNetMonitor() {
        if (netMonitorStarted) return
        netMonitorStarted = true
        // v1.22.3-style epoch tie: a relay-retry rebuild bumps pcEpoch,
        // which retires THIS coroutine on its next round (the rebuild also
        // re-arms netMonitorStarted, so the new pc's CONNECTED starts a
        // fresh one). Without the tie, two monitors would share the delta
        // baselines below and garble each other's rates.
        val epoch = pcEpoch.get()
        scope.launch {
            while (!stopped && pcEpoch.get() == epoch) {
                delay(5_000L)
                if (stopped || pcEpoch.get() != epoch) return@launch
                val snap = inboundNetNow() ?: continue
                val now = SystemClock.elapsedRealtime()
                // Receive rate over the window (cumulative bytes).
                var inKbps = -1
                if (netLastInBytes >= 0 && snap.bytesReceived > netLastInBytes &&
                    netLastInTs > 0
                ) {
                    val dt = (now - netLastInTs) / 1000.0
                    if (dt >= 1.0) {
                        inKbps = (
                            (snap.bytesReceived - netLastInBytes) * 8 /
                                dt / 1000.0
                            ).toInt()
                    }
                }
                // Loss over the window (lost / (received + lost)); a
                // negative delta (spec allows counter corrections) is
                // clamped to 0, never trusted as evidence.
                var lossPct = -1.0
                if (netLastRecv >= 0 && snap.packetsReceived >= 0 &&
                    snap.packetsLost >= 0
                ) {
                    val dRecv = snap.packetsReceived - netLastRecv
                    val dLost = (snap.packetsLost - netLastLost).coerceAtLeast(0)
                    val denom = dRecv + dLost
                    if (denom > 0) lossPct = dLost * 100.0 / denom
                }
                // Dropped-frame ratio over the window (decode-side
                // congestion evidence; unknown on builds without the
                // counter — -1 stays -1, never mistaken for 0%).
                var dropPct = -1.0
                if (netLastDropped >= 0 && snap.framesDropped >= 0 &&
                    netLastDecoded >= 0 && snap.framesDecoded >= 0
                ) {
                    val dDrop = (snap.framesDropped - netLastDropped).coerceAtLeast(0)
                    val dDec = (snap.framesDecoded - netLastDecoded).coerceAtLeast(0)
                    val denom = dDrop + dDec
                    if (denom > 0) dropPct = dDrop * 100.0 / denom
                }
                // Freeze events this window (freezeCount is cumulative
                // where exposed; 0 delta = none).
                val dFrozen = if (netLastFrozen >= 0 && snap.freezeCount >= 0) {
                    (snap.freezeCount - netLastFrozen).coerceAtLeast(0)
                } else -1L
                // Advance the baselines.
                if (snap.bytesReceived >= 0) {
                    netLastInBytes = snap.bytesReceived
                    netLastInTs = now
                }
                if (snap.packetsReceived >= 0) netLastRecv = snap.packetsReceived
                if (snap.packetsLost >= 0) netLastLost = snap.packetsLost
                if (snap.framesDecoded >= 0) netLastDecoded = snap.framesDecoded
                if (snap.framesDropped >= 0) netLastDropped = snap.framesDropped
                if (snap.freezeCount >= 0) netLastFrozen = snap.freezeCount

                // EXPERIENCE-based level: loss on arrival, freezes, or a
                // decode rate that has all but stopped. fps 0.0 exactly is
                // IGNORED (a sampling gap between stats rounds, not proof
                // of a freeze — the no-frames watchdog owns real silence).
                val fps = snap.framesPerSecond
                val bad = lossPct > 8.0 || (fps in 0.1..2.4)
                val weak = lossPct > 2.5 || dropPct > 15.0 ||
                    (fps in 0.1..4.9) || (dFrozen > 2)
                val level = when {
                    bad -> "bad"
                    weak -> "weak"
                    else -> "good"
                }
                val detail = buildString {
                    if (inKbps >= 0) append("in=").append(inKbps)
                    if (lossPct >= 0) {
                        append("|loss=").append(Math.round(lossPct * 10) / 10.0)
                    }
                    if (snap.rttMs >= 0) {
                        append("|rtt=").append(Math.round(snap.rttMs))
                    }
                    if (fps > 0) append("|fps=").append(Math.round(fps))
                    if (dropPct >= 0) append("|drop=").append(Math.round(dropPct))
                    if (dFrozen > 0) append("|frz=").append(dFrozen)
                    if (snap.bwBps > 0) {
                        append("|bw=").append((snap.bwBps / 1000).toInt())
                    }
                    // v1.22.21 PATH VERDICT: this phone's OWN read of the
                    // selected pair — the kid's netinfo carries the same
                    // "via=" member, and the two must agree (they look at
                    // the same pair from opposite ends). Either landing
                    // first is fine; the UI keeps the newest.
                    when (snap.viaRelay) {
                        true -> append("|via=relay")
                        false -> append("|via=direct")
                        null -> Unit
                    }
                }
                Log.i(TAG, "owner net: $level $detail")
                listener?.onLocalNet(level, detail)
            }
        }
    }

    /**
     * v1.22.20: the inbound video track's ARRIVAL counters from
     * pc.getStats (inbound-rtp + the selected candidate pair), or null
     * when stats cannot be read yet. Same callback-bridging pattern as
     * [inboundVideoFormatNow]. Members absent on a given webrtc build
     * stay -1 — never mistaken for a zero.
     */
    private suspend fun inboundNetNow(): InboundNetSnapshot? {
        val p = pc ?: return null
        val result = CompletableDeferred<InboundNetSnapshot?>()
        val queued = runCatching {
            p.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    val value = runCatching {
                        if (report == null) return@runCatching null
                        val stats =
                            report.getStatsMap() as? Map<String, Any?> ?: return@runCatching null
                        var snap: InboundNetSnapshot? = null
                        // v1.23.33 (audit L-06): pair + relay verdict from
                        // the ONE shared scanner (see SelectedPairStats).
                        val sp = SelectedPairStats.scan(stats)
                        for (anyS in stats.values) {
                            val s = anyS as? RTCStats ?: continue
                            val m = s.getMembers() as? Map<String, Any?> ?: continue
                            when (s.getType()) {
                                "inbound-rtp" -> {
                                    // Only the VIDEO receiver carries
                                    // frameWidth; the kind member is checked
                                    // when the build exposes it.
                                    val mediaKind = m["kind"] as? String
                                    if (mediaKind == "audio") continue
                                    if (mediaKind == null &&
                                        m["frameWidth"] == null
                                    ) continue
                                    if (snap == null) {
                                        snap = InboundNetSnapshot(
                                            bytesReceived = (m["bytesReceived"] as? Number)?.toLong() ?: -1L,
                                            packetsReceived = (m["packetsReceived"] as? Number)?.toLong() ?: -1L,
                                            packetsLost = (m["packetsLost"] as? Number)?.toLong() ?: -1L,
                                            framesDecoded = (m["framesDecoded"] as? Number)?.toLong() ?: -1L,
                                            framesDropped = (m["framesDropped"] as? Number)?.toLong() ?: -1L,
                                            freezeCount = (m["freezeCount"] as? Number)?.toLong() ?: -1L,
                                            framesPerSecond = (m["framesPerSecond"] as? Number)?.toDouble() ?: 0.0,
                                            rttMs = -1.0,
                                            bwBps = -1.0,
                                        )
                                    }
                                }
                            }
                        }
                        // v1.22.21: relay on EITHER end of the selected pair
                        // = a TURN allocation carries the bytes (ours or the
                        // kid's — the cloud bills either way); both ends
                        // readable and neither relay = DIRECT phone-to-phone.
                        val rtt = sp.rttMs ?: -1.0
                        val bw = sp.bwIncomingBps ?: -1.0
                        snap?.copy(rttMs = rtt, bwBps = bw, viaRelay = sp.viaRelay)
                    }.getOrNull()
                    if (result.isActive) result.complete(value)
                }
            })
        }.isSuccess
        if (!queued) result.complete(null)
        return result.await()
    }

    private fun teardown() {
        // v1.23.46 (audit F-07): compare-and-set — exactly one caller ever
        // runs this body, no matter how many threads race here. The
        // check-then-set on a volatile could interleave (both callers pass
        // the read before either writes), double-running the whole teardown
        // including the native dispose ladder (the SIGSEGV-grade shape the
        // audit flags; RealtimeEngine got the same fix class as stopOnce).
        if (!teardownOnce.compareAndSet(false, true)) return
        tornDown = true
        // v1.23.47 (audit F-20): retire the pc generation SYNCHRONONOUSLY,
        // before the executor turn below disposes the natives — every
        // epoch-checked watchdog (the pong timeout, the stats pollers)
        // stands down instead of racing the dispose/null window.
        pcEpoch.incrementAndGet()
        releaseSessionPower()
        // v1.23.41: gen-bumped cancel (see deadlineGen) — no leaked deadline
        // body may outlive the session.
        cancelConnectDeadline()
        // v1.23.13 (realtime re-audit): the mid-stream loss watchdog dies
        // with the session — scope.cancel() below would catch it too, but an
        // explicit cancel keeps the invariant readable.
        linkLossDeadline?.cancel()
        linkLossDeadline = null
        // Round 2 fix (rtclient#1): the restore decision + the flag now run
        // under [nativeAccessLock], paired with every apply site (see
        // createPcAndAnswer's note) — a setLoudspeaker/CONNECTED re-assert
        // that raced this read could re-apply the route AFTER the restore,
        // leaving MODE_IN_COMMUNICATION hijacked past the session.
        synchronized(nativeAccessLock) {
            if (routedAudio) {
                // v1.23.45 (audit R-9): the MIRROR GUARD the LIVE teardown has
                // carried since v1.14.0 (LiveAudioEngine.stop ->
                // realtimeOwnsRoute()). This teardown used to restore() the phone
                // to MODE_NORMAL + pre-session volumes UNCONDITIONALLY — when the
                // owner ran a LIVE (Firestore-relayed) audio session at the same
                // time, ending the realtime session yanked the route out from
                // under the still-playing LIVE stream (live audio went silent /
                // quiet until someone noticed). LIVE now marks the route busy in
                // RtAudioRoute.liveSessionActive for exactly its track's
                // lifetime; the last session out (either side) restores.
                if (!RtAudioRoute.liveSessionActive) {
                    runCatching { RtAudioRoute.restore(context) }
                } else {
                    Log.i(TAG, "audio route left in place — a LIVE session is still playing")
                }
                routedAudio = false
            }
        }
        dcWatchdog?.cancel()
        dcWatchdog = null
        // v1.23.56: drop the remote-audio references with the session —
        // the tracks die with the pc below; a stale reference would keep a
        // disposed native object reachable and let a late toggle touch
        // freed memory.
        remoteAudioTracks.clear()
        // v1.23.70 (audit #9): same disposal discipline for the dedup set —
        // a rebuilt pc mints fresh native tracks, the old identities are
        // dead weight (and would pin disposed natives).
        attachedTrackIds.clear()
        executor.execute {
            // v1.23.32 (audit H-06): capture the CURRENT references, then
            // null the FIELDS in the same executor turn that disposes them.
            // tornDown blocks new sessions, but a reader that still consults
            // pc / controlChannel / factory after teardown (a late stats
            // poll, a UI state read) used to reach a DISPOSED native object
            // -> native crash at session end. The fields now go null with
            // the object instead of pointing at freed memory.
            //
            // Audit round (high, rtclient#8): the fields now go null
            // BEFORE the natives are disposed, and the whole capture-null-
            // dispose sequence runs under [nativeAccessLock] — the
            // main-thread callers (sendControl / flipCamera / toggleWideView
            // / sendPing) capture-and-call under the same lock. The old
            // dispose-then-null order left a main-thread capture holding a
            // reference across the dispose: the exact use-after-free window
            // (audit-13/F-20 class) that @Volatile could narrow but never
            // close.
            synchronized(nativeAccessLock) {
                val pcLocal = pc
                val ccLocal = controlChannel
                val dcLocal = dataChannel
                val vsLocal = videoSource
                val shLocal = surfaceHelper
                val facLocal = factory
                val amLocal = audioModule
                controlChannel = null
                dataChannel = null
                pc = null
                videoSource = null
                surfaceHelper = null
                factory = null
                audioModule = null
                runCatching { ccLocal?.close() }
                runCatching { dcLocal?.close() }
                runCatching { pcLocal?.close() }
                runCatching { pcLocal?.dispose() }
                runCatching { vsLocal?.dispose() }
                runCatching { shLocal?.dispose() }
                runCatching { facLocal?.dispose() }
                runCatching { amLocal?.release() }
            }
            // Round 2 fix (rtclient#1): the belt for the caller-thread
            // restore above. This executor turn is ordered AFTER any queued
            // createPcAndAnswer task, so if that task applied the route
            // while teardown's caller-thread half read routedAudio==false
            // (the pre-fix orphan window), the flag is NOW true and the
            // route gets its restore here — after the natives (including the
            // audio module that held the mode) are gone. The caller-thread
            // path already nulled the flag after its own restore, so the
            // normal case still restores exactly once.
            synchronized(nativeAccessLock) {
                if (routedAudio) {
                    routedAudio = false
                    if (!RtAudioRoute.liveSessionActive) {
                        runCatching { RtAudioRoute.restore(context) }
                    }
                }
            }
            // v1.21.5 (audit N6): DELAY the shared EGL context release. The
            // UI's SurfaceViewRenderer was created with THIS eglContext and
            // is released at the NEXT recomposition — the old immediate
            // release usually won that race (renderer released AFTER its
            // shared context was destroyed → rare native crash at session
            // end). Two seconds comfortably covers a recomposition frame.
            Thread {
                try {
                    Thread.sleep(2_000L)
                } catch (_: InterruptedException) {
                }
                runCatching { eglBase.release() }
            }.apply { isDaemon = true }.start()
        }
        scope.cancel()
        executor.shutdown()
    }

    // ----------------------------------------------------------------
    // v1.23.20 (POWER & KEEP-ALIVE): owner-side session power.
    //
    // v1.23.69 (stability round): @Volatile + atomic generation — the
    // service got this in v1.23.57/R-7 but the client never did. These
    // fields are release-then-reassigned from the caller's thread
    // (start), the IO renewer, and the teardown path (WebRTC/main/IO):
    // a stale read on release could miss the renewer's fresh lock
    // (leaking a HELD lock until its 5-min window) and a lost counter
    // update let a stale timer release the LIVE session's Wi-Fi lock.
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var wifiLock: WifiManager.WifiLock? = null
    // v1.23.33 (audit L-01, CI compile fix): WifiLock has NO timeout
    // overload (unlike WakeLock.acquire(ms)) — the delayed release is a
    // Handler callback guarded by a generation counter so a session that
    // was released and re-acquired inside the window never has its NEW
    // lock stolen by the OLD timer.
    private val wifiLockGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val wifiTimeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** v1.23.53 (RT-B): the owner-side power renewer — re-takes the CPU
     *  window + pushes the wifi release forward every RT_LOCK_RENEW_MS
     *  while the client is live (no session cap anymore). */
    private var powerRenewer: kotlinx.coroutines.Job? = null

    private fun acquireSessionPower() {
        // v1.23.53 (RT-B): R-LOCK discipline + RENEWAL. The old
        // `if (wakeLock?.isHeld != true)` guard with a fixed 855 s window
        // existed to cover the kid's late start (wake ladder up to ~195 s)
        // plus the kid's then-10-minute cap. With the cap gone, a fixed
        // window is wrong in BOTH directions: too short for a long watch,
        // and inherited by a replacing client (the R-LOCK anti-pattern).
        // Fresh window every acquire, re-taken by the renewer below every
        // RT_LOCK_RENEW_MS while this client is not stopped — so a
        // nighttime listen with the phone in the pocket never dozes, no
        // matter how long the session runs.
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching {
            val pm = context.applicationContext
                .getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SignalReceiver::RtOwner",
            ).apply { acquire(Realtime.RT_LOCK_WINDOW_MS) }
        }.onFailure { Log.w(TAG, "owner wake lock failed: ${it.message}") }
        runCatching {
            val wm = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (wifiLock?.isHeld != true) {
                wifiLock = wm.createWifiLock(wifiLockMode(), "SignalReceiver::RtOwnerWifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            // v1.23.33 (audit L-01): the wifi lock times out through a
            // generation-guarded callback; v1.23.53: the renewer pushes it
            // forward one RT_LOCK_WINDOW_MS at a time — a crashed process
            // still loses it within one window.
            wifiLockGeneration.incrementAndGet()
            val gen = wifiLockGeneration.get()
            wifiTimeoutHandler.postDelayed({
                if (gen == wifiLockGeneration.get()) {
                    runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
                }
            }, Realtime.RT_LOCK_WINDOW_MS)
        }.onFailure { Log.w(TAG, "owner wifi lock failed: ${it.message}") }
        // v1.23.53 (RT-B): the renewer — dies at releaseSessionPower()
        // (every terminal path) and stands down the moment `stopped`
        // flips, so it can never outlive the client it powers.
        powerRenewer?.cancel()
        powerRenewer = scope.launch {
            while (!stopped) {
                delay(Realtime.RT_LOCK_RENEW_MS)
                if (stopped) break
                renewSessionPowerWindows()
            }
        }
    }

    /** v1.23.53 (RT-B): the owner-side renewal body — fresh CPU window +
     *  the wifi release pushed one more window out (see the kid-side
     *  RealtimeService.renewPowerWindows for the shape). */
    private fun renewSessionPowerWindows() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching {
            val pm = context.applicationContext
                .getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SignalReceiver::RtOwner",
            ).apply { acquire(Realtime.RT_LOCK_WINDOW_MS) }
        }.onFailure { Log.w(TAG, "owner wake lock renew failed: ${it.message}") }
        runCatching {
            wifiLockGeneration.incrementAndGet()
            val gen = wifiLockGeneration.get()
            wifiTimeoutHandler.postDelayed({
                if (gen == wifiLockGeneration.get()) {
                    runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
                }
            }, Realtime.RT_LOCK_WINDOW_MS)
        }.onFailure { Log.w(TAG, "owner wifi lock renew failed: ${it.message}") }
    }

    /** LOW_LATENCY on Android 10+; the deprecated HIGH_PERF below. */
    @Suppress("DEPRECATION")
    private fun wifiLockMode(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else
            WifiManager.WIFI_MODE_FULL_HIGH_PERF

    private fun releaseSessionPower() {
        // v1.23.53 (RT-B): stop the renewer FIRST — the session is ending,
        // nothing may re-take a window after this point.
        powerRenewer?.cancel()
        powerRenewer = null
        // Cancel any pending wifi timeout callback — the session is ending
        // NOW; the lock below is released here, not by a stale timer.
        wifiLockGeneration.incrementAndGet()
        wifiTimeoutHandler.removeCallbacksAndMessages(null)
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }
}
