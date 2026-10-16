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
import android.media.AudioRecord
import android.media.MediaRecorder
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
import com.signal.receiver.util.Constants
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/**
 * Near-LIVE broadcast service (owner-requested feature).
 *
 * Two modes, one service:
 *  - AUDIO: AudioRecord reads 5-second PCM chunks (8 kHz mono 16-bit ≈ 80 KB),
 *    wraps each in a WAV header and publishes it to Firestore as its own doc
 *    (/signals/{streamId}__c{seq}). The owner's app plays chunks as they
 *    arrive → a live listen with ~6-10 s of latency.
 *  - VIDEO: the FRONT camera takes one compressed JPEG every ~3 s and each
 *    frame becomes a chunk doc → a live photo feed of whoever holds the phone.
 *
 * Why chunk docs instead of WebRTC: no signaling server, no new infra, works
 * through the SAME authenticated Firestore every other feature uses (security
 * stays exactly as high — auth-required rules apply to chunk docs too). The
 * tradeoff is latency, not secrecy.
 *
 * Safety caps (a forgotten stream stops by itself):
 *  - audio: [Constants.LIVE_AUDIO_MAX_CHUNKS] chunks (10 min)
 *  - video: [Constants.LIVE_VIDEO_MAX_FRAMES] frames (~4.5 min)
 * The owner's STOP LIVE button (a normal `stop` signal) also stops it.
 *
 * Chunk docs carry NO targetDeviceId, so they never appear in any history
 * list, and the sender deletes each chunk after playing it.
 */
class LiveStreamService : LifecycleService() {

    companion object {
        private const val TAG = "LiveStream"
        private const val NOTIF_ID = 2005
        private const val CHANNEL_ID = "live_stream"

        const val EXTRA_KIND = "kind"
        const val KIND_AUDIO = "audio"
        const val KIND_VIDEO = "video"

        /** Live handle so SignalHandler can stop a running stream on `stop`. */
        @Volatile var instance: LiveStreamService? = null
            private set

        fun stopIfRunning() {
            instance?.stopFromRemote()
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var streamJob: Job? = null
    private var audioRecord: AudioRecord? = null

    // ---- video-only state ----
    private val cameraLifecycle = ActiveLifecycleOwner()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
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

        val entered = ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs(kind))
        if (!entered) Log.w(TAG, "typed FGS rejected — running via fallback type")

        // One stream at a time: a previous stream (if any) is replaced.
        stopStreamInternally()
        instance = this
        acquireWakeLock()

        streamJob = lifecycleScope.launch {
            try {
                // `this` = this coroutine's scope — passed down so the stream
                // loops can check isActive (a plain suspend member function
                // has NO CoroutineScope receiver of its own).
                if (kind == KIND_AUDIO) streamAudio(signalId, this)
                else streamVideo(signalId, this)
            } finally {
                releaseMic()
                stopSelfClean()
            }
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- audio

    /**
     * Continuous near-live audio: read PCM in 5 s chunks, wrap as WAV,
     * publish. WAV keeps the sender-side playback trivial (MediaPlayer plays
     * it natively) at the cost of some bytes — 8 kHz mono ≈ 16 KB/s.
     */
    @SuppressLint("MissingPermission") // checked in onStartCommand
    private suspend fun streamAudio(streamId: String, scope: CoroutineScope) {
        val sampleRate = 8000
        val chunkSamples = sampleRate * Constants.LIVE_AUDIO_CHUNK_SEC
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuf, chunkSamples * 2)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            ).also { audioRecord = it }
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord init failed", e)
            reportFailure(streamId, "live_audio_init_failed")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            reportFailure(streamId, "live_audio_init_failed")
            return
        }

        record.startRecording()
        val pcm = ShortArray(chunkSamples)
        var seq = 0
        try {
            while (scope.isActive && seq < Constants.LIVE_AUDIO_MAX_CHUNKS) {
                // Fill the chunk (read may need several calls).
                var filled = 0
                while (filled < chunkSamples && scope.isActive) {
                    val n = record.read(pcm, filled, chunkSamples - filled)
                    if (n <= 0) break
                    filled += n
                }
                if (filled <= 0) break

                val wav = wavBytes(pcm.copyOf(filled), sampleRate)
                val b64 = Base64.encodeToString(wav, Base64.DEFAULT)
                SignalApp.get(this).firestoreRepository
                    .writeLiveChunk(streamId, seq, KIND_AUDIO, b64)
                seq++
            }
        } finally {
            runCatching { record.stop() }
            releaseMic()
        }
        Log.i(TAG, "Live audio finished after $seq chunks")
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

    /** Front-camera live photo feed: one compressed JPEG every ~3 s. */
    private suspend fun streamVideo(streamId: String, scope: CoroutineScope) {
        val provider = withTimeoutOrNull(15_000L) {
            ProcessCameraProvider.getInstance(this@LiveStreamService).await()
        } ?: run {
            reportFailure(streamId, "live_video_camera_init_failed")
            return
        }

        var seq = 0
        while (scope.isActive && seq < Constants.LIVE_VIDEO_MAX_FRAMES) {
            val b64 = withTimeoutOrNull(10_000L) {
                captureFrame(provider)
            }
            if (b64 != null) {
                SignalApp.get(this).firestoreRepository
                    .writeLiveChunk(streamId, seq, KIND_VIDEO, b64)
                seq++
            }
            delay(Constants.LIVE_VIDEO_FRAME_INTERVAL_MS)
        }
        runCatching { provider.unbindAll() }
        Log.i(TAG, "Live video finished after $seq frames")
    }

    /** Take one front-camera picture, compressed well under 100 KB. */
    private suspend fun captureFrame(provider: ProcessCameraProvider): String? =
        suspendCancellableCoroutine { cont ->
            try {
                provider.unbindAll()
                val imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                provider.bindToLifecycle(
                    cameraLifecycle, CameraSelector.DEFAULT_FRONT_CAMERA, imageCapture
                )
                imageCapture.takePicture(
                    ContextCompat.getMainExecutor(this),
                    object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            val b64 = try {
                                val buffer = image.planes.firstOrNull()?.buffer
                                val bytes = buffer?.let { b ->
                                    ByteArray(b.remaining()).also { b.get(it) }
                                }
                                bytes?.let { compressFrame(it) }
                            } catch (t: Throwable) {
                                Log.e(TAG, "frame decode failed", t); null
                            } finally {
                                runCatching { image.close() }
                            }
                            if (cont.isActive) runCatching { cont.resumeWith(Result.success(b64)) }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            Log.e(TAG, "frame capture failed", exception)
                            if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
                        }
                    },
                )
            } catch (e: Exception) {
                Log.e(TAG, "camera binding failed", e)
                if (cont.isActive) runCatching { cont.resumeWith(Result.success(null)) }
            }
        }

    /** Downscale to 640 px + JPEG quality loop, capped at ~60 KB raw. */
    private fun compressFrame(jpegBytes: ByteArray): String? = try {
        val bmp = decodeScaled(jpegBytes, 640) ?: return null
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

    // ---------------------------------------------------------------- misc

    fun stopFromRemote() {
        lifecycleScope.launch(Dispatchers.Default) { stopStreamInternally() }
    }

    private fun stopStreamInternally() {
        streamJob?.cancel()
        streamJob = null
        releaseMic()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun reportFailure(signalId: String, reason: String) {
        val app = SignalApp.get(this)
        app.appScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                app.firestoreRepository.markSignalFailed(signalId, reason)
            }
        }
    }

    private fun typedFgs(kind: String?): Int = when {
        kind == KIND_VIDEO && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        else -> 0
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::LiveStream",
        ).apply { acquire(11 * 60_000L) /* covers the 10-min audio cap */ }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    private fun stopSelfClean() {
        instance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopStreamInternally()
        runCatching { cameraLifecycle.destroy() }
        releaseWakeLock()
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
