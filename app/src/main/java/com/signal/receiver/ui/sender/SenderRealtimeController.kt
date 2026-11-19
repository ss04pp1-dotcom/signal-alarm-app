package com.signal.receiver.ui.sender

import com.signal.receiver.SignalApp
import com.signal.receiver.model.SignalType
import com.signal.receiver.realtime.RealtimeClient
import com.signal.receiver.realtime.RealtimeService
import com.signal.receiver.realtime.RealtimeSignaling
import com.signal.receiver.util.FileTransfer
import com.signal.receiver.util.Realtime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.webrtc.VideoTrack

/**
 * =============================================================================
 * v1.7.0 REALTIME — direct phone-to-phone (WebRTC) sessions.
 *
 * v1.23.33 (audit H-21, phase 3): the REALTIME controller — the seventh
 * feature slice out of the SenderViewModel god-class. Owns EXACTLY what it
 * did as inline ViewModel members (bodies are verbatim moves — only
 * `viewModelScope`→[scope], `ui.value`→[readState],
 * `_ui.update{}`→[updateState], `clearRtFrame()`→[clearFrame]
 * and the frame RMW→[pushFrame] changed):
 *  - the CHECK probe (cold-wake retry loop + selected-pair report),
 *  - the five stream kinds with the full listener battery (phase/status,
 *    frames, video track, per-side net reports, the v1.22.17 old-kid
 *    detector, flip/wide acks, caminfo/actual reports),
 *  - the FLIP CAMERA / WIDE VIEW control-channel commands + their honest
 *    timeouts,
 *  - the cold-wake retry loop, its budget and the via= verdict parser,
 *  - STOP (by owner) and the session-doc setup (the shared M-27
 *    RealtimeSignaling.setupWake).
 *
 * The ViewModel keeps what belongs to it: the rt UI slice (RtUiState in
 * SenderUiState), the rtFrame StateFlow the preview collects (the
 * controller pumps it through [pushFrame] and drops it through
 * [clearFrame]), the rtEglContext window and the speaker-mode routing.
 * =============================================================================
 */
internal class SenderRealtimeController(
    private val scope: CoroutineScope,
    private val app: SignalApp,
    private val readState: () -> SenderUiState,
    private val updateState: (((SenderUiState) -> SenderUiState) -> Unit),
    /** Drop the current realtime frame (session end/reset — the preview
     *  must not keep painting a dead session). */
    private val clearFrame: () -> Unit,
    /** Publish a fresh JPEG frame — the VM owns the rtFrame StateFlow and
     *  does the same seq read-modify-write the old inline onFrame did. */
    private val pushFrame: (ByteArray) -> Unit,
) {
    private var rtClient: RealtimeClient? = null

    /**
     * v1.23.77 (deep-audit B-11b): identity token of the rt session the UI
     * is currently running. Bumped on every [rtStart]; the 10 s old-kid
     * detector (armed in onVideoFormat) captures it at ARM time and
     * compares it at FIRE time — the delayed coroutine used to read
     * whatever session happened to be current 10 s later, so a detector
     * armed by a session the owner had already replaced could brand a
     * BRAND-NEW kid "app is OLD" for the crime of not having sent its
     * caminfo in the first milliseconds of a session that started after
     * the timer was armed.
     */
    private val rtSessionCounter = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var currentRtSessionToken = 0L

    /** GL context shared with the UI's video renderer (null = no session). */
    val eglContext: org.webrtc.EglBase.Context?
        get() = rtClient?.eglContext

    /** v1.23.33 (audit H-21 phase 3): does a realtime client exist right
     *  now? The VM's speaker routing and the live-audio engine's
     *  route-ownership check read this at exactly the moments the old
     *  inline code read the ViewModel's rtClient field. */
    val hasClient: Boolean get() = rtClient != null

    /** Route the realtime session's audio to the loudspeaker / earpiece —
     *  the VM's setSpeakerMode calls this while a client exists. */
    fun setLoudspeaker(speakerOn: Boolean) {
        rtClient?.setLoudspeaker(speakerOn)
    }

    /**
     * v1.23.56: LOCAL playback mute — silence THIS phone's playback of the
     * live session's sound without touching the session (the owner's
     * clarified ask: watch the realtime video without hearing it). A no-op
     * between sessions; each NEW session starts audible (RtUiState.muted
     * defaults false), and the client re-applies the state to any track
     * that arrives later (relay-retry rebuild).
     */
    fun setRtMuted(muted: Boolean) {
        rtClient?.setRemoteAudioMuted(muted)
    }

    /** v1.21.10 (audit A): the VM's onCleared teardown — end any live
     *  session BY OWNER so the kid tears down within its observer latency
     *  instead of keeping its MIC/CAMERA hot until the 10-minute cap. */
    fun ownerGone() {
        rtClient?.stop(byOwner = true)
        rtClient = null
    }

    /**
     * THE CHECK BUTTON: proves whether a direct (realtime) connection is
     * possible RIGHT NOW, and reports the measured round-trip time.
     * v1.13.0: cold-wake retry — re-pushes the same session up to
     * [FileTransfer.WAKE_RETRY_MAX_PUSHES] times while still waiting, because
     * a deeply frozen kid phone delivers the FIRST push minutes late.
     */
    fun rtCheck() {
        if (readState().targetDeviceId.isBlank()) return
        val cur = readState().rt
        if (cur.checking || cur.active) return
        rtClient?.stop(byOwner = false)
        rtClient = null
        updateState { it.copy(
            rt = cur.copy(
                checking = true, checkOk = null, checkText =
                "Waking the other phone (push 1/${FileTransfer.WAKE_RETRY_MAX_PUSHES})…",
            )
        ) }
        scope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid, RealtimeService.KIND_CHECK, SignalType.rt_check)) {
                updateState { it.copy(
                    rt = readState().rt.copy(
                        checking = false, checkOk = false,
                        checkText = "Check failed — network problem. Try again.",
                    )
                ) }
                return@launch
            }
            // v1.22.25 (audit 2.1): the user may have tapped STOP while the
            // session doc was still being created — rtStop() found rtClient
            // == null and did nothing. Do not start a session nobody is
            // waiting for; delete the doc so the wake signal that already
            // left dead-ends at the kid instead of waking it into a timeout.
            if (!readState().rt.active && !readState().rt.checking) {
                runCatching { RealtimeSignaling.deleteSession(sid) }
                return@launch
            }
            // v1.13.0: any phase change beyond "connecting" means the phone
            // answered (negotiating/live/stopped/failed) — stop re-pushing.
            // Atomic: the listener fires on the client's IO threads, the
            // retry loop reads it from the main thread.
            val phoneAnswered = java.util.concurrent.atomic.AtomicBoolean(false)
            // v1.15.0: selected-pair report (direct vs TURN relay + its rtt) —
            // threaded into the check result so "why is it a bit slower" is
            // answered in plain sight: a relay detour simply costs some ms.
            val pairInfo = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val client = RealtimeClient(app)
            rtClient = client
            client.start(
                sid, RealtimeService.KIND_CHECK,
                wakeTimeoutMs = rtWakeBudgetMs(),
                listener = object : RealtimeClient.Listener {
                    override fun onPhase(phase: String, message: String) {
                        if (phase != "connecting") phoneAnswered.set(true)
                        if (phase == "failed" || phase == "stopped") {
                            updateState { cur ->
                                if (cur.rt.checking && cur.rt.checkOk == null) {
                                    cur.copy(
                                        rt = cur.rt.copy(
                                            checking = false, checkOk = false,
                                            checkText = message.ifBlank { "Realtime is NOT available right now." },
                                        )
                                    )
                                } else cur
                            }
                        }
                    }

                    override fun onFrame(jpeg: ByteArray) { /* not in check mode */ }

                    override fun onVideoTrack(track: VideoTrack) { /* not in check mode */ }

                    override fun onRtt(roundTripMs: Long) {
                        updateState { cur ->
                            cur.copy(
                                rt = cur.rt.copy(
                                    checking = false, checkOk = true,
                                    checkText = "Realtime is AVAILABLE — connection speed " +
                                        "$roundTripMs ms. Screen / camera / audio will be " +
                                        "near-instant." +
                                        (pairInfo.get()?.let { "\nPath: $it" } ?: ""),
                                )
                            )
                        }
                    }

                    override fun onPairInfo(info: String) {
                        pairInfo.set(info)
                        updateState { cur ->
                            val r = cur.rt
                            if (r.checkOk == true && !r.checking &&
                                !r.checkText.contains("Path:")) {
                                cur.copy(rt = r.copy(checkText = r.checkText + "\nPath: $info"))
                            } else cur
                        }
                    }
                },
            )
            // v1.13.0 COLD-WAKE LOOP: the first push may sit minutes in a
            // frozen phone's delivery queue; each fresh push is another
            // chance to be the one that lands while fresh (< 60 s stale-skip).
            rtWakeRetryLoop(sid, SignalType.rt_check) { phoneAnswered.get() }
        }
    }

    /** Start a realtime (direct P2P) stream: audio | camera | screen. */
    fun rtStart(kind: String) {
        if (readState().targetDeviceId.isBlank()) return
        if (readState().rt.active || readState().rt.checking) return
        val type = when (kind) {
            RealtimeService.KIND_AUDIO -> SignalType.rt_audio
            RealtimeService.KIND_CAMERA -> SignalType.rt_camera
            RealtimeService.KIND_CAM_AUDIO -> SignalType.rt_cam_audio
            RealtimeService.KIND_SCREEN_AUDIO -> SignalType.rt_screen_audio
            RealtimeService.KIND_BACK_CAMERA -> SignalType.rt_back_camera
            else -> SignalType.rt_screen
        }
        val label = when (kind) {
            RealtimeService.KIND_AUDIO -> "audio"
            RealtimeService.KIND_CAMERA -> "camera"
            RealtimeService.KIND_CAM_AUDIO -> "camera + voice"
            RealtimeService.KIND_SCREEN_AUDIO -> "screen + voice"
            RealtimeService.KIND_BACK_CAMERA -> "back camera"
            else -> "screen"
        }
        rtClient?.stop(byOwner = false)
        rtClient = null
        // v1.22.3 (audit H10): a fresh session starts with a clean frame.
        clearFrame()
        // v1.23.77 (deep-audit B-11b): mint THIS session's identity token —
        // see [currentRtSessionToken]. (rtCheck needs no token of its own:
        // the detector only ever arms inside rtStart's listener.)
        val mySessionToken = rtSessionCounter.incrementAndGet()
        currentRtSessionToken = mySessionToken
        updateState { it.copy(
            rt = RtUiState(active = true, kind = kind, phase = "connecting",
                cameraSide = when (kind) {
                    RealtimeService.KIND_CAMERA, RealtimeService.KIND_CAM_AUDIO -> "front"
                    RealtimeService.KIND_BACK_CAMERA -> "back"
                    else -> ""
                },
                statusText = "Waking the other phone (push 1/${FileTransfer.WAKE_RETRY_MAX_PUSHES}) " +
                    "and connecting directly…")
        ) }
        scope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid, kind, type)) {
                clearFrame()
                updateState { it.copy(
                    rt = RtUiState(active = false, checkText = readState().rt.checkText,
                        checkOk = readState().rt.checkOk)
                ) }
                updateState { it.copy(
                    resultText = "Could not start the realtime $label — network problem. Try again.",
                    isError = true
                ) }
                return@launch
            }
            // v1.22.25 (audit 2.1): cancelled while the session doc was being
            // created (rtStop found rtClient == null and did nothing) — tear
            // the doc down quietly instead of starting an unstoppable session.
            if (!readState().rt.active && !readState().rt.checking) {
                clearFrame()
                runCatching { RealtimeSignaling.deleteSession(sid) }
                return@launch
            }
            // v1.13.0: set the moment the kid's offer arrives ("negotiating")
            // or the session ends — the cold-wake loop stops pushing then.
            val phoneAnswered = java.util.concurrent.atomic.AtomicBoolean(false)
            // v1.22.17 OLD-KID DETECTOR: a v1.22.15+ kid ALWAYS sends a
            // caminfo report at capture start (queued until the data channel
            // opens, so it can only be late if the channel itself was late —
            // and then there would be no video either). A live camera session
            // with video flowing but NO caminfo after 10 s means the kid runs
            // a pre-v1.22.15 app: it ignores WIDE VIEW (the 8 s timeout)
            // AND still uses the old cropped camera picker. Named on screen
            // instead of failing silently — "wide kaj kore na" answered in
            // one glance. One check per session; a late caminfo clears the
            // warning (see onCameraInfo).
            val oldKidCheckFired = java.util.concurrent.atomic.AtomicBoolean(false)
            val client = RealtimeClient(app)
            rtClient = client
            client.start(
                sid, kind,
                wakeTimeoutMs = rtWakeBudgetMs(),
                speakerOn = readState().speakerOn,
                listener = object : RealtimeClient.Listener {
                    override fun onPhase(phase: String, message: String) {
                        if (phase != "connecting") phoneAnswered.set(true)
                        updateState { cur ->
                            val r = cur.rt
                            if (!r.active) return@updateState cur
                            when (phase) {
                                "negotiating" -> cur.copy(
                                    rt = r.copy(
                                        phase = "negotiating",
                                        statusText = message.ifBlank {
                                            "The phone is up — setting up the direct link…"
                                        },
                                    )
                                )
                                "live" -> cur.copy(
                                    rt = r.copy(
                                        phase = "live",
                                        // v1.23.41: neutral until the PAIR
                                        // verdict lands (onPairInfo, a beat
                                        // later) — calling every session
                                        // "Direct connection live" while the
                                        // selected pair was a TURN relay was
                                        // a lie the field saw every day.
                                        statusText = "Connection live — this is REALTIME ($label).",
                                    )
                                )
                                "stopped" -> {
                                    clearFrame()
                                    // v1.23.6: the quiet card-vanish is over.
                                    // A session ended BY THE OTHER SIDE now
                                    // leaves its reason on screen (the kid's
                                    // autopsy stopReason rides the phase
                                    // message — RealtimeClient doc observer).
                                    // The owner's own STOP never reaches this
                                    // branch (stop(byOwner = true) fires no
                                    // phase), and an empty message keeps the
                                    // previous resultText untouched.
                                    val endedText = message.trim()
                                    cur.copy(
                                        rt = RtUiState(checkOk = r.checkOk, checkText = r.checkText)
                                            .let { it.copy(statusText = "") },
                                        resultText = if (endedText.isNotEmpty()) endedText else cur.resultText,
                                        isError = false,
                                    )
                                }
                                "failed" -> {
                                    clearFrame()
                                    cur.copy(
                                        rt = RtUiState(
                                            checkOk = r.checkOk, checkText = r.checkText,
                                        ),
                                        resultText = message.ifBlank { "Realtime $label failed." },
                                        isError = true,
                                    )
                                }
                                else -> cur
                            }
                        }
                    }

                override fun onFrame(jpeg: ByteArray) {
                    // v1.22.3 (audit H10): frames ride their OWN StateFlow —
                    // no more per-frame copies of the whole SenderUiState
                    // (the recomposition storm behind a laggy UI while a
                    // realtime session ran). The phase promotion below runs
                    // only ONCE per session (idempotent copy → equal state →
                    // StateFlow suppresses the re-emission).
                    if (!readState().rt.active) return
                    pushFrame(jpeg)
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active || r.phase == "live") cur
                        else cur.copy(rt = r.copy(phase = "live"))
                    }
                }

                override fun onVideoTrack(track: VideoTrack) {
                    updateState { cur ->
                        if (!cur.rt.active) return@updateState cur
                        cur.copy(rt = cur.rt.copy(videoTrack = track, phase = "live"))
                    }
                }

                override fun onRtt(roundTripMs: Long) { /* stream mode — not used */ }

                override fun onPairInfo(info: String) {
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active) return@updateState cur
                        // v1.23.41: HONEST PATH TEXT. The old line hardcoded
                        // "Direct connection live" even when the selected
                        // pair carried BOTH ends through the TURN relay — the
                        // CLK-LX2 field reality (owner 4G CGNAT + kid ISP NAT
                        // block every direct pair, every session relays), so
                        // the screen said "Direct" and "Path: … relay…" in
                        // the same sentence. Name the winning path plainly:
                        // a relay session is a WORKING session, not a
                        // degraded one — but it must not be called "direct".
                        val relayed = info.contains("relay")
                        val verdictText = if (relayed) {
                            "Relay connection live — this is REALTIME ($label), " +
                                "carried through the TURN relay (phone-to-phone " +
                                "direct is blocked between these two networks " +
                                "right now; everything still works)."
                        } else {
                            "Direct connection live — this is REALTIME ($label)."
                        }
                        cur.copy(
                            rt = r.copy(
                                statusText = verdictText + " Path: $info"
                            )
                        )
                    }
                }

                // v1.22.2: the first decoded frame's real resolution + fps —
                // shown right under the live video so the full-FOV change is
                // verifiable in the field without logcat.
                override fun onVideoFormat(info: String) {
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active) return@updateState cur
                        cur.copy(rt = r.copy(videoInfo = info))
                    }
                    // v1.22.17: video is flowing — arm the ONE old-kid check
                    // for camera kinds (only they have a video track). Fire
                    // once per session, 10 s later, and only name the problem
                    // if caminfo still has not arrived by then.
                    if (oldKidCheckFired.compareAndSet(false, true)) {
                        val k = readState().rt.kind
                        if (k == RealtimeService.KIND_CAM_AUDIO ||
                            k == RealtimeService.KIND_CAMERA ||
                            k == RealtimeService.KIND_BACK_CAMERA
                        ) {
                            scope.launch {
                                kotlinx.coroutines.delay(10_000L)
                                // v1.23.77 (deep-audit B-11b): only judge the
                                // session that ARMED this check — a newer
                                // rtStart bumped the token, and its fresh
                                // caminfo window is not this timer's business.
                                if (currentRtSessionToken != mySessionToken) return@launch
                                val cur = readState().rt
                                if (cur.active && cur.phase == "live" &&
                                    cur.cameraInfo.isBlank()
                                ) {
                                    updateState { c ->
                                        val r2 = c.rt
                                        if (!r2.active || !r2.cameraInfo.isBlank()) c
                                        else c.copy(
                                            rt = r2.copy(
                                                statusText = "The other phone's app is OLD " +
                                                    "(pre-v1.22.15) — it ignores WIDE VIEW and uses " +
                                                    "the old cropped camera view. Install the latest " +
                                                    "APK on THAT phone."
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // v1.22.20 SMOOTH VIDEO / WHOSE NETWORK: the kid's 5 s
                // uplink report (level + "up=…|bw=…|rtt=…"). Combined with
                // onLocalNet below, this is the "whose network is bad"
                // verdict the owner reads on screen: clean arrival here +
                // weak kid uplink = camera phone's net.
                // v1.22.21: the report may also carry "|via=relay|direct"
                // (the kid's read of the selected candidate pair — the
                // same pair this phone's own onLocalNet reads from the
                // other end; either landing first sets the path verdict).
                override fun onRemoteNet(level: String, detail: String) {
                    val via = viaFromDetail(detail)
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active) return@updateState cur
                        cur.copy(
                            rt = r.copy(
                                netKidLevel = level, netKidText = detail,
                                netViaRelay = via ?: r.netViaRelay,
                            )
                        )
                    }
                }

                // v1.22.20: THIS phone's own arrival quality every 5 s
                // (inbound loss / freezes / decode fps) — loss on arrival
                // names THIS phone's side; a soft-but-continuous picture
                // stays the kid's report to make. v1.22.21: the detail also
                // carries this phone's OWN path verdict ("|via=…" from the
                // selected candidate pair) — the DIRECT / TURN RELAY badge
                // on screen.
                override fun onLocalNet(level: String, detail: String) {
                    val via = viaFromDetail(detail)
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active) return@updateState cur
                        cur.copy(
                            rt = r.copy(
                                netOwnLevel = level, netOwnText = detail,
                                netViaRelay = via ?: r.netViaRelay,
                            )
                        )
                    }
                }

                // v1.20.0: the kid finished the requested camera swap.
                override fun onCameraSide(side: String) {
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active || r.kind != RealtimeService.KIND_CAM_AUDIO) return@updateState cur
                        cur.copy(
                            rt = r.copy(
                                cameraSide = side,
                                flipPending = false,
                                flipAck = false,
                                statusText = "Camera switched to the " +
                                    (if (side == "back") "BACK" else "FRONT") + " lens — live. " +
                                    if (side == "back") "Widest full-area view."
                                    else "Face view.",
                            )
                        )
                    }
                }

                // v1.20.1: the kid acked — lens swap in progress on a phone
                // whose camera re-open can legally take several seconds.
                override fun onCameraSideAck() {
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active || r.kind != RealtimeService.KIND_CAM_AUDIO) return@updateState cur
                        cur.copy(
                            rt = r.copy(
                                flipAck = true,
                                statusText = "Switching the lens — the other phone is re-opening " +
                                    "its camera (this can take a few seconds on some phones)…"
                            )
                        )
                    }
                }

                // v1.20.0: the kid could not swap (honest reason).
                override fun onCameraSideFailed(reason: String) {
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active || r.kind != RealtimeService.KIND_CAM_AUDIO) return@updateState cur
                        cur.copy(
                            rt = r.copy(
                                flipPending = false,
                                flipAck = false,
                                statusText = "Camera switch failed ($reason)."
                            )
                        )
                    }
                }

                // v1.22.15 WIDE VIEW: the kid applied / refused the live
                // full-sensor capture toggle. state "on" = the snapshot's
                // whole area, "off" = normal mode, "failed" = honest reason
                // (session keeps the previous mode).
                override fun onCameraWide(state: String, detail: String) {
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active) return@updateState cur
                        when (state) {
                            "on" -> cur.copy(
                                rt = r.copy(
                                    wideOn = true, widePending = false,
                                    statusText = "WIDEST VIEW ON ($detail) — the camera's " +
                                        "full sensor area, the same view a snapshot takes. " +
                                        "The small card and FULLSCREEN both show this " +
                                        "whole area."
                                )
                            )
                            "off" -> cur.copy(
                                rt = r.copy(
                                    wideOn = false, widePending = false,
                                    // v1.22.19: "Normal view" was the misleading
                                    // word — the field report read a cropped
                                    // card as a view-size bug because "normal"
                                    // sounded healthy. The caminfo that follows
                                    // milliseconds later refines this line with
                                    // the kid's ;fov= verdict (see onCameraInfo).
                                    statusText = "Wide view OFF ($detail) — tap " +
                                        "WIDE VIEW any time for the full sensor area."
                                )
                            )
                            else -> cur.copy(
                                rt = r.copy(
                                    widePending = false,
                                    statusText = "Wide view not possible on that phone ($detail)."
                                )
                            )
                        }
                    }
                }

                // v1.22.15: the kid's camera-mode report — shown under the
                // video so a "still cropped?" report is answerable from
                // the screen alone (capture mode, native readout, wide).
                // v1.22.17: its arrival also RETRACTS the old-kid warning —
                // caminfo exists exactly when the kid runs v1.22.15+.
                // v1.22.18 THE FRONT-WIDE FIX: caminfo is now the SOURCE OF
                // TRUTH for the wide state. v1.22.17 auto-wide silently put
                // the KID into wide at session start (front camera: 4:3
                // 8 MP readout, fps gate passed), but the OWNER's wideOn
                // stayed false — the button honestly said "WIDE VIEW: OFF",
                // the user tapped it, and the kid TOGGLED WIDE OFF (the
                // field report: "front e wide hoy na"). The back camera
                // never auto-wides (its 3000x3000 readout is 1:1 — the
                // aspect gate fails), so its first tap really turned wide
                // ON ("pisone wide hoy") — the exact asymmetry reported.
                // Parsing wide=on/off here syncs EVERY path: session-start
                // auto-wide, the flip (each lens re-picks its mode) and the
                // manual toggle's own caminfo refresh.
                override fun onCameraInfo(info: String) {
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active) return@updateState cur
                        val cleanStatus = if (
                            r.statusText.startsWith("The other phone's app is OLD")
                        ) "" else r.statusText
                        val wideNow = info
                            .split(";")
                            .firstOrNull { it.startsWith("wide=") }
                            ?.removePrefix("wide=")
                        val synced = when (wideNow) {
                            "on" -> r.copy(wideOn = true, widePending = false)
                            "off" -> r.copy(wideOn = false, widePending = false)
                            else -> r
                        }
                        // v1.22.19 CROP VERDICT: the kid appends ";fov=full|crop"
                        // to every caminfo (absent on pre-v1.22.19 kids -> null,
                        // badge hidden). false = the current mode is a suspected
                        // center crop — the field report compared FULLSCREEN
                        // (wide on, whole room) with the small card (wide off,
                        // edges cut) and read the difference as a view-SIZE bug;
                        // the badge + refined status line make the truth visible
                        // on the screen alone.
                        val fovTok = info
                            .split(";")
                            .firstOrNull { it.startsWith("fov=") }
                            ?.removePrefix("fov=")
                        val fovFull = when (fovTok) {
                            "full" -> true
                            "crop" -> false
                            else -> null
                        }
                        // Upgrade ONLY our own "Wide view OFF" line once the
                        // verdict proves the edges are really cut — flip /
                        // timeout / old-kid messages are never touched.
                        val status = if (
                            fovFull == false && synced.statusText.startsWith("Wide view OFF")
                        ) {
                            "⚠ CROPPED view — the picture's edges are cut off. " +
                                "Tap WIDE VIEW for the FULL area."
                        } else cleanStatus
                        cur.copy(
                            rt = synced.copy(
                                cameraInfo = info,
                                fovFull = fovFull,
                                statusText = status,
                            )
                        )
                    }
                }

                // v1.22.18 HONEST FRAME METER: the camera's REAL output for
                // the current mode — displayed next to the requested mode so
                // a silently cropping/scaling camera driver is visible from
                // the owner's screen alone.
                override fun onCameraActual(info: String) {
                    updateState { cur ->
                        val r = cur.rt
                        if (!r.active) return@updateState cur
                        cur.copy(rt = r.copy(cameraActual = info))
                    }
                }
                },
            )
            // v1.13.0 COLD-WAKE LOOP: keep pushing fresh wake signals for the
            // SAME session until the phone answers — the automated version
            // of the "stop, tap again, now it works" workaround.
            rtWakeRetryLoop(sid, type) { phoneAnswered.get() }
        }
    }

    /**
     * v1.20.0 FLIP CAMERA: ask the kid (over the live data channel) to swap
     * the voice+camera session's lens front<->back. The kid replies
     * camswapped:/camswap_failed:; v1.20.1 adds a two-stage honest timeout:
     * no ACK within 6 s = old kid version / dead control channel; ACK but
     * no final result by 15 s = a slow camera re-open on that phone (some
     * HALs legally take 6 s+ to close one lens and open the other).
     */
    fun rtFlipCamera() {
        val r = readState().rt
        if (!r.active || r.phase != "live" || r.flipPending) return
        if (r.kind != RealtimeService.KIND_CAM_AUDIO) return
        val client = rtClient ?: return
        if (!client.flipCamera()) {
            updateState { it.copy(
                rt = r.copy(
                    statusText = "Camera switch not sent — the live link's control channel is not open."
                )
            ) }
            return
        }
        updateState { it.copy(
            rt = r.copy(
                flipPending = true,
                flipAck = false,
                statusText = "Asking the other phone to switch camera…"
            )
        ) }
        scope.launch {
            // v1.20.1: poll instead of a single fixed sleep — the flip can
            // legally finish at ANY moment via the kid's reply, and the two
            // deadlines (6 s no-ack, 15 s no-result) need different honest
            // messages. On any final result (flipPending=false) we stop.
            var waited = 0L
            while (waited < 15_000L) {
                kotlinx.coroutines.delay(1_000L)
                waited += 1_000L
                val cur = readState().rt
                if (!cur.flipPending) return@launch
                if (waited >= 6_000L && !cur.flipAck) {
                    updateState { it.copy(
                        rt = cur.copy(
                            flipPending = false,
                            statusText = "No answer to the camera-switch request — the other " +
                                "phone may be on an older version (needs v1.20.0+)."
                        )
                    ) }
                    return@launch
                }
            }
            val cur = readState().rt
            if (cur.flipPending) {
                updateState { it.copy(
                    rt = cur.copy(
                        flipPending = false,
                        statusText = "The camera switch is taking unusually long on the other " +
                            "phone (slow camera re-open). If the view does not change in a " +
                            "moment, tap FLIP again."
                    )
                ) }
            }
        }
    }

    /**
     * v1.22.15 WIDE VIEW: ask the kid (over the live data channel) to
     * toggle its camera capture between the normal mode and the sensor's
     * FULL readout — the mode the still-photo pipeline uses. This is the
     * owner-side control for HALs that center-crop every listed "video"
     * mode (four field reports on the kid phone: 1280x960, 1920x1080 and
     * 1600x1200 were ALL crops while the snapshot showed the whole area).
     * The kid replies camwide:on/off/camwide_failed:; an 8 s honest
     * timeout covers a pre-v1.22.15 kid that ignores the message.
     */
    fun rtToggleWideView() {
        val r = readState().rt
        if (!r.active || r.phase != "live" || r.widePending) return
        if (r.kind != RealtimeService.KIND_CAM_AUDIO &&
            r.kind != RealtimeService.KIND_CAMERA &&
            r.kind != RealtimeService.KIND_BACK_CAMERA
        ) return
        val client = rtClient ?: return
        if (!client.toggleWideView()) {
            updateState { it.copy(
                rt = r.copy(
                    statusText = "Wide view not sent — the live link's control channel is not open."
                )
            ) }
            return
        }
        updateState { it.copy(
            rt = r.copy(
                widePending = true,
                statusText = "Asking the other phone to switch its camera view…"
            )
        ) }
        scope.launch {
            var waited = 0L
            while (waited < 8_000L) {
                kotlinx.coroutines.delay(1_000L)
                waited += 1_000L
                if (!readState().rt.widePending) return@launch
            }
            val cur = readState().rt
            if (cur.widePending) {
                updateState { it.copy(
                    rt = cur.copy(
                        widePending = false,
                        statusText = "No answer to the wide-view request — the other " +
                            "phone's app is OLDER than v1.22.15 and ignores WIDE VIEW. " +
                            "Install the latest APK on THAT (kid) phone, then try again."
                    )
                ) }
            }
        }
    }

    /**
     * v1.13.0 COLD-WAKE LOOP — shared by rtCheck and rtStart. Re-sends the
     * wake signal for [sessionId] every [FileTransfer.WAKE_RETRY_INTERVAL_MS]
     * until [answered]() turns true or the push budget is spent. Each send
     * is a fresh high-priority FCM push (dual backend): on a frozen kid
     * phone the first push can take 2-6 MINUTES, but any push that
     * penetrates wakes the process — and the next fresh one then lands in
     * ~2 s and starts this session (fresh signals are never stale-skipped;
     * duplicate wakes for a running session are ignored by the kid).
     */
    private suspend fun rtWakeRetryLoop(
        sessionId: String,
        type: SignalType,
        answered: () -> Boolean,
    ) {
        // v1.23.73 (audit SND-01): BIND the target at loop start. The old
        // push re-read readState().targetDeviceId on EVERY retry — the owner
        // switching the device picker while the card sat on "connecting"
        // redirected the NEXT retry push (same session, same sessionId) to
        // the WRONG phone, waking its camera/mic into a session it was never
        // meant to join. LIVE fixed this shape (the liveDeviceId binding in
        // startLiveStream); realtime now matches.
        val target = readState().targetDeviceId
        var pushes = 1
        while (pushes < FileTransfer.WAKE_RETRY_MAX_PUSHES) {
            kotlinx.coroutines.delay(FileTransfer.WAKE_RETRY_INTERVAL_MS)
            if (answered()) return
            // v1.22.25 (audit 2.2): the owner stopped the session while the
            // kid had not answered — keep pushing would wake the kid into a
            // session that no longer exists. ScreenControlViewModel's loop
            // has had exactly this guard since birth; this one now matches.
            if (!readState().rt.active && !readState().rt.checking) return
            pushes++
            val sent = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Realtime session (wake retry)",
                    message = sessionId,
                    type = type,
                    targetDeviceId = target,
                )
            }
            if (sent?.isSuccess != true) continue
            // Honest progress — the owner sees it is still trying, not stuck.
            val r = readState().rt
            if (r.active || r.checking) {
                updateState { it.copy(
                    rt = if (r.active) r.copy(
                        statusText = "Still waking the other phone — push $pushes/" +
                            "${FileTransfer.WAKE_RETRY_MAX_PUSHES} sent (a deeply sleeping " +
                            "phone can take a couple of minutes; this keeps trying)…"
                    ) else r.copy(
                        checkText = "Still waking the other phone — push $pushes/" +
                            "${FileTransfer.WAKE_RETRY_MAX_PUSHES} sent…"
                    )
                ) }
            }
        }
    }

    /** Total no-answer budget: last push + the standard response window. */
    private fun rtWakeBudgetMs(): Long =
        (FileTransfer.WAKE_RETRY_MAX_PUSHES - 1) * FileTransfer.WAKE_RETRY_INTERVAL_MS +
            Realtime.RT_CHECK_TIMEOUT_MS

    /** v1.22.21 PATH VERDICT: pull the "via=" member out of either side's
     *  5 s report detail ("up=310|bw=350|…|via=relay"). Both halves of the
     *  session read the SAME selected candidate pair (this phone via its
     *  inbound stats, the kid via its netinfo text), so the two agree; a
     *  report without the member (old app / stats gap) returns null and
     *  the last known verdict stands — never guessed at. */
    private fun viaFromDetail(detail: String): Boolean? = when {
        detail.contains("via=relay") -> true
        detail.contains("via=direct") -> false
        else -> null
    }

    /** STOP button — tells the kid phone to end the session too. */
    fun rtStop() {
        rtClient?.stop(byOwner = true)
        rtClient = null
        // v1.23.77 (deep-audit B-11a): drop the last frame too — every
        // other end path does (the phase "stopped"/"failed" branches, the
        // setup-failure and cancelled-setup paths in rtStart), but the
        // owner's own STOP left the last ~38 KB JPEG alive in the rtFrame
        // flow, and the preview kept painting a dead session's final
        // frame until the next one started.
        clearFrame()
        updateState { it.copy(rt = RtUiState(checkOk = readState().rt.checkOk, checkText = readState().rt.checkText)) }
    }

    /** Create the signaling doc + wake the kid. False = cannot even start. */
    private suspend fun rtSetupOk(sessionId: String, kind: String, type: SignalType): Boolean =
        // v1.23.33 (audit M-27): the shared RealtimeSignaling.setupWake —
        // this used to be a private drift-prone twin of the Control VM's
        // (their divergence birthed M-20's wake-retry bugs).
        RealtimeSignaling.setupWake(
            sessionId = sessionId,
            kind = kind,
            targetDeviceId = readState().targetDeviceId,
            wakeTitle = "Realtime session",
            wakeType = type,
        ) { title, message, t, target ->
            app.firestoreRepository.sendSignal(
                title = title,
                message = message,
                type = t,
                targetDeviceId = target,
            )
        }
}
