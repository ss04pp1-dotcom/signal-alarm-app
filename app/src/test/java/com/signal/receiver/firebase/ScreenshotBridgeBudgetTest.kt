package com.signal.receiver.firebase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.67 (deep-review parity) — the screenshot bridge lane's budget
 * pair, pinned so the v1.23.65 photo regression class can never come back
 * through the screenshot door.
 *
 * THE HISTORY THIS GUARDS: v1.23.59 gave the screenshot a bridge lane but
 * left it on the transport's 15 s default inner ceiling with a 12 s outer
 * bound, while v1.23.65 raised the PHOTO lane to 40 s / 45 s for exactly
 * the payload class screenshots ride (~320 KB raw -> ~440 KB enc3
 * envelope). On the field kid phone the planner's BRIDGE_NOW verdict is
 * the permanent state (the BD-NAT disease), so that tight double-bound was
 * the screenshot's ONLY attempt — a slow-but-alive uplink moment killed
 * the write and the owner saw screenshot_upload_timeout while their own
 * nudge ladder (v1.23.40) would have kept reading the doc for ~5 more
 * minutes.
 *
 * The invariants (all compile-time constants — referencing them never
 * initializes the SignalBridgeClient object, so this stays a plain JVM
 * test despite the object's Android imports):
 *   1. the INNER ceiling (the transport's per-call callTimeout) must sit
 *      strictly ABOVE the ladder's OUTER bound — otherwise the transport
 *      kills the call first and the ladder's budget is a lie;
 *   2. the outer bound keeps the v1.23.67 floor (>= 30 s): the
 *      slow-but-alive-uplink survival guarantee;
 *   3. the screenshot pair stays the photo lane's smaller sibling
 *      (<= the photo inner/outer ceilings) — a screenshot envelope is the
 *      same size class but never the bigger write;
 *   4. the probe + outer ladder stays inside the owner's INITIAL 45 s
 *      screenshot ceiling (6 s probe + outer), so the common degraded
 *      path still answers inside the owner's first window; the healthy
 *      20 + 8 + outer ladder may exceed it ONLY through the nudge-ladder
 *      tolerance v1.23.40 added.
 */
class ScreenshotBridgeBudgetTest {

    @Test
    fun innerCeilingSitsAboveTheOuterBound() {
        assertTrue(
            "the transport's callTimeout must never be the effective killer " +
                "(inner ${SignalBridgeClient.SCREENSHOT_CALL_TIMEOUT_MS} ms vs outer " +
                "${SignalBridgeClient.SCREENSHOT_BRIDGE_OUTER_MS} ms)",
            SignalBridgeClient.SCREENSHOT_CALL_TIMEOUT_MS >
                SignalBridgeClient.SCREENSHOT_BRIDGE_OUTER_MS,
        )
    }

    @Test
    fun outerBoundKeepsTheSlowUplinkFloor() {
        assertTrue(
            "the v1.23.67 slow-but-alive-uplink survival floor (30 s) regressed",
            SignalBridgeClient.SCREENSHOT_BRIDGE_OUTER_MS >= 30_000L,
        )
        // And the exact pin — an intentional change must update this test,
        // an accidental one must fail it.
        assertEquals(30_000L, SignalBridgeClient.SCREENSHOT_BRIDGE_OUTER_MS)
        assertEquals(35_000L, SignalBridgeClient.SCREENSHOT_CALL_TIMEOUT_MS)
    }

    @Test
    fun screenshotPairStaysThePhotoLanesSmallerSibling() {
        assertTrue(
            "the screenshot inner ceiling grew past the photo lane's",
            SignalBridgeClient.SCREENSHOT_CALL_TIMEOUT_MS <=
                SignalBridgeClient.PHOTO_CALL_TIMEOUT_MS,
        )
        assertTrue(
            "the screenshot outer bound grew past the photo lane's inner ceiling",
            SignalBridgeClient.SCREENSHOT_BRIDGE_OUTER_MS <=
                SignalBridgeClient.PHOTO_CALL_TIMEOUT_MS,
        )
    }

    @Test
    fun probePlusOuterStaysInsideTheOwnersInitialCeiling() {
        // The degraded FAST lane (PROBE_THEN_BRIDGE): 6 s probe + the outer
        // bridge bound must answer inside the owner's first 45 s window.
        val probeMs = 6_000L
        val ownerCeilingMs = 45_000L
        assertTrue(
            "probe ($probeMs ms) + outer (${SignalBridgeClient.SCREENSHOT_BRIDGE_OUTER_MS} ms) " +
                "exceeds the owner's initial $ownerCeilingMs ms screenshot ceiling",
            probeMs + SignalBridgeClient.SCREENSHOT_BRIDGE_OUTER_MS <= ownerCeilingMs,
        )
    }
}
