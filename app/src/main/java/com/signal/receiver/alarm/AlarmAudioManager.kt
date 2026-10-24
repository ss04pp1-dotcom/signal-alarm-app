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
 * - v1.22.3: the alarm stream volume is set from the owner's persisted
 *   Alarm Volume setting on every alarm (default 100% = the old forced-MAX
 *   behavior). A setting of 0% is honored as a deliberately silent alarm.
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

    /** Begin playing the alarm sound on a loop. Idempotent — calling twice is safe.
     *
     *  v1.22.3 (audit correctness): [volumePercent] (0..100) is the OWNER'S
     *  persisted Alarm Volume setting — it used to be ignored completely:
     *  every alarm forced the stream to MAX and the Settings slider wrote a
     *  dead value while this class's own doc claimed the slider worked. The
     *  volume is now applied per alarm; the default keeps the old MAX
     *  behavior for callers that pass nothing.
     */
    fun start(preferredUri: String? = null, volumePercent: Int = 100) {
        try {
            stopInternal()
            applyAlarmStreamVolume(volumePercent)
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
     * v1.22.3 (audit correctness): set the alarm stream volume from the
     * owner's persisted Alarm Volume setting (0..100) instead of blindly
     * forcing MAX — the Settings slider was dead until now. A value ≥ 100
     * still forces MAX (the old "Find My Device" behavior).
     */
    private fun applyAlarmStreamVolume(volumePercent: Int) {
        val am = audioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        if (max > 0) {
            val target = ((max * volumePercent.coerceIn(0, 100)) / 100).coerceIn(0, max)
            runCatching {
                am.setStreamVolume(
                    AudioManager.STREAM_ALARM,
                    target,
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
        // Bundled fallback: a real 2 s looping emergency beep shipped as
        // res/raw/alarm_fallback.wav ( MediaPlayer-safe PCM WAV ). The lookup
        // is reflective so the file can be swapped for any same-named clip.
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
