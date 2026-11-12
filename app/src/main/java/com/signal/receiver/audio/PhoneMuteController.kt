package com.signal.receiver.audio

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v1.23.55 REMOTE MUTE — kid side.
 *
 * THE OWNER'S RULE, implemented literally:
 *   "shudhu matro alarm er sound jor kore full hobe, ar kono sound full
 *    hobe na" — ONLY the ALERT alarm is ever forced loud; everything else
 *    the phone can sound is the owner's to silence.
 *
 * Muting zeroes the MUSIC / RING / NOTIFICATION stream volumes (videos,
 * games, ringtones, app notifications). The ALARM stream is NEVER touched:
 * the owner's ALERT must still ring at full volume on a muted phone, and
 * the phone's own clock alarms keep working too. In-call volume
 * (STREAM_VOICE_CALL) is also untouched — the holder must still be able
 * to hear their calls.
 *
 * The pre-mute levels are saved on the FIRST mute and restored on unmute
 * (a re-assert while already muted never overwrites them). The
 * phoneMuted device-doc field is the slow-path source of truth (the
 * callRecOn / camBlockedOn discipline): [ensure] syncs + re-asserts at
 * every presence tick, so a toggle the phone missed while offline still
 * applies within ~15 min, and a volume the holder raised while muted
 * goes quiet again on the next tick.
 *
 * Fully isolated: every entry point is wrapped; a crash here can never
 * touch the monitoring stack sharing the tick. No permission is needed —
 * setStreamVolume to 0 is a plain volume change.
 */
object PhoneMuteController {

    private const val TAG = "PhoneMuteController"

    private fun am(context: Context): AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /**
     * Apply (or clear) the mute. Called from the mute_toggle signal
     * handler (fast path) and from [ensure] when the device-doc field
     * disagrees with the local flag (slow path). Never throws.
     */
    suspend fun apply(app: SignalApp, on: Boolean) {
        if (!AppMode.KID) return
        runCatching {
            val context = app.applicationContext
            val audio = am(context) ?: return
            val s = app.settingsStore.data.first()
            if (on) {
                // Save the pre-mute levels ONLY on the first mute — a
                // re-assert must not overwrite the original baseline.
                if (!s.phoneMuted) {
                    val music = runCatching {
                        audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                    }.getOrDefault(-1)
                    val ring = runCatching {
                        audio.getStreamVolume(AudioManager.STREAM_RING)
                    }.getOrDefault(-1)
                    val notif = runCatching {
                        audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
                    }.getOrDefault(-1)
                    app.settingsStore.setPhoneMutedSavedVolumes(music, ring, notif)
                }
                muteStreams(audio)
                app.settingsStore.setPhoneMuted(true)
                Log.i(TAG, "phone muted (music/ring/notification -> 0; alarm untouched)")
            } else {
                // An unmute for a phone that was never muted must not
                // touch the holder's own volume choices.
                if (!s.phoneMuted) return
                val maxMusic = runCatching {
                    audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                }.getOrDefault(0)
                val maxRing = runCatching {
                    audio.getStreamMaxVolume(AudioManager.STREAM_RING)
                }.getOrDefault(0)
                val maxNotif = runCatching {
                    audio.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION)
                }.getOrDefault(0)
                setIfValid(
                    audio, AudioManager.STREAM_MUSIC, s.phoneMutedSavedMusic, maxMusic,
                )
                setIfValid(audio, AudioManager.STREAM_RING, s.phoneMutedSavedRing, maxRing)
                setIfValid(
                    audio, AudioManager.STREAM_NOTIFICATION, s.phoneMutedSavedNotif, maxNotif,
                )
                app.settingsStore.setPhoneMuted(false)
                Log.i(TAG, "phone unmuted — pre-mute volumes restored")
            }
        }.onFailure { Log.e(TAG, "apply($on) failed: ${it.message}") }
    }

    /**
     * The presence-tick hook: sync the local flag from the owner's
     * phoneMuted device-doc field (bounded — a stalled Firestore read can
     * never starve the rest of the tick), then RE-ASSERT the mute when the
     * flag is on so a holder-raised volume or a rebooted phone heals within
     * ~15 min. Never throws; bounded by the caller's withTimeoutOrNull.
     */
    suspend fun ensure(app: SignalApp, deviceId: String) {
        if (!AppMode.KID) return
        runCatching {
            val desired = withTimeoutOrNull(5_000L) {
                app.firestoreRepository.readDevicePhoneMuted(deviceId)
            }
            val local = app.settingsStore.data.first().phoneMuted
            when {
                desired != null && desired != local -> apply(app, desired)
                // Re-assert only (never overwrite the saved baseline).
                local -> runCatching {
                    am(app.applicationContext)?.let { audio -> muteStreams(audio) }
                }
                else -> Unit
            }
        }.onFailure { Log.w(TAG, "ensure deferred (non-fatal): ${it.message}") }
    }

    /** Zero the three streams. Each call is individually guarded. */
    private fun muteStreams(audio: AudioManager) {
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
        runCatching { audio.setStreamVolume(AudioManager.STREAM_RING, 0, 0) }
        runCatching { audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0) }
    }

    /** Restore one stream: the saved level when valid, else ~max/3 (a
     *  sane audible default for a phone whose baseline was never saved). */
    private fun setIfValid(audio: AudioManager, stream: Int, saved: Int, max: Int) {
        if (max <= 0) return
        val target = if (saved in 1..max) saved else (max / 3).coerceAtLeast(1).coerceAtMost(max)
        runCatching { audio.setStreamVolume(stream, target, 0) }
    }
}
