package com.signal.receiver.util

import android.media.AudioManager

/**
 * =============================================================================
 * v1.25.04 (round-8, the "bar bar eita uthe" round): the
 * communication-session mic gate.
 * =============================================================================
 *
 * FIELD FACTS (owner 2026-11-30 07:46, kid on a WhatsApp video call,
 * screenshot IMG-20261130-WA0000): while the kid phone sat in a WhatsApp
 * call the system dialog "WhatsApp is currently recording audio. Google
 * Play service will not be able to record right now" popped up REPEATEDLY
 * (owner: "bar bar eita uthe kno"). Two facts make every mic open during
 * a call pure loss:
 *
 *  (1) Android 10+ gives the in-call app EXCLUSIVE use of the microphone:
 *      every BACKGROUND capture is privacy-silenced — exact digital zeros,
 *      never audio. Our LIVE-audio ladder (up to ~10 opens: 8 rungs + rung
 *      0's 3 race attempts), the AMR fallback lane (a fresh MediaRecorder
 *      open EVERY 4 s clip, up to hundreds per stream) and the one-shot
 *      ambient recorder can only ever record silence while the call runs.
 *
 *  (2) Every mic open/close re-triggers the OS audio arbitration; the
 *      displaced "Hey Google" hotword (Google Play services) re-requests
 *      the input, the call app keeps it, and the OS shows that contention
 *      dialog EACH time — a kid-visible, kid-suspicious popup storm. Not
 *      opening the mic during a call is also a stealth fix.
 *
 * THE GATE: while [AudioManager] reports a communication session
 * ([AudioManager.MODE_RINGTONE] / [AudioManager.MODE_IN_CALL] /
 * [AudioManager.MODE_IN_COMMUNICATION]), the mic-touching features do not
 * open the mic at all; they report an honest *_mic_busy_call verdict so
 * the owner knows exactly why and when to retry.
 *
 * WHY THE MODE IS TRUSTWORTHY ON THE KID PHONE (verified this round
 * against the stream-webrtc-android 1.1.3 bytecode): no WebRTC audio
 * class ever calls AudioManager.setMode — JavaAudioDeviceModule,
 * WebRtcAudioRecord and WebRtcAudioTrack only ever READ the mode (and the
 * app's own mode writes live in RtAudioRoute, OWNER-side realtime
 * routing, never built into the kid flow). A busy communication mode on
 * the kid phone is therefore always ANOTHER app's call (WhatsApp / IMO /
 * dialer), never our own session — the gate cannot misfire on our
 * realtime + live-audio mic handover (v1.24.02 / round-7), which is why
 * no own-session exclusion is needed.
 *
 * JVM-testable on purpose, the LiveAudioLadder idiom: pure functions, no
 * Android objects touched at class-init time (the MODE_* constants are
 * compile-time ints inlined by the compiler).
 * =============================================================================
 */
object MicCallGate {

    /**
     * True while a communication session — a phone call, a WhatsApp /
     * IMO / VoIP call, or an incoming ring — owns this phone's audio
     * path. A background mic capture opened while this is true is
     * privacy-silenced (digital zeros) by Android and every open pops
     * the OS contention dialog: see the class header.
     */
    fun busy(mode: Int): Boolean =
        mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION

    /** Human label for logs and diagnostics. */
    fun modeLabel(mode: Int): String = when (mode) {
        AudioManager.MODE_RINGTONE -> "ringing"
        AudioManager.MODE_IN_CALL -> "call"
        AudioManager.MODE_IN_COMMUNICATION -> "voip-call"
        AudioManager.MODE_NORMAL -> "normal"
        else -> "mode$mode"
    }
}
