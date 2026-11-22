package com.signal.receiver.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.97 (the "live audio to kono vabei kaj korse na" round) — behavior
 * lock for the pure half of the LIVE-audio capture ladder
 * ([LiveAudioLadder]). The contract these tests pin:
 *
 *   1. The ladder is ordered: the historical 8 kHz default first, the
 *      native-rate MIC rung second (the refusing-HAL rescue), the EMUI
 *      policy rungs (VOICE_RECOGNITION / CAMCORDER) next, the
 *      WebRTC-proven VOICE_COMMUNICATION rung late, the media-profile
 *      48 kHz rung last. Every rung's rate is 8 k / 16 k / 48 k (an
 *      integer multiple of the wire rate, so the fold is always exact).
 *   2. The wire fold (decimateToWire) halves 16 kHz exactly, six-folds
 *      48 kHz, averages (not truncates) the covered samples, and passes
 *      8 kHz through untouched (the identity — chunk bytes on the wire
 *      are byte-identical to every previous version on 8 kHz phones).
 *   3. A non-multiple rate passes through with its own rate for the WAV
 *      header (defensive arm — the ladder never emits one).
 *   4. The digital-silence detector flags all-zero captures, including
 *      partial-length scans, and passes any real noise floor through.
 *   5. isLastRung marks exactly the final index (the rung whose silence
 *      is honest live_audio_mic_muted, not a policy signal to run past).
 */
class LiveAudioLadderTest {

    @Test
    fun `ladder starts with the historical default and ends with the media profile`() {
        assertEquals("MIC@8000", LiveAudioLadder.LADDER.first().label)
        assertEquals("MIC@48000", LiveAudioLadder.LADDER.last().label)
        // The refusing-HAL rescue (native voice rate) is the SECOND rung —
        // one instant refusal away from the default, not buried.
        assertEquals("MIC@16000", LiveAudioLadder.LADDER[1].label)
    }

    @Test
    fun `every rung rate is an integer multiple of the wire rate`() {
        for (rung in LiveAudioLadder.LADDER) {
            assertEquals(
                "rung ${rung.label} must fold exactly to the wire rate",
                0,
                rung.rate % LiveAudioLadder.WIRE_RATE,
            )
            assertTrue(rung.rate >= LiveAudioLadder.WIRE_RATE)
        }
    }

    @Test
    fun `ladder covers the EMUI policy sources and the WebRTC source`() {
        val labels = LiveAudioLadder.LADDER.map { it.label }
        assertTrue(labels.contains("VOICE_RECOGNITION@8000"))
        assertTrue(labels.contains("VOICE_RECOGNITION@16000"))
        assertTrue(labels.contains("CAMCORDER@8000"))
        assertTrue(labels.contains("CAMCORDER@16000"))
        assertTrue(labels.contains("VOICE_COMMUNICATION@16000"))
    }

    @Test
    fun `decimate halves 16 kHz captures to the wire rate`() {
        // 4 samples at 16 kHz -> 2 samples at 8 kHz, each the average of
        // its pair: (100+200)/2=150, (300+(-100))/2=100.
        val capture = shortArrayOf(100, 200, 300, -100)
        val (out, rate) = LiveAudioLadder.decimateToWire(capture, 16000)
        assertEquals(8000, rate)
        assertEquals(2, out.size)
        assertEquals(150, out[0].toInt())
        assertEquals(100, out[1].toInt())
    }

    @Test
    fun `decimate six-folds 48 kHz captures`() {
        val capture = ShortArray(12) { (it + 1).toShort() } // 1..12
        val (out, rate) = LiveAudioLadder.decimateToWire(capture, 48000)
        assertEquals(8000, rate)
        assertEquals(2, out.size)
        // (1+2+3+4+5+6)/6 = 3 (average, not first-sample truncation)
        assertEquals(3, out[0].toInt())
        // (7+8+9+10+11+12)/6 = 9
        assertEquals(9, out[1].toInt())
    }

    @Test
    fun `decimate passes the wire rate through untouched`() {
        val capture = shortArrayOf(Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE)
        val (out, rate) = LiveAudioLadder.decimateToWire(capture, 8000)
        assertEquals(8000, rate)
        assertTrue(out === capture) // identity — no copy, no byte drift
    }

    @Test
    fun `decimate passes a non-multiple rate through with its own header rate`() {
        val capture = shortArrayOf(1, 2, 3, 4, 5)
        val (out, rate) = LiveAudioLadder.decimateToWire(capture, 44100)
        assertEquals(44100, rate)
        assertEquals(5, out.size)
    }

    @Test
    fun `all-zero detector flags silence and passes real noise floors`() {
        assertTrue(LiveAudioLadder.isAllZero(ShortArray(16000), 16000))
        assertTrue(LiveAudioLadder.isAllZero(shortArrayOf(0, 0, 0), 3))
        assertFalse(LiveAudioLadder.isAllZero(shortArrayOf(0, 0, 1), 3))
        // A real mic's noise floor: never exactly zero on every sample.
        val real = ShortArray(16000) { if (it % 97 == 0) (it % 7 - 3).toShort() else 0 }
        assertFalse(LiveAudioLadder.isAllZero(real, real.size))
        // Partial-length scan only reads the first len samples.
        assertFalse(LiveAudioLadder.isAllZero(shortArrayOf(1, 0, 0, 0), 1))
    }

    @Test
    fun `isLastRung marks exactly the final rung`() {
        val last = LiveAudioLadder.LADDER.lastIndex
        for (i in LiveAudioLadder.LADDER.indices) {
            assertEquals(i == last, LiveAudioLadder.isLastRung(i))
        }
        assertFalse(LiveAudioLadder.isLastRung(-1))
    }
}
