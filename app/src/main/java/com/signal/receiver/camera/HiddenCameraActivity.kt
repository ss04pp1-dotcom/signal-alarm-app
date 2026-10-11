package com.signal.receiver.camera

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Base64
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.SignalApp
import com.signal.receiver.audio.AudioService
import com.signal.receiver.location.LocationService
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

class HiddenCameraActivity : ComponentActivity() {
    private val TAG = "HiddenCamera"
    private var signalId: String? = null

    private var frontBase64: String? = null
    private var backBase64: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            )
        }

        // Make activity 1x1 pixel and transparent
        window.attributes = window.attributes.apply {
            alpha = 0f
            width = 1
            height = 1
        }
        window.addFlags(
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )

        signalId = intent.getStringExtra("signalId")
        val action = intent.getStringExtra("action")

        if (action == "start_audio") {
            if (signalId == null) {
                finish()
                return
            }
            // RECORD_AUDIO permission is re-checked inside AudioService
            // (defence in depth — SignalHandler already verified it).
            val serviceIntent = Intent(this, AudioService::class.java).apply {
                putExtra("signalId", signalId)
            }
            runCatching { ContextCompat.startForegroundService(this, serviceIntent) }
                .onFailure {
                    Log.e(TAG, "Could not start AudioService", it)
                    markFailedAndFinish("audio_service_start_failed")
                    return
                }
            window.decorView.postDelayed({ finish() }, 1000)
            return
        } else if (action == "start_location") {
            // Location permission is re-checked inside LocationService.
            val serviceIntent = Intent(this, LocationService::class.java).apply {
                signalId?.let { putExtra("signalId", it) }
            }
            runCatching { ContextCompat.startForegroundService(this, serviceIntent) }
                .onFailure {
                    Log.e(TAG, "Could not start LocationService", it)
                    markFailedAndFinish("location_service_start_failed")
                    return
                }
            window.decorView.postDelayed({ finish() }, 1000)
            return
        }

        // --- Snapshot path ---
        if (signalId == null) {
            finish()
            return
        }

        // CRITICAL: verify CAMERA at runtime. If the user revoked it, opening
        // the camera would throw / silently fail. Instead: tell the sender the
        // command failed, warn the owner with a notification, and exit
        // cleanly (no crash, no zombie activity).
        if (!hasCameraPermission()) {
            Log.w(TAG, "CAMERA permission missing — cannot take snapshot")
            val app = SignalApp.get(this)
            app.notificationHelper.showPermissionProblemNotification("camera")
            markFailedAndFinish("camera_permission_missing")
            return
        }

        takePhotos()
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    private fun takePhotos() {
        lifecycleScope.launch {
            try {
                // Guard against CameraX never finishing initialization on some
                // HALs (the old code waited forever, freezing the 1px activity).
                val cameraProvider = withTimeoutOrNull(15_000L) {
                    ProcessCameraProvider.getInstance(this@HiddenCameraActivity).await()
                }
                if (cameraProvider == null) {
                    Log.e(TAG, "CameraX init timed out")
                    markFailedAndFinish("camera_init_timeout")
                    return@launch
                }

                // Back photo first, then front. Small delay between the two so
                // the camera HAL settles after rebinding (avoids black/green
                // frames on the second shot).
                backBase64 = withTimeoutOrNull(10_000L) {
                    captureCompressed(cameraProvider, CameraSelector.DEFAULT_BACK_CAMERA)
                }
                delay(400)
                frontBase64 = withTimeoutOrNull(10_000L) {
                    captureCompressed(cameraProvider, CameraSelector.DEFAULT_FRONT_CAMERA)
                }

                uploadAndFinish()
            } catch (e: Exception) {
                Log.e(TAG, "Camera capture flow failed", e)
                markFailedAndFinish("camera_capture_failed")
            }
        }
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
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            cameraProvider.bindToLifecycle(this, cameraSelector, imageCapture)

            imageCapture.takePicture(
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        // CRASH FIX: this callback used to have try/finally with
                        // NO catch — any decode error (empty planes, weird HAL
                        // buffer) escaped and killed the whole app. Everything
                        // is now contained; a failed shot just yields null.
                        val b64 = try {
                            val buffer = image.planes.firstOrNull()?.buffer
                            val bytes = buffer?.let { b ->
                                ByteArray(b.remaining()).also { b.get(it) }
                            }
                            bytes?.let { compressToBase64(it) }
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
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Camera binding failed", e)
            if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
        }
    }

    /**
     * Decode + downscale to max 1280px, then JPEG-encode with a quality loop
     * that keeps the RAW output under ~260 KB (≈350 KB after Base64), so two
     * photos + the status field always fit inside Firestore's 1 MiB doc limit.
     */
    private fun compressToBase64(jpegBytes: ByteArray): String? {
        return try {
            val bmp = decodeScaled(jpegBytes, MAX_DIM_PX) ?: return null
            var quality = 65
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

    private fun uploadAndFinish() {
        val id = signalId
        val app = SignalApp.get(this)
        if (id == null) {
            finish()
            return
        }
        // Upload on the app-level scope so it survives this activity being
        // destroyed (Doze, screen-off, etc.) while the write is in flight.
        app.appScope.launch {
            withTimeoutOrNull(20_000L) {
                if (frontBase64 == null && backBase64 == null) {
                    app.firestoreRepository.markSignalFailed(id, "camera_capture_failed")
                } else {
                    app.firestoreRepository.updateSignalImages(id, frontBase64, backBase64)
                }
            }
        }
        window.decorView.postDelayed({ finish() }, 500)
    }

    private fun markFailedAndFinish(reason: String) {
        val id = signalId
        val app = SignalApp.get(this)
        if (id != null) {
            app.appScope.launch {
                withTimeoutOrNull(8_000L) {
                    app.firestoreRepository.markSignalFailed(id, reason)
                }
            }
        }
        finish()
    }

    companion object {
        private const val MAX_DIM_PX = 1280
        private const val MAX_RAW_BYTES = 260_000
    }
}
