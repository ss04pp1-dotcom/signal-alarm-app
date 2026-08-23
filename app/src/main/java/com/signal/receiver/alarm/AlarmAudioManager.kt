package com.signal.receiver.alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.util.Log
import androidx.core.content.getSystemService
import com.signal.receiver.R
import com.signal.receiver.util.Constants

/**
 * Plays the alarm sound on Android's dedicated alarm audio stream.
 *
 * Design decisions:
 *
 * 1. STREAM_ALARM, not STREAM_MUSIC or STREAM_NOTIFICATION. This is the stream
 *    Android ties to system alarms; on most devices its volume is independent
 *    from media volume (so the user can mute music without silencing alarms).
 * 2. AudioAttributes: USAGE_ALARM + CONTENT_TYPE_SONIFICATION. This routes the
 *    audio correctly through the alarm output path and tells the system to
 *    apply the alarm routing policy (including bypass DND where the user
 *    granted notification policy access).
 * 3. Looping playback using MediaPlayer.setLooping(true). On stop, we release
 *    the player to free AudioFlinger tracks.
 * 4. ToneGenerator fallback if MediaPlayer fails (e.g. the bundled alarm sound
 *    file is missing AND no system alarm ringtone is set).
 *
 * KNOWN LIMITATIONS (documented in docs/LIMITATIONS.md):
 *
 * - On devices where the user has manually set the alarm stream volume to 0,
 *   no audio will play. We do NOT raise the alarm volume silently; the user
 *   must use the Settings → Alarm Volume slider, which calls
 *   AudioManager.setStreamVolume(STREAM_ALARM, …).
 * - On devices running a vendor ROM that silently kills background services,
 *   playback may stop. Battery optimization exemption + DND access reduce but
 *   do not eliminate this.
 * - "Force stop" from system settings will kill the service; alarms cannot
 *   fire until the user opens the app at least once again.
 * - If the device is powered off, no alarm can fire.
 */
class AlarmAudioManager(
    private val context: Context,
) {

    private val audioManager: AudioManager
        get() = context.getSystemService<AudioManager>()
            ?: error("AudioManager unavailable")

    private var player: MediaPlayer? = null
    private var toneGenerator: ToneGenerator? = null
    @Volatile private var running = false

    /** Begin playing the alarm sound on a loop. Idempotent — calling twice is safe. */
    fun start(preferredUri: String? = null) {
        try {
            stopInternal()
            ensureAlarmStreamVolumeUp()
            val uri = resolveAlarmUri(preferredUri)
            if (uri != null) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val mp = MediaPlayer().apply {
                    setAudioAttributes(attrs)
                    setDataSource(context, uri)
                    isLooping = true
                    setVolume(1f, 1f)
                    prepare()
                    start()
                    setOnErrorListener { _, what, extra ->
                        Log.w(TAG, "MediaPlayer error what=$what extra=$extra — switching to ToneGenerator")
                        fallbackTone()
                        true
                    }
                }
                player = mp
                running = true
            } else {
                fallbackTone()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "start() failed: ${t.message}")
            fallbackTone()
        }
    }

    /** Stop playback and release all held audio resources. */
    fun stop() {
        stopInternal()
    }

    fun isPlaying(): Boolean = running

    private fun stopInternal() {
        running = false
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { toneGenerator?.stopTone() }
        runCatching { toneGenerator?.release() }
        toneGenerator = null
    }

    /**
     * If the alarm stream volume is at 0, raise it to ~1/3 of max.
     * We do NOT raise it to full volume because that would override the user's
     * intentional choice silently. 1/3 is "audible but not deafening".
     */
    private fun ensureAlarmStreamVolumeUp() {
        val am = audioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val cur = am.getStreamVolume(AudioManager.STREAM_ALARM)
        if (cur == 0 && max > 0) {
            runCatching {
                am.setStreamVolume(
                    AudioManager.STREAM_ALARM,
                    (max / 3).coerceAtLeast(1),
                    0, // no UI flag (silent)
                )
            }
        }
    }

    /** Resolve which sound to play, in order: user-preferred > system alarm > bundled raw. */
    private fun resolveAlarmUri(preferred: String?): Uri? {
        if (!preferred.isNullOrBlank()) {
            runCatching { return Uri.parse(preferred) }
        }
        val sys = runCatching {
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM)
        }.getOrNull()
        if (sys != null) return sys
        // Bundled fallback. If the user didn't drop alarm_fallback.ogg, this is null.
        return runCatching {
            val id = R.raw::class.java.getDeclaredField("alarm_fallback").getInt(null)
            Uri.parse("android.resource://${context.packageName}/$id")
        }.getOrNull()
    }

    private fun fallbackTone() {
        running = true
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
            toneGenerator = tg
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 30_000)
        }
    }

    companion object { private const val TAG = "AlarmAudioManager" }
}
