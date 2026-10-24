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
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream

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
        private const val MAX_RAW_BYTES = 330_000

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

    /** v1.21.5: the signal whose capture is in flight — so a replacement
     *  stop (RealtimeService / LiveStreamService taking the camera over)
     *  can report an honest failure instead of leaving the owner's card on
     *  its wait ceiling. */
    @Volatile private var activeSignalId: String? = null

    /** v1.21.5: the owner asked for a NEWER camera command — this capture
     *  steps aside (the same semantics the owner's STOP button would have
     *  produced for the OLD signal). Photos already uploaded stay (the
     *  owner's listener shows them progressively); the missing completion
     *  marker is replaced by an honest failure write. */
    private fun stopForReplacement() {
        val sid = activeSignalId
        if (sid != null) reportFailure(sid, "camera_replaced_by_newer_command")
        stopSelfClean()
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
        if (!entered) Log.w(TAG, "camera FGS type rejected — running via fallback type")

        if (captureJob?.isActive == true) {
            // A capture is already running for an earlier signal; don't
            // fight over the camera — tell the sender this one failed fast
            // instead of leaving it waiting forever.
            reportFailure(signalId, "camera_busy")
            return START_NOT_STICKY
        }
        instance = this
        activeSignalId = signalId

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
        captureJob = lifecycleScope.launch {
            captureAndUpload(signalId, settleMs = if (hadLiveVideo || hadRtCamera) 1_200L else 0L)
        }
        return START_NOT_STICKY
    }

    private suspend fun captureAndUpload(signalId: String, settleMs: Long = 0L) {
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
            // v1.19.7: each lens now gets its OWN retry ladder with
            // escalating settle delays. The old code gave every lens a
            // single bind attempt — and the FRONT lens, bound ~400 ms
            // after the back shot, is the classic victim: several HALs
            // (Vivo / Oppo / Realme ...) refuse the first rebind to the
            // other lens while it is "still closing", so the front photo
            // failed silently on those devices (no retry, no dim-wake
            // because the back photo HAD arrived, no diagnostic).
            var provider = acquireProvider()
            var back = provider?.let {
                captureLensWithRetries(it, CameraSelector.DEFAULT_BACK_CAMERA, "back", attempts = 2)
            }
            // The back photo's upload starts the moment it exists — the
            // owner's app shows photos progressively (v1.19.7), and the
            // front ladder below can legitimately take ~30 s on a
            // stubborn HAL.
            var backUploaded = false
            val backUploadJob = back?.let { photo ->
                app.appScope.launch {
                    backUploaded = uploadPhotoWithRetry(app, signalId, "backImageBase64", photo)
                }
            }
            var front = provider?.let {
                captureLensWithRetries(it, CameraSelector.DEFAULT_FRONT_CAMERA, "front", attempts = 3)
            }

            // ---- Layer 2: dim-wake retry when EITHER lens is missing.
            // v1.19.6 and earlier required BOTH to be null — a lone
            // front-camera failure was final. Now the missing lens gets
            // one more ladder with the display dimly on (Android 14
            // while-in-use rules and some HALs refuse a camera open with
            // the display fully off).
            if ((front == null || back == null) && screenWasOff) {
                Log.w(
                    TAG,
                    "Missing lens after stealth pass (front=${front != null}, " +
                        "back=${back != null}) — retrying with a dim display wake"
                )
                runCatching {
                    startActivity(Intent(this, DimWakeActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }.onFailure { Log.w(TAG, "DimWakeActivity launch failed", it) }
                delay(1500) // let the near-black activity turn the display on
                if (provider == null) provider = acquireProvider()
                if (provider != null) {
                    if (back == null) {
                        back = captureLensWithRetries(
                            provider, CameraSelector.DEFAULT_BACK_CAMERA, "back", attempts = 2
                        )
                    }
                    if (front == null) {
                        front = captureLensWithRetries(
                            provider, CameraSelector.DEFAULT_FRONT_CAMERA, "front", attempts = 2
                        )
                    }
                }
            }
            var frontUploaded = false
            // v1.22.3 (audit M): release the camera NOW — every lens capture
            // (including the dim-wake retries above) is done, and the uploads
            // below never need the camera. captureCompressed never unbinds
            // after its shot, so the kid's own camera apps used to stay
            // BLOCKED for the whole upload phase (up to ~2 min of retries on
            // a flaky link) long after both photos existed.
            runCatching { provider?.unbindAll() }
                .onFailure { Log.w(TAG, "camera unbind after capture failed: ${it.message}") }
            val frontUploadJob = front?.let { photo ->
                app.appScope.launch {
                    frontUploaded = uploadPhotoWithRetry(app, signalId, "frontImageBase64", photo)
                }
            }

            // Uploads run on the app scope (they survive this service);
            // wait for both before writing the final marker.
            backUploadJob?.join()
            frontUploadJob?.join()

            val backOk = back != null && backUploaded
            val frontOk = front != null && frontUploaded
            app.appScope.launch {
                val frontErr = when {
                    front == null -> "front_capture_failed"
                    !frontUploaded -> "front_upload_failed"
                    else -> null
                }
                val backErr = when {
                    back == null -> "back_capture_failed"
                    !backUploaded -> "back_upload_failed"
                    else -> null
                }
                if (back == null && front == null) {
                    withTimeoutOrNull(8_000L) {
                        app.firestoreRepository.markSignalFailed(signalId, "camera_capture_failed")
                    }
                } else if (!backOk && !frontOk) {
                    // Photos exist but NOTHING landed in the cloud — honest
                    // failure so the owner's status watcher stops waiting.
                    Log.e(TAG, "Both photo uploads failed — reporting photo_upload_failed")
                    withTimeoutOrNull(8_000L) {
                        app.firestoreRepository.markSignalFailed(signalId, "photo_upload_failed")
                    }
                } else {
                    // v1.19.7 completion marker: tells the owner's app the
                    // photo set is FINAL (stop waiting, wipe the cloud
                    // copy) and carries the honest per-lens reason for
                    // any missing photo.
                    withTimeoutOrNull(8_000L) {
                        app.firestoreRepository.markPhotoSetComplete(signalId, frontErr, backErr)
                    }
                }
            }
        } catch (ce: CancellationException) {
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
            app.appScope.launch {
                withTimeoutOrNull(8_000L) {
                    app.firestoreRepository.markSignalFailed(signalId, "camera_capture_failed")
                }
            }
        } finally {
            captureActive.value = false
            releaseWakeLock()
            stopSelfClean()
        }
    }

    /**
     * v1.19.3: one photo, up to 2 attempts (30 s each, 1 s apart). The
     * Result is CHECKED — a failed write must either retry or end in an
     * honest markSignalFailed, never silence. Returns true when the photo
     * is (or became) visible in Firestore.
     */
    private suspend fun uploadPhotoWithRetry(
        app: SignalApp,
        signalId: String,
        field: String,
        photoBase64: String,
    ): Boolean {
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val ok = withTimeoutOrNull(30_000L) {
                app.firestoreRepository.updateSignalPhoto(signalId, field, photoBase64)
            }?.isSuccess == true
            if (ok) return true
            Log.w(TAG, "Photo upload attempt $attempt for $field failed" +
                (if (attempt < 2) " — retrying" else " — giving up on this photo"))
            if (attempt < 2) delay(1_000)
        }
        return false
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
     * v1.19.7: ONE lens, up to [attempts] tries with escalating settle
     * delays (400 / 900 / 1600 ms). Rebinding to the OTHER lens right
     * after a shot is the flakiest moment of the whole pipeline — several
     * HALs (Vivo / Oppo / Realme ...) fail the first rebind while the
     * previous camera is still closing, and a single-attempt front shot
     * meant the owner silently lost the front photo forever. Each retry
     * waits longer for the HAL to settle before rebinding.
     */
    private suspend fun captureLensWithRetries(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
        lens: String,
        attempts: Int,
    ): String? {
        val settleDelays = longArrayOf(400L, 900L, 1600L)
        var attempt = 0
        while (attempt < attempts.coerceAtMost(settleDelays.size)) {
            delay(settleDelays[attempt])
            val shot = withTimeoutOrNull(SHOT_TIMEOUT_MS) {
                runCatching { captureCompressed(cameraProvider, cameraSelector) }.getOrNull()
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
    }

    /**
     * Bind the given camera, take ONE picture, compress it well below the
     * Firestore 1 MiB document limit, and return it as Base64.
     * Returns null when that particular shot fails (e.g. no front camera).
     */
    private suspend fun captureCompressed(
        cameraProvider: ProcessCameraProvider,
        cameraSelector: CameraSelector,
    ): String? = suspendCancellableCoroutine { cont ->
        try {
            cameraProvider.unbindAll()
            val imageCapture = ImageCapture.Builder()
                // v1.21.9: MAXIMIZE_QUALITY — engage the vendor's full
                // still-pipeline (HDR / noise reduction / multi-frame) that
                // MINIMIZE_LATENCY skipped for a few hundred ms of speed.
                // Latency is irrelevant here (no preview to keep smooth);
                // the 10 s per-shot timeout and the retry ladder absorb the
                // extra 1-3 s an HDR shot can take, and the dim-wake worst
                // case is unchanged (it is built from timeouts, not from
                // successful-shot durations).
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .build()
            cameraProvider.bindToLifecycle(cameraLifecycle, cameraSelector, imageCapture)

            imageCapture.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        // A failed shot just yields null — never a crash.
                        // v1.17.4: imageInfo.rotationDegrees is captured
                        // BEFORE close() — reading it after close() throws.
                        val rotation = image.imageInfo?.rotationDegrees ?: 0
                        val b64 = try {
                            val buffer = image.planes.firstOrNull()?.buffer
                            val bytes = buffer?.let { b ->
                                ByteArray(b.remaining()).also { b.get(it) }
                            }
                            bytes?.let { compressToBase64(it, rotation) }
                        } catch (t: Throwable) {
                            Log.e(TAG, "Frame decode failed", t)
                            null
                        } finally {
                            runCatching { image.close() }
                        }
                        if (cont.isActive) runCatching { cont.resumeWith(Result.success(b64)) }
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
     * that keeps the RAW output under ~330 KB (≈440 KB after Base64).
     *
     * Doc-limit math (v1.21.9): TWO photos + the signal fields must fit
     * Firestore's 1 MiB document limit: 2 × 440 KB = 880 KB + ~2 KB of
     * fields + the enc3 crypto prefix ≈ 885 KB — a ~160 KB safety margin.
     * (Old budget: 2 × 347 KB ≈ 700 KB.)
     */
    private fun compressToBase64(jpegBytes: ByteArray, rotationDegrees: Int = 0): String? {
        return try {
            val upright = decodeScaled(jpegBytes, MAX_DIM_PX) ?: return null
            val bmp = if (rotationDegrees % 360 != 0) {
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
        val app = SignalApp.get(this)
        app.appScope.launch {
            withTimeoutOrNull(8_000L) {
                app.firestoreRepository.markSignalFailed(signalId, reason)
            }
        }
    }

    private fun cameraFgsType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else 0

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::CameraService",
        ).apply { acquire(200_000L) /* ~3.3 min cap — covers the v1.19.7 per-lens ladders + the v1.21.5 dim-wake worst case (~44 s) + upload joins */ }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    private fun stopSelfClean() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        instance = null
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
