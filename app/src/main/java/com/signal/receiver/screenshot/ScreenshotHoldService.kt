package com.signal.receiver.screenshot

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.util.LiveStream
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * v1.23.14 — SCREENSHOT ESCORT + WARM-HOLD (owner report: "onek shomoy
 * realtime tarpor Snapshot abar screenshot kaj kore na... kintu 2 pashei
 * onek valo net").
 *
 * THE RESEARCH FINDING this service closes:
 *
 * Every capture/command path in this app runs under its own dataSync
 * foreground service AND keeps a warm-hold alive after the work — camera
 * photos (CameraService), audio (AudioService), location, call recording,
 * file browse/download (FileService), realtime (RealtimeService). The
 * repo's own documented experience (FileService, LiveStreamService):
 * without that hold the ROM freezes the process ~30 s after each command
 * and the NEXT command "sits in the push queue for minutes" — EMUI's
 * cached-process freeze. The ONE-SHOT SCREENSHOT was the only path with
 * NEITHER: the capture rides the accessibility binding, and the
 * ~430 KB base64 upload runs as a bare appScope coroutine guarded only by
 * a PARTIAL wake lock (CPU yes — process priority and network access, no).
 *
 * That gap was invisible while some OTHER service happened to be
 * warm-holding the process, and it bites exactly in the owner's reported
 * window: a realtime session ends, RealtimeService's 4-minute warm-hold
 * expires (or EMUI kills the idle process outright), the owner taps
 * Snapshot — FCM wakes a CACHED process, the capture still works (the
 * accessibility binding delivers it), but the big Firestore write now
 * runs inside a process the OS is free to freeze/throttle, stalls past
 * the 2 x 30 s upload window, and the owner reads "check the receiver
 * phone's internet connection" while both sides have perfect network.
 *
 * THE FIX — the same treatment every other command already gets:
 *  • [escort] — called the moment a one-shot screenshot command is
 *    accepted: lifts the process to a legal dataSync foreground service
 *    for the whole capture ladder + upload (network unrestricted, EMUI
 *    cannot freeze mid-write), exactly like a photo upload.
 *  • The hold then tapers to the standard [LiveStream.LIVE_WARM_HOLD_MS]
 *    grace every other service uses, so the owner's SECOND tap (and any
 *    command that follows a realtime session's own hold expiring) lands
 *    on a warm process instead of the frozen one.
 *
 * Failure of the escort NEVER fails the screenshot: a rejected
 * startForegroundService (Android 12+ cached-start restriction, ROM
 * quirk) is logged and the capture proceeds exactly as it did before
 * this service existed — strictly no regression.
 *
 * Disguise note: like FileService (the template), this declares NO
 * android:label — it inherits the application label ("Google Play
 * service" on the kid build) and reuses the neutral camera_service
 * notification strings, so the kid phone shows the same quiet
 * "syncing"-family notification the file browser already shows.
 */
class ScreenshotHoldService : LifecycleService() {

    companion object {
        private const val TAG = "ScreenshotHold"
        private const val NOTIF_ID = 2009
        private const val CHANNEL_ID = "sync_hold"

        /**
         * How long the process must stay foreground for one screenshot
         * command: the 3-attempt capture ladder with its wake settles
         * (~15 s worst case) + compress + the 2 x 30 s upload attempts
         * + slack. After that the hold tapers into the shared
         * [LiveStream.LIVE_WARM_HOLD_MS] grace (see [onStartCommand]).
         */
        private const val ESCORT_MS = 90_000L

        /**
         * v1.23.14: escort the process through ONE screenshot command.
         * Safe from any thread (FCM handler coroutine, accessibility
         * main thread); best-effort by design — a false return means
         * "no escort, capture proceeds as before", never a failure.
         */
        fun escort(context: Context): Boolean {
            val app = context.applicationContext
            return runCatching {
                ContextCompat.startForegroundService(
                    app,
                    Intent(app, ScreenshotHoldService::class.java),
                )
                true
            }.onFailure {
                Log.w(TAG, "screenshot escort refused (proceeding unprotected): ${it.message}")
            }.getOrDefault(false)
        }
    }

    /** Re-armed on every start; cancelled in onDestroy. */
    private var stopJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val entered = ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs())
        if (!entered) {
            // Both foreground attempts refused — nothing this service
            // can protect; leave quietly (the screenshot path runs on,
            // exactly its pre-v1.23.14 behavior).
            Log.e(TAG, "startForeground failed on both types — dropping escort")
            stopSelf()
            return START_NOT_STICKY
        }
        // Re-arm: a newer escort resets the clock (an owner tapping
        // Snapshot twice must never see the hold from tap #1 expire
        // under tap #2's upload).
        stopJob?.cancel()
        stopJob = lifecycleScope.launch {
            delay(ESCORT_MS)
            Log.i(TAG, "screenshot escort window over — tapering into the shared warm-hold")
            // Taper, not stop: after the escort window the process
            // stays warm for the standard grace every other service
            // uses, so the NEXT command (second tap, the snapshot the
            // owner sends right after a realtime session's own hold
            // expired) lands on a live process.
            delay(LiveStream.LIVE_WARM_HOLD_MS - ESCORT_MS)
            Log.i(TAG, "screenshot warm-hold over — stopping")
            stopSelfClean()
        }
        return START_NOT_STICKY
    }

    private fun stopSelfClean() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopJob?.cancel()
        stopJob = null
        super.onDestroy()
    }

    private fun typedFgs(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        else 0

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
}
