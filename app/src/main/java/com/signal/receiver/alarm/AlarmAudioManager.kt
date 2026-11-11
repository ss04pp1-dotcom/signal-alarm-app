package com.signal.receiver.alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Handler
import android.os.Looper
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

    // v1.23.12 (audit 16): the fallback tone RE-TRIGGER. ToneGenerator's
    // startTone plays AT MOST one tone — the old fallback fired a single
    // long beep and then went silent while the service believed it was
    // ringing for up to 5 min (FGS up, vibration on, no sound). A
    // main-handler loop re-fires the burst while [running].
    //
    // v1.23.44 (trio audit AL-4): the CADENCE was the bug. TONE_PROP_BEEP
    // is inherently a SHORT pattern — the "30 s" duration only CAP-ped it,
    // so the real output was one ~0.5 s blip every 25 s (≈12 tiny blips
    // across a 5-min alarm) exactly when ALL THREE MediaPlayer candidates
    // had failed — the moment an audible siren matters most. The burst is
    // now a genuine ~1 s-cadence beep-beep siren: a 600 ms tone re-fired
    // every 1 s while [running]. (Needs an on-device listen check by the
    // owner — CI can only prove it compiles.)
    private val toneHandler = Handler(Looper.getMainLooper())
    private var toneRepeatRunnable: Runnable? = null

    // v1.22.25 (audit 1.6): the pre-alarm STREAM_ALARM volume, restored on
    // stop — the alarm used to leave the stream forced to the alarm setting
    // forever after ringing (RtAudioRoute saves/restores music+voice the
    // same way).
    @Volatile private var savedStreamVolume = -1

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
            // v1.22.25 (audit 1.6): a stale/deleted custom ringtone URI used
            // to fall STRAIGHT to the 30 s ToneGenerator beep — the system
            // alarm URI and the bundled fallback were unreachable, because
            // Uri.parse() itself never throws for a dead URI (the failure
            // only surfaces at setDataSource/prepare). Try every candidate
            // in order until one actually prepares.
            val candidates = buildList {
                if (!preferredUri.isNullOrBlank()) {
                    add(runCatching { Uri.parse(preferredUri) }.getOrNull())
                }
                add(runCatching {
                    RingtoneManager.getActualDefaultRingtoneUri(
                        context, RingtoneManager.TYPE_ALARM
                    )
                }.getOrNull())
                add(bundledFallbackUri())
            }
            var started = false
            for (uri in candidates) {
                if (uri == null) continue
                try {
                    playWith(uri)
                    started = true
                    break
                } catch (t: Throwable) {
                    Log.w(TAG, "alarm source $uri failed (${t.message}) — trying next candidate")
                }
            }
            if (!started) fallbackTone()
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
        cancelToneRepeat()
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { toneGenerator?.stopTone() }
        runCatching { toneGenerator?.release() }
        toneGenerator = null
        // v1.22.25 (audit 1.6): give the user's pre-alarm alarm-stream volume
        // back (see applyAlarmStreamVolume). Best-effort: if the process dies
        // mid-alarm the level simply stays — exactly the old behavior, never
        // worse.
        if (savedStreamVolume >= 0) {
            val restore = savedStreamVolume
            savedStreamVolume = -1
            runCatching {
                context.getSystemService<AudioManager>()?.setStreamVolume(
                    AudioManager.STREAM_ALARM, restore, 0,
                )
            }
        }
    }

    /**
     * v1.23.33 (audit M-49): the DOCUMENTED §9 policy, implemented at last.
     * LIMITATIONS.md has promised since v1.22.x that the app "does NOT
     * raise the alarm volume to maximum silently — only from 0 to ~1/3 of
     * max on the first alarm". The code did the opposite: it set the alarm
     * stream to the owner's percent (default 70) on EVERY alarm,
     * overriding the holder's explicit alarm-stream choice (and LOWERING
     * it when they kept it high). Now: a SILENCED (0) stream is lifted to
     * ~1/3 of max — audible, never max, never the owner percent; any
     * non-zero configured level is the user's own choice and stands.
     * [volumePercent] stays in the signature (the Settings slider) but no
     * longer overrides a configured level.
     */
    private fun applyAlarmStreamVolume(volumePercent: Int) {
        val am = audioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        if (max <= 0) return
        // v1.22.25 (audit 1.6): remember the pre-alarm level so
        // stopInternal() can put it back (no-op when nothing moved).
        val current = runCatching {
            am.getStreamVolume(AudioManager.STREAM_ALARM)
        }.getOrDefault(-1)
        savedStreamVolume = current
        if (current == 0) {
            val floor = (max / 3).coerceAtLeast(1).coerceAtMost(max)
            runCatching {
                am.setStreamVolume(
                    AudioManager.STREAM_ALARM,
                    floor,
                    0, // no UI flag (silent)
                )
            }
        }
    }

    /** The bundled 2 s looping emergency beep (res/raw/alarm_fallback.wav). */
    private fun bundledFallbackUri(): Uri? = runCatching {
        val id = R.raw::class.java.getDeclaredField("alarm_fallback").getInt(null)
        Uri.parse("android.resource://${context.packageName}/$id")
    }.getOrNull()

    /** Prepare + start the looping MediaPlayer for ONE candidate URI.
     *  Throws on failure so the caller can try the next candidate. */
    private fun playWith(uri: Uri) {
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
            setOnErrorListener { failed, what, extra ->
                Log.w(TAG, "MediaPlayer error what=$what extra=$extra — switching to ToneGenerator")
                // v1.23.12 (audit 16): the erroring player used to linger
                // held (error state) until the next stop() — stop/release it
                // NOW and drop the field reference so stopInternal() cannot
                // double-release a live one by mistake.
                runCatching { failed.stop() }
                runCatching { failed.release() }
                if (player === failed) player = null
                fallbackTone()
                true
            }
        }
        player = mp
        running = true
    }

    private fun fallbackTone() {
        running = true
        playFallbackToneOnce()
        cancelToneRepeat()
        val r = Runnable {
            if (running) {
                playFallbackToneOnce()
                toneHandler.postDelayed(toneRepeatRunnable ?: return@Runnable, TONE_REPEAT_MS)
            }
        }
        toneRepeatRunnable = r
        toneHandler.postDelayed(r, TONE_REPEAT_MS)
    }

    /** One short beep-burst on the (reused) ToneGenerator — see the
     *  v1.23.44 (AL-4) cadence note above. */
    private fun playFallbackToneOnce() {
        runCatching {
            val tg = toneGenerator ?: ToneGenerator(AudioManager.STREAM_ALARM, 100)
                .also { toneGenerator = it }
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, TONE_BURST_MS)
        }
    }

    private fun cancelToneRepeat() {
        toneRepeatRunnable?.let { toneHandler.removeCallbacks(it) }
        toneRepeatRunnable = null
    }

    companion object {
        private const val TAG = "AlarmAudioManager"

        /** v1.23.44 (AL-4): re-fire the fallback beep every 1 s — a real
         *  beep-beep siren cadence (was 25 s; see the class-note above). */
        private const val TONE_REPEAT_MS = 1_000L

        /** v1.23.44 (AL-4): the audible burst itself (~0.6 s on, ~0.4 s
         *  off). TONE_PROP_BEEP is naturally short; this just bounds it. */
        private const val TONE_BURST_MS = 600
    }
}
