package com.signal.receiver.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * v1.25.05 (round-9, the "control er fps eto kom kno" round): pins the
 * honest steady-state "Live video" line. The line builder must keep the
 * v1.22.2 shape exactly (Bengali-digit-proof rounding included), and the
 * change key must treat the ramp-up dip and the steady climb as MOVES —
 * the whole point of the round is that the old line latched the ramp-up
 * second and never moved again.
 */
class RtVideoLineTest {

    // ---- the line shape: exactly the v1.22.2 owner-facing text ----

    @Test
    fun `line with fps keeps the v1_22_2 shape`() {
        assertEquals(
            "Live video: 2048 × 1536 @ 14 fps",
            RtVideoLine.line(2048, 1536, 14.4),
        )
    }

    @Test
    fun `line omits the fps part while stats cannot read it`() {
        // fps <= 0 is stats-not-ready, not zero motion — the size alone
        // is still honest news (the v1.22.2 contract).
        assertEquals("Live video: 2048 × 1536", RtVideoLine.line(2048, 1536, 0.0))
    }

    @Test
    fun `rounding is bengali_digit proof`() {
        // Math.round, never "%.0f".format — a Bengali-locale phone must
        // keep Western digits in the owner-facing line.
        assertEquals(
            "Live video: 1600 × 1200 @ 5 fps",
            RtVideoLine.line(1600, 1200, 4.7),
        )
        assertEquals(
            "Live video: 1600 × 1200 @ 15 fps",
            RtVideoLine.line(1600, 1200, 14.6),
        )
    }

    // ---- the change key: what moves the line, what rests it ----

    @Test
    fun `ramp_up dip to steady climb is a move`() {
        // THE round-9 case: the first read lands in the ramp-up second
        // (single digits) while the stream settles at the mode's ceiling —
        // the refresh must be able to move the line up.
        val ramp = RtVideoLine.key(2048, 1536, 4.2)
        val steady = RtVideoLine.key(2048, 1536, 14.9)
        assertEquals(Triple(2048, 1536, 4), ramp)
        assertEquals(Triple(2048, 1536, 15), steady)
    }

    @Test
    fun `sub_rounding noise rests the line`() {
        // 14.2 and 14.4 both round to 14 — the refresh may not flap the
        // line on stats jitter within the same rounded value (14.6 is
        // already 15 — that one MUST move the line).
        assertEquals(
            RtVideoLine.key(2048, 1536, 14.2),
            RtVideoLine.key(2048, 1536, 14.4),
        )
    }

    @Test
    fun `unreadable fps keys to minus one`() {
        assertEquals(Triple(2048, 1536, -1), RtVideoLine.key(2048, 1536, 0.0))
    }

    @Test
    fun `invalid sizes key to null`() {
        // The caller skips nulls entirely — an invalid read may never
        // move (or blank) the line.
        assertNull(RtVideoLine.key(0, 1536, 15.0))
        assertNull(RtVideoLine.key(2048, 0, 15.0))
        assertNull(RtVideoLine.key(-1, -1, 15.0))
    }

    @Test
    fun `size change is a move even at the same fps`() {
        // The wide-view toggle changes the size mid-session; the refresh
        // must carry it to the owner's line.
        assertEquals(
            Triple(1600, 1200, 15),
            RtVideoLine.key(1600, 1200, 15.0),
        )
    }
}
