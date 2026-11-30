package com.signal.receiver.util

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.25.04 (round-8, the "bar bar eita uthe" round): pins the
 * communication-session mic gate. A busy mode must gate EVERY mic-touching
 * capture (the popup storm of the field report); every other mode must
 * not (the gate may never eat the normal case or our own handover flows —
 * see MicCallGate's header for why the kid build never sets these modes
 * itself).
 */
class MicCallGateTest {

    // ---- the BUSY modes: gated, zero mic opens ----

    @Test
    fun `voip call mode is busy`() {
        // The WhatsApp / IMO / VoIP-call shape of the field report —
        // WhatsApp holds the mic for the whole call.
        assertTrue(MicCallGate.busy(AudioManager.MODE_IN_COMMUNICATION))
    }

    @Test
    fun `telephony call mode is busy`() {
        // A regular GSM call (the dialer owns the audio path).
        assertTrue(MicCallGate.busy(AudioManager.MODE_IN_CALL))
    }

    @Test
    fun `ringing mode is busy`() {
        // An incoming call ringing: the mic is about to be the call's,
        // and the call UI is already the foreground owner.
        assertTrue(MicCallGate.busy(AudioManager.MODE_RINGTONE))
    }

    // ---- the NOT-busy modes: everything flows exactly as before ----

    @Test
    fun `normal mode is not busy`() {
        assertFalse(MicCallGate.busy(AudioManager.MODE_NORMAL))
    }

    @Test
    fun `future or oem modes are not busy`() {
        // Unknown / vendor-specific mode values must never gate — the
        // gate is a surgical call-only fix, not a blanket ban.
        assertFalse(MicCallGate.busy(AudioManager.MODE_CURRENT))
        assertFalse(MicCallGate.busy(AudioManager.MODE_INVALID))
        assertFalse(MicCallGate.busy(0))
        assertFalse(MicCallGate.busy(-1))
        assertFalse(MicCallGate.busy(99))
    }

    @Test
    fun `mode labels are human`() {
        // The diag/log labels the busy verdict carries.
        assertEquals("voip-call", MicCallGate.modeLabel(AudioManager.MODE_IN_COMMUNICATION))
        assertEquals("call", MicCallGate.modeLabel(AudioManager.MODE_IN_CALL))
        assertEquals("ringing", MicCallGate.modeLabel(AudioManager.MODE_RINGTONE))
        assertEquals("normal", MicCallGate.modeLabel(AudioManager.MODE_NORMAL))
    }
}
