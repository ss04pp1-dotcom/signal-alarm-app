package com.signal.receiver.realtime

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.camera.DimWakeActivity
import com.signal.receiver.screenshot.ScreenshotService
import com.signal.receiver.SignalApp
import com.signal.receiver.ui.control.UnlockGestureStore
import com.signal.receiver.unlock.UnlockRecorder
import com.signal.receiver.util.Realtime
import com.signal.receiver.util.CrashGuard
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import com.signal.receiver.util.safeStartActivity

/**
 * v1.7.0 REALTIME — kid-side foreground service for WebRTC P2P sessions.
 *
 * Woken by an rt_* signal (via SignalHandler — no overlay permission needed,
 * because nothing is launched on screen; the FGS-start exemption of the
 * high-priority FCM message covers us). Then:
 *
 *   1. builds the engine (mic / camera / screen-frames per kind),
 *   2. publishes the SDP offer + trickled ICE candidates to the session doc,
 *   3. applies the owner's answer + candidates as they arrive,
 *   4. streams DIRECTLY to the owner's phone until one of:
 *      the owner taps STOP (status -> "stop"), the 10-minute safety cap,
 *      the connection fails, or the owner never answers (40 s watchdog).
 *
 * The kid holder only sees the same quiet app-label cover notification
 * ("Google Play service" since v1.23.8) the other capture services show.
 */
class RealtimeService : LifecycleService() {

    companion object {
        /** v1.23.33 (audit M-38): drain window for in-flight a11y events
         *  after a control session's last injected tap. */
        private const val CONTROL_FLAG_GRACE_MS = 1_500L

        private const val TAG = "RealtimeService"
        private const val NOTIF_ID = 2007
        private const val CHANNEL_ID = "realtime_stream"

        const val EXTRA_SESSION = "sessionId"
        const val EXTRA_KIND = "kind"
        const val KIND_CHECK = "check"
        const val KIND_AUDIO = "audio"
        const val KIND_CAMERA = "camera"
        const val KIND_SCREEN = "screen"

        /** v1.7.4 video-call mode: front camera + microphone together. */
        const val KIND_CAM_AUDIO = "cam_audio"

        /** v1.8.0 screen-cast mode: the phone's SCREEN (accessibility frames)
         *  + the room's VOICE (mic track) together, like watching over the
         *  holder's shoulder. */
        const val KIND_SCREEN_AUDIO = "screen_audio"

        /** v1.9.0: the BACK camera as a realtime video track — the real
         *  world view (what the phone is pointing at), as opposed to the
         *  front-camera "who is holding it" view. */
        const val KIND_BACK_CAMERA = "back_camera"

        /** v1.22.0 SCREEN CONTROL: the owner watches the kid's screen live
         *  AND drives it — taps, swipes, pattern/PIN strokes and navigation
         *  keys injected through the accessibility service. v1.23.64 (the
         *  owner's clarified rule): the display now runs at its OWN NORMAL
         *  brightness for the whole session by default — the holder sees an
         *  ordinary, fully usable phone and NOTHING changes for them unless
         *  the OWNER presses the DIM button ([controlDisplayDim] → near-zero
         *  stealth, "off to the eye, fully working underneath"). Frames
         *  ride the same data-channel pump as rt_screen; control messages
         *  ride the same channel in the owner->kid direction. */
        const val KIND_CONTROL = "control"

        /**
         * v1.22.0: the CONTROL session's display-hold flag — a WATCH_CONTROL
         * DimWakeActivity holds the display LIT for the whole session while
         * this is true (1 px, untouchable, unfocusable: its only jobs are
         * turnScreenOn + never letting the panel time out mid-drive). The
         * BRIGHTNESS it holds is v1.23.64's [controlDisplayDim] (normal by
         * default, near-black only while the owner's DIM is on). Shared
         * companion state exactly like ScreenshotService.dimWakeActive; the
         * session's finally (and only the session that still owns the
         * service) clears it.
         */
        val controlDimAwake = MutableStateFlow(false)

        /**
         * v1.23.64: the CONTROL session's brightness CHOICE — false (the
         *  default, for the whole session): the display runs at its own
         *  normal brightness, exactly as if the holder were using it ("na
         *  hole kono poriborton kid er pabe na"). true: the owner pressed
         *  DIM — the near-black stealth treatment (the pre-v1.23.64
         *  default) takes over until the owner presses LIGHT or the session
         *  ends. The DimWakeActivity collects this live, so mid-session
         *  flips apply instantly; the "bright" key (AUTO-UNLOCK's closing
         *  step) sets it false, the "dim" key sets it true.
         */
        val controlDisplayDim = MutableStateFlow(false)

        /** v1.22.0: how long a control session waits for the two wake
         *  layers to light the display before failing honestly. */
        private const val CONTROL_DISPLAY_WAKE_WAIT_MS = 6_000L

        fun start(context: Context, sessionId: String, kind: String, createdAtMs: Long = 0L) =
            start(context, sessionId, kind, createdAtMs, micOk = false)

        /**
         * v1.22.16: [micOk] is true ONLY when this start comes from the
         * overlay TRAMPOLINE (a resumed activity) — the one start path from
         * which a MICROPHONE-typed foreground service is legal on Android
         * 14's "while-in-use" enforcement. The direct background path
         * (FCM window, duplicate cold-wake pushes) passes false and the
         * CONTROL session then runs screen-only, exactly as it did before
         * v1.22.16 (see [typedFgs] and RealtimeEngine's micEnabled).
         */
        fun start(
            context: Context,
            sessionId: String,
            kind: String,
            createdAtMs: Long,
            micOk: Boolean,
        ) {
            val intent = Intent(context, RealtimeService::class.java)
                .putExtra(EXTRA_SESSION, sessionId)
                .putExtra(EXTRA_KIND, kind)
                // v1.18.0 (audit R2): the wake signal's creation time rides
                // along so a LATE stale STOP (created before this session's
                // signal, delivered minutes later by a frozen phone) can be
                // ignored — exactly the guard LiveStreamService and
                // FileService already have.
                .putExtra("createdAt", createdAtMs)
                .putExtra("micOk", micOk)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Live handle so a `stop` signal can end a running realtime session.
         *  v1.18.0 (audit R2): carries the STOP signal's own creation time —
         *  a stale stop must not kill a newer session. */
        @Volatile var instance: RealtimeService? = null
            private set

        fun stopIfRunning(stopCreatedAtMs: Long = 0L) {
            instance?.stopFromRemote(stopCreatedAtMs)
        }

        /** v1.21.3: kinds that open the microphone (WebRTC audio track).
         *  v1.22.16: KIND_CONTROL joins — its mic is best-effort, but when
         *  it IS open a concurrent live-audio broadcast must stop it (two
         *  AudioRecords on one mic deliver silence to both). */
        fun kindUsesMic(kind: String) =
            kind == KIND_AUDIO || kind == KIND_CAM_AUDIO || kind == KIND_SCREEN_AUDIO ||
                kind == KIND_CONTROL

        /** v1.21.3: kinds that open a camera (Camera2 capturer). */
        fun kindUsesCamera(kind: String) =
            kind == KIND_CAMERA || kind == KIND_CAM_AUDIO || kind == KIND_BACK_CAMERA

        /** v1.21.3: kinds that use the accessibility takeScreenshot pump. */
        fun kindUsesScreen(kind: String) =
            kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO || kind == KIND_CONTROL

        /**
         * v1.21.3 CONCURRENT-CAPTURE FIX. LiveStreamService calls this when a
         * LIVE broadcast is about to start: if the RUNNING realtime session
         * uses the SAME capture surface (mic / camera / screen), it is
         * stopped first — most camera HALs refuse a second client, and two
         * AudioRecords on one mic deliver silence to both. The owner clearly
         * wants the NEW stream; without this the new one failed honestly but
         * confusingly ("camera did not start") while the old one kept
         * running unseen. Stopping the old session is the same thing the
         * owner's STOP button would have done.
         */
        fun stopIfRunningKindUses(use: String): Boolean {
            val svc = instance ?: return false
            val k = svc.runningKind ?: return false
            val matches = when (use) {
                // v1.22.16: instance-aware — a CONTROL session only conflicts
                // with a new mic stream when its own audio track is actually
                // live (micOpenNow). A SILENT control session (background
                // start, no overlay) shares the mic with nobody and must
                // survive a live-audio broadcast, exactly as it did before
                // control joined kindUsesMic.
                "mic" -> svc.micOpenNow()
                "camera" -> kindUsesCamera(k)
                else -> kindUsesScreen(k)
            }
            // v1.23.72 (mic handover): reports whether a session was actually
            // displaced — the caller needs that to decide the settle (this
            // service's WebRTC engine releases its mic/camera
            // asynchronously after the cancel).
            if (matches) {
                svc.stopFromRemote(0L)
                return true
            }
            return false
        }

        /**
         * v1.24.02 (the "Live audio microphone block" round): the owner's
         *  ask — "realtime camera on, muted, live audio on — live audio
         *  should still run". When the running session carries VIDEO (or
         *  screen frames) AND a live microphone, LiveStreamService no longer
         *  has to stop it to free the mic: this hands over ONLY the mic (the
         *  engine removes the audio sender, disposes track + source — see
         *  RealtimeEngine.releaseMicKeepSession) and the session keeps its
         *  video. Mic-only kinds (pure audio / control) return false so the
         *  caller falls back to the old stop — a mic-less audio session has
         *  nothing left to keep.
         *
         * @return true when the mic was handed over (caller owes the 1.5 s
         *  release settle); false when nothing to hand over.
         */
        fun releaseMicForLiveAudio(): Boolean {
            val svc = instance ?: return false
            // v1.25.03 (round-7): a newer live-audio lane claiming the mic
            // cancels any pending mic-RETURN - the session must stay muted
            // (a rebuild now would fight the new stream for the input).
            svc.micReturnRequested = false
            val k = svc.runningKind ?: return false
            if (!kindUsesMic(k) || !svc.micOpenNow()) return false
            // Only sessions with a picture worth keeping take the handover;
            // mic-only kinds are stopped by the caller's old path instead.
            if (!kindUsesCamera(k) && !kindUsesScreen(k)) return false
            val released = svc.engine?.releaseMicKeepSession() ?: false
            if (released) svc.micReleasedForLiveAudio = true
            return released
        }

        /**
         * v1.25.03 (round-7, THE MIC RETURN): LiveStreamService calls this
         * from its audio stream's end-of-stream finally - the broadcast that
         * borrowed this session's microphone is over, and the session should
         * get its mic back. No-op unless a handover actually happened
         * ([micReleasedForLiveAudio]); the session's own watcher (in
         * runSession) then rebuilds its engine with the microphone
         * re-attached (a fresh offer on the SAME session doc - the
         * relay-retry shape the owner's client has re-answered automatically
         * since v1.14.0), trading a ~5-15 s video gap for picture AND sound
         * instead of the v1.24.02 behavior where the session stayed muted
         * until the owner restarted it by hand ("chobi ase kintu shobdo nai").
         */
        fun returnMicAfterLiveAudio() {
            val svc = instance ?: return
            if (!svc.micReleasedForLiveAudio) return
            svc.micReturnRequested = true
        }
    }

    // v1.23.57 (full audit R-6/R-7): read/cancelled from the SignalHandler
    // dispatch threads and LiveStreamService's start path via the companion
    // (stopFromRemote / stopIfRunningKindUses) while written on the session
    // coroutine — volatile like the other cross-thread handles above.
    @Volatile private var sessionJob: Job? = null
    // v1.23.57 (full audit R-7): the power fields are release-then-reassign
    // from the main thread (session start), the D2 renewer on Dispatchers.IO
    // and the a11y thread (brightenControlDisplay) — a stale read can leave
    // a HELD lock unreachable by any field (display glows dim up to 5 min).
    @Volatile private var wakeLock: PowerManager.WakeLock? = null

    /** v1.23.20: session Wi-Fi lock (see acquireWakeLock). */
    @Volatile private var wifiLock: WifiManager.WifiLock? = null
    // v1.23.33 (audit L-01): generation-guarded Handler timeout for the
    // wifi lock (WifiLock has no acquire(ms) overload — see acquireWakeLock).
    // v1.23.69 (stability round): ATOMIC now. This counter is bumped from
    // the main thread (session start / onDestroy) AND the IO renewer AND
    // the session finally — as a plain Int, a lost update let a STALE
    // timeout callback pass the equality check and release the LIVE
    // session's Wi-Fi lock (radio drops into power-save: the exact
    // choppy-screen-off-stream the lock exists to prevent), or a racing
    // renew repost past releaseWakeLock leaving the lock held ≤5 min.
    private val wifiLockGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val wifiTimeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // v1.23.69 (stability round): written from the WebRTC native thread
    // (relay-retry path in buildEngine) and IO (runSession), read on Main
    // (onDestroy's belt-and-braces stop) — volatile like every sibling
    // field above, so the safety net can no longer read a stale null.
    @Volatile private var engine: RealtimeEngine? = null
    @Volatile private var engineScope: CoroutineScope? = null

    /**
     * v1.22.0: the CONTROL session's display wake lock (SCREEN_BRIGHT or
     * SCREEN_DIM + ACQUIRE_CAUSES_WAKEUP, session-length). Held while a
     * control session runs so the display never times out mid-control;
     * released by the owning session's finally (and onDestroy as a safety
     * net).
     */
    @Volatile private var controlDimWakeLock: PowerManager.WakeLock? = null

    /**
     * v1.23.77 (deep-audit B-7): the control display lock's monitor.
     * [takeControlDisplayLock]'s release-null-create-acquire sequence and
     * every controlDimWakeLock release (the control session's teardown,
     * onDestroy) used to run unsynchronized across three threads — the
     * session IO coroutine, the D2 power renewer and the a11y main thread
     * (brightenControlDisplay). The leak interleave: the taker releases
     * the old lock and is preempted before assigning the freshly-acquired
     * one while a releaser passes through and nulls the field — the taker
     * then assigns its NEW, HELD SCREEN_BRIGHT wake lock into the field
     * of an already-ended session, and nobody ever releases it (the
     * display glows on for up to RT_LOCK_WINDOW_MS = 5 min). The whole
     * release→create→acquire→assign sequence and every release now hold
     * this one monitor, so a release can never land mid-take.
     */
    private val controlLockGuard = Any()

    /**
     * v1.23.53 (RT-B) / v1.23.64: which display level the control session's
     * lock is currently holding — TRUE is the session default since
     * v1.23.64 (the owner's rule: the kid sees an ordinary phone), FALSE is
     * the owner-pressed DIM stealth level. The D2 power renewer re-takes
     * whichever level is current every RT_LOCK_RENEW_MS, so neither mode
     * dies at the old 10.5-minute boundary.
     */
    @Volatile private var controlDisplayBright = true

    /** v1.13.0: the session id this service instance is CURRENTLY running.
     *  The owner's cold-wake retry pushes the SAME session id several
     *  times; a duplicate wake must restart NOTHING (a restart would tear
     *  down a mid-handshake engine and orphan the owner's already-sent
     *  answer). Cleared when the session + warm-hold fully retire. */
    @Volatile private var currentSessionId: String? = null

    /** v1.18.0 (audit R2): when the RUNNING session's own wake signal was
     *  created. A STOP signal created BEFORE this moment is a stale stop
     *  from an older interaction — delivered late by a frozen phone — and
     *  must NOT terminate this newer session (same guard as
     *  LiveStreamService.streamStartedAtMs). */
    @Volatile private var sessionStartedAtMs = 0L

    /** v1.21.3: the kind of the session this service is CURRENTLY running
     *  (null while only the warm-hold is alive). Read by the companion's
     *  [stopIfRunningKindUses] so LiveStreamService can stop a realtime
     *  session that would fight it for the same capture surface. */
    @Volatile private var runningKind: String? = null

    /** v1.22.16: the CURRENT session's mic eligibility (see RealtimeEngine's
     *  micEnabled). Captured once per session in onStartCommand from the
     * "micOk" intent extra — set by the trampoline start path only — and
     * re-read by EVERY buildEngine call so the relay-retry engine rebuild
     * keeps the audio track the first engine had. */
    @Volatile private var sessionMicEnabled = false

    /** v1.24.02: set when the live-audio lane took this session's microphone
     *  WITHOUT stopping the session (a camera+mic session keeps its video —
     *  see RealtimeEngine.releaseMicKeepSession). [micOpenNow] then reports
     *  false so a later displacement check does not stop a session that no
     *  longer holds the mic. Reset on every new session start. */
    @Volatile private var micReleasedForLiveAudio = false

    /** v1.25.03 (round-7): the live-audio lane has ENDED and the session
     *  should take its microphone back - the session-scope watcher (in
     *  runSession) polls this flag and rebuilds the engine with the mic
     *  re-attached. Cleared by a NEWER live-audio handover
     *  (releaseMicForLiveAudio) and by every new session start, so a stale
     *  request from a dead session never rebuilds a live one. */
    @Volatile private var micReturnRequested = false

    /** v1.11.0: post-session warm-hold (see [scheduleWarmHold]). */
    private var graceJob: Job? = null

    /**
     * v1.11.0: bumped on EVERY session start. An OLD session's finally block
     * runs asynchronously after its job is cancelled — possibly AFTER a newer
     * session's onStartCommand already re-armed everything. Comparing
     * generations lets the old finally know a newer session took over, so it
     * must NOT release the new session's wake lock, cancel the new engine
     * scope, or stopSelf() the service out from under it. (The exact bug
     * class v1.10.9 fixed in LiveStreamService — RealtimeService never got
     * it, which is why a realtime restart while the service was alive could
     * kill the NEW session.)
     */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    /** v1.22.16: is the CURRENTLY-RUNNING session actually holding the
     *  microphone? True for the mic kinds unconditionally; for a CONTROL
     *  session only when its trampoline-legal audio track is live
     *  ([sessionMicEnabled]) — a silent background-started one shares the
     *  mic with nobody. Read by the companion's stopIfRunningKindUses and
     *  the new-session concurrent-capture check below. */
    fun micOpenNow(): Boolean {
        if (micReleasedForLiveAudio) return false
        val k = runningKind ?: return false
        return kindUsesMic(k) && (k != KIND_CONTROL || sessionMicEnabled)
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val sessionId = intent?.getStringExtra(EXTRA_SESSION)
        val kind = intent?.getStringExtra(EXTRA_KIND)
        if (sessionId.isNullOrBlank() || kind == null) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(null))
            stopSelf()
            return START_NOT_STICKY
        }

        // Runtime re-checks (SignalHandler already gated, but the service is
        // the last line of defence — report failures into the session doc so
        // the owner's UI can show the REAL reason).
        val problem = when {
            (kind == KIND_AUDIO || kind == KIND_CAM_AUDIO || kind == KIND_SCREEN_AUDIO) &&
                !hasPermission(android.Manifest.permission.RECORD_AUDIO) ->
                "microphone_permission_missing"
            (kind == KIND_CAMERA || kind == KIND_CAM_AUDIO || kind == KIND_BACK_CAMERA) &&
                !hasPermission(android.Manifest.permission.CAMERA) ->
                "camera_permission_missing"
            (kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO || kind == KIND_CONTROL) &&
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R ->
                "screenshot_requires_android_11"
            (kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO || kind == KIND_CONTROL) &&
                !ScreenshotService.isRunning ->
                "screenshot_service_disabled"
            else -> null
        }
        if (problem != null) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind, false))
            SignalApp.get(this).appScope.launch {
                RealtimeSignaling.setStatusResilient(sessionId, "failed")
            }
            stopSelf()
            return START_NOT_STICKY
        }

        // v1.22.16: mic eligibility for THIS session — the trampoline start
        // path (a resumed activity) is the only one that may open the mic on
        // Android 14. Stored per-session below (after the duplicate-wake
        // guard) so a background duplicate push can never downgrade a running
        // trampoline-started control session.
        val micLive = intent.getBooleanExtra("micOk", false) &&
            hasPermission(android.Manifest.permission.RECORD_AUDIO)

        // v1.13.0 COLD-WAKE (hoisted above the FGS gate): the owner re-sends
        // the wake signal for the SAME session every 25 s while it is still
        // "connecting". A duplicate wake for the session we are ALREADY
        // running must be a no-op — the old code cancelled and rebuilt the
        // engine, which orphaned the owner's answer to the previous offer.
        // v1.17.3 (audit F5): the guard also covers the post-session
        // 4-minute warm-hold (`sessionJob != null` holds for the service's
        // whole lifetime after the first session, while `currentSessionId`
        // is only cleared when the warm-hold retires — so a late duplicate
        // push arriving while the session is already TERMINAL no longer
        // restarts it; the old `sessionJob?.isActive == true` check let that
        // restart through: it published a fresh offer nobody was waiting for
        // and burned a full engine build plus the 40 s answer watchdog).
        // v1.22.16: hoisting the check ABOVE the FGS gate also fixes a
        // mic downgrade — the duplicate push arrives via the BACKGROUND
        // (micOk=false), and re-calling startForeground with dataSync on a
        // running MICROPHONE-typed control session would demote its type and
        // silence the live mic. A duplicate now re-enters with the RUNNING
        // session's own mic state (sessionMicEnabled), a no-op re-assert.
        val duplicateWake = sessionId == currentSessionId && sessionJob != null

        // v1.7.2 FIX: a camera/microphone-typed foreground service can be
        // rejected by Android 14's "while-in-use" enforcement (the stream
        // would silently send black frames / silence under the dataSync
        // fallback). Fail the session instead so the owner sees the truth.
        // v1.22.16: CONTROL only asks for the microphone type when micLive —
        // a background-started control session keeps dataSync (and ships no
        // audio track) instead of being failed by while-in-use.
        val entered = ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            typedFgs(kind, if (duplicateWake) sessionMicEnabled else micLive)
        )
        if (!entered) {
            SignalApp.get(this).appScope.launch {
                RealtimeSignaling.setStatusResilient(sessionId, "failed")
            }
            stopSelf()
            return START_NOT_STICKY
        }
        instance = this

        if (duplicateWake) {
            // Round 2 fix (rtservice#7): the session id locates the live
            // rt_sessions signaling doc (offer/answer/candidates) — it does
            // not belong in logcat; the id-free wording is all this line
            // ever needed.
            Log.i(
                TAG,
                "duplicate wake for a session already running or in warm-hold — ignoring"
            )
            return START_NOT_STICKY
        }
        // v1.23.33 (audit L-02): the wake lock used to be taken ABOVE the
        // duplicateWake early-return — a duplicate wake for a session in
        // warm-hold (locks already released) grabbed a fresh
        // RT_LOCK_WINDOW_MS lock that no session ever used or released:
        // ~11 minutes of battery burn per stray duplicate push. Only a
        // session that actually starts takes the lock now (a running
        // session already holds it).
        // v1.23.47 (full-project audit F-19): the generation bump runs
        // BEFORE the lock acquire, not in front of the session launch
        // below. The old order left a window in which the REPLACED
        // session's finally still saw a matching generation (the bump had
        // not happened yet) and released the NEW session's fresh
        // wake/Wi-Fi locks right after this line took them — a screen-off
        // stream then ran lock-less and froze with the status still
        // "live". With the bump first, the old finally's guarded release
        // can never see its own generation again, no matter when its
        // coroutine unwinds relative to this start.
        val myGen = generation.incrementAndGet()
        acquireWakeLock()
        // Round 2 fix (rtservice#5): the takeover pair (id + kind) is
        // written under the control lock's monitor so the control teardown's
        // guarded ownership check below can never pair a successor's id with
        // THIS session's own stale control kind across the two volatile
        // writes — the mixed read made the check say "a newer CONTROL
        // session owns the lock", the release was skipped, and the retiring
        // session leaked its SCREEN wake lock, the controlDimAwake flag and
        // the DimWakeActivity for up to one lock window.
        synchronized(controlLockGuard) {
            currentSessionId = sessionId
            runningKind = kind
        }
        // v1.22.16: mic eligibility — captured here (AFTER the duplicate-wake
        // guard) so a duplicate background cold-wake push (micOk=false) for
        // an ALREADY-RUNNING trampoline-started control session cannot
        // downgrade it, and a genuinely NEW session always starts from THIS
        // start's intent (an old session's mic state never leaks into it).
        sessionMicEnabled = micLive
        micReleasedForLiveAudio = false
        // v1.25.03 (round-7): a mic-return request can only ever belong to
        // the session that handed the mic over - a NEW session must never
        // inherit (and act on) a dead predecessor's flag.
        micReturnRequested = false
        // v1.21.3 CONCURRENT-CAPTURE FIX: a realtime session that uses a
        // capture surface (mic / camera / screen pump) replaces a RUNNING
        // LIVE broadcast on the same surface. Most camera HALs refuse a
        // second client outright and an AudioRecord opened beside WebRTC's
        // audio module delivers silence to both — without this, starting a
        // realtime camera while a live video broadcast was running failed
        // the new session with a confusing "camera did not start" while the
        // old stream kept burning battery in the background. The LIVE
        // service does the mirror-image check when IT starts.
        //
        // v1.21.5 (audit N5): the guard now ALSO replaces a running ONE-SHOT
        // capture (CameraService snapshot / AudioService recording) on the
        // same surface. The v1.21.4 guard was one-directional — a realtime
        // camera session starting mid-snapshot put CameraX (the snapshot
        // ladder) and Camera2 (WebRTC's capturer) on the same lens, and both
        // failed; same for two readers on one mic. The displaced service
        // reports an honest "replaced" failure for its own signal.
        var stoppedOneShot = false
        var stoppedLive = false
        // v1.22.16: mic-conflict is micOpenNow-aware — a CONTROL session that
        // will NOT hold the mic (background start, no overlay) must not stop a
        // running live-audio broadcast or one-shot recording it does not
        // conflict with. Camera / screen checks stay kind-based as before.
        if (kindUsesMic(kind) && (kind != KIND_CONTROL || micLive)) {
            runCatching {
                if (com.signal.receiver.live.LiveStreamService.stopIfRunningKindUses("audio")) stoppedLive = true
            }
            runCatching {
                if (com.signal.receiver.audio.AudioService.stopIfRunning()) stoppedOneShot = true
            }
        }
        if (kindUsesCamera(kind)) {
            runCatching {
                if (com.signal.receiver.live.LiveStreamService.stopIfRunningKindUses("video")) stoppedLive = true
            }
            runCatching {
                if (com.signal.receiver.camera.CameraService.stopIfRunning()) stoppedOneShot = true
            }
        }
        if (kindUsesScreen(kind)) {
            runCatching {
                if (com.signal.receiver.live.LiveStreamService.stopIfRunningKindUses("screen")) stoppedLive = true
            }
        }
        // v1.18.0 (audit R2): record this session's wake-signal creation time
        // for the stale-stop guard (a duplicate wake for the SAME session
        // carries the same createdAt, so setting it here is idempotent).
        sessionStartedAtMs = intent.getLongExtra("createdAt", 0L).takeIf { it > 0 }
            // v1.23.33 (audit L-03): an absent extra used to inherit the
            // PREVIOUS session's timestamp (duplicates return above, so
            // every path reaching here is a NEW session) — a late stale-stop
            // from the old session then compared fresh against the inherited
            // time and could kill the new session. No createdAt -> no
            // stale-stop protection (0), never the wrong one.
            ?: 0L

        // One realtime session at a time — a new signal replaces the old one.
        // v1.23.6: the cancel now carries a REASON — the old session's
        // autopsy write names "replaced by a newer realtime command"
        // instead of an unexplained "stop" (the owner who double-tapped a
        // button used to see "The other phone ended the session." for the
        // FIRST attempt — pure confusion).
        sessionJob?.cancel("replaced by a newer realtime command")
        // v1.11.0: a pending warm-hold from a PREVIOUS session is replaced by
        // this new session too (its own finally will re-schedule the hold).
        graceJob?.cancel()
        graceJob = null
        sessionJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (stoppedOneShot || stoppedLive) {
                    // v1.21.5 (audit N5): let the displaced one-shot capture
                    // finish releasing its camera/mic (stop → onDestroy →
                    // cancel is asynchronous) before WebRTC's capturer opens
                    // the same device — mirrors the settle the one-shot
                    // services give US when they replace a running session.
                    // v1.23.72 (mic handover): a displaced LIVE broadcast
                    // releases its AudioRecord / camera the same asynchronous
                    // way — without this arm, a realtime start right after
                    // stopping a LIVE stream could hit a still-held mic.
                    delay(1_200L)
                }
                runSession(sessionId, kind)
            } catch (ce: CancellationException) {
                Log.i(TAG, "realtime session ended: ${ce.message}")
            } catch (t: Throwable) {
                Log.e(TAG, "realtime session crashed", t)
                SignalApp.get(this@RealtimeService).appScope.launch {
                    RealtimeSignaling.setStatusResilient(sessionId, "failed")
                }
            } finally {
                // v1.11.0: our session's OWN engine was already stopped inside
                // runSession's finally (via its local reference). Here we only
                // retire the shared fields — and ONLY if no newer session took
                // them over. The old unconditional stopSelf() was the restart
                // killer: a new session starting while the old one unwound got
                // its service stopped ~200-600 ms later, mid-engine-build.
                if (generation.get() == myGen) {
                    engine = null
                    engineScope?.cancel()
                    engineScope = null
                    // v1.23.77 (deep-audit B-1c, the LiveStreamService
                    // currentKind twin): runningKind used to survive until
                    // stopSelfClean/onDestroy — i.e. through the whole
                    // 4-minute warm-hold — so LiveStreamService's
                    // stopIfRunningKindUses kept reporting this dead
                    // session as a displaceable one (and fired a
                    // stopFromRemote at a successor). Clear it the moment
                    // THIS session's engine is retired; the generation
                    // guard keeps a REPLACED session's finally from
                    // clobbering the successor's kind. stopSelfClean /
                    // onDestroy keep their clears as the belt-and-braces
                    // they always were.
                    runningKind = null
                    releaseWakeLock()
                    scheduleWarmHold()
                } else {
                    Log.i(TAG, "newer realtime session took over — leaving shared state alone")
                }
            }
        }
        return START_NOT_STICKY
    }

    /**
     * The whole kid-side session, structured as concurrent supervised jobs:
     * the signaling observer, the screen frame pump, and the watchdogs all
     * run beside each other; the FIRST one that says "enough" cancels the
     * rest via the parent scope. OUR engine is stopped in this function's
     * own finally (local reference); the caller's finally then retires the
     * shared fields — but only when no newer session took them over.
     */
    private suspend fun runSession(sessionId: String, kind: String): Unit = coroutineScope {
        // v1.17.0: captured so the engine listener (created inside
        // buildEngine below) can kill THIS session from a capturer thread —
        // Job.cancel() is thread-safe; the scope's finally then stops the
        // engine, exactly like a remote STOP would.
        val sessionScope = this
        // v1.23.18: CrashGuard shield — an uncaught throw in a session
        // coroutine is recorded (SURVIVED) instead of killing the kid's
        // process mid-monitoring.
        val eScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashGuard.handler)
        // v1.23.77 (deep-audit B-9): a REPLACED session leaks its engine
        // scope. The takeover path works like this: the old sessionJob's
        // finally skips its engineScope?.cancel() (generation mismatch —
        // the new session already bumped it), so the field still points
        // at the OLD scope when THIS runSession assigns over it — and
        // nothing ever cancelled it (diag writes and listener hops kept
        // running for a session that was gone). Cancel whatever the field
        // holds before taking it over. On a NORMAL start the field is
        // null (the previous session's finally cleaned it) and this is a
        // no-op — the cancel only ever fires at the takeover point it
        // belongs to.
        engineScope?.cancel()
        engineScope = eScope
        val applied = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        /** v1.22.0 SCREEN CONTROL: this runSession's power manager + the
         *  "we had to light the display" flag. The flag decides whether the
         *  session's finally locks the display back off — never fire it
         *  when the kid was actively using the phone (screen already lit).
         *  Local to THIS session: a newer session that took the service
         *  over has its own value, and only the owner (currentSessionId ==
         *  sessionId) ever acts on it. */
        val pm = getSystemService<PowerManager>()
        var controlWokeIt = false

        /** v1.15.0: every OWNER candidate string we have ever seen on the
         *  session doc — counted by typ so the diag can say whether the
         *  owner side ever produced relay candidates. v1.22.5 (audit R3):
         *  bounded at [maxOwnerCandidatesSeen] — a long
         *  GATHER_CONTINUALLY session can no longer grow this set without
         *  limit (the early relay candidates a relay-only retry needs are
         *  gathered first, so freezing at the cap loses nothing that
         *  matters). */
        val maxOwnerCandidatesSeen = 512
        val ownerCandidatesSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        /** v1.15.0: rolling diagnosis written to the session doc. */
        fun diag(text: String) {
            eScope.launch { runCatching { RealtimeSignaling.setKidDiagResilient(sessionId, text) } }
        }

        // v1.14.0: dynamic TURN relay credentials — fetched BEFORE the engine
        // builds its PeerConnection so relay candidates are actually
        // gathered. relayCapable = the JSON really carries TURN urls (a
        // relay-only retry is only possible with a TURN server; STUN-only
        // must keep the old fail behavior).
        //
        // v1.15.1 OWNER-SHARED CREDENTIALS: when our OWN fetch fails (this
        // network blocking the workers.dev credential endpoint is one of
        // the two possible relay=0 causes — see the 2026-10-18 23:49
        // failure: kid relay=0 while the owner gathered relay=6), we poll
        // the session doc for the owner's copy. The credentials are not
        // IP-bound and live 12 h, so the owner's JSON works verbatim here;
        // this turns "kid relay=0" caused by a blocked endpoint into a
        // normal relay session. Zero added latency when the own fetch
        // succeeds.
        val ownTurnJson = runCatching {
            TurnCredentials.iceServersJson(applicationContext)
        }.getOrNull()
        val ownerIceJson = java.util.concurrent.atomic.AtomicReference<String?>(null)
        var turnJson = ownTurnJson
        if (turnJson == null) {
            var waited = 0L
            while (turnJson == null && waited < Realtime.RT_OWNER_ICE_WAIT_MS) {
                turnJson = runCatching {
                    RealtimeSignaling.getOwnerIceResilient(sessionId)
                }.getOrNull()
                if (turnJson == null) {
                    delay(1_500)
                    waited += 1_500
                }
            }
            turnJson?.let {
                ownerIceJson.set(it)
                // v1.15.2: seed the disk cache — the next session on this
                // blocked network resolves credentials instantly instead of
                // re-failing the 3-attempt fetch (~13.6 s) every time.
                TurnCredentials.seedFromShared(applicationContext, it)
            }
        }
        val extraIceServers = turnJson
            ?.let { RealtimeEngine.parseIceServersJson(it) }
            .orEmpty()
        // v1.21.11 (connection audit): share OUR credentials back through the
        // session doc — the mirror of v1.15.1's ownerIce. When the OWNER's
        // network blocks the credential endpoint, its own fetch fails and it
        // answers with ZERO relay candidates (owner relay=0), so relay-only
        // paths — the same-WiFi router-isolation case this whole retry ladder
        // exists for — could never pair no matter how many retries either
        // side made. The creds are not IP-bound and live 12 h; the owner's
        // client reads kidIce when its own list came up empty. Only published
        // when OUR own fetch succeeded (a kid running on the owner's shared
        // copy has nothing new to give back). Best-effort: a failed share
        // only loses this optimization, never the session.
        if (ownTurnJson != null) {
            eScope.launch {
                // v1.23.59 (RT-D): resilient — the kidIce share now falls
                // back to the HTTPS bridge when the direct write rides a
                // dead channel (the owner-relay=0 rescue used to die with
                // the same stall that killed the session it was meant to
                // cure).
                runCatching { RealtimeSignaling.setKidIceResilient(sessionId, ownTurnJson) }
                    .onFailure { Log.w(TAG, "kidIce share failed: ${it.message}") }
            }
        }
        // v1.15.2: relay-capability now comes from the PARSED server list, not
        // a raw contains("turn:") on the JSON — a payload that mentions turn:
        // but fails to parse (or parses without TURN entries) must NOT enable
        // a relay-only retry, or attempt 2 would run with zero TURN servers
        // and die with a misleading "kid relay=0" verdict.
        val relayCapable =
            extraIceServers.any { s -> s.urls.any { it.startsWith("turn") } }
        if (extraIceServers.isEmpty()) {
            Log.i(TAG, "No dynamic TURN servers — falling back to STUN-only")
        } else if (!relayCapable) {
            Log.i(TAG, "Dynamic ICE list has no TURN entries — relay not possible")
        }
        // v1.15.0: say it in the doc too — an owner reading a failure will
        // now see "relay credentials were never available" instead of a
        // mystery. This is the single most likely same-WiFi killer: without
        // TURN there is NO path through an isolated router.
        // v1.15.1: the text now also names WHICH source the credentials
        // came from — "owner-shared" means our network blocks the
        // credential endpoint itself (the fixable relay=0 cause).
        diag(
            when {
                relayCapable && ownTurnJson != null ->
                    "turn: available (relay possible)"
                relayCapable ->
                    "turn: available via OWNER-SHARED credentials " +
                        "(own fetch failed — this network blocks the credential endpoint)"
                // v1.21.10 (audit H): the fetch ANSWERED but carried no TURN
                // urls — the old text claimed the fetch itself failed, which
                // sent the diagnosis hunting a network problem that was not
                // there (a 200 with a STUN-only / empty list is a worker
                // configuration issue, not a blocked endpoint).
                ownTurnJson != null ->
                    "turn: UNAVAILABLE — the credential endpoint answered but " +
                        "carried no TURN servers (relay not possible from the " +
                        "kid phone)"
                else ->
                    "turn: UNAVAILABLE — no TURN servers for the kid phone " +
                        "(own fetch failed; the owner's share carried none either)"
            }
        )

        // v1.14.0: the owner may answer TWICE (the relay retry publishes a
        // fresh offer with a fresh SDP session id) — every NEW answer string
        // is applied to the CURRENT engine. Thread-safe: written by the
        // collector coroutine, never mutated elsewhere.
        val lastAppliedAnswer = java.util.concurrent.atomic.AtomicReference<String?>(null)
        // The engine that is live RIGHT NOW (swapped by the relay retry).
        val currentEngine = java.util.concurrent.atomic.AtomicReference<RealtimeEngine?>(null)

        /** v1.21.10 (audit C): when the CURRENT engine published its offer —
         *  reset to 0 by every buildEngine() swap, set by that engine's
         *  onLocalOffer. The generational answer watchdog (C below) gives
         *  EACH engine its own [Realtime.RT_ANSWER_TIMEOUT_MS] answer
         *  budget from this moment. */
        val offerPublishedAt = java.util.concurrent.atomic.AtomicLong(0L)

        /** v1.21.10 (audit C): the engine the latest doc answer was actually
         *  handed to. In the retry-swap race the attempt-1 answer can be
         *  consumed by the DYING engine (REE-guarded no-op) — the session
         *  must not mistake that for “attempt 2 was answered”. */
        val answeredEngine = java.util.concurrent.atomic.AtomicReference<RealtimeEngine?>(null)

        /** v1.21.10 (audit E): local trickle-candidate buffer — candidates
         *  drain to ONE batched session-doc write every ~0.5 s instead of one
         *  write per candidate (Firestore sustains ~1 write/s/doc; a
         *  GATHER_CONTINUALLY burst used to trip contention and lose
         *  candidates silently). */
        val kidCandidateOut = kotlinx.coroutines.channels.Channel<String>(
            kotlinx.coroutines.channels.Channel.UNLIMITED
        )

        // v1.14.0 RELAY-ONLY RETRY: when the first attempt's ICE fails, this
        // network is blocking every direct pair — the classic case is BOTH
        // PHONES ON THE SAME WiFi: the router isolates clients (host pairs
        // die) and cannot loop its own public IP back (srflx pairs die), so
        // the only path that can EVER work is a TURN relay. Rebuild the
        // engine with iceTransportsType=RELAY (only Cloudflare TURN
        // candidates) and publish a fresh offer to the SAME session doc —
        // the owner sees offerSdp change and rebuilds its side too. One
        // retry per session; a second failure writes the honest `failed`.
        //
        // v1.17.2: the retry can now be started from TWO places — the
        // engine's own FAILED callback (fast path) and the PROACTIVE
        // 15 s watchdog E below (the 2026-10-14:12-class networks where
        // libwebrtc takes 20-40+ s to admit direct is dead, longer than
        // the owner's 25 s connect deadline — the rescue never ran).
        // The claim is therefore an AtomicBoolean: whichever path wins,
        // the other must silently stand down, and a STALE attempt-1
        // FAILED arriving after the proactive retry started must NOT be
        // mistaken for "attempt 2 died" (the captured forceRelay flag
        // discriminates the two engines).
        val relayRetried = java.util.concurrent.atomic.AtomicBoolean(false)

        /** v1.17.2: elapsedRealtime of the FIRST applied answer — the
         *  proactive watchdog's 15 s clock starts HERE, not at engine
         *  start: ICE cannot even run before the answer exists, and
         *  counting from the offer would eat Firestore delivery time
         *  out of the direct path's fair chance. */
        val answerAppliedAt = java.util.concurrent.atomic.AtomicLong(0L)

        /** v1.17.2: attempt 1 reached CONNECTED — the proactive watchdog
         *  must never fire after that (a direct path that needed 14.9 s
         *  is still a working direct path). */
        val everConnected = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * v1.23.53 (RT-B): the LINK-AWARE ORPHAN GUARD that replaced the
         * hard 10-minute session cap (the owner's top field complaint:
         * "10 minute por automatic off hoye jay"). The session now runs as
         * long as the pc is alive; see [RtOrphanGuard] for why a grace
         * window still exists and why 3 min cuts nothing that could have
         * healed. Fed by the engine state transitions below, ticked by
         * section D every 30 s.
         */
        val orphanGuard = RtOrphanGuard(
            graceMs = Realtime.RT_ORPHAN_GRACE_MS,
            neverConnectedBeltMs = Realtime.RT_NEVER_CONNECTED_BELT_MS,
            clock = { SystemClock.elapsedRealtime() },
        ).also { it.onSessionStart() }

        /**
         * v1.23.6 (SESSION AUTOPSY): why THIS session ended — captured from
         * the CancellationException every scope.cancel(reason) path throws
         * (10-min cap, owner-closed-pc, camera failure, no-answer watchdog,
         * control wake, status-observer stop, service destroyed, replaced by
         * a newer command) BEFORE the finally below turns the reason into the
         * stopReason field of the terminal write. Until now the reason only
         * reached logcat ("realtime session ended: <ce.message>") and the
         * owner's UI said the causeless "The other phone ended the
         * session." for every one of them.
         */
        val endReason = java.util.concurrent.atomic.AtomicReference<String?>(null)

        /** v1.17.2: re-resolve the TURN server list right now — the
         *  owner's shared credentials may have landed on the doc AFTER
         *  attempt 1 started gathering (same v1.15.1 semantics as the
         *  old inline retry decision). */
        fun relayServersNow(): List<org.webrtc.PeerConnection.IceServer> =
            (ownTurnJson ?: ownerIceJson.get())
                ?.let { RealtimeEngine.parseIceServersJson(it) }
                .orEmpty()

        /** v1.17.2: relay is possible with the CURRENT server list. */
        fun canRelayNow(servers: List<org.webrtc.PeerConnection.IceServer>): Boolean =
            servers.any { s -> s.urls.any { it.startsWith("turn") } }

        /** v1.17.2: atomically claim the ONE relay retry this session has. */
        fun claimRelayRetry(): Boolean = relayRetried.compareAndSet(false, true)

        // v1.22.1 CONTROL FEEDBACK KICK: a conflated signal from the control
        // router below to the screen-frame pump — every COMPLETED gesture
        // wakes the pump early so the owner sees the RESULT of their tap /
        // swipe / key on the very next frame instead of up to a full 550 ms
        // cadence later. Conflated: kicks coalesce, and a stale kick costs
        // at most one early (still cadence-floored) capture.
        val controlFrameKick = kotlinx.coroutines.channels.Channel<Unit>(
            kotlinx.coroutines.channels.Channel.CONFLATED,
        )

        // v1.23.45 (audit R-4): per-session CONTROL-COMMAND MEMORY — seq ->
        // the exact ack line the kid already sent for it (bounded, last 64).
        // The dispatch path below is the ONE place a gesture is injected
        // into this phone's display; it had no seq memory, so the same
        // ctl: message delivered twice (a lane fallback mid-stream, any
        // future owner-side resend-on-timeout) would have injected the SAME
        // tap / PIN digit / swipe TWICE — the double-tap hazard. A duplicate
        // seq is now re-ACKED with its stored outcome verbatim and NOT
        // injected again (exactly-once semantics per command). Shared by
        // both engine generations of this session (the owner's seq counter
        // never reuses a number, so a cross-rebuild repeat is still the
        // same command). Synchronized: onControlCommand fires on WebRTC
        // threads while the ack callbacks land on the a11y main thread.
        val cmdAckMemory = object : LinkedHashMap<Long, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>) =
                size > 64
        }

        fun buildEngine(
            forceRelay: Boolean,
            iceServers: List<org.webrtc.PeerConnection.IceServer>,
        ): RealtimeEngine {
            // Round 2 fix (rtservice#2): per-engine identity for the shared
            // listener below. Both engines of a relay-retry session deliver
            // their state transitions to the SAME orphan guard and status
            // writer, and the engine-side stopped-guard only silences
            // callbacks that arrive AFTER its stop() — a transition already
            // in flight on a WebRTC thread when the swap happened still
            // landed: a stale DISCONNECTED/FAILED armed the guard's dead
            // clock AFTER the replacement engine CONNECTED (three minutes
            // later "link dead too long" killed the HEALTHY rebuilt
            // session), a stale "closed" cancelled it outright, and a stale
            // "connected" wrongly cleared the clock and wrote "live". Only
            // the CURRENT engine's transitions feed the guard now.
            val selfRef = java.util.concurrent.atomic.AtomicReference<RealtimeEngine?>(null)
            val eng = RealtimeEngine(
                applicationContext, kind,
                // v1.22.16: mic eligibility survives the relay-retry engine
                // rebuild — read from the session state, not the intent, so
                // the second engine keeps the audio track the first had.
                micEnabled = sessionMicEnabled,
                listener = object : RealtimeEngine.EngineListener {
                    override fun onLocalOffer(sdp: String) {
                        // v1.21.10 (audit C): the generational answer watchdog
                        // counts THIS engine's 40 s budget from here.
                        offerPublishedAt.set(SystemClock.elapsedRealtime())
                        // v1.23.26: the offer write's failure was SILENT — a
                        // denied/failed publishOffer (transient Firestore
                        // write loss, offline blip) left the owner waiting
                        // for an offer that would never come while our 40 s
                        // answer watchdog burned to a fake "could not start
                        // the connection" verdict. The honest end: the diag
                        // names the real cause on the owner's failure report
                        // (it shows kidDiag verbatim).
                        // v1.23.40 (port of the unshipped v1.23.33
                        // post-mortem): the old ONE retry 1.5 s apart was
                        // far too eager — the failed session carried 36
                        // delivered relay candidates plus a SUCCESSFUL
                        // kidDiag write around the two refused offer writes,
                        // i.e. the write path recovered seconds later and
                        // the session died anyway. Same 3-attempt ladder
                        // the candidate flush loop uses (2 s / 4 s backoff),
                        // and the diag now carries the EXCEPTION MESSAGE so
                        // the owner's report names the actual Firestore
                        // error (PERMISSION_DENIED / NOT_FOUND /
                        // UNAVAILABLE …) instead of a generic "network
                        // problem" guess. ORDER FIX: the cancel now
                        // PRECEDES the terminal status write — the old
                        // await-then-cancel let the kid's own
                        // locally-echoed "failed" snapshot beat the cancel
                        // through consumeSessionSnapshot, replacing the
                        // honest stopReason with the misleading "the
                        // owner's app stopped the session" (the owner had
                        // done nothing; the 2026-11-09 field report).
                        eScope.launch {
                            var lastErr: String? = null
                            var published = false
                            for (attempt in 1..3) {
                                // v1.23.59 (RT-D): resilient — each ladder
                                // attempt is direct-first with the HTTPS
                                // bridge as the fallback lane, so a
                                // gRPC-dead kid can now DELIVER its offer
                                // (the 2026-11-13 report showed the honest
                                // "offer publish attempt 1/3 failed" diag
                                // reaching the owner through the very bridge
                                // that refused to carry the offer itself).
                                val res = RealtimeSignaling.publishOfferResilient(sessionId, sdp)
                                if (res.isSuccess) {
                                    published = true
                                    break
                                }
                                lastErr = res.exceptionOrNull()?.message ?: "no message"
                                Log.w(
                                    TAG,
                                    "offer publish attempt $attempt/3 failed ($lastErr)"
                                )
                                // v1.23.41 (stall train part 3): the LADDER
                                // HEARTBEAT. This diag line is not just for
                                // the report — the OWNER (v1.23.41+) reads
                                // every kidDiag change as proof we are ALIVE
                                // and extends its 35 s connect deadline
                                // (RealtimeClient's kid-progress re-arm), so
                                // a kid grinding through this ladder no
                                // longer gets its rescue killed by the
                                // owner's clock between offers.
                                if (attempt < 3) {
                                    diag(
                                        "offer publish attempt $attempt/3 failed " +
                                            "(Firestore said: $lastErr) — retrying"
                                    )
                                }
                                // v1.23.34: a deadline TIMEOUT (not a fast
                                // Firestore error) means the channel is
                                // silently stalled — kick it so the retry
                                // rides a fresh connection instead of
                                // hanging the same way.
                                if (RealtimeSignaling.isRpcTimeout(res)) {
                                    runCatching { RealtimeSignaling.kickChannel() }
                                }
                                if (attempt < 3) delay(2_000L * attempt)
                            }
                            if (!published) {
                                diag(
                                    "offer publish FAILED after 3 attempts — this phone " +
                                        "could not write the session doc (Firestore said: " +
                                        "$lastErr)"
                                )
                                sessionScope.cancel("offer publish failed")
                                runCatching {
                                    RealtimeSignaling.setStatusResilient(sessionId, "failed")
                                }
                            }
                        }
                    }

                    override fun onLocalCandidate(candidate: String) {
                        // v1.21.10 (audit E): batched — the flush loop below
                        // carries whole bursts in one doc write.
                        kidCandidateOut.trySend(candidate)
                    }

                    override fun onStateChanged(state: String) {
                        // Round 2 fix (rtservice#2): see selfRef above — a
                        // superseded engine's late transition no longer feeds
                        // the orphan guard or the session verdicts.
                        val fromCurrentEngine = currentEngine.get() === selfRef.get()
                        when (state) {
                            "connected" -> {
                                if (!fromCurrentEngine) return
                                // v1.17.2: stand down the proactive relay
                                // watchdog — a pair made it through.
                                everConnected.set(true)
                                orphanGuard.onLinkUp()
                                eScope.launch {
                                    RealtimeSignaling.setStatusResilient(sessionId, "live")
                                }
                            }
                            // v1.23.53 (RT-B): ICE consent loss / a
                            // mid-stream radio flap — the pc is NOT dead yet
                            // (continual gathering or the relay retry can
                            // still bring the same or a new pair back), so
                            // this only ARMS the orphan guard's clock; the
                            // guard ends the session if the down state
                            // outlives RT_ORPHAN_GRACE_MS.
                            "disconnected" -> {
                                // Round 2 fix (rtservice#2): current engine
                                // only — a superseded engine's late flap
                                // must not arm the dead clock over the
                                // replacement's live link.
                                if (!fromCurrentEngine) return
                                orphanGuard.onLinkDown()
                                Log.i(TAG, "pc DISCONNECTED — orphan clock armed " +
                                    "(${Realtime.RT_ORPHAN_GRACE_MS / 1000} s to live)")
                            }
                            // v1.22.3 (audit M): the OWNER's side closed the
                            // pc (STOP tapped / owner app killed / link gone
                            // for good). The kid used to IGNORE CLOSED — the
                            // mic/camera stayed hot on a dead link until the
                            // 10-minute session cap burned them off. Only a
                            // CLOSED after a real CONNECTED counts (a CLOSED
                            // before any connect is ICE death — "failed" owns
                            // that), and superseded engines never deliver it
                            // (the engine suppresses its own stop() echo).
                            "closed" -> {
                                // Round 2 fix (rtservice#2): current engine
                                // only — a superseded engine's own stop()
                                // echo that slipped past the stopped-guard
                                // must not cancel the healthy replacement.
                                if (!fromCurrentEngine) return
                                orphanGuard.onLinkDown()
                                if (everConnected.get()) {
                                    Log.i(
                                        TAG,
                                        "owner closed the pc — ending session now " +
                                            "(mic/camera off instead of streaming to nobody)"
                                    )
                                    sessionScope.cancel("owner closed the pc")
                                }
                            }
                            "failed" -> {
                                // Round 2 fix (rtservice#2): only a CURRENT
                                // engine's death arms the orphan clock; the
                                // branches below already discriminate a
                                // stale attempt-1 FAILED (relayRetried).
                                if (fromCurrentEngine) orphanGuard.onLinkDown()
                                val dead = currentEngine.get()
                                val retryServers = relayServersNow()
                                when {
                                    // v1.17.2 fast path: attempt 1 died and relay
                                    // is possible — claim + start the relay-only
                                    // retry NOW (ICE itself told us direct is
                                    // dead; no reason to wait for watchdog E).
                                    // v1.23.12 (audit H2, service-side
                                    // half): liveness check BEFORE claiming
                                    // the retry — a late FAILED racing session
                                    // teardown must never start a zombie
                                    // engine with a hot mic on a dead session
                                    // (the engine-side stopped-guard is the
                                    // primary fix; this closes the claim
                                    // window from the other end).
                                    !relayRetried.get() && dead != null &&
                                        sessionScope.isActive &&
                                        canRelayNow(retryServers) && claimRelayRetry() -> {
                                        Log.i(
                                            TAG,
                                            "direct ICE failed — automatic relay-only retry " +
                                                "(turn.cloudflare.com)"
                                        )
                                        // v1.15.0: snapshot BOTH sides' candidate
                                        // counts at the moment attempt 1 died —
                                        // relay=0 on a side = that side could not
                                        // allocate a TURN relay from its network.
                                        diag(
                                            "attempt 1 (all transports) dead — kid " +
                                                (dead.ownCandidateCounts()) +
                                                "; owner " +
                                                RealtimeEngine.countCandidates(ownerCandidatesSeen)
                                        )
                                        // v1.23.17 (realtime post-mortem): attempt 1
                                        // was relay-CAPABLE (credentials were
                                        // resolved) yet THIS phone allocated
                                        // ZERO relay candidates — the signature
                                        // of a DEAD cached credential (the
                                        // pre-v1.23.17 Worker could serve one
                                        // with a fresh-looking expiry; see
                                        // TurnCredentials.invalidate). Drop the
                                        // cache so the NEXT session fetches
                                        // fresh ones — THIS session's retry
                                        // uses the servers already resolved
                                        // into retryServers above, so nothing
                                        // in-flight is disturbed.
                                        if (dead.ownCandidateCounts()
                                                .contains("relay=0")
                                        ) {
                                            // v1.23.33 (audit M-04): this
                                            // callback runs on a WEBRTC NATIVE
                                            // thread — invalidate() deletes a
                                            // file; hop to eScope (IO).
                                            eScope.launch {
                                                TurnCredentials.invalidate(applicationContext)
                                            }
                                        }
                                        runCatching { dead.stop() }
                                        diag("attempt 2 started: relay-only engine (turn.cloudflare.com candidates only)")
                                        if (ownTurnJson == null) {
                                            // v1.15.2: this retry runs on the owner's
                                            // shared credentials — seed the cache so
                                            // the NEXT session starts at full speed.
                                            // (ownTurnJson is null in here by the
                                            // check, so the source is ownerIceJson.)
                                            // v1.23.33 (audit M-04): file write —
                                            // off the WebRTC native thread.
                                            eScope.launch {
                                                TurnCredentials.seedFromShared(
                                                    applicationContext,
                                                    ownerIceJson.get()
                                                )
                                            }
                                        }
                                        // v1.20.3: clear applied candidates + re-feed already-seen
                                        // owner candidates so the new relay-only engine receives them.
                                        applied.clear()
                                        // v1.23.69 (stability round): buildEngine constructs a
                                        // WHOLE RealtimeEngine — its constructor runs EglBase.create()
                                        // (throws RuntimeException when an EGL context cannot be
                                        // created, exactly the multi-context situation of building
                                        // while the dying engine's own EGL release is still in
                                        // flight on its executor) and this "failed" callback arrives
                                        // on a WEBRTC NATIVE THREAD with no coroutine machinery and
                                        // no try/catch above it — any throw was an UNCAUGHT,
                                        // PROCESS-KILLING exception on the monitored phone at the
                                        // exact moment its connection was already failing. Guarded
                                        // now: a failed build lands the honest "failed" verdict the
                                        // relay-death branch below already writes.
                                        runCatching {
                                            val eng2 = buildEngine(true, retryServers).also { it.start() }
                                            currentEngine.set(eng2)
                                            ownerCandidatesSeen.forEach { c ->
                                                if (applied.add(c)) eng2.onRemoteCandidate(c)
                                            }
                                        }.onFailure {
                                            Log.e(TAG, "relay-only retry build failed", it)
                                            diag(
                                                "attempt 2 (relay-only) could not build: " +
                                                    (it.message ?: it.javaClass.simpleName)
                                            )
                                            eScope.launch {
                                                RealtimeSignaling.setStatusResilient(sessionId, "failed")
                                            }
                                        }
                                    }
                                    // v1.17.2: THIS engine is the relay-only retry
                                    // (forceRelay) and it died — the honest end.
                                    // The old code detected this via
                                    // relayRetried=true; that is no longer enough:
                                    // a LATE attempt-1 FAILED can arrive after the
                                    // proactive watchdog already replaced it, and
                                    // that stale event must NOT fail the session
                                    // while attempt 2 is mid-handshake.
                                    forceRelay -> {
                                        val second = currentEngine.get()
                                        val kidCounts = second?.ownCandidateCounts()
                                            ?: "(engine gone)"
                                        val ownerCounts =
                                            RealtimeEngine.countCandidates(ownerCandidatesSeen)
                                        val verdict = buildString {
                                            append("attempt 2 (relay-only) dead — kid ")
                                            append(kidCounts)
                                            append("; owner ").append(ownerCounts)
                                            if (kidCounts.contains("relay=0")) {
                                                append(
                                                    " — the kid phone could NOT allocate " +
                                                        "a TURN relay from its network"
                                                )
                                            } else if (ownerCounts.contains("relay=0")) {
                                                append(
                                                    " — the OWNER phone produced no relay " +
                                                        "candidates (TURN unreachable from it)"
                                                )
                                            }
                                        }
                                        diag(verdict)
                                        // v1.23.17 (realtime post-mortem): a
                                        // RELAY-ONLY engine that still produced
                                        // ZERO relay candidates is the clearest
                                        // dead-credential signature there is —
                                        // the credential was handed to WebRTC
                                        // and every allocation was refused.
                                        // Invalidate so the next session
                                        // re-fetches fresh credentials.
                                        if (kidCounts.contains("relay=0")) {
                                            // v1.23.33 (audit M-04): file I/O off
                                            // the WebRTC native thread.
                                            eScope.launch {
                                                TurnCredentials.invalidate(applicationContext)
                                            }
                                        }
                                        eScope.launch {
                                            RealtimeSignaling.setStatusResilient(sessionId, "failed")
                                        }
                                        // v1.23.69 (stability round): every OTHER terminal
                                        // path cancels the session scope explicitly — this one
                                        // relied on the kid's own doc-listener echo of the
                                        // "failed" write to tear down, but on exactly the
                                        // dead-channel networks this verdict describes that
                                        // echo can lag (A3 poll ≤15 s) or never arrive
                                        // (orphan guard: 3 min) — a hot mic + foreground
                                        // service streaming to nobody in between. Cancel
                                        // directly; the status write above already went
                                        // out fire-and-forget first.
                                        sessionScope.cancel("attempt 2 (relay-only) dead")
                                    }
                                    // v1.17.2: a stale attempt-1 FAILED arriving
                                    // AFTER the proactive retry started (its
                                    // engine.stop() triggered this callback) —
                                    // attempt 2 is mid-flight; do nothing.
                                    relayRetried.get() -> Log.i(
                                        TAG,
                                        "stale attempt-1 FAILED after relay retry started — ignored"
                                    )
                                    // attempt 1 died and NO relay is possible —
                                    // the honest end (unchanged v1.15.x behavior).
                                    else -> {
                                        if (!relayCapable && ownerIceJson.get() == null) {
                                            diag(
                                                "no retry possible — relay credentials " +
                                                    "were never available on the kid phone " +
                                                    "(own fetch failed, owner shared none)"
                                            )
                                        }
                                        eScope.launch {
                                            RealtimeSignaling.setStatusResilient(sessionId, "failed")
                                        }
                                        // v1.23.69 (stability round): same as the relay-death
                                        // branch — "no relay possible" IS terminal; do not
                                        // wait for the doc echo to release the mic/camera.
                                        sessionScope.cancel("attempt 1 dead, no relay possible")
                                    }
                                }
                            }
                        }
                    }

                    override fun onPong(timestampMs: Long) { /* owner measures, not us */ }

                    override fun onSelectedPair(info: String) {
                        // v1.15.0: connected — record WHICH path actually won
                        // (host = true direct, relay = TURN detour) + its RTT.
                        diag("live — selected pair: $info")
                    }

                    /**
                     * v1.17.0 THE BLACK-VIDEO FIX (kid side) — see the
                     * listener interface doc. Fires on the capturer's own
                     * thread; every hop below is thread-safe.
                     */
                    override fun onCameraError(reason: String) {
                        // Round 2 fix (rtservice#3): same superseded-engine
                        // class as the state guard above — a capturer
                        // callback already in flight when the relay retry
                        // stopped THIS engine (its stopCapture itself can
                        // fire onCameraFreezed on some HALs) used to cancel
                        // the HEALTHY replacement session mid-rebuild.
                        if (currentEngine.get() !== selfRef.get()) return
                        Log.w(TAG, "camera failed on this phone: $reason")
                        diag("camera failed on this phone: $reason")
                        currentEngine.get()?.sendCameraError(reason)
                        eScope.launch {
                            runCatching { RealtimeSignaling.setStatusResilient(sessionId, "failed") }
                        }
                        sessionScope.cancel("camera failed: $reason")
                    }

                    /**
                     * v1.22.0 SCREEN CONTROL router: one validated command
                     * arrived over the data channel. Runs on a WebRTC
                     * native thread — ScreenshotService hops to the
                     * accessibility main thread, and the ack rides the
                     * data channel from the callback (thread-safe).
                     */
                    override fun onControlCommand(cmd: ControlProtocol.Command) {
                        val eng = currentEngine.get() ?: return
                        // v1.23.45 (audit R-4): SEQ DEDUPE — a command seq
                        // this session already dispatched is re-ACKED with
                        // its stored outcome and NOT injected again. See
                        // [cmdAckMemory] above for the double-tap rationale.
                        val priorAck = synchronized(cmdAckMemory) { cmdAckMemory[cmd.seq] }
                        if (priorAck != null) {
                            Log.i(
                                TAG,
                                "duplicate control seq=${cmd.seq} — re-acking the stored " +
                                    "outcome, NOT injecting the gesture again"
                            )
                            eng.sendControlText(priorAck)
                            return
                        }
                        // v1.23.27 UNLOCK RECORDS PULL — not a gesture:
                        // stream this phone's saved unlock trails (the
                        // keyguard recorder's files) back to the owner,
                        // chunked, then ack. Runs off the WebRTC thread —
                        // the store reads disk.
                        if (cmd is ControlProtocol.Command.PullRecords) {
                            val appCtx = applicationContext
                            SignalApp.get(appCtx).appScope.launch(Dispatchers.IO) {
                                runCatching {
                                    val listing = UnlockGestureStore.listDetailed(appCtx)
                                    val saved = listing.gestures
                                    // v1.23.52 (realtime audit UG-14): zero
                                    // decodable trails WITH corrupt files on
                                    // disk is a Keystore-loss data-loss report
                                    // (factory reset / credential clear), not
                                    // "nothing recorded on that phone yet" —
                                    // fail the pull honestly so the owner
                                    // knows to re-record after re-linking.
                                    if (saved.isEmpty() && listing.corrupt > 0) {
                                        val failLine = ControlProtocol.encodeAck(
                                            ControlProtocol.Ack.Failed("store_corrupt"), cmd.seq
                                        )
                                        synchronized(cmdAckMemory) { cmdAckMemory[cmd.seq] = failLine }
                                        eng.sendControlText(failLine)
                                        Log.w(
                                            TAG,
                                            "unlock store unreadable: ${listing.corrupt} corrupt " +
                                                "file(s) — Keystore key lost?"
                                        )
                                        return@launch
                                    }
                                    // v1.23.52 (realtime audit UG-6): the
                                    // kid announces its trail count BEFORE
                                    // the first chunk — the owner's pull
                                    // verdict can then say "N trails were on
                                    // that phone but only M arrived" instead
                                    // of a green "pull complete" over lost
                                    // chunks. Old owners ignore the line.
                                    eng.sendControlText(
                                        ControlProtocol.encodeUgTotal(saved.size)
                                    )
                                    // v1.23.69 (stability round): PACED pull.
                                    // The old loop fired every chunk
                                    // back-to-back on the ORDERED reliable
                                    // "rtc" lane — a multi-hundred-KB trail
                                    // queued into the SCTP buffer with no
                                    // cap, and the owner's interactive taps
                                    // head-of-line-blocked behind the whole
                                    // trail on a slow link. A beat every
                                    // PULL_CHUNKS_PER_BEAT chunks keeps the
                                    // buffer shallow; the loop also stands
                                    // down the moment this engine stops
                                    // being the session's current one (owner
                                    // closed / link died mid-pull) instead
                                    // of reading the whole store into a
                                    // dead engine.
                                    var sentChunks = 0
                                    for (g in saved) {
                                        for (line in UnlockGestureStore.wireChunks(g)) {
                                            if (currentEngine.get() !== eng) {
                                                Log.i(
                                                    TAG,
                                                    "unlock pull aborted mid-trail — " +
                                                        "engine no longer current"
                                                )
                                                return@launch
                                            }
                                            eng.sendControlText(line)
                                            sentChunks++
                                            if (sentChunks % Realtime.PULL_CHUNKS_PER_BEAT == 0) {
                                                delay(Realtime.PULL_BEAT_MS)
                                            }
                                        }
                                    }
                                    val ackLine = ControlProtocol.encodeAck(
                                        ControlProtocol.Ack.Ok, cmd.seq
                                    )
                                    synchronized(cmdAckMemory) { cmdAckMemory[cmd.seq] = ackLine }
                                    eng.sendControlText(ackLine)
                                    Log.i(
                                        TAG,
                                        "unlock records pull answered: ${saved.size} trail(s), " +
                                            "${saved.sumOf { it.steps.size }} steps"
                                    )
                                }.onFailure {
                                    Log.w(TAG, "unlock records pull failed: ${it.message}")
                                    val failLine = ControlProtocol.encodeAck(
                                        ControlProtocol.Ack.Failed("pull_failed"), cmd.seq
                                    )
                                    synchronized(cmdAckMemory) { cmdAckMemory[cmd.seq] = failLine }
                                    eng.sendControlText(failLine)
                                }
                            }
                            return
                        }
                        // v1.23.52 (realtime audit UG-2): the owner's pre-
                        // replay keyguard query. Ok = the keyguard is locked
                        // (a PIN trail will land on the PIN pad);
                        // Failed("not_locked") = the phone is ALREADY
                        // unlocked — typing the trail would land its digits
                        // in whatever app is open. Stored in the ack memory
                        // like every other command (duplicate-safe).
                        if (cmd is ControlProtocol.Command.LockQuery) {
                            val locked = runCatching {
                                (getSystemService(Context.KEYGUARD_SERVICE)
                                    as? android.app.KeyguardManager)
                                    ?.isKeyguardLocked == true
                            }.getOrDefault(false)
                            val ackLine = ControlProtocol.encodeAck(
                                if (locked) ControlProtocol.Ack.Ok
                                else ControlProtocol.Ack.Failed("not_locked"),
                                cmd.seq,
                            )
                            synchronized(cmdAckMemory) { cmdAckMemory[cmd.seq] = ackLine }
                            eng.sendControlText(ackLine)
                            return
                        }
                        val queued = ScreenshotService.requestControlGesture(cmd) { ack ->
                            // Captured eng: the engine that must answer,
                            // even if a retry-swap replaced it as current
                            // while the gesture ran (acks are per-command).
                            val ackLine = ControlProtocol.encodeAck(ack, cmd.seq)
                            synchronized(cmdAckMemory) { cmdAckMemory[cmd.seq] = ackLine }
                            eng.sendControlText(ackLine)
                            // v1.22.1: a COMPLETED gesture kicks the frame
                            // pump — the owner's eyes deserve the result of
                            // their handiwork on the next frame, not up to
                            // a full cadence later.
                            if (ack == ControlProtocol.Ack.Ok) {
                                controlFrameKick.trySend(Unit)
                            }
                        }
                        if (!queued) {
                            Log.w(TAG, "control command lost: accessibility service gone")
                            val failLine = ControlProtocol.encodeAck(
                                ControlProtocol.Ack.Failed("accessibility_gone"), cmd.seq
                            )
                            synchronized(cmdAckMemory) { cmdAckMemory[cmd.seq] = failLine }
                            currentEngine.get()?.sendControlText(failLine)
                        }
                    }
                },
                // v1.22.16 build fix: forceRelay MUST be named — a bare
                // positional after named arguments lands in the micEnabled
                // slot (both Boolean!) and the compiler rejects the call.
                extraIceServers = iceServers, forceRelay = forceRelay,
            )
            // Round 2 fix (rtservice#2): publish this engine's identity to
            // its own listener before ANY event can fire — start() is only
            // invoked by the caller after buildEngine returns.
            selfRef.set(eng)
            engine = eng
            // v1.21.10 (audit C): zero the offer clock BEFORE the swap so the
            // generational answer watchdog can never judge the NEW current
            // engine against the PREVIOUS engine's timestamp (even for the
            // nanosecond window between the two sets below). everConnected is
            // re-armed too: a mid-session drop that triggers the relay retry
            // must let the watchdog cover the NEW engine's answer window
            // (eng2's own "connected" callback re-sets it).
            offerPublishedAt.set(0L)
            everConnected.set(false)
            currentEngine.set(eng)
            return eng
        }

        val first = buildEngine(false, extraIceServers)
        try {
            first.start()

            // =============================================================
            // v1.22.0 SCREEN CONTROL wake. The control session needs the
            // display LIT (both takeScreenshot and dispatchGesture refuse
            // a dark display). v1.23.64 (the owner's clarified rule): the
            // display lights at its OWN NORMAL brightness — the holder sees
            // an ordinary phone and NOTHING changes for them unless the
            // owner presses DIM. The two wake layers keep their shape:
            //   1. a session-long SCREEN_BRIGHT wake lock
            //      (ACQUIRE_CAUSES_WAKEUP lights the panel where the lock
            //      is honored), and
            //   2. the 1px DimWakeActivity in WATCH_CONTROL mode
            //      (turnScreenOn, brightness from controlDisplayDim —
            //      OVERRIDE_NONE by default) for the ROMs that ignore
            //      background wake locks. It stays up for the WHOLE
            //      session (controlDimAwake holds it); the finally below
            //      then locks the display back off when this session lit
            //      it — the v1.21.8 treatment, session-length.
            // =============================================================
            if (kind == KIND_CONTROL) {
                controlWokeIt = !(pm?.isInteractive ?: true)
                controlDimAwake.value = true
                // v1.23.64: NORMAL brightness from the very first frame —
                // the kid's phone looks and behaves exactly as it always
                // does ("na hole kono poriborton kid er pabe na"); the
                // owner's DIM button is the only thing that takes it
                // near-black, and LIGHT brings it back.
                controlDisplayDim.value = false
                // v1.23.27: a control session means the OWNER's hand is on
                // this phone (live control OR a replay) — the keyguard
                // recorder must ignore every event from now on and drop
                // any burst it had open (injected taps are not the
                // holder's fingers; recording them would feed a replay
                // loop back into the store). Cleared by this session's
                // teardown when no newer control session took over.
                UnlockRecorder.controlSessionActive = true
                @Suppress("DEPRECATION") // SCREEN_BRIGHT / SCREEN_DIM:
                // deprecated but still the one service-side way to hold
                // the display at a chosen level for the session.
                runCatching {
                    // v1.23.43 (audit R-LOCK): fresh window per control session
                    // — the old isHeld early-return inherited the PREVIOUS
                    // session's expiry (see acquireWakeLock); back-to-back
                    // control sessions could watch the display go dark
                    // mid-drive when the OLD deadline ran out.
                    // v1.23.53 (RT-B): the window is RT_LOCK_WINDOW_MS and
                    // the D2 power renewer re-takes it every RT_LOCK_RENEW_MS
                    // — a control session no longer goes dark at 10.5 min.
                    // v1.23.64: BRIGHT is the session default now (the
                    // owner's no-change rule); the dim lock only ever comes
                    // from the owner's DIM key (dimControlDisplay).
                    controlDisplayBright = true
                    takeControlDisplayLock()
                }.onFailure { Log.w(TAG, "control wake lock failed: ${it.message}") }
                runCatching {
                    if (!DimWakeActivity.isUp) {
                        safeStartActivity(
                            Intent(applicationContext, DimWakeActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                putExtra(DimWakeActivity.EXTRA_WATCH, DimWakeActivity.WATCH_CONTROL)
                            }
                        )
                    }
                }.onFailure { Log.w(TAG, "control DimWake launch failed: ${it.message}") }
                // Give the two layers a moment; if the display is STILL
                // dark, this phone cannot be controlled right now — fail
                // honestly instead of a silent dead session.
                val t0 = SystemClock.elapsedRealtime()
                while ((pm?.isInteractive != true) &&
                    SystemClock.elapsedRealtime() - t0 < CONTROL_DISPLAY_WAKE_WAIT_MS
                ) {
                    delay(250)
                }
                if (pm?.isInteractive != true) {
                    diag("display would not light for control — failing honestly")
                    // v1.23.40 (reason-race fix, port of the unshipped
                    // v1.23.33 post-mortem): fire-and-forget + cancel first
                    // — the awaited write let our own echoed "failed"
                    // snapshot mislabel the stopReason as "session ended by
                    // status" (see the watchdog C note).
                    eScope.launch {
                        runCatching { RealtimeSignaling.setStatusResilient(sessionId, "failed") }
                    }
                    currentEngine.get()?.sendControlError("display_wake_failed")
                    sessionScope.cancel("control display wake failed")
                    // Non-local return runs the finally below (engine stop,
                    // doc cleanup, control teardown) — exactly the paths a
                    // failed session owes.
                    return@coroutineScope
                }
                diag("control display lit (normal brightness) — wokeIt=$controlWokeIt")
            }

            // A) Signaling: owner's answer + ICE candidates + remote stop.
            //
            // v1.23.26: the consume logic lives in [consumeSessionSnapshot]
            // so the POLLING SAFETY NET (A3 below) feeds the exact same
            // idempotent path as the live listener.
            fun consumeSessionSnapshot(session: RtSession) {
                // v1.15.1: keep the freshest owner-shared credentials —
                // used by the retry re-resolve if attempt 1 dies.
                session.ownerIce?.let { ownerIceJson.compareAndSet(null, it) }
                if (session.status == "stop" || session.status == "failed") {
                    sessionScope.cancel("session ended by status")
                    return
                }
                // v1.14.0: apply every NEW answer (the owner re-answers our
                // relay-retry offer) to the engine that is live right now.
                // v1.23.26: synchronized — the listener collector and the A3
                // poller are separate coroutines on Dispatchers.IO; the old
                // check-then-set on lastAppliedAnswer was single-caller and
                // is no longer.
                val answer = session.answerSdp
                if (answer != null) {
                    synchronized(lastAppliedAnswer) {
                        val engNow = currentEngine.get()
                        if (engNow != null && lastAppliedAnswer.get() != answer) {
                            // v1.23.57 (full audit R-2): latch ONLY on a
                            // successful handoff. The engine's start task may
                            // not have assigned pc yet (the buildEngine ->
                            // set -> start window); the old order latched
                            // first, so a dropped answer read as "applied",
                            // retired the 40 s watchdog and left the session
                            // connecting with capture hot until the orphan
                            // belt. A false return is re-delivered by the
                            // next snapshot/poll — idempotent by design.
                            val took = engNow.onRemoteAnswer(answer)
                            if (took) {
                                lastAppliedAnswer.set(answer)
                                // v1.21.10 (audit C): remember WHICH engine took
                                // this answer — the watchdog needs per-engine
                                // truth, not just “some answer was applied”.
                                answeredEngine.set(engNow)
                                // v1.17.2: timestamp the FIRST applied answer —
                                // the proactive relay watchdog (E below)
                                // counts its 15 s direct-path budget from this
                                // moment.
                                answerAppliedAt.compareAndSet(
                                    0L, SystemClock.elapsedRealtime()
                                )
                                // v1.23.26 (ANSWER RECEIPT): one diag line the
                                // moment the answer lands — the owner's failure
                                // report shows kidDiag verbatim, so the next
                                // field failure distinguishes "answer never
                                // arrived" (stays at "turn: available…") from
                                // "answer arrived, ICE died past this point".
                                diag("answer received — negotiating ICE")
                            }
                        }
                    }
                }
                session.ownerCandidates.forEach { c ->
                    // v1.22.5 (audit R3): cap the diagnostic set.
                    if (ownerCandidatesSeen.size < maxOwnerCandidatesSeen) {
                        ownerCandidatesSeen.add(c)
                    }
                    val eng2 = currentEngine.get()
                    if (eng2 != null && applied.add(c)) eng2.onRemoteCandidate(c)
                }
            }

            launch {
                // v1.23.12 (audit 14): RE-ATTACH LOOP around the session observer.
                // RealtimeSignaling closes its flow on a HARD Firestore listener
                // failure (the SDK retries transient network loss internally, so a
                // normal completion here means the session doc became unwatchable —
                // e.g. a rules blip mid-deploy). The old code let this coroutine
                // simply END: the kid went deaf to the owner's stop/failed STATUS
                // (pc-level CLOSED events and the 10-min cap still bounded the
                // session, but a mid-negotiation stop was only seen after the 40 s
                // answer watchdog). Re-attach with backoff — every re-attach
                // re-delivers the CURRENT doc and all consumers below are idempotent
                // (lastAppliedAnswer guard, applied-candidates set). Session-scope
                // cancellation propagates out of collect/delay as usual.
                var observerLosses = 0
                while (true) {
                    RealtimeSignaling.observe(sessionId).collect { session ->
                        if (session == null) return@collect
                        consumeSessionSnapshot(session)
                    }
                    observerLosses++
                    Log.w(
                        TAG,
                        "session observer lost (hard failure #" + observerLosses +
                            ") — re-attaching in " + (if (observerLosses < 3) 5 else 30) + " s"
                    )
                    delay(if (observerLosses < 3) 5_000L else 30_000L)
                }
            }

            // A3) v1.23.26 — ANSWER POLLING SAFETY NET. The snapshot listener
            //     is still the fast path, but a Firestore listen stream can
            //     stall SILENTLY (aggressive carrier/Wi-Fi NAT: the stream
            //     stays "established", no error fires, writes keep flowing,
            //     snapshots never arrive) — the 2026-11-07 CLK-LX2 field
            //     failures died exactly this way: kid gathered 18 TURN relay
            //     candidates, published offer + diag, then kidDiag FROZE at
            //     its first line while the owner's answer sat on the doc
            //     unheard; the 40 s answer watchdog ended the session as a
            //     fake "network is blocking the connection". This loop polls
            //     the doc through the same idempotent consume path: 5 s
            //     while the answer is outstanding, 15 s after (terminal-
            //     status watch — a stalled listener also starves the owner's
            //     STOP, which previously lingered to the 10-min cap).
            //     Cost: ~8 small reads during negotiation, then ~40 over a
            //     full 10-min session on a doc of a few tens of KB.
            //
            //     v1.23.34 — THE STALL ITSELF IS NOW TREATED. readSession is
            //     deadline-bounded (8 s — see RealtimeSignaling.RPC_BOUND_MS),
            //     so one hung get() can no longer wedge this loop forever:
            //     the timeout counts into readStreak, and while the answer is
            //     still outstanding TWO consecutive dead reads trigger ONE
            //     channel KICK (disableNetwork/enableNetwork — forces the
            //     silently-stalled gRPC channel to re-dial) plus a kidDiag
            //     line. That converts the 40 s fake-failure into either a
            //     late-but-working connect or an honest report.
            val readStallKicked = java.util.concurrent.atomic.AtomicInteger(0)
            launch {
                var readStreak = 0
                while (true) {
                    delay(if (lastAppliedAnswer.get() == null) 5_000L else 15_000L)
                    if (!isActive) return@launch
                    val snap = runCatching {
                        RealtimeSignaling.readSessionResilient(sessionId)
                    }.getOrNull()
                    if (snap == null) {
                        readStreak++
                        val answerOutstanding = lastAppliedAnswer.get() == null
                        Log.w(
                            TAG,
                            "A3 poll #" + readStreak + " read nothing (doc gone, offline, " +
                                "or channel stalled)"
                        )
                        // v1.23.41 (stall train part 3): the kick is no
                        // longer ONE-SHOT. The CLK-LX2 field stalls outlive
                        // a single re-dial — reads time out again on the
                        // fresh channel too. Re-kick at every 3rd
                        // consecutive dead read while the answer is still
                        // outstanding, up to 3 kicks per session (bounded:
                        // disableNetwork/enableNetwork tears down EVERY
                        // Firestore stream on the phone, so an unbounded
                        // loop would starve the very channel it is trying
                        // to heal).
                        if (answerOutstanding && readStreak >= 2 &&
                            (readStreak - 2) % 3 == 0 &&
                            readStallKicked.incrementAndGet() <= 3
                        ) {
                            diag(
                                "session-doc reads are timing out on this phone " +
                                    "(streak " + readStreak + ") — the cloud link " +
                                    "stalled; forcing a reconnect (the owner's " +
                                    "answer may already be waiting)"
                            )
                            runCatching { RealtimeSignaling.kickChannel() }
                                .onFailure {
                                    Log.w(TAG, "channel kick failed: ${it.message}")
                                }
                        }
                        continue
                    }
                    readStreak = 0
                    consumeSessionSnapshot(snap)
                }
            }

            // A2) v1.21.10 (audit E) — the kid-side candidate FLUSH LOOP.
            //     [kidCandidateOut] is filled by the engine's trickle
            //     callbacks (any thread); this loop drains it: wait for the
            //     first candidate, absorb whatever else lands within 500 ms,
            //     then push the whole batch in ONE arrayUnion. v1.22.5
            //     (audit R1): a lost candidate write is a lost ICE pair, so
            //     the old "one 2 s retry then silently drop the batch"
            //     became a 3-attempt backoff (2 s / 4 s) whose survivors are
            //     CARRIED into the next batch instead of dropped — offline
            //     edge no longer loses candidates. Dies with the session
            //     scope.
            launch {
                val batch = ArrayList<String>(8)
                var carried: List<String> = emptyList()
                while (true) {
                    if (carried.isEmpty()) {
                        batch.add(kidCandidateOut.receive())
                    } else {
                        // v1.22.5 (R1): a batch that failed all retries rides
                        // the next flush (prepended) instead of vanishing.
                        batch.addAll(carried)
                        carried = emptyList()
                    }
                    withTimeoutOrNull(500L) {
                        while (true) batch.add(kidCandidateOut.receive())
                    }
                    var sent = false
                    var attempt = 0
                    while (!sent && attempt < 3) {
                        // v1.23.59 (RT-D): resilient — the batch flush now
                        // falls back to the HTTPS bridge (atomic candidate
                        // append on the Worker) when the direct arrayUnion
                        // rides a dead channel; a lost candidate write is a
                        // lost ICE pair, and the 2026-11-13 report showed
                        // the kid's 27 relay candidates never making it to
                        // a session whose gRPC channel had died.
                        val res = RealtimeSignaling.addKidCandidatesResilient(sessionId, batch.toList())
                        sent = res.isSuccess
                        if (!sent) {
                            attempt++
                            Log.w(
                                TAG,
                                "candidate batch flush attempt $attempt/3 failed: " +
                                    "${res.exceptionOrNull()?.message}"
                            )
                            if (attempt < 3) delay(2_000L * attempt)
                        }
                    }
                    if (!sent) {
                        Log.e(
                            TAG,
                            "candidate flush failed 3x — carrying ${batch.size} " +
                                "candidates into the next flush"
                        )
                        carried = batch.toList()
                        // Bounded pause so a persistently-offline kid phone
                        // does not hot-loop the carry-retry cycle.
                        delay(5_000L)
                    }
                    batch.clear()
                }
            }

            // v1.25.03 (round-7): THE MIC RETURN WATCHER. v1.24.02's handover
            // (releaseMicForLiveAudio) keeps a camera session's VIDEO alive
            // while a LIVE AUDIO broadcast borrows its microphone - but when
            // that broadcast ended, the session stayed muted FOREVER (the
            // owner's "chobi ase kintu shobdo nai": picture, no sound, until
            // a manual restart). LiveStreamService's audio finally now flags
            // [micReturnRequested] via returnMicAfterLiveAudio(); this
            // watcher answers by rebuilding the session's engine with the
            // microphone re-attached - the exact relay-retry shape (fresh
            // offer on the SAME session doc, which the owner's client has
            // re-answered automatically since v1.14.0) - trading a ~5-15 s
            // video gap for picture AND sound.
            launch {
                while (true) {
                    delay(1_000L)
                    if (!isActive) return@launch
                    if (!micReturnRequested) continue
                    // Consume the request BEFORE settling: a live-audio
                    // successor that claims the mic during the settle clears
                    // the flag again (releaseMicForLiveAudio), and this
                    // watcher must not fire on the stale request.
                    micReturnRequested = false
                    if (!micReleasedForLiveAudio) continue
                    // The live lane's finally released its AudioRecord just
                    // before flagging us; 1.5 s mirrors the handover settle
                    // so the new engine's audio module never fights a
                    // half-closed record.
                    delay(1_500L)
                    if (!isActive) return@launch
                    // Belt-and-braces: a successor LIVE AUDIO stream may
                    // have claimed the mic inside the settle - never rebuild
                    // into a running audio capture.
                    if (com.signal.receiver.live.LiveStreamService
                            .audioStreamActiveNow()
                    ) {
                        continue
                    }
                    if (!micReleasedForLiveAudio) continue
                    val old = currentEngine.get() ?: continue
                    micReleasedForLiveAudio = false
                    val onRelay = old.isRelayForced()
                    val servers = if (onRelay) relayServersNow() else extraIceServers
                    diag(
                        "live audio over - rebuilding the engine with the " +
                            "microphone back (same session, fresh offer)"
                    )
                    runCatching {
                        // Stop the old engine first so its audio module and
                        // EGL release start draining BEFORE the new engine
                        // opens the mic / builds its own context - the same
                        // order the relay retry uses.
                        runCatching { old.stop() }
                        val eng2 = buildEngine(onRelay, servers).also { it.start() }
                        // buildEngine already published itself into
                        // currentEngine; re-feed every owner candidate we
                        // have ever seen so the fresh pc pairs them without
                        // waiting for a re-trickle.
                        ownerCandidatesSeen.forEach { c ->
                            if (applied.add(c)) eng2.onRemoteCandidate(c)
                        }
                    }.onFailure {
                        Log.e(TAG, "mic-return rebuild failed", it)
                        diag(
                            "mic-return rebuild failed: " +
                                (it.message ?: it.javaClass.simpleName)
                        )
                        // The old engine is stopped - this session is dead;
                        // end it honestly instead of streaming to nobody.
                        eScope.launch {
                            runCatching {
                                RealtimeSignaling.setStatusResilient(sessionId, "failed")
                            }
                        }
                        this@coroutineScope.cancel("mic-return rebuild failed")
                    }
                }
            }

            // B) Screen modes: pump accessibility-captured JPEG frames into
            //    the data channel at a steady cadence (delivery is instant;
            //    capture speed is limited only by Android's rate limit).
            //    v1.8.0: KIND_SCREEN_AUDIO streams the SAME frames beside the
            //    voice track — one session, two senses.
            //    v1.22.0: KIND_CONTROL streams the SAME frames — the owner's
            //    eyes while their hand (the injected gestures) works.
            //
            //    v1.17.3 (audit F1) — THE BLACK-REALTIME-SCREEN FIX, kid
            //    side. The pump used to swallow capture failures FOREVER:
            //    when the accessibility takeScreenshot API dies mid-session
            //    (service killed by the ROM, display stuck in a bad state)
            //    the session stayed CONNECTED while streaming NOTHING — the
            //    owner watched a black rectangle until the 10-min cap. The
            //    Firestore screen stream has had a 5-streak guard since
            //    v1.6.0 (LiveStreamService.streamScreen); this pump never
            //    got one. Same rule here: 5 consecutive failed captures
            //    (each already internally retried by ScreenshotService)
            //    means capture is genuinely dead -> tell the owner over the
            //    data channel, write the honest failure into the session
            //    doc, and end the session.
            if (kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO || kind == KIND_CONTROL) {
                // F) Round 2 fix (rtservice#4), v1.25.03 (round-7) ADAPTIVE:
                //    the SCTP-OPEN watchdog. The pump below waits for the
                //    data channel with NO deadline: a pc that reaches
                //    CONNECTED while the channel never opens (a DTLS/SCTP
                //    negotiation glitch) hung the session forever (see
                //    RT_DC_OPEN_TIMEOUT_MS) with the mic + CPU lock held and
                //    the owner watching a black screen. One honest window
                //    per engine: the channel must open within the timeout of
                //    THAT engine's CONNECTED; a relay-retry / mic-return
                //    rebuild resets everConnected, so the replacement engine
                //    re-arms its own window.
                //
                //    ROUND-7: the window is no longer a flat kill. When it
                //    expires, one getStats snapshot pair (RtDcOpenDecision)
                //    decides whether the DTLS handshake is STILL MOVING
                //    (dtls "connecting", or bytes arriving on the selected
                //    pair) - the slow BD-NAT relay sessions 1.23.99 waited
                //    out and eventually delivered (the owner's "realtime is
                //    not like before") - and each yes buys one
                //    RT_DC_OPEN_EXTEND_SLICE_MS slice up to
                //    RT_DC_OPEN_EXTEND_CAP_MS. A stalled link (frozen bytes,
                //    dtls "new"/"failed"/"closed", or the DTLS-done-but-
                //    channel-dead glitch this watchdog was built for) still
                //    ends honestly at its current deadline.
                launch {
                    var sawConnected = false
                    var connectedSince = 0L
                    // v1.25.03 (round-7): the adaptive deadline + its two
                    // progress snapshots (the poll cadence below keeps them
                    // ~5 s apart near the deadline).
                    var deadlineMs = Realtime.RT_DC_OPEN_TIMEOUT_MS
                    var lastPollAt = 0L
                    var snapOld: RtDcOpenDecision.Snapshot? = null
                    var snapNew: RtDcOpenDecision.Snapshot? = null
                    while (true) {
                        delay(500L)
                        if (!isActive) return@launch
                        val connectedNow = everConnected.get()
                        if (connectedNow && !sawConnected) {
                            sawConnected = true
                            connectedSince = SystemClock.elapsedRealtime()
                            // Fresh engine (first connect, relay-retry or
                            // mic-return rebuild): a fresh base window and
                            // fresh snapshots - the previous engine's cached
                            // DTLS/bytes belong to a dead pc.
                            deadlineMs = Realtime.RT_DC_OPEN_TIMEOUT_MS
                            lastPollAt = 0L
                            snapOld = null
                            snapNew = null
                        } else if (!connectedNow) {
                            // A relay-retry / mic-return rebuild reset
                            // everConnected - re-arm on the replacement
                            // engine's connect.
                            sawConnected = false
                        }
                        if (!sawConnected) continue
                        val eng = currentEngine.get() ?: continue
                        if (eng.isDataChannelOpen()) return@launch
                        val elapsed = SystemClock.elapsedRealtime() - connectedSince
                        // Progress sampling: one cached getStats round every
                        // 5 s once the deadline is within reach, so the
                        // decision at expiry always has two samples ~5 s
                        // apart (the async callback lands within a tick or
                        // two; readDcProgress returns the last landed cache).
                        if (elapsed >= deadlineMs - 10_000L &&
                            SystemClock.elapsedRealtime() - lastPollAt >= 5_000L
                        ) {
                            lastPollAt = SystemClock.elapsedRealtime()
                            snapOld = snapNew
                            snapNew = eng.readDcProgress()
                            eng.pollDcProgress()
                        }
                        if (elapsed < deadlineMs) continue
                        val nowSnap = eng.readDcProgress()
                        if (deadlineMs < Realtime.RT_DC_OPEN_EXTEND_CAP_MS &&
                            RtDcOpenDecision.shouldExtend(snapOld ?: nowSnap, nowSnap)
                        ) {
                            val from = deadlineMs
                            deadlineMs = minOf(
                                deadlineMs + Realtime.RT_DC_OPEN_EXTEND_SLICE_MS,
                                Realtime.RT_DC_OPEN_EXTEND_CAP_MS,
                            )
                            snapOld = snapNew
                            snapNew = nowSnap
                            diag(
                                "data channel still closed at ${from / 1000} s but the " +
                                    "handshake is still moving (dtls=${nowSnap.dtlsState}) " +
                                    "- waiting to ${deadlineMs / 1000} s like 1.23.99 did"
                            )
                            continue
                        }
                        diag(
                            "the link connected but its data channel never opened " +
                                "within ${deadlineMs / 1000} s (dtls=${nowSnap.dtlsState}) " +
                                "- ending instead of streaming to nobody"
                        )
                        currentEngine.get()?.sendScreenCaptureError(
                            "data channel never opened"
                        )
                        eScope.launch {
                            runCatching {
                                RealtimeSignaling.setStatusResilient(sessionId, "failed")
                            }
                        }
                        this@coroutineScope.cancel("data channel never opened")
                        return@launch
                    }
                }
                launch {
                    // v1.20.3: wait until the WebRTC connection is LIVE and
                    // the DataChannel is OPEN before taking any screenshots —
                    // capturing during the SDP/ICE handshake only discarded
                    // frames and tripped Android's takeScreenshot rate limit
                    // before the owner could see a single frame.
                    while (isActive && (!everConnected.get() ||
                        currentEngine.get()?.isDataChannelOpen() != true)
                    ) {
                        delay(150L)
                    }
                    var consecutiveHardFailures = 0
                    var rateLimitStreak = 0
                    // v1.23.45 (audit R-5): UPLINK TELEMETRY. Camera
                    // sessions get sent/dropped/bytes stats for free from
                    // WebRTC (the owner reads them through its net monitor);
                    // this data-channel pump reported NOTHING — a frozen
                    // owner feed could not tell "the kid's uplink died"
                    // (frames stopped LEAVING the kid) from "my downlink
                    // died" (frames left but never arrived). The counters
                    // below ride kidDiag every [Realtime.RT_UPLINK_DIAG_MS]
                    // so the owner's session autopsy names the right half
                    // of the link.
                    var framesSent = 0L
                    var framesDropped = 0L
                    var bytesSent = 0L
                    var lastUplinkDiagAt = SystemClock.elapsedRealtime()
                    // v1.23.86 (the control HD feed round): the CONTROL
                    // session's adaptive frame profile. The watch kinds
                    // stay pinned to the 720 px profile below; control
                    // starts at HD (1080 px / 96 KB / 700 ms) and steps
                    // itself down to the SD profile when the link drops
                    // frames under the bigger payload, then back up when
                    // the link proves itself clean — the owner READS text
                    // off this feed, so the sharp profile is the default,
                    // not a luxury.
                    var controlHd = kind == KIND_CONTROL
                    var controlSdCleanStreak = 0
                    val controlOutcomes = ArrayDeque<Boolean>()
                    val controlDimPx = Realtime.RT_CONTROL_HD_MAX_DIM_PX
                    val controlRawBytes = Realtime.RT_CONTROL_HD_MAX_RAW_BYTES
                    val controlIntervalMs = Realtime.RT_CONTROL_HD_FRAME_INTERVAL_MS
                    while (isActive) {
                        val engNow = currentEngine.get()
                        if (engNow == null || !engNow.isDataChannelOpen()) {
                            delay(200L)
                            continue
                        }
                        val hdNow = kind == KIND_CONTROL && controlHd
                        val dimPx = if (hdNow) controlDimPx else Realtime.RT_SCREEN_MAX_DIM_PX
                        val rawBytes = if (hdNow) controlRawBytes else Realtime.RT_SCREEN_MAX_RAW_BYTES
                        val intervalMs = if (hdNow) controlIntervalMs else Realtime.RT_SCREEN_FRAME_INTERVAL_MS
                        val started = SystemClock.elapsedRealtime()
                        val (bytes, errCode) = withTimeoutOrNull(8_000L) {
                            captureScreenFrameWithCode(dimPx, rawBytes)
                        } ?: (null to -1)
                        if (bytes != null && bytes.isNotEmpty()) {
                            consecutiveHardFailures = 0
                            rateLimitStreak = 0
                            // v1.23.45 (R-5): sendFrame's Boolean is now
                            // consumed — false = the channel is backed up
                            // (MAX_BUFFERED_BYTES) and the frame was DROPPED
                            // to keep the stream live (see sendFrame). The
                            // drop count is the "slow uplink" tell.
                            val sentOk = engNow.sendFrame(bytes)
                            if (sentOk) {
                                framesSent++
                                bytesSent += bytes.size
                            } else {
                                framesDropped++
                            }
                            // v1.23.86: the CONTROL ladder's judge. A drop is
                            // SCTP backpressure — the link cannot drain the
                            // current profile's bytes fast enough. Three
                            // drops inside the last 12 sends steps the
                            // profile down; at SD, 12 clean sends in a row
                            // step it back up. The watch kinds never take
                            // this path (controlOutcomes stays empty).
                            if (kind == KIND_CONTROL) {
                                controlOutcomes.addLast(sentOk)
                                if (controlOutcomes.size > Realtime.RT_CONTROL_HD_WINDOW_SENDS) {
                                    controlOutcomes.removeFirst()
                                }
                                if (controlHd) {
                                    val drops = controlOutcomes.count { !it }
                                    if (drops >= Realtime.RT_CONTROL_HD_DEMOTE_DROPS) {
                                        controlHd = false
                                        controlSdCleanStreak = 0
                                        controlOutcomes.clear()
                                        diag(
                                            "control feed: link dropped $drops HD frames " +
                                                "— stepping down to the 720 px profile " +
                                                "(recovers automatically)"
                                        )
                                    }
                                } else {
                                    if (sentOk) {
                                        controlSdCleanStreak++
                                        if (controlSdCleanStreak >=
                                            Realtime.RT_CONTROL_HD_PROMOTE_CLEAN
                                        ) {
                                            controlHd = true
                                            controlSdCleanStreak = 0
                                            controlOutcomes.clear()
                                            diag(
                                                "control feed: link clean for " +
                                                    "${Realtime.RT_CONTROL_HD_PROMOTE_CLEAN} frames " +
                                                    "— back to the sharp 1080 px profile"
                                            )
                                        }
                                    } else {
                                        controlSdCleanStreak = 0
                                    }
                                }
                            }
                            val nowMs = SystemClock.elapsedRealtime()
                            if (nowMs - lastUplinkDiagAt >= Realtime.RT_UPLINK_DIAG_MS) {
                                lastUplinkDiagAt = nowMs
                                diag(
                                    "uplink: $framesSent frames sent (" +
                                        (bytesSent / 1024) + " KB), $framesDropped dropped" +
                                        if (kind == KIND_CONTROL) {
                                            " (" + (if (controlHd) "1080 px" else "720 px") + ")"
                                        } else if (framesDropped > 0) {
                                            " (slow link backpressure)"
                                        } else ""
                                )
                            }
                            val spent = SystemClock.elapsedRealtime() - started
                            val waitMs =
                                (intervalMs - spent).coerceAtLeast(180L)
                            // v1.22.1: the idle wait is INTERRUPTIBLE — a
                            // completed control gesture kicks the pump so
                            // the next frame shows the result of the owner's
                            // action sooner.
                            //
                            // v1.23.15 (line-by-line re-audit): the kick used
                            // to be a TIMING NO-OP. The old code delayed the
                            // kicked capture back out to the FULL 550 ms
                            // cadence (`if (sincePrev < INTERVAL) delay(
                            // INTERVAL - sincePrev)`) — the exact moment the
                            // plain wait would have fired anyway — so the
                            // v1.22.1 promise ("the result of their tap on
                            // the very next frame instead of up to a full
                            // cadence later") was never actually delivered.
                            // Now the kicked capture waits only the RATE-SAFE
                            // floor ([Realtime.RT_SCREEN_KICK_MIN_GAP_MS],
                            // 400 ms — matching ScreenshotService's capture
                            // gate): a kick arriving early in the wait
                            // advances the next frame by up to ~150 ms, and
                            // the floor keeps the gap clear of Android's
                            // takeScreenshot interval limit, so the early
                            // frame never costs the pump a code-3 failure.
                            val kicked = withTimeoutOrNull(waitMs) {
                                controlFrameKick.receive()
                            } != null
                            if (kicked) {
                                val sincePrev = SystemClock.elapsedRealtime() - started
                                if (sincePrev < Realtime.RT_SCREEN_KICK_MIN_GAP_MS) {
                                    delay(Realtime.RT_SCREEN_KICK_MIN_GAP_MS - sincePrev)
                                }
                            }
                        } else if (errCode == 3) {
                            // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT (3):
                            // Android rate-limited this tick because the previous
                            // shot was < ~1 s ago. Back off 650 ms so the window
                            // clears immediately, and do NOT count rate-limit
                            // ticks as a dead AccessibilityService unless 25 in a
                            // row fail (~16 s of zero frames).
                            rateLimitStreak++
                            if (rateLimitStreak >= 25) {
                                consecutiveHardFailures = 5
                            }
                            if (consecutiveHardFailures < 5) {
                                delay(650L)
                                continue
                            }
                        } else {
                            consecutiveHardFailures++
                            if (consecutiveHardFailures < 5) {
                                // Give the display / accessibility service 900 ms
                                // to settle before the next attempt.
                                delay(900L)
                                continue
                            }
                        }
                        if (consecutiveHardFailures >= 5) {
                            Log.w(
                                TAG,
                                "screen capture failed $consecutiveHardFailures times in a " +
                                    "row — ending realtime session"
                            )
                            diag(
                                "screen capture failed 5x in a row — the " +
                                    "accessibility screenshot API stopped delivering " +
                                    "frames on this phone"
                            )
                            currentEngine.get()?.sendScreenCaptureError(
                                "accessibility capture failed repeatedly"
                            )
                            eScope.launch {
                                runCatching {
                                    RealtimeSignaling.setStatusResilient(sessionId, "failed")
                                }
                            }
                            this@coroutineScope.cancel("screen capture failed")
                            return@launch
                        }
                    }
                }
            }

            // C) Answer watchdog (v1.21.10 audit C — GENERATIONAL). The old
            //    single-shot check ("did ANY answer ever arrive?") went blind
            //    exactly when the relay retry needed it most: an owner answer
            //    for offer #1 landing in the swap window (claimRelayRetry ->
            //    currentEngine.set(eng2), 1-10 ms) was consumed by the DYING
            //    engine (REE-guarded no-op) yet still satisfied the check —
            //    if the owner's answer for offer #2 never came (its 25 s
            //    deadline expired mid-race), the session hung on "connecting"
            //    until the 10-min cap with mic/camera hot.
            //    Per-engine truth: the CURRENT engine must be the one that
            //    received an answer, within RT_ANSWER_TIMEOUT_MS of ITS OWN
            //    offer (offerPublishedAt is zeroed on every swap, so a
            //    mid-build engine is never judged against its predecessor's
            //    clock).
            //
            //    v1.23.34 — no more SILENT failure + one LAST-CHANCE read.
            //    This used to be the only terminal write with NO kidDiag
            //    line, so the owner's report showed kidDiag frozen at its
            //    first ("turn: available") line and blamed the network while
            //    the real cause was a stalled cloud link on one of the two
            //    phones. Now: (a) one final deadline-bounded doc read — if
            //    the owner's answer IS on the doc (our listener AND every
            //    poll were starved by the stall), consume it through the
            //    normal idempotent path and let the session LIVE instead of
            //    failing a session that was about to connect; (b) if it
            //    truly is not there, write the honest diag line first so
            //    the owner's failure report names the real situation.
            launch {
                // v1.23.34: bounded post-expiry grace — how many extra 1 s
                // rounds the watchdog grants after the 40 s budget expires
                // (last-chance reads + slow owner writes), before the honest
                // terminal. Keeps the session BOUNDED: the grace can never
                // turn a dead owner into an endless "connecting".
                var expiryRounds = 0
                while (isActive) {
                    delay(1_000L)
                    val eng = currentEngine.get() ?: continue
                    val offeredAt = offerPublishedAt.get()
                    if (offeredAt <= 0L) continue
                    if (answeredEngine.get() === eng) continue
                    if (everConnected.get()) continue
                    if (SystemClock.elapsedRealtime() - offeredAt <
                        Realtime.RT_ANSWER_TIMEOUT_MS
                    ) continue
                    if (expiryRounds >= 5) {
                        // (b) honest terminal: the budget AND the grace are
                        // spent and no answer was ever applied.
                        diag(
                            "no answer read from the session doc within " +
                                (Realtime.RT_ANSWER_TIMEOUT_MS / 1000) + " s of publishing " +
                                "the offer — either the owner phone has not answered " +
                                "or this phone's cloud connection is stalled"
                        )
                        // v1.23.40 (reason-race fix, port of the unshipped
                        // v1.23.33 post-mortem): fire-and-forget the terminal
                        // status on eScope, THEN cancel — the old awaited
                        // setStatus let our OWN locally-echoed "failed"
                        // snapshot arrive mid-await, and
                        // consumeSessionSnapshot's
                        // cancel("session ended by status") beat THIS cancel,
                        // so the owner's report showed the false "the owner's
                        // app stopped the session" instead of the honest
                        // answer timeout. Same pattern the camera-error path
                        // has used since v1.17.0.
                        eScope.launch {
                            runCatching { RealtimeSignaling.setStatusResilient(sessionId, "failed") }
                        }
                        this@coroutineScope.cancel("no answer from owner (current engine)")
                        return@launch
                    }
                    expiryRounds++
                    // (a) last-chance read: the answer may have landed while
                    // every delivery path here was stalled. The consume is
                    // fully idempotent — an answer is applied (the next
                    // tick's answeredEngine check retires this watchdog), a
                    // terminal owner status tears the session down through
                    // the normal path, anything else is a no-op.
                    val lastChance = runCatching {
                        RealtimeSignaling.readSessionResilient(sessionId, timeoutMs = 5_000L)
                    }.getOrNull() ?: continue
                    if (lastChance.answerSdp != null &&
                        lastAppliedAnswer.get() != lastChance.answerSdp
                    ) {
                        Log.i(
                            TAG,
                            "answer watchdog: answer found on the doc at the " +
                                "last moment — applying instead of failing"
                        )
                        diag(
                            "answer arrived late (cloud link had stalled) — " +
                                "negotiating ICE now"
                        )
                    }
                    consumeSessionSnapshot(lastChance)
                }
            }

            // E) v1.17.2 PROACTIVE RELAY RETRY. The 2026-10-19 14:12 failure
            //    (owner 4G, kid WiFi — "network is blocking" while kid
            //    relay=6 AND owner relay=6): attempt 1 had healthy TURN
            //    allocations on BOTH sides, but every direct pair was
            //    silently dropped by the kid's router, and libwebrtc only
            //    declares ICE FAILED after every doomed direct pair has
            //    burned its full retransmit budget — 20-40+ s, LONGER than
            //    the owner's 25 s connect deadline. The relay-only retry
            //    (built for exactly this case) never got the chance: the
            //    owner wrote status=failed first and tore the session down
            //    while attempt 1 was still "checking" (proof in the failure
            //    diag: kidDiag stuck at the initial "turn: available" line,
            //    relay count stayed 6 — attempt-2 candidates never existed).
            //    Fix: stop WAITING for the FAILED verdict. 15 s after the
            //    answer is applied with no connection and relay possible,
            //    start attempt 2 NOW: the retry offer reaches the owner at
            //    ~16-17 s — inside its 25 s window, which re-arms on the
            //    rebuild — and relay-only ICE connects in ~1-3 s with the
            //    credentials already cached.
            launch {
                while (isActive && answerAppliedAt.get() == 0L) delay(500)
                delay(Realtime.RT_DIRECT_GIVEUP_MS)
                if (!isActive || everConnected.get() || relayRetried.get()) return@launch
                val servers = relayServersNow()
                if (!canRelayNow(servers) || !claimRelayRetry()) return@launch
                // Connected during the claim instant — leave the working
                // direct session alone (the spent claim only affects this
                // session, which is already live).
                if (everConnected.get()) return@launch
                val dead = currentEngine.get()
                Log.i(
                    TAG,
                    "no connection " + (Realtime.RT_DIRECT_GIVEUP_MS / 1000) +
                        " s after answer — proactive relay-only retry"
                )
                diag(
                    "attempt 1 still not connected " +
                        (Realtime.RT_DIRECT_GIVEUP_MS / 1000) +
                        " s after the answer — the direct path is being blocked; " +
                        "starting the relay-only retry early"
                )
                if (dead != null) runCatching { dead.stop() }
                diag("attempt 2 started: relay-only engine (turn.cloudflare.com candidates only)")
                if (ownTurnJson == null) {
                    TurnCredentials.seedFromShared(applicationContext, ownerIceJson.get())
                }
                // v1.20.3: clear applied candidates + re-feed already-seen
                // owner candidates so the proactive relay-only engine gets them.
                applied.clear()
                // v1.23.77 (deep-audit B-8): this proactive-retry build is
                // the FAILED-callback twin's unguarded sibling — the twin
                // (the "failed" relay-retry branch above) got its
                // runCatching in v1.23.69 because buildEngine constructs a
                // WHOLE RealtimeEngine (EglBase.create() throws exactly
                // when the dying attempt-1 engine's own EGL release is
                // still in flight). Here any throw escaped into the
                // session coroutine as an unexplained crash that also
                // skipped the honest "attempt 2 could not build" verdict.
                // Same guard + same honest diag shape the twin has.
                runCatching {
                    val eng2 = buildEngine(true, servers).also { it.start() }
                    currentEngine.set(eng2)
                    ownerCandidatesSeen.forEach { c ->
                        if (applied.add(c)) eng2.onRemoteCandidate(c)
                    }
                }.onFailure {
                    Log.e(TAG, "proactive relay-only retry build failed", it)
                    diag(
                        "attempt 2 (relay-only) could not build: " +
                            (it.message ?: it.javaClass.simpleName)
                    )
                    eScope.launch {
                        runCatching { RealtimeSignaling.setStatusResilient(sessionId, "failed") }
                    }
                }
            }

            // D) v1.23.53 (RT-B): LINK-AWARE ORPHAN GUARD — the replacement
            //    for the hard 10-minute cap. The cap ended sessions the
            //    owner was actively watching ("10 minute por automatic off
            //    hoye jay" — the top field complaint); the guard ends a
            //    session only when the pc has been down continuously for
            //    RT_ORPHAN_GRACE_MS (3 min — nothing that could still heal
            //    or rebuild is cut) or when a never-connected session
            //    outlives its belt. Everything else — STOP, terminal
            //    statuses, the answer watchdog — ends sessions exactly as
            //    before; this is only the bound that used to be "10 min,
            //    always".
            launch {
                while (true) {
                    delay(30_000L)
                    when (orphanGuard.tick()) {
                        "link_dead" -> {
                            diag(
                                "direct link stayed dead for " +
                                    (Realtime.RT_ORPHAN_GRACE_MS / 1000) +
                                    " s — ending instead of streaming to nobody"
                            )
                            this@coroutineScope.cancel("link dead too long (orphan guard)")
                            return@launch
                        }
                        "never_connected" -> {
                            this@coroutineScope.cancel("never connected (orphan belt)")
                            return@launch
                        }
                    }
                }
            }

            // D2) v1.23.53 (RT-B): POWER RENEWER — with no time cap, the
            //     once-per-session 11-minute wake/wifi windows would expire
            //     under a long stream and the ROM would doze the process
            //     mid-session (the exact LV-2 failure class). Re-take the
            //     CPU window + push the Wi-Fi release forward every
            //     RT_LOCK_RENEW_MS (4 min) while THIS session lives. Dies
            //     with the session scope; the caller's finally releases
            //     both locks; a crashed process still loses each lock
            //     within one RT_LOCK_WINDOW_MS on its own.
            launch {
                while (true) {
                    delay(Realtime.RT_LOCK_RENEW_MS)
                    renewPowerWindows()
                }
            }

            // v1.14.0 FIX: hold THIS coroutine inside the try until the
            // session scope is cancelled (STOP / failure / cap), so the
            // finally below runs at SESSION END — the moment the v1.11.0
            // comment always described. The v1.11.0 shape wrapped only
            // start() (non-suspending), so its finally executed immediately
            // after start() returned and raced the executor: depending on
            // thread timing the engine could be stopped at birth. Live
            // streams never had this because their try wraps real
            // suspending loops. awaitCancellation() makes the intent
            // explicit and provable.
            awaitCancellation()
        } catch (ce: CancellationException) {
            // v1.23.6 (SESSION AUTOPSY): the cancel REASON rides the
            // CancellationException — catch it BEFORE the finally so the
            // terminal write below carries it as stopReason (the old code
            // only logged it up in onStartCommand's catch, after this
            // finally had already written a causeless "stop" and deleted
            // the doc). Rethrow: the caller's catch still logs it and the
            // sessionJob finally still retires the shared fields.
            endReason.compareAndSet(null, friendlyEndReason(ce.message))
            throw ce
        } finally {
            // v1.11.0: stop OUR engine through a live reference — the shared
            // `engine` field may already point to a NEWER session's engine.
            // v1.14.0: stop the LATEST engine of THIS session (engine2 if
            // the relay retry swapped it in).
            runCatching { currentEngine.get()?.stop() }
            // v1.21.3: tell the OWNER this session is over BEFORE deleting
            // the doc. Most end paths already write a terminal status
            // ("failed" from a watchdog / camera error, "stop" from the
            // owner's own STOP button), but two did NOT: the 10-minute
            // safety cap and a replacement by a NEWER session signal — the
            // doc was simply deleted, the owner's observer went silent on a
            // vanished doc, and the live card hung on "live" until the dead
            // PeerConnection finally surfaced FAILED (~25 s of "why is it
            // still connecting/blank"). A best-effort "stop" write fixes
            // both; overwriting an earlier "failed" is harmless (the owner
            // reacts to the FIRST terminal snapshot it sees) and the write
            // failing (doc already gone / offline) is already handled by
            // the delete below's best-effort nature.
            // v1.23.6: the write now carries the WHY (endReason — captured
            // by the catch above) so the owner's "The other phone ended the
            // session." finally names the actual cause instead of a mystery.
            //
            // v1.23.32 (audit H-07): both cleanup writes are SUSPENDING
            // calls in the finally of a coroutine that just got CANCELLED
            // (STOP signal / 10-min cap / takeover). A suspend call in a
            // cancelled coroutine throws CancellationException at its first
            // suspension point — the old plain runCatching swallowed that
            // exception as a "failed write", so on the cancel path the
            // terminal "stop" never reached the owner and the session doc
            // lived on in /rt_sessions forever. NonCancellable lets the
            // cleanup actually run to completion.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { RealtimeSignaling.endSessionResilient(sessionId, "stop", endReason.get()) }
                // v1.23.45 (audit R-3): ONE BEAT between the terminal write
                // and the delete. The owner's snapshot listener can coalesce
                // a rapid write-then-delete into a single "vanished" event —
                // the terminal snapshot (status + stopReason) never arrived,
                // and the owner's live card hung until its pc-level
                // watchdogs. Holding the doc for
                // [Realtime.RT_TERMINAL_SNAPSHOT_GRACE_MS] lets the terminal
                // snapshot deliver first; the owner's poll-side tri-state
                // belt (RealtimeClient, same audit item) covers the listener
                // that still misses it. NonCancellable context — the delay
                // completes even though this coroutine was cancelled (the
                // whole block exists precisely to run post-cancel).
                kotlinx.coroutines.delay(Realtime.RT_TERMINAL_SNAPSHOT_GRACE_MS)
                // v1.17.4: the session doc's job is done — delete it instead of
                // leaving SDP + candidate arrays + diag text in /rt_sessions
                // forever (they are dead weight nobody reads again, and they
                // accumulated one doc per realtime session since v1.7.0). The
                // owner's observer treats a vanished doc as a no-op; a deletion
                // failure is only logged (a leftover doc is harmless).
                runCatching { RealtimeSignaling.deleteSession(sessionId) }
                    .onFailure { Log.w(TAG, "session doc cleanup failed: ${it.message}") }
            }

            // =============================================================
            // v1.22.0 CONTROL teardown: end the display-hold session — take
            // the display back off the moment the control session ends
            // (when THIS session lit it), the v1.21.8 treatment at session
            // length. OWNERSHIP CHECK FIRST: a newer control session that
            // took the service over has its own wake live — releasing the
            // shared lock / clearing the shared flag here would darken ITS
            // display mid-session.
            // =============================================================
            if (kind == KIND_CONTROL) {
                // v1.22.14 (audit A2): OWNERSHIP CHECK widened. The old
                // check only released when WE still owned the service — but
                // when a NON-control session (rt_camera, rt_audio, …) took
                // over, the skip branch left the display wake lock held and
                // DimWakeActivity up even though NOTHING controlled the
                // screen anymore. The takeover session only reuses/releases
                // the lock when IT is a control session — so we release
                // whenever the new owner is not.
                // Round 2 fix (rtservice#5): newOwnerIsControl joins the id
                // check INSIDE the monitor (and the successor's
                // onStartCommand now writes the id+kind pair under the same
                // monitor — see there). The old outside read could pair a
                // NEW session's id with THIS session's own stale control
                // kind across the successor's two volatile writes: the check
                // then read "a newer CONTROL session owns the lock", the
                // release was skipped, and the retiring session leaked its
                // SCREEN wake lock + DimWakeActivity for up to one window.
                // Audit round (high, rtservice#10): the ownership check now
                // runs INSIDE the same [controlLockGuard] critical section as
                // the release. The old check-then-act read currentSessionId
                // OUTSIDE any lock: an old control session's finally could
                // read a still-matching id, then lose the CPU while a NEW
                // control session started (fresh id, controlDimAwake=true, a
                // fresh controlDimWakeLock taken under this same guard), and
                // only THEN continue — clearing the NEW session's
                // controlDimAwake flag and releasing + nulling the NEW
                // session's lock. The D2 renewer can never re-take a nulled
                // field, so the display died mid-drive and injected gestures
                // fell blind (the B-7 fix made the release atomic but left
                // the CHECK outside). With the check under the guard there
                // are exactly two interleavings: the new session's
                // currentSessionId write already happened (check fails,
                // nothing is touched) or it has not (no new session exists
                // yet, so releasing the OLD lock is correct and the new
                // session's takeControlDisplayLock runs under this same
                // guard right after).
                val shouldRelease = synchronized(controlLockGuard) {
                    val newOwnerIsControl = runningKind == KIND_CONTROL
                    val mine = currentSessionId == sessionId || !newOwnerIsControl
                    if (mine) {
                        controlDimAwake.value = false
                        // v1.23.77 (deep-audit B-7): the release rides the same
                        // monitor as the taker — it can no longer interleave
                        // mid-take and orphan a freshly-acquired lock.
                        runCatching { controlDimWakeLock?.takeIf { it.isHeld }?.release() }
                        controlDimWakeLock = null
                    }
                    mine
                }
                if (shouldRelease) {
                    // v1.23.64: the dim CHOICE resets with the session —
                    // the next session starts at the owner-ruled normal
                    // brightness, never inheriting this one's DIM.
                    controlDisplayDim.value = false
                    // v1.23.27: no control session owns the phone anymore —
                    // the keyguard recorder may listen to real fingers again.
                    // v1.23.33 (audit M-38): GRACE — the last injected tap's
                    // VIEW_CLICKED can still be ~100-300 ms behind in the
                    // a11y pipeline; clearing the flag NOW let that event
                    // through as a "real" one and planted a fake trail in
                    // the store. The flag clears after the pipeline drains
                    // (unless a NEW control session took over meanwhile).
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        if (runningKind != KIND_CONTROL) {
                            UnlockRecorder.controlSessionActive = false
                        }
                    }, CONTROL_FLAG_GRACE_MS)
                    if (controlWokeIt) {
                        // Only when THIS session lit the display — never when
                        // the kid was actively using the phone.
                        ScreenshotService.requestLockScreen()
                    }
                    Log.i(
                        TAG,
                        "control session ended — display locked back off " +
                            "(wokeIt=$controlWokeIt, superseded=${currentSessionId != sessionId})"
                    )
                } else {
                    Log.i(
                        TAG,
                        "control teardown skipped — a newer CONTROL session " +
                            "owns the dim lock and is reusing it"
                    )
                }
            }
        }
    }

    /**
     * One accessibility-captured screen frame (JPEG bytes or null) +
     * errorCode. v1.23.86: the capture profile is the CALLER'S — the
     * control session's adaptive HD/SD ladder picks it per frame; the
     * watch kinds keep the defaults.
     */
    private suspend fun captureScreenFrameWithCode(
        maxDimPx: Int = Realtime.RT_SCREEN_MAX_DIM_PX,
        maxRawBytes: Int = Realtime.RT_SCREEN_MAX_RAW_BYTES,
    ): Pair<ByteArray?, Int> =
        suspendCancellableCoroutine { cont ->
            val queued = runCatching {
                ScreenshotService.requestLiveFrameWithCode(
                    maxDimPx,
                    maxRawBytes,
                ) { bytes, errCode ->
                    if (cont.isActive) {
                        runCatching { cont.resumeWith(Result.success(bytes to errCode)) }
                    }
                }
            }.getOrDefault(false)
            if (!queued && cont.isActive) {
                runCatching { cont.resumeWith(Result.success(null to -1)) }
            }
        }

    /**
     * v1.23.31 AUTO-UNLOCK BRIGHTEN — the "screen comes back from black"
     * half of the owner's wish, kept as the LIGHT side of the v1.23.64
     * brightness pair: after an unlock trail replayed (or any time the
     * owner pressed DIM), the display returns to NORMAL brightness — the
     * feed (and anyone standing there) sees the usual phone.
     *
     * v1.23.64: the DimWakeActivity now stays up for the whole session
     * (it is the turnScreenOn layer, not the dimmer), so brightening no
     * longer finishes it — the activity watches [controlDisplayDim] and
     * swaps its own brightness override the moment this flips it false.
     * The lock is swapped (dim out, bright in) through the shared taker
     * so the D2 renewer keeps BRIGHT windows alive too.
     *
     * @return false when no CONTROL session is running (the honest
     *         no_control_session ack the owner sees).
     */
    fun brightenControlDisplay(): Boolean {
        // Round 2 fix (rtservice#6): check-and-take under the control lock's
        // monitor, with a liveness test that survives the teardown window.
        // The old bare `runningKind != KIND_CONTROL` check raced the control
        // teardown (this runs on the a11y thread, the teardown on the IO
        // coroutine): runningKind only retires in the caller's finally, so
        // a bright/dim command processed in that window took a FRESH
        // SCREEN_BRIGHT wake lock over a session whose teardown had just
        // released the old one — nobody owned the new lock and the display
        // was forced lit for up to RT_LOCK_WINDOW_MS. controlDimAwake is
        // cleared by the teardown INSIDE this same monitor, so
        // `runningKind == CONTROL && controlDimAwake` under the guard is a
        // truthful "a control session still owns the display" test.
        synchronized(controlLockGuard) {
            if (runningKind != KIND_CONTROL || !controlDimAwake.value) return false
            // 1. tell the live DimWakeActivity to drop the near-black
            //    override (it collects controlDisplayDim).
            controlDisplayDim.value = false
            // 2. dim lock out, bright lock in (v1.23.53 RT-B: through the
            //    shared taker so the D2 renewer keeps BRIGHT windows alive
            //    past the old 10.5-min boundary too).
            runCatching {
                controlDisplayBright = true
                takeControlDisplayLock()
            }.onFailure { Log.w(TAG, "control bright wake lock failed: ${it.message}") }
        }
        Log.i(TAG, "control display BRIGHTENED — back to normal brightness")
        return true
    }

    /**
     * v1.23.64 — the DIM side of the pair: the owner's own stealth
     * button ("ami chaile alo kome jabe button chaple"). Takes the live
     * control session's display from its normal brightness down to the
     * near-black stealth treatment (the DimWakeActivity's
     * BRIGHTNESS_OVERRIDE_OFF + the SCREEN_DIM lock), exactly the
     * pre-v1.23.64 session default. [brightenControlDisplay] is the way
     * back; ending the session also resets it. All capture + gesture
     * injection keep working under the dim — the owner's feed is
     * unaffected (frames keep streaming; only the panel goes dark).
     *
     * @return false when no CONTROL session is running (the honest
     *         no_control_session ack the owner sees).
     */
    fun dimControlDisplay(): Boolean {
        // Round 2 fix (rtservice#6): the brighten twin — same guarded
        // check-and-take, same teardown race (see brightenControlDisplay).
        synchronized(controlLockGuard) {
            if (runningKind != KIND_CONTROL || !controlDimAwake.value) return false
            // 1. tell the live DimWakeActivity to hold near-zero (it
            //    collects controlDisplayDim).
            controlDisplayDim.value = true
            // 2. bright lock out, dim lock in — the same shared taker.
            runCatching {
                controlDisplayBright = false
                takeControlDisplayLock()
            }.onFailure { Log.w(TAG, "control dim wake lock failed: ${it.message}") }
        }
        Log.i(TAG, "control display DIMMED — owner-requested stealth")
        return true
    }

    /**
     * v1.23.6 (SESSION AUTOPSY): translate a raw scope-cancel reason into
     * the human sentence written to the session doc's stopReason — the
     * owner's screen shows it verbatim after "The other phone ended the
     * session.", so "keno hoylo" is answered in one glance. Unknown reasons
     * pass through unchanged (still more honest than silence); null stays
     * null so [RealtimeSignaling.endSession] writes the status only — the
     * owner-side fallback text then names the "no reason recorded" case
     * (an OLD kid app that never wrote one).
     */
    private fun friendlyEndReason(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return when {
            // v1.23.53 (RT-B): old KIDS still write this (their builds carry
            // the retired 10-minute cap) — keep translating it so a mixed
            // version pair never shows a raw reason string.
            raw == "session cap reached" ->
                "the 10-minute safety cap ended the session (update this " +
                    "phone's app — newer versions have no time cap)"
            // v1.23.53 (RT-B): the new kid-side bounds — verdicts of the
            // link-aware orphan guard that replaced the cap.
            raw == "link dead too long (orphan guard)" ->
                "the direct link stayed dead for " +
                    (Realtime.RT_ORPHAN_GRACE_MS / 1000) + " minutes — the " +
                    "session ended itself instead of streaming to nobody " +
                    "(the other phone went offline without ending it)"
            raw == "never connected (orphan belt)" ->
                "setup never completed in time — the session ended itself"
            raw == "owner closed the pc" ->
                "the owner's side closed the direct link"
            raw == "session ended by status" ->
                "the owner's app stopped the session"
            raw == "offer publish failed" ->
                "the receiver phone could not write its connection offer " +
                    "to the cloud (its report below names the exact error)"
            raw == "no answer from owner (current engine)" ->
                "the owner's answer never arrived (setup timed out)"
            raw == "control display wake failed" ->
                "the display refused to light for screen control"
            // Round 2 fix (rtservice#4): the SCTP-open watchdog's verdict.
            raw == "data channel never opened" ->
                "the direct link connected but its data channel never opened — " +
                    "the session ended itself instead of streaming nothing"
            raw.startsWith("camera failed:") ->
                "camera failed on the receiver phone — ${raw.removePrefix("camera failed: ").trim()}"
            raw == "replaced by a newer realtime command" ->
                "replaced by a newer realtime command (a second button tap?)"
            raw.startsWith("the receiver phone's app was killed mid-session") ->
                "$raw — check its battery settings (Huawei/EMUI: App launch → " +
                    "Manage manually, all three toggles on)"
            else -> raw
        }
    }

    /** Remote STOP (the owner's red button / a `stop` signal). */
    fun stopFromRemote(stopCreatedAtMs: Long = 0L) {
        // v1.18.0 (audit R2): stale-stop guard. A STOP whose signal was
        // created BEFORE this session's wake signal belongs to an OLDER
        // interaction — its late delivery (frozen phone, throttled FCM)
        // must not kill the NEWER session that replaced it.
        if (stopCreatedAtMs > 0 && sessionStartedAtMs > 0 &&
            stopCreatedAtMs < sessionStartedAtMs
        ) {
            Log.i(
                TAG,
                "Ignoring stale realtime stop: created ${sessionStartedAtMs - stopCreatedAtMs} ms " +
                    "before this session's signal — it targets an older session",
            )
            return
        }
        sessionJob?.cancel("stopped by the owner (STOP button or stop signal)")
    }

    /**
     * v1.11.0 warm-hold — mirrors LiveStreamService's proven v1.10.9 fix.
     * The kid ROM freezes this process ~30 s after the last work stops; a
     * frozen process then receives the owner's next REALTIME command 2-6
     * MINUTES late (the exact failure v1.10.8/9 fixed for LIVE streams —
     * RealtimeService never got the treatment, so realtime restarts after a
     * stop hit the same frozen-process wall). Staying foreground for 4 min
     * keeps the process warm; the wake lock is already released at session
     * end, so the hold costs only the cheap foreground service.
     */
    private fun scheduleWarmHold() {
        if (graceJob?.isActive == true) return
        graceJob = lifecycleScope.launch {
            delay(Realtime.RT_WARM_HOLD_MS)
            if (sessionJob?.isActive == true) {
                // A newer session took over while we were holding — leave it
                // running; its own finally will re-schedule the hold.
                Log.i(TAG, "warm-hold superseded by a newer realtime session — not stopping")
                return@launch
            }
            Log.i(TAG, "realtime warm-hold over — stopping service")
            stopSelfClean()
        }
    }

    private fun stopSelfClean() {
        instance = null
        currentSessionId = null
        runningKind = null
        sessionStartedAtMs = 0L
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        instance = null
        currentSessionId = null
        runningKind = null
        // v1.23.6 (SESSION AUTOPSY): the cancel REASON is what the runSession
        // catch turns into the session's stopReason. A bare cancel() here
        // produced a causeless "stop" — while THIS path (the service dying
        // mid-session: an EMUI/ColorOS battery-manager kill, the app swiped
        // from recents, or Android recycling the process) is precisely the
        // case where the owner most needs to know WHY the other phone went
        // silent mid-stream.
        sessionJob?.cancel(
            "the receiver phone's app was killed mid-session " +
                "(ROM battery manager / removed from recents / process recycled)"
        )
        // v1.23.27: the service dying means no control session can be
        // live anymore — never leave the recorder paused on a dead flag.
        UnlockRecorder.controlSessionActive = false
        graceJob?.cancel()
        graceJob = null
        engine?.stop()
        engineScope?.cancel()
        // v1.22.0: safety net — if the service dies while a control session
        // is live (ROM kill), drop the dim flag + release the dim lock so
        // DimWakeActivity retires and the display returns to its normal
        // life instead of hanging at near-zero brightness for minutes.
        // Unconditional on purpose: releasing an already-released lock and
        // clearing an already-false flag are harmless no-ops, and the
        // rare overlap with a superseding session is bounded by that
        // session's 10.5-minute DimWake cap either way.
        // v1.23.77 (deep-audit B-7): this safety-net release holds the
        // control lock's monitor too — a release must never interleave
        // mid-take (see [controlLockGuard]).
        synchronized(controlLockGuard) {
            runCatching { controlDimWakeLock?.takeIf { it.isHeld }?.release() }
            controlDimWakeLock = null
        }
        controlDimAwake.value = false
        releaseWakeLock()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- misc

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun typedFgs(kind: String?, micLive: Boolean = false): Int = when {
        kind == KIND_CAM_AUDIO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        // v1.8.0: screen + voice — microphone-typed service; the screen
        // frames need no FGS type of their own (accessibility capture).
        kind == KIND_SCREEN_AUDIO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        // v1.22.16: control + voice — microphone-typed ONLY on the trampoline
        // start (micLive). A background-started mic-typed FGS is REFUSED by
        // Android 14's while-in-use enforcement and the !entered branch
        // below would fail the WHOLE session — so the background path keeps
        // the old dataSync type and simply ships no audio track.
        kind == KIND_CONTROL && micLive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        (kind == KIND_CAMERA || kind == KIND_BACK_CAMERA) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        (kind == KIND_AUDIO || kind == KIND_CAM_AUDIO) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    }

    private fun acquireWakeLock() {
        // v1.23.43 (all-situations realtime audit, R-LOCK): this runs exactly
        // once per NEW session start (after the duplicateWake guard). The old
        // `if (wakeLock?.isHeld == true) return` was written for re-entry,
        // but a REPLACING session reaches here while the OLD session's locks
        // are still held (its generation-guarded finally never releases
        // them) — session B then inherited session A's lock object whose
        // deadline started at A's launch: a 9-minute A followed by B left
        // B's CPU lock dying ~2 minutes into B's session (and the Wi-Fi
        // timer below was never re-armed either — the same early return
        // skipped it) — on a screen-off ROM the stream froze mid-session
        // with the status still "live". Release whatever is held and take
        // a FRESH window every session; the Wi-Fi timer re-arms with a new
        // generation below.
        //
        // v1.23.53 (RT-B): the window is [Realtime.RT_LOCK_WINDOW_MS] (5 min)
        // and the D2 renewer inside the session scope re-takes it every
        // RT_LOCK_RENEW_MS — sessions no longer have a 10-minute ceiling, so
        // the locks no longer have one either. A crashed process still loses
        // each lock within one window.
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::RealtimeStream",
        ).apply { acquire(Realtime.RT_LOCK_WINDOW_MS) }
        // v1.23.20 (POWER & KEEP-ALIVE): Wi-Fi lock for the whole session —
        // with the screen off, ROMs drop the radio into power-save (long
        // DTIM beacons) and a live stream turns into choppy bursts. Same
        // lifetime as the wake lock (released in releaseWakeLock, auto-dies
        // with the process). v1.23.33 (audit L-01, CI compile fix): the old
        // comment claimed "WifiLock has no timeout variant" and then called
        // acquire(ms), which does not exist — WifiLock only has acquire().
        // The timeout is a Handler callback guarded by a generation counter
        // (a re-acquired session is never released by the previous
        // session's timer); the D2 renewer pushes it forward every window.
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE)
                as? WifiManager ?: return
            if (wifiLock?.isHeld != true) {
                wifiLock = wm.createWifiLock(wifiLockMode(), "SignalReceiver::RealtimeWifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            wifiLockGeneration.incrementAndGet()
            val gen = wifiLockGeneration.get()
            wifiTimeoutHandler.postDelayed({
                if (gen == wifiLockGeneration.get()) {
                    runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
                }
            }, Realtime.RT_LOCK_WINDOW_MS)
        }.onFailure { Log.w(TAG, "wifi lock failed: ${it.message}") }
    }

    /**
     * v1.23.53 (RT-B): the session-scoped POWER RENEWER body (section D2
     * calls this every [Realtime.RT_LOCK_RENEW_MS]). Re-takes the CPU
     * window (R-LOCK fresh take — the release+acquire pair is atomic
     * enough that doze never sees a gap) and pushes the generation-guarded
     * Wi-Fi release one more window out. Idempotent with [acquireWakeLock]
     * — same fields, same shape — so a renew racing a replacing session's
     * acquire is harmless (the new session's renewer takes over).
     */
    private fun renewPowerWindows() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::RealtimeStream",
        ).apply { acquire(Realtime.RT_LOCK_WINDOW_MS) }
        runCatching {
            wifiLockGeneration.incrementAndGet()
            val gen = wifiLockGeneration.get()
            wifiTimeoutHandler.postDelayed({
                if (gen == wifiLockGeneration.get()) {
                    runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
                }
            }, Realtime.RT_LOCK_WINDOW_MS)
        }.onFailure { Log.w(TAG, "wifi lock renew failed: ${it.message}") }
        // The CONTROL session's display lock rides the same cadence so a
        // long control drive no longer watches the screen die at 10.5 min.
        // Release+re-take of a SCREEN lock re-fires ACQUIRE_CAUSES_WAKEUP
        // on an already-lit display (invisible) and the sub-millisecond
        // gap never lets the panel sleep.
        if (runningKind == KIND_CONTROL && controlDimWakeLock?.isHeld == true) {
            runCatching { takeControlDisplayLock() }
        }
    }

    /**
     * v1.23.53 (RT-B): take (or re-take) the CONTROL session's display
     * lock at whatever level [controlDisplayBright] names — the single
     * taker for the bright default and the owner's dim stealth mode so
     * the D2 renewer can refresh either. Window:
     * [Realtime.RT_LOCK_WINDOW_MS]. v1.23.64: the BRIGHT branch carries
     * ACQUIRE_CAUSES_WAKEUP too — it is the session's DEFAULT level now,
     * so it (not only the dim level) must be able to light a dark panel
     * at session start.
     */
    @Suppress("DEPRECATION") // SCREEN_BRIGHT / SCREEN_DIM: still the one
    // service-side way to hold the display at a chosen level.
    private fun takeControlDisplayLock() {
        // v1.23.77 (deep-audit B-7): the whole body is atomic on
        // [controlLockGuard] — the release-null-create-acquire sequence
        // must never interleave with the session teardown's or onDestroy's
        // release (see the field's own comment for the leaked-lock shape).
        // synchronized is inline, so the early `return` below still leaves
        // this function cleanly.
        synchronized(controlLockGuard) {
            val pm = getSystemService<PowerManager>() ?: return
            runCatching { controlDimWakeLock?.takeIf { it.isHeld }?.release() }
            controlDimWakeLock = null
            controlDimWakeLock = (
                if (controlDisplayBright) {
                    pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                            PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "SignalReceiver::RtControlBright",
                    )
                } else {
                    pm.newWakeLock(
                        PowerManager.SCREEN_DIM_WAKE_LOCK or
                            PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "SignalReceiver::RtControlDim",
                    )
                }
                ).also { it.acquire(Realtime.RT_LOCK_WINDOW_MS) }
        }
    }

    /** LOW_LATENCY on Android 10+; the deprecated HIGH_PERF below. */
    @Suppress("DEPRECATION")
    private fun wifiLockMode(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else
            WifiManager.WIFI_MODE_FULL_HIGH_PERF

    private fun releaseWakeLock() {
        // Cancel the pending wifi timeout timer — release happens HERE.
        wifiLockGeneration.incrementAndGet()
        wifiTimeoutHandler.removeCallbacksAndMessages(null)
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.camera_service_title))
        .setContentText(getString(R.string.camera_service_text))
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setOngoing(true)
        .build()

    private fun createNotificationChannel() {
        val nm = getSystemService<NotificationManager>() ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Realtime connection",
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = "Keeps a direct device-to-device connection alive"
                setShowBadge(false)
            }
        )
    }
}
