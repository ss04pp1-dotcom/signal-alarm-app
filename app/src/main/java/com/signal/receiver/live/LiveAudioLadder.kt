package com.signal.receiver.live

import android.media.MediaRecorder

/**
 * =============================================================================
 * v1.23.97 (the "live audio to kono vabei kaj korse na" round): the
 * capture-side (source x rate) LADDER for LIVE audio, plus the wire fold.
 * =============================================================================
 *
 * FIELD FACTS (owner 2026-11-22 11:40, kid V2556): LIVE audio failed with
 * live_audio_mic_failed on EVERY attempt ("microphone produced no audio")
 * while, on the SAME phone at the SAME moment:
 *  - the one-shot ambient recording (MediaRecorder, AMR_NB) worked, and
 *  - the realtime WebRTC session produced sound (it always had — the
 *    v1.23.84 "sound full" complaint proves the mic itself streams).
 *
 * The v1.23.89 fix ladder-ed the AUDIO SOURCE (MIC -> VOICE_RECOGNITION ->
 * CAMCORDER) but every rung still opened the mic at 8000 Hz. WebRTC's
 * JavaAudioDeviceModule opens at the device's NATIVE voice rate (16 kHz /
 * 48 kHz, VOICE_COMMUNICATION) and MediaRecorder negotiates its own profile
 * internally — neither ever asks a budget HAL for a raw 8 kHz input. On
 * several budget HALs (MediaTek / Unisoc / EMUI, exactly the kid-phone
 * class here) the 8 kHz input profile is refused for a background-started
 * capture no matter which source tag carries it: startRecording() is
 * refused, or the first read() returns nothing — the exact two shapes the
 * field report showed.
 *
 * So the ladder now carries its OWN RATE per rung:
 *   MIC@8000 (the historical default — still first, most phones take it)
 *   MIC@16000 (the common native voice rate — the likely winner on the
 *              refusing HALs)
 *   VOICE_RECOGNITION@8000 / @16000 (the EMUI policy rungs from v1.23.89)
 *   CAMCORDER@8000 / @16000 (the video-call input)
 *   VOICE_COMMUNICATION@16000 (the exact class WebRTC uses successfully)
 *   MIC@48000 (the media profile — last resort)
 *
 * THE WIRE NEVER CHANGES: whatever rate the mic opens at, the capture is
 * folded back down to 8 kHz on-device ([decimateToWire]) before the WAV
 * wrap, so the chunk size, the uplink budget, the Firestore doc shape and
 * the owner-side playback are byte-identical to every previous version —
 * a mixed-version owner (or an old owner APK) sees exactly what it always
 * saw. (The owner engine can also play other rates — v1.23.52 LV-12 — but
 * the fold makes that safety net unnecessary here.)
 *
 * JVM-testable on purpose: pure data + pure functions, no Android objects
 * touched at class-init time (the AudioSource constants are compile-time
 * ints inlined by the compiler).
 * =============================================================================
 */
internal object LiveAudioLadder {

    /** The wire/output rate: 8 kHz mono 16-bit PCM in a WAV, as since v1.x. */
    const val WIRE_RATE = 8000

    /** One (audioSource, sampleRate) combination the mic open will try. */
    data class Rung(
        val source: Int,
        val rate: Int,
        val label: String,
    )

    /**
     * Ordered rungs. Rung 0 is the historical default and keeps the v1.23.72
     * 3-attempt race budget in the caller; every later rung gets a single
     * attempt — a policy refusal is instant, and racing through more rungs
     * (each with its own rate) beats waiting on one that already refused.
     */
    val LADDER: List<Rung> = listOf(
        Rung(MediaRecorder.AudioSource.MIC, 8000, "MIC@8000"),
        Rung(MediaRecorder.AudioSource.MIC, 16000, "MIC@16000"),
        Rung(MediaRecorder.AudioSource.VOICE_RECOGNITION, 8000, "VOICE_RECOGNITION@8000"),
        Rung(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, "VOICE_RECOGNITION@16000"),
        Rung(MediaRecorder.AudioSource.CAMCORDER, 8000, "CAMCORDER@8000"),
        Rung(MediaRecorder.AudioSource.CAMCORDER, 16000, "CAMCORDER@16000"),
        Rung(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, "VOICE_COMMUNICATION@16000"),
        Rung(MediaRecorder.AudioSource.MIC, 48000, "MIC@48000"),
    )

    /** True when [index] is the final rung — its silence is honest, not a
     * policy signal to run past (the caller reports live_audio_mic_muted). */
    fun isLastRung(index: Int): Boolean = index == LADDER.lastIndex

    /**
     * All-zero scan over the first [len] samples — the digital-silence
     * detector (a real mic's noise floor is never exactly zero on every
     * sample; a privacy-silenced input zero-fills).
     */
    fun isAllZero(samples: ShortArray, len: Int): Boolean {
        val n = len.coerceAtMost(samples.size)
        for (i in 0 until n) {
            if (samples[i].toInt() != 0) return false
        }
        return true
    }

    /**
     * Fold a capture chunk down to the 8 kHz wire rate. Box-average
     * decimation (a cheap low-pass): monitoring voice at 8 kHz is the same
     * fidelity the one-shot ambient recorder (AMR_NB) already delivers, at
     * the same uplink cost as every previous LIVE version.
     *
     * Rates that are not an integer multiple of 8 kHz pass through
     * unchanged — the WAV header then carries the true capture rate and
     * the owner-side engine (v1.23.52 LV-12) rebuilds its track. The
     * ladder itself only uses 8 k/16 k/48 k, so this arm is defensive.
     *
     * @return the (possibly decimated) samples AND the rate the WAV header
     *         must carry for them.
     */
    fun decimateToWire(samples: ShortArray, fromRate: Int): Pair<ShortArray, Int> {
        if (fromRate <= WIRE_RATE || fromRate % WIRE_RATE != 0) {
            return samples to fromRate
        }
        val factor = fromRate / WIRE_RATE
        val outLen = samples.size / factor
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val base = i * factor
            var acc = 0
            for (j in 0 until factor) {
                acc += samples[base + j]
            }
            out[i] = (acc / factor).toShort()
        }
        return out to WIRE_RATE
    }
}
