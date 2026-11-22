package com.signal.receiver.handler

import com.signal.receiver.util.Constants
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.99 — behavior lock for the STALE-LOCK GUARD (field report:
 * "phone akai lock hosse bar bar" — the protected phone kept locking
 * BY ITSELF, again and again, with nobody sending anything).
 * [staleLockVerdict] is the pure verdict behind SignalHandler's lock_now
 * branch; these tests pin the exact semantics the guard must keep:
 *
 *   1. A fresh lock (picked up within the window) still locks — the
 *      guard must never eat a legitimate, on-time remote lock.
 *   2. THE BUG: a lock_now doc served past the window — a late pickup
 *      on a stalled channel, or the re-serve of a doc whose
 *      delivered-mark failed both lanes — NEVER locks again.
 *   3. The boundary is inclusive-fresh: exactly at the window the lock
 *      still fires; one millisecond past it, it does not.
 *   4. The window constant stays aligned with the owner's own give-up
 *      watchdog (10 min) — drifting it silently would re-open the
 *      unwanted-lock / swallowed-lock trade in either direction.
 */
class StaleLockVerdictTest {

    private val window = Constants.LOCK_FRESH_MS

    // ------------------------------------------------- 1. fresh locks

    @Test
    fun `fresh lock locks`() {
        // Delivered while the owner is still watching the "waiting…" card.
        assertFalse(staleLockVerdict(ageMs = 1_000L))
        assertFalse(staleLockVerdict(ageMs = 4 * 60_000L))
        // A slow-but-plausible frozen-phone pickup within the owner's
        // patience (the observeLockResult ceiling is 10 min).
        assertFalse(staleLockVerdict(ageMs = 9 * 60_000L))
    }

    // ------------------------------------------------- 2. the bug itself

    @Test
    fun `stale lock never locks`() {
        // The re-serve of a doc whose delivered-mark failed both lanes —
        // the ~30-45 min re-lock loop the field reported.
        assertTrue(staleLockVerdict(ageMs = 45 * 60_000L))
        // The hours-late pickup on a stalled BD-NAT channel.
        assertTrue(staleLockVerdict(ageMs = 5 * 60 * 60_000L))
        // The catch-up re-serve of a never-picked-up doc near TTL end.
        assertTrue(staleLockVerdict(ageMs = 23 * 60 * 60_000L))
    }

    // ------------------------------------------------- 3. the boundary

    @Test
    fun `boundary is inclusive-fresh`() {
        assertFalse(
            "exactly at the window the lock still fires",
            staleLockVerdict(ageMs = window),
        )
        assertTrue(
            "one millisecond past the window it does not",
            staleLockVerdict(ageMs = window + 1L),
        )
    }

    // ------------------------------------------------- 4. window alignment

    @Test
    fun `window stays at the owner give-up alignment`() {
        // The owner's own screen gives up after 10 minutes (the
        // observeLockResult ceiling, SenderViewModel v1.23.33 audit
        // L-14); a lock past that point is ALWAYS unwanted. If this
        // test fails, someone moved the window without re-reading the
        // field report.
        assertTrue(
            "LOCK_FRESH_MS must stay 10 min (the owner give-up point)",
            window == 10 * 60 * 1000L,
        )
    }
}
