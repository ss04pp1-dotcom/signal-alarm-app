package com.signal.receiver.blackout

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * v1.23.63 BLACKOUT — the armed-state holder.
 *
 * A started-foreground service whose ONLY job is process priority: while
 * the blackout is armed, this service keeps the app's process alive so
 * the overlay window (and the keyguard-covering activity) survive OEM
 * memory pressure and Xiaomi/OPPO task managers — the same reason every
 * capture path in this app rides a foreground service.
 *
 * The foreground type is specialUse (Android 14+): an armed-blackout
 * overlay matches none of the typed categories (no camera, no mic, no
 * location, no media), and targetSdk 34+ REQUIRES a type. On API < 34
 * the legacy type-less startForeground is used (the specialUse bit is
 * unknown there). The notification reuses the camera service's
 * disguised wording — the kid phone's running-services list shows the
 * same "Security Feature Active" line it has shown for every capture
 * service for years.
 *
 * Boot path: BootReceiver starts this service when the persisted armed
 * flag survived a reboot (Android 15+ does not block specialUse from
 * BOOT_COMPLETED; if an OEM does anyway, the presence-tick ensure heals
 * the arm within ~15 min — the phoneMuted discipline).
 */
class BlackoutService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = SignalApp.get(this)
        startInForeground()
        if (!AppMode.KID) {
            stopSelf()
            return START_NOT_STICKY
        }
        // v1.23.63: an EXPLICIT arm start (the controller's ARM paths) must
        // not race the async DataStore flag write — the intent is the
        // command; the flag check below only guards STICKY restarts.
        val armedStart = intent?.getBooleanExtra(EXTRA_ARMED, false) == true
        app.appScope.launch {
            runCatching {
                if (!armedStart) {
                    val s = app.settingsStore.data.first()
                    if (!s.blackoutArmed) {
                        // v1.23.63: a START_STICKY restart (or a race with
                        // the release) must not leave an unarmed holder
                        // burning a notification forever — the release path
                        // stops us, this is the belt-and-braces twin.
                        stopSelf()
                        return@launch
                    }
                    BlackoutController.ensure(app, s.deviceId)
                } else {
                    // The controller already owns the windows; this start is
                    // purely the process-priority holder.
                    Log.i(TAG, "armed holder start")
                }
            }.onFailure {
                Log.w(TAG, "re-arm deferred: ${it.message}")
                if (!armedStart) stopSelf()
            }
        }
        return START_STICKY
    }

    private fun startInForeground() {
        val notification = buildNotification()
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { Log.e(TAG, "startForeground failed: ${it.message}") }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.camera_service_title))
            .setContentText(getString(R.string.camera_service_text))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (nm?.getNotificationChannel(CHANNEL_ID) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Security service",
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = "Keeps a security feature active"
                    setShowBadge(false)
                }
            )
        }
        running = true
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BlackoutService"
        private const val CHANNEL_ID = "channel.blackout"
        private const val NOTIFICATION_ID = 0x63B10 // unique (v1.23.63 BLACKOUT)
        private const val EXTRA_ARMED = "armed"

        @Volatile var running = false
            private set

        /** Start (idempotent) — from the controller's ARM paths. [armed]
         *  marks an EXPLICIT arm start (see onStartCommand). */
        fun ensureStarted(context: Context, armed: Boolean = true) {
            if (running) return
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, BlackoutService::class.java)
                        .putExtra(EXTRA_ARMED, armed),
                )
            }.onFailure { Log.w(TAG, "ensureStarted failed: ${it.message}") }
        }

        /** Stop — the release path (blackout OFF) retires the holder. */
        fun stopIt(context: Context) {
            runCatching { context.stopService(Intent(context, BlackoutService::class.java)) }
        }
    }
}
