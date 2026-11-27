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
 * Ensures the app's notification channels exist on Android 8+.
 * (Round 2 fix alarm#2: now FOUR — the silent alarm-FGS twin joined
 * MESSAGE / ALARM / SERVICE; see CHANNEL_ALARM_FGS below.)
 *
 * Each channel maps cleanly to a UX-level concern:
 *  - MESSAGE: standard importance for notifications shown when an incoming
 *    signal is type "message". Pop visible by default.
 *  - ALARM: max importance + bypasses DND (NotificationManager.IMPORTANCE_HIGH
 *    triggers a heads-up notification). Used as the launching channel for the
 *    full-screen intent. Sound is set to the system alarm sound so it goes
 *    through STREAM_ALARM, not STREAM_NOTIFICATION. (Round 2 fix alarm#2:
 *    no notification posts here anymore — the alarm FGS posts on the SILENT
 *    [CHANNEL_ALARM_FGS] twin below. This channel is kept only because
 *    channels are immutable after creation and its audit-history creation
 *    code is preserved.)
 *  - SERVICE: low importance. Used by the foreground AlarmService for the
 *    sticky notification that's required to keep the service alive.
 *    (Historical — nothing actually posts on it; the alarm FGS posts on
 *    CHANNEL_ALARM_FGS since the Round 2 alarm#2 fix.)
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

        // Round 2 fix (alarm#2 + alarm#low10): the SILENT twin of
        // CHANNEL_ALARM for the alarm FOREGROUND-SERVICE notification. The
        // ringing notification used to post on CHANNEL_ALARM, which carries
        // the system alarm sound + a vibration pattern — so the system rang
        // its OWN alarm sound and pattern ON TOP of AlarmAudioManager's
        // looping MediaPlayer and VibrationManager's waveform (double sound
        // + double vibration at alarm start, plus a stray alarm blip from
        // the one-frame stop/contract notification). Sound + vibration are
        // owned by the service's managers; the notification must be silent.
        // A NEW channel id is required because channels are immutable after
        // creation — which also retires the low10 concern: CHANNEL_ALARM's
        // captured-at-creation ringtone can never diverge from the
        // MediaPlayer's live default again, because nothing posts on it.
        // The twin keeps IMPORTANCE_HIGH (heads-up + full-screen-intent
        // eligibility) and the guarded DND bypass.
        val alarmFgsChannel = NotificationChannel(
            CHANNEL_ALARM_FGS,
            context.getString(com.signal.receiver.R.string.channel_alarm),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(com.signal.receiver.R.string.channel_alarm_desc)
            setShowBadge(false)
            enableVibration(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            // Same SDK guard as CHANNEL_ALARM above (minSdk 26 vs API 28+).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                setBypassDnd(true)
            }
            setSound(null, null)
        }
        nm.createNotificationChannel(alarmFgsChannel)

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

    companion object {
        /** Round 2 fix (alarm#2): SILENT high-importance channel the alarm
         *  foreground-service notification posts on — see ensureChannels().
         *  Lives here (not in Constants) so the fix stays inside the
         *  notification area. */
        const val CHANNEL_ALARM_FGS = "channel.alarm.fgs"
    }
}
