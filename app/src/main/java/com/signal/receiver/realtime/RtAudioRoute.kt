package com.signal.receiver.realtime

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * v1.14.0 — OWNER-side audio output routing.
 *
 * WHY THIS EXISTS
 * ===============
 * Realtime (WebRTC) sound on the owner phone played ONLY through the
 * EARPIECE at call volume: the WebRTC audio device module puts Android in
 * MODE_IN_COMMUNICATION for the session, and in that mode the OS routes
 * output to the earpiece by default (exactly like a phone call held to
 * the ear). The user hears a faint voice from the earpiece grille while
 * the loud speaker sits silent.
 *
 * WHAT THIS DOES
 * ==============
 * [apply] routes session audio to the LOUD SPEAKER by default (or back to
 * the earpiece on request) and raises the volume:
 *  - API 31+: the modern, deterministic route — MODE_IN_COMMUNICATION +
 *    setCommunicationDevice(BUILTIN_SPEAKER) / clearCommunicationDevice().
 *  - API 26-30: the classic isSpeakerphoneOn route (still works, just
 *    deprecated on 31+).
 *  - Volume: in communication mode WebRTC output follows STREAM_VOICE_CALL
 *    (and the LIVE AudioTrack's media stream on the same route), so both
 *    are pushed up — speaker mode goes to MAX (the "louder" the user asked
 *    for; the volume keys still work live during the session), earpiece
 *    mode sits just under max so it is comfortable, not blasting.
 *
 * [restore] puts the phone back to MODE_NORMAL when the last session ends,
 * so ringtones/media on the owner phone behave normally afterwards.
 */
object RtAudioRoute {

    private const val TAG = "RtAudioRoute"

    private fun am(context: Context): AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /**
     * Route live session audio. [speakerOn]=true (default) = loud main
     * speaker at max volume; false = earpiece at a comfortable level.
     * Safe to call repeatedly (idempotent).
     */
    fun apply(context: Context, speakerOn: Boolean) {
        val audio = am(context) ?: return
        runCatching {
            // WebRTC plays in communication mode; the LIVE AudioTrack rides
            // the same route. Setting the mode ourselves keeps both paths
            // consistent whichever starts first.
            audio.mode = AudioManager.MODE_IN_COMMUNICATION

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (speakerOn) {
                    val speaker = audio.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        audio.setCommunicationDevice(speaker)
                    } else {
                        Log.w(TAG, "no builtin speaker device — leaving default route")
                    }
                } else {
                    // Clears any explicit device -> default in-call route =
                    // earpiece.
                    audio.clearCommunicationDevice()
                }
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = speakerOn
            }

            // Loudness. In communication mode the WebRTC output follows
            // STREAM_VOICE_CALL; the LIVE AudioTrack (USAGE_MEDIA) can follow
            // either stream depending on the OEM — raise BOTH, then the
            // volume keys stay live for the user to fine-tune.
            val maxVoice = audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val maxMusic = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val voiceTarget = if (speakerOn) maxVoice else (maxVoice * 9 / 10).coerceAtLeast(1)
            val musicTarget = if (speakerOn) maxMusic else (maxMusic * 6 / 10).coerceAtLeast(1)
            if (maxVoice > 0) {
                runCatching {
                    audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL, voiceTarget, 0)
                }
            }
            if (maxMusic > 0) {
                runCatching {
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, musicTarget, 0)
                }
            }
            Log.i(TAG, "audio route applied: speaker=$speakerOn (voice $voiceTarget/$maxVoice)")
        }.onFailure { Log.w(TAG, "audio route apply failed: ${it.message}") }
    }

    /**
     * Back to normal phone audio (call the LAST session end / VM clear).
     * Never throws.
     */
    fun restore(context: Context) {
        val audio = am(context) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audio.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = false
            }
            audio.mode = AudioManager.MODE_NORMAL
            Log.i(TAG, "audio route restored to normal")
        }.onFailure { Log.w(TAG, "audio route restore failed: ${it.message}") }
    }
}
