package com.signal.receiver.firebase

import com.signal.receiver.util.Presence
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.58 — behavior lock for the CONSECUTIVE-COMMAND fix (owner report:
 * "screenshot ashar shathe shathe abar pathale ar ashe na — photo ashtese
 * na, bolche phone deep sleep e ache"). [catchUpGateDecision] is the pure
 * throttle verdict behind SignalsListener.catchUp; these tests pin the
 * exact semantics that were missing while the bug lived:
 *
 *   1. THE BUG: a normal catch-up at T+0 (command A's FCM wake) must NOT
 *      starve the forced sweep at T+10 s that recovers command B written
 *      seconds after A.
 *   2. A nudge/sweep storm stays bounded: forced runs are refused inside
 *      FORCED_CATCHUP_MIN_GAP_MS of the previous FORCED run.
 *   3. The old discipline is intact: normal runs still need the full
 *      4-minute window (alarm + FCM + resume can all fire within seconds).
 *   4. A forced run consumes the 4-minute slot too (it was a real query),
 *      and a fresh process allows everything.
 */
class CatchUpGateDecisionTest {

    private val window = Presence.CATCHUP_MIN_INTERVAL_MS
    private val gap = Presence.FORCED_CATCHUP_MIN_GAP_MS

    // ------------------------------------------------- 1. the bug itself

    @Test
    fun `forced sweep runs seconds after a normal run`() {
        // Command A's FCM wake ran a normal catch-up at T=0.
        val t0 = 1_000_000L
        // Command B written at T+3; the post-signal sweep fires at T+10.
        val sweepAt = t0 + Presence.POST_SIGNAL_SWEEP_DELAY_MS
        assertTrue(
            "the follow-up command's forced sweep MUST run although a normal " +
                "catch-up ran 10 s ago",
            catchUpGateDecision(sweepAt, lastCatchUpAt = t0, lastForcedCatchUpAt = 0L, force = true),
        )
        // ...and so must the wake-nudge handler's own catch-up at T+90.
        val nudgeAt = t0 + 90_000L
        assertTrue(
            catchUpGateDecision(nudgeAt, lastCatchUpAt = t0, lastForcedCatchUpAt = 0L, force = true),
        )
    }

    @Test
    fun `forced sweep runs right after a reattach consumed the slot`() {
        // Attach sweep (forced) at T=0; the stream bounces; the reattach's
        // OWN sweep at T+30 must run (gap since the last FORCED run is 30 s).
        val t0 = 5_000_000L
        assertTrue(
            catchUpGateDecision(
                t0 + 30_000L, lastCatchUpAt = t0, lastForcedCatchUpAt = t0, force = true,
            ),
        )
    }

    // ------------------------------------------------ 2. the storm bound

    @Test
    fun `forced runs are refused inside their own gap`() {
        val t0 = 9_000_000L
        // 5 s after a forced run — refused (a nudge storm cannot hammer).
        assertFalse(
            catchUpGateDecision(t0 + 5_000L, lastCatchUpAt = t0, lastForcedCatchUpAt = t0, force = true),
        )
        // Exactly at the gap — allowed.
        assertTrue(
            catchUpGateDecision(t0 + gap, lastCatchUpAt = t0, lastForcedCatchUpAt = t0, force = true),
        )
    }

    @Test
    fun `non-forced callers never get the forced lane`() {
        val t0 = 2_000_000L
        // force=false only 10 s after a normal run — refused, old behavior.
        assertFalse(
            catchUpGateDecision(t0 + 10_000L, lastCatchUpAt = t0, lastForcedCatchUpAt = 0L, force = false),
        )
    }

    // ------------------------------------------- 3. the old discipline

    @Test
    fun `normal runs still need the full four minutes`() {
        val t0 = 3_000_000L
        assertFalse(catchUpGateDecision(t0 + window - 1, t0, 0L, force = false))
        assertTrue(catchUpGateDecision(t0 + window, t0, 0L, force = false))
    }

    // ------------------------------------------------- 4. slot semantics

    @Test
    fun `a forced run consumes the four minute slot too`() {
        val t0 = 4_000_000L
        // Forced run happened at t0; a NORMAL request 60 s later is refused
        // (the forced run was a real query — no double-dipping).
        assertFalse(
            catchUpGateDecision(t0 + 60_000L, lastCatchUpAt = t0, lastForcedCatchUpAt = t0, force = false),
        )
        // ...but 4 minutes later it is allowed again.
        assertTrue(
            catchUpGateDecision(t0 + window, lastCatchUpAt = t0, lastForcedCatchUpAt = t0, force = false),
        )
    }

    @Test
    fun `fresh process allows both lanes`() {
        // lastCatchUpAt = 0 means "never ran"; the stamps are epoch millis,
        // so at any real clock the windows have long since elapsed. (A tiny
        // `now` literal would break that arithmetic — CI round 1 taught us.)
        val now = 1_763_000_000_000L
        assertTrue(catchUpGateDecision(now, 0L, 0L, force = false))
        assertTrue(catchUpGateDecision(now, 0L, 0L, force = true))
    }

    // ------------------------------------------------------ constants

    @Test
    fun `constants_are_sane`() {
        // The forced gap is a compromise: fast enough to sit inside the
        // owner's 45-90 s wait ceilings and the nudge rounds, slow enough
        // that a flapping stream / nudge storm issues at most ~3 queries
        // per minute.
        assertTrue("forced gap >= 15 s, was $gap", gap >= 15_000L)
        assertTrue("forced gap <= 60 s, was $gap", gap <= 60_000L)
        assertTrue("forced gap < normal window", gap < window)
        // The sweep must fire well inside the shortest wait ceiling (45 s).
        assertTrue(
            "sweep delay in 5..30 s, was ${Presence.POST_SIGNAL_SWEEP_DELAY_MS}",
            Presence.POST_SIGNAL_SWEEP_DELAY_MS in 5_000..30_000,
        )
    }
}
