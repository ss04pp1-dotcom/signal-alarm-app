package com.signal.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.69 (stability round) — the budget pins for the fixes that ride this
 * build. Every value here is a compile-time constant; referencing them never
 * initializes the owning objects (their Android imports stay untouched), so
 * these stay plain JVM tests.
 *
 * GUARDED HISTORY:
 *  1. THE UPLOAD WAKE CAP vs THE CAPTURE LADDER (the v1.23.69 fix):
 *     the post-capture CPU wake lock is the only guaranteed-awake mechanism
 *     on a screen-off dozing phone (the ScreenshotHoldService escort is
 *     best-effort by contract). The ladder it must cover is
 *     20 s (direct attempt 1) + 8 s (direct attempt 2) +
 *     SCREENSHOT_BRIDGE_OUTER_MS (30 s bridge tail) + ~2.5 s key-await +
 *     ~0.4 s channel kick ~= 61 s worst case — the old 45 s cap released
 *     the CPU MID-BRIDGE-POST and turned deliverable screenshots into
 *     screenshot_upload_timeout on exactly the degraded channels the
 *     bridge lane exists for.
 *  2. THE PULL PACING PAIR: a paced unlock-records pull must still finish
 *     fast (the beat overhead over a big trail stays well under a second)
 *     while keeping the SCTP buffer shallow.
 *  3. THE OPEN-FAIL DROP BOUND: a call recording whose audio will not OPEN
 *     gets retried (transient fd exhaustion / EIO clear in minutes), and is
 *     only admitted dead after OPEN_FAIL_DROP_MS — bounded, not never.
 */
class StabilityBudgetTest {

    // The documented direct-attempt budgets in ScreenshotService's healthy
    // upload ladder (see the "Ladder totals" comment there).
    private val directAttempt1Ms = 20_000L
    private val directAttempt2Ms = 8_000L
    private val keyAwaitSlackMs = 2_500L
    private val channelKickSlackMs = 400L

    @Test
    fun uploadWakeCapCoversTheWholeCaptureLadder() {
        val ladderWorstCase = directAttempt1Ms + directAttempt2Ms +
            com.signal.receiver.firebase.SignalBridgeClient.SCREENSHOT_BRIDGE_OUTER_MS +
            keyAwaitSlackMs + channelKickSlackMs
        assertTrue(
            "UPLOAD_WAKE_CAP_MS (${com.signal.receiver.screenshot.ScreenshotService.UPLOAD_WAKE_CAP_MS} ms) " +
                "no longer covers the worst-case upload ladder ($ladderWorstCase ms) — " +
                "the CPU wake lock would release mid-upload on a dozing phone again",
            com.signal.receiver.screenshot.ScreenshotService.UPLOAD_WAKE_CAP_MS >= ladderWorstCase,
        )
    }

    @Test
    fun uploadWakeCapStaysPinned() {
        // The exact pin — an intentional change must update this test, an
        // accidental one must fail it.
        assertEquals(65_000L, com.signal.receiver.screenshot.ScreenshotService.UPLOAD_WAKE_CAP_MS)
    }

    @Test
    fun pullPacingKeepsABigTrailFast() {
        // A 120-chunk trail (a long weekend of unlock records) may pause at
        // most ceil(120 / PULL_CHUNKS_PER_BEAT) times for PULL_BEAT_MS.
        val chunks = 120
        val beats = (chunks + Realtime.PULL_CHUNKS_PER_BEAT - 1) / Realtime.PULL_CHUNKS_PER_BEAT
        val overheadMs = beats * Realtime.PULL_BEAT_MS
        assertTrue(
            "pull pacing overhead ($overheadMs ms over $chunks chunks) grew past 1 s — " +
                "the pull answer is now slower than the clog it was paced to fix",
            overheadMs < 1_000L,
        )
        assertTrue("PULL_CHUNKS_PER_BEAT must be >= 1", Realtime.PULL_CHUNKS_PER_BEAT >= 1)
        assertTrue("PULL_BEAT_MS must be >= 1", Realtime.PULL_BEAT_MS >= 1L)
    }

    @Test
    fun openFailDropBoundIsDaysNotNeverNotInstant() {
        val bound = com.signal.receiver.calls.rec.CallRecUploadWorker.OPEN_FAIL_DROP_MS
        // At least one full day (transient conditions get their retries)...
        assertTrue("OPEN_FAIL_DROP_MS ($bound ms) dropped below a day", bound >= 86_400_000L)
        // ...and at most a week (the queue must not carry dead weight forever).
        assertTrue("OPEN_FAIL_DROP_MS ($bound ms) grew past a week", bound <= 7L * 86_400_000L)
        // The exact pin.
        assertEquals(3L * 24 * 3_600_000L, bound)
    }
}
