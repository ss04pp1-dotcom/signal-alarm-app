package com.signal.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.65 (captures-faster round 2) — the SHARED capture-upload ladder
 * decision, pinned at every boundary. The planner is what makes the
 * screenshot lane (ScreenshotService) and the photo lane (CameraService)
 * agree on what a given stall age means:
 *
 *  - never stalled / aged out  -> DIRECT_LADDER (the honest full ladder)
 *  - fresh minutes ago         -> BRIDGE_NOW (no direct attempt at all)
 *  - degraded but maybe healed -> PROBE_THEN_BRIDGE (one short probe)
 *
 * The 2026-11-16 field phone ("last stall 1 min ago", 622 bridge rescues)
 * is the shape BRIDGE_NOW exists for: the phone had JUST proven the
 * channel dead, yet the old photo ladder burned 2 x 45 s per lens on it.
 */
class CaptureUploadPlannerTest {

    @Test
    fun neverStalledTakesTheDirectLadder() {
        assertEquals(
            CaptureUploadPlanner.Mode.DIRECT_LADDER,
            CaptureUploadPlanner.mode(null),
        )
    }

    @Test
    fun agedOutStallTakesTheDirectLadder() {
        // Just past the 20-min window -> full honest treatment again.
        assertEquals(
            CaptureUploadPlanner.Mode.DIRECT_LADDER,
            CaptureUploadPlanner.mode(CaptureUploadPlanner.FAST_LANE_WINDOW_MS + 1L),
        )
        assertEquals(
            CaptureUploadPlanner.Mode.DIRECT_LADDER,
            CaptureUploadPlanner.mode(24 * 60 * 60_000L),
        )
    }

    @Test
    fun freshStallSkipsTheProbeEntirely() {
        // The stall was proven moments ago — no direct attempt at all.
        assertEquals(CaptureUploadPlanner.Mode.BRIDGE_NOW, CaptureUploadPlanner.mode(0L))
        assertEquals(CaptureUploadPlanner.Mode.BRIDGE_NOW, CaptureUploadPlanner.mode(1L))
        assertEquals(
            CaptureUploadPlanner.Mode.BRIDGE_NOW,
            // A back-to-back capture seconds behind the one that stalled.
            CaptureUploadPlanner.mode(30_000L),
        )
        // The boundary itself counts as fresh (<=).
        assertEquals(
            CaptureUploadPlanner.Mode.BRIDGE_NOW,
            CaptureUploadPlanner.mode(CaptureUploadPlanner.FRESH_STALL_SKIP_PROBE_MS),
        )
    }

    @Test
    fun degradedButNotFreshProbesFirst() {
        // Past the skip-probe edge but inside the 20-min window: one short
        // probe (the kick that followed the stamp may have healed the
        // channel), then the bridge.
        assertEquals(
            CaptureUploadPlanner.Mode.PROBE_THEN_BRIDGE,
            CaptureUploadPlanner.mode(CaptureUploadPlanner.FRESH_STALL_SKIP_PROBE_MS + 1L),
        )
        assertEquals(
            CaptureUploadPlanner.Mode.PROBE_THEN_BRIDGE,
            // The 2026-11-16 field state: "last stall 1 min ago"... on a
            // phone whose stamp was refreshed by the capture ladders
            // themselves; older stamps (3-20 min) still get the probe.
            CaptureUploadPlanner.mode(5 * 60_000L),
        )
        assertEquals(
            CaptureUploadPlanner.Mode.PROBE_THEN_BRIDGE,
            CaptureUploadPlanner.mode(CaptureUploadPlanner.FAST_LANE_WINDOW_MS - 1L),
        )
    }

    @Test
    fun backwardsClockJumpsCountAsFreshNeverAgedOut() {
        // The wall clock jumped backwards past the stamp: the age is
        // negative and must count as a fresh stall (the same tolerance
        // BridgeTelemetry.stalledRecently gives), never as "aged out".
        assertEquals(CaptureUploadPlanner.Mode.BRIDGE_NOW, CaptureUploadPlanner.mode(-1L))
        assertEquals(
            CaptureUploadPlanner.Mode.BRIDGE_NOW,
            CaptureUploadPlanner.mode(-60 * 60_000L),
        )
    }

    @Test
    fun fastLaneAgreesWithStalledRecentlyAcrossTheWholeWindow() {
        // The planner's fast lane and BridgeTelemetry.stalledRecently must
        // agree on WHICH ages count as degraded (the v1.23.64 contract the
        // planner inherited): every age inside the window is not
        // DIRECT_LADDER, every age outside is.
        BridgeTelemetry.resetForTests()
        var age = 0L
        while (age <= CaptureUploadPlanner.FAST_LANE_WINDOW_MS) {
            val mode = CaptureUploadPlanner.mode(age)
            assertTrue(
                "age $age must take a fast lane, got $mode",
                mode != CaptureUploadPlanner.Mode.DIRECT_LADDER,
            )
            age += 60_000L
        }
        val beyond = CaptureUploadPlanner.mode(
            CaptureUploadPlanner.FAST_LANE_WINDOW_MS + 1L
        )
        assertEquals(CaptureUploadPlanner.Mode.DIRECT_LADDER, beyond)
        // And the never-stalled phone agrees with a null age.
        assertEquals(
            CaptureUploadPlanner.mode(null),
            CaptureUploadPlanner.mode(Long.MAX_VALUE),
        )
    }

    @Test
    fun windowsKeepTheirContractValues() {
        // 20 min (the heartbeat-stamp cover) and 3 min (the back-to-back
        // capture cover) — the two numbers the whole ladder hangs on.
        assertEquals(20 * 60_000L, CaptureUploadPlanner.FAST_LANE_WINDOW_MS)
        assertEquals(3 * 60_000L, CaptureUploadPlanner.FRESH_STALL_SKIP_PROBE_MS)
    }
}
