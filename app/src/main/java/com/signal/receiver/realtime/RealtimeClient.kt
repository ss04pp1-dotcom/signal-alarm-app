package com.signal.receiver.realtime

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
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
    }

    companion object {
        private const val TAG = "RealtimeClient"
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val eglBase = EglBase.create()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val appliedCandidates = ConcurrentHashMap.newKeySet<String>()

    /** Exposed so the UI's SurfaceViewRenderer can share the same GL context. */
    val eglContext: EglBase.Context get() = eglBase.eglBaseContext

    private var factory: PeerConnectionFactory? = null
    private var audioModule: JavaAudioDeviceModule? = null
    private var videoSource: VideoSource? = null
    private var surfaceHelper: SurfaceTextureHelper? = null

    @Volatile private var pc: PeerConnection? = null
    private var dataChannel: DataChannel? = null

    /** v1.7.5 FIX: set SYNCHRONOUSLY in the collector before the PC is built
     *  on the executor. The old `pc == null` check raced against the slow
     *  factory init (~200-600 ms): the kid's first ICE candidate snapshot
     *  typically arrives 50-200 ms after the offer snapshot, so
     *  createPcAndAnswer ran TWICE — two PeerConnections, two published
     *  answers (the second overwrote the first), candidates applied to the
     *  wrong PC -> the intermittent "network is blocking a direct connection"
     *  failure. One answer per client lifetime, no exceptions. */
    @Volatile private var answering = false

    @Volatile private var stopped = false
    @Volatile private var gotRtt = false
    @Volatile private var tornDown = false

    /** v1.10.7: dynamic TURN relay servers fetched from the Worker's
     *  /api/turn before the PeerConnection is built — the fix for the
     *  "network is blocking a direct connection" failure between two
     *  carrier-NAT phones (the old openrelay TURN is dead). */
    @Volatile private var dynamicIceServers: List<PeerConnection.IceServer> = emptyList()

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
        wakeTimeoutMs: Long = Constants.RT_CHECK_TIMEOUT_MS,
    ) {
        this.sessionId = sessionId
        this.kind = kind
        this.listener = listener
        listener.onPhase("connecting", "Waiting for the other phone to wake and connect…")

        scope.launch {
            // v1.10.7: fetch TURN relay credentials FIRST (cached, ~0-4 s on
            // a cold miss) so the kid's offer — which may land seconds after
            // the wake push — is answered by a PeerConnection that can
            // actually gather relay candidates. Non-fatal on failure.
            runCatching {
                TurnCredentials.iceServersJson(context)?.let { json ->
                    RealtimeEngine.parseIceServersJson(json)?.let { dynamicIceServers = it }
                }
            }
            RealtimeSignaling.observe(sessionId).collect { session ->
                if (session == null) return@collect
                if (session.status == "stop" || session.status == "failed") {
                    if (!stopped) {
                        stopped = true
                        listener.onPhase(
                            if (session.status == "failed") "failed" else "stopped",
                            if (session.status == "failed")
                                "The other phone could not start the connection."
                            else "The other phone ended the session."
                        )
                        teardown()
                    }
                    return@collect
                }
                // First offer -> build PC + answer exactly once (see the
                // `answering` guard note above — `pc == null` alone raced).
                val offer = session.offerSdp
                if (offer != null && pc == null && !stopped && !answering) {
                    answering = true
                    // v1.13.0: the phone is UP and offering — tell the owner
                    // (also stops the cold-wake retry loop; further pushes
                    // are pointless once the session exists).
                    listener.onPhase(
                        "negotiating",
                        "The phone is up — setting up the direct link…"
                    )
                    createPcAndAnswer(sessionId, offer)
                }
                // Trickled kid candidates (applied whenever they arrive).
                session.kidCandidates.forEach { c ->
                    if (appliedCandidates.add(c)) {
                        val p = pc
                        if (p != null) {
                            executor.execute {
                                runCatching {
                                    RealtimeEngine.stringToCandidate(c)
                                        ?.let { p.addIceCandidate(it) }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Overall watchdog: if the kid never answers the wake signal say so
        // clearly, including the REAL cause on Chinese-ROM kid phones (the
        // app force-closed by a swipe, or frozen by the power manager).
        // v1.13.0: timed by [wakeTimeoutMs] so a cold-wake retry budget
        // (multiple pushes over minutes) is not killed at the old 45 s.
        scope.launch {
            delay(wakeTimeoutMs)
            if (!stopped && pc == null) {
                stopped = true
                listener.onPhase(
                    "failed",
                    "The other phone did not respond — offline, force-closed, " +
                        "blocked by its battery manager, or still on an old " +
                        "app version (needs v1.7.0+)."
                )
                teardown()
            }
        }
    }

    // ---------------------------------------------------------------- pc

    private fun createPcAndAnswer(sessionId: String, offerSdp: String) {
        executor.execute {
            if (stopped) return@execute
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

                val config = PeerConnection.RTCConfiguration(
                    RealtimeEngine.iceServers() + dynamicIceServers
                ).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                }
                pc = factory!!.createPeerConnection(config, pcObserver)
                    ?: error("createPeerConnection returned null")

                pc!!.setRemoteDescription(
                    object : SdpObserver {
                        override fun onSetSuccess() {
                            pc!!.createAnswer(object : SdpObserver {
                                override fun onCreateSuccess(desc: SessionDescription) {
                                    pc!!.setLocalDescription(object : SdpObserver {
                                        override fun onSetSuccess() {
                                            scope.launch {
                                                RealtimeSignaling.publishAnswer(
                                                    sessionId, desc.description
                                                )
                                            }
                                        }
                                        override fun onCreateSuccess(p0: SessionDescription?) {}
                                        override fun onCreateFailure(p0: String?) {}
                                        override fun onSetFailure(p0: String?) {
                                            fail("Could not finalize the connection.")
                                        }
                                    }, desc)
                                }
                                override fun onSetSuccess() {}
                                override fun onCreateFailure(error: String?) {
                                    fail("Could not answer the connection.")
                                }
                                override fun onSetFailure(error: String?) {}
                            }, MediaConstraints())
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

    private val pcObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            val sid = sessionId ?: return
            scope.launch {
                RealtimeSignaling.addOwnerCandidate(
                    sid, RealtimeEngine.candidateToString(candidate)
                )
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    listener?.onPhase("live", "")
                }
                PeerConnection.PeerConnectionState.FAILED -> {
                    if (!stopped && !gotRtt) {
                        stopped = true
                        listener?.onPhase(
                            "failed",
                            "The network is blocking a direct connection " +
                                "(strict NAT / hotspot). The normal LIVE mode still works."
                        )
                        teardown()
                    }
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
            // Kid (offerer) created the "rt" channel — receive frames / pings on it.
            dataChannel = channel
            channel?.registerObserver(dcObserver)
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            val track = transceiver?.receiver?.track() ?: return
            if (track is VideoTrack) {
                listener?.onVideoTrack(track)
            }
        }

        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
            val track = receiver?.track()
            if (track is VideoTrack) listener?.onVideoTrack(track)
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
            if (dataChannel?.state() == DataChannel.State.OPEN) {
                // For the check: ping as soon as the channel opens.
                if (kind == RealtimeService.KIND_CHECK) sendPing()
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            runCatching {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                if (buffer.binary) {
                    listener?.onFrame(bytes)
                } else {
                    val message = String(bytes, Charsets.UTF_8)
                    if (message.startsWith("pong:")) {
                        val sentAt = message.removePrefix("pong:").toLongOrNull() ?: return
                        if (!gotRtt) {
                            gotRtt = true
                            val rtt = SystemClock.elapsedRealtime() - sentAt
                            listener?.onRtt(rtt)
                            if (kind == RealtimeService.KIND_CHECK) {
                                // Check complete — close politely (kid tears
                                // down when it sees status=stop).
                                stopped = true
                                listener?.onPhase("stopped", "")
                                teardown()
                            }
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "owner DC message failed", it) }
        }
    }

    private fun sendPing() {
        val dc = dataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        runCatching {
            dc.send(
                DataChannel.Buffer(
                    ByteBuffer.wrap(
                        ("ping:" + SystemClock.elapsedRealtime()).toByteArray(Charsets.UTF_8)
                    ),
                    false,
                )
            )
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
        if (byOwner) {
            val sid = sessionId
            if (sid != null) {
                SignalApp.get(context).appScope.launch {
                    RealtimeSignaling.setStatus(sid, "stop")
                }
            }
        }
        teardown()
    }

    private fun fail(message: String) {
        listener?.onPhase("failed", message)
    }

    private fun teardown() {
        if (tornDown) return
        tornDown = true
        executor.execute {
            runCatching { dataChannel?.close() }
            runCatching { pc?.close() }
            runCatching { pc?.dispose() }
            runCatching { videoSource?.dispose() }
            runCatching { surfaceHelper?.dispose() }
            runCatching { factory?.dispose() }
            runCatching { audioModule?.release() }
            runCatching { eglBase.release() }
        }
        scope.cancel()
        executor.shutdown()
    }
}
