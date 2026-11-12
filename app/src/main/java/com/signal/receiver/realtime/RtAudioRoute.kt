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
 *    (and the LIVE AudioTrack's media stream on the same route). v1.23.55
 *    (the owner's rule — "ar kono sound full hobe na"): BOTH routes cap
 *    below max — voice at 90%, music at 60% — because ONLY the ALERT alarm
 *    is ever allowed at full volume. The volume keys still work live
 *    during the session.
 *
 * [restore] puts the phone back to MODE_NORMAL when the last session ends,
 * so ringtones/media on the owner phone behave normally afterwards.
 *
 * v1.21.10 (audit G): restore() also puts BOTH stream volumes back where
 * they were BEFORE the first apply() — the old restore() cleared the
 * device + mode but left voice/music at the raised levels, so the owner's
 * next actual phone call or media playback started at (near) MAX volume.
 */
object RtAudioRoute {

    private const val TAG = "RtAudioRoute"

    /**
     * v1.23.45 (audit R-9): true while a LIVE (Firestore-relayed) audio
     * session is PLAYING through this route. The LIVE teardown has guarded
     * against a still-live REALTIME session since v1.14.0
     * (LiveAudioEngine.stop consults realtimeOwnsRoute()); the MIRROR was
     * missing — a REALTIME teardown called restore() unconditionally and put
     * the phone back to MODE_NORMAL + pre-session volumes while a LIVE
     * stream was still playing (live audio went silent/quiet mid-listen).
     * RealtimeClient.teardown now consults this flag first. Set/cleared by
     * LiveAudioEngine around its AudioTrack's lifetime; in-memory only,
     * same process as apply/restore.
     */
    @Volatile var liveSessionActive: Boolean = false

    /** v1.21.10 (audit G): the pre-session volumes — saved by the FIRST
     *  apply() (before anything is raised) and restored by restore().
     *  In-memory only: apply/restore run in the same owner-app process. */
    @Volatile private var savedVoice: Int? = null
    @Volatile private var savedMusic: Int? = null

    private fun am(context: Context): AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /**
     * Route live session audio. [speakerOn]=true (default) = loud main
     * speaker; false = earpiece. Safe to call repeatedly (idempotent).
     * v1.23.55: BOTH routes are volume-capped below max (voice 90%, music
     * 60%) — the owner's rule is that ONLY the ALERT alarm ever plays at
     * full volume; live-session audio is plenty loud at these levels.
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
            // either stream depending on the OEM — cap BOTH below max in BOTH
            // routes (v1.23.55, the owner's rule: only the ALERT alarm is
            // ever full volume), then the volume keys stay live for the user
            // to fine-tune.
            val maxVoice = audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val maxMusic = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val voiceTarget = (maxVoice * 9 / 10).coerceAtLeast(1)
            val musicTarget = (maxMusic * 6 / 10).coerceAtLeast(1)
            // v1.21.10 (audit G): remember the ORIGINAL levels once, BEFORE
            // the first raise — re-asserts (route re-assert at CONNECTED,
            // speaker toggles mid-session) must not overwrite the baseline.
            if (savedVoice == null && maxVoice > 0) {
                runCatching {
                    savedVoice = audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                }
            }
            if (savedMusic == null && maxMusic > 0) {
                runCatching {
                    savedMusic = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
            }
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
     * Back to normal phone audio (call the LAST session end / VM clear):
     * communication device cleared, MODE_NORMAL, and — v1.21.10 (audit G)
     * — the voice/music volumes put back to their pre-session levels (the
     * old restore() left them at the raised values, so the owner's next
     * real call / media playback started at max). Never throws.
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
            // v1.21.10 (audit G): volumes back to the pre-apply baseline.
            savedVoice?.let { v ->
                runCatching {
                    if (v in 0..audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)) {
                        audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL, v, 0)
                    }
                }
            }
            savedMusic?.let { v ->
                runCatching {
                    if (v in 0..audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) {
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                    }
                }
            }
            savedVoice = null
            savedMusic = null
            Log.i(TAG, "audio route restored to normal (volumes returned)")
        }.onFailure { Log.w(TAG, "audio route restore failed: ${it.message}") }
    }
}
