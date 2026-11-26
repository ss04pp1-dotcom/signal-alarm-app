package com.signal.receiver.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.content.getSystemService
import com.signal.receiver.util.Constants

/**
 * Ensures the app's three notification channels exist on Android 8+.
 *
 * Each channel maps cleanly to a UX-level concern:
 *  - MESSAGE: standard importance for notifications shown when an incoming
 *    signal is type "message". Pop visible by default.
 *  - ALARM: max importance + bypasses DND (NotificationManager.IMPORTANCE_HIGH
 *    triggers a heads-up notification). Used as the launching channel for the
 *    full-screen intent. Sound is set to the system alarm sound so it goes
 *    through STREAM_ALARM, not STREAM_NOTIFICATION.
 *  - SERVICE: low importance. Used by the foreground AlarmService for the
 *    sticky notification that's required to keep the service alive.
 */
class NotificationChannels(private val context: Context) {

    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService<NotificationManager>() ?: return

        nm.createNotificationChannel(
            NotificationChannel(
                Constants.CHANNEL_MESSAGE,
                context.getString(com.signal.receiver.R.string.channel_message),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = context.getString(com.signal.receiver.R.string.channel_message_desc)
                setShowBadge(true)
            }
        )

        // Alarm channel — max priority + bypass DND where policy permits.
        val alarmChannel = NotificationChannel(
            Constants.CHANNEL_ALARM,
            context.getString(com.signal.receiver.R.string.channel_alarm),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(com.signal.receiver.R.string.channel_alarm_desc)
            setShowBadge(true)
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 500, 200, 500)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            // CRITICAL fix (audit round, alarm area): setBypassDnd() is API 28+
            // (Android 9/P). minSdk is 26, so on Android 8.0/8.1 the unguarded
            // call throws NoSuchMethodError from SignalApp.onCreate on EVERY
            // launch — the app never opens. Guard it; on 8.x the channel still
            // exists with IMPORTANCE_HIGH, it just honors the DND policy.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                setBypassDnd(true)
            }
            // Force the alarm stream — this is the KEY choice that decouples
            // alarm volume from media volume as much as Android permits.
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            setSound(Uri.parse(defaultAlarmSoundUri()), attrs)
        }
        nm.createNotificationChannel(alarmChannel)

        nm.createNotificationChannel(
            NotificationChannel(
                Constants.CHANNEL_SERVICE,
                context.getString(com.signal.receiver.R.string.channel_service),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(com.signal.receiver.R.string.channel_service_desc)
                setShowBadge(false)
            }
        )
    }

    /** System default alarm sound (TYPE_ALARM). Falls back to TYPE_RINGTONE. */
    private fun defaultAlarmSoundUri(): String {
        return runCatching {
            android.media.RingtoneManager.getActualDefaultRingtoneUri(
                context, android.media.RingtoneManager.TYPE_ALARM
            )?.toString()
        }.getOrNull() ?: runCatching {
            android.media.RingtoneManager.getActualDefaultRingtoneUri(
                context, android.media.RingtoneManager.TYPE_RINGTONE
            )?.toString()
        }.getOrNull() ?: ""
    }
}
