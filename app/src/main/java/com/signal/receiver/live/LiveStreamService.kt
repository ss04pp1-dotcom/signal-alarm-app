package com.signal.receiver.live

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.camera.DimWakeActivity
import com.signal.receiver.screenshot.ScreenshotService
import com.signal.receiver.util.LiveStream
import com.signal.receiver.util.ForegroundGate
import com.signal.receiver.util.MicCallGate
import com.signal.receiver.util.SignalClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.File
import com.signal.receiver.util.safeStartActivity

/**
 * Near-LIVE broadcast service (owner-requested feature).
 *
 * Three modes, one service:
 *  - AUDIO: AudioRecord reads 2-second PCM chunks (8 kHz mono 16-bit ≈ 32 KB
 *    on the WIRE — Round 2 fix (liveaudio#8, kdoc drift): this line claimed
 *    a fixed 8 kHz capture, which the v1.23.97 source×rate ladder replaced;
 *    the mic opens at 8/16/48 kHz per LiveAudioLadder and every capture is
 *    folded back down to 8 kHz by LiveAudioLadder.decimateToWire before the
 *    WAV wrap, so the wire bytes stay what they always were), wraps each in
 *    a WAV header and publishes it to Firestore as its own doc
 *    (/signals/{streamId}__c{seq}). The owner's app plays chunks as they
 *    arrive → a live listen with ~3-4 s of latency (v1.6.0: was 5 s chunks
 *    and ~8-10 s latency; uploads also no longer pause the mic, so the
 *    stream is continuous instead of having a hole between every chunk).
 *  - VIDEO: the FRONT camera takes one compressed JPEG every ~1.2 s and each
 *    frame becomes a chunk doc → a live photo feed of whoever holds the
 *    phone. v1.6.0: the camera is bound ONCE for the whole stream (v1.5.x
 *    rebound it for every frame, costing 0.5-2 s per frame) and uploads run
 *    beside the capture loop instead of blocking it.
 *  - SCREEN (v1.6.0): one accessibility screenshot every ~1.5 s streams
 *    whatever is on the target phone's display. Uses the SAME one-time
 *    accessibility setup as the one-shot screenshot feature — no extra
 *    permission prompt.
 *
 * Why chunk docs instead of WebRTC: no signaling server, no new infra, works
 * through the SAME authenticated Firestore every other feature uses (security
 * stays exactly as high — auth-required rules apply to chunk docs too). The
 * tradeoff is latency, not secrecy.
 *
 * Safety caps (a forgotten stream stops by itself):
 *  - audio: [LiveStream.LIVE_AUDIO_MAX_CHUNKS] chunks (30 min — v1.23.53
 *    RT-B raised it from 10 min; stays capped because every chunk is a
 *    cloud write, unlike the now cap-less direct realtime path)
 *  - video: [LiveStream.LIVE_VIDEO_MAX_FRAMES] frames (~4.5 min)
 *  - screen: [LiveStream.LIVE_SCREEN_MAX_FRAMES] frames (~5 min)
 * The owner's STOP LIVE button (a normal `stop` signal) also stops it.
 *
 * Chunk docs carry NO targetDeviceId, so they never appear in any history
 * list, and the sender deletes each chunk after playing it.
 */
class LiveStreamService : LifecycleService() {

    // v1.23.33 (audit M-42): the frame pump's decode/rotate/JPEG-encode
    // hop — the camera callback runs on the MAIN executor and used to run
    // the whole compressFrame pipeline inline, every ~1.2 s frame.
    private val decodeScope =
        CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    companion object {
        private const val TAG = "LiveStream"
        private const val NOTIF_ID = 2005
        private const val CHANNEL_ID = "live_stream"

        const val EXTRA_KIND = "kind"
        const val KIND_AUDIO = "audio"
        const val KIND_VIDEO = "video"
        const val KIND_SCREEN = "screen"

        /**
         * v1.24.02 (the "Live audio microphone block" round): the chunk
         *  kind for the MediaRecorder FALLBACK lane. The raw AudioRecord
         *  ladder is exhausted on some Android-10 budget HALs (the kid phone
         *  class) while the SAME phone's MediaRecorder capture — the one-shot
         *  ambient recorder's path — works. This lane records short AMR-NB
         *  3GP clips and ships them as `amr` chunks; the owner decodes them
         *  (MediaExtractor + MediaCodec) into the same 8 kHz PCM the WAV
         *  lane always delivered, so playback is unchanged.
         */
        const val KIND_AUDIO_AMR = "amr"

        /** Fallback clip length — 4 s keeps the restart gap (~100-300 ms
         *  per clip on these ROMs) under ~5% while the owner's latency stays
         *  a few seconds (the lane is near-live, like the WAV lane). */
        const val RECORDER_CLIP_MS = 4_000L

        /** Live handle so SignalHandler can stop a running stream on `stop`. */
        @Volatile var instance: LiveStreamService? = null
            private set

        /**
         * v1.19.8: live-flag so [DimWakeActivity] can end its dim display
         * the moment a live-video capture finishes (mirrors
         * CameraService.captureActive).
         */
        val captureActive = MutableStateFlow(false)

        /** v1.19.8: same-kind duplicate wake signals within this window are
         *  coalesced into the RUNNING stream instead of restarting it (see
         *  onStartCommand).
         *
         *  v1.23.52 (realtime audit LV-13): was 60 s — but the owner's
         *  cold-wake loop sends up to 7 signals 25 s apart (a 150 s span).
         *  Duplicates 4-7 arrived when the window had already expired, so
         *  EACH did a full stop + camera rebind: the 7x rebind storm this
         *  window was built to prevent still happened on Vivo/Oppo/Realme
         *  HALs (live_video_capture_failed). The window now covers the
         *  whole burst (7 x 25 s + slack); a genuinely BROKEN stream is
         *  already dead (streamJob inactive) and still replaces normally. */
        private const val DUPLICATE_WAKE_WINDOW_MS = 185_000L

        /**
         * v1.10.8: [stopCreatedAtMs] = wall-clock ms of the STOP signal's
         * creation. When delivery is delayed by the phone's power manager
         * (measured: up to ~2 min in the wild), a STOP created BEFORE the
         * current stream started can arrive AFTER a newer stream has begun —
         * and must not kill that newer stream.
         */
        fun stopIfRunning(stopCreatedAtMs: Long = 0L) {
            instance?.stopFromRemote(stopCreatedAtMs)
        }

        /**
         * v1.21.3 CONCURRENT-CAPTURE FIX. RealtimeService calls this when a
         * realtime (WebRTC) session is about to start: if a LIVE broadcast
         * of the SAME surface ([kindOfUse] = "audio" | "video" | "screen")
         * is running, it is stopped first — the camera HAL refuses a second
         * client, and two readers on one mic deliver silence to both. The
         * owner asked for the NEW stream, so the old one stepping aside is
         * exactly what the STOP button would have done.
         */
        fun stopIfRunningKindUses(kindOfUse: String): Boolean {
            val svc = instance ?: return false
            // v1.23.72 (mic handover): now reports whether a stream was
            // actually displaced — the caller needs that to decide the settle
            // (a displaced stream releases its mic/camera asynchronously).
            // v1.23.77 (deep-audit B-1a): liveness too. currentKind used to
            // stay set through the whole 4-minute warm-hold after the stream
            // died (it was only ever overwritten by the NEXT start), so a
            // realtime session starting in that window was told "displaced"
            // for a corpse and stopFromRemote(0L) fired a run-time-latched
            // stop that could kill a just-started successor stream. The
            // kind is now cleared in the stream's own finally (below, in
            // runStream), and this check also demands a LIVE streamJob —
            // the belt for the tiny window between the coroutine completing
            // and its finally's clear landing.
            if (svc.currentKind == kindOfUse && svc.streamJob?.isActive == true) {
                svc.stopFromRemote(0L)
                return true
            }
            return false
        }

        /**
         * v1.25.03 (round-7): is a LIVE AUDIO stream capturing right now?
         * RealtimeService's mic-return watcher asks this right before
         * rebuilding its engine with the microphone back - a successor
         * audio stream that claimed the mic inside the rebuild's settle
         * must never find itself fighting the engine's audio module for
         * the input. Same liveness shape as stopIfRunningKindUses (B-1a):
         * kind match + a LIVE streamJob, so the 4-minute warm-hold corpse
         * (kind already cleared by the finally) never counts.
         */
        fun audioStreamActiveNow(): Boolean {
            val svc = instance ?: return false
            return svc.currentKind == KIND_AUDIO && svc.streamJob?.isActive == true
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    // Round 2 fix (liveaudio#2): @Volatile — stopIfRunningKindUses reads this
    // field from OTHER services' threads and stopFromRemote's body writes it
    // from Dispatchers.Default; without a happens-before edge a stale read
    // made the concurrent-capture guard report "no live stream" while one
    // was running, so RealtimeService opened a SECOND reader on the same
    // mic/camera (silence for both). currentKind got @Volatile for exactly
    // this companion read (v1.23.77 B-1a); the isActive liveness check the
    // same fix added reads this field — it needs the same treatment.
    @Volatile private var streamJob: Job? = null
    private var audioRecord: AudioRecord? = null

    /**
     * v1.23.52 (realtime audit LV-1): the session generation a remote STOP
     * last fired at. A STOP delivered through Dispatchers.Default can land
     * INSIDE onStartCommand's start window (after `instance = this`, before
     * the new streamJob is assigned) — it cancelled the OLD/null job and the
     * just-launched stream ran on as a zombie the owner believed stopped
     * (up to the 10-minute cap). onStartCommand re-checks this latch right
     * after assigning streamJob: a stop recorded at >= the new generation
     * kills the zombie immediately. Monotonic generations make every LATER
     * start immune to the recorded stop, and the stale-stop createdAt guard
     * still protects the out-of-order case.
     */
    private val stopRequestedGen = java.util.concurrent.atomic.AtomicInteger(-1)

    // v1.10.8 state:
    /**
     * v1.10.8: when the RUNNING stream's own signal was created (stale-stop
     * guard). This is the SIGNAL's creation time on the OWNER's clock.
     */
    @Volatile private var streamStartedAtMs = 0L

    /**
     * v1.19.8: LOCAL wall-clock time the current stream STARTED on this
     * phone. The wake-burst coalescing below must not use
     * [streamStartedAtMs] — that is the owner's SEND time, which can be
     * minutes in the past when a frozen phone finally thaws (all queued
     * wake pushes then arrive within seconds of each other).
     */
    @Volatile private var lastStartLocalMs = 0L

    /** v1.19.8: kind of the currently running stream ("audio"/"video"/"screen"). */
    @Volatile private var currentKind: String? = null

    /** Post-stream warm-hold (see [scheduleEndOfStream]). */
    private var graceJob: Job? = null

    /**
     * v1.22.23 (audit perf): how many live-chunk docs THIS stream has
     * published ("{signalId}__c{seq}", seq from 0 per lane — only one lane
     * runs per stream). Ticked at seq-take time, BEFORE the write — a count
     * that over-states (write failed / timed out) only makes the sweep
     * delete ids that never landed, a harmless no-op. The +5 min sweep
     * passes it to deleteAllLiveChunks so the cleanup is a pure
     * deterministic batch delete — the old sweep QUERIED the chunks back
     * first, downloading the whole stream body again (double mobile data;
     * the Android SDK has no select() field mask, so the writer's count is
     * the only zero-download path). A REPLACED stream resets the counter
     * under a new generation and the old sweep's generation check falls
     * back to the query path (correctness first). Read at sweep time
     * (+5 min) — in-flight parallel uploads (45 s ceiling each) have long
     * finished by then.
     */
    @Volatile private var writtenChunkCount = 0

    /**
     * v1.10.9: bumped on EVERY stream start. An OLD stream's finally block
     * runs asynchronously (after its coroutine is cancelled), which may be
     * AFTER a newer stream's onStartCommand already re-acquired the wake
     * lock. Comparing generations lets the old finally know a newer stream
     * took over — so it must NOT release the new stream's wake lock.
     */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    // ---- video-only state ----
    private val cameraLifecycle = ActiveLifecycleOwner()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // v1.23.57 (full audit A-1, closes the LV-1 residual): bump THIS
        // start's generation at the VERY TOP, before any teardown work — a
        // remote STOP whose latch-read (stopRequestedGen.set(generation.get()))
        // interleaved between the old-job teardown and the old increment
        // point at line ~387 recorded the OLD generation, cancelled the
        // already-dead job, and the post-assignment re-check then saw
        // oldGen >= newGen as false — a mic/camera zombie streaming to its
        // caps after the owner pressed Stop. With the increment first, any
        // stop that reads after this line latches >= myGen and the re-check
        // kills the just-launched stream; a stop that read before it had
        // already cancelled what existed then (newest-start-wins, correct).
        val myGen = generation.incrementAndGet()
        val signalId = intent?.getStringExtra("signalId")
        val kind = intent?.getStringExtra(EXTRA_KIND)
        if (signalId == null || kind == null) {
            // Satisfy the startForegroundService() contract before bailing.
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind))
            stopSelfClean()
            return START_NOT_STICKY
        }

        // Runtime permission pre-checks (defence in depth — SignalHandler
        // already verified them before launching the trampoline).
        if (kind == KIND_AUDIO && !hasPermission(android.Manifest.permission.RECORD_AUDIO)) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind))
            reportFailure(signalId, "microphone_permission_missing")
            stopSelfClean()
            return START_NOT_STICKY
        }
        if (kind == KIND_VIDEO && !hasPermission(android.Manifest.permission.CAMERA)) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind))
            reportFailure(signalId, "camera_permission_missing")
            stopSelfClean()
            return START_NOT_STICKY
        }
        // Screen mode: accessibility takeScreenshot needs Android 11 AND the
        // ScreenshotService (accessibility) to be enabled on this device —
        // the same one-time setup the one-shot screenshot feature requires.
        if (kind == KIND_SCREEN && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind))
            reportFailure(signalId, "screenshot_requires_android_11")
            stopSelfClean()
            return START_NOT_STICKY
        }
        if (kind == KIND_SCREEN && !ScreenshotService.isRunning) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind))
            reportFailure(signalId, "screenshot_service_disabled")
            stopSelfClean()
            return START_NOT_STICKY
        }

        val entered = ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind))
        if (!entered) {
            // v1.23.12 (audit 11): with the FIXED ForegroundGate contract,
            // false means BOTH the typed AND the dataSync startForeground
            // failed — this service is NOT foreground at all, and streaming
            // on would end in a ForegroundServiceDidNotStartInTimeException
            // crash within seconds. (The old contract returned false even
            // when the fallback had SUCCEEDED, which the previous
            // "running via fallback type" log line here assumed.)
            Log.e(TAG, "startForeground failed on both types — failing the stream instead of crashing")
            reportFailure(signalId, "foreground_service_refused")
            stopSelfClean()
            return START_NOT_STICKY
        }

        // v1.19.8 WAKE-BURST COALESCING. The owner's cold-wake loop sends up
        // to 7 signals, 25 s apart, while this phone is frozen. When the ROM
        // finally thaws the process, FCM delivers EVERY queued push within
        // seconds of each other — and each has a DIFFERENT signalId, so the
        // dedupe store lets all 7 through. The old always-replace behavior
        // ran stopStreamInternally() + a full camera rebind for EACH one: a
        // 7x rebind storm within ~2 s that Vivo/Oppo/Realme camera HALs do
        // not survive (frames never come, the 5-failure streak fires,
        // live_video_capture_failed — "live broadcast never works on this
        // phone"). A same-kind start while a stream of that kind is RUNNING
        // and started locally < 60 s ago is a duplicate wake for the stream
        // that is ALREADY RUNNING: keep the stream, skip the restart.
        // (Different kind, or an older stream, still replaces as before.)
        if (streamJob?.isActive == true && currentKind == kind &&
            System.currentTimeMillis() - lastStartLocalMs < DUPLICATE_WAKE_WINDOW_MS
        ) {
            Log.i(
                TAG,
                "Same-kind stream already running (started locally " +
                    "${System.currentTimeMillis() - lastStartLocalMs} ms ago) — " +
                    "signal $signalId is a duplicate wake, keeping the live stream"
            )
            return START_NOT_STICKY
        }

        // One stream at a time: a previous stream (if any) is replaced.
        stopStreamInternally()
        // v1.21.3 CONCURRENT-CAPTURE FIX: a LIVE broadcast also replaces a
        // RUNNING realtime (WebRTC) session that uses the same capture
        // surface — most camera HALs refuse a second client outright, and
        // an AudioRecord opened beside WebRTC's audio module delivers
        // silence to both. Without this, starting LIVE video while a
        // realtime camera session was running made the new stream die with
        // a confusing "camera could not start" while the old session kept
        // streaming unseen. RealtimeService does the mirror-image check
        // when IT starts.
        var stoppedRealtime = false
        // v1.24.02: a camera+mic realtime session hands over ONLY its mic and
        // keeps its video (the owner's ask) — only mic-only kinds still get
        // stopped by the old displacement below.
        var releasedRealtimeMic = false
        if (kind == KIND_AUDIO) {
            runCatching {
                if (com.signal.receiver.realtime.RealtimeService.releaseMicForLiveAudio()) {
                    releasedRealtimeMic = true
                }
            }
        }
        if (!releasedRealtimeMic) runCatching {
            if (com.signal.receiver.realtime.RealtimeService.stopIfRunningKindUses(
                    when (kind) {
                        KIND_AUDIO -> "mic"
                        KIND_VIDEO -> "camera"
                        else -> "screen"
                    }
                )
            ) stoppedRealtime = true
        }
        // v1.21.5 (audit N5+N2): a LIVE stream ALSO replaces a running
        // ONE-SHOT capture (CameraService snapshot / AudioService recording)
        // on the same surface — the v1.21.4 guard was one-directional, so
        // LIVE VIDEO starting mid-snapshot re-ignited the camera war it was
        // built to end. The displaced one-shot reports an honest "replaced"
        // failure for its own signal. [settleMs] below then gives the dying
        // client a moment to release the mic/camera (the audio path had NO
        // settle at all — first chunk could be silence or
        // live_audio_init_failed on strict HALs).
        var stoppedOneShot = false
        if (kind == KIND_AUDIO) {
            runCatching {
                if (com.signal.receiver.audio.AudioService.stopIfRunning()) stoppedOneShot = true
            }
            // v1.23.89 (the "phone naki block kore dise" round): the CALL
            // RECORDER is a mic holder too — an in-progress / stuck call
            // recording (our own CallRecService) holds the input exactly
            // like a one-shot, and a LIVE audio start while it records hit
            // startRecording() refused -> live_audio_mic_failed ("blocked by
            // another app"). The newer owner command wins — the app's
            // established displacement discipline; the displaced call
            // recording's partial is finalized + KEPT by
            // stopRecordingAndFinalize(), so nothing the owner already had
            // is lost. The settle below covers its async mic release.
            runCatching {
                com.signal.receiver.calls.rec.CallRecService.instance?.let {
                    it.stopRecordingAndFinalize()
                    stoppedOneShot = true
                }
            }
        }
        if (kind == KIND_VIDEO) {
            runCatching {
                if (com.signal.receiver.camera.CameraService.stopIfRunning()) stoppedOneShot = true
            }
        }
        // v1.23.72 (mic handover): a displaced REALTIME session releases
        // WebRTC's audio module asynchronously (cancel → finally →
        // engine.stop()) — slower and less predictable than a one-shot
        // service's release. Settle 0 here raced it: a LIVE audio start
        // right after the owner muted/stopped a realtime call hit
        // startRecording() refused (input still held) and died instantly
        // with live_audio_mic_failed. 1.5 s covers the observed release
        // window; the start ladder in streamAudio catches the remainder.
        val settleMs = if (stoppedOneShot || stoppedRealtime || releasedRealtimeMic) 1_500L else 0L
        // v1.10.8: a pending post-stream warm-hold is replaced by the new
        // stream too (the async OLD finally may schedule one a moment
        // later — its own isActive guard keeps it from stopping us).
        graceJob?.cancel()
        graceJob = null
        instance = this
        // v1.22.23 (audit perf): per-stream chunk counter reset — see the
        // field's own comment.
        writtenChunkCount = 0
        // v1.23.52 (realtime audit LV-6): the fallback clock is the
        // server-anchored SignalClock, not the local wall clock — the
        // stale-stop guard below compares this against the OWNER's
        // serverTimestamp'd stop.createdAt, and a kid phone with a skewed
        // local clock used to make every STOP look hours older/newer than
        // the stream (guard misfired both ways: zombies or killed streams).
        streamStartedAtMs = intent?.getLongExtra("createdAt", 0L)?.takeIf { it > 0 }
            ?: SignalClock.nowMs()
        lastStartLocalMs = System.currentTimeMillis()
        currentKind = kind
        captureActive.value = true
        acquireWakeLock()

        // v1.23.57 (full audit A-1): myGen is now taken at the top of
        // onStartCommand — see the comment there.
        // Round 2 fix (liveaudio#1): ATOMIC start. A STOP that lands in the
        // start window (the re-check below, or stopFromRemote's Default-
        // dispatched body) cancels the job BEFORE Dispatchers.IO has run the
        // body — and a never-started coroutine runs NO finally. runStream's
        // finally owns ALL end-of-stream hygiene (releaseMic,
        // captureActive=false, currentKind=null, scheduleEndOfStream ->
        // wake-lock release + the warm-hold that stops the service), so the
        // pre-ATOMIC shape left a zombie foreground service: captureActive
        // stuck true, currentKind stuck set (false "displaced" verdicts in
        // the companion guard), and a 31-minute PARTIAL_WAKE_LOCK held while
        // the dead service idled. ATOMIC guarantees the body is entered and
        // unwinds through its finally even when cancelled before start.
        streamJob = if (kind == KIND_AUDIO) {
            lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
                runStream(signalId, kind, myGen, this, settleMs)
            }
        } else {
            lifecycleScope.launch(start = CoroutineStart.ATOMIC) {
                runStream(signalId, kind, myGen, this, settleMs)
            }
        }
        // v1.23.52 (realtime audit LV-1): a remote STOP fired inside this
        // start's assignment window cancelled the OLD/null job above — the
        // stream we just launched is the zombie it MEANT to stop. A stop
        // recorded at or after our generation kills it now; later starts
        // (higher generations) are immune. See [stopRequestedGen].
        if (stopRequestedGen.get() >= myGen) {
            Log.i(
                TAG,
                "remote STOP raced this start's assignment window — " +
                    "stopping the just-launched stream"
            )
            stopStreamInternally()
        }
        return START_NOT_STICKY
    }

    private suspend fun runStream(
        signalId: String,
        kind: String,
        myGen: Int,
        scope: CoroutineScope,
        settleMs: Long = 0L,
    ) {
        try {
            if (settleMs > 0L) {
                // v1.21.5 (audit N2/N5): the just-replaced one-shot / realtime
                // client releases the mic/camera asynchronously — give it a
                // moment before AudioRecord / the camera ladder opens.
                delay(settleMs)
            }
            // [scope] = the launching coroutine's scope — passed down so the
            // stream loops can check isActive (a plain suspend member
            // function has NO CoroutineScope receiver of its own).
            // Audit round (high, liveaudio#11): sweep the PREVIOUS stream's
            // orphaned chunk docs FIRST — a mid-stream process death (FGS
            // kill, battery saver, OOM) runs NO finally, so the only
            // kid-side cleanup (scheduleEndOfStream's late sweep) never
            // fired and 225 orphan __c{seq} docs were measured in the
            // field (the Worker's TTL cron needs ~26 h for them; until
            // then they sit in /signals burning the free-plan storage
            // quota). At THIS moment any live_chunk doc stamped with this
            // device's did is a leftover by definition — a new stream
            // REPLACES the previous one and this one has written nothing
            // yet. Fire-and-forget on the app scope: never blocks the
            // stream start; bounded query; this streamId excluded anyway.
            runCatching {
                val app = SignalApp.get(this)
                val myDid = app.settingsStore.data.first().deviceId
                if (myDid.isNotBlank()) {
                    app.appScope.launch {
                        app.firestoreRepository.sweepOrphanLiveChunks(myDid, signalId)
                    }
                }
            }.onFailure { Log.w(TAG, "orphan-chunk sweep not launched: ${it.message}") }
            when (kind) {
                KIND_AUDIO -> streamAudio(signalId, myGen, scope)
                KIND_SCREEN -> streamScreen(signalId, myGen, scope)
                else -> streamVideo(signalId, myGen, scope)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // v1.22.3 (audit H4): same class of fix as CameraService — a
            // surprise inside a stream loop (HAL hiccup, OOM during frame
            // compression) used to escape this try/finally and crash the
            // whole app through lifecycleScope. Honest failure instead.
            Log.e(TAG, "stream crashed", t)
            reportFailure(signalId, "live_${kind}_crashed")
        } finally {
            if (generation.get() == myGen) {
                releaseMic()
                // v1.25.03 (round-7): THIS stream's audio lane is over and
                // no successor took the mic (the generation guard above is
                // exactly the "replaced" test) - if a realtime session had
                // handed its microphone over to this broadcast, give it
                // back: RealtimeService rebuilds that session's engine with
                // the mic re-attached so the owner's camera feed regains its
                // sound instead of staying muted forever. No-op unless the
                // handover actually happened.
                if (kind == KIND_AUDIO) runCatching {
                    com.signal.receiver.realtime.RealtimeService.returnMicAfterLiveAudio()
                }
            }
            // v1.19.8: the capture truly ended — a dim-wake display waiting
            // on this flag can go dark again. Generation-guarded so an OLD
            // stream's finally never darkens a NEWER stream's window.
            if (generation.get() == myGen) captureActive.value = false
            // v1.23.77 (deep-audit B-1a): the stream that owned
            // [currentKind] is over — clear it so the companion's
            // stopIfRunningKindUses stops reporting the 4-minute warm-hold
            // corpse as a displaceable stream (and stops firing the
            // stopFromRemote that could kill a just-started successor).
            // Same generation guard as its siblings: a REPLACED stream's
            // finally must never clobber the successor's kind.
            if (generation.get() == myGen) currentKind = null
            // v1.10.8: end-of-stream hygiene (late chunk sweep +
            // warm-hold) instead of a hard immediate stopSelfClean().
            scheduleEndOfStream(signalId, myGen)
        }
    }

    // ---------------------------------------------------------------- audio

    /**
     * Continuous near-live audio: read PCM in 2 s chunks, wrap as WAV,
     * publish. Uploads are launched BESIDE the recording loop (capped by a
     * semaphore) — v1.5.x awaited each upload inline, which paused the mic
     * for 0.5-1.5 s after every chunk and punched silent holes into the
     * stream. Now recording never stops until the stream ends.
     */
    @SuppressLint("MissingPermission") // checked in onStartCommand
    private suspend fun streamAudio(streamId: String, myGen: Int, scope: CoroutineScope) {
        // v1.25.04 (round-8, the "bar bar eita uthe" round): a call on this
        // phone (WhatsApp / phone call — see MicCallGate) owns the microphone
        // for its whole duration. Android 10+ privacy-silences every
        // background capture while the in-call app records, so every ladder
        // rung below could only ever read digital silence — and each of the
        // ~10 mic opens re-triggers the OS audio arbitration, the exact
        // "WhatsApp is currently recording audio. Google Play service will
        // not be able to record right now" dialog the kid saw popping up
        // repeatedly mid-call. Zero mic opens, honest verdict instead.
        if (callBusyNow()) {
            reportFailure(streamId, "live_audio_mic_busy_call")
            return
        }
        // v1.23.97 (the "live audio to kono vabei kaj korse na" round):
        // the (source x RATE) ladder — see LiveAudioLadder's header for the
        // field facts. The v1.23.89 ladder changed the SOURCE but every
        // rung still opened at 8000 Hz; the refusing phone (V2556,
        // 2026-11-22) says no to a raw 8 kHz background capture no matter
        // the source, while its WebRTC audio (native 16/48 kHz) and its
        // MediaRecorder ambient capture both work — so every rung now
        // carries its own rate and the wire still folds to 8 kHz
        // (LiveAudioLadder.decimateToWire).
        var record: AudioRecord? = null
        var activeRate = LiveAudioLadder.WIRE_RATE
        var usedRung = ""
        var validatedFirst: ShortArray? = null
        // v1.24.02: per-rung verdicts — logged at exhaustion and carried into
        // the fallback decision so a field report says WHICH rungs failed HOW
        // (closed / refused / no frames / silence) instead of one opaque
        // live_audio_mic_failed.
        val rungDiag = StringBuilder()
        for ((rungIdx, rung) in LiveAudioLadder.LADDER.withIndex()) {
            if (!scope.isActive) return
            val rungSamples = rung.rate * LiveStream.LIVE_AUDIO_CHUNK_SEC
            val minBuf = AudioRecord.getMinBufferSize(
                rung.rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                // ERROR_BAD_VALUE: this rate is not offered by this HAL at
                // all — skip the rung instantly instead of a refused open.
                Log.w(TAG, "live audio: ${rung.label} unsupported on this HAL — next rung")
                rungDiag.append(rung.label).append(":unsupported ")
                continue
            }
            val rungBuffer = maxOf(minBuf, rungSamples * 2)
            var current = openRecord(rung.source, rung.rate, rungBuffer)
                ?: run { rungDiag.append(rung.label).append(":closed "); null } ?: continue
            // Round 2 fix (liveaudio#3): a belt around the WHOLE rung. A
            // replacing stream's stopStreamInternally() releases whatever
            // candidate was published at cancel time, but this ladder can
            // then publish ONE more candidate (openRecord above runs before
            // the cancellation is delivered) and die at a delay() — every
            // in-loop release path is skipped and runStream's finally skips
            // releaseMic() because the generation already moved. The leaked
            // AudioRecord held the mic until process death ("blocked by
            // another app" for the replacing stream AND every other app).
            // The finally releases whatever candidate did not graduate; a
            // second release after the body's own paths is a no-op
            // (AudioRecord.release() is idempotent).
            var rungWon = false
            try {
                // Rung 0 (the historical default) keeps the full v1.23.72 race
                // budget — a displaced holder freeing the input is still more
                // likely than a policy refusal THERE. The policy rungs get one
                // attempt each: racing through more rungs, each with its own
                // rate, beats waiting on one that already said no.
                val attempts = if (rungIdx == 0) 3 else 1
                var started = false
                for (attempt in 0 until attempts) {
                    if (attempt > 0) delay(750L)
                    val res = runCatching { current.startRecording() }
                        .getOrDefault(android.media.AudioRecord.ERROR_INVALID_OPERATION)
                    if (res == android.media.AudioRecord.SUCCESS) { started = true; break }
                    // A refused start may leave the record de-initialized on
                    // some HALs — recreate before the next attempt (the
                    // v1.23.72 discipline).
                    if (attempt < attempts - 1 &&
                        current.state != android.media.AudioRecord.STATE_INITIALIZED
                    ) {
                        runCatching { current.release() }
                        if (audioRecord === current) audioRecord = null
                        current = openRecord(rung.source, rung.rate, rungBuffer) ?: break
                    }
                }
                if (!started) {
                    Log.w(
                        TAG,
                        "live audio: ${rung.label} refused start " +
                            "(${if (LiveAudioLadder.isLastRung(rungIdx)) "last rung" else "next rung"})"
                    )
                    rungDiag.append(rung.label).append(":refused ")
                    runCatching { current.release() }
                    if (audioRecord === current) audioRecord = null
                    continue
                }
                // v1.23.97: FIRST-CHUNK VALIDATION — "started" is not
                // "producing": a rung that delivers no frames (stolen input)
                // or EXACT digital silence (a privacy-zeroed input — the
                // Android-14 while-in-use shape) cannot win on this rung; only
                // a rung with real audio graduates. The LAST rung's silence is
                // accepted so the LV-9 muted guard below can report the honest
                // live_audio_mic_muted. Up to two transient empty reads are
                // tolerated 250 ms apart — a HAL resume hiccup is not a dead
                // mic.
                val probe = ShortArray(rungSamples)
                var filled = 0
                var emptyReads = 0
                while (filled < rungSamples && scope.isActive) {
                    val n = current.read(probe, filled, rungSamples - filled)
                    if (n > 0) { filled += n; emptyReads = 0 }
                    else if (++emptyReads >= 3) break
                    else delay(250L)
                }
                if (!scope.isActive) {
                    runCatching { current.release() }
                    if (audioRecord === current) audioRecord = null
                    return
                }
                if (filled <= 0) {
                    Log.w(
                        TAG,
                        "live audio: ${rung.label} produced no frames " +
                            "(${if (LiveAudioLadder.isLastRung(rungIdx)) "last rung" else "next rung"})"
                    )
                    rungDiag.append(rung.label).append(":noframes ")
                    runCatching { current.release() }
                    if (audioRecord === current) audioRecord = null
                    continue
                }
                val silentProbe = LiveAudioLadder.isAllZero(probe, filled)
                if (silentProbe && !LiveAudioLadder.isLastRung(rungIdx)) {
                    Log.w(TAG, "live audio: ${rung.label} delivered digital silence — next rung")
                    rungDiag.append(rung.label).append(":silence ")
                    runCatching { current.release() }
                    if (audioRecord === current) audioRecord = null
                    continue
                }
                record = current
                activeRate = rung.rate
                usedRung = rung.label
                validatedFirst = probe.copyOf(filled)
                rungWon = true
                break
            } finally {
                if (!rungWon) {
                    runCatching { current.release() }
                    if (audioRecord === current) audioRecord = null
                }
            }
        }
        val activeRecord = record ?: run {
            // v1.24.02 (the "Live audio microphone block" round): the raw
            // AudioRecord ladder is exhausted. On the kid phone class
            // (Android 10 budget HAL) the SAME mic refuses a raw AudioRecord
            // open while the one-shot MediaRecorder capture works — so the
            // stream does NOT die here any more. It falls back to the
            // recorder lane (AMR-NB clips, `amr` chunks) and the owner hears
            // audio instead of "microphone produced no audio".
            Log.w(
                TAG,
                "live audio: AudioRecord ladder exhausted [$rungDiag] — " +
                    "falling back to the MediaRecorder lane"
            )
            streamAudioViaRecorder(streamId, myGen, scope)
            return
        }
        Log.i(TAG, "live audio: mic opened via $usedRung (wire 8000 Hz)")

        val chunkSamples = activeRate * LiveStream.LIVE_AUDIO_CHUNK_SEC
        var seq = 0
        try {
            var silentStartChunks = 0
            // v1.25.04 (round-8): a call that STARTS mid-stream takes the
            // mic — the same privacy-silence LV-9 guards at stream start,
            // arriving AFTER real audio already flowed. 3 consecutive
            // all-zero 2 s chunks (~6 s) with the communication gate
            // confirming = end the stream honestly instead of uploading
            // minutes of silence up to the cap.
            var midStreamZeroStreak = 0
            // v1.19.9: honest give-up when the first chunk writes all fail.
            val uploadGuard = UploadGuard()
            // v1.23.97: the ladder's validated first chunk rides as chunk
            // 0 — the seconds it already carries are real audio, not a
            // re-listen; the fill loop starts at chunk 1.
            var pendingFirst: ShortArray? = validatedFirst
            coroutineScope {
                val inFlight = Semaphore(3) // uploads never block the mic
                while (scope.isActive && seq < LiveStream.LIVE_AUDIO_MAX_CHUNKS) {
                    // v1.19.9: rules regression / dead network — every chunk
                    // write is failing and none has ever landed. Stop
                    // honestly instead of streaming 10 minutes into a void.
                    if (uploadGuard.dead) {
                        reportFailure(streamId, "live_audio_upload_failed")
                        // Round 2 fix (liveaudio#4): the guard only trips
                        // ~45 s in (three timed-out writes), by which time
                        // ~20 more chunk uploads sit queued on the semaphore —
                        // coroutineScope used to drain them ALL before the
                        // finally could stop+release the mic, holding the
                        // input ~5 extra minutes after the honest failure
                        // ("mic busy" for every other app and the next
                        // stream). Cancel the queued children; the stream
                        // unwinds immediately.
                        this@coroutineScope.coroutineContext[Job]?.cancelChildren()
                        break
                    }
                    // Take the pre-validated chunk 0, or fill a fresh one
                    // (read may need several calls). v1.23.97: up to two
                    // TRANSIENT empty reads are tolerated 250 ms apart
                    // before the chunk is declared dead — some HALs hiccup
                    // a single empty read at a resume and the old instant
                    // break turned that into a premature stopped_early.
                    val chunk: ShortArray
                    val pre = pendingFirst
                    if (pre != null) {
                        pendingFirst = null
                        chunk = pre
                    } else {
                        val pcm = ShortArray(chunkSamples)
                        var filled = 0
                        var emptyReads = 0
                        while (filled < chunkSamples && scope.isActive) {
                            val n = activeRecord.read(pcm, filled, chunkSamples - filled)
                            if (n > 0) { filled += n; emptyReads = 0 }
                            else if (++emptyReads >= 3) break
                            else delay(250L)
                        }
                        if (filled <= 0) {
                            // v1.17.3 (audit F2): read() delivered NOTHING — the
                            // mic died (input stolen by another app, ROM killed
                            // audio input). This used to break SILENTLY: the
                            // owner's LIVE card waited for chunks that never
                            // arrived. An honest failure instead — seq==0 means
                            // the mic never produced anything at all. The
                            // isActive guard keeps a mid-chunk STOP signal from
                            // being misreported as a mic failure (a cancelled
                            // scope also exits the fill loop with filled==0).
                            if (scope.isActive) {
                                reportFailure(
                                    streamId,
                                    if (seq == 0) "live_audio_mic_failed"
                                    else "live_audio_stopped_early"
                                )
                            }
                            break
                        }
                        chunk = pcm.copyOf(filled)
                    }

                    // v1.23.52 (realtime audit LV-9): exact digital silence
                    // from a "working" mic — a privacy switch, a hotword
                    // holder or a muted input zero-fills the buffers. A real
                    // mic's noise floor is never all-zero; 4 consecutive
                    // 2-second all-zero chunks at the START of the stream =
                    // the mic is not really capturing. Fail honestly instead
                    // of streaming silence to the cap.
                    if (seq < 4) {
                        if (!LiveAudioLadder.isAllZero(chunk, chunk.size)) {
                            silentStartChunks = 0
                        } else if (++silentStartChunks >= 4) {
                            reportFailure(streamId, "live_audio_mic_muted")
                            break
                        }
                    }

                    // v1.25.04 (round-8): the mid-stream twin — see the
                    // midStreamZeroStreak declaration above. Only a
                    // CONFIRMED communication session ends the stream (a
                    // momentarily muted input without a call keeps the
                    // pre-round behavior).
                    if (seq >= 4) {
                        if (!LiveAudioLadder.isAllZero(chunk, chunk.size)) {
                            midStreamZeroStreak = 0
                        } else if (++midStreamZeroStreak >= 3 && callBusyNow()) {
                            reportFailure(streamId, "live_audio_mic_busy_call")
                            break
                        }
                    }

                    // v1.23.97: fold the capture down to the 8 kHz wire
                    // rate — chunk sizes and uplink cost stay exactly what
                    // they always were, whatever rate the ladder had to
                    // open the mic at.
                    val (wirePcm, wireRate) = LiveAudioLadder.decimateToWire(chunk, activeRate)
                    val b64 = Base64.encodeToString(
                        wavBytes(wirePcm, wireRate), Base64.DEFAULT
                    )
                    val mySeq = seq
                    // v1.22.23: tick the sweep's zero-data delete count at
                    // TAKE time (parallel uploads may still be in flight;
                    // over-stating is a harmless no-op delete).
                    // v1.23.52 (realtime audit LV-15): generation-tagged —
                    // the OLD lane can block in record.read() for ~2 s past
                    // its cancellation, and its stale plain write used to
                    // clobber the REPLACING stream's counter (under-delete
                    // for the new sweep).
                    if (generation.get() == myGen) writtenChunkCount = mySeq + 1
                    launch {
                        inFlight.withPermit {
                            // writeLiveChunkResilient is itself a
                            // runCatching — it returns Result<Unit> and never
                            // throws.
                            // v1.22.3 (audit H5): but offline it SUSPENDS
                            // forever waiting for the backend — the permit
                            // was held, the semaphore drained and the mic
                            // kept recording into a void. 45 s ceiling: a
                            // timed-out chunk records as a failed write in
                            // the guard (honest give-up) instead of hanging.
                            // v1.23.60 (RT-E): the resilient ladder — direct
                            // 20 s then the HTTPS bridge, sticky per stream —
                            // so a black-holed gRPC channel costs ONE stall,
                            // not one per chunk.
                            uploadGuard.record(
                                withTimeoutOrNull(45_000L) {
                                    SignalApp.get(this@LiveStreamService).firestoreRepository
                                        .writeLiveChunkResilient(streamId, mySeq, KIND_AUDIO, b64)
                                } ?: Result.failure<Unit>(
                                    java.util.concurrent.TimeoutException("chunk upload timed out")
                                )
                            )
                        }
                    }
                    seq++
                }
            }
        } finally {
            runCatching { activeRecord.stop() }
            // v1.11.0 + v1.17.3 (audit F4): release ONLY our own record.
            // The shared audioRecord field may already point to a NEWER
            // stream's AudioRecord (this finally unwinds asynchronously,
            // possibly after a restart took over) — the old trailing
            // releaseMic() here killed that newer stream's mic. Null the
            // shared field only when it still points at OUR record; the
            // generation-guarded releaseMic() in runStream's finally covers
            // the exception paths between the field assignment and this try.
            runCatching { activeRecord.release() }
            if (audioRecord === activeRecord) audioRecord = null
        }
        Log.i(TAG, "Live audio finished after $seq chunks")
    }

    /**
     * =============================================================================
     * v1.24.02 (the "Live audio microphone block" round): the MediaRecorder
     * FALLBACK lane for LIVE audio.
     * =============================================================================
     *
     * FIELD FACTS (kid phone, Android 10 budget HAL): LIVE audio's raw
     * AudioRecord ladder was exhausted on EVERY attempt (8 rungs: closed /
     * refused / no frames), while on the SAME phone at the SAME moment the
     * one-shot ambient recorder — MediaRecorder, AMR_NB, THREE_GPP — produced
     * real audio. The native capture path those two APIs take on that ROM
     * differs, and only the MediaRecorder one works. This lane therefore
     * records short AMR-NB clips EXACTLY the way the proven one-shot does
     * (same source / format / encoder / file output), and ships each clip as
     * a `amr` chunk ([KIND_AUDIO_AMR]). The owner decodes the clip
     * (MediaExtractor + MediaCodec — the standard AMR-NB path every Android
     * phone has) into the same 8 kHz mono PCM the WAV lane always carried,
     * so playback, the engine and the chunk cadence are unchanged.
     *
     * Cost: a clip restart gap (~100-300 ms per [RECORDER_CLIP_MS] clip on
     * these ROMs, under ~5%) and a few seconds of extra latency — the price
     * of hearing the room at all on a phone that refuses the raw lane.
     *
     * Discipline mirrors the PCM loop: uploads ride beside the recorder under
     * a 3-permit semaphore with a 45 s ceiling, the UploadGuard gives up
     * honestly when nothing lands, generation + isActive guards keep a STOP
     * (or a replacing stream) from leaking a recorder or writing a stale
     * chunk, and every clip's recorder is stopped + released in its own
     * finally (the mic is free between clips and at lane end).
     * =============================================================================
     */
    @SuppressLint("MissingPermission") // checked in onStartCommand
    private suspend fun streamAudioViaRecorder(streamId: String, myGen: Int, scope: CoroutineScope) {
        val clipDir = File(cacheDir, "live_amr").apply { mkdirs() }
        val maxClips = (LiveStream.LIVE_AUDIO_MAX_CHUNKS.toLong() * LiveStream.LIVE_AUDIO_CHUNK_SEC *
            1_000L / RECORDER_CLIP_MS).toInt()
        var seq = 0
        var failStreak = 0
        val uploadGuard = UploadGuard()
        coroutineScope {
            val inFlight = Semaphore(3)
            while (scope.isActive && seq < maxClips) {
                if (generation.get() != myGen) break
                // v1.25.04 (round-8, the "bar bar eita uthe" round): this
                // lane re-opens the mic EVERY 4 s clip — during a call each
                // open re-triggers the OS mic arbitration (the kid-visible
                // contention popup) while the input is privacy-silenced
                // anyway. A call that started mid-lane (or in the ladder's
                // run window before the entry gate) ends the lane honestly
                // instead of hammering the mic.
                if (callBusyNow()) {
                    if (scope.isActive) {
                        reportFailure(streamId, "live_audio_mic_busy_call")
                    }
                    this@coroutineScope.coroutineContext[Job]?.cancelChildren()
                    break
                }
                if (uploadGuard.dead) {
                    reportFailure(streamId, "live_audio_upload_failed")
                    this@coroutineScope.coroutineContext[Job]?.cancelChildren()
                    break
                }
                val clip = File(clipDir, "${streamId}_$seq.3gp")
                val done = CompletableDeferred<Unit>()
                var recorder: MediaRecorder? = null
                var started = false
                try {
                    val r = MediaRecorder()
                    recorder = r
                    // EXACTLY the one-shot's proven config (AudioService):
                    // MIC -> THREE_GPP -> AMR_NB -> file. Nothing the kid
                    // phone has not already been proven to accept.
                    r.setAudioSource(MediaRecorder.AudioSource.MIC)
                    r.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                    r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                    r.setOutputFile(clip.absolutePath)
                    r.setMaxDuration(RECORDER_CLIP_MS.toInt())
                    r.setOnInfoListener { _, what, _ ->
                        if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                            done.complete(Unit)
                        }
                    }
                    r.setOnErrorListener { _, what, extra ->
                        Log.w(TAG, "live audio (recorder lane): MediaRecorder error $what/$extra")
                        done.complete(Unit)
                    }
                    r.prepare()
                    r.start()
                    started = true
                    // A recorder that never reports max-duration (frozen HAL)
                    // must not hang the lane — bound the clip wait.
                    withTimeoutOrNull(RECORDER_CLIP_MS + 5_000L) { done.await() }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "live audio (recorder lane): clip $seq failed — ${t.message}")
                } finally {
                    // stop() after the max-duration auto-stop throws on some
                    // ROMs — the file is finalized either way; release is
                    // idempotent. The mic is free from here until the next
                    // clip's start().
                    runCatching { recorder?.stop() }
                    runCatching { recorder?.release() }
                }
                if (!scope.isActive || generation.get() != myGen) {
                    clip.delete()
                    break
                }
                val bytes = if (started && clip.exists()) {
                    runCatching { clip.readBytes() }.getOrNull()
                } else {
                    null
                }
                clip.delete()
                if (bytes == null || bytes.size < 64) {
                    if (++failStreak >= 3) {
                        if (scope.isActive) {
                            reportFailure(
                                streamId,
                                if (seq == 0) "live_audio_mic_failed" else "live_audio_stopped_early",
                            )
                        }
                        break
                    }
                    delay(300L)
                    continue
                }
                failStreak = 0
                val b64 = Base64.encodeToString(bytes, Base64.DEFAULT)
                val mySeq = seq
                if (generation.get() == myGen) writtenChunkCount = mySeq + 1
                launch {
                    inFlight.withPermit {
                        uploadGuard.record(
                            withTimeoutOrNull(45_000L) {
                                SignalApp.get(this@LiveStreamService).firestoreRepository
                                    .writeLiveChunkResilient(streamId, mySeq, KIND_AUDIO_AMR, b64)
                            } ?: Result.failure<Unit>(
                                java.util.concurrent.TimeoutException("clip upload timed out")
                            )
                        )
                    }
                }
                seq++
            }
        }
        // Sweep any clip file a cancellation left behind (the finally above
        // deletes on every normal path; this covers a mid-clip cancel).
        runCatching { clipDir.listFiles()?.forEach { it.delete() } }
        Log.i(TAG, "Live audio (recorder lane) finished after $seq clips")
    }

    /**
     * v1.25.04 (round-8, the "bar bar eita uthe" round): true while a
     * communication session — a phone call, a WhatsApp / IMO / VoIP call, an
     * incoming ring — owns this phone's audio path (see [MicCallGate] for the
     * full field facts: a background capture opened now is privacy-silenced
     * by Android, and every open pops the OS mic-contention dialog the kid
     * sees). Read-only, never throws; a missing AudioManager just means
     * "not busy".
     */
    private fun callBusyNow(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val mode = am.mode
        if (MicCallGate.busy(mode)) {
            Log.i(
                TAG,
                "mic is owned by a communication session " +
                    "(${MicCallGate.modeLabel(mode)}) — not touching it"
            )
            return true
        }
        return false
    }

    /**
     * v1.23.89 (the source-ladder round): ONE AudioRecord construction for a
     * ladder rung — returns null when the constructor throws OR the HAL
     * refuses to initialize THIS source (both are per-source facts; the
     * ladder's next rung is the answer). The instance is also published on
     * the shared [audioRecord] field so the runStream finally's
     * generation-guarded releaseMic() can never leak a candidate the ladder
     * was interrupted on (a STOP mid-ladder cancels the delay()).
     */
    private fun openRecord(source: Int, sampleRate: Int, bufferSize: Int): AudioRecord? {
        val r = try {
            AudioRecord(
                source,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord init failed for source $source", e)
            null
        } ?: return null
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { r.release() }
            Log.w(TAG, "AudioRecord source $source not initialized — next ladder rung")
            return null
        }
        audioRecord = r
        return r
    }

    private fun releaseMic() {
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    /** Wrap PCM16 mono samples in a minimal WAV container. */
    private fun wavBytes(samples: ShortArray, sampleRate: Int): ByteArray {
        val dataLen = samples.size * 2
        val out = ByteArrayOutputStream(44 + dataLen)
        val header = ByteArray(44)
        fun le32(off: Int, v: Int) {
            header[off] = (v and 0xff).toByte()
            header[off + 1] = ((v shr 8) and 0xff).toByte()
            header[off + 2] = ((v shr 16) and 0xff).toByte()
            header[off + 3] = ((v shr 24) and 0xff).toByte()
        }
        fun le16(off: Int, v: Int) {
            header[off] = (v and 0xff).toByte()
            header[off + 1] = ((v shr 8) and 0xff).toByte()
        }
        fun ascii(off: Int, s: String) {
            s.toByteArray(Charsets.US_ASCII).forEachIndexed { i, c -> header[off + i] = c }
        }
        ascii(0, "RIFF"); le32(4, 36 + dataLen); ascii(8, "WAVE")
        ascii(12, "fmt "); le32(16, 16); le16(20, 1); le16(22, 1)
        le32(24, sampleRate); le32(28, sampleRate * 2); le16(32, 2); le16(34, 16)
        ascii(36, "data"); le32(40, dataLen)
        out.write(header)
        val bytes = ByteArray(dataLen)
        var i = 0
        for (s in samples) {
            bytes[i++] = (s.toInt() and 0xff).toByte()
            bytes[i++] = ((s.toInt() shr 8) and 0xff).toByte()
        }
        out.write(bytes)
        return out.toByteArray()
    }

    // ---------------------------------------------------------------- video

    /**
     * Front-camera live photo feed: one compressed JPEG every ~1.2 s.
     *
     * v1.6.0 speed fixes:
     *  - the camera is bound ONCE at stream start and stays bound (v1.5.x
     *    unbound + rebound for every single frame — 0.5-2 s wasted per frame
     *    and the reason frames felt "very slow");
     *  - captures come out at ~640×480 directly (no full-res JPEG → decode
     *    → downscale round trip per frame);
     *  - Firestore uploads run beside the capture loop (semaphore-capped)
     *    so network latency never delays the next frame.
     */
    private suspend fun streamVideo(streamId: String, myGen: Int, scope: CoroutineScope) {
        val pm = getSystemService<PowerManager>()
        val screenWasOff = pm?.isInteractive != true

        // v1.23.19: if the owner has blocked this phone's camera, lift the
        // block for THIS owner-ordered live stream (front-camera frames)
        // and restore it when the stream ends — blocking the holder's
        // camera must never cost the owner their own view. Null (the
        // default) when no block is active: zero DPM calls, the stream
        // path behaves exactly as before v1.23.19. Held for the WHOLE
        // stream because the camera binds below (and re-binds on the
        // 5-failure recovery), long before the try/finally.
        //
        // v1.23.52 (realtime audit LV-3): the gate is now closed by a
        // finally that starts HERE, immediately after the acquire. The old
        // try began ~55 lines LATER (after the bind ladder and the dim-wake
        // delay) — an owner STOP cancelling the stream mid-ladder threw
        // the CancellationException STRAIGHT THROUGH the gap (delays inside
        // withTimeoutOrNull/tryBindVideo), the camera unblock leaked for
        // the gate's whole TTL, and the kid's camera stayed
        // [setCameraDisabled]-free ~15 minutes past the stream.
        val cameraGate =
            com.signal.receiver.admin.SecurityAdmin.acquireCameraUnblock(this)
        var provider: androidx.camera.lifecycle.ProcessCameraProvider? = null
        var imageCapture: androidx.camera.core.ImageCapture? = null
        var seq = 0
        try {
        // v1.19.8: the bind now has the SAME resilience the v1.19.7 snapshot
        // got — a retry ladder with escalating settle delays. The old single
        // bind attempt meant one flaky HAL answer (typical right after the
        // camera was used by another app, or on a cold front camera) killed
        // the whole live stream instantly with live_video_camera_init_failed.
        provider = withTimeoutOrNull(15_000L) {
            ProcessCameraProvider.getInstance(this@LiveStreamService).await()
        }
        imageCapture = provider?.let { tryBindVideo(it) }

        // v1.19.8: dim-wake layer (snapshot has had it since v1.17.x) — some
        // HALs and Android 14's while-in-use rules refuse a camera OPEN with
        // the display fully off. One near-black 1px display wake, then retry
        // whatever is still missing.
        if ((provider == null || imageCapture == null) && screenWasOff) {
            Log.w(TAG, "Live-video bind incomplete with the display off — dim-wake retry")
            runCatching {
                safeStartActivity(Intent(this, DimWakeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(DimWakeActivity.EXTRA_WATCH, DimWakeActivity.WATCH_LIVE)
                })
            }.onFailure { Log.w(TAG, "DimWakeActivity launch failed", it) }
            delay(1500) // let the near-black activity turn the display on
            if (provider == null) {
                provider = withTimeoutOrNull(15_000L) {
                    ProcessCameraProvider.getInstance(this@LiveStreamService).await()
                }
            }
            if (imageCapture == null) imageCapture = provider?.let { tryBindVideo(it) }
        }
        if (imageCapture == null) {
            reportFailure(streamId, "live_video_camera_init_failed")
            return
        }

        // v1.17.3 (audit F2): a dead/stolen camera used to spin the capture
        // loop FOREVER — seq only advances on a successful frame, so the
        // loop had NO exit; the owner got a silent black feed and no
        // failure was ever reported. The same 5-streak rule the screen
        // stream has had since v1.6.0 (each failure below already timed out
        // or errored inside captureFrame — 5 in a row is a genuinely dead
        // camera, not a transient).
        var consecutiveFailures = 0
        // v1.19.8: a stuck CameraX session is a classic — one full UNBIND +
        // REBIND after the first 5-strike streak recovers streams that used
        // to be reported dead. Only once; a second streak is final.
        var reboundOnce = false
        // v1.19.9: honest give-up when the first chunk writes all fail.
        val uploadGuard = UploadGuard()
        // v1.23.52 (LV-3): no inner try anymore — the OUTER try/finally
        // (from the gate acquire) owns unbind + gate-close for the whole
        // stream, ladder and loop alike.
        coroutineScope {
                val inFlight = Semaphore(2) // keep Firestore writes off the capture path
                while (scope.isActive && seq < LiveStream.LIVE_VIDEO_MAX_FRAMES) {
                    // v1.19.9: rules regression / dead network — stop
                    // honestly instead of a silent zero-frame "success".
                    if (uploadGuard.dead) {
                        reportFailure(streamId, "live_video_upload_failed")
                        // Round 2 fix (liveaudio#4): same as the audio lane —
                        // the 1.2 s cadence queues ~35 frames behind the
                        // semaphore before the guard trips, and draining them
                        // kept the camera BOUND and the SecurityAdmin camera-
                        // unblock gate OPEN ~13 minutes past the honest
                        // failure. Cancel the queued children instead.
                        this@coroutineScope.coroutineContext[Job]?.cancelChildren()
                        break
                    }
                    val started = SystemClock.elapsedRealtime()
                    // Local non-null copy: `imageCapture` is a var that can be
                    // reassigned by the rebind recovery below, so the compiler
                    // cannot smart-cast it inside the captureFrame lambda.
                    val currentCapture = imageCapture ?: break
                    val b64 = withTimeoutOrNull(8_000L) { captureFrame(currentCapture) }
                    if (b64 != null) {
                        consecutiveFailures = 0
                        val mySeq = seq
                        // v1.22.23: tick the sweep's zero-data delete count
                        // at TAKE time (see the audio lane's comment).
                        // v1.23.52 (realtime audit LV-15): generation-tagged
                        // — see the audio lane's comment.
                        if (generation.get() == myGen) writtenChunkCount = mySeq + 1
                        launch {
                            inFlight.withPermit {
                                // writeLiveChunkResilient is itself a
                                // runCatching — it returns Result<Unit> and
                                // never throws.
                                // v1.22.3 (audit H5): 45 s ceiling — offline
                                // the write suspended forever holding this
                                // permit; the capture loop kept churning and
                                // nothing ever failed honestly.
                                // v1.23.60 (RT-E): direct 20 s then the HTTPS
                                // bridge, sticky per stream — one dead-channel
                                // stall per stream, not one per frame.
                                uploadGuard.record(
                                    withTimeoutOrNull(45_000L) {
                                        SignalApp.get(this@LiveStreamService).firestoreRepository
                                            .writeLiveChunkResilient(streamId, mySeq, KIND_VIDEO, b64)
                                    } ?: Result.failure<Unit>(
                                        java.util.concurrent.TimeoutException("chunk upload timed out")
                                    )
                                )
                            }
                        }
                        seq++
                    } else {
                        consecutiveFailures++
                        if (consecutiveFailures >= 5) {
                            if (!reboundOnce) {
                                reboundOnce = true
                                Log.w(TAG, "5 frames failed — rebinding the camera once before giving up")
                                runCatching { provider?.unbindAll() }
                                delay(900)
                                val retry = provider?.let { tryBindVideo(it) }
                                if (retry != null) {
                                    imageCapture = retry
                                    consecutiveFailures = 0
                                    continue
                                }
                            }
                            reportFailure(streamId, "live_video_capture_failed")
                            break
                        }
                    }
                    // Steady cadence: time already spent capturing counts
                    // against the interval, so the loop never overshoots.
                    val spent = SystemClock.elapsedRealtime() - started
                    if (scope.isActive) {
                        delay((LiveStream.LIVE_VIDEO_FRAME_INTERVAL_MS - spent).coerceAtLeast(200L))
                    }
                }
            }
        } finally {
            runCatching { provider?.unbindAll() }
            cameraGate?.close()
        }
        Log.i(TAG, "Live video finished after $seq frames")
    }

    /**
     * v1.19.8: build the ImageCapture use case and bind the FRONT camera,
     * up to 3 attempts with escalating settle delays (400/900/1600 ms) —
     * the same ladder the v1.19.7 snapshot capture uses. Vivo / Oppo /
     * Realme HALs regularly refuse the FIRST bind after a rebind (camera
     * "still closing"), which used to kill live video instantly.
     */
    private suspend fun tryBindVideo(provider: ProcessCameraProvider): ImageCapture? {
        val settleDelays = longArrayOf(400L, 900L, 1600L)
        for (attempt in settleDelays.indices) {
            delay(settleDelays[attempt])
            val bound = runCatching {
                ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                                )
                            )
                            .build()
                    )
                    .build()
                    .also {
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            cameraLifecycle, CameraSelector.DEFAULT_FRONT_CAMERA, it
                        )
                    }
            }.getOrNull()
            if (bound != null) return bound
            Log.w(TAG, "Live-video camera bind failed (attempt ${attempt + 1}/3)")
        }
        return null
    }

    /** Take one picture with the already-bound use case (no rebind cost). */
    private suspend fun captureFrame(imageCapture: ImageCapture): String? =
        suspendCancellableCoroutine { cont ->
            try {
                imageCapture.takePicture(
                    ContextCompat.getMainExecutor(this),
                    object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            // v1.17.4: grab rotationDegrees before close().
                            val rotation = image.imageInfo?.rotationDegrees ?: 0
                            // v1.23.33 (audit M-42): main-executor callback —
                            // copy the raw bytes + close the image HERE, run
                            // the full-sensor decode pipeline on Default.
                            val bytes = try {
                                val buffer = image.planes.firstOrNull()?.buffer
                                buffer?.let { b ->
                                    ByteArray(b.remaining()).also { b.get(it) }
                                }
                            } catch (t: Throwable) {
                                Log.e(TAG, "frame read failed", t); null
                            } finally {
                                runCatching { image.close() }
                            }
                            if (bytes == null) {
                                if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
                                return
                            }
                            decodeScope.launch {
                                val b64 = runCatching { compressFrame(bytes, rotation) }
                                    .onFailure { Log.e(TAG, "frame decode failed", it) }
                                    .getOrNull()
                                if (cont.isActive) runCatching { cont.resumeWith(Result.success(b64)) }
                            }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            Log.e(TAG, "frame capture failed", exception)
                            if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
                        }
                    },
                )
            } catch (e: Exception) {
                Log.e(TAG, "takePicture launch failed", e)
                if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
            }
        }

    /** JPEG quality loop on the (already small) frame, capped at ~60 KB raw.
     *  v1.17.4: applies the sensor's rotationDegrees first — the recompress
     *  drops EXIF, so without this the owner's live feed showed every frame
     *  sideways on 90°/270°-mounted sensors (same fix as CameraService). */
    private fun compressFrame(jpegBytes: ByteArray, rotationDegrees: Int = 0): String? = try {
        val upright = decodeScaled(jpegBytes, 640) ?: return null
        val bmp = if (rotationDegrees % 360 != 0) {
            val m = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            val rotated = runCatching {
                Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, m, true)
            }.getOrNull()
            if (rotated != null && rotated !== upright) upright.recycle()
            rotated ?: upright
        } else upright
        var quality = 60
        var out: ByteArray
        do {
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            out = bos.toByteArray()
            quality -= 15
        } while (out.size > 60_000 && quality >= 25)
        bmp.recycle()
        Base64.encodeToString(out, Base64.DEFAULT)
    } catch (e: Exception) {
        Log.e(TAG, "frame compression failed", e); null
    }

    private fun decodeScaled(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDim &&
            bounds.outHeight / (sample * 2) >= maxDim
        ) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val maxSide = maxOf(raw.width, raw.height)
        if (maxSide <= maxDim) return raw
        val scale = maxDim.toFloat() / maxSide
        val scaled = Bitmap.createScaledBitmap(
            raw,
            (raw.width * scale).toInt().coerceAtLeast(1),
            (raw.height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== raw) raw.recycle()
        return scaled
    }

    // ---------------------------------------------------------------- screen

    /**
     * LIVE SCREEN feed (v1.6.0): one accessibility screenshot every ~1.5 s,
     * published through the exact same encrypted chunk pipeline as video
     * frames. Uses [ScreenshotService] — the same one-time accessibility
     * setup as the one-shot screenshot, so nothing new to enable on the
     * target phone.
     */
    private suspend fun streamScreen(streamId: String, myGen: Int, scope: CoroutineScope) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            reportFailure(streamId, "screenshot_requires_android_11")
            return
        }
        if (!ScreenshotService.isRunning) {
            reportFailure(streamId, "screenshot_service_disabled")
            return
        }
        var seq = 0
        var consecutiveFailures = 0
        // v1.19.9: honest give-up when the first chunk writes all fail.
        val uploadGuard = UploadGuard()
        coroutineScope {
            val inFlight = Semaphore(2)
            while (scope.isActive && seq < LiveStream.LIVE_SCREEN_MAX_FRAMES) {
                // v1.19.9: rules regression / dead network — stop honestly
                // instead of a silent zero-frame "success".
                if (uploadGuard.dead) {
                    reportFailure(streamId, "live_screen_upload_failed")
                    // Round 2 fix (liveaudio#4): same as the audio/video
                    // lanes — cancel the queued chunk uploads so the stream
                    // unwinds now instead of draining each 45 s ceiling.
                    this@coroutineScope.coroutineContext[Job]?.cancelChildren()
                    break
                }
                val started = SystemClock.elapsedRealtime()
                val bytes = withTimeoutOrNull(8_000L) { captureScreenFrame() }
                if (bytes != null && bytes.isNotEmpty()) {
                    consecutiveFailures = 0
                    val b64 = Base64.encodeToString(bytes, Base64.DEFAULT)
                    val mySeq = seq
                    // v1.22.23: tick the sweep's zero-data delete count at
                    // TAKE time (see the audio lane's comment).
                    // v1.23.52 (realtime audit LV-15): generation-tagged
                    // — see the audio lane's comment.
                    if (generation.get() == myGen) writtenChunkCount = mySeq + 1
                    launch {
                        inFlight.withPermit {
                            // writeLiveChunkResilient is itself a
                            // runCatching — it returns Result<Unit> and never
                            // throws.
                            // v1.22.3 (audit H5): 45 s ceiling — same fix
                            // as the audio/video lanes.
                            // v1.23.60 (RT-E): direct 20 s then the HTTPS
                            // bridge, sticky per stream — one dead-channel
                            // stall per stream, not one per frame.
                            uploadGuard.record(
                                withTimeoutOrNull(45_000L) {
                                    SignalApp.get(this@LiveStreamService).firestoreRepository
                                        .writeLiveChunkResilient(streamId, mySeq, KIND_SCREEN, b64)
                                } ?: Result.failure<Unit>(
                                    java.util.concurrent.TimeoutException("chunk upload timed out")
                                )
                            )
                        }
                    }
                    seq++
                } else {
                    // Soft failure — usually the system's takeScreenshot rate
                    // limit, which just skips this tick. Only give up (and
                    // tell the owner why) after a hard failure streak.
                    consecutiveFailures++
                    if (consecutiveFailures >= 5) {
                        // v1.23.33 (audit L-52): the live_<kind>_* naming
                        // convention, finally consistent.
                        reportFailure(streamId, "live_screen_capture_failed")
                        break
                    }
                }
                val spent = SystemClock.elapsedRealtime() - started
                if (scope.isActive) {
                    delay((LiveStream.LIVE_SCREEN_FRAME_INTERVAL_MS - spent).coerceAtLeast(300L))
                }
            }
        }
        Log.i(TAG, "Live screen finished after $seq frames")
    }

    /** One accessibility-captured screen frame (raw compressed JPEG bytes). */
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

    // ---------------------------------------------------------------- misc

    fun stopFromRemote(stopCreatedAtMs: Long = 0L) {
        // v1.23.77 (deep-audit B-1b): capture the TARGET generation at
        // CALL time. The old body latched
        // stopRequestedGen.set(generation.get()) at RUN time inside
        // Dispatchers.Default — a body delayed past a newer
        // onStartCommand read the SUCCESSOR's generation, recorded it, and
        // then cancelled the just-started stream: a stop aimed at the old
        // stream killing its replacement.
        //
        // LV-1 (v1.23.52) assignment-window case PRESERVED both ways: a
        // stop whose call reads the generation AFTER a start's increment
        // latches that NEW generation, so the start's post-assignment
        // re-check (stopRequestedGen.get() >= myGen) still kills the
        // zombie the stop meant to stop; and a start landing inside THIS
        // stop's call->run window bumps the generation past targetGen, so
        // that start's re-check sees stopRequestedGen == targetGen (old)
        // < its own generation and proceeds safely while this body skips
        // below.
        val targetGen = generation.get()
        lifecycleScope.launch(Dispatchers.Default) {
            // v1.10.8 stale-stop guard: a STOP whose signal was created
            // BEFORE this stream's signal was created belongs to an OLDER
            // stream — delayed delivery must not kill a newer one.
            if (stopCreatedAtMs > 0 && streamStartedAtMs > 0 &&
                stopCreatedAtMs < streamStartedAtMs
            ) {
                Log.i(
                    TAG,
                    "Ignoring stale stop: created ${streamStartedAtMs - stopCreatedAtMs} ms " +
                        "before this stream's signal — it targets an older stream",
                )
                return@launch
            }
            // v1.23.52 (realtime audit LV-1): record the stop BEFORE
            // cancelling — a start command concurrently inside its
            // assignment window must see this on its post-assignment
            // re-check or the just-launched stream becomes a zombie.
            // v1.23.77 (B-1b): the latch records the CALL-time
            // generation, never whatever is current at run time.
            stopRequestedGen.set(targetGen)
            // v1.23.77 (deep-audit B-1b): a successor stream that already
            // started (the generation moved past targetGen) must NOT be
            // cancelled by a stop that targeted the old stream — the
            // successor's own start already replaced whatever this stop
            // was aimed at.
            if (generation.get() != targetGen) return@launch
            stopStreamInternally()
        }
    }

    private fun stopStreamInternally() {
        streamJob?.cancel()
        streamJob = null
        releaseMic()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * v1.19.9 silent-upload guard. In production the deployed Firestore
     * rules denied every chunk create (the chunk-aware rules fix never
     * shipped — the CI service account cannot deploy rules) and the stream
     * loops swallowed each write failure: a stream "finished" with ZERO
     * chunks while the owner's LIVE card sat on "starting the stream..."
     * forever. If the FIRST 3 chunk writes all fail before ANY succeeds,
     * the stream is unsalvageable — stop and report an honest upload
     * failure. (A late failure AFTER chunks have landed is normal network
     * churn and does not trip this.)
     */
    private class UploadGuard {
        private val failures = java.util.concurrent.atomic.AtomicInteger(0)
        private val anySuccess = java.util.concurrent.atomic.AtomicBoolean(false)

        /** Set once the first-3-writes-all-failed condition is met. */
        @Volatile var dead = false
            private set

        fun record(result: Result<Unit>) {
            if (result.isSuccess) {
                anySuccess.set(true)
            } else if (!anySuccess.get() && failures.incrementAndGet() >= 3) {
                dead = true
            }
        }
    }

    private fun reportFailure(signalId: String, reason: String) {
        // v1.22.5 (audit dedup): delegated to the shared SignalApp helper.
        SignalApp.get(this).reportSignalFailure(signalId, reason)
    }

    private fun typedFgs(kind: String?): Int = when {
        kind == KIND_VIDEO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        // Screen capture needs no runtime permission — plain dataSync (in
        // the manifest) keeps the service legal without touching the
        // mic/camera types at all.
        kind == KIND_SCREEN -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        else -> 0
    }

    private fun acquireWakeLock() {
        // v1.23.52 (realtime audit LV-2 — the R-LOCK pattern RealtimeService
        // got in v1.23.43): a REPLACING stream reaches here while the OLD
        // stream's lock is still held (its generation-guarded finally has
        // not run yet). The old `if (wakeLock?.isHeld == true) return` made
        // stream B inherit A's 11-minute deadline: 9 minutes of A left B
        // ~2 minutes of CPU, then doze froze the live feed mid-stream with
        // the status still "live" on the owner's screen. Release whatever
        // is held and take a FRESH window every stream.
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::LiveStream",
        ).apply { acquire(31 * 60_000L) /* covers the 30-min audio cap (v1.23.53 RT-B: 10 -> 30 min) */ }
        // v1.23.52 (LV-2): the Wi-Fi lock RealtimeService has held since
        // v1.23.20 — with the screen off, ROMs drop the radio into
        // power-save (long DTIM beacons) and LIVE chunk uploads turn into
        // choppy bursts. No timeout variant exists; it rides the same
        // releaseWakeLock as the CPU lock.
        // v1.23.70 (audit #20): LOW_LATENCY only on Android 10+ — on API
        // 26-28 (kid fleet has Android 8/9 phones) createWifiLock with
        // WIFI_MODE_FULL_LOW_LATENCY throws IllegalArgumentException, the
        // runCatching swallowed it, and the stream ran with NO Wi-Fi lock
        // at all: exactly the choppy screen-off LIVE the lock exists to
        // prevent. Below Q the deprecated FULL_HIGH_PERF mode is the
        // supported low-DTIM lock (the same wifiLockMode() choice
        // RealtimeService/RealtimeClient have always made).
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE)
                as? WifiManager ?: return
            if (wifiLock?.isHeld != true) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(
                    mode,
                    "SignalReceiver::LiveStreamWifi",
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wifiLock = null
    }

    private fun stopSelfClean() {
        instance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * v1.10.9 — what happens when a stream ends (stop signal, safety cap or
     * failure), running ONCE from the stream coroutine's finally block:
     *
     *  1. WAKE LOCK RELEASED NOW: the PARTIAL_WAKE_LOCK (CPU awake) is only
     *     needed while capturing. The warm-hold below needs just the cheap
     *     foreground service, so the lock is dropped the moment the stream
     *     ends — a hold no longer costs battery. Guarded by [generation] so
     *     the async finally of an OLD stream can never release the lock of a
     *     NEWER stream that already took over.
     *
     *  2. LATE CHUNK SWEEP (+60 s): every chunk doc of THIS stream the owner
     *     never consumed is deleted from Firestore. The owner's app deletes
     *     each chunk as it displays it, so anything still there a minute after
     *     the stream ended is an orphan nobody will ever read. Before this
     *     fix, abandoned streams piled up forever (225 orphan chunk docs were
     *     measured in the wild from ONE abandoned 4.5-min stream).
     *
     *  3. GRACE WARM-HOLD (4 min): the service does NOT stop immediately. The
     *     #1 "stop and restart doesn't work" complaint was NOT an app bug:
     *     the stream ends -> the ROM freezes the process within ~30 s -> the
     *     owner's next LIVE command sits in the queue 2-6 MINUTES before the
     *     phone wakes (measured on the kid phone CLK-LX2: 2 s while warm;
     *     120 s, 277 s, 361 s and 367 s once frozen). Staying foreground
     *     after the stream ends keeps the process warm, so a restart command
     *     sent within the next 4 minutes lands in ~2 s, exactly like the
     *     first one did. The mic / camera are already released by the
     *     stream's own finally blocks — only process warmth remains.
     */
    private fun scheduleEndOfStream(streamId: String, gen: Int) {
        val app = runCatching { SignalApp.get(this) }.getOrNull()
        if (app != null) {
            app.appScope.launch {
                // v1.22.23 (audit, same fix as FileService): was +60 s — the
                // owner on a slow network (or with the app backgrounded)
                // could still be consuming chunks when the kid swept them,
                // cutting the stream's tail off mid-playback. The owner
                // deletes each consumed chunk itself; this sweep is only for
                // leftovers after a dead owner app, so +5 min costs nothing.
                delay(5 * 60_000L)
                // v1.22.23: generation-guarded count — a REPLACED stream has
                // since reset the counter under a newer generation, so this
                // old sweep falls back to the query path instead of using
                // the new stream's count.
                val count = if (generation.get() == gen) {
                    writtenChunkCount.takeIf { it > 0 }
                } else {
                    null
                }
                runCatching { app.firestoreRepository.deleteAllLiveChunks(streamId, count) }
                    .onFailure { Log.w(TAG, "late chunk sweep failed: ${it.message}") }
                Log.i(TAG, "late chunk sweep done for $streamId")
            }
        }
        // v1.10.9: stream over -> the CPU-awake lock is dead weight now.
        if (generation.get() == gen) {
            releaseWakeLock()
            Log.i(TAG, "stream over — wake lock released (warm-hold is FGS-only)")
        }
        if (graceJob?.isActive == true) return
        graceJob = lifecycleScope.launch {
            delay(LiveStream.LIVE_WARM_HOLD_MS)
            if (streamJob?.isActive == true) {
                // A newer stream took over while we were holding — leave it
                // running; its own finally will re-schedule the hold.
                Log.i(TAG, "warm-hold superseded by a newer stream — not stopping")
                return@launch
            }
            Log.i(TAG, "grace warm-hold over — stopping service")
            stopSelfClean()
        }
    }

    override fun onDestroy() {
        stopStreamInternally()
        graceJob?.cancel()
        graceJob = null
        runCatching { cameraLifecycle.destroy() }
        releaseWakeLock()
        // v1.23.33 (audit M-42): the decode scope dies with the service.
        decodeScope.cancel()
        instance = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.camera_service_channel), // reuse the neutral label
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.camera_service_channel) }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.camera_service_title))
        .setContentText(getString(R.string.camera_service_text))
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setOngoing(true)
        .build()

    /** Always-resumed lifecycle owner for CameraX (same trick as CameraService). */
    private class ActiveLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        init {
            registry.currentState = Lifecycle.State.CREATED
            registry.currentState = Lifecycle.State.STARTED
            registry.currentState = Lifecycle.State.RESUMED
        }
        fun destroy() { registry.currentState = Lifecycle.State.DESTROYED }
    }
}
