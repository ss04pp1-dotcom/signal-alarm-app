package com.signal.receiver.util

import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.23.51 (SNR-5): behavior-lock for the process-wide clock-skew-safe
 * "now". The anchor is singleton state, so every test starts from
 * [SignalClock.resetForTest]. The new MONOTONIC guard is the point of
 * this file: a push that sat in Doze for hours carries a sentTime far in
 * the past, and re-anchoring on it used to drag nowMs() backward — making
 * fresh signals look expired again, the exact disease SignalClock exists
 * to cure.
 */
class SignalClockTest {

    @Before fun reset() = SignalClock.resetForTest()

    @Test
    fun `no sample falls back to the plain local clock`() {
        val before = System.currentTimeMillis()
        val now = SignalClock.nowMs()
        val after = System.currentTimeMillis()
        assertTrue("nowMs must sit inside the local-clock bracket",
            now in before..after + 5L)
    }

    @Test
    fun `an anchor extrapolates with the monotonic clock`() {
        val anchor = 1_700_000_000_000L
        SignalClock.onServerTime(anchor)
        Thread.sleep(60L)
        val now = SignalClock.nowMs()
        assertTrue("nowMs must be >= anchor ($anchor), was $now", now >= anchor)
        assertTrue(
            "nowMs must not run away (60 ms elapsed + 5 s slack), was ${now - anchor}",
            now - anchor < 5_000L,
        )
    }

    @Test
    fun `an OLDER sample cannot drag the anchor back (delayed Doze push)`() {
        val freshAnchor = 1_700_000_000_000L
        SignalClock.onServerTime(freshAnchor)
        Thread.sleep(30L)
        // A push held by Doze for an hour: its sentTime is an hour OLD.
        SignalClock.onServerTime(freshAnchor - 3_600_000L)
        val now = SignalClock.nowMs()
        assertTrue(
            "a delayed push must not move nowMs below the fresh anchor, was $now",
            now >= freshAnchor,
        )
    }

    @Test
    fun `zero and negative samples are ignored entirely`() {
        SignalClock.onServerTime(0L)
        SignalClock.onServerTime(-5L)
        val before = System.currentTimeMillis()
        val now = SignalClock.nowMs()
        assertTrue(
            "no anchor may exist after zero/negative samples, was $now",
            now in before..System.currentTimeMillis() + 5L,
        )
    }

    @Test
    fun `a NEWER sample re-anchors (drift correction survives)`() {
        val old = 1_700_000_000_000L
        val newer = old + 60_000L
        SignalClock.onServerTime(old)
        SignalClock.onServerTime(newer)
        Thread.sleep(30L)
        val now = SignalClock.nowMs()
        assertTrue("nowMs must track the newer anchor, was $now", now >= newer)
    }
}
