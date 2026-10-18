package com.signal.receiver.realtime

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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
import com.signal.receiver.screenshot.ScreenshotService
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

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
 * The kid holder only sees the same quiet "Device Guard" style notification
 * the other capture services already show.
 */
class RealtimeService : LifecycleService() {

    companion object {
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

        fun start(context: Context, sessionId: String, kind: String) {
            val intent = Intent(context, RealtimeService::class.java)
                .putExtra(EXTRA_SESSION, sessionId)
                .putExtra(EXTRA_KIND, kind)
            ContextCompat.startForegroundService(context, intent)
        }

        /** Live handle so a `stop` signal can end a running realtime session. */
        @Volatile var instance: RealtimeService? = null
            private set

        fun stopIfRunning() {
            instance?.stopFromRemote()
        }
    }

    private var sessionJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var engine: RealtimeEngine? = null
    private var engineScope: CoroutineScope? = null

    /** v1.13.0: the session id this service instance is CURRENTLY running.
     *  The owner's cold-wake retry pushes the SAME session id several
     *  times; a duplicate wake must restart NOTHING (a restart would tear
     *  down a mid-handshake engine and orphan the owner's already-sent
     *  answer). Cleared when the session + warm-hold fully retire. */
    @Volatile private var currentSessionId: String? = null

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
            (kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO) &&
                Build.VERSION.SDK_INT < Build.VERSION_CODES.R ->
                "screenshot_requires_android_11"
            (kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO) &&
                !ScreenshotService.isRunning ->
                "screenshot_service_disabled"
            else -> null
        }
        if (problem != null) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind))
            SignalApp.get(this).appScope.launch {
                RealtimeSignaling.setStatus(sessionId, "failed")
            }
            stopSelf()
            return START_NOT_STICKY
        }

        // v1.7.2 FIX: a camera/microphone-typed foreground service can be
        // rejected by Android 14's "while-in-use" enforcement (the stream
        // would silently send black frames / silence under the dataSync
        // fallback). Fail the session instead so the owner sees the truth.
        val entered = ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(), typedFgs(kind)
        )
        if (!entered) {
            SignalApp.get(this).appScope.launch {
                RealtimeSignaling.setStatus(sessionId, "failed")
            }
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        instance = this

        // v1.13.0 COLD-WAKE: the owner re-sends the wake signal for the SAME
        // session every 25 s while it is still "connecting". A duplicate
        // wake for the session we are ALREADY running must be a no-op — the
        // old code cancelled and rebuilt the engine, which orphaned the
        // owner's answer to the previous offer (the push lands, the owner
        // sees "negotiating", the duplicate restart kills it again).
        if (sessionId == currentSessionId && sessionJob?.isActive == true) {
            Log.i(TAG, "duplicate wake for running session $sessionId — ignoring")
            return START_NOT_STICKY
        }
        currentSessionId = sessionId

        // One realtime session at a time — a new signal replaces the old one.
        sessionJob?.cancel()
        // v1.11.0: a pending warm-hold from a PREVIOUS session is replaced by
        // this new session too (its own finally will re-schedule the hold).
        graceJob?.cancel()
        graceJob = null
        val myGen = generation.incrementAndGet()
        sessionJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                runSession(sessionId, kind)
            } catch (ce: CancellationException) {
                Log.i(TAG, "realtime session ended: ${ce.message}")
            } catch (t: Throwable) {
                Log.e(TAG, "realtime session crashed", t)
                SignalApp.get(this@RealtimeService).appScope.launch {
                    RealtimeSignaling.setStatus(sessionId, "failed")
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
    private suspend fun runSession(sessionId: String, kind: String) = coroutineScope {
        val eScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        engineScope = eScope
        val answerSet = java.util.concurrent.atomic.AtomicBoolean(false)
        val applied = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        // v1.10.7: dynamic TURN relay credentials — fetched BEFORE the engine
        // builds its PeerConnection so relay candidates are actually
        // gathered. This is the fix for "the network is blocking a direct
        // connection": without a TURN relay, two carrier-NAT phones can
        // never connect. Failure is non-fatal (STUN-only, like v1.10.6).
        val extraIceServers = runCatching {
            TurnCredentials.iceServersJson(applicationContext)
                ?.let { RealtimeEngine.parseIceServersJson(it) }
        }.getOrNull().orEmpty()
        if (extraIceServers.isEmpty()) {
            Log.i(TAG, "No dynamic TURN servers — falling back to STUN-only")
        }

        val eng = RealtimeEngine(applicationContext, kind, object : RealtimeEngine.EngineListener {
            override fun onLocalOffer(sdp: String) {
                eScope.launch { RealtimeSignaling.publishOffer(sessionId, sdp) }
            }

            override fun onLocalCandidate(candidate: String) {
                eScope.launch { RealtimeSignaling.addKidCandidate(sessionId, candidate) }
            }

            override fun onStateChanged(state: String) {
                when (state) {
                    "connected" -> eScope.launch {
                        RealtimeSignaling.setStatus(sessionId, "live")
                    }
                    "failed" -> eScope.launch {
                        RealtimeSignaling.setStatus(sessionId, "failed")
                    }
                }
            }

            override fun onPong(timestampMs: Long) { /* owner measures, not us */ }
        }, extraIceServers)
        engine = eng
        try {
            eng.start()
        } finally {
            // v1.11.0: stop OUR engine through the LOCAL reference. The shared
            // `engine` field may already point to a NEWER session's engine by
            // the time this finally runs — stopping that one here would kill
            // the new session's WebRTC stack mid-handshake.
            runCatching { eng.stop() }
        }

        // A) Signaling: owner's answer + ICE candidates + remote stop.
        launch {
            RealtimeSignaling.observe(sessionId).collect { session ->
                if (session == null) return@collect
                if (session.status == "stop" || session.status == "failed") {
                    this@coroutineScope.cancel("session ended by status")
                    return@collect
                }
                if (!answerSet.get() && session.answerSdp != null) {
                    answerSet.set(true)
                    eng.onRemoteAnswer(session.answerSdp)
                }
                session.ownerCandidates.forEach { c ->
                    if (applied.add(c)) eng.onRemoteCandidate(c)
                }
            }
        }

        // B) Screen modes: pump accessibility-captured JPEG frames into
        //    the data channel at a steady cadence (delivery is instant;
        //    capture speed is limited only by Android's rate limit).
        //    v1.8.0: KIND_SCREEN_AUDIO streams the SAME frames beside the
        //    voice track — one session, two senses.
        if (kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO) {
            launch {
                while (isActive) {
                    val started = SystemClock.elapsedRealtime()
                    val bytes = withTimeoutOrNull(8_000L) { captureScreenFrame() }
                    if (bytes != null && bytes.isNotEmpty()) {
                        eng.sendFrame(bytes)
                    }
                    val spent = SystemClock.elapsedRealtime() - started
                    delay((Constants.RT_SCREEN_FRAME_INTERVAL_MS - spent).coerceAtLeast(250L))
                }
            }
        }

        // C) Watchdog: the owner never answered (app closed / offline).
        //    v1.7.2 FIX: write `failed` into the session doc BEFORE cancelling
        //    — otherwise the owner's UI would wait on "connecting" forever.
        launch {
            delay(Constants.RT_ANSWER_TIMEOUT_MS)
            if (!answerSet.get()) {
                runCatching {
                    RealtimeSignaling.setStatus(sessionId, "failed")
                }
                this@coroutineScope.cancel("no answer from owner")
            }
        }

        // D) Hard safety cap — nothing streams forever.
        launch {
            delay(Constants.RT_SESSION_MAX_MS)
            this@coroutineScope.cancel("session cap reached")
        }
    }

    /** One accessibility-captured screen frame (JPEG bytes or null). */
    private suspend fun captureScreenFrame(): ByteArray? =
        suspendCancellableCoroutine { cont ->
            val queued = runCatching {
                ScreenshotService.requestLiveFrame { bytes ->
                    if (cont.isActive) runCatching { cont.resumeWith(Result.success(bytes)) }
                }
            }.getOrDefault(false)
            if (!queued && cont.isActive) {
                runCatching { cont.resumeWith(Result.success(null)) }
            }
        }

    /** Remote STOP (the owner's red button / a `stop` signal). */
    fun stopFromRemote() {
        sessionJob?.cancel()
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
            delay(Constants.RT_WARM_HOLD_MS)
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
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        instance = null
        currentSessionId = null
        graceJob?.cancel()
        graceJob = null
        engine?.stop()
        engineScope?.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- misc

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun typedFgs(kind: String?): Int = when {
        kind == KIND_CAM_AUDIO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        // v1.8.0: screen + voice — microphone-typed service; the screen
        // frames need no FGS type of their own (accessibility capture).
        kind == KIND_SCREEN_AUDIO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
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
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::RealtimeStream",
        ).apply { acquire(11 * 60_000L) }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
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
