package com.signal.receiver.realtime

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.signal.receiver.BuildConfig
import com.signal.receiver.admin.SecurityAdmin
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerationAndroid
import org.webrtc.CameraVideoCapturer
import org.webrtc.CapturerObserver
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
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.SdpObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * v1.7.0 REALTIME — kid-side WebRTC engine (the PUBLISHER).
 *
 * v1.14.0: [forceRelay] builds the PeerConnection with
 * iceTransportsType = RELAY — ONLY Cloudflare TURN relay candidates are
 * gathered. This is the automatic second attempt when the first (all
 * transports) attempt fails: on a WiFi network with client isolation / a
 * no-hairpin NAT (both phones on the SAME WiFi — the user's reported
 * failure), host candidates are blocked by the router and srflx candidates
 * share the same public IP which the router cannot loop back, so the ONLY
 * path that can ever work is the relay — and forcing it also stops ICE
 * from wasting time on pairs that are guaranteed to fail.
 */
/**
 * v1.23.33 (audit L-06): the ONE selected-pair scanner. The selected-pair
 * predicate and the relay verdict existed as THREE hand-copied getStats
 * walkers (owner pair report, owner inbound-net snapshot, kid netinfo) and
 * had already drifted — a future fix must land here once, not three times.
 * Pure: operates on any RTCStatsReport map, never throws, never touches
 * engine/client state.
 */
class SelectedPairStats(
    val pairId: String? = null,
    val rttMs: Double? = null,
    val bwIncomingBps: Double? = null,
    val bwOutgoingBps: Double? = null,
    val localCandidateId: String? = null,
    val remoteCandidateId: String? = null,
    val localType: String? = null,
    val remoteType: String? = null,
    val localUrl: String? = null,
    val remoteUrl: String? = null,
) {
    /** true = a TURN allocation carries the pair (either end relay — the
     *  cloud bills either way); false = both ends readable, neither relay
     *  (direct phone-to-phone); null = candidate types unreadable. */
    val viaRelay: Boolean?
        get() = when {
            localType == "relay" || remoteType == "relay" -> true
            localType != null || remoteType != null -> false
            else -> null
        }

    /** Diagnostics text for one side: "owner: relay via turn:..." /
     * "kid: srflx" — the exact shape the owner's pair report always used. */
    fun describeSide(label: String, local: Boolean): String {
        val typ = if (local) localType else remoteType
        val url = if (local) localUrl else remoteUrl
        return if (typ == "relay" && url != null) "$label: relay via $url"
        else "$label: ${typ ?: "?"}"
    }

    companion object {
        /** The predicate every scanner must agree on: `selected` when the
         *  build exposes it, otherwise nominated + succeeded. */
        fun isSelected(m: Map<String, Any?>?): Boolean {
            val selected = m?.get("selected") as? Boolean
            val nominated = m?.get("nominated") as? Boolean
            val state = m?.get("state") as? String
            return selected == true || (nominated == true && state == "succeeded")
        }

        /** Single pass over the whole stats map (order is unspecified, so
         *  candidates are collected wherever they appear and resolved after
         *  the loop). Returns a stats object with nullable fields — a
         *  missing pair is not an error. */
        fun scan(stats: Map<String, Any?>): SelectedPairStats {
            var pairId: String? = null
            var rttMs: Double? = null
            var bwIn: Double? = null
            var bwOut: Double? = null
            var localId: String? = null
            var remoteId: String? = null
            val types = HashMap<String, String>()
            val urls = HashMap<String, String>()
            for (anyS in stats.values) {
                val s = anyS as? org.webrtc.RTCStats ?: continue
                val m = s.getMembers() as? Map<String, Any?> ?: continue
                when (s.getType()) {
                    "local-candidate", "remote-candidate" -> {
                        (m["candidateType"] as? String)?.let { types[s.getId()] = it }
                        (m["url"] as? String)?.takeIf { it.isNotBlank() }
                            ?.let { urls[s.getId()] = it }
                    }
                    "candidate-pair" -> {
                        if (pairId == null && isSelected(m)) {
                            pairId = s.getId()
                            (m["currentRoundTripTime"] as? Number)
                                ?.let { rttMs = it.toDouble() * 1000 }
                            (m["availableIncomingBitrate"] as? Number)
                                ?.let { bwIn = it.toDouble() }
                            (m["availableOutgoingBitrate"] as? Number)
                                ?.let { bwOut = it.toDouble() }
                            localId = m["localCandidateId"] as? String
                            remoteId = m["remoteCandidateId"] as? String
                        }
                    }
                }
            }
            return SelectedPairStats(
                pairId = pairId, rttMs = rttMs,
                bwIncomingBps = bwIn, bwOutgoingBps = bwOut,
                localCandidateId = localId, remoteCandidateId = remoteId,
                localType = localId?.let { types[it] },
                remoteType = remoteId?.let { types[it] },
                localUrl = localId?.let { urls[it] },
                remoteUrl = remoteId?.let { urls[it] },
            )
        }
    }
}

class RealtimeEngine(
    private val context: Context,
    private val kind: String,
    private val listener: EngineListener,
    private val extraIceServers: List<PeerConnection.IceServer> = emptyList(),
    private val forceRelay: Boolean = false,
    /** v1.22.16: KIND_CONTROL's microphone audio track. Best-effort by
     *  design: true only when the session was started through the overlay
     *  trampoline (a resumed activity) AND RECORD_AUDIO is granted — the
     *  two conditions under which a microphone-typed start is legal on
     *  Android 14's "while-in-use" enforcement. False (background-started
     *  control, or permission revoked) keeps the session EXACTLY as it was
     *  before v1.22.16: screen frames only, no audio track, no wasted
     *  bandwidth on a track that would carry silence. */
    private val micEnabled: Boolean = false,
) {
    interface EngineListener {
        /** Local SDP offer is ready to be published to the session doc. */
        fun onLocalOffer(sdp: String)

        /** One local ICE candidate (trickled) to publish. */
        fun onLocalCandidate(candidate: String)

        /** connecting | connected | failed | closed */
        fun onStateChanged(state: String)

        /** Check mode: the owner's ping timestamp echoed back (unused here). */
        fun onPong(timestampMs: Long)

        /**
         * v1.15.0: the SELECTED candidate pair once CONNECTED, from
         * pc.getStats — e.g. "kid: relay via turn:...; owner: relay; rtt 63 ms".
         * Default no-op so existing listeners keep compiling.
         */
        fun onSelectedPair(info: String) {}

        /**
         * v1.17.0: the camera failed to open or froze while streaming.
         * THE black-video fix: until now the capturer was built with a NULL
         * events handler (createCapturer(name, null)), so a camera that
         * failed to open (HAL busy, device held elsewhere, dead camera
         * service) failed COMPLETELY SILENTLY — the session connected, the
         * owner's screen stayed black, and nobody on either side was told.
         * The service overrides this to fail the session honestly.
         * Default no-op so existing listeners keep compiling.
         */
        fun onCameraError(reason: String) {}

        /**
         * v1.22.0 SCREEN CONTROL: one owner-issued control command arrived
         * over the data channel ("ctl:{json}"). The service routes it into
         * the accessibility service's gesture injector and sends the ack
         * back on this same channel. Default no-op so existing listeners
         * keep compiling.
         */
        fun onControlCommand(cmd: ControlProtocol.Command) {}
    }

    companion object {
        private const val TAG = "RealtimeEngine"

        /**
         * v1.18.0 (audit R4): data-channel backpressure ceiling. If the
         * channel already holds more than this many unread bytes, the
         * network is slower than the capture cadence — a late frame is
         * worthless on this unordered/unreliable channel (the newest one
         * wins), so the frame is DROPPED instead of queued. 256 KB ≈ 4
         * screen frames (≤ 60 KB each) — small enough that the owner's
         * display stays within ~1 s of live, large enough to absorb a
         * short burst.
         */
        const val MAX_BUFFERED_BYTES = 256 * 1024

        /**
         * v1.10.7: static ICE list is STUN-only. The old free
         * openrelay.metered.ca TURN entries were REMOVED — that service is
         * dead (DNS -> TEST-NET placeholder) and a dead TURN only wastes
         * ICE gathering time. Real relay capacity now comes from
         * [TurnCredentials] (Cloudflare's anycast TURN via the Worker's
         * /api/turn), merged in by whoever builds the PeerConnection.
         */
        fun iceServers(): List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302")
                .createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302")
                .createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478")
                .createIceServer(),
        )

        /**
         * v1.10.7 — parse the `{"iceServers":[…]}` JSON served by
         * /api/turn into WebRTC ICE servers (urls may be a string or an
         * array; username/credential are optional per entry — e.g. the
         * STUN entries have none). Null on any malformed input; callers
         * treat that as "no dynamic TURN this session".
         */
        fun parseIceServersJson(json: String?): List<PeerConnection.IceServer>? = runCatching {
            if (json.isNullOrBlank()) return null
            val arr = org.json.JSONObject(json).getJSONArray("iceServers")
            val out = ArrayList<PeerConnection.IceServer>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val urlsRaw: Any = o.opt("urls") ?: continue
                val urls: List<String> = when (urlsRaw) {
                    is String -> if (urlsRaw.isBlank()) continue else listOf(urlsRaw)
                    is org.json.JSONArray ->
                        (0 until urlsRaw.length())
                            .mapNotNull { idx -> urlsRaw.optString(idx).takeIf { it.isNotBlank() } }
                    else -> continue
                }
                if (urls.isEmpty()) continue
                val builder = PeerConnection.IceServer.builder(urls)
                o.optString("username").takeIf { it.isNotBlank() }?.let { builder.setUsername(it) }
                o.optString("credential").takeIf { it.isNotBlank() }?.let { builder.setPassword(it) }
                out.add(builder.createIceServer())
            }
            out
        }.getOrNull()

        /** "sdpMid|sdpMLineIndex|sdp" — ICE SDP never contains '|'. */
        fun candidateToString(c: IceCandidate): String =
            "${c.sdpMid}|${c.sdpMLineIndex}|${c.sdp}"

        fun stringToCandidate(s: String): IceCandidate? {
            val parts = s.split("|", limit = 3)
            if (parts.size != 3) return null
            val index = parts[1].toIntOrNull() ?: return null
            return IceCandidate(parts[0], index, parts[2])
        }

        /**
         * v1.15.0 DIAGNOSTICS: "host=2 srflx=2 relay=2" for a set of
         * candidate strings (the SDP part carries " typ host|srflx|relay").
         * Works for BOTH local (gathered) and remote (signaling doc)
         * candidates — this is how each side reports how many RELAY
         * candidates it actually produced, the number that decides whether
         * a same-WiFi (router-isolated) link can ever work.
         */
        fun countCandidates(sdps: Collection<String>): String {
            var host = 0; var srflx = 0; var relay = 0; var prflx = 0
            val typ = Regex("\\btyp (host|srflx|relay|prflx)")
            for (s in sdps) {
                when (typ.find(s)?.groupValues?.getOrNull(1)) {
                    "host" -> host++
                    "srflx" -> srflx++
                    "relay" -> relay++
                    "prflx" -> prflx++
                }
            }
            return buildString {
                append("host=").append(host)
                append(" srflx=").append(srflx)
                append(" relay=").append(relay)
                if (prflx > 0) append(" prflx=").append(prflx)
            }
        }
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val eglBase = EglBase.create()
    private var factory: PeerConnectionFactory? = null
    private var audioModule: JavaAudioDeviceModule? = null
    private var audioSource: AudioSource? = null
    private var videoSource: VideoSource? = null
    private var videoCapturer: CameraVideoCapturer? = null
    /** v1.23.19: the camera-block parent-override guard for camera kinds —
     *  null unless the owner had blocked this phone's camera when the
     *  session started (then it holds the lifted block until stop()
     *  restores it). Never touched by the audio/screen/control kinds. */
    private var cameraGate: AutoCloseable? = null

    /** v1.20.0: which way the open capturer faces (null = no camera session).
     *  Set at start for EVERY camera kind and kept current by the live
     *  front<->back swap so the next swap always knows where it is. */
    private var cameraFacingFront: Boolean? = null

    /** v1.20.0: the camera device name currently open — needed to revert
     *  to the previous lens if a swap fails mid-flight. */
    private var currentCameraName: String? = null

    /** v1.22.15 WIDE VIEW: capture at the sensor's FULL readout mode
     *  (usually the largest listed size, e.g. 3264x2448) instead of the
     *  in-cap "video" mode. WHY: four field reports on the user's kid
     *  phone proved its HAL center-CROPS every listed mode under the old
     *  3.1 MP encoder cap (1280x960 crop, 1920x1080 height crop, and the
     *  1600x1200 that v1.22.12 picked) — while the still-photo pipeline
     *  (CameraX, full readout) shows the whole area ("snapshot e onek
     *  boro jayga"). The WebRTC adapter downscales whatever comes in to
     *  the same ~VGA encode target, so capturing the big mode costs only
     *  camera/GPU bandwidth — the FOV is finally the honest full one.
     *  Toggled live by the owner ("camwide" data-channel message) and
     *  auto-enabled at start when the in-cap choice is suspiciously small
     *  relative to the sensor's native readout (see startCaptureFullFov). */
    @Volatile
    private var wideMode = false

    /** v1.22.15: the last camera-mode report destined for the owner
     *  ("caminfo:…"). At session start the data channel is not OPEN yet,
     *  so the report is queued here and flushed from onStateChange(OPEN). */
    @Volatile
    private var pendingCamInfo: String? = null

    private var surfaceHelper: SurfaceTextureHelper? = null

    /** v1.22.3 (audit H14): pc is written on the engine executor and read
     *  from WebRTC signaling threads (SDP callbacks, getStats) and the
     *  frame pump — @Volatile so no thread ever acts on a stale reference. */
    @Volatile
    private var pc: PeerConnection? = null

    /** v1.22.3 (audit H14): same cross-thread visibility for the channels
     *  (written on the executor, read by WebRTC observers + the pump). */
    @Volatile
    private var dataChannel: DataChannel? = null

    /**
     * v1.22.1: the RELIABLE control lane ("rtc") — ordered + fully
     * reliable, CONTROL-kind sessions only. See the creation-site comment
     * in [start] for why commands must NOT ride the frame lane.
     */
    @Volatile
    private var controlChannel: DataChannel? = null
    private val appliedCandidates = HashSet<String>()
    /** v1.20.3: candidates that arrived before pc / remoteDescription was
     *  ready — queued on the engine executor and flushed in onRemoteAnswer
     *  so early trickle candidates are never silently dropped. */
    private val pendingRemoteCandidates = ArrayList<String>()
    private var remoteDescriptionSet = false

    /** v1.15.0: this engine's OWN gathered candidates (SDP strings) — the
     *  relay count answers "did the TURN allocation actually work here?". */
    private val ownCandidates = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var stopped = false

    /**
     * v1.23.77 (deep-audit B-6): set at the TOP of stop()'s executor turn
     * — BEFORE any native dispose — and reset at engine start. Every
     * sender checks it immediately before its native state()/send()/
     * bufferedAmount() call and takes its existing failure/false path when
     * set: stop()'s executor disposes the pc/channels BEFORE nulling the
     * fields, and a sender reading the field in that window reached freed
     * natives (the null-guards v1.23.57 added only fire AFTER the nulls
     * land). This NARROWS the window exactly like the client-side epoch
     * guards, it does not fully close it — a sender that passes the check
     * can still be preempted mid-native-call by the dispose; the full
     * closure would need a lock around every native call, and taking a
     * lock around calls that WebRTC's own callbacks also reach is the
     * classic native deadlock recipe (a callback holding the signaling
     * thread blocked on our lock while we wait on the executor).
     */
    @Volatile
    private var nativesFreed = false

    /**
     * v1.23.43 (all-situations realtime audit, R-STOP): the stop() single-shot
     * latch. [stopped] above is a volatile FLAG (read by every callback
     * guard), not a lock — the old `if (stopped) return; stopped = true`
     * check-then-act let two concurrent stoppers (the session coroutine's
     * finally on Dispatchers.IO and onDestroy on the main thread) BOTH pass
     * the guard in the same window and double-enqueue the native teardown
     * below — a second dispose() pass over already-freed natives
     * (SIGSEGV-grade inside libjingle, which no CrashGuard can catch). The
     * CAS guarantees exactly one enqueuer.
     */
    private val stopOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * v1.22.3 (audit H14 — the RealtimeClient v1.14.0 pcEpoch port): the
     * SDP offer chain's callbacks arrive on WebRTC's signaling thread and
     * used to dereference the SHARED `pc` field (pc!!…) — after stop()
     * disposed that pc, a late onCreateSuccess / onSetSuccess hit a dead
     * native object (use-after-free class). The engine never rebuilds its
     * pc (a relay retry builds a whole NEW engine), so a monotonic counter
     * bumped once in stop() is enough: callbacks capture it at pc-build
     * time and go silent the moment it moves.
     */
    private val pcEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    // ---------------------------------------------------------------- public

    /** Build everything and create the SDP offer (delivered via callbacks). */
    fun start() {
        // v1.23.77 (deep-audit B-6): a fresh engine starts with its natives
        // alive — the flag only ever means "THIS engine's executor turn has
        // begun freeing them" (see the field's own comment).
        nativesFreed = false
        // v1.23.69 (stability round): the last unguarded enqueue. A stop()
        // that wins the buildEngine -> .also { start() } race (session
        // finally answering a late FAILED) can complete the executor
        // shutdown BEFORE this executes — the bare execute() then threw
        // RejectedExecutionException on the CALLER's thread, which on the
        // relay-retry path is a WebRTC native thread (outside every
        // coroutine + CrashGuard layer: uncaught, process-fatal). post()
        // swallows the rejection exactly like onRemoteAnswer /
        // onRemoteCandidate / every other late callback already do.
        post {
            if (stopped) return@post
            runCatching {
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

                val config = PeerConnection.RTCConfiguration(iceServers() + extraIceServers).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    // v1.14.0 relay-only retry: gather ONLY TURN relay
                    // candidates (see class doc).
                    iceTransportsType = if (forceRelay)
                        PeerConnection.IceTransportsType.RELAY
                    else PeerConnection.IceTransportsType.ALL
                    // v1.19.15 SMOOTHNESS: keep gathering ICE candidates for
                    // the WHOLE session instead of stopping after the first
                    // batch. When this phone's network changes mid-session
                    // (WiFi <-> mobile data switch, weak-signal hand-off),
                    // fresh candidates for the new interface are trickled to
                    // the session doc; the owner applies them (dedup-protected),
                    // so ICE can move the link onto a working pair instead of
                    // dying. Compat: both onIceGatheringChange handlers in this
                    // codebase are no-ops, and candidates flow through the same
                    // onIceCandidate -> session-doc -> dedup path as before.
                    continualGatheringPolicy =
                        PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                    // v1.19.15: pre-allocated candidate slots — speeds up the
                    // relay-only retry pc (a fresh connection reuses pooled
                    // allocations instead of gathering from zero).
                    iceCandidatePoolSize = 4
                    // v1.19.15: after a jitter spike the audio receive buffer
                    // re-accelerates to real-time pace quickly — less of the
                    // stretched "robotic" sound for seconds after a glitch.
                    // (Display-only effect on the receiving side; harmless here.)
                    audioJitterBufferFastAccelerate = true
                }
                pc = factory!!.createPeerConnection(config, pcObserver)
                    ?: error("createPeerConnection returned null")

                when (kind) {
                    RealtimeService.KIND_AUDIO -> {
                        audioSource = factory!!.createAudioSource(MediaConstraints())
                        val track = factory!!.createAudioTrack("kid_audio", audioSource)
                        pc!!.addTrack(track, listOf("kid_stream"))
                    }
                    // v1.8.0 SCREEN-CAST MODE: the microphone as a real audio
                    // track — the SCREEN frames ride the data channel exactly
                    // like KIND_SCREEN (the service pumps them). The owner
                    // watches the screen AND hears the room simultaneously.
                    RealtimeService.KIND_SCREEN_AUDIO -> {
                        audioSource = factory!!.createAudioSource(MediaConstraints())
                        val track = factory!!.createAudioTrack("kid_audio", audioSource)
                        pc!!.addTrack(track, listOf("kid_stream"))
                    }
                    // v1.22.16 CONTROL + VOICE (field report: "phone control
                    // er shomoy sound shona jay na"). The control session
                    // used to ship ZERO media tracks — the owner drove the
                    // phone deaf. Now the microphone rides the same offer as
                    // the SCREEN_AUDIO mode (screen frames stay on the data
                    // channel; the control lanes "rtc"/"rt" are untouched),
                    // so the owner watches, drives AND hears the room.
                    // Soft-gated on micEnabled (see the constructor note) so
                    // a background-started session never wastes a track that
                    // Android 14 would keep silent anyway.
                    RealtimeService.KIND_CONTROL -> {
                        if (micEnabled && ContextCompat.checkSelfPermission(
                                context, android.Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED
                        ) {
                            audioSource = factory!!.createAudioSource(MediaConstraints())
                            pc!!.addTrack(
                                factory!!.createAudioTrack("kid_audio", audioSource),
                                listOf("kid_stream"),
                            )
                            Log.i(TAG, "CONTROL session: microphone audio track added")
                        } else {
                            Log.i(
                                TAG,
                                "CONTROL session: no mic (started from background or " +
                                    "permission missing) — screen-only, like before v1.22.16"
                            )
                        }
                    }
                    // v1.7.4 VIDEO-CALL MODE: microphone + front camera as TWO
                    // tracks in the same stream — the owner sees the video and
                    // hears the room sound simultaneously, exactly like a call.
                    RealtimeService.KIND_CAM_AUDIO -> {
                        audioSource = factory!!.createAudioSource(MediaConstraints())
                        pc!!.addTrack(
                            factory!!.createAudioTrack("kid_audio", audioSource),
                            listOf("kid_stream"),
                        )
                        val enumerator = Camera2Enumerator(context)
                        val cameraName = enumerator.deviceNames.firstOrNull {
                            enumerator.isFrontFacing(it)
                        } ?: enumerator.deviceNames.firstOrNull()
                        if (cameraName == null) error("no camera on this device")
                        // v1.23.19: lift the owner's camera block for this
                        // owner-ordered session (no-op unless blocked).
                        cameraGate = SecurityAdmin.acquireCameraUnblock(context)
                        // v1.20.0: live-swap state — see handleCameraSwapRequest.
                        cameraFacingFront = enumerator.isFrontFacing(cameraName)
                        currentCameraName = cameraName
                        videoSource = factory!!.createVideoSource(false)
                        surfaceHelper = SurfaceTextureHelper.create(
                            "rt_cam", eglBase.eglBaseContext
                        )
                        val capturer = enumerator.createCapturer(cameraName, cameraEvents())
                        initCapturer(capturer, surfaceHelper, videoSource!!)
                        // v1.20.1: 24 fps call-grade motion; v1.22.2: the
                        // LARGEST full-FOV 4:3 mode (see fullFovCaptureSize)
                        // — the same full-sensor area the snapshot shows,
                        // fps-clamped to the mode's max.
                        startCaptureFullFov(capturer, enumerator, cameraName, 1280, 960, 24)
                        videoCapturer = capturer
                        pc!!.addTrack(
                            factory!!.createVideoTrack("kid_video", videoSource),
                            listOf("kid_stream"),
                        )
                    }
                    RealtimeService.KIND_CAMERA -> {
                        val enumerator = Camera2Enumerator(context)
                        val cameraName = enumerator.deviceNames.firstOrNull {
                            enumerator.isFrontFacing(it)
                        } ?: enumerator.deviceNames.firstOrNull()
                        if (cameraName == null) error("no camera on this device")
                        // v1.23.19: lift the owner's camera block for this
                        // owner-ordered session (no-op unless blocked).
                        cameraGate = SecurityAdmin.acquireCameraUnblock(context)
                        // v1.20.0: live-swap state — see handleCameraSwapRequest.
                        cameraFacingFront = enumerator.isFrontFacing(cameraName)
                        currentCameraName = cameraName
                        videoSource = factory!!.createVideoSource(false)
                        surfaceHelper = SurfaceTextureHelper.create(
                            "rt_cam", eglBase.eglBaseContext
                        )
                        // v1.17.0: was createCapturer(cameraName, null) — a
                        // null events handler made every camera failure
                        // SILENT (connected session, black video, no error).
                        val capturer = enumerator.createCapturer(cameraName, cameraEvents())
                        initCapturer(capturer, surfaceHelper, videoSource!!)
                        // v1.20.1: 24 fps; v1.22.2: LARGEST full-FOV 4:3
                        // mode — same fix as the voice+camera mode.
                        startCaptureFullFov(capturer, enumerator, cameraName, 1280, 960, 24)
                        videoCapturer = capturer
                        val track = factory!!.createVideoTrack("kid_video", videoSource)
                        pc!!.addTrack(track, listOf("kid_stream"))
                    }
                    // v1.9.0 BACK-CAMERA MODE: identical plumbing to
                    // KIND_CAMERA, only the lens flips — the owner watches
                    // what the phone is POINTING AT (the real world), not the
                    // holder's face. Falls back to any available camera on
                    // single-lens devices.
                    RealtimeService.KIND_BACK_CAMERA -> {
                        val enumerator = Camera2Enumerator(context)
                        val cameraName = enumerator.deviceNames.firstOrNull {
                            enumerator.isBackFacing(it)
                        } ?: enumerator.deviceNames.firstOrNull()
                        if (cameraName == null) error("no camera on this device")
                        // v1.23.19: lift the owner's camera block for this
                        // owner-ordered session (no-op unless blocked).
                        cameraGate = SecurityAdmin.acquireCameraUnblock(context)
                        // v1.20.0: live-swap state — see handleCameraSwapRequest.
                        cameraFacingFront = enumerator.isFrontFacing(cameraName)
                        currentCameraName = cameraName
                        videoSource = factory!!.createVideoSource(false)
                        surfaceHelper = SurfaceTextureHelper.create(
                            "rt_cam", eglBase.eglBaseContext
                        )
                        // v1.17.0: was createCapturer(cameraName, null) — see
                        // the KIND_CAMERA note; same silent-black fix here.
                        val capturer = enumerator.createCapturer(cameraName, cameraEvents())
                        initCapturer(capturer, surfaceHelper, videoSource!!)
                        // v1.20.0 WIDE AREA: 1280x720 was a 16:9 CROP of the
                        // 4:3 sensor — a third of the vertical view gone.
                        // v1.22.2: fullFovCaptureSize now takes the LARGEST
                        // 4:3 mode (≤2048x1536) — the same full-sensor view
                        // the SNAPSHOT feature (CameraX) captures; even
                        // CLOSEST-4:3 (v1.20.2) still landed on a center-
                        // cropped 1280x960 sub-mode on the user's kid phone.
                        startCaptureFullFov(capturer, enumerator, cameraName, 1600, 1200, 15)
                        videoCapturer = capturer
                        val track = factory!!.createVideoTrack("kid_video", videoSource)
                        pc!!.addTrack(track, listOf("kid_stream"))
                    }
                    // screen + check: no media tracks — frames / ping-pong go
                    // over the data channel created below.
                }

                // v1.20.1 THE "VIDEO KEEPS CUTING" FIX: with no degradation
                // preference the encoder's default (BALANCED) sheds BOTH
                // frames and pixels as it likes on a weak / relayed link —
                // that is exactly the intermittent freeze the user sees
                // ("কেটে যায়", sometimes more, sometimes less, following the
                // link's congestion). MAINTAIN_FRAMERATE makes the encoder
                // defend the FRAME RATE and shed pixels instead: the motion
                // stays continuous, and because downscaling keeps the same
                // field of view the visible AREA (Q3's wide view) is never
                // cropped — the picture just gets softer while the link is
                // bad, then sharpens again. Applied to every video sender,
                // once here (some builds accept it pre-negotiation) and once
                // more on CONNECTED (guaranteed negotiated state) — the call
                // is idempotent and best-effort by design.
                applyPreferFramerate()

                // v1.20.3: unordered + maxRetransmits = 2. With 0 retransmits,
                // a 38-60 KB screen frame splits into ~30-50 SCTP chunks and
                // ANY single lost packet discards the entire JPEG frame (which
                // froze the screen on mobile data / WiFi). Allowing up to 2
                // fast retransmits recovers single-packet drops while staying
                // non-blocking and low-latency.
                //
                // v1.22.1 THE "TOUCH GETS LOST" FIX: that partial reliability
                // is right for STALEABLE frames and WRONG for control
                // commands — a tap / PIN stroke riding "rt" could be dropped
                // after 2 failed retransmissions or arrive OUT OF ORDER (a
                // swipe executing before the tap that was sent first), so on
                // a lossy link the owner's hand silently vanished. Fix: a
                // SECOND SCTP stream on the same association — "rtc",
                // ordered + fully reliable — created FIRST so a v1.22.0
                // owner (which binds whatever channel arrives LAST) still
                // ends up on "rt" and keeps its frames; it registers its
                // observer on every arriving channel, so acks on "rtc"
                // reach it too.
                if (kind == RealtimeService.KIND_CONTROL) {
                    controlChannel = pc!!.createDataChannel(
                        "rtc",
                        DataChannel.Init().apply { ordered = true },
                    )
                    controlChannel!!.registerObserver(controlDcObserver)
                }
                val dcInit = DataChannel.Init().apply {
                    ordered = false
                    maxRetransmits = 2
                }
                dataChannel = pc!!.createDataChannel("rt", dcInit)
                dataChannel!!.registerObserver(dcObserver)

                // v1.22.3 (audit H14): capture the pc + epoch NOW — every
                // async callback below uses the captured reference and
                // verifies the epoch, so a stop() that disposes the pc
                // mid-negotiation leaves these callbacks silently inert
                // instead of dereferencing freed native memory (the
                // client-side pcEpoch pattern, finally ported).
                val builtPc = pc!!
                val epoch = pcEpoch.get()
                builtPc.createOffer(object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) {
                        if (stopped || pcEpoch.get() != epoch) return
                        builtPc.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() {
                                if (stopped || pcEpoch.get() != epoch) return
                                listener.onLocalOffer(desc.description)
                            }
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetFailure(p0: String?) {
                                if (pcEpoch.get() != epoch) return
                                listener.onStateChanged("failed")
                            }
                        }, desc)
                    }
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(error: String?) {
                        if (pcEpoch.get() != epoch) return
                        listener.onStateChanged("failed")
                    }
                    override fun onSetFailure(error: String?) {
                        if (pcEpoch.get() != epoch) return
                        listener.onStateChanged("failed")
                    }
                }, MediaConstraints())
            }.onFailure {
                Log.e(TAG, "engine start failed", it)
                listener.onStateChanged("failed")
            }
        }
    }

    /** Owner's SDP answer arrived from the session doc.
     * v1.23.57 (full audit R-2): returns TRUE only when the answer was
     * handed to a pc that exists RIGHT NOW. The old Unit shape let the
     * service latch lastAppliedAnswer/answeredEngine BEFORE the engine's
     * start task assigned pc (the buildEngine -> currentEngine.set ->
     * .also { start() } window on the retry paths) — a silently-dropped
     * answer then read as "applied" and the 40 s watchdog retired on a
     * session that was never answered, leaving mic/camera hot until the
     * 5-minute orphan belt. The caller now re-delivers until this sticks. */
    fun onRemoteAnswer(answerSdp: String): Boolean {
        // v1.21.5 (audit N2): the caller (doc collector) can deliver this
        // AFTER a relay-retry already called stop() on this engine — the
        // executor is shut down and a bare execute() threw
        // RejectedExecutionException straight into the collector coroutine,
        // killing the whole session as "crashed". Guarded: a late answer for
        // a dead engine is a no-op.
        // v1.23.70 (audit #8): the VERDICT comes from INSIDE the executor
        // now. The old `val engaged = pc != null` was read OUTSIDE, and the
        // executor re-read `pc` inside — in the narrow stop() window between
        // the two reads the function returned "applied" while the executor
        // applied NOTHING; the caller's re-delivery then double-applied the
        // same answer, onSetFailure fired, and the whole session died as
        // "failed". A latch + sentinel flag makes the return value exactly
        // what the executor did (bounded 2 s — the executor task is a quick
        // async native hand-off; a pathological queue delay degrades to the
        // old optimistic false, which the re-delivery path already owns).
        val applied = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = java.util.concurrent.CountDownLatch(1)
        runCatching {
            executor.execute {
                try {
                    val p = pc ?: return@execute
                    applied.set(true)
                    runCatching {
                        p.setRemoteDescription(
                            object : SdpObserver {
                                override fun onSetSuccess() {
                                    post {
                                        remoteDescriptionSet = true
                                        val cur = pc
                                        if (cur != null && pendingRemoteCandidates.isNotEmpty()) {
                                            val snapshot = ArrayList(pendingRemoteCandidates)
                                            pendingRemoteCandidates.clear()
                                            for (cStr in snapshot) {
                                                if (appliedCandidates.add(cStr)) {
                                                    stringToCandidate(cStr)?.let { cand ->
                                                        runCatching { cur.addIceCandidate(cand) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    listener.onStateChanged("connecting")
                                }
                                override fun onCreateSuccess(p0: SessionDescription?) {}
                                override fun onCreateFailure(p0: String?) {}
                                override fun onSetFailure(p0: String?) {
                                    listener.onStateChanged("failed")
                                }
                            },
                            SessionDescription(SessionDescription.Type.ANSWER, answerSdp),
                        )
                    }.onFailure {
                        Log.e(TAG, "setRemoteDescription failed", it)
                        listener.onStateChanged("failed")
                    }
                } finally {
                    done.countDown()
                }
            }
        }.onFailure {
            Log.w(TAG, "onRemoteAnswer rejected (engine stopped): ${it.message}")
            return false
        }
        try {
            done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return applied.get()
    }

    /** One owner ICE candidate arrived from the session doc. */
    fun onRemoteCandidate(candidateString: String) {
        // v1.21.5 (audit N2): same shutdown-race guard as onRemoteAnswer —
        // a candidate landing in the dead.stop() → currentEngine.set(eng2)
        // window used to throw REE into the collector and kill the session.
        runCatching {
        executor.execute {
            val p = pc
            if (p == null || !remoteDescriptionSet) {
                if (!pendingRemoteCandidates.contains(candidateString)) {
                    pendingRemoteCandidates.add(candidateString)
                }
                return@execute
            }
            if (!appliedCandidates.add(candidateString)) return@execute
            val candidate = stringToCandidate(candidateString) ?: return@execute
            runCatching { p.addIceCandidate(candidate) }
        }
        }.onFailure { Log.w(TAG, "onRemoteCandidate rejected (engine stopped): ${it.message}") }
    }

    /**
     * v1.17.0: real camera events handler shared by every camera kind —
     * the exact org.webrtc.CameraVideoCapturer.CameraEventsHandler of
     * stream-webrtc 1.1.3 (verified against the library source):
     * error / disconnected / freezed / opening / firstFrame / closed.
     * Camera2Capturer calls these on ITS capturer thread — the hop below
     * (onCameraError) only touches thread-safe surfaces.
     */
    private fun cameraEvents(): CameraVideoCapturer.CameraEventsHandler =
        object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraOpening(cameraName: String) {
                Log.i(TAG, "camera opening: $cameraName")
            }
            override fun onFirstFrameAvailable() {
                Log.i(TAG, "camera FIRST FRAME available — capturer really delivering")
            }
            override fun onCameraClosed() {
                Log.i(TAG, "camera closed")
            }
            override fun onCameraError(errorDescription: String) {
                Log.e(TAG, "camera error: $errorDescription")
                listener.onCameraError(errorDescription)
            }
            override fun onCameraFreezed(errorDescription: String) {
                Log.e(TAG, "camera froze: $errorDescription")
                listener.onCameraError("frozen: $errorDescription")
            }
            override fun onCameraDisconnected() {
                Log.e(TAG, "camera disconnected — frames will never come")
                listener.onCameraError("camera disconnected")
            }
        }

    /** v1.20.3: true only when the WebRTC DataChannel is actually OPEN —
     *  lets the screen pump wait until frames can really be delivered
     *  instead of burning Android's takeScreenshot rate limit during
     *  the SDP/ICE handshake. */
    fun isDataChannelOpen(): Boolean {
        // v1.23.77 (deep-audit B-6): never probe state() once the teardown
        // turn has begun freeing the natives behind the field.
        if (nativesFreed) return false
        return runCatching { dataChannel?.state() == DataChannel.State.OPEN }.getOrDefault(false)
    }

    // ------------------------------------------------------------------
    // v1.25.03 (round-7): the DC-OPEN PROGRESS PROBE. The service's
    // adaptive SCTP-open watchdog needs to know, at its deadline, whether
    // the link is still MOVING (DTLS handshake retrying / bytes arriving)
    // or genuinely stalled. Two @Volatile caches written by ONE async
    // getStats round ([pollDcProgress]) and read by [readDcProgress] on
    // the watchdog's next tick — the same callback-then-cache shape the
    // net monitor has used since v1.23.45. Per-engine by construction:
    // a relay-retry / mic-return rebuild swaps the whole engine, so the
    // caches reset with it (and the watchdog re-arms on the new engine's
    // own CONNECTED).
    // ------------------------------------------------------------------
    @Volatile private var dcDtlsState: String? = null
    @Volatile private var dcPairBytesRecv: Long = -1L

    /** Ask for one async getStats round refreshing the caches above.
     *  Best-effort by design — a diagnostics path must never break a
     *  live session (a failed round simply leaves the previous values,
     *  and the decision treats "no evidence" as "no extension"). */
    fun pollDcProgress() {
        // The dispose-window guard every getStats caller carries
        // (v1.23.77 B-6 / rtservice#1).
        if (nativesFreed) return
        val p = pc ?: return
        runCatching {
            p.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    runCatching {
                        if (stopped || report == null) return
                        val stats =
                            report.getStatsMap() as? Map<String, Any?> ?: return
                        var dtls: String? = null
                        // -1 = not seen yet (the codebase's net-monitor
                        // sentinel idiom — a non-null Long needs no smart
                        // cast across the capturing closure below).
                        var pairBytes = -1L
                        for (anyS in stats.values) {
                            val s = anyS as? RTCStats ?: continue
                            val m = s.getMembers() as? Map<String, Any?> ?: continue
                            when (s.getType()) {
                                "transport" ->
                                    (m["dtlsState"] as? String)?.let { dtls = it }
                                "candidate-pair" ->
                                    if (pairBytes < 0L &&
                                        SelectedPairStats.isSelected(m)
                                    ) {
                                        (m["bytesReceived"] as? Number)
                                            ?.let { pairBytes = it.toLong() }
                                    }
                            }
                        }
                        dcDtlsState = dtls
                        if (pairBytes >= 0L) dcPairBytesRecv = pairBytes
                    }.onFailure {
                        Log.w(TAG, "dc-progress parse failed: ${it.message}")
                    }
                }
            })
        }.onFailure { Log.w(TAG, "dc-progress getStats failed: ${it.message}") }
    }

    /** The watchdog's cached truth (latest [pollDcProgress] result). */
    fun readDcProgress(): RtDcOpenDecision.Snapshot =
        RtDcOpenDecision.Snapshot(dcDtlsState, dcPairBytesRecv)

    /** v1.25.03 (round-7): was this engine built relay-only? The
     *  mic-return rebuild mirrors whatever transport policy the LIVE
     * engine was using, so a session rescued onto TURN by the relay
     * retry does not get pushed back onto a direct path its network
     * already proved dead. */
    fun isRelayForced(): Boolean = forceRelay

    /**
     * Screen mode: send one JPEG frame. Returns false when the channel is
     * not open yet (the caller simply skips this tick) — or, v1.18.0 (audit
     * R4), when the channel is BACKED UP: more than [MAX_BUFFERED_BYTES]
     * already queued unsent means the network cannot keep this cadence, and
     * on an unordered channel a queued frame is a wasted frame — dropping
     * it keeps the stream live instead of ballooning latency until the
     * channel chokes (the old behavior could buffer megabytes on a slow
     * link, which surfaced as "the screen froze then jumped").
     */
    fun sendFrame(jpeg: ByteArray): Boolean {
        // v1.23.77 (deep-audit B-6): the dispose->null-field window guard —
        // see [nativesFreed].
        if (nativesFreed) return false
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        if (dc.bufferedAmount() > MAX_BUFFERED_BYTES) {
            Log.w(
                TAG,
                "data channel backpressure: ${dc.bufferedAmount()} B queued — dropping this frame"
            )
            return false
        }
        return runCatching {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(jpeg), true))
        }.isSuccess
    }

    /**
     * v1.17.0: tell the owner "the camera on this phone died" over the
     * data channel — instantly, even mid-LIVE. Falls back silently when the
     * channel is not open (the session doc status=failed is the guaranteed
     * path; this is the instant bonus for a session already connected).
     */
    fun sendCameraError(reason: String) {
        sendText("camfail:$reason")
    }

    /**
     * v1.17.3 (audit F1): tell the owner "the SCREEN capture on this phone
     * died" over the data channel — the same instant path as
     * [sendCameraError], but for the accessibility screenshot pump (screen
     * / screen+voice realtime sessions). Owners on v1.17.2- do not know
     * this message and simply fall back to the session doc's status=failed,
     * so sharing this across versions is safe.
     */
    fun sendScreenCaptureError(reason: String) {
        sendText("capfail:$reason")
    }

    /**
     * v1.22.0 SCREEN CONTROL: public text send on the control channel —
     * the service uses it for ctl_ok:/ctl_cancel:/ctl_fail: acks. Silent
     * no-op when the channel is not open (the session-doc status is the
     * guaranteed path; this is the instant bonus).
     */
    fun sendControlText(text: String) {
        // v1.23.77 (deep-audit B-6): the dispose->null-field window guard —
        // see [nativesFreed]. Dropping here takes the same silent path the
        // "not open" case always had (the session-doc status remains the
        // guaranteed lane).
        if (nativesFreed) return
        val cc = controlChannel
        if (cc != null) {
            val usable = runCatching {
                cc.state() == DataChannel.State.OPEN &&
                    cc.bufferedAmount() <= MAX_BUFFERED_BYTES
            }.getOrDefault(false)
            if (usable) {
                val sent = runCatching {
                    cc.send(
                        DataChannel.Buffer(
                            ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)),
                            false,
                        )
                    )
                }.getOrDefault(false)
                if (sent) return
            }
        }
        // v1.23.69 (stability round): "rtc" refused or clogged — the
        // fallback "rt" is the SAME SCTP association, so it inherits the
        // congestion; when it refuses too, say so instead of losing the
        // message silently (the owner's re-send + cmdAckMemory make a
        // dropped ack safe, but the stall should be visible in the log).
        if (!sendText(text)) {
            Log.w(TAG, "control text dropped: both rtc and rt refused (${text.length} chars)")
        }
    }

    /**
     * v1.22.0 SCREEN CONTROL: session-level instant error to the owner
     * ("ctrlerr:…") — e.g. the display refused to light. The owner's UI
     * fails the session the moment it arrives instead of waiting for the
     * doc status.
     */
    fun sendControlError(reason: String) {
        sendText(ControlProtocol.encodeError(reason))
    }

    // ---------------------------------------------------------------- v1.20.0

    /**
     * v1.20.0 FLIP CAMERA (voice+camera sessions): the owner tapped FLIP on
     * a LIVE session; the request arrived as a "camswap" data-channel
     * message. Runs on the engine executor so it serializes with start()/
     * stop() and any earlier swap.
     *
     * HOT SWAP, no renegotiation: the replacement capturer feeds the SAME
     * VideoSource through the SAME SurfaceTextureHelper, so the VideoTrack,
     * the SDP and the PeerConnection are untouched — the owner simply sees
     * the other lens within a few hundred ms. Per-lens formats:
     *   back  = 1600x1200 — the full 4:3 sensor area, the widest view the
     *           lens physically gives (Q3: "বড় এড়িয়া");
     *   front = 1280x960  — a sharper face view for the call.
     * Any failure is reported honestly ("camswap_failed:…") and the session
     * CONTINUES on the previous camera whenever the revert succeeds.
     */
    private fun handleCameraSwapRequest() {
        if (stopped) return
        // v1.20.1: ANY unexpected crash inside the swap must still produce
        // an honest reply — on v1.20.0 a surprise exception anywhere before
        // the runCatching (e.g. the enumerator itself dying) meant total
        // silence and an owner-side timeout with no explanation.
        runCatching { performCameraSwap() }.onFailure {
            Log.e(TAG, "camera swap crashed", it)
            sendText("camswap_failed:" + (it.message ?: "unexpected error while switching"))
        }
    }

    /** v1.20.0 original swap body — see [handleCameraSwapRequest]. */
    /**
     * v1.22.15: the sensor's FULL readout mode — simply the largest listed
     * output (a crop of the readout is always smaller; this is the same
     * inference fullFovCaptureSize makes for the native ASPECT, applied to
     * the mode itself). Null when the camera lists nothing usable.
     */
    private fun nativeReadoutFormat(
        enumerator: Camera2Enumerator,
        cameraName: String,
    ): CameraEnumerationAndroid.CaptureFormat? =
        runCatching { enumerator.getSupportedFormats(cameraName) }
            .getOrNull()
            ?.filter { it.width > 0 && it.height > 0 }
            ?.maxWithOrNull(
                compareBy { it.width.toLong() * it.height.toLong() }
            )

    /**
     * v1.22.19 CROP VERDICT — the ";fov=full|crop" token every caminfo
     * now carries. It mirrors the auto-wide evidence in
     * [startCaptureFullFov] exactly: with wide OFF, the in-cap mode is a
     * SUSPECTED center crop when the native readout is a sane 4:3/16:9
     * aspect, runs >=5 fps and holds >2.5x the chosen mode's area. The
     * field report behind this: the owner compared FULLSCREEN (wide on,
     * the whole room) with the small card (wide off, same room minus the
     * roof / floor / left edge) and read the cut as a view-SIZE bug —
     * "Normal view" sounded healthy, so nothing on the screen said the
     * camera was cropping. ";fov=" lets the owner UI badge the truth ON
     * the video itself. Honest HALs (in-cap modes = full FOV, the 2.5x
     * area gap absent) report "full" and never see a scary badge; 1:1
     * square natives (the field back camera) stay "full" too — their
     * crop story is told by the camactual frame meter instead.
     */
    private fun fovVerdict(
        native: CameraEnumerationAndroid.CaptureFormat?,
        capW: Int,
        capH: Int,
        wide: Boolean,
    ): String {
        if (wide) return "full"
        val nat = native ?: return "full"
        val natFps = nat.framerate.max / 1000
        val aspect = nat.width.toDouble() / nat.height
        val aspectOk = abs(aspect - 4.0 / 3.0) <= 0.03 ||
            abs(aspect - 16.0 / 9.0) <= 0.03
        val natArea = nat.width.toLong() * nat.height
        val capArea = capW.toLong() * capH
        return if (aspectOk && natFps >= 5 && natArea > capArea * 5 / 2) "crop" else "full"
    }

    /**
     * v1.22.15 WIDE VIEW toggle (owner's "camwide" data-channel message).
     * Restyles the LIVE capture between the full-sensor readout mode and
     * the normal in-cap choice WITHOUT touching the session — Camera2's
     * changeCaptureFormat restarts the camera on the new size through the
     * SAME capturer, so the track, the encoder and the session all keep
     * running (this is the cheap cousin of performCameraSwap: same lens,
     * new readout). Any failure is reported honestly ("camwide_failed:…")
     * and the session CONTINUES on the previous mode.
     */
    private fun handleCameraWideRequest() {
        if (stopped) return
        runCatching {
            val capturer = videoCapturer
                ?: error("wide view needs a live camera session")
            if (kind != RealtimeService.KIND_CAM_AUDIO &&
                kind != RealtimeService.KIND_CAMERA &&
                kind != RealtimeService.KIND_BACK_CAMERA
            ) {
                error("wide view is only for camera sessions")
            }
            val name = currentCameraName ?: error("camera identity lost")
            val enumerator = Camera2Enumerator(context)
            if (!wideMode) {
                val native = nativeReadoutFormat(enumerator, name)
                    ?: error("this camera lists no full-sensor mode")
                val fpsCap = native.framerate.max / 1000
                // v1.22.17: the gate dropped from 10 to 3 fps — the 8 MP
                // readout on the field-reported phone lists ~7-10 fps there,
                // and a 7 fps FULL room beats a 15 fps center crop every
                // time for a monitoring app. Below 3 fps the view is a broken
                // slideshow; that stays an honest refusal.
                if (fpsCap < 3) {
                    error("the full mode only runs at $fpsCap fps on this phone")
                }
                val useFps = minOf(15, fpsCap)
                wideMode = true
                capturer.changeCaptureFormat(native.width, native.height, useFps)
                Log.i(TAG, "wide view ON: ${native.width}x${native.height}@$useFps")
                sendText("camwide:on ${native.width}x${native.height}@$useFps")
                // v1.22.18: a manual toggle now ALSO refreshes caminfo + the
                // honest frame report — the "Camera mode:" line used to go
                // STALE after a toggle (it kept the flip-time mode while the
                // camera had already changed).
                queueCamInfo(
                    "capture=${native.width}x${native.height}@$useFps" +
                        ";native=${native.width}x${native.height};wide=on" +
                        ";fov=full"
                )
                scheduleCamActualReport()
            } else {
                wideMode = false
                val f = fullFovCaptureSize(enumerator, name, 1280, 960)
                // v1.22.18: the OFF report needs the native readout too —
                // same format as the start/flip reports so the owner's
                // "Camera mode:" line stays consistent across every path.
                val nat = nativeReadoutFormat(enumerator, name)
                if (f != null) {
                    val fpsCap = f.framerate.max / 1000
                    val useFps = if (fpsCap in 1 until 24) fpsCap else 24
                    capturer.changeCaptureFormat(f.width, f.height, useFps)
                    sendText("camwide:off ${f.width}x${f.height}@$useFps")
                    queueCamInfo(
                        "capture=${f.width}x${f.height}@$useFps" +
                            ";native=${nat?.width ?: 0}x${nat?.height ?: 0};wide=off" +
                            ";fov=" + fovVerdict(nat, f.width, f.height, false)
                    )
                    scheduleCamActualReport()
                } else {
                    capturer.changeCaptureFormat(1280, 960, 24)
                    sendText("camwide:off 1280x960@24")
                    queueCamInfo(
                        "capture=1280x960@24" +
                            ";native=${nat?.width ?: 0}x${nat?.height ?: 0};wide=off" +
                            ";fov=" + fovVerdict(nat, 1280, 960, false)
                    )
                    scheduleCamActualReport()
                }
            }
        }.onFailure {
            Log.e(TAG, "wide toggle failed", it)
            sendText("camwide_failed:" + (it.message ?: "unexpected error"))
        }
    }

    /**
     * v1.22.15: queue / deliver the owner-facing camera-mode report. At
     * session start the data channel is not open yet — the text rides
     * [pendingCamInfo] until onStateChange(OPEN) flushes it; mid-session
     * (flip, wide toggle) it goes out immediately.
     */
    private fun queueCamInfo(info: String) {
        // v1.22.17: the kid's app version rides every caminfo report — an
        // old kid is now visible from the owner's screen alone (and the
        // owner-side old-kid detector relies on caminfo's PRESENCE).
        pendingCamInfo = "$info;v=${BuildConfig.VERSION_NAME}"
        sendText("caminfo:$info;v=${BuildConfig.VERSION_NAME}")
    }

    // ------------------------------------------------------------------
    // v1.22.18 HONEST FRAME METER: the field phone's back camera PROMISES
    // a 3000x3000@15 readout (it is in the format list, the capture request
    // succeeds) but the wire carries 816x612@7 — the HAL silently scales
    // and CROPS the square sensor to 4:3 and cannot sustain the listed fps.
    // "capture=3000x3000" alone is therefore a REQUEST, not a fact. This
    // pass-through observer measures what the camera REALLY delivers
    // (frame size on the capturer output + a frame counter) and reports it
    // once per mode change as "camactual:WxH@fps" — the owner screen then
    // shows request vs reality side by side, and a "wide kaj kore na"
    // report on ANY camera becomes answerable from the screen alone.
    // ------------------------------------------------------------------
    @Volatile private var meterW = 0
    @Volatile private var meterH = 0
    @Volatile private var meterFrames = 0L
    @Volatile private var meterWindowStart = 0L
    @Volatile private var camActualReport: Runnable? = null

    /**
     * v1.23.33 (kid ANR batch): the camera meter and the 5 s net monitor
     * used to post on the MAIN looper (a getStats JNI round per tick on
     * the a11y/service main thread). Both handlers now ride this
     * dedicated monitor thread; retired in stop().
     */
    private val monitorThread = HandlerThread("RtEngineMon").apply { start() }
    private val camMeterHandler = Handler(monitorThread.looper)

    /** Pass-through [CapturerObserver] — every call is forwarded untouched;
     * it only measures. Must never be able to break the video path. */
    private inner class FrameMeter(private val delegate: CapturerObserver) :
        CapturerObserver {
        override fun onCapturerStarted(success: Boolean) {
            if (success) {
                meterFrames = 0
                meterWindowStart = SystemClock.elapsedRealtime()
            }
            delegate.onCapturerStarted(success)
        }

        override fun onCapturerStopped() {
            delegate.onCapturerStopped()
        }

        override fun onFrameCaptured(frame: VideoFrame) {
            // Single producer (the capturer's thread) — plain writes are safe;
            // readers see the latest values via the @Volatile fields.
            meterW = frame.getRotatedWidth()
            meterH = frame.getRotatedHeight()
            meterFrames++
            delegate.onFrameCaptured(frame)
        }
    }

    /** One initialize() choke point for every capturer site (start, flip,
     * flip-revert) — the meter wraps the video source's observer. The
     * helper param is NULLABLE on purpose: the three kind sites pass the
     * just-assigned nullable FIELD (the old direct call compiled because
     * Java's initialize() param is a platform type; a Kotlin non-null
     * param would reject it — the v1.22.18 CI catch). */
    private fun initCapturer(
        capturer: CameraVideoCapturer,
        helper: SurfaceTextureHelper?,
        src: VideoSource,
    ) {
        capturer.initialize(helper, context, FrameMeter(src.capturerObserver))
    }

    /** 2.5 s after a capture start / mode change, report what the camera is
     * REALLY delivering. Cancelled by the next schedule and by stop(). */
    private fun scheduleCamActualReport() {
        camActualReport?.let { camMeterHandler.removeCallbacks(it) }
        meterFrames = 0
        meterWindowStart = SystemClock.elapsedRealtime()
        val r = Runnable {
            camActualReport = null
            val frames = meterFrames
            val w = meterW
            val h = meterH
            if (frames > 0 && w > 0 && h > 0) {
                val secs =
                    (SystemClock.elapsedRealtime() - meterWindowStart) / 1000.0
                val fps = if (secs >= 0.5) (frames / secs).toInt() else 0
                sendText("camactual:${w}x${h}@$fps")
            }
        }
        camActualReport = r
        camMeterHandler.postDelayed(r, 2500L)
    }

    private fun performCameraSwap() {
        val src = videoSource
        val helper = surfaceHelper
        if (kind != RealtimeService.KIND_CAM_AUDIO || src == null || helper == null) {
            sendText("camswap_failed:camera switch is only for live voice+camera sessions")
            return
        }
        val wasFront = cameraFacingFront == true
        val wantFront = !wasFront
        val wantLabel = if (wantFront) "front" else "back"
        val enumerator = Camera2Enumerator(context)
        val cameraName = enumerator.deviceNames.firstOrNull {
            if (wantFront) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it)
        }
        if (cameraName == null) {
            sendText("camswap_failed:no $wantLabel camera on this phone")
            return
        }
        val previousName = currentCameraName
        // Stop the old capturer with the exact proven stop() sequence.
        val old = videoCapturer
        runCatching { old?.stopCapture() }
        runCatching { old?.dispose() }
        videoCapturer = null
        // Track the half-built capturer so a startCapture() failure can
        // still dispose it — an undisposed capturer could hold the camera
        // device open and block later sessions/snapshots.
        var candidate: CameraVideoCapturer? = null
        val swapped = runCatching {
            val capturer = enumerator.createCapturer(cameraName, cameraEvents())
            candidate = capturer
            capturer.initialize(helper, context, FrameMeter(src.capturerObserver))
            // v1.22.2: LARGEST full-FOV 4:3 size on both lenses (see
            // fullFovCaptureSize) — a flipped lens shows the same full
            // area as a snapshot; fps clamped to the mode's max.
            if (enumerator.isFrontFacing(cameraName)) {
                startCaptureFullFov(capturer, enumerator, cameraName, 1280, 960, 24)
            } else {
                startCaptureFullFov(capturer, enumerator, cameraName, 1600, 1200, 15)
            }
            capturer
        }.onFailure {
            Log.e(TAG, "camera swap to $wantLabel failed", it)
            runCatching { candidate?.dispose() }
            candidate = null
        }.getOrNull()

        if (swapped != null) {
            videoCapturer = swapped
            currentCameraName = cameraName
            cameraFacingFront = enumerator.isFrontFacing(cameraName)
            val side = if (cameraFacingFront == true) "front" else "back"
            Log.i(TAG, "camera swapped to $side ($cameraName)")
            sendText("camswapped:$side")
            return
        }
        // Swap failed — best-effort revert to the lens we just closed so
        // the session keeps its video instead of dying for nothing.
        val reverted = previousName?.let { name ->
            var rc: CameraVideoCapturer? = null
            runCatching {
                val capturer = enumerator.createCapturer(name, cameraEvents())
                rc = capturer
                capturer.initialize(helper, context, FrameMeter(src.capturerObserver))
                // v1.22.2: largest 4:3 full-FOV size here too.
                if (enumerator.isFrontFacing(name))
                    startCaptureFullFov(capturer, enumerator, name, 1280, 960, 24)
                else
                    startCaptureFullFov(capturer, enumerator, name, 1600, 1200, 15)
                capturer
            }.onFailure {
                Log.e(TAG, "camera swap REVERT also failed", it)
                runCatching { rc?.dispose() }
            }.getOrNull()
        }
        if (reverted != null) {
            videoCapturer = reverted
            sendText("camswap_failed:the $wantLabel camera refused to open — still on the previous camera")
        } else {
            sendText("camswap_failed:camera switch failed and the previous camera is gone")
            // onCameraError (if the HAL reported anything) or the owner's
            // no-frames watchdog ends the session honestly — never a silent
            // black rectangle.
        }
    }

    /**
     * v1.24.02 (the "Live audio microphone block" round): release ONLY the
     *  microphone and keep the session (video / screen frames / data
     *  channel) alive. The owner's ask: "realtime camera on, muted, then
     *  live audio on — live audio should still run". The old handover
     *  STOPPED the whole realtime session (camera gone) to free the mic for
     *  LiveStreamService; now a camera+mic session keeps its video.
     *
     * Mechanism (UNIFIED_PLAN): find the audio track's RtpSender,
     *  pc.removeTrack(sender) — this stops the AudioSendStream, which is what
     *  makes the ADM stop recording and release the AudioRecord — then
     *  dispose the track and the AudioSource. Video senders are untouched.
     *  onRenegotiationNeeded is a no-op here (the owner keeps the last SDP;
     *  its inbound audio simply goes silent — exactly the mute the owner
     *  wanted). Runs on the engine executor so it serializes with stop()'s
     *  dispose ladder: whichever runs second sees the fields the first
     *  nulled, never a freed native.
     *
     * @return true when this engine actually held a live audio source (the
     *  caller owes the 1.5 s release settle); false when there was nothing to
     *  release (no mic track / already stopped).
     */
    fun releaseMicKeepSession(): Boolean {
        if (stopped) return false
        // Caller-thread ESTIMATE only — decides whether the caller owes the
        // settle. The authoritative check (and every field read that touches
        // a native) happens under the executor: stop()'s dispose ladder runs
        // there too, so whichever turn is second sees nulled fields, never a
        // freed native (a pc captured HERE would be a dangling pointer if
        // stop() disposed it before this turn ran — the R-1 crash class).
        if (audioSource == null || pc == null) return false
        runCatching {
            executor.execute {
                if (stopped || nativesFreed) return@execute
                val pcRef = pc ?: return@execute
                val src = audioSource ?: return@execute
                runCatching {
                    for (s in pcRef.senders) {
                        val t = s.track()
                        if (t is AudioTrack) {
                            runCatching { pcRef.removeTrack(s) }
                            runCatching { t.dispose() }
                        }
                    }
                }
                runCatching { src.dispose() }
                if (audioSource === src) audioSource = null
                Log.i(TAG, "microphone released for the live-audio lane (session keeps video)")
            }
        }.onFailure { Log.w(TAG, "mic-release post failed", it) }
        return true
    }

    /** Tear everything down. Safe to call multiple times. */
    fun stop() {
        if (!stopOnce.compareAndSet(false, true)) return
        stopped = true
        // v1.22.18: never let a pending frame-meter report fire after the
        // session is gone (it would sendText into a dead channel).
        camActualReport?.let { camMeterHandler.removeCallbacks(it) }
        camActualReport = null
        // v1.22.20: same for the periodic network monitor — a late tick
        // must never sendText into a dead channel (and must not leak a
        // self-reposting runnable past the engine it belonged to).
        netReportTick?.let { netHandler.removeCallbacks(it) }
        netReportTick = null
        // v1.23.33 (kid ANR batch): retire the monitor thread with the
        // engine (quitSafely — a tick already past the guards above drains
        // first). stop() is single-shot (the stopOnce CAS), so this runs
        // exactly once per engine.
        runCatching { monitorThread.quitSafely() }
        // v1.22.3 (audit H14): invalidate in-flight SDP callbacks BEFORE
        // the teardown below disposes the pc they may be about to touch.
        pcEpoch.incrementAndGet()
        executor.execute {
            // v1.23.77 (deep-audit B-6): mark the natives as being freed
            // FIRST — before ANY dispose below — so every sender's check
            // (see [nativesFreed]) starts firing for the whole dispose
            // ladder, not just after the fields go null at its end.
            nativesFreed = true
            runCatching {
                // v1.23.57 (full audit R-1, the RealtimeClient H-06 pattern):
                // capture the CURRENT references, dispose them, then NULL THE
                // FIELDS in this same executor turn. The old shape left
                // pc/dataChannel/controlChannel/... pointing at FREED native
                // objects — the unlock-records pull loop (appScope, survives
                // session teardown) and the a11y gesture-ack callbacks kept
                // calling sendControlText for seconds after stop(), and a
                // state()/send() on a disposed native is a SIGSEGV no
                // runCatching can catch. Null fields make every sender's
                // existing null-guards actually fire.
                val capLocal = videoCapturer
                val gateLocal = cameraGate
                val shLocal = surfaceHelper
                val ccLocal = controlChannel
                val dcLocal = dataChannel
                val pcLocal = pc
                val asLocal = audioSource
                val vsLocal = videoSource
                val facLocal = factory
                val amLocal = audioModule
                runCatching { capLocal?.stopCapture() }
                runCatching { capLocal?.dispose() }
                // v1.23.19: restore the owner's camera block (if this
                // session lifted it) — best-effort, the heartbeat ensure()
                // re-asserts it anyway.
                runCatching { gateLocal?.close() }
                runCatching { shLocal?.dispose() }
                runCatching { ccLocal?.close() }
                runCatching { dcLocal?.close() }
                runCatching { pcLocal?.close() }
                runCatching { pcLocal?.dispose() }
                runCatching { asLocal?.dispose() }
                runCatching { vsLocal?.dispose() }
                runCatching { facLocal?.dispose() }
                runCatching { amLocal?.release() }
                runCatching { eglBase.release() }
                videoCapturer = null
                cameraGate = null
                surfaceHelper = null
                controlChannel = null
                dataChannel = null
                pc = null
                audioSource = null
                videoSource = null
                factory = null
                audioModule = null
            }.onFailure { Log.w(TAG, "engine teardown hiccup", it) }
            executor.shutdown()
        }
    }

    // ---------------------------------------------------------------- private

    /**
     * v1.22.3 (audit H13): guarded executor post. The v1.21.5 (audit N2)
     * fix guarded onRemoteAnswer/onRemoteCandidate, but three more bare
     * execute() calls survived inside WebRTC callbacks (the candidate
     * flush, CONNECTED's applyPreferFramerate and the camswap hop): a
     * late callback after stop() shut the executor down threw
     * RejectedExecutionException straight out of a native thread and
     * crashed the app. A rejected late callback is a logged no-op now.
     */
    private fun post(block: () -> Unit) {
        runCatching { executor.execute(block) }.onFailure {
            Log.w(TAG, "late callback rejected (engine stopped): ${it.message}")
        }
    }

    private val pcObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            // v1.23.33 (audit L-05): every OTHER pc callback here is
            // stopped/pcEpoch-guarded; this one could still fire after a
            // relay-retry swap (stop() + epoch bump), pushing a DEAD pc's
            // candidates into the session doc as if they were live ones.
            if (stopped) return
            ownCandidates.add(candidate.sdp)
            listener.onLocalCandidate(candidateToString(candidate))
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            // v1.23.12 (audit H2): EVERY state is stopped-guarded now, not
            // just CLOSED. A FAILED dispatched between stop() (relay-retry
            // swap / session end) and the executor's pc.close() used to reach
            // the service's "failed" handler, which could claim the relay
            // retry on a DEAD session and start a zombie engine with a hot
            // mic nobody owns — the next audio session then opened a second
            // AudioRecord beside it and BOTH delivered silence (the exact
            // failure mode the v1.21.3 concurrent-capture fix exists to
            // prevent). Same suppression discipline the SDP callbacks
            // already carry (pcEpoch guards); a CONNECTED on a dead engine
            // is likewise a no-op (no net monitor restart).
            if (stopped) return
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    listener.onStateChanged("connected")
                    // v1.15.0: report the SELECTED pair — which candidate
                    // type actually won (host = true direct, relay = TURN)
                    // and the measured RTT of that exact path.
                    reportSelectedPair("kid", "owner")
                    // v1.20.1: re-apply the smooth-motion preference once
                    // negotiated — some builds reject setParameters before
                    // the answer exists, and this one must not be missable.
                    post { applyPreferFramerate() }
                    // v1.22.20 SMOOTH VIDEO: camera kinds also start the
                    // 5 s uplink monitor — the kid-side half of the "whose
                    // network is bad" verdict (see startNetMonitor).
                    if (kind == RealtimeService.KIND_CAMERA ||
                        kind == RealtimeService.KIND_CAM_AUDIO ||
                        kind == RealtimeService.KIND_BACK_CAMERA
                    ) startNetMonitor()
                }
                PeerConnection.PeerConnectionState.DISCONNECTED ->
                    // v1.23.53 (RT-B): surfaced for the kid-side orphan
                    // guard (see RtOrphanGuard) — DISCONNECTED is ICE
                    // consent loss / a radio flap: not dead yet (continual
                    // gathering or the relay retry can still recover the
                    // pair), so the SERVICE only arms its dead-link clock
                    // and keeps streaming. Previously this state fell into
                    // the `else -> Unit` sink, which was fine while the
                    // 10-minute cap was the only mid-stream bound — with
                    // the cap gone, the guard needs to SEE it.
                    listener.onStateChanged("disconnected")
                PeerConnection.PeerConnectionState.FAILED ->
                    listener.onStateChanged("failed")
                PeerConnection.PeerConnectionState.CLOSED -> {
                    // v1.22.3 (audit M): a CLOSED pc means the link is over —
                    // but our OWN stop() also closes the pc (relay-retry swap,
                    // session end), and that self-inflicted echo must not be
                    // reported as "the owner hung up" (the service ends the
                    // whole session on it). stop() sets this flag BEFORE the
                    // teardown closes the pc, so the echo is always suppressed
                    // and only a CLOSED on a LIVE engine is delivered.
                    // (v1.23.12: redundant with the guard at the top of
                    // onConnectionChange — kept as self-documenting belt.)
                    if (!stopped) listener.onStateChanged("closed")
                }
                else -> Unit
            }
        }

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {}
        override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
        override fun onTrack(transceiver: RtpTransceiver?) {}
    }

    private val dcObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            // Round 2 fix (rtservice#1): the channel observers' state()
            // probe rides the same dispose window — a CLOSED transition
            // fired by stop()'s dc.close() could still be executing when
            // the teardown turn's dispose freed the channel under it.
            if (nativesFreed) return
            Log.i(TAG, "kid data channel: ${dataChannel?.state()}")
            // v1.22.15: the channel just OPENED — the caminfo report from
            // session start was queued (the channel did not exist yet) and
            // is safe to deliver now. sendText itself re-checks OPEN, and
            // a non-OPEN race simply leaves the report queued for the next
            // transition (the owner also re-receives it after every flip /
            // wide toggle, so one missed copy is never fatal).
            if (dataChannel?.state() == DataChannel.State.OPEN) {
                pendingCamInfo?.let { sendText("caminfo:$it") }
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            // Check mode: echo the owner's ping straight back so the owner
            // can measure the round-trip time on a REAL connection.
            if (buffer.binary) return
            runCatching {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val message = String(bytes, Charsets.UTF_8)
                if (message.startsWith("ping:")) {
                    sendText("pong:" + message.removePrefix("ping:"))
                }
                // v1.20.0 FLIP CAMERA: the owner's live control message. Runs
                // on the engine executor so it serializes with start()/stop()
                // and any earlier swap; the reply (camswapped:… /
                // camswap_failed:…) rides this same channel.
                // v1.20.1: ack IMMEDIATELY, before the slow camera close+
                // reopen even starts — closing one lens and opening the
                // other takes 6 s+ on some camera HALs, and the owner's old
                // single 6 s timeout fired into silence mid-swap. With the
                // ack the owner KNOWS this phone is switching and waits for
                // the final result instead of reporting a fake timeout.
                if (message == "camswap") {
                    sendText("camswap_ack")
                    post { handleCameraSwapRequest() }
                }
                // v1.22.15 WIDE VIEW: the owner's live full-sensor toggle.
                // Ack first, then hop to the engine executor so the capture
                // change serializes with start()/stop()/swap.
                if (message == "camwide") {
                    post { handleCameraWideRequest() }
                }
                // v1.22.0 SCREEN CONTROL: the owner's control message
                // (v1.22.1: routed by [routeControlText], shared with the
                // reliable "rtc" lane — commands may arrive on either).
                routeControlText(message)
            }.onFailure { Log.w(TAG, "data-channel message failed", it) }
        }
    }

    private fun sendText(message: String): Boolean {
        // v1.23.77 (deep-audit B-6): the dispose->null-field window guard —
        // see [nativesFreed].
        if (nativesFreed) return false
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        // v1.23.69 (stability round): dc.send() returns FALSE when the
        // send buffer refuses the message (clogged SCTP association) —
        // the old code discarded the result, so ugrec chunks,
        // ctl_ok/ctl_fail acks and caminfo silently vanished: the owner's
        // tap-ack deferred hung until its timeout and pull trails lost
        // chunks only ugtotal could explain. The Boolean now flows out so
        // callers can pace/retry; a refused send is logged, never silent.
        val sent = runCatching {
            dc.send(
                DataChannel.Buffer(
                    ByteBuffer.wrap(message.toByteArray(Charsets.UTF_8)),
                    false,
                )
            )
        }.getOrDefault(false)
        if (!sent) Log.w(TAG, "rt lane refused a send (${message.length} chars) — dropped")
        return sent
    }

    /**
     * v1.22.1: one choke point for owner->kid control text — used by BOTH
     * the frame lane ("rt") and the reliable control lane ("rtc"), so an
     * owner on any version reaches the same router. Malformed payloads get
     * an honest ctl_fail:…:bad_message ack (seq 0) — garbage never kills
     * the session.
     */
    private fun routeControlText(message: String) {
        if (!message.startsWith(ControlProtocol.MSG_PREFIX)) return
        // v1.22.3 (audit H2 — least privilege): control traffic (gesture
        // injection) is legal ONLY on a KIND_CONTROL session. Before this
        // gate a ctl: message riding ANY session's data channel (audio /
        // camera / check) reached the same injector — with the screen lit,
        // a hijacked non-control lane could tap and swipe this phone. The
        // owner's UI only ever sends ctl: on control sessions
        // (ScreenControlViewModel.start(KIND_CONTROL)), so legitimate
        // traffic is unaffected; every other kind now ignores it outright.
        if (kind != RealtimeService.KIND_CONTROL) {
            Log.w(TAG, "ctl: dropped — session kind '$kind' is not control")
            return
        }
        val payload = message.removePrefix(ControlProtocol.MSG_PREFIX)
        val cmd = ControlProtocol.parseCommand(payload)
        if (cmd == null) {
            sendControlText(
                ControlProtocol.encodeAck(ControlProtocol.Ack.Failed("bad_message"), 0)
            )
        } else {
            listener.onControlCommand(cmd)
        }
    }

    /**
     * The reliable "rtc" lane's observer (v1.22.1) — see [controlChannel].
     * Control commands only; frames and camera chatter stay on "rt".
     */
    private val controlDcObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            // Round 2 fix (rtservice#1): same dispose-window guard as the
            // frame lane's observer above.
            if (nativesFreed) return
            Log.i(TAG, "kid control channel: ${controlChannel?.state()}")
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return // control is text-only by design
            runCatching {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val message = String(bytes, Charsets.UTF_8)
                if (message.startsWith("ping:")) {
                    // Echo on the same lane (parity with "rt"; current
                    // owners ping on "rt" — future-proofing only).
                    sendControlText("pong:" + message.removePrefix("ping:"))
                }
                routeControlText(message)
            }.onFailure { Log.w(TAG, "control-channel message failed", it) }
        }
    }

    /** This engine's own candidate counts — "host=2 srflx=2 relay=2". */
    fun ownCandidateCounts(): String = countCandidates(ownCandidates)

    /**
     * v1.20.2 THE "REALTIME SHOWS LESS AREA THAN THE SNAPSHOT" FIX —
     * v1.22.2 THE SECOND ROUND (field evidence: the crop was STILL there).
     *
     * The SNAPSHOT feature (CameraX ImageCapture) defaults to the sensor's
     * FULL 4:3 view — the maximum area the lens physically gives. The
     * realtime path used to just call startCapture(1600, 1200, 15) and let
     * WebRTC's closest-match pick the actual size: |Δw|+|Δh|, so on devices
     * without a 1600x1200 mode the 16:9 1920x1080 often WON over the 4:3
     * 1280x960 (440 vs 560) — a silent ~25% vertical crop. v1.20.2 fixed
     * THAT by picking an exact 4:3 size... but the CLOSEST one to the ideal
     * (front: 1280x960) — and the user's kid phone proved that is not
     * enough either: measured against a same-position snapshot, the live
     * video still showed the same width with ~30-40% LESS vertical world
     * (the ceiling fan above and the roof edge gone) — i.e. that device's
     * 1280x960 mode is a CENTER-CROPPED (zoomed) readout, not the full
     * sensor view. HALs expose cropped sub-modes like that regularly; there
     * is no API that says which modes are cropped.
     *
     * The honest heuristic that matches what CameraX/photo mode uses —
     * refined over three field reports (v1.20.2 → v1.22.2 → v1.22.10 →
     * v1.22.12): infer the sensor's NATIVE aspect from its single largest
     * listed mode (the full readout is always the biggest output; a crop
     * of it is always smaller), then take the LARGEST mode of THAT aspect,
     * capped at 2048x1536 so no weak encoder is handed a 12 MP stream.
     *   • 4:3-native sensor → largest in-cap 4:3 mode (full FOV, binned);
     *     its 16:9 modes are height crops and lose even at higher pixel
     *     counts (the v1.22.10 blind spot: 1920x1080 = 2.07 MP used to beat
     *     the true full view 1600x1200 = 1.92 MP when every bigger 4:3 mode
     *     exceeded the cap).
     *   • 16:9-native sensor → largest in-cap 16:9 mode; any listed 4:3
     *     mode is a width crop (the v1.22.2 blind spot).
     *   • exotic native aspect → plain largest-area fallback (v1.22.10).
     * Returns null only when the camera lists nothing usable; the caller
     * then falls back to the legacy closest-match behavior — the same view
     * as before, never worse. The owner renders SCALE_ASPECT_FIT in a 4:3
     * box, so a 16:9-native stream letterboxes with ZERO content loss.
     */
    private fun fullFovCaptureSize(
        enumerator: Camera2Enumerator,
        cameraName: String,
        @Suppress("UNUSED_PARAMETER") idealWidth: Int,
        @Suppress("UNUSED_PARAMETER") idealHeight: Int,
    ): CameraEnumerationAndroid.CaptureFormat? {
        val formats = runCatching { enumerator.getSupportedFormats(cameraName) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val maxArea = 2048 * 1536
        // History: v1.22.2 picked 4:3 only (broke 16:9-native sensors —
        // every 4:3 mode there is a width crop); v1.22.10 picked plain
        // max-area across 4:3 + 16:9 (broke 4:3-native sensors whose big
        // 4:3 modes exceed the cap — the 16:9 crop 1920x1080 out-counted
        // the true full view 1600x1200). v1.22.12 resolves BOTH by first
        // inferring the sensor's native aspect from its largest mode, then
        // taking the largest in-cap mode of that same aspect (details in
        // the v1.22.12 block below).
        fun aspectNear(f: CameraEnumerationAndroid.CaptureFormat, target: Double) =
            abs(f.width.toDouble() / f.height - target) <= 0.03
        val candidates = formats.filter { f ->
            val w = f.width
            val h = f.height
            if (w <= 0 || h <= 0 || w * h > maxArea) return@filter false
            aspectNear(f, 4.0 / 3.0) || aspectNear(f, 16.0 / 9.0)
        }
        // v1.22.12 ("STILL only a tiny area visible"): the v1.22.10 max-area
        // tie-break had a blind spot. A 4:3-NATIVE sensor whose big 4:3 modes
        // all exceed the 3.1 MP encoder cap (8 MP selfie cams: 3264x2448 and
        // 2592x1944 both filtered out, no 2048x1536 listed) leaves the 16:9
        // CROP mode 1920x1080 (2.07 MP) as the "largest" candidate — beating
        // the true full-FOV binned 1600x1200 (1.92 MP). Result: the live view
        // became a WIDTH-FULL, HEIGHT-CROPPED 16:9 window — the field report
        // ("640x360, koto olpo jayga dekha jay") was exactly this, and the
        // owner's 4:3 FIT box letterboxed it on top, shrinking the picture
        // twice over.
        //
        // THE FIX — infer the sensor's NATIVE aspect from its LARGEST listed
        // mode (the full readout is always the biggest output; every smaller
        // same-aspect mode is a binned/skipped full view, never a crop) and
        // prefer in-cap modes of THAT aspect:
        //   • 4:3-native (largest = e.g. 3264x2448): pick the largest in-cap
        //     4:3 (1600x1200/2048x1536) — full FOV, fills the owner's 4:3 box
        //     edge-to-edge. The 16:9 crop mode loses even when its pixel
        //     count is higher.
        //   • 16:9-native (largest = e.g. 2560x1440): pick the largest in-cap
        //     16:9 — the full readout; any listed 4:3 would be a width crop.
        //   • exotic native aspect: fall back to plain max-area (v1.22.10).
        val largestOverall = formats
            .filter { it.width > 0 && it.height > 0 }
            .maxWithOrNull(
                compareBy(
                    { it.width.toLong() * it.height.toLong() },
                    { if (aspectNear(it, 4.0 / 3.0)) 1L else 0L },
                )
            )
        val nativeAspect = when {
            largestOverall == null -> null
            aspectNear(largestOverall, 4.0 / 3.0) -> "4:3"
            aspectNear(largestOverall, 16.0 / 9.0) -> "16:9"
            else -> null
        }
        if (candidates.isNotEmpty()) {
            // v1.22.2: field-diagnosis log — every full-readout candidate
            // this camera offers (a future "still cropped" report is
            // answerable from this one line in logcat).
            Log.i(
                TAG,
                "camera full-FOV candidates (4:3 + 16:9): " + candidates.joinToString(", ") {
                    "${it.width}x${it.height}@≤${it.framerate.max / 1000}"
                } + " · sensor native: ${largestOverall?.width}x${largestOverall?.height}" +
                    " (${nativeAspect ?: "?"})"
            )
        }
        // Native-aspect modes first (full readout of THIS sensor shape);
        // plain max-area only when none match (exotic sensor).
        val pool = when (nativeAspect) {
            "4:3" -> candidates.filter { aspectNear(it, 4.0 / 3.0) }
            "16:9" -> candidates.filter { aspectNear(it, 16.0 / 9.0) }
            else -> emptyList()
        }.ifEmpty { candidates }
        // THE LARGEST-AREA mode wins within the pool — the sensor's widest
        // readout. On devices where every mode shares the same full FOV this
        // is simply a sharper picture; on devices with cropped sub-modes it
        // is the difference between the zoomed live view and the full-area
        // snapshot view. Area ties prefer 4:3 (matches the UI box).
        return pool.maxWithOrNull(
            compareBy(
                { it.width.toLong() * it.height.toLong() },
                { if (aspectNear(it, 4.0 / 3.0)) 1L else 0L },
            )
        )
    }

    /**
     * v1.20.2: start capture at the EXACT full-FOV 4:3 size this camera
     * really supports (falls back to the legacy closest-match request when
     * the device lists no 4:3 mode). One choke point used by every camera
     * kind, the live flip and the swap revert.
     *
     * v1.22.2: the fps is CLAMPED to the chosen mode's maximum — the
     * largest 4:3 mode (the full-sensor readout this picker now prefers)
     * sometimes tops out below the caller's ideal (e.g. 2048x1536@15 where
     * the caller asked 24), and Camera2Capturer matches formats by an fps
     * range CONTAINING the request — asking for more than the mode's max
     * could reject the very mode we chose. A slightly lower frame rate is
     * the honest price of the full area; MAINTAIN_FRAMERATE degradation
     * then keeps what motion there is continuous.
     */
    private fun startCaptureFullFov(
        capturer: CameraVideoCapturer,
        enumerator: Camera2Enumerator,
        cameraName: String,
        idealWidth: Int,
        idealHeight: Int,
        fps: Int,
    ) {
        val f = fullFovCaptureSize(enumerator, cameraName, idealWidth, idealHeight)
        // v1.22.15 WIDE VIEW: capture the sensor's FULL readout instead of
        // the in-cap mode when there is strong evidence every in-cap mode
        // is a center crop. The evidence: the best in-cap native-aspect
        // mode holds less than 40% of the native readout's area while the
        // native mode itself is video-usable. v1.22.17: "video-usable"
        // dropped from >=12 to >=5 fps — the field phone's 8 MP readout
        // lists ~7-10 fps there, which the old gate silently refused, so
        // auto-wide NEVER engaged ("wide kaj kore na") and the session kept
        // the cropped in-cap mode. A slow-but-full room view is the product;
        // MAINTAIN_FRAMERATE keeps what motion there is continuous.
        // [wideMode] keeps the owner's live toggle (and the flip path) on
        // the mode the user chose.
        val native = nativeReadoutFormat(enumerator, cameraName)
        val nativeFps = (native?.framerate?.max ?: 0) / 1000
        val nativeArea = native?.let { it.width.toLong() * it.height.toLong() } ?: 0L
        val capArea = f?.let { it.width.toLong() * it.height.toLong() } ?: 0L
        val nativeAspectOk = native != null && (
            abs(native.width.toDouble() / native.height - 4.0 / 3.0) <= 0.03 ||
                abs(native.width.toDouble() / native.height - 16.0 / 9.0) <= 0.03
            )
        val autoWide = !wideMode && f != null && native != null && nativeAspectOk &&
            nativeFps >= 5 && nativeArea > capArea * 5 / 2
        val useWide = (wideMode && native != null && nativeFps >= 5) || autoWide
        val chosen = if (useWide) native else f
        wideMode = useWide
        if (chosen != null) {
            val fpsCap = chosen.framerate.max / 1000
            val useFps = if (fpsCap in 1 until fps) fpsCap else fps
            Log.i(
                TAG,
                "full-FOV capture ${chosen.width}x${chosen.height} @$useFps fps " +
                    "(mode max ${chosen.framerate.max / 1000}, ideal " +
                    "$idealWidth x $idealHeight @$fps, wide=$useWide)"
            )
            capturer.startCapture(chosen.width, chosen.height, useFps)
            // v1.22.18: measure what the camera REALLY delivers for this
            // mode (the field back camera promises 3000x3000@15 but ships
            // 816x612@7 — see the FrameMeter block above).
            scheduleCamActualReport()
            // v1.22.15: owner-visible proof of what the camera is really
            // doing — capture mode, native readout, wide state. One glance
            // from the field answers every future "still cropped?" report.
            queueCamInfo(
                "capture=${chosen.width}x${chosen.height}@$useFps" +
                    ";native=${native?.width ?: 0}x${native?.height ?: 0}" +
                    ";wide=" + (if (useWide) "on" else "off") +
                    ";fov=" + fovVerdict(native, chosen.width, chosen.height, useWide)
            )
        } else {
            Log.w(TAG, "no 4:3 mode listed for $cameraName — legacy closest-match fallback")
            capturer.startCapture(idealWidth, idealHeight, fps)
            scheduleCamActualReport()
            queueCamInfo(
                "capture=${idealWidth}x${idealHeight}@$fps" +
                    ";native=${native?.width ?: 0}x${native?.height ?: 0};wide=off" +
                    ";fov=" + fovVerdict(native, idealWidth, idealHeight, false)
            )
        }
    }

    /**
     * v1.20.1: set MAINTAIN_FRAMERATE on every VIDEO sender — the encoder
     * sheds pixels (same field of view, softer detail) instead of whole
     * frames on a weak link, so live video stays in motion. Safe on audio
     * kinds (no video senders -> no-op) and on any failure (best-effort,
     * logged, never fatal).
     *
     * v1.22.20 SMOOTH VIDEO: the same call now also writes the EXPLICIT
     * adaptation ladder on the video encoding. Why this matters: with no
     * bounds the encoder adapts somewhere between its conservative start
     * (~300 kbps) and the media-engine default ceiling, ramping slowly and
     * rarely probing high — the user's field ask is "clear when the network
     * is good, softer but SMOOTH when it is bad, automatic both ways".
     *
     * v1.22.21 SHARPER + QUOTA-AWARE LADDER: floor 150 -> 250 kbps (the
     * field complaint "একদম খারাপ" — at 150 kbps a weak link sheds to a
     * mushy 320x240-ish picture; 250 keeps the "softer but still
     * watchable" promise), and the ceiling is now PATH-AWARE: 5 Mbps on a
     * DIRECT path (the full-sensor wide modes carry real detail worth the
     * bits — the old 3 Mbps flat cap was the ceiling a healthy link hit
     * and could not sharpen past), 2 Mbps while a TURN relay carries the
     * bytes (Cloudflare bills the quota per GB — 2 Mbps is still a crisp
     * picture at roughly a third of the quota burn). [relayingNow] is the
     * verdict the 5 s net monitor reads from the selected candidate pair;
     * null (not known yet) keeps the full 5 Mbps headroom — a healthy
     * link deserves the benefit of the doubt for the first seconds.
     * MAINTAIN_FRAMERATE above still decides WHICH dimension is shed on
     * the way down — always pixels, never motion. Pre-negotiation the
     * encodings list can be empty (Unified Plan fills it at the m-line);
     * the CONNECTED retry is guaranteed to see it, which is why the retry
     * exists.
     *
     * v1.23.85 (the "realtime er resolution clear ta deikho" round): the
     * relay ceiling rises 2 -> 3 Mbps. BD-NAT sends virtually every
     * session through the TURN relay, so the 2 Mbps relay cap was the
     * ceiling the owner's live camera actually lived under — at 1280x960
     * / 1600x1200 capture it read as "not clear". 3 Mbps is +50% detail
     * headroom (a visibly sharper 960p-class picture); the quota math
     * stays comfortable (3 Mbps ~= 1.35 GB/h vs the TURN allocation's
     * monthly headroom — the monitoring app's real usage is a few hours
     * a day at most). The floor stays 250 kbps: a weak link still sheds
     * pixels to stay SMOOTH, exactly the v1.22.20 promise.
     */
    private fun applyPreferFramerate() {
        val p = pc ?: return
        runCatching {
            for (sender in p.senders) {
                val t = sender.track() ?: continue
                if (t.kind() != "video") continue
                val params = sender.parameters ?: continue
                params.degradationPreference =
                    RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                // v1.22.20/21: the explicit bitrate ladder — see kdoc.
                val enc = params.encodings.firstOrNull()
                if (enc != null) {
                    enc.minBitrateBps = 250_000
                    // v1.22.21: relay-aware ceiling; v1.23.85: the relay leg
                    // rises 2 -> 3 Mbps ("realtime er resolution clear ta
                    // deikho" — the relay IS the path almost every BD session
                    // rides, so it owned the picture's sharpness ceiling).
                    enc.maxBitrateBps =
                        if (relayingNow == true) 3_000_000 else 5_000_000
                }
                if (!sender.setParameters(params)) {
                    Log.w(TAG, "degradationPreference not accepted yet (will retry on CONNECTED)")
                }
            }
        }.onFailure { Log.w(TAG, "degradation preference skip: ${it.message}") }
    }

    // ------------------------------------------------------------------
    // v1.22.20 SMOOTH VIDEO / WHOSE NETWORK — the kid-side half of the
    // adaptive-quality story. The encoder side (MAINTAIN_FRAMERATE + the
    // explicit 150 kbps..3 Mbps ladder above) already delivers the user's
    // contract: a weak link makes the picture SOFTER, never choppier, and
    // recovery is automatic. This monitor adds the ANSWERABILITY the user
    // asked for ("kar network kharap dekha jabe") — every 5 s it reads
    // THIS phone's uplink truth from pc.getStats (the bandwidth estimate
    // the encoder itself obeys, the measured send rate, the encoder's
    // live fps + size, the path RTT) and ships a tiny text to the owner:
    //   netinfo:weak|up=310|bw=350|rtt=210|fps=15|816x612
    // The OWNER cross-references it with its OWN arrival stats (loss /
    // freezes — RealtimeClient.startNetMonitor) and names the side on
    // screen: clean arrival + weak kid uplink = "camera phone's net",
    // loss/freeze on arrival = "this phone's net". Deliberately NO loss
    // member in the kid's LEVEL — the loss the owner measures (and echoes
    // back via RTCP) belongs to the owner's verdict, not this one, or the
    // two halves would double-count the same packets and blur the name.
    // ------------------------------------------------------------------
    @Volatile private var netReportTick: Runnable? = null
    private val netHandler = Handler(monitorThread.looper)

    /** Deltas for the send-rate computation (cumulative bytes over the
     *  5 s window). Written from the getStats callback, read on the next
     *  round — @Volatile keeps the latest pair visible across threads. */
    @Volatile private var netLastOutBytes = -1L
    @Volatile private var netLastOutTs = 0L

    /** v1.22.21 PATH VERDICT: the selected candidate pair's ride — true =
     *  a TURN relay carries the bytes (this side's or the owner's
     *  allocation; the cloud bills either way), false = DIRECT
     *  phone-to-phone, null = not measured yet. Written by the 5 s stats
     *  round, read by [applyPreferFramerate]'s relay-aware ceiling. */
    @Volatile private var relayingNow: Boolean? = null

    /** Self-reposting 5 s monitor — started once per CONNECTED camera
     *  session, cancelled by stop() and by any tick that sees [stopped].
     *  Idempotent (a relay-retry CONNECTED must not stack a second tick). */
    private fun startNetMonitor() {
        if (netReportTick != null) return
        netLastOutBytes = -1L
        netLastOutTs = 0L
        val tick = object : Runnable {
            override fun run() {
                if (stopped) {
                    netReportTick = null
                    return
                }
                collectNetStats()
                if (!stopped) netHandler.postDelayed(this, 5_000L)
            }
        }
        netReportTick = tick
        netHandler.postDelayed(tick, 5_000L)
    }

    /** One stats round -> level + compact report to the owner. The level
     *  is CAPACITY-based (this is the only side that can see the uplink's
     *  bandwidth estimate): bad below 200 kbps (even the 150 kbps floor is
     *  unreachable — stutters are likely), weak below 700 kbps (noticeably
     *  soft but still continuous) or a genuinely awful RTT; good otherwise.
     *  Every layer best-effort: a diagnostics path must never break a live
     *  session. */
    private fun collectNetStats() {
        // Round 2 fix (rtservice#1): the dispose-window guard the senders
        // carry (v1.23.77 B-6). A monitor tick that already passed its
        // stopped check could still reach getStats on a pc the teardown
        // executor turn had already freed — pc is nulled only at the END of
        // that turn, and this tick runs on its own handler thread, so the
        // null-check alone left exactly the use-after-free window B-6
        // described for the senders.
        if (nativesFreed) return
        val p = pc ?: return
        runCatching {
            p.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    runCatching {
                        if (stopped || report == null) return
                        val stats =
                            report.getStatsMap() as? Map<String, Any?> ?: return
                        var outBytes = -1L
                        var encFps = 0.0
                        var encW = 0
                        var encH = 0
                        // v1.23.33 (audit L-06): the selected pair, its RTT /
                        // bandwidth and the relay verdict now come from the
                        // ONE shared scanner — this walker keeps only the
                        // outbound-rtp numbers it alone needs.
                        val sp = SelectedPairStats.scan(stats)
                        for (anyS in stats.values) {
                            val s = anyS as? RTCStats ?: continue
                            if (s.getType() != "outbound-rtp") continue
                            val m = s.getMembers() as? Map<String, Any?> ?: continue
                            // Only the VIDEO sender carries framesPerSecond;
                            // the kind member is checked when the build
                            // exposes it.
                            val mediaKind = m["kind"] as? String
                            if (mediaKind == "audio") continue
                            if (mediaKind == null &&
                                m["framesPerSecond"] == null
                            ) continue
                            (m["bytesSent"] as? Number)
                                ?.let { outBytes = it.toLong() }
                            (m["framesPerSecond"] as? Number)
                                ?.let { encFps = it.toDouble() }
                            (m["frameWidth"] as? Number)
                                ?.let { encW = it.toInt() }
                            (m["frameHeight"] as? Number)
                                ?.let { encH = it.toInt() }
                        }
                        val bwBps = sp.bwOutgoingBps ?: -1.0
                        val rttMs = sp.rttMs ?: -1.0
                        // Send rate over the window (cumulative bytes).
                        val now = SystemClock.elapsedRealtime()
                        var upKbps = -1
                        if (netLastOutBytes >= 0 && outBytes > netLastOutBytes &&
                            netLastOutTs > 0
                        ) {
                            val dt = (now - netLastOutTs) / 1000.0
                            if (dt >= 1.0) {
                                upKbps = (
                                    (outBytes - netLastOutBytes) * 8 /
                                        dt / 1000.0
                                    ).toInt()
                            }
                        }
                        if (outBytes >= 0) {
                            netLastOutBytes = outBytes
                            netLastOutTs = now
                        }
                        val bad = (bwBps > 0 && bwBps < 200_000) || rttMs > 1_000
                        val weak = (bwBps > 0 && bwBps < 700_000) || rttMs > 500
                        val level = when {
                            bad -> "bad"
                            weak -> "weak"
                            else -> "good"
                        }
                        // v1.22.21 PATH VERDICT / QUOTA GUARD: a relay
                        // candidate on EITHER end of the selected pair
                        // means the bytes transit a TURN allocation (this
                        // side's or the owner's — the cloud bills either
                        // way). The verdict rides the netinfo report
                        // ("|via=relay|direct") so the owner can put it on
                        // screen, AND flips the encoder ladder's ceiling:
                        // 2 Mbps while relaying (a crisp picture that
                        // spares the quota), the full 5 Mbps on a direct
                        // path. Only a CHANGE re-applies the ladder — a
                        // steady state never churns setParameters. Unknown
                        // types (a build that hides them) keep the last
                        // verdict instead of crying wolf.
                        val lTyp = sp.localType
                        val rTyp = sp.remoteType
                        val via = when (sp.viaRelay) {
                            true -> "relay"
                            false -> "direct"
                            else -> null
                        }
                        if (via != null) {
                            val relayNow = via == "relay"
                            if (relayingNow != relayNow) {
                                relayingNow = relayNow
                                Log.i(
                                    TAG,
                                    "net path: $via (local=$lTyp remote=$rTyp)"
                                )
                                post { applyPreferFramerate() }
                            }
                        }
                        val msg = buildString {
                            append("netinfo:").append(level)
                            if (upKbps >= 0) append("|up=").append(upKbps)
                            if (bwBps > 0) {
                                append("|bw=").append((bwBps / 1000).toInt())
                            }
                            if (rttMs >= 0) {
                                append("|rtt=").append(Math.round(rttMs))
                            }
                            if (encFps > 0) {
                                append("|fps=").append(Math.round(encFps))
                            }
                            if (encW > 0 && encH > 0) {
                                append("|").append(encW).append("x").append(encH)
                            }
                            if (via != null) append("|via=").append(via)
                        }
                        Log.i(TAG, "kid net: $msg")
                        sendText(msg)
                    }.onFailure {
                        Log.w(TAG, "net stats parse failed: ${it.message}")
                    }
                }
            })
        }.onFailure { Log.w(TAG, "net getStats failed: ${it.message}") }
    }

    /**
     * v1.15.0: pc.getStats -> the SELECTED candidate pair. Wrapped in
     * runCatching at every level; on ANY surprise the diag silently falls
     * back to the candidate-count summary — diagnostics must never be able
     * to break a live session.
     */
    private fun reportSelectedPair(localLabel: String, remoteLabel: String) {
        // Round 2 fix (rtservice#1): same dispose-window guard — this fires
        // straight off the CONNECTED signaling callback, and its getStats
        // could land on a pc the stop() teardown had already freed in the
        // same window the net monitor's did.
        if (nativesFreed) return
        val p = pc ?: return
        runCatching {
            p.getStats(object : RTCStatsCollectorCallback {
                override fun onStatsDelivered(report: RTCStatsReport?) {
                    runCatching {
                        if (report == null) return
                        val stats = report.getStatsMap() as? Map<String, Any?> ?: return
                        // v1.23.47 (full-project audit F-24): the FOURTH
                        // hand-rolled stats walker is GONE — this one
                        // escaped the v1.23.33 L-06 consolidation (the
                        // predicate and the candidate-label rendering had
                        // already drifted once; the audit's point is that
                        // every copy WILL drift). The ONE scanner now owns
                        // the selected-pair predicate and the side labels;
                        // this callback keeps only what it alone needs:
                        // the diag line + the listener call.
                        val sp = SelectedPairStats.scan(stats)
                        if (sp.pairId == null) return
                        val info = buildString {
                            append(sp.describeSide(localLabel, local = true))
                            append("; ")
                            append(sp.describeSide(remoteLabel, local = false))
                            sp.rttMs?.let { append("; rtt ").append(it.toLong()).append(" ms") }
                        }
                        Log.i(TAG, "selected pair: $info")
                        listener.onSelectedPair(info)
                    }.onFailure { Log.w(TAG, "stats parse failed: ${it.message}") }
                }
            })
        }.onFailure { Log.w(TAG, "getStats failed: ${it.message}") }
    }
}
