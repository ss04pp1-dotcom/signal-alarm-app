package com.signal.receiver.notification

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import com.signal.receiver.MainActivity
import com.signal.receiver.R
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalType
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.ui.alarm.AlarmActivity
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import java.util.concurrent.atomic.AtomicInteger

/**
 * Centralized notification posting for the app.
 *
 * Notes on Android 13+ (API 33+):
 *  - We MUST have POST_NOTIFICATIONS granted before posting. The
 *    PermissionManager checks this; we also no-op silently if not granted
 *    (because posting without permission is a SecurityException on 13+).
 *  - Full-screen intents: Use setFullScreenIntent. Pre-14, granted
 *    automatically with POST_NOTIFICATIONS. On 14+, the user must opt in via
 *    the system "Display over other apps" → full-screen intent permission.
 */
class NotificationHelper(
    private val context: Context,
    private val settingsStore: SettingsStore,
) {

    private val counter = AtomicInteger(0)

    private val notificationManager: NotificationManager
        get() = context.getSystemService<NotificationManager>()
            ?: error("NotificationManager unavailable")

    /** Show a normal message notification (for type=message, or the "info" half of "both"). */
    fun showMessageNotification(signal: Signal) {
        // KID (sold-device) build: the holder receives NO alerts of any kind
        // except the alarm notification. A message-only signal stays silent
        // (it is still recorded in history and marked delivered).
        if (AppMode.KID) return
        if (!hasPostPermission()) return

        val notificationId = baseNid(signal.signalId.hashCode())

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            context, notificationId, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(context, Constants.CHANNEL_MESSAGE)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(signal.title.ifBlank { context.getString(R.string.app_name) })
            .setContentText(Extensions.truncate(signal.message, 80))
            .setStyle(NotificationCompat.BigTextStyle().bigText(signal.message))
            .setContentIntent(contentPi)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        notifySafe(notificationId, notification)
    }

    /**
     * Post the foreground-service notification for the running alarm, AND wire
     * a full-screen intent that launches AlarmActivity. The full-screen intent
     * only fires when the screen is off or locked (per Android rules).
     */
    fun postAlarmForeground(
        signal: Signal,
        fromTest: Boolean = false,
    ) {
        if (!hasPostPermission()) return
        notifySafe(
            Constants.NID_ALARM_FOREGROUND,
            buildAlarmForegroundForService(signal, fromTest),
        )
    }

    /** Cancel the alarm foreground notification (e.g. when STOP fires). */
    fun cancelAlarmForeground() {
        NotificationManagerCompat.from(context)
            .cancel(Constants.NID_ALARM_FOREGROUND)
    }

    /**
     * Build (but do not post) the foreground notification for the running
     * alarm. Used by AlarmService when it calls startForeground.
     *
     * We expose this separately because startForeground requires us to pass
     * the Notification object directly; posting it again via notify() would
     * double-fire.
     */
    fun buildAlarmForegroundForService(
        signal: Signal,
        isTest: Boolean = false,
        // Round 2 fix (alarm#low3): false suppresses the full-screen intent —
        // used for the one-frame stop/contract notification, which must never
        // flash AlarmActivity on a cold STOP/SNOOZE entry with the screen off.
        withFullScreenIntent: Boolean = true,
    ): Notification {
        val stopPi = com.signal.receiver.receiver.AlarmActionReceiver.pendingIntent(
            context, Constants.ACTION_STOP_ALARM, signal.signalId
        )
        // Round 2 fix (alarm#2): the alarm FGS notification posts on the
        // SILENT high-importance twin channel (see NotificationChannels) —
        // the old CHANNEL_ALARM sound + vibration pattern doubled up with
        // AlarmAudioManager's looping MediaPlayer and VibrationManager's
        // waveform at every alarm start.
        val builder = NotificationCompat.Builder(context, NotificationChannels.CHANNEL_ALARM_FGS)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(signal.title.ifBlank { context.getString(R.string.service_alarm_title) })
            .setContentText(signal.message.ifBlank { context.getString(R.string.service_alarm_text) })
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, context.getString(R.string.service_stop), stopPi)

        if (AppMode.KID) {
            // KID (sold-device) build: the holder must ONLY ever see this
            // notification and its STOP action — never the full-screen
            // AlarmActivity overlay via a full-screen INTENT and never the
            // lock-screen takeover. Sound + vibration still run through the
            // alarm stream via AlarmService, so the alarm is fully audible.
            //
            // v1.22.26 (kid stop): on Android 13+ this notification is
            // INVISIBLE — the stealth contract keeps POST_NOTIFICATIONS
            // ungranted (granting it would surface every silent capture FGS
            // in the shade), so the on-device STOP path is now the
            // full-screen activity AlarmService itself launches
            // (see AlarmService.launchKidStopUi). This notification remains
            // the stop path on Android <= 12, where it shows with no runtime
            // permission, and a harmless extra on 13+.
            val openPi = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.setContentIntent(openPi)
        } else {
            val alarmIntent = Intent(context, AlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra(Constants.EXTRA_SIGNAL_ID, signal.signalId)
                putExtra(Constants.EXTRA_SIGNAL_TYPE, signal.type.name)
                putExtra(Constants.EXTRA_TITLE, signal.title)
                putExtra(Constants.EXTRA_MESSAGE, signal.message)
                putExtra(Constants.EXTRA_SENDER, signal.sender)
                putExtra(Constants.EXTRA_TIMESTAMP, signal.createdAt)
                putExtra(Constants.EXTRA_FROM_NOTIFICATION, true)
                if (isTest) putExtra(Constants.EXTRA_TEST, true)
            }
            val fullScreenPi = PendingIntent.getActivity(
                context, 0, alarmIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.setContentIntent(fullScreenPi)
            // Round 2 fix (alarm#low3): only the RINGING alarm takes over
            // the screen — the one-frame contract notification must not.
            if (withFullScreenIntent) {
                builder.setFullScreenIntent(fullScreenPi, true)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFAULT)
        }
        return builder.build()
    }

    /** Post a one-off test notification (Settings → Test Notification). */
    fun postTestNotification() {
        if (!hasPostPermission()) return
        val openIntent = Intent(context, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            context, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(context, Constants.CHANNEL_MESSAGE)
            .setSmallIcon(R.drawable.ic_check_circle)
            .setContentTitle("Test notification")
            .setContentText("If you can see this, notifications are working.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        notifySafe(Constants.NID_TEST_NOTIFICATION, n)
    }

    /**
     * Heads-up notification shown when a remote command (photo / audio /
     * location) failed because the corresponding runtime permission was
     * revoked. Tapping opens the app, where the MainActivity watchdog
     * immediately re-prompts for the missing permission.
     */
    fun showPermissionProblemNotification(feature: String) {
        // KID (sold-device) build: never alert the holder about internal
        // permission problems. The owner already sees the explicit failure
        // reason on the sender side; this notification exists only to guide
        // the OWNER's own (full build) device back to the settings page.
        if (AppMode.KID) return
        if (!hasPostPermission()) return
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context, Constants.NID_PERMISSION_ALERT, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = "The $feature permission is turned off, so a remote command could not run. " +
            "Tap to re-enable it."
        val n = NotificationCompat.Builder(context, Constants.CHANNEL_MESSAGE)
            .setSmallIcon(R.drawable.ic_error_circle)
            .setContentTitle("Permission required")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        notifySafe(Constants.NID_PERMISSION_ALERT, n)
    }

    /**
     * v1.23.93 PERMISSION WATCHDOG (owner request: "kono permission off
     * hole jeno Notification day owner ke"): a protected phone's heartbeat
     * detected a grant flipping OFF and stamped it into its device doc —
     * tell the owner NOW, with the human names of exactly what went off.
     * Owner build only (the kid build never holds POST_NOTIFICATIONS and
     * must never notify about anything).
     */
    fun showKidPermissionAlert(deviceName: String, missingHuman: List<String>) {
        if (AppMode.KID) return
        if (!hasPostPermission()) return
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val list = missingHuman.joinToString(", ")
        val text = "On $deviceName these permissions turned OFF: $list. " +
            "Open the app on that phone and turn them back on."
        val n = NotificationCompat.Builder(context, Constants.CHANNEL_MESSAGE)
            .setSmallIcon(R.drawable.ic_error_circle)
            .setContentTitle("⚠ Permission turned OFF on $deviceName")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        notifySafe(Constants.NID_KID_PERM_ALERT, n)
    }

    /**
     * v1.23.93 PERMISSION WATCHDOG: every key of the last alert is back ON
     * on the protected phone — the calmer companion notification so the
     * owner knows the phone healed itself (or the holder re-granted).
     */
    fun showKidPermissionRecovered(deviceName: String) {
        if (AppMode.KID) return
        if (!hasPostPermission()) return
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = "All previously-missing permissions are back ON on $deviceName."
        val n = NotificationCompat.Builder(context, Constants.CHANNEL_MESSAGE)
            .setSmallIcon(R.drawable.ic_check_circle)
            .setContentTitle("✓ Permissions back ON on $deviceName")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        notifySafe(Constants.NID_KID_PERM_RECOVERED, n)
    }

    private fun hasPostPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } else true

    private fun notifySafe(id: Int, n: Notification) {
        try {
            NotificationManagerCompat.from(context).notify(id, n)
        } catch (t: SecurityException) {
            // Most likely: POST_NOTIFICATIONS revoked between check and post.
        } catch (t: Throwable) {
            // Never let notification posting crash the app.
        }
    }

    private fun baseNid(seed: Int): Int {
        // Map negative hashCode to positive, and combine with a counter so two
        // different signals with same hashCode do not overwrite each other.
        // v1.22.25 (audit 3.3): `if (seed < 0) -seed` overflows at
        // Int.MIN_VALUE (-Int.MIN_VALUE == Int.MIN_VALUE, still negative) —
        // mask instead, which is exact for every Int.
        val positive = seed and 0x7fffffff
        // v1.23.33 (audit L-66): the COUNTER is bounded too — an unbounded
        // increment could walk the id out of the message range into the
        // alarm/notification ranges and CANCEL one of their live
        // notifications on a busy day.
        // v1.23.57 (full audit K-5): the old 0x6000 modulus was WRONG —
        // 0x1000 + 0xFFE + 0x5FFF = 0x7FFD walks right over
        // NID_ALARM_FOREGROUND (0x7001) / NID_TEST_NOTIFICATION (0x7002) /
        // NID_PERMISSION_ALERT (0x7003). The ceiling must stay below 0x7001.
        // v1.23.77 (deep-audit D-12): the K-5 fix used ADDITIVE spacing
        // (hash + counter), which collides across DISTINCT signals — any
        // (h1 + c1 == h2 + c2) pair, e.g. hash-slot 100/counter 50 vs
        // 120/30 — overwriting one live message with another. Multiplicative
        // spacing gives every (hash slot, counter slot) PAIR its own id:
        // a collision now requires the same hash slot AND the same counter
        // slot. The literal 0x2000 multiplier cannot fit under 0x7001
        // (0x0FFF * 0x2000 ≈ 33.5 M, straight through the fixed ranges), so
        // the counter slot count is the space that remains: 0x0FFF hash
        // slots x 6 counter slots = 0x5FF6 ids, ceiling
        // 0x1000 + 0xFFE*6 + 5 = 0x6FF9 < 0x7001 — the K-5 guarantee holds.
        return Constants.NID_MESSAGE_BASE +
            (positive % 0x0FFF) * 6 +
            (counter.getAndIncrement() % 6)
    }

    /** Quickly check the high-level intent permission (used by UI). */
    fun canUseFullScreenIntent(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            NotificationManagerCompat.from(context).canUseFullScreenIntent()
        } else true
    }
}
