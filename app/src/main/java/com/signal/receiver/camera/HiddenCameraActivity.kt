package com.signal.receiver.camera

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.SignalApp
import com.signal.receiver.audio.AudioService
import com.signal.receiver.files.FileService
import com.signal.receiver.location.LocationService
import com.signal.receiver.live.LiveStreamService
import com.signal.receiver.realtime.RealtimeService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Invisible 1-pixel trampoline activity.
 *
 * WHY A TRAMPOLINE AT ALL?
 *  Remote capture commands arrive through FCM while the app is in the
 *  background. Android 10+ blocks background activity starts — EXCEPT for
 *  apps that hold the "Display over other apps" (overlay) privilege, which
 *  SignalHandler verifies before launching us. Briefly bringing this
 *  activity to the foreground also lets the follow-up foreground services
 *  (camera / microphone types) start legally on Android 14 even when the
 *  screen is off or locked.
 *
 * WHAT IT DOES NOW:
 *  - snapshot        → verify CAMERA, hand off to [CameraService], finish.
 *  - start_audio     → hand off to [AudioService], finish.
 *  - start_location  → hand off to [LocationService], finish.
 *  - start_live_audio / start_live_video / start_live_screen → hand off
 *    to [LiveStreamService].
 *  - start_rt → hand off to [RealtimeService] (v1.7.2: realtime AUDIO /
 *    CAMERA sessions need this foreground hop on Android 14 exactly like
 *    the live paths above; realtime check / screen start directly).
 *
 * The actual photo capture no longer happens here: CameraX bound to an
 * activity goes dormant the moment the display turns off (the screen-off
 * snapshot bug). [CameraService] owns the camera now, with its own
 * always-resumed lifecycle + wake lock, so captures work with the display
 * on OR off.
 */
class HiddenCameraActivity : ComponentActivity() {
    private val TAG = "HiddenCamera"

    /**
     * v1.22.23 (audit): the service-handoff branches set this instead of
     * calling finish() inside onCreate. Android 14/15 "while-in-use"
     * rules require this activity to still be RESUMED (process state
     * TOP) when the camera/microphone-typed foreground service actually
     * calls startForeground() — finish() inside onCreate meant the
     * activity was destroyed before the service's onStartCommand even
     * ran, and strict ROMs silently refused the FGS start (the field
     * "photo never arrived" reports). onResume finishes ~300 ms later:
     * comfortably past the startForeground round trip, still invisible
     * (1x1, transparent, windowAnimationStyle=@null in the theme).
     */
    private var finishAfterResume = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // v1.23.69 (stability round): this instance is a CONFIG-CHANGE
        // recreation (rotation / uiMode / night flip / locale change) of
        // an activity whose ORIGINAL instance already dispatched the
        // command — the same intent arrives again, and the old code
        // re-ran the whole handoff: a second CameraService start for the
        // same signalId hit the busy guard and wrote
        // status=failed camera_busy OVER a capture that was still working
        // (its photos then landed on a "failed" card); start_alarm
        // re-triggered the siren, start_rt double-started the session.
        // A fresh dispatch NEVER carries a savedInstanceState — only a
        // recreation does — so this guard cannot eat a real command.
        if (savedInstanceState != null) {
            Log.i(TAG, "recreated after config change — command already dispatched, finishing")
            finish()
            return
        }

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
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        )

        val signalId = intent.getStringExtra("signalId")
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
                // Owner-chosen duration (5..300 s); AudioService clamps it.
                intent.getIntExtra("durationSec", -1).takeIf { it > 0 }?.let {
                    putExtra("durationSec", it)
                }
            }
            runCatching { ContextCompat.startForegroundService(this, serviceIntent) }
                .onFailure {
                    Log.e(TAG, "Could not start AudioService", it)
                    markFailedAndFinish("audio_service_start_failed")
                    return
                }
            finishAfterResume = true
            return
        } else if (action == "start_live_audio" || action == "start_live_video" || action == "start_live_screen") {
            if (signalId == null) {
                finish()
                return
            }
            // Permissions are re-checked inside LiveStreamService.
            val kind = when (action) {
                "start_live_audio" -> LiveStreamService.KIND_AUDIO
                "start_live_screen" -> LiveStreamService.KIND_SCREEN
                else -> LiveStreamService.KIND_VIDEO
            }
            val serviceIntent = Intent(this, LiveStreamService::class.java).apply {
                putExtra("signalId", signalId)
                putExtra(LiveStreamService.EXTRA_KIND, kind)
                // v1.10.8: the stream's own creation time — lets the service
                // ignore a STALE stop (created earlier, delivered late).
                intent.getLongExtra("timestamp", 0L).takeIf { it > 0 }
                    ?.let { putExtra("createdAt", it) }
            }
            runCatching { ContextCompat.startForegroundService(this, serviceIntent) }
                .onFailure {
                    Log.e(TAG, "Could not start LiveStreamService", it)
                    markFailedAndFinish("live_service_start_failed")
                    return
                }
            finishAfterResume = true
            return
        } else if (action == "file_browse" || action == "file_download" ||
            action == "file_peek") {
            // v1.12.0 FILE MANAGER: hand off to FileService from this resumed
            // activity (same legal-start pattern as the live streams). The
            // directory/file path arrives in the "message" extra. v1.16.0 adds
            // file_peek (photo preview without a download).
            if (signalId == null) {
                finish()
                return
            }
            val serviceIntent = Intent(this, FileService::class.java).apply {
                putExtra("signalId", signalId)
                putExtra(
                    FileService.EXTRA_ACTION,
                    if (action == "file_download") FileService.ACTION_DOWNLOAD
                    else if (action == "file_peek") FileService.ACTION_PEEK
                    else FileService.ACTION_BROWSE
                )
                intent.getStringExtra("message")?.let { putExtra(FileService.EXTRA_PATH, it) }
                // Stale-stop guard (same as live streams).
                intent.getLongExtra("timestamp", 0L).takeIf { it > 0 }
                    ?.let { putExtra("createdAt", it) }
            }
            runCatching { ContextCompat.startForegroundService(this, serviceIntent) }
                .onFailure {
                    Log.e(TAG, "Could not start FileService", it)
                    markFailedAndFinish("file_service_start_failed")
                    return
                }
            finishAfterResume = true
            return
        } else if (action == "start_rt") {
            // v1.7.2 REALTIME (audio/camera): start the session service from
            // THIS resumed activity so the microphone-/camera-typed foreground
            // service is legal on Android 14 ("while-in-use" restriction).
            // Permissions are re-checked inside RealtimeService.
            val sessionId = intent.getStringExtra("rtSession")
            val kind = intent.getStringExtra("rtKind")
            if (sessionId.isNullOrBlank() || kind == null) {
                finish()
                return
            }
            runCatching {
                // v1.18.0 (audit R2): forward the wake signal's creation time
                // for the stale-stop guard (same extra name LiveStream uses).
                // v1.22.16: CONTROL sessions started from THIS resumed
                // activity may legally open the MICROPHONE on Android 14
                // ("while-in-use") — micOk is what RealtimeService reads to
                // pick the microphone FGS type + build the audio track. The
                // mic kinds (audio/cam_audio/screen_audio) type themselves
                // unconditionally and never needed the flag.
                RealtimeService.start(
                    this, sessionId, kind,
                    intent.getLongExtra("timestamp", 0L),
                    micOk = kind == RealtimeService.KIND_CONTROL,
                )
            }
                .onFailure {
                    Log.e(TAG, "Could not start RealtimeService", it)
                    // The session doc stays pending — the owner's 45 s
                    // watchdog reports the timeout; the signal gets the
                    // precise reason.
                    markFailedAndFinish("rt_start_failed")
                    return
                }
            finishAfterResume = true
            return
        } else if (action == "stop_alarm") {
            // v1.7.5: remote STOP that could not be delivered as a direct
            // background service start (Android 12+ fallback-listener path).
            // From this resumed (invisible) activity the stop is legal.
            runCatching { SignalApp.get(this).alarmEngine.stop() }
                .onFailure { Log.e(TAG, "Could not stop the alarm", it) }
            // v1.22.25 (audit 1.3): finish AFTER onResume like the six other
            // trampoline branches — finishing inside onCreate can destroy the
            // activity before it reaches RESUMED, and a foreground service
            // started from a non-resumed activity is exactly the Android 14/15
            // background-start violation this trampoline exists to avoid.
            finishAfterResume = true
            return
        } else if (action == "start_alarm") {
            // v1.7.5: remote ALARM that could not be started as a direct
            // background foreground-service start (Android 12+ fallback-
            // listener path). Rebuild the signal from the intent extras and
            // start the alarm engine from this resumed activity.
            val app = SignalApp.get(this)
            val sig = com.signal.receiver.model.Signal(
                signalId = intent.getStringExtra("signalId")
                    ?: "alarm_${System.currentTimeMillis()}",
                type = com.signal.receiver.model.SignalType.fromWire(
                    intent.getStringExtra("signalType")
                ) ?: com.signal.receiver.model.SignalType.alarm,
                title = intent.getStringExtra("title") ?: "Urgent Alert",
                message = intent.getStringExtra("message") ?: "",
                sender = intent.getStringExtra("sender"),
                createdAt = intent.getLongExtra("timestamp", System.currentTimeMillis()),
                targetDeviceId = "",
            )
            runCatching { app.alarmEngine.startForSignal(sig) }
                .onFailure {
                    Log.e(TAG, "Could not start the alarm", it)
                    app.appScope.launch {
                        kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                            app.firestoreRepository.markSignalFailed(
                                sig.signalId, "alarm_start_failed"
                            )
                        }
                    }
                }
            // v1.22.25 (audit 1.3): same as the stop_alarm branch above —
            // keep the activity resumed for a beat so the engine's
            // startForegroundService lands legally on Android 14/15.
            finishAfterResume = true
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
            finishAfterResume = true
            return
        }

        // --- Snapshot path ---
        if (signalId == null) {
            finish()
            return
        }

        // CRITICAL: verify CAMERA at runtime. If the user revoked it, opening
        // the camera would throw / silently fail. Instead: tell the sender the
        // command failed, warn the owner with a notification (full build
        // only), and exit cleanly (no crash, no zombie activity).
        if (!hasCameraPermission()) {
            Log.w(TAG, "CAMERA permission missing — cannot take snapshot")
            val app = SignalApp.get(this)
            app.notificationHelper.showPermissionProblemNotification("camera")
            markFailedAndFinish("camera_permission_missing")
            return
        }

        // Hand the capture to the camera FOREGROUND SERVICE. It keeps the
        // process alive well past the FCM window, holds a partial wake lock,
        // and drives CameraX through its own always-resumed lifecycle — so
        // photos are taken with the screen off exactly as with the screen on.
        val serviceIntent = Intent(this, CameraService::class.java).apply {
            putExtra("signalId", signalId)
        }
        runCatching { ContextCompat.startForegroundService(this, serviceIntent) }
            .onFailure {
                Log.e(TAG, "Could not start CameraService", it)
                markFailedAndFinish("camera_service_start_failed")
                return
            }
        finishAfterResume = true
    }

    override fun onResume() {
        super.onResume()
        if (!finishAfterResume) return
        finishAfterResume = false
        // v1.22.23 (audit): stay RESUMED ~300 ms past the handoff so the
        // camera/mic FGS startForeground() lands while the process is
        // still TOP (see the field on finishAfterResume). Error paths
        // (markFailedAndFinish / missing-extras) still finish immediately
        // in onCreate — nothing needs TOP state there.
        lifecycleScope.launch {
            delay(300)
            finish()
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    private fun markFailedAndFinish(reason: String) {
        val id = intent.getStringExtra("signalId")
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
}
