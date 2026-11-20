package com.signal.receiver.handler

import com.signal.receiver.util.Constants
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.80 — behavior lock for the STALE-RING GUARD (field report:
 * "emni i ektu por por alarm baje" — the phone's siren kept firing by
 * itself, every once in a while). [staleRingVerdict] is the pure verdict
 * behind SignalHandler's alarm/both branch; these tests pin the exact
 * semantics the guard must keep:
 *
 *   1. A fresh alarm (picked up within the window) still rings — the
 *      guard must never eat a legitimate, on-time siren.
 *   2. THE BUG: an alarm doc served past the window — a late pickup on a
 *      stalled channel, or the re-serve of a doc whose delivered-mark
 *      failed both lanes — NEVER rings again.
 *   3. The boundary is inclusive-fresh: exactly at the window the alarm
 *      still rings; one millisecond past it, it does not.
 *   4. The window constant stays aligned with the owner's own give-up
 *      watchdog (10 min) — drifting it silently would re-open the
 *      unwanted-ring / swallowed-ring trade in either direction.
 */
class StaleRingVerdictTest {

    private val window = Constants.ALARM_RING_FRESH_MS

    // ------------------------------------------------- 1. fresh rings

    @Test
    fun `fresh alarm rings`() {
        // Delivered while the owner is still watching the "waiting…" card.
        assertFalse(staleRingVerdict(ageMs = 1_000L))
        assertFalse(staleRingVerdict(ageMs = 4 * 60_000L))
        // A slow-but-plausible frozen-phone pickup (the deepest measured
        // stall was ~6 min; wake-retry storms run to 10 min).
        assertFalse(staleRingVerdict(ageMs = 9 * 60_000L))
    }

    // ------------------------------------------------- 2. the bug itself

    @Test
    fun `stale alarm never rings`() {
        // The re-serve of a doc whose delivered-mark failed both lanes —
        // the ~30-45 min re-ring loop.
        assertTrue(staleRingVerdict(ageMs = 45 * 60_000L))
        // The hours-late pickup on a stalled BD-NAT channel.
        assertTrue(staleRingVerdict(ageMs = 5 * 60 * 60_000L))
        // The catch-up re-serve of a never-picked-up doc near TTL end.
        assertTrue(staleRingVerdict(ageMs = 23 * 60 * 60_000L))
    }

    // ------------------------------------------------- 3. the boundary

    @Test
    fun `boundary is inclusive-fresh`() {
        assertFalse(
            "exactly at the window the alarm still rings",
            staleRingVerdict(ageMs = window),
        )
        assertTrue(
            "one millisecond past the window it does not",
            staleRingVerdict(ageMs = window + 1L),
        )
    }

    // ------------------------------------------------- 4. window alignment

    @Test
    fun `window stays at the owner give-up alignment`() {
        // The owner's own screen gives up after 10 minutes (the
        // observeStatus watchdog, v1.23.47 F-32); a ring past that point
        // is ALWAYS unwanted. If this test fails, someone moved the
        // window without re-reading the field report.
        assertTrue(
            "ALARM_RING_FRESH_MS must stay 10 min (the owner give-up point)",
            window == 10 * 60 * 1000L,
        )
    }
}
