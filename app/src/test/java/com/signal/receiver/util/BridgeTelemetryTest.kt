package com.signal.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v1.23.61 (audit round-07, idea 2/3) — pure-JVM tests for the channel
 * telemetry wire pair ([BridgeTelemetry.snapshot] /
 * [BridgeTelemetry.parse]). The heartbeat ships the snapshot as the
 * device doc's `btel` string and the owner's CHECK screen parses it back
 * — these tests pin the format so an app update can never misread a
 * field another version wrote (stalls/bridgeWrites/lastStall/kicks drift
 * would make the channel-health line lie).
 *
 * The live counter side (note* + snapshot) is exercised here too: the
 * object is pure JVM (AtomicIntegers + System.currentTimeMillis only),
 * so the whole telemetry surface is testable without Android.
 */
class BridgeTelemetryTest {

    @Before
    fun resetCounters() {
        // The telemetry object is a process-lifetime singleton — zero it
        // so each case sees a clean slate regardless of JUnit's order.
        BridgeTelemetry.resetForTests()
    }

    @Test
    fun parseRoundTripsAllFourFields() {
        val snap = BridgeTelemetry.parse("12,34,1731717171000,2")
        assertNotNull(snap)
        assertEquals(12, snap!!.stalls)
        assertEquals(34, snap.bridgeWrites)
        assertEquals(1731717171000L, snap.lastStallAtMs)
        assertEquals(2, snap.kicks)
    }

    @Test
    fun parseRejectsShapeDeviations() {
        assertNull(BridgeTelemetry.parse(null))
        assertNull(BridgeTelemetry.parse(""))
        assertNull(BridgeTelemetry.parse("12,34,1731717171000"))       // 3 fields
        assertNull(BridgeTelemetry.parse("12,34,1731717171000,2,9"))   // 5 fields
        assertNull(BridgeTelemetry.parse("a,34,1731717171000,2"))      // non-numeric
        assertNull(BridgeTelemetry.parse("12,34,notanumber,2"))
        assertNull(BridgeTelemetry.parse("-1,34,1731717171000,2"))     // negative counts
        assertNull(BridgeTelemetry.parse("12,-34,1731717171000,2"))
        assertNull(BridgeTelemetry.parse("12,34,-5,2"))                // negative epoch
        assertNull(BridgeTelemetry.parse("12,34,1731717171000,-2"))
    }

    @Test
    fun parseAcceptsTheHealthyZeroRow() {
        // "never stalled, never needed the bridge, never kicked" — a
        // freshly started process reports exactly this.
        val snap = BridgeTelemetry.parse("0,0,0,0")
        assertNotNull(snap)
        assertEquals(0, snap!!.stalls)
        assertFalse(snap.recentStall(1731717171000L))
    }

    @Test
    fun recentStallWindowIsSixHours() {
        val now = 1_731_717_171_000L
        // 5 h old stall -> degraded
        assertTrue(
            BridgeTelemetry.parse("1,1," + (now - 5 * 3600_000L) + ",1")!!
                .recentStall(now)
        )
        // 7 h old stall -> history, not state
        assertFalse(
            BridgeTelemetry.parse("1,1," + (now - 7 * 3600_000L) + ",1")!!
                .recentStall(now)
        )
        // no stall ever recorded -> never degraded
        assertFalse(BridgeTelemetry.parse("0,0,0,0")!!.recentStall(now))
    }

    @Test
    fun snapshotEmitsTheExactWireShape() {
        // Fresh JVM class state: all counters zero -> "0,0,<epoch>,0".
        // lastStallAt is 0 until a stall is noted, so the very first
        // snapshot (before any note) is "0,0,0,0".
        val first = BridgeTelemetry.snapshot()
        assertTrue(first.matches(Regex("^\\d+,\\d+,\\d+,\\d+$")))
        // A snapshot ALWAYS stays under the dev-bridge btel cap (64) —
        // four Int/Long columns with generous digits cannot exceed 55.
        assertTrue(first.length < 64)
    }

    @Test
    fun countersCountAndSnapshotFollows() {
        BridgeTelemetry.noteBridgeWrite()
        BridgeTelemetry.noteBridgeWrite()
        BridgeTelemetry.noteDirectStall()
        BridgeTelemetry.noteKick()
        BridgeTelemetry.noteKick()
        val snap = BridgeTelemetry.parse(BridgeTelemetry.snapshot())
        assertNotNull(snap)
        assertEquals(1, snap!!.stalls)
        assertEquals(2, snap.bridgeWrites)
        assertEquals(2, snap.kicks)
        assertTrue(snap.lastStallAtMs > 0L)
    }

    @Test
    fun heartbeatStreakArmsAtTwoAndHealsOnSuccess() {
        // First consecutive stall: streak 1, no self-heal yet.
        assertEquals(1, BridgeTelemetry.noteHeartbeatStall())
        // Second: streak 2 — the kick trigger.
        assertEquals(2, BridgeTelemetry.noteHeartbeatStall())
        // A direct success clears the streak; the next stall is 1 again.
        BridgeTelemetry.noteHeartbeatDirectSuccess()
        assertEquals(1, BridgeTelemetry.noteHeartbeatStall())
    }
}
