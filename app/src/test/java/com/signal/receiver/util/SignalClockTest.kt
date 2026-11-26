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

    // ---- Audit round (high, spine#4): the persisted-offset restore ----

    @Test
    fun `a restored offset shifts nowMs when no anchor exists`() {
        val before = System.currentTimeMillis()
        SignalClock.onOffsetRestored(15 * 60_000L) // +15 min skew
        val now = SignalClock.nowMs()
        val after = System.currentTimeMillis()
        assertTrue(
            "nowMs must sit in [before+15min, after+15min+slack], was $now",
            now in before + 15 * 60_000L..after + 15 * 60_000L + 5_000L,
        )
    }

    @Test
    fun `restore never overrides an existing live anchor`() {
        val anchor = 1_700_000_000_000L
        SignalClock.onServerTime(anchor)
        SignalClock.onOffsetRestored(15 * 60_000L)
        Thread.sleep(20L)
        assertTrue(
            "the live anchor must survive the restore, was ${SignalClock.nowMs()}",
            SignalClock.nowMs() >= anchor,
        )
    }

    @Test
    fun `a live forward sample supersedes a restored offset`() {
        SignalClock.onOffsetRestored(15 * 60_000L)
        // FORWARD relative to the restored extrapolation (now + 15 min):
        // 1 h ahead of the local clock beats +15 min.
        val anchor = System.currentTimeMillis() + 3_600_000L
        SignalClock.onServerTime(anchor)
        Thread.sleep(20L)
        assertTrue(
            "the live anchor must win over the restored estimate, was ${SignalClock.nowMs()}",
            SignalClock.nowMs() in anchor..anchor + 5_000L,
        )
    }

    @Test
    fun `a slightly-delayed live sample does not disturb a restored estimate (Doze push)`() {
        // Audit round (high, spine#4): gap < RESTORED_DROP_GAP_MS -> the
        // restored estimate stays (the sample is a Doze-delayed push).
        SignalClock.onOffsetRestored(60_000L)
        SignalClock.onServerTime(System.currentTimeMillis() - 30_000L) // 1.5 min behind
        val before = System.currentTimeMillis()
        val now = SignalClock.nowMs()
        assertTrue(
            "the restored +60 s estimate must still rule, was $now",
            now in before + 60_000L - 5_000L..before + 60_000L + 5_000L,
        )
    }

    @Test
    fun `a live sample far behind a STALE restored estimate ADOPTS it (clock was fixed)`() {
        // Audit round (high, spine#4): gap >= RESTORED_DROP_GAP_MS -> the
        // persisted offset went stale (the phone's clock was fixed since it
        // was written); the live sample is the truth and is adopted.
        SignalClock.onOffsetRestored(2 * 3_600_000L) // +2 h stale offset
        val t = System.currentTimeMillis()
        SignalClock.onServerTime(t) // 2 h behind the estimate -> adopt
        Thread.sleep(20L)
        assertTrue(
            "the live sample must win over the stale estimate, was ${SignalClock.nowMs()}",
            SignalClock.nowMs() in t..t + 5_000L,
        )
    }

    @Test
    fun `anchoredOffsetMs mirrors the applied skew`() {
        assertTrue("un-anchored offset must be 0", SignalClock.anchoredOffsetMs() == 0L)
        // Anchor 5 min into the future relative to the local clock.
        SignalClock.onServerTime(System.currentTimeMillis() + 5 * 60_000L)
        val off = SignalClock.anchoredOffsetMs()
        assertTrue(
            "offset must be ~+5 min (was $off)",
            off in 4 * 60_000L..6 * 60_000L,
        )
    }

    @Test
    fun `onAnchorUpdated fires only for LIVE anchors`() {
        var fired = 0
        SignalClock.onAnchorUpdated = { fired++ }
        SignalClock.onOffsetRestored(60_000L)
        assertTrue("restore must NOT fire the hook", fired == 0)
        // 60 s behind the restored extrapolation: small gap -> Doze-shaped,
        // ignored, no fire.
        SignalClock.onServerTime(System.currentTimeMillis())
        assertTrue("a Doze-delayed sample against a restored estimate must not fire", fired == 0)
        // FORWARD live sample anchors and fires.
        SignalClock.onServerTime(System.currentTimeMillis() + 3_600_000L)
        assertTrue("a live anchor must fire the hook", fired == 1)
        // Backward against a LIVE anchor: SNR-5 ignore, no fire.
        SignalClock.onServerTime(System.currentTimeMillis() - 60_000L)
        assertTrue("an ignored sample must not fire the hook", fired == 1)
    }
}
