package com.signal.receiver.camera

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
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
import com.signal.receiver.firebase.MediaLaneClient
import com.signal.receiver.firebase.SignalBridgeClient
import com.signal.receiver.realtime.RealtimeSignaling
import com.signal.receiver.util.BridgeTelemetry
import com.signal.receiver.util.CaptureUploadPlanner
import com.signal.receiver.util.PayloadCrypto
import com.signal.receiver.util.PhotoUploadPlanner
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import com.signal.receiver.util.safeStartActivity

/**
 * Foreground service that captures the stealth snapshot photos.
 *
 * WHY THIS EXISTS (the screen-off bug):
 *  The capture used to run inside [HiddenCameraActivity] with CameraX bound
 *  to the ACTIVITY's lifecycle. That works with the display on, but with the
 *  display off the activity never gets past onPause — several camera HALs
 *  refuse to stream to a paused activity, CameraX initialization stalls, and
 *  once the ~10s high-priority FCM window closes the whole process can be
 *  frozen. Result: "photo tola jay na" whenever the target screen was off.
 *
 * THE FIX, in layers:
 *  1. The capture now runs inside THIS foreground service (camera type, with
 *     the ForegroundGate dataSync fallback). A PARTIAL wake lock keeps the
 *     CPU awake, and CameraX binds to a privately-owned, always-RESUMED
 *     lifecycle — so the camera pipeline no longer cares whether any
 *     activity is resumed, or whether the display is on at all.
 *  2. If layer 1 produces nothing AND the display was off (stubborn HALs,
 *     or Android 14 while-in-use enforcement), [DimWakeActivity] turns the
 *     display on at near-zero brightness for a few seconds — making the app
 *     briefly "visible" so the camera may open — and the capture retries.
 *     This is the fallback only; on Android 8–13 layer 1 is enough.
 *
 * The upload (and failure reporting) run on the app-level scope so they
 * survive this service being destroyed mid-write.
 */
class CameraService : LifecycleService() {

    companion object {
        private const val TAG = "CameraService"
        private const val NOTIF_ID = 2003
        private const val CHANNEL_ID = "camera_capture"
        private const val PROVIDER_TIMEOUT_MS = 15_000L
        private const val SHOT_TIMEOUT_MS = 10_000L
        private const val MAX_DIM_PX = 1600

        /** v1.23.85: the PREVIEW chain's wake-lock budget (the old inline
         *  480 s, now named) — the HD ladder re-arms to its own much
         *  larger budget (PhotoUploadPlanner.HD_WAKELOCK_MS) before it
         *  starts. */
        private const val CAPTURE_WAKELOCK_MS = 480_000L

        // v1.23.92 (the "network full but photo never arrived" field fix):
        // the prior settle was a flat 1_200L for ANY live/RT camera session
        // that had just been told to step aside. On EMUI/HarmonyOS/Xiaomi
        // MIUI the camera HAL takes 2-3 s to actually release after
        // Camera2's unbind callback returns, so the immediate rebind races
        // the HAL teardown and the front lens returns null on its FIRST
        // attempt (the second attempt, 900 ms later, usually wins — but the
        // field report was "photo never arrived" because on a cold-started
        // app the SECOND attempt also raced the system service bind). The
        // settle now scales with the manufacturer's known teardown time:
        // EMUI/HarmonyOS = 3.0 s, Xiaomi/MIUI = 2.5 s, others stay at 1.2 s.
        // The screenshot lane is unaffected (it does not touch the camera).
        private fun liveCameraSettleMs(): Long =
            PhotoUploadPlanner.liveCameraSettleMs(
                android.os.Build.MANUFACTURER, android.os.Build.BRAND
            )
        // v1.23.68 (the 2026-11-17 "83 s wait" field report): 330 K -> 240 K.
        // The raw cap is the ONLY knob the kid's uplink time scales with —
        // a ~330 K photo rides the wire as a ~440 K enc3 envelope, and on
        // the field phone's weak 4G uplink that alone is 20-40 s per photo
        // EVEN ON the BRIDGE_NOW fast lane (the bridge is no longer the
        // bottleneck; the BYTES are). 240 K raw ≈ 320 K envelope ≈ -27%
        // uplink time per photo. The quality loop simply compresses one
        // step harder at the same 1600 px; on a phone-screen preview the
        // difference is invisible. Doc-limit margin IMPROVES too: 2 x 320 K
        // + fields ≈ 650 K, far inside the 1 MiB write limit (was ~885 K).
        private const val MAX_RAW_BYTES = 240_000

        /**
         * Live flag so [DimWakeActivity] knows when the capture is finished
         * and it can let the display go dark again (instead of a fixed,
         * possibly-too-short delay).
         */
        val captureActive = MutableStateFlow(false)

        /** v1.21.5: the RUNNING instance, so RealtimeService /
         *  LiveStreamService can replace a one-shot snapshot the same way
         *  CameraService replaces them (audit N5 — the v1.21.4 conflict
         *  guard was one-directional: starting a realtime camera session
         *  mid-snapshot re-ignited the two-clients-one-camera war). */
        @Volatile private var instance: CameraService? = null
            private set

        /** v1.21.5: true when a one-shot capture is actually in flight —
         *  checked by [stopIfRunning] callers to size their settle delay. */
        val isCapturing: Boolean get() = instance?.captureJob?.isActive == true

        /** v1.21.5: stop a running one-shot snapshot because a NEWER command
         *  (realtime camera / live video) needs the camera. Reports an honest
         *  failure for the displaced signal so the owner's card does not sit
         *  on its wait ceiling. Returns true when something was stopped. */
        fun stopIfRunning(): Boolean {
            val svc = instance ?: return false
            if (svc.captureJob?.isActive != true) return false
            svc.stopForReplacement()
            return true
        }

        /**
         * v1.23.74: the slow-link rescue recompress — decode the captured
         * JPEG and re-encode at [PhotoUploadPlanner]'s smaller target, with
         * a quality ladder and (only if the ladder alone cannot reach it)
         * one downscale pass. The capture-time compressToBase64 budget
         * (~240 KB) stays untouched — healthy channels keep the quality;
         * only a link that ALREADY burned a full 60 s budget pays for the
         * diet. Runs on IO; null on any failure so the caller retries the
         * ORIGINAL bytes.
         *
         * Round 2 fix (camera#4): moved from a private instance member to
         * the companion (internal) and shared with ScreenshotService — its
         * private copy was byte-identical (verified by diff before the
         * move), and two copies of the same ladder drift apart silently.
         */
        internal suspend fun shrinkBase64Jpeg(base64: String): String? =
            withContext(Dispatchers.IO) {
                runCatching {
                    val src = Base64.decode(base64, Base64.DEFAULT)
                    var bmp = BitmapFactory.decodeByteArray(src, 0, src.size)
                        ?: return@runCatching null
                    var out: ByteArray
                    var quality = PhotoUploadPlanner.SHRINK_QUALITY_START
                    do {
                        val bos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                        out = bos.toByteArray()
                        if (out.size <= PhotoUploadPlanner.SHRINK_TARGET_BYTES) break
                        quality -= 10
                    } while (quality >= PhotoUploadPlanner.SHRINK_QUALITY_MIN)
                    if (out.size > PhotoUploadPlanner.SHRINK_TARGET_BYTES) {
                        val w = (bmp.width * PhotoUploadPlanner.SHRINK_DOWNSCALE_FACTOR)
                            .toInt().coerceAtLeast(64)
                        val h = (bmp.height * PhotoUploadPlanner.SHRINK_DOWNSCALE_FACTOR)
                            .toInt().coerceAtLeast(64)
                        val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                        if (scaled !== bmp) {
                            bmp.recycle()
                            bmp = scaled
                        }
                        val bos = ByteArrayOutputStream()
                        bmp.compress(
                            Bitmap.CompressFormat.JPEG,
                            PhotoUploadPlanner.SHRINK_QUALITY_MIN,
                            bos,
                        )
                        out = bos.toByteArray()
                    }
                    bmp.recycle()
                    Base64.encodeToString(out, Base64.DEFAULT)
                }.getOrNull()
            }
    }

    /**
     * Always-RESUMED lifecycle owner that CameraX binds to. The service's
     * own lifecycle never leaves CREATED, and the old activity binding went
     * dormant the moment the display turned off — which is exactly why
     * remote snapshots failed on locked screens. Owning the lifecycle here
     * means the camera streams on OUR terms, display state irrelevant.
     */
    private val cameraLifecycle = ActiveLifecycleOwner()

    private var wakeLock: PowerManager.WakeLock? = null
    private var captureJob: Job? = null

    /**
     * v1.22.10 ("snapshot was fast before"): lens-phase vs upload-phase
     * split. The OLD captureJob stayed active through the UPLOAD joins, so
     * during the whole upload window (up to ~90 s on a slow link) a second
     * snapshot signal hit the `camera_busy` guard and instantly FAILED —
     * exactly the "majhe majhe failed" the owner saw while re-tapping an
     * impatient second command. The camera is actually FREE once both
     * lenses are shot and unbound, so now:
     *   - captureJob covers ONLY the lens phase (bind → shoot → unbind);
     *   - uploads + the completion marker run on the app scope with their
     *     own pendingOps count;
     *   - the service stays foreground (and the wake lock held) until the
     *     LAST op finishes — stopSelf only fires when the count hits zero,
     *     so a second capture starting mid-upload can never be killed by
     *     the first one's teardown.
     */
    private val pendingOps = AtomicInteger(0)

    private fun opsEnter() {
        pendingOps.incrementAndGet()
    }

    private fun opsLeave() {
        if (pendingOps.decrementAndGet() == 0) {
            runCatching { stopSelfClean() }
        }
    }

    /** v1.21.5: the signal whose capture is in flight — so a replacement
     *  stop (RealtimeService / LiveStreamService taking the camera over)
     *  can report an honest failure instead of leaving the owner's card on
     *  its wait ceiling. */
    @Volatile private var activeSignalId: String? = null

    /**
     *  v1.23.77 (deep-audit D-14): PHOTO UPLOADS of the active capture that
     *  are still in flight (front / late-front / back launch sites below
     *  increment synchronously, each upload's finally decrements — the same
     *  balanced-counter discipline as [pendingOps], but photo-specific:
     *  pendingOps also counts the lens phase and the marker op, so it can
     *  never answer "are photos on the wire right now?"). A counter, not
     *  the suggested boolean: a cancel that lands BEFORE the marker op is
     *  queued leaves a boolean latched true forever, and every later
     *  replacement would silently skip its honest failure write.
     */
    private val photosInFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     *  Round 2 fix (camera#1): set the moment a TERMINAL WRITE for the
     *  active signal has been decided (a replacement stop, the pipeline's
     *  own failure paths, or queueing the photo-set marker op — which owns
     *  every remaining verdict). onDestroy's OS-kill salvage write and
     *  stopForReplacement's displaced-failure write both check it so a
     *  second terminal verdict can never stack on a decided one (the
     *  round-1 "two terminal writes, winner undefined" class: a kill
     *  landing while markFailedResilient was mid-write, or a replacement
     *  landing in the marker op's queued-but-unrun window). Reset when a
     *  new capture claims the service.
     */
    @Volatile private var terminalWriteStarted = false

    /** v1.21.5: the owner asked for a NEWER camera command — this capture
     *  steps aside (the same semantics the owner's STOP button would have
     *  produced for the OLD signal). Photos already uploaded stay (the
     *  owner's listener shows them progressively); the missing completion
     *  marker is replaced by an honest failure write. */
    private fun stopForReplacement() {
        val sid = activeSignalId
        // v1.23.77 (deep-audit D-14): only write the replacement failure
        // when NO photo upload is on the wire. The old unconditional write
        // raced the uploads' own terminal writes — the marker op (or the
        // owner's grace ladder) could still land a photoSetComplete/
        // delivered verdict on top of a "failed" status for the SAME
        // signal: two terminal writes, winner undefined. When photos ARE in
        // flight their own completion/failure writes decide the outcome (and
        // the owner's old-kid grace ladder finalizes with whatever arrived);
        // skipping the failure write here is the honest choice.
        // Round 2 fix (camera#1): the guard now also covers the marker op's
        // queued-but-unrun window (terminalWriteStarted) — the old check
        // only counted photo uploads, so a replacement landing between the
        // marker op's queueing and its photoSetComplete/failure write put
        // TWO terminal verdicts on one doc.
        if (sid != null && photosInFlight.get() == 0 && !terminalWriteStarted) {
            terminalWriteStarted = true // Round 2 fix (camera#1)
            reportFailure(sid, "camera_replaced_by_newer_command")
        } else if (sid != null) {
            Log.i(
                TAG,
                "stopForReplacement: a terminal write is already in flight " +
                    "(photos or the marker op) — leaving the verdict to that " +
                    "path for $sid"
            )
        }
        // v1.23.12 (audit 7): cancel the LENS LADDER only, and let pendingOps
        // own the stop. The old direct stopSelfClean() bypassed the drain:
        // a front/back upload still in flight lost its foreground service +
        // wake lock mid-transfer — exactly the screen-off doze-stall the
        // v1.22.14 (audit A1) drain was built to prevent. The cancelled
        // job's own finally calls opsLeave(); the LAST in-flight upload's
        // opsLeave() is the one that stops the service after the transfer
        // lands. Only when NOTHING is in flight (no ladder, no uploads) is
        // there nobody left to call opsLeave() — stop here.
        captureJob?.cancel()
        if (pendingOps.get() == 0) {
            stopSelfClean()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val signalId = intent?.getStringExtra("signalId")
        if (signalId == null) {
            // Started via startForegroundService — we MUST enter the
            // foreground before stopping, or the system crashes the app.
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), cameraFgsType())
            stopSelfClean()
            return START_NOT_STICKY
        }

        if (!hasCameraPermission()) {
            SignalApp.get(this).notificationHelper.showPermissionProblemNotification("camera")
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), cameraFgsType())
            reportFailure(signalId, "camera_permission_missing")
            stopSelfClean()
            return START_NOT_STICKY
        }

        // Enter the foreground. On Android 11+ the CAMERA service type is
        // what entitles a background app to open the camera; ForegroundGate
        // falls back to dataSync if the typed entry is rejected (typically
        // Android 14 while-in-use while the display is off). We still
        // attempt the capture either way — many devices allow it through the
        // fallback type — and the dim-wake retry layer recovers the rest.
        val entered = ForegroundGate.enter(this, NOTIF_ID, buildNotification(), cameraFgsType())
        if (!entered) {
            // v1.23.12 (audit 11): the fixed contract — false means BOTH the
            // typed AND the dataSync entry failed (not "running via fallback"
            // as the old comment assumed). A non-foreground service started
            // via startForegroundService crashes within the 5 s window, so
            // continuing the capture is pointless — fail this signal
            // honestly instead.
            Log.e(TAG, "startForeground failed on both types — failing the capture")
            reportFailure(signalId, "foreground_service_refused")
            stopSelfClean()
            return START_NOT_STICKY
        }

        if (captureJob?.isActive == true) {
            // Round 2 fix (camera#3): a re-delivered start for the SAME
            // signal that is already capturing (FCM redelivery, the
            // sender cold-wake loop re-pushing one signal id, an activity
            // config-change recreation) must be a NO-OP — the in-flight
            // capture IS this command's capture. The old unconditional
            // camera_busy write raced the working capture's own photo /
            // marker writes onto the SAME doc: two terminal verdicts, the
            // v1.23.69 activity-side fix's service-side twin.
            if (signalId == activeSignalId) {
                Log.i(TAG, "duplicate start for the in-flight capture — already capturing")
                return START_NOT_STICKY
            }
            // A capture is already running for an EARLIER signal; don't
            // fight over the camera — tell the sender this one failed fast
            // instead of leaving it waiting forever.
            reportFailure(signalId, "camera_busy")
            return START_NOT_STICKY
        }
        instance = this
        activeSignalId = signalId
        terminalWriteStarted = false // Round 2 fix (camera#1): a new capture claims the verdict lane

        // v1.21.4 (audit F3): a snapshot REPLACES a running LIVE video
        // broadcast / realtime camera session. ProcessCameraProvider is a
        // process-wide singleton: this service's captureCompressed() calls
        // unbindAll() (killing the stream's binding mid-flight) and the
        // stream's own teardown calls unbindAll() back (killing the
        // snapshot's ladder) — the camera war made BOTH fail. The owner
        // asked for the NEW capture, so the old user of the camera steps
        // aside — exactly what the owner's STOP button would have done.
        val hadLiveVideo = com.signal.receiver.live.LiveStreamService.instance != null
        val hadRtCamera = com.signal.receiver.realtime.RealtimeService.instance != null
        runCatching { com.signal.receiver.live.LiveStreamService.stopIfRunningKindUses("video") }
        runCatching { com.signal.receiver.realtime.RealtimeService.stopIfRunningKindUses("camera") }

        acquireWakeLock()
        captureActive.value = true
        opsEnter()
        captureJob = lifecycleScope.launch {
            try {
                // v1.23.92: the settle scales with the camera HAL teardown
                // time of the manufacturer (EMUI/HarmonyOS = 3.0 s, Xiaomi/
                // MIUI = 2.5 s, others 1.2 s) — the flat 1.2 s used to race
                // the HAL teardown on Huawei/Xiaomi phones and silently drop
                // the front photo's first bind (the field "network full but
                // photo never arrived" report).
                val settle = if (hadLiveVideo || hadRtCamera) liveCameraSettleMs() else 0L
                captureAndUpload(signalId, settleMs = settle)
            } finally {
                captureActive.value = false
                opsLeave()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun captureAndUpload(signalId: String, settleMs: Long = 0L) {
        // v1.23.33 (audit M-39, CI compile fix): hoisted out of the try so
        // the CancellationException catch below can reach it and unbind the
        // HAL client on a cancelled capture (stopForReplacement/onDestroy).
        var provider: ProcessCameraProvider? = null
        try {
            if (settleMs > 0L) {
                // v1.21.4 (audit F3): let the just-replaced live/RT camera
                // client finish its unbind before our ladder binds — the
                // HAL refuses two clients and the first bind attempt is the
                // one that used to die in the war.
                delay(settleMs)
            }
            val pm = getSystemService<PowerManager>()
            val screenWasOff = pm?.isInteractive != true
            val app = SignalApp.get(this)

            // ---- Layer 1: fully stealthy — the display stays exactly as is.
            // v1.19.7: each lens gets its OWN retry ladder with escalating
            // settle delays. The old code gave every lens a single bind
            // attempt — and the lens bound ~400 ms after the other lens's
            // shot is the classic victim: several HALs (Vivo / Oppo /
            // Realme ...) refuse the first rebind to the other lens while
            // it is "still closing", so that photo failed silently on
            // those devices (no retry, no dim-wake because the FIRST photo
            // had arrived, no diagnostic).
            // v1.23.5 (owner request): the FRONT lens is captured and
            // uploaded FIRST, the back second — the owner wants the kid's
            // face to be the photo that lands first. The ladder allocation
            // mirrors the old design exactly: the FIRST bind gets 2
            // attempts, and the SECOND bind — the rebind victim, whichever
            // lens it is — keeps the 3-attempt / 400-900-1600 ms protection
            // (that duty simply moved from the front lens to the back).
            provider = acquireProvider()
            // v1.23.92: distinguish the silent failure modes the owner's
            // "network full but photo never arrived" report named. A null
            // provider is NOT a generic "camera_capture_failed" — it is
            // specifically CameraX init timing out (the cold-start FCM
            // push class where the system bind never returns), which the
            // owner's banner should report honestly so the diagnosis is
            // visible instead of masquerading as a camera permission issue.
            if (provider == null) {
                Log.e(
                    TAG,
                    "CameraX provider init timed out — reporting " +
                        "camera_init_timeout (the screenshot lane is " +
                        "unaffected; it does not use ProcessCameraProvider)"
                )
                terminalWriteStarted = true // Round 2 fix (camera#1)
                markFailedResilient(app, signalId, "camera_init_timeout")
                return
            }
            // v1.23.92: provider is non-null here (the guard above returns);
            // smart-cast via !! so captureLensWithRetries gets a definite
            // non-null ProcessCameraProvider (was provider?.let { ... },
            // which is no longer needed after the early-return guard).
            var front = captureLensWithRetries(
                provider!!, CameraSelector.DEFAULT_FRONT_CAMERA, "front", attempts = 2
            )
            // The front photo's upload starts the moment it exists — the
            // owner's app shows photos progressively (v1.19.7), and the
            // back ladder below can legitimately take ~30 s on a stubborn
            // HAL. Front first (v1.23.5) means the kid's face is already
            // on the owner's screen while the back photo fights the rebind.
            var frontOut = PhotoUploadPlanner.Outcome.rejected()
            // v1.22.14 (audit A1): opsEnter() is called SYNCHRONOUSLY at the
            // launch site (NOT as the coroutine's first statement — those run
            // on the IO pool and can sit unscheduled). The old placement let
            // pendingOps transiently hit ZERO between this launch being
            // queued and its body starting: opsLeave() in the lens phase's
            // finally then stopSelf()'d the service, releasing the wake lock
            // while uploads were still queued — on a screen-off phone the CPU
            // dozed mid-upload and photos arrived late or never.
            var frontUploadJob = front?.let { photo ->
                opsEnter()
                photosInFlight.incrementAndGet() // v1.23.77 (deep-audit D-14)
                app.appScope.launch {
                    try {
                        frontOut = uploadPhotoWithRetry(app, signalId, "frontImageBase64", photo.smallBase64)
                    } finally {
                        photosInFlight.decrementAndGet() // v1.23.77 (deep-audit D-14)
                        opsLeave()
                    }
                }
            }
            var back = captureLensWithRetries(
                provider!!, CameraSelector.DEFAULT_BACK_CAMERA, "back", attempts = 3
            )

            // ---- Layer 2: dim-wake retry when EITHER lens is missing.
            // v1.19.6 and earlier required BOTH to be null — a lone
            // front-camera failure was final. Now the missing lens gets
            // one more ladder with the display dimly on (Android 14
            // while-in-use rules and some HALs refuse a camera open with
            // the display fully off). v1.23.5: the front lens is retried
            // FIRST here too, so even a dim-wake pass keeps the front
            // photo first to land.
            if ((front == null || back == null) && screenWasOff) {
                Log.w(
                    TAG,
                    "Missing lens after stealth pass (front=${front != null}, " +
                        "back=${back != null}) — retrying with a dim display wake"
                )
                runCatching {
                    safeStartActivity(Intent(this, DimWakeActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }.onFailure { Log.w(TAG, "DimWakeActivity launch failed", it) }
                delay(1500) // let the near-black activity turn the display on
                if (provider == null) provider = acquireProvider()
                if (provider != null) {
                    if (front == null) {
                        front = captureLensWithRetries(
                            provider, CameraSelector.DEFAULT_FRONT_CAMERA, "front", attempts = 2
                        )
                    }
                    if (back == null) {
                        back = captureLensWithRetries(
                            provider, CameraSelector.DEFAULT_BACK_CAMERA, "back", attempts = 2
                        )
                    }
                }
            }
            // v1.22.10 FIX (latent since v1.19.7), mirrored to the front
            // lens in v1.23.5: a front photo that only arrived via the
            // dim-wake retry above was captured but NEVER uploaded —
            // frontUploadJob had been built while `front` was still null
            // and nothing ever re-checked it, so the owner's card ended
            // with "front_upload_failed" and no front photo even though
            // the phone HAD shot one. Start the late front upload here;
            // the back upload below still queues behind it, so the front
            // photo remains the first to land.
            val lateFront = front
            if (lateFront != null && frontUploadJob == null) {
                opsEnter() // v1.22.14 (audit A1): synchronous — see front upload above
                photosInFlight.incrementAndGet() // v1.23.77 (deep-audit D-14)
                frontUploadJob = app.appScope.launch {
                    try {
                        frontOut = uploadPhotoWithRetry(app, signalId, "frontImageBase64", lateFront.smallBase64)
                    } finally {
                        photosInFlight.decrementAndGet() // v1.23.77 (deep-audit D-14)
                        opsLeave()
                    }
                }
            }
            // v1.22.3 (audit M): release the camera NOW — every lens capture
            // (including the dim-wake retries above) is done, and the uploads
            // below never need the camera. captureCompressed never unbinds
            // after its shot, so the kid's own camera apps used to stay
            // BLOCKED for the whole upload phase (up to ~2 min of retries on
            // a flaky link) long after both photos existed. v1.22.10: this is
            // also what makes the lens-phase/upload-phase split safe — the
            // moment this returns, a NEW snapshot signal can bind the camera
            // while the old photos upload in the background.
            runCatching { provider?.unbindAll() }
                .onFailure { Log.w(TAG, "camera unbind after capture failed: ${it.message}") }
            var backOut = PhotoUploadPlanner.Outcome.rejected()
            // v1.22.10 ("smooth"), order flipped in v1.23.5: the uploads
            // are SEQUENTIAL, FRONT lens FIRST. Two concurrent ~440 KB
            // base64 writes on one slow uplink split the bandwidth and
            // BOTH arrive at the end (~2T); sequential delivers the FRONT
            // photo — the one the owner actually waits for — in HALF the
            // time (~T) while the back photo's upload overlaps the time
            // the owner spends looking at the front one. The back LADDER
            // above already ran concurrently with the front upload, so the
            // total wall time is unchanged.
            val backUploadJob = back?.let { photo ->
                opsEnter() // v1.22.14 (audit A1): synchronous — see front upload above
                photosInFlight.incrementAndGet() // v1.23.77 (deep-audit D-14)
                app.appScope.launch {
                    try {
                        frontUploadJob?.join()
                        backOut = uploadPhotoWithRetry(app, signalId, "backImageBase64", photo.smallBase64)
                    } finally {
                        photosInFlight.decrementAndGet() // v1.23.77 (deep-audit D-14)
                        opsLeave()
                    }
                }
            }

            // v1.22.10: the marker + the lens-phase exit now run in an
            // app-scope op — captureAndUpload returns right after this
            // launch (the camera is already unbound), so the service's
            // captureJob completes and a NEW snapshot signal can start its
            // own lens phase while these uploads finish in the background.
            // v1.22.14 (audit A1): opsEnter() BEFORE the launch — this is
            // the highest-risk site of the race (captureAndUpload returns
            // immediately after queueing this coroutine, so the lens
            // phase's opsLeave could hit zero before the body ever ran).
            opsEnter()
            // Round 2 fix (camera#1): this op owns every remaining terminal
            // verdict for the signal (photoSetComplete / set failure /
            // both-lens failure) — stamp the decision point synchronously so
            // a replacement stop or the OS-kill salvage in onDestroy can
            // never stack a second verdict on top of it.
            terminalWriteStarted = true
            app.appScope.launch {
                try {
                    frontUploadJob?.join()
                    backUploadJob?.join()

                    val backOk = back != null && backOut.kind == PhotoUploadPlanner.Kind.OK
                    val frontOk = front != null && frontOut.kind == PhotoUploadPlanner.Kind.OK
                    // v1.23.74: per-lens reasons now distinguish the
                    // slow-link timeout ("front_upload_timeout" — the
                    // owner's banner can honestly say "internet too
                    // slow") from a fast server refusal.
                    // v1.23.78: a REFUSED lens carries the relay's honest
                    // token ("front_upload_failed_rate_limited" …) so the
                    // banner can say WHICH refusal it was — the exact
                    // "full network but the relay refused" field report.
                    val frontErr = when {
                        front == null -> "front_capture_failed"
                        else -> PhotoUploadPlanner.lensError("front", frontOut.kind, frontOut.refusalToken)
                    }
                    val backErr = when {
                        back == null -> "back_capture_failed"
                        else -> PhotoUploadPlanner.lensError("back", backOut.kind, backOut.refusalToken)
                    }
                    if (back == null && front == null) {
                        markFailedResilient(app, signalId, "camera_capture_failed")
                    } else if (!backOk && !frontOk) {
                        // Photos exist but NOTHING landed in the cloud — honest
                        // failure so the owner's status watcher stops waiting.
                        // v1.23.74: "photo_upload_timeout" when any lens ran
                        // out of its raised + shrunk-retry budget (the honest
                        // slow-link verdict) vs the old blanket reason.
                        // v1.23.78: a refused set carries the relay's token.
                        val setReason = PhotoUploadPlanner
                            .photoSetFailureReason(
                                frontOut.kind, backOut.kind,
                                backOut.refusalToken ?: frontOut.refusalToken
                            )
                            ?: "photo_upload_failed"
                        Log.e(TAG, "Both photo uploads failed — reporting $setReason")
                        markFailedResilient(app, signalId, setReason)
                    } else {
                        // v1.19.7 completion marker: tells the owner's app the
                        // photo set is FINAL (stop waiting, wipe the cloud
                        // copy) and carries the honest per-lens reason for
                        // any missing photo.
                        val marker = withTimeoutOrNull(8_000L) {
                            app.firestoreRepository.markPhotoSetComplete(signalId, frontErr, backErr)
                        }
                        // v1.23.59 (RT-D): the marker over the bridge — a
                        // bridge-rescued photo set must not leave the
                        // owner's app waiting for a marker that can never
                        // ride the dead direct channel.
                        if (marker == null || marker.isFailure) {
                            runCatching {
                                app.firestoreRepository.markPhotoSetCompleteViaBridge(
                                    signalId, frontErr, backErr
                                )
                            }.onFailure {
                                Log.w(TAG, "photo-set marker bridge write failed: ${it.message}")
                            }
                        }
                        // v1.23.83 (the full-resolution photo round): THE HD
                        // LADDER. The previews are delivered and the marker is
                        // final — NOW the camera's ORIGINAL full-resolution
                        // JPEGs upload to the Worker's R2 media lane (one
                        // object per lens, did-namespaced key) and their
                        // ~60-char ref keys land on this doc. The owner's
                        // preview experience is byte-identical to v1.23.82;
                        // the HD copies REPLACE the owner's saved photos when
                        // they arrive (slow uplinks legitimately take minutes
                        // — the budgets in PhotoUploadPlanner are the honest
                        // ceiling). Runs INSIDE this op's count: pendingOps
                        // keeps the service + its wake lock alive until the
                        // last HD attempt finishes.
                        uploadHdCopies(app, signalId, front, back, frontOk, backOk)
                    }
                } finally {
                    opsLeave()
                }
            }
        } catch (ce: CancellationException) {
            // v1.23.33 (audit M-39): a CANCELLED capture (stopForReplacement
            // / onDestroy) used to rethrow without unbinding — the HAL
            // client stayed bound behind an upload tail and blocked the next
            // camera user, exactly the state v1.22.3 was written against.
            runCatching { provider?.unbindAll() }
                .onFailure { Log.w(TAG, "unbind on cancelled capture failed: ${it.message}") }
            throw ce
        } catch (t: Throwable) {
            // v1.22.3 (audit H4): this pipeline had try/finally with NO
            // catch — a flaky camera HAL answer (provider await() throwing,
            // an OOM mid-bitmap) propagated into lifecycleScope and crashed
            // the WHOLE app. Any surprise now reports an honest failure to
            // the owner and lets the finally below stop the service cleanly.
            // In-flight appScope upload jobs (if any photo existed) keep
            // running and still write their per-lens markers.
            Log.e(TAG, "capture pipeline crashed", t)
            val app = SignalApp.get(this)
            terminalWriteStarted = true // Round 2 fix (camera#1)
            opsEnter() // v1.22.14 (audit A1): synchronous — never queued
            app.appScope.launch {
                try {
                    markFailedResilient(app, signalId, "camera_capture_failed")
                } finally {
                    opsLeave()
                }
            }
        } finally {
            // v1.22.10: the lens phase ends here. captureActive is cleared by
            // the onStartCommand wrapper's finally; the wake lock and the
            // service's lifetime now belong to pendingOps (uploads + marker
            // hold their own counts) — stopSelf fires from opsLeave() when
            // the LAST op finishes, and onDestroy releases the lock.
        }
    }

    /**
     * v1.19.3: one photo, up to 2 attempts (45 s each, 1 s apart — v1.22.10
     * raised the per-attempt ceiling from 30 s for slow uplinks). The
     * Result is CHECKED — a failed write must either retry or end in an
     * honest markSignalFailed, never silence. Returns true when the photo
     * is (or became) visible in Firestore.
     *
     * v1.23.65 (captures-faster round 2) — THE STALL-AWARE LADDER. The
     * owner's 2026-11-16 field state (kid channel "WEAK — 90 stalls,
     * 622 bridge rescues, last stall 1 min ago") proved the photo lane
     * was the one slow organ v1.23.64 never touched: this function's
     * old shape burned BOTH 45 s direct attempts per lens on a channel
     * the phone had just proven dead (front ~91 s, back ~91 s more —
     * the "snapshot nite onek shomoy lagse" report), detected nothing,
     * stamped nothing, kicked nothing. The new ladder keys on
     * CaptureUploadPlanner (the SAME decision the screenshot lane uses):
     *
     *  - stall proven minutes ago  -> NO direct attempt at all, straight
     *    to the bridge (the old ladder just died on this channel; no
     *    heal signal since; the bridge carries the photo in ~2-8 s).
     *  - stall within 20 min       -> one 6 s direct probe (a kicked
     *    channel may have healed — the cheap write still wins), then
     *    the bridge.
     *  - healthy / never stalled   -> 45 s bounded attempt 1 (the
     *    legitimate slow-uplink budget) -> timeout: STAMP the stall +
     *    kick the channel -> 20 s attempt 2 (a fresh channel either
     *    carries the photo fast or is dead — the bridge is strictly
     *    better than a second 45 s stall) -> the bridge.
     *
     * A photo timeout now also STAMPS BridgeTelemetry, so the FIRST
     * snapshot of a freshly-degraded channel arms the 20-min fast lane
     * for every later capture (screenshot included) — the photo path
     * used to contribute no telemetry at all.
     *
     * v1.23.74: returns the honest [PhotoUploadPlanner.Kind] — OK /
     * TIMEOUT (slow link) / REJECTED (fast refusal) — so the photo-set
     * marker can tell the owner's banner "internet too slow" from "the
     * relay refused" instead of the old blanket guess.
     * v1.23.78: returns the full [PhotoUploadPlanner.Outcome] — a
     * REJECTED now carries the relay's refusal token (rate_limited /
     * gone / too_large / app_check / auth) so the banner can say WHICH
     * refusal it was.
     */
    private suspend fun uploadPhotoWithRetry(
        app: SignalApp,
        signalId: String,
        field: String,
        photoBase64: String,
    ): PhotoUploadPlanner.Outcome {
        val stallAgeMs = BridgeTelemetry.millisSinceLastStall()
        when (CaptureUploadPlanner.mode(stallAgeMs)) {
            CaptureUploadPlanner.Mode.BRIDGE_NOW -> {
                Log.i(
                    TAG,
                    "channel stalled ${stallAgeMs ?: 0} ms ago — photo fast lane: " +
                        "no direct attempt, straight to the HTTPS bridge"
                )
                return uploadPhotoViaBridgeBounded(app, signalId, field, photoBase64)
            }
            CaptureUploadPlanner.Mode.PROBE_THEN_BRIDGE -> {
                Log.i(
                    TAG,
                    "channel stalled recently (age ${stallAgeMs} ms) — photo fast " +
                        "lane (6 s probe + bridge)"
                )
                val probe = app.firestoreRepository
                    .updateSignalPhotoBounded(signalId, field, photoBase64, 6_000L)
                if (probe.isSuccess) return PhotoUploadPlanner.Outcome.OK
                if (RealtimeSignaling.isRpcTimeout(probe)) {
                    BridgeTelemetry.noteDirectStall()
                    Log.w(
                        TAG,
                        "photo fast-lane probe timed out — kicking the " +
                            "Firestore channel, then the bridge"
                    )
                    runCatching { RealtimeSignaling.kickChannel() }
                        .onFailure { Log.w(TAG, "channel kick failed: ${it.message}") }
                    BridgeTelemetry.noteKick()
                }
                return uploadPhotoViaBridgeBounded(app, signalId, field, photoBase64)
            }
            CaptureUploadPlanner.Mode.DIRECT_LADDER -> {
                // fall through to the ladder below
            }
        }
        var attempt = 0
        while (attempt < 2) {
            attempt++
            // v1.22.10: 45 s on the FIRST attempt — on the kid phone's
            // real uplink a ~440 KB base64 field write can legitimately
            // take 30-40 s; killing it at 30 s only to retry the SAME
            // bytes from scratch was the "majhe majhe failed" the owner
            // saw on slow-link days. v1.23.65: attempt 2 drops to 20 s —
            // it only runs after attempt 1 TIMED OUT (a stalled channel,
            // not a slow one: Firestore writes complete or hang, they do
            // not trickle) and the kick above it rebuilt the connection;
            // a fresh channel carries the photo fast or the bridge is
            // the strictly better road. 45 + 1 + 20 + bridge stays inside
            // the owner's 90 s photo ceiling where 45 + 45 never did.
            val budgetMs = if (attempt == 1) 45_000L else 20_000L
            val res = app.firestoreRepository
                .updateSignalPhotoBounded(signalId, field, photoBase64, budgetMs)
            if (res.isSuccess) return PhotoUploadPlanner.Outcome.OK
            // v1.23.65: a TIMEOUT (vs. a fast Firestore error) means THIS
            // phone's Firestore gRPC channel is silently stalled — the
            // exact class the screenshot ladder has kicked + stamped since
            // v1.23.37/v1.23.61. Stamp it (arms the 20-min fast lane for
            // every later capture) and kick the channel so the second
            // attempt rides a fresh connection. A fast error does NOT
            // kick — the server answered, the channel is alive.
            if (RealtimeSignaling.isRpcTimeout(res)) {
                BridgeTelemetry.noteDirectStall()
                Log.w(
                    TAG,
                    "photo upload timed out — kicking the Firestore " +
                        "channel before the retry"
                )
                runCatching { RealtimeSignaling.kickChannel() }
                    .onFailure { Log.w(TAG, "channel kick failed: ${it.message}") }
                BridgeTelemetry.noteKick()
            } else {
                Log.w(
                    TAG,
                    "Photo upload attempt $attempt for $field failed" +
                        (if (attempt < 2) " — retrying" else " — going to the bridge")
                )
            }
            if (attempt < 2) delay(1_000)
        }
        return uploadPhotoViaBridgeBounded(app, signalId, field, photoBase64)
    }

    /**
     * v1.23.65: the bridge tail of the photo ladder, one place. v1.23.74
     * (the "network full but photos won't upload" field fix): the tail is
     * now a real LADDER — attempt 1 carries the full-quality envelope at
     * the RAISED 60 s ceiling (a ~440 KB enc3 envelope on a congested BD
     * 4G uplink legitimately needs 35-60 s of pure transfer; the old 40 s
     * ceiling killed the write mid-transfer while "full bars" said
     * nothing about uplink THROUGHPUT). On a TIMEOUT the link proved
     * slow, not dead — the JPEG is shrunk to ~150 KB raw and retried at
     * 45 s (a smaller photo beats no photo). On a FAST REJECT the size
     * is irrelevant — the same bytes retry once after a settle for
     * transient 5xx / rate windows. Returns the honest [Kind] so the
     * completion marker can tell the owner "internet too slow" from
     * "the relay refused".
     */
    private suspend fun uploadPhotoViaBridgeBounded(
        app: SignalApp,
        signalId: String,
        field: String,
        photoBase64: String,
    ): PhotoUploadPlanner.Outcome {
        // ---- attempt 1: full quality, the honest slow-link budget ----
        var t0 = System.currentTimeMillis()
        var viaBridge = withTimeoutOrNull(PhotoUploadPlanner.BRIDGE_A1_OUTER_MS) {
            app.firestoreRepository.updateSignalPhotoViaBridge(
                signalId, field, photoBase64, PhotoUploadPlanner.BRIDGE_A1_INNER_MS
            )
        }
        if (viaBridge != null && viaBridge.isSuccess) {
            Log.i(TAG, "Photo for $field uploaded via HTTPS bridge (attempt 1)")
            return PhotoUploadPlanner.Outcome.OK
        }
        var kind1 = PhotoUploadPlanner.Kind.REJECTED
        var token1: String? = null
        // v1.23.78: the honest failure class. A BridgeRefusalException
        // (the worker ANSWERED with an error body) is a genuine REJECTED
        // carrying the refusal token. ANYTHING else — the transport fold
        // (no HTTP answer: connect fail, the 30 s write gap, the 60 s
        // callTimeout) or the outer withTimeoutOrNull firing — is a LINK
        // verdict: the relay never refused anything, however fast the
        // call died. The old elapsed-time classify() read a 30 s
        // write-gap death as "the relay refused" — the exact "full
        // network tarporo eita bole" lie the owner field-reported; it
        // stays ONLY as the fallback for shapes that carry neither
        // signal (never in practice, belt and braces).
        val refusal1 = (viaBridge?.exceptionOrNull() as? SignalBridgeClient.BridgeRefusalException)?.error
        if (refusal1 != null) {
            kind1 = PhotoUploadPlanner.Kind.REJECTED
            token1 = PhotoUploadPlanner.refusalToken(refusal1)
        } else {
            kind1 = PhotoUploadPlanner.classify(
                System.currentTimeMillis() - t0, PhotoUploadPlanner.BRIDGE_A1_INNER_MS
            )
            if (kind1 == PhotoUploadPlanner.Kind.REJECTED) {
                // no HTTP answer and a fast death — still a LINK failure
                // (DNS / TLS / connect refused / an early write gap), not
                // a refusal; the owner's honest text is the link one.
                kind1 = PhotoUploadPlanner.Kind.TIMEOUT
                token1 = null
            }
        }
        Log.w(
            TAG,
            "Photo bridge attempt 1 for $field failed as ${kind1.name}" +
                (token1?.let { " ($it)" } ?: "") + " after ${System.currentTimeMillis() - t0} ms"
        )
        // v1.23.78: a DETERMINISTIC refusal (rate window / doc gone /
        // oversize field) cannot change its answer on a 3 s settle —
        // skip the doomed retry, save a budget slot and an owner-side
        // wait, and let the honest token reach the banner.
        if (kind1 == PhotoUploadPlanner.Kind.REJECTED &&
            !PhotoUploadPlanner.retryAfterRefusal(token1)
        ) {
            Log.w(
                TAG,
                "Photo for $field refused deterministically ($token1) — " +
                    "skipping the pointless retry"
            )
            return PhotoUploadPlanner.Outcome.rejected(token1)
        }
        // ---- attempt 2: shrunk bytes after a timeout, same bytes after a reject ----
        var bytes = photoBase64
        if (kind1 == PhotoUploadPlanner.Kind.TIMEOUT) {
            val shrunk = shrinkBase64Jpeg(photoBase64)
            if (shrunk != null && shrunk.length < photoBase64.length) {
                bytes = shrunk
                Log.i(
                    TAG,
                    "Photo for $field shrunk to ~${shrunk.length * 3 / 4 / 1024} KB " +
                        "for the slow-link retry"
                )
            }
            // shrink failure (null / not smaller): retry the ORIGINAL bytes —
            // a failed recompress must never cost the retry itself.
        } else {
            delay(PhotoUploadPlanner.REJECT_RETRY_SETTLE_MS)
        }
        t0 = System.currentTimeMillis()
        viaBridge = withTimeoutOrNull(PhotoUploadPlanner.BRIDGE_A2_OUTER_MS) {
            app.firestoreRepository.updateSignalPhotoViaBridge(
                signalId, field, bytes, PhotoUploadPlanner.BRIDGE_A2_INNER_MS
            )
        }
        if (viaBridge != null && viaBridge.isSuccess) {
            Log.i(
                TAG,
                "Photo for $field uploaded via HTTPS bridge attempt 2 " +
                    "(${if (kind1 == PhotoUploadPlanner.Kind.TIMEOUT) "shrunk" else "same-bytes"} retry)"
            )
            return PhotoUploadPlanner.Outcome.OK
        }
        var kind2 = PhotoUploadPlanner.Kind.REJECTED
        var token2: String? = null
        val refusal2 = (viaBridge?.exceptionOrNull() as? SignalBridgeClient.BridgeRefusalException)?.error
        if (refusal2 != null) {
            kind2 = PhotoUploadPlanner.Kind.REJECTED
            token2 = PhotoUploadPlanner.refusalToken(refusal2)
        } else {
            kind2 = PhotoUploadPlanner.classify(
                System.currentTimeMillis() - t0, PhotoUploadPlanner.BRIDGE_A2_INNER_MS
            )
            if (kind2 == PhotoUploadPlanner.Kind.REJECTED) {
                kind2 = PhotoUploadPlanner.Kind.TIMEOUT
                token2 = null
            }
        }
        // The honest dominant verdict: any timeout across the two attempts
        // means the uplink itself was the problem; otherwise the relay
        // refused, and the LAST refusal token wins (the freshest answer).
        return if (kind1 == PhotoUploadPlanner.Kind.TIMEOUT ||
            kind2 == PhotoUploadPlanner.Kind.TIMEOUT
        ) PhotoUploadPlanner.Outcome.TIMEOUT
        else PhotoUploadPlanner.Outcome.rejected(token2 ?: token1)
    }

    // v1.23.74: the slow-link rescue recompress now lives in the companion
    // as the ONE shared implementation — Round 2 fix (camera#4):
    // ScreenshotService carried a byte-identical private twin (verified by
    // diff before the move) and the two copies would drift apart silently.
    // See CameraService.Companion.shrinkBase64Jpeg for the full history.

    /**
     * v1.23.83 (the full-resolution photo round) — THE HD LADDER DRIVER.
     * One lens at a time (front FIRST — the owner's v1.23.5 priority: one
     * fat transfer owns the whole uplink at a time), only for lenses whose
     * PREVIEW upload already succeeded (a lens that could not carry ~440 KB
     * through the doc ladder can never carry 3-5 MB through R2 — the
     * preview IS the link's verdict; skipping is the honest choice, and
     * the owner keeps the preview). Each lens: envelope(original bytes) ->
     * [uploadHdLens]; the between-lens cancellation check honors a
     * replacement capture exactly like every other ladder here.
     */
    private suspend fun uploadHdCopies(
        app: SignalApp,
        signalId: String,
        front: LensShot?,
        back: LensShot?,
        frontOk: Boolean,
        backOk: Boolean,
    ) {
        val did = runCatching {
            app.settingsStore.data.first().deviceId
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: run {
            Log.w(TAG, "HD ladder: no local deviceId — the R2 lane is unreachable, previews stay")
            return
        }
        // v1.23.85 (the "back camera high resolution ashe na" round): the
        // HD ladder's worst case is ~920 s (2 lenses x (240+180) s + 4 ref
        // writes) but the capture chain's wake lock was sized for the
        // PREVIEW chain (480 s). On a slow link the front HD legitimately
        // eats 240-420 s of it, the lock expires UNDER the back lens's
        // upload, doze suspends the CPU mid-transfer, the socket stalls —
        // and the BACK HD copy (always the second upload) never lands
        // while the front's smaller envelope did. Re-arm the lock to the
        // HD budget ([PhotoUploadPlanner.HD_WAKELOCK_MS]) right here, at
        // the moment the preview chain is provably done.
        rearmWakeLockForHd()
        front?.takeIf { frontOk }?.let {
            uploadHdLens(app, signalId, "front", it, did)
        }
        if (!currentCoroutineContext().isActive) return
        back?.takeIf { backOk }?.let {
            uploadHdLens(app, signalId, "back", it, did)
        }
    }

    /**
     * v1.23.83 — ONE lens's HD upload; v1.23.85 — the honest, memory-safe
     * ladder for EVERY sensor size (the "back camera high resolution ashe
     * na" field round: the old same-resolution A2 could never rescue a
     * 50-108 MP back camera, and the single-shot guard gave up where a
     * ladder belongs):
     *   envelope selection (attempt 1's carrier) —
     *     a) the camera's ORIGINAL JPEG bytes verbatim (zero re-encode,
     *        true maximum quality) when it is <=
     *        [PhotoUploadPlanner.HD_VERBATIM_MAX_BYTES] and its envelope
     *        fits the Worker's cap; monsters skip straight to (b) — a
     *        12-20 MB original costs a 40-60 MB in-memory chain (an OOM
     *        the encrypt folds into a silent skip) and no link that
     *        cannot carry 12 MB in 240 s will carry 20 MB either;
     *     b) the GUARD LADDER ([PhotoUploadPlanner.hdGuardDimCandidates]):
     *        full-res [PhotoUploadPlanner.HD_GUARD_QUALITY] re-encode
     *        first, then 8192/6144/5120/4096 px steps — first envelope
     *        under the cap wins (the 4096 floor is still 2.56x the
     *        preview's linear resolution).
     *   attempt 1 — put the chosen envelope at
     *     [PhotoUploadPlanner.HD_PUT_A1_MS]. A create-only 409
     *     already_exists folds into success (the MED-01 discipline).
     *   attempt 2 — on a TIMEOUT the link proved SLOW: a
     *     [PhotoUploadPlanner.HD_A2_QUALITY] re-encode capped at
     *     [PhotoUploadPlanner.HD_A2_MAX_DIM_PX] (the RESOLUTION never
     *     drops for <= 16 MP cameras; monsters land at 4096 px instead
     *     of never landing at all) at [PhotoUploadPlanner.HD_PUT_A2_MS].
     *   attempt 3 — v1.23.87 (the "shudhu 1 ta HD photo ashe" round):
     *     on a SECOND failure a [PhotoUploadPlanner.HD_A3_QUALITY]
     *     re-encode capped at [PhotoUploadPlanner.HD_A3_MAX_DIM_PX]
     *     (2560 px, still 1.6x the preview's linear resolution) at
     *     [PhotoUploadPlanner.HD_PUT_A3_MS] — a ~500-900 KB envelope a
     *     ~30-40 kbps link can genuinely carry, the last-chance rung
     *     that keeps the SECOND lens's HD copy landing on the rural
     *     links where A2's 1.5-2.5 MB still dies.
     *   then — the ~60-char ref key lands on the doc: direct write first,
     *     the bridge as the fallback (the RT-D discipline — a dead direct
     *     channel must not orphan an uploaded HD copy).
     * Every failure is honest and silent-to-the-set: the owner keeps the
     * preview, the R2 object (if any) TTL-sweeps after 7 days.
     */
    private suspend fun uploadHdLens(
        app: SignalApp,
        signalId: String,
        lens: String,
        shot: LensShot,
        did: String,
    ) {
        val field = if (lens == "front") "frontImageRef" else "backImageRef"
        val key = PhotoUploadPlanner.hdPhotoKey(did, signalId, lens, shot.rotationDegrees)
        // v1.23.86 (the "verify both cameras full-area HD" round): the
        // honest per-lens resolution line — what the sensor actually handed
        // us, from a bounds-only probe (no pixel memory). This is the
        // number the owner's "front and back duto tei full resolution ashche
        // kina, puro area niye tole kina" question asks about: ImageCapture
        // runs with NO target resolution, so the HAL hands its FULL native
        // 4:3 frame (the whole sensor area — a 16:9 mode would CROP, and
        // this line would name it on day one). Logged for BOTH lenses on
        // every HD upload.
        val nativeSide = nativeMaxSide(shot.originalBytes)
        Log.i(
            TAG,
            "HD $lens: native capture ${nativeSide} px longest side " +
                "(${shot.originalBytes.size / 1024} KB, rotation ${shot.rotationDegrees}°) " +
                "— full-sensor frame, no crop in this pipeline"
        )
        // ---- choose attempt 1's envelope ----
        var envelope: String? = null
        var usedGuard = false
        if (shot.originalBytes.size <= PhotoUploadPlanner.HD_VERBATIM_MAX_BYTES) {
            envelope = encryptHdEnvelope(shot.originalBytes)
            if (envelope != null && PhotoUploadPlanner.hdNeedsGuardReencode(envelope.length)) {
                Log.i(
                    TAG,
                    "HD $lens: verbatim envelope ${envelope.length} chars over the cap — " +
                        "the guard ladder"
                )
                envelope = null
            }
        } else {
            Log.i(
                TAG,
                "HD $lens: original ${shot.originalBytes.size / 1_000_000} MB over the " +
                    "verbatim ceiling — the guard ladder (memory + slow-link honesty)"
            )
        }
        if (envelope == null) {
            usedGuard = true
            val nativeMax = nativeSide
            for (dim in PhotoUploadPlanner.hdGuardDimCandidates(nativeMax)) {
                if (!currentCoroutineContext().isActive) return
                val candidate = reencodeFullRes(
                    shot.originalBytes, shot.rotationDegrees,
                    PhotoUploadPlanner.HD_GUARD_QUALITY, dim,
                )?.let { encryptHdEnvelope(it) } ?: continue
                if (!PhotoUploadPlanner.hdNeedsGuardReencode(candidate.length)) {
                    envelope = candidate
                    Log.i(TAG, "HD $lens: guard ladder landed at ${dim} px (${candidate.length} chars)")
                    break
                }
            }
            if (envelope == null) {
                Log.w(
                    TAG,
                    "HD $lens: still over the R2 cap after the whole guard ladder — the preview stays"
                )
                return
            }
        }
        var put = MediaLaneClient.put(app, key, envelope, PhotoUploadPlanner.HD_PUT_A1_MS)
        if (put.isFailure) {
            // Honor a replacement capture between attempts (the R-4 rule).
            if (!currentCoroutineContext().isActive) return
            Log.w(
                TAG,
                "HD $lens: upload failed (${put.exceptionOrNull()?.message}) — " +
                    "rescue retry at ${PhotoUploadPlanner.HD_A2_QUALITY} quality, " +
                    "capped at ${PhotoUploadPlanner.HD_A2_MAX_DIM_PX} px"
            )
            val reencoded = reencodeFullRes(
                shot.originalBytes, shot.rotationDegrees,
                PhotoUploadPlanner.HD_A2_QUALITY, PhotoUploadPlanner.HD_A2_MAX_DIM_PX,
            )?.let { encryptHdEnvelope(it) }
            if (reencoded != null && reencoded.length < envelope.length) {
                envelope = reencoded
                put = MediaLaneClient.put(app, key, envelope, PhotoUploadPlanner.HD_PUT_A2_MS)
            } else if (reencoded == null && usedGuard) {
                // The guard already re-encoded once and even the A2 re-encode
                // failed (OOM-class) — nothing left to try honestly.
                Log.w(TAG, "HD $lens: A2 re-encode failed after the guard — the preview stays")
                return
            }
        }
        if (put.isFailure) {
            // v1.23.87: the LAST-CHANCE rung. A1 and A2 both failed on a
            // link that cannot carry even the 4096 px diet — one more
            // honest step down (2560 px / q82, ~500-900 KB) still lands a
            // genuinely bigger-than-preview copy where the old ladder
            // landed nothing (the "shudhu 1 ta HD ashe" field shape: the
            // front lens's smaller envelope landed, the back's never did).
            if (!currentCoroutineContext().isActive) return
            Log.w(
                TAG,
                "HD $lens: second failure (${put.exceptionOrNull()?.message}) — " +
                    "last-chance retry at ${PhotoUploadPlanner.HD_A3_QUALITY} quality, " +
                    "capped at ${PhotoUploadPlanner.HD_A3_MAX_DIM_PX} px"
            )
            val a3 = reencodeFullRes(
                shot.originalBytes, shot.rotationDegrees,
                PhotoUploadPlanner.HD_A3_QUALITY, PhotoUploadPlanner.HD_A3_MAX_DIM_PX,
            )?.let { encryptHdEnvelope(it) }
            if (a3 != null && a3.length < envelope.length) {
                envelope = a3
                put = MediaLaneClient.put(app, key, envelope, PhotoUploadPlanner.HD_PUT_A3_MS)
            }
        }
        if (put.isFailure) {
            Log.w(
                TAG,
                "HD $lens: R2 upload failed three times (${put.exceptionOrNull()?.message}) — " +
                    "the owner keeps the preview"
            )
            return
        }
        val ref = app.firestoreRepository.updateSignalImageRefBounded(
            signalId, field, key, PhotoUploadPlanner.HD_REF_WRITE_MS
        )
        if (ref.isSuccess) {
            Log.i(TAG, "HD $lens: R2 copy + ref landed for $signalId")
            return
        }
        Log.w(
            TAG,
            "HD $lens: direct ref write failed (${ref.exceptionOrNull()?.message}) — the bridge"
        )
        val bridged = runCatching {
            app.firestoreRepository.updateSignalImageRefViaBridge(signalId, field, key)
        }.getOrNull()
        if (bridged?.isSuccess == true) {
            Log.i(TAG, "HD $lens: ref landed via the bridge for $signalId")
        } else {
            Log.w(
                TAG,
                "HD $lens: ref write failed on both lanes — the R2 copy sits " +
                    "orphaned until the 7-day TTL sweep (the preview stays)"
            )
        }
    }

    /** v1.23.83 — the HD envelope (enc3 of the raw bytes). Null = crypto
     *  not ready / failure (an OOM on a monster payload folds here too —
     *  runCatching catches Throwable) — the caller's ladder handles it. */
    private suspend fun encryptHdEnvelope(bytes: ByteArray): String? =
        runCatching {
            PayloadCrypto.awaitRealKey()
            PayloadCrypto.encryptToPayload(bytes)
        }.onFailure { Log.w(TAG, "HD envelope encrypt failed: ${it.message}") }
            .getOrNull()

    /** v1.23.85 — the JPEG's native longest side, bounds-decode only
     *  (zero pixel memory). 0 when the bytes do not decode. */
    private fun nativeMaxSide(jpegBytes: ByteArray): Int = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        maxOf(opts.outWidth, opts.outHeight)
    } catch (t: Throwable) {
        Log.w(TAG, "native side probe failed: ${t.message}")
        0
    }

    /**
     * v1.23.83 — the full-RESOLUTION re-encode (decode, bake the
     * capture-time rotation, compress at [quality]); v1.23.85: the decode
     * is now SUBSAMPLED to [maxDim] (the [decodeScaled] bounds-first +
     * inSampleSize discipline the preview has always used). The old
     * native-size decode of a 100 MP-class monster was a ~400 MB ARGB
     * allocation — an instant OOM on every phone, which the catch folded
     * into a silent skip (yet another "back camera HD never lands"
     * path). At [maxDim] = 4096 the decode peaks around ~110-160 MB
     * (survivable on 3 GB+ phones; an OOM is still caught honestly as
     * null and the ladder simply moves on / the preview stays).
     * Used by the guard ladder and the A2 rescue — NEVER by the verbatim
     * happy path (attempt 1 uploads the original bytes as-is). Null on
     * any failure means "keep the preview", never a crash.
     */
    private fun reencodeFullRes(
        jpegBytes: ByteArray,
        rotationDegrees: Int,
        quality: Int,
        maxDim: Int,
    ): ByteArray? =
        try {
            val bmp = decodeScaled(jpegBytes, maxDim) ?: return null
            val upright = if (rotationDegrees % 360 != 0) {
                val m = android.graphics.Matrix().apply {
                    postRotate(rotationDegrees.toFloat())
                }
                val rotated = runCatching {
                    Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                }.getOrNull()
                if (rotated != null && rotated !== bmp) bmp.recycle()
                rotated ?: bmp
            } else bmp
            val bos = ByteArrayOutputStream()
            upright.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            upright.recycle()
            bos.toByteArray()
        } catch (oom: OutOfMemoryError) {
            Log.e(TAG, "HD re-encode OOM — the preview stays", oom)
            null
        } catch (t: Throwable) {
            Log.e(TAG, "HD re-encode failed", t)
            null
        }

    /** CameraX provider, or null when init times out (logged). */
    private suspend fun acquireProvider(): ProcessCameraProvider? =
        withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
            // NOTE: inside withTimeoutOrNull's lambda, `this` is the
            // CoroutineScope — the service must be named explicitly.
            ProcessCameraProvider.getInstance(this@CameraService).await()
        } ?: run {
            Log.e(TAG, "CameraX init timed out")
            null
        }

/**
 * v1.23.83 (the full-resolution photo round) — ONE lens's shot, BOTH
 * payloads:
 *  - [smallBase64]: the 1600 px / ~240 KB preview that rides the command
 *    doc (the existing ladder, unchanged — instant display, old-app
 *    compat, the 1 MiB doc budget);
 *  - [originalBytes] + [rotationDegrees]: the camera's FULL-SENSOR JPEG
 *    verbatim (what the owner actually asked for — a clear, full-
 *    resolution photo). It uploads to the Worker's R2 media lane AFTER
 *    the set completes and the doc only ever carries the ~60-char ref
 *    key; the owner's watcher replaces the saved preview with this copy
 *    when it lands.
 */
data class LensShot(
    val smallBase64: String,
    val originalBytes: ByteArray,
    val rotationDegrees: Int,
)

/**
 * v1.19.7: ONE lens, up to [attempts] tries with escalating settle
 * delays (250 / 900 / 1600 ms — v1.23.68: attempt 1 dropped 400 ms ->
 * 250 ms; the FIRST bind of a freshly-acquired provider faces no
 * rebind race, and 150 ms comes straight off the owner-perceived
 * front-photo latency on every snapshot. The rebind-protection delays
 * for attempts 2-3 are untouched). Rebinding to the OTHER lens right
 * after a shot is the flakiest moment of the whole pipeline — several
 * HALs (Vivo / Oppo / Realme ...) fail the first rebind while the
 * previous camera is still closing, and a single-attempt front shot
 * meant the owner silently lost the front photo forever. Each retry
 * waits longer for the HAL to settle before rebinding.
 * v1.23.83: returns the [LensShot] pair — the small preview AND the
 * original bytes (null when this lens never produced a shot).
 * v1.23.88: attempt 1 captures with the FULL-SENSOR selector
 * ([captureCompressed]'s allowHighRes); every RETRY falls back to
 * CameraX's default selector — a HAL that cannot open the sensor's
 * high-resolution still mode then lands on today's sizes instead of
 * losing the lens, so the worst case is never worse than v1.23.87.
 */
    private suspend fun captureLensWithRetries(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        lens: String,
        attempts: Int,
    ): LensShot? {
        val settleDelays = longArrayOf(250L, 900L, 1600L)
        // v1.23.19: if the owner has blocked this phone's camera, lift the
        // block for THIS owner-ordered capture and restore it right after —
        // blocking the holder's camera must never cost the owner their own
        // view. Null (the default) when no block is active: zero DPM calls,
        // the capture path behaves exactly as before v1.23.19.
        val cameraGate =
            com.signal.receiver.admin.SecurityAdmin.acquireCameraUnblock(this)
        try {
            var attempt = 0
            while (attempt < attempts.coerceAtMost(settleDelays.size)) {
                delay(settleDelays[attempt])
                // v1.23.88: ONLY the first attempt asks for the sensor's
                // high-resolution still sizes; a retry after a failure is
                // the known-good default selector (see captureCompressed).
                val allowHighRes = attempt == 0
                val shot = withTimeoutOrNull(SHOT_TIMEOUT_MS) {
                    runCatching { captureCompressed(cameraProvider, cameraSelector, allowHighRes) }.getOrNull()
                }
                if (shot != null) return shot
                attempt++
                Log.w(
                    TAG,
                    "$lens lens shot failed (attempt $attempt/$attempts)" +
                        (if (attempt < attempts) " — retrying after a longer settle"
                        else " — giving up on this lens")
                )
            }
            return null
        } finally {
            cameraGate?.close()
        }
    }

    /**
     * Bind the given camera, take ONE picture, and return BOTH payloads
     * (v1.23.83): the doc-sized small preview AND the camera's original
     * full-sensor JPEG (kept verbatim for the R2 HD lane — the owner's
     * "clear chhobi dorkar" ask; no re-encode, no downscale, no memory
     * cost — just the byte array the sensor produced).
     * Returns null when that particular shot fails (e.g. no front camera).
     *
     * v1.23.88 (the "HD copy eshechhe kintu shobi onek chhoto" round):
     * [allowHighRes] unlocks the sensor's REAL maximum. THE FIELD FACTS
     * (the owner's 2026-11-20 22:48 screenshots, v1.23.87): front landed
     * 2448x3264 (8 MP) while the back landed 1728x2304 — exactly HALF a
     * 3456x4608 sensor, i.e. the 4 MP BINNED mode — on a phone whose
     * front camera alone resolves 8 MP. THE CAUSE (verified in the
     * androidx.camera:camera-core:1.3.1 sources this round):
     * ImageCapture's DEFAULT selector is RATIO_4_3_FALLBACK_AUTO +
     * HIGHEST_AVAILABLE — but SupportedOutputSizesSorter only appends
     * getHighResolutionOutputSizes() — where HiSilicon/Huawei HALs park
     * the sensor's full still modes (16 MP back, 16 MP front) — when the
     * selector's allowedResolutionMode is
     * PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE (the default is the
     * opposite). "Highest available" therefore meant "highest of the
     * REGULAR list", whose top on the field phone is the binned 4 MP.
     * The fix asks for the high-resolution mode explicitly; every 4:3
     * regular size stays a candidate, so a sensor with no high-res list
     * picks exactly what it picked before. A monster capture is the HD
     * ladder's own problem (A1 verbatim cap, A2 4096 px, A3 2560 px),
     * never the capture's.
     */
    private suspend fun captureCompressed(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        allowHighRes: Boolean = true,
    ): LensShot? = suspendCancellableCoroutine { cont ->
        try {
            cameraProvider.unbindAll()
            val builder = ImageCapture.Builder()
                // v1.22.10 ("snapshot was fast before"): back to
                // MINIMIZE_LATENCY. The v1.21.9 switch to MAXIMIZE_QUALITY
                // engaged each lens's full multi-frame still pipeline — a
                // documented extra 1-3 s PER SHOT (and on several Vivo/Oppo
                // HALs far worse with the display off), so every snapshot
                // gained ~3-8 s before the first byte even left the phone.
                // For a monitoring snapshot a single fast frame at 1600 px
                // is plenty sharp; HDR's marginal detail is not worth the
                // wait the owner explicitly complained about.
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            if (allowHighRes) {
                builder.setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAllowedResolutionMode(
                            ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE
                        )
                        .build()
                )
            }
            val imageCapture = builder.build()
            cameraProvider.bindToLifecycle(cameraLifecycle, cameraSelector, imageCapture)

            imageCapture.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        // A failed shot just yields null — never a crash.
                        // v1.17.4: imageInfo.rotationDegrees is captured
                        // BEFORE close() — reading it after close() throws.
                        val rotation = image.imageInfo?.rotationDegrees ?: 0
                        // v1.23.33 (audit M-42): the callback runs on the
                        // MAIN executor — it now only copies the raw bytes
                        // and closes the image; the whole decode/rotate/
                        // JPEG-encode pipeline (compressToBase64) hops to
                        // the app scope's Default dispatcher. The old
                        // inline call was a full-sensor pipeline on the
                        // main thread, twice per snapshot.
                        val bytes = try {
                            val buffer = image.planes.firstOrNull()?.buffer
                            buffer?.let { b ->
                                ByteArray(b.remaining()).also { b.get(it) }
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "Frame read failed", t)
                            null
                        } finally {
                            runCatching { image.close() }
                        }
                        if (bytes == null) {
                            if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
                            return
                        }
                        SignalApp.get(this@CameraService).appScope.launch {
                            // v1.23.77 (deep-audit D-14): the shot can land
                            // AFTER the capture was abandoned (a replacement
                            // command / teardown cancelled the job this
                            // continuation belongs to). The resume guards below
                            // already no-op on a dead cont, but the full-sensor
                            // decode/rotate/JPEG-encode pipeline would still
                            // run on the app scope for nothing. Skip it the
                            // same way the siblings check cont.isActive (the
                            // ImageProxy itself is already closed above, so
                            // there is no bitmap left to release here).
                            if (!cont.isActive) {
                                Log.i(
                                    TAG,
                                    "Shot arrived after the capture was abandoned — skipping the compress"
                                )
                                return@launch
                            }
                            val b64 = runCatching { compressToBase64(bytes, rotation) }
                                .onFailure { Log.e(TAG, "Frame decode failed", it) }
                                .getOrNull()
                            // v1.23.83: the small preview AND the original
                            // bytes travel together — the preview feeds the
                            // existing doc ladder, the original the HD lane.
                            val shot = b64?.let { LensShot(it, bytes, rotation) }
                            if (cont.isActive) runCatching { cont.resumeWith(Result.success(shot)) }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Log.e(TAG, "Photo capture failed", exception)
                        if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
                    }
                },
            )
        } catch (e: Exception) {
            Log.e(TAG, "Camera binding failed", e)
            if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
        }
    }

    /**
     * Decode + downscale to max 1600px (v1.21.9: was 1280 — 56% more
     * delivered pixels; a 12 MP sensor shot now arrives at 1600x1200
     * instead of 1280x960), rotate by the sensor's rotationDegrees
     * (v1.17.4: BitmapFactory ignores EXIF/rotation metadata, and the
     * recompress below DROPS it — on sensors mounted 90/270° every photo
     * arrived sideways at the owner), then JPEG-encode with a quality loop
     * that keeps the RAW output under ~240 KB (≈320 KB enc3 envelope —
     * v1.23.68 diet: was 330 KB/440 KB; see MAX_RAW_BYTES).
     *
     * Doc-limit math (v1.23.68): TWO photos + the signal fields must fit
     * Firestore's 1 MiB document limit: 2 × 320 KB = 640 KB + ~2 KB of
     * fields + the enc3 crypto prefix ≈ 645 KB — a ~375 KB safety margin
     * (old budget: 2 × 440 KB ≈ 885 KB, only ~160 KB of margin).
     */
    private fun compressToBase64(jpegBytes: ByteArray, rotationDegrees: Int = 0): String? {
        return try {
            val upright = decodeScaled(jpegBytes, MAX_DIM_PX) ?: return null
            var bmp = if (rotationDegrees % 360 != 0) {
                // Apply the capture-time rotation the sensor reported; the
                // recompressed JPEG below has no EXIF, so this is the only
                // place orientation can survive.
                val m = android.graphics.Matrix().apply {
                    postRotate(rotationDegrees.toFloat())
                }
                val rotated = runCatching {
                    android.graphics.Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, m, true)
                }.getOrNull()
                if (rotated != null && rotated !== upright) upright.recycle()
                rotated ?: upright
            } else upright
            var quality = 80
            var out: ByteArray
            do {
                val bos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                out = bos.toByteArray()
                quality -= 15
            } while (out.size > MAX_RAW_BYTES && quality >= 25)
            // v1.23.44 (trio audit SN-2): the quality-25 floor used to be
            // the END of the ladder. A noise-heavy frame (low light,
            // sensor grain, a dirty lens smudge) can still be over
            // MAX_RAW_BYTES at the floor — and TWO such photos in ONE doc
            // blow Firestore's 1 MiB write limit: the write is REJECTED
            // and BOTH photos are lost ("photo_upload_failed", even the
            // one that compressed fine). Still over the cap here? Re-encode
            // the SAME frame at 0.85x the pixel dimensions, floor quality,
            // up to 6 rounds (6 × 0.85 ≈ 0.38x the area — a hard guarantee
            // the payload fits, not a best effort).
            var round = 0
            while (out.size > MAX_RAW_BYTES && round < 6) {
                round++
                val w = (bmp.width * 0.85f).toInt().coerceAtLeast(64)
                val h = (bmp.height * 0.85f).toInt().coerceAtLeast(64)
                val scaled = runCatching {
                    Bitmap.createScaledBitmap(bmp, w, h, true)
                }.getOrNull() ?: break
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 25, bos)
                out = bos.toByteArray()
                if (scaled !== bmp) {
                    bmp.recycle()
                    bmp = scaled
                }
            }
            bmp.recycle()
            Base64.encodeToString(out, Base64.DEFAULT)
        } catch (e: Exception) {
            Log.e(TAG, "Image compression failed", e)
            null
        }
    }

    /** Memory-safe decode: bounds-first + inSampleSize, then exact downscale. */
    private fun decodeScaled(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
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

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    /** Tell the sender the command failed so it stops waiting. */
    private fun reportFailure(signalId: String, reason: String) {
        // v1.22.5 (audit dedup): delegated to the shared SignalApp helper.
        SignalApp.get(this).reportSignalFailure(signalId, reason)
    }

    /**
     * v1.23.59 (RT-D): the honest camera failure with the bridge fallback —
     * a capture that genuinely failed must still tell the owner even when
     * the Firestore channel is dead, or the owner's status watcher burns
     * its whole wait ceiling on a phone that already gave up.
     */
    private suspend fun markFailedResilient(app: SignalApp, signalId: String, reason: String) {
        val direct = withTimeoutOrNull(8_000L) {
            app.firestoreRepository.markSignalFailed(signalId, reason)
        }
        if (direct == null || direct.isFailure) {
            runCatching { app.firestoreRepository.markSignalFailedViaBridge(signalId, reason) }
                .onFailure { Log.w(TAG, "failed-mark bridge write failed: ${it.message}") }
        }
    }

    private fun cameraFgsType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else 0

    /**
     *  Round 2 fix (camera#2): all wake-lock mutation happens under this
     *  guard. rearmWakeLockForHd() runs on the app scope's Default
     *  dispatcher (the HD ladder rides the marker op coroutine) while
     *  onStartCommand/onDestroy touch the same field on main — the old
     *  unsynchronized release/re-acquire pairs could interleave (release
     *  on main, re-acquire on Default) and strand a second held lock that
     *  nobody releases, or make two acquires race past the isHeld check.
     *  JVM monitors are reentrant, so rearm's inner acquire is safe.
     */
    private val wakeLockGuard = Any()

    private fun acquireWakeLock(timeoutMs: Long = CAPTURE_WAKELOCK_MS) {
        synchronized(wakeLockGuard) {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService<PowerManager>() ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SignalReceiver::CameraService",
            ).apply { acquire(timeoutMs) /* v1.23.44 (trio audit CS-1): was 300 s — the worst-case chain (lens ladder ~110 s incl. dim-wake retries + sequential front-then-back uploads, 2 × 45 s × 2 attempts ≈ 180 s) is ~290 s: almost ZERO margin, and on EMUI-class ROMs the tail could doze mid-upload. 480 s holds the whole chain with ~190 s of margin; the normal path still releases early in onDestroy when the service stops. */ }
        }
    }

    /**
     * v1.23.85 (the "back camera high resolution ashe na" round): re-arm
     * the CPU wake lock to the HD ladder's own budget
     * ([PhotoUploadPlanner.HD_WAKELOCK_MS], ~= 16.7 min >= the ladder's
     * ~920 s worst case). Called right before the HD ladder starts — the
     * preview chain's 480 s lock (sized for the preview ladder alone,
     * v1.23.44 CS-1) expired mid-BACK-lens-HD on slow links (the front
     * lens's smaller envelope had already landed), doze suspended the
     * CPU mid-transfer, the stalled socket burned its whole budget and
     * the BACK HD copy never arrived. The service is still foreground
     * (pendingOps holds it) — only the lock's timeout needed the HD size.
     */
    private fun rearmWakeLockForHd() {
        // Round 2 fix (camera#2): the release + re-acquire pair is atomic
        // under the same guard the main-thread paths use — see wakeLockGuard.
        synchronized(wakeLockGuard) {
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            wakeLock = null
            acquireWakeLock(PhotoUploadPlanner.HD_WAKELOCK_MS)
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockGuard) { // Round 2 fix (camera#2)
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            wakeLock = null
        }
    }

    private fun stopSelfClean() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        instance = null
        // v1.23.57 (full audit A-4, the AudioService B9 pattern): the OS
        // killing this FGS mid-capture (battery saver, memory pressure)
        // used to leave the signal doc with NO terminal write — the doc was
        // already marked "delivered", so the owner's photo card sat waiting
        // until its own client-side ceiling. Salvage an honest failure on a
        // scope that survives this service; photos already uploaded remain
        // visible to the owner's listener either way.
        // Round 2 fix (camera#1): the salvage write is now single-shot and
        // verdict-aware. It used to fire unconditionally while the lens
        // phase ran, so it stacked "camera_service_killed" on top of (a) a
        // markFailedResilient already mid-write inside the dying job, (b)
        // the marker op queued on the app scope (which survives this
        // destroy), or (c) an in-flight photo upload — the same double
        // terminal write the v1.23.77 D-14 guard fixed for replacement
        // stops. Skip whenever ANY of those owns the verdict; the owner's
        // grace ladder finalizes with whatever arrived.
        val dyingSignalId = activeSignalId
        val jobStillActive = captureJob?.isActive == true
        if (dyingSignalId != null && jobStillActive &&
            photosInFlight.get() == 0 && !terminalWriteStarted
        ) {
            terminalWriteStarted = true // Round 2 fix (camera#1)
            SignalApp.get(this).appScope.launch {
                runCatching { reportFailure(dyingSignalId, "camera_service_killed") }
            }
        }
        captureJob?.cancel()
        runCatching { cameraLifecycle.destroy() }
        releaseWakeLock()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.camera_service_channel),
            NotificationManager.IMPORTANCE_LOW, // silent — no heads-up, no sound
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

    /** Simple always-active lifecycle owner for CameraX binding. */
    private class ActiveLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry

        init {
            registry.currentState = Lifecycle.State.CREATED
            registry.currentState = Lifecycle.State.STARTED
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun destroy() {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }
}
