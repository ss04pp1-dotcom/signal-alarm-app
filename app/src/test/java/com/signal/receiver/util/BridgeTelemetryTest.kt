package com.signal.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.64 — the channel-telemetry pair behind the "captures still
 * arrive slower" fix: [BridgeTelemetry.stalledRecently] is the kid's OWN
 * degraded-channel verdict with the CALLER's window (the screenshot
 * upload fast lane and SignalsListener's degraded poll both pass 20 min),
 * while [BridgeTelemetry.parse] + Snapshot.recentStall keep the owner's
 * fixed 6 h display verdict. Pure counters only — no Android imports —
 * so the whole surface is JVM-testable.
 */
class BridgeTelemetryTest {

    @Test
    fun stalledRecentlyWindowIsHonored() {
        BridgeTelemetry.resetForTests()
        // No stall ever recorded -> never degraded.
        assertFalse(BridgeTelemetry.stalledRecently(20 * 60_000L))

        BridgeTelemetry.noteDirectStall()
        // A fresh stall is inside every window >= 1 ms.
        assertTrue(BridgeTelemetry.stalledRecently(20 * 60_000L))
        assertTrue(BridgeTelemetry.stalledRecently(1L))
        // A zero-width window never counts (last > 0 but now-last < 0 is
        // false for window 0).
        assertFalse(BridgeTelemetry.stalledRecently(0L))
    }

    @Test
    fun snapshotCarriesTheStallAndParseRoundTrips() {
        BridgeTelemetry.resetForTests()
        BridgeTelemetry.noteDirectStall()
        BridgeTelemetry.noteKick()
        BridgeTelemetry.noteBridgeWrite()
        val snap = BridgeTelemetry.parse(BridgeTelemetry.snapshot())
        assertNotNull(snap)
        assertEquals(1, snap!!.stalls)
        assertEquals(1, snap.bridgeWrites)
        assertEquals(1, snap.kicks)
        assertTrue(snap.lastStallAtMs > 0L)
        // A just-recorded stall is "recent" for the owner's 6 h display
        // window too.
        assertTrue(snap.recentStall(System.currentTimeMillis()))
    }

    @Test
    fun parseRejectsBadShapesAndClampsNothing() {
        assertNull(BridgeTelemetry.parse(null))
        assertNull(BridgeTelemetry.parse(""))
        assertNull(BridgeTelemetry.parse("1,2"))
        assertNull(BridgeTelemetry.parse("a,b,c,d"))
        // Negative counts are rejected rather than trusted.
        assertNull(BridgeTelemetry.parse("-1,0,0,0"))
        // The never-stalled shape parses fine and is not degraded.
        val clean = BridgeTelemetry.parse("0,0,0,0")
        assertNotNull(clean)
        assertFalse(clean!!.recentStall(System.currentTimeMillis()))
    }
}
