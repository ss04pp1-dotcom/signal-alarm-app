package com.signal.receiver.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class AudioService : LifecycleService() {
    private val TAG = "AudioService"
    private var recorder: MediaRecorder? = null
    private var isRecording = false
    private lateinit var tempFile: File
    private var wakeLock: PowerManager.WakeLock? = null

    private companion object {
        const val NOTIF_ID = 2002
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val signalId = intent?.getStringExtra("signalId")
        if (signalId == null) {
            // startForegroundService() was used — the system requires a
            // startForeground() call before we stop, or it crashes the app.
            ForegroundGate.enter(
                this, NOTIF_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
            stopSelf()
            return START_NOT_STICKY
        }

        // Custom duration chosen by the owner on the Sender screen (default
        // 10 s, clamped to the safe 5..300 s range so the base64 audio stays
        // well under Firestore's 1 MB doc limit).
        val durationSec = (intent.getIntExtra(
            "durationSec", Constants.AUDIO_DURATION_DEFAULT_SEC
        )).coerceIn(Constants.AUDIO_DURATION_MIN_SEC, Constants.AUDIO_DURATION_MAX_SEC)

        // CRITICAL (Android 14+): starting a MICROPHONE-type foreground service
        // while RECORD_AUDIO is revoked throws SecurityException and crashes
        // the whole app. Check first and fail gracefully instead.
        if (!hasMicPermission()) {
            onPermissionMissing(signalId)
            return START_NOT_STICKY
        }

        // The gate ALWAYS calls startForeground() (typed, or the dataSync
        // fallback) — no path out of onStartCommand can crash the app with
        // "did not then call Service.startForeground()".
        val entered = ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        if (!entered) {
            // Rejected — typically Android 14 while-in-use enforcement when
            // the app is in the background without the overlay permission.
            reportFailure(signalId, "microphone_blocked_background")
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeLock(durationSec)
        startRecording(signalId, durationSec)

        return START_NOT_STICKY
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun onPermissionMissing(signalId: String) {
        val app = SignalApp.get(this)
        app.notificationHelper.showPermissionProblemNotification("microphone")
        app.appScope.launch {
            withTimeoutOrNull(8_000L) {
                app.firestoreRepository.markSignalFailed(
                    signalId, "microphone_permission_missing"
                )
            }
        }
        // We were started with startForegroundService, so startForeground()
        // MUST run before we stop — otherwise Android crashes the whole app.
        ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        stopSelf()
    }

    private fun startRecording(signalId: String, durationSec: Int) {
        if (isRecording) return

        tempFile = File(cacheDir, "record_${System.currentTimeMillis()}.3gp")

        recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            recorder?.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                setOutputFile(tempFile.absolutePath)
                prepare()
                start()
            }
            isRecording = true

            // Record for the owner-chosen duration, then upload.
            lifecycleScope.launch(Dispatchers.IO) {
                delay(durationSec * 1000L)
                stopAndUpload(signalId)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            releaseRecorderSafely()
            isRecording = false
            reportFailure(signalId, "audio_recording_failed")
            stopSelf()
        }
    }

    private suspend fun stopAndUpload(signalId: String) {
        if (!isRecording) return
        isRecording = false

        val r = recorder
        recorder = null
        var stoppedCleanly = true
        try {
            r?.stop()
        } catch (e: Exception) {
            stoppedCleanly = false
            Log.e(TAG, "Error stopping recorder", e)
        }
        // ALWAYS release — a thrown stop() used to skip release() and leak
        // the microphone for the rest of the process lifetime.
        try {
            r?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing recorder", e)
        }
        releaseWakeLock()

        val app = application as SignalApp
        val file = tempFile
        val hasUsableAudio = file.exists() && (stoppedCleanly || file.length() > 2048)

        if (hasUsableAudio) {
            try {
                val bytes = file.readBytes()
                if (bytes.isNotEmpty()) {
                    val base64 = Base64.encodeToString(bytes, Base64.DEFAULT)
                    Log.d(TAG, "Uploading audio of size ${bytes.size} bytes for signal $signalId")
                    val result = app.firestoreRepository.updateSignalAudio(signalId, base64)
                    if (result.isFailure) {
                        // The Firestore write itself threw (auth hiccup, disk
                        // issue…). Keep the audio in a durable file queue and
                        // retry automatically once the network is healthy —
                        // the owner asked: "record now, send as soon as there
                        // is network". (When the phone is merely OFFLINE the
                        // Firestore SDK already queues + syncs by itself, so
                        // this path is only the belt-and-braces backup.)
                        queueForRetry(signalId, base64)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error uploading audio", e)
                runCatching {
                    file.takeIf { it.exists() }?.readBytes()?.let {
                        queueForRetry(signalId, Base64.encodeToString(it, Base64.DEFAULT))
                    }
                }
            }
        } else {
            reportFailure(signalId, "audio_recording_failed")
        }
        file.delete()
        stopSelf()
    }

    /** Persist a failed upload so [com.signal.receiver.audio.PendingAudioWorker]
     *  can retry it when connectivity returns. */
    private fun queueForRetry(signalId: String, base64: String) {
        runCatching {
            val dir = File(filesDir, Constants.DIR_PENDING_AUDIO)
            if (!dir.exists()) dir.mkdirs()
            File(dir, "$signalId.b64").writeText(base64)
            PendingAudioWorker.enqueue(this)
            Log.w(TAG, "Audio upload queued for retry ($signalId)")
        }.onFailure { Log.e(TAG, "Could not queue audio for retry", it) }
    }

    /** Tell the sender the command failed so they stop waiting. */
    private fun reportFailure(signalId: String, reason: String) {
        val app = application as SignalApp
        app.appScope.launch {
            withTimeoutOrNull(8_000L) {
                app.firestoreRepository.markSignalFailed(signalId, reason)
            }
        }
    }

    private fun releaseRecorderSafely() {
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
    }

    private fun acquireWakeLock(durationSec: Int = Constants.AUDIO_DURATION_DEFAULT_SEC) {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::AudioService",
        ).apply {
            // recording window + upload margin, scaled to the chosen duration
            acquire((durationSec * 1000L + 60_000L).coerceAtMost(6 * 60_000L))
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    override fun onDestroy() {
        if (isRecording) {
            isRecording = false
            releaseRecorderSafely()
        }
        releaseWakeLock()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "audio_recording",
                "Audio Recording",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Recording ambient audio remotely"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification() = NotificationCompat.Builder(this, "audio_recording")
        .setContentTitle("Security Feature Active")
        .setContentText("Mic is in use...")
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
}
