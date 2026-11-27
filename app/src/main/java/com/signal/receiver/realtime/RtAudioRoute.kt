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
 *    (and, since v1.23.84, the LIVE AudioTrack's voice-communication usage
 *    rides the SAME stream). v1.23.55 capped the forced raise at 90%/60%
 *    ("only the ALERT alarm at full") — but the owner's field report was
 *    blunt: 90% of the in-call steps IS "full" to the ear, and starting
 *    there left the volume keys almost no useful range ("control er
 *    regulation onek kom"). v1.23.84 is the honest doctrine: THE USER'S
 *    OWN VOLUME IS KING. apply() never raises a stream above the level it
 *    found (never lowers one either) — it only rescues INAUDIBLE lows:
 *    voice below 40% of max is lifted to 40% (audible on the loud speaker,
 *    clearly not full), music at literal zero is lifted to 30% (the
 *    belt-and-braces lane for OEMs that route a voice-usage track onto the
 *    media stream). The volume keys then work live across the WHOLE range
 *    for the entire session, and restore() returns the pre-session levels.
 *
 * v1.23.86 (the "control e realtime er moto sound bere jay" round): the
 * CONTROL sessions drop even those floors. The owner's clarified rule —
 * control is a SCREEN session; its sound is incidental, and ANY audible
 * jump at session start reads as "the app raised my volume". apply()'s
 * new [volumeFloors] flag: false = route + mode ONLY, not a single volume
 * write (nothing saved, nothing raised, restore touches nothing); the
 * realtime/LIVE listen kinds keep the audibility floors. The volume keys
 * still regulate the live session either way (MODE_IN_COMMUNICATION makes
 * them adjust STREAM_VOICE_CALL directly).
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

    /** Round 2 fix (rtclient#3): the PRE-SESSION audio mode + explicit
     *  route, captured by the FIRST apply() before any mutation.
     *  restore() used to force MODE_NORMAL + speaker-off + a cleared
     *  communication device unconditionally — a session that ran DURING a
     *  real phone call (or with a user-chosen speaker/BT route active)
     *  stomped that state when it ended. Restoring the captured baseline
     *  keeps the normal case byte-identical (MODE_NORMAL + no explicit
     *  device) and stops hijacking an in-call phone. Null after restore,
     *  like the volume baselines. */
    @Volatile private var savedMode: Int? = null
    @Volatile private var savedSpeaker: Boolean? = null
    @Volatile private var savedCommDevice: AudioDeviceInfo? = null

    private fun am(context: Context): AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    /**
     * Route live session audio. [speakerOn]=true (default) = loud main
     * speaker; false = earpiece. Safe to call repeatedly (idempotent).
     * v1.23.84 (the volume round): the user's own volume rules — apply()
     * NEVER raises a stream above the level it found and never lowers one;
     * it only rescues inaudible lows (voice below 40% of max -> 40%, music
     * at zero -> 30%). The volume keys work live across the full range all
     * session; restore() puts the pre-session levels back.
     * v1.23.86: [volumeFloors]=false (the CONTROL session shape) skips
     * EVERY volume write — route + mode only. The owner's clarified rule:
     * a control session must never change what the phone sounds like.
     */
    fun apply(context: Context, speakerOn: Boolean, volumeFloors: Boolean = true) {
        val audio = am(context) ?: return
        runCatching {
            // Round 2 fix (rtclient#3): capture the pre-session mode + route
            // baseline ONCE, before the first mutation — re-asserts (the
            // CONNECTED re-apply, speaker toggles mid-session) must not
            // overwrite it. Not gated on [volumeFloors]: the mode and route
            // are always touched by apply(), so even a floors=false control
            // session has them put back at restore().
            if (savedMode == null) {
                runCatching {
                    savedMode = audio.mode
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        savedCommDevice = audio.communicationDevice
                    } else {
                        @Suppress("DEPRECATION")
                        savedSpeaker = audio.isSpeakerphoneOn
                    }
                }
            }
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

            // Loudness — v1.23.84 (the volume round): THE USER'S OWN
            // VOLUME IS KING. In communication mode both the WebRTC output
            // and (since this round) the LIVE AudioTrack's
            // voice-communication usage follow STREAM_VOICE_CALL, and the
            // volume keys adjust exactly that stream — so regulation works
            // live across the whole range. The old 90%/60% forced raise is
            // GONE: 90% of the in-call steps read as "full volume" to the
            // owner, and starting there left the keys almost no useful
            // range. What survives is only the AUDIBILITY FLOOR: a voice
            // stream parked below 40% of max (an earpiece-call habit) would
            // be inaudible on the loud speaker, so it is lifted to 40% —
            // never above the level the user already chose. The music
            // stream is touched ONLY at literal zero (the OEM-oddity lane
            // where a voice-usage track rides the media stream): a nonzero
            // music level is the user's own and stays untouched.
            //
            // v1.23.86: with [volumeFloors] == false (the CONTROL session)
            // even these floors are skipped — the owner's report was
            // "control e realtime er moto sound bere jay", and the fix is
            // that a control session's start changes NOTHING about the
            // phone's sound. Nothing is saved (restore() then also writes
            // no volumes — there is nothing to put back).
            if (volumeFloors) {
                val maxVoice = audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                val maxMusic = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val voiceFloor = (maxVoice * 4 / 10).coerceAtLeast(1)
                val musicFloor = (maxMusic * 3 / 10).coerceAtLeast(1)
                // v1.21.10 (audit G): remember the ORIGINAL levels once,
                // BEFORE the first raise — re-asserts (route re-assert at
                // CONNECTED, speaker toggles mid-session) must not overwrite
                // the baseline.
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
                        val curVoice = audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                        if (curVoice < voiceFloor) {
                            audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL, voiceFloor, 0)
                        }
                    }
                }
                if (maxMusic > 0) {
                    runCatching {
                        val curMusic = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                        if (curMusic == 0) {
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, musicFloor, 0)
                        }
                    }
                }
                Log.i(
                    TAG,
                    "audio route applied: speaker=$speakerOn " +
                        "(floor-only volume: voice floor $voiceFloor/$maxVoice)"
                )
            } else {
                Log.i(
                    TAG,
                    "audio route applied: speaker=$speakerOn " +
                        "(control session — volume untouched)"
                )
            }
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
            // Round 2 fix (rtclient#3): put back the CAPTURED pre-session
            // route + mode instead of forcing MODE_NORMAL / speaker-off /
            // cleared device — a session that ran during a real call (or
            // over a user-chosen speaker/BT route) no longer steals that
            // state at its end. Null baselines (restore without apply)
            // behave exactly like the old unconditional writes.
            val m = savedMode
            val dev = savedCommDevice
            val spk = savedSpeaker
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (dev != null) {
                    // The pre-session explicit route (e.g. a call's BT
                    // device) — a stale/gone device simply refuses (false),
                    // which leaves the default route, same as clear.
                    runCatching { audio.setCommunicationDevice(dev) }
                } else {
                    audio.clearCommunicationDevice()
                }
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = spk ?: false
            }
            audio.mode = m ?: AudioManager.MODE_NORMAL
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
            savedMode = null
            savedSpeaker = null
            savedCommDevice = null
            Log.i(TAG, "audio route restored to normal (volumes returned)")
        }.onFailure { Log.w(TAG, "audio route restore failed: ${it.message}") }
    }
}
