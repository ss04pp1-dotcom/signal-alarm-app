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
        // v1.23.67 (CI flake, run 44004457800): the literal 1 ms window
        // here is TWO separate clock reads — noteDirectStall() stamps
        // System.currentTimeMillis() internally and stalledRecently()
        // re-reads it, and a loaded CI runner can easily burn a full
        // millisecond between the two (that is exactly what failed this
        // suite on an otherwise-healthy change). 250 ms keeps the
        // semantics — "a fresh stall counts in any nonzero window" —
        // without the race; the EXACT boundary math (age == window,
        // negative ages count as fresh) stays pinned deterministically
        // by millisSinceLastStall(nowMs) with its injected clock below.
        assertTrue(BridgeTelemetry.stalledRecently(250L))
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

    /**
     * v1.23.65 — the AGE surface the capture-upload ladders key on. Null
     * when nothing ever stalled; an exact age otherwise (the caller passes
     * the clock, so the test is deterministic); a backwards clock jump
     * (age < 0) is tolerated, never "aged out".
     */
    @Test
    fun millisSinceLastStallIsNullBeforeFirstStallAndExactAfter() {
        BridgeTelemetry.resetForTests()
        assertNull(BridgeTelemetry.millisSinceLastStall(System.currentTimeMillis()))

        BridgeTelemetry.noteDirectStall()
        val stampedAt = BridgeTelemetry.parse(BridgeTelemetry.snapshot())!!.lastStallAtMs
        assertTrue(stampedAt > 0L)
        // The age is exact for any caller-supplied clock...
        assertEquals(5_000L, BridgeTelemetry.millisSinceLastStall(stampedAt + 5_000L))
        assertEquals(
            CaptureUploadPlanner.FAST_LANE_WINDOW_MS,
            BridgeTelemetry.millisSinceLastStall(stampedAt + CaptureUploadPlanner.FAST_LANE_WINDOW_MS),
        )
        // ...including a clock that jumped BACKWARDS past the stamp —
        // the age is negative, and both this surface and
        // stalledRecently treat that as "fresh", never "aged out".
        val negativeAge = BridgeTelemetry.millisSinceLastStall(stampedAt - 60_000L)
        assertNotNull(negativeAge)
        assertTrue(negativeAge!! < 0L)
        assertTrue(BridgeTelemetry.stalledRecently(20 * 60_000L))

        // resetForTests clears the stamp again.
        BridgeTelemetry.resetForTests()
        assertNull(BridgeTelemetry.millisSinceLastStall(System.currentTimeMillis()))
    }

    /**
     * v1.23.66 — the restart-safe stamp. A fresh process seeds its stall
     * memory from the injected loader (the SharedPreferences hook SignalApp
     * installs), noteDirectStall persists through the injected saver, the
     * seed never overwrites a fresher in-memory stamp, a throwing hook is
     * swallowed, and resetForTests detaches everything.
     */
    @Test
    fun persistedStampSeedsAFreshProcessAndNoteDirectStallSaves() {
        BridgeTelemetry.resetForTests()
        // A dead process left a stamp 5 min ago; the new process seeds it
        // and the capture planner sees exactly that age (>= 5 min, well
        // inside the 20-min window — a range, since the wall clock may
        // tick between the stamp and the read).
        val fiveMinAgo = System.currentTimeMillis() - 5 * 60_000L
        BridgeTelemetry.installPersistence(loadStamp = { fiveMinAgo }, saveStamp = null)
        val seededAge = BridgeTelemetry.millisSinceLastStall(System.currentTimeMillis())
        assertNotNull(seededAge)
        assertTrue("seeded age $seededAge", seededAge!! >= 5 * 60_000L && seededAge < 6 * 60_000L)

        // A stall detected NOW persists through the saver (the value a
        // restart would seed from) and keeps memory authoritative.
        var saved: Long? = null
        BridgeTelemetry.installPersistence(loadStamp = { fiveMinAgo }, saveStamp = { saved = it })
        BridgeTelemetry.noteDirectStall()
        assertNotNull(saved)
        assertTrue(saved!! > 0L)
        val stampNow = BridgeTelemetry.parse(BridgeTelemetry.snapshot())!!.lastStallAtMs
        assertEquals(stampNow, saved)

        // Seed-only: installing an OLDER persisted stamp after a fresher
        // in-memory one never rewinds the memory (the fresh detection wins).
        BridgeTelemetry.installPersistence(loadStamp = { fiveMinAgo }, saveStamp = null)
        assertEquals(stampNow, BridgeTelemetry.parse(BridgeTelemetry.snapshot())!!.lastStallAtMs)

        // A loader that THROWS (corrupt prefs) on a FRESH process leaves
        // the v1.23.65 memory-only semantics — no stamp, no crash.
        BridgeTelemetry.resetForTests()
        BridgeTelemetry.installPersistence(
            loadStamp = { throw IllegalStateException("prefs blew up") },
            saveStamp = null,
        )
        assertNull(BridgeTelemetry.millisSinceLastStall(System.currentTimeMillis()))

        // Detach: a saver installed BEFORE resetForTests never fires
        // AFTER it — one test's hooks can never leak into the next case.
        var fired = false
        BridgeTelemetry.installPersistence(loadStamp = null, saveStamp = { fired = true })
        BridgeTelemetry.resetForTests()
        BridgeTelemetry.noteDirectStall()
        assertFalse(fired)
    }

    /**
     * v1.23.66 — the degraded verdict itself survives a simulated restart:
     * seed from a 5-min-old stamp (as a fresh process would) and the
     * planner's fast lane is armed WITHOUT any in-process stall detection.
     */
    @Test
    fun seededStampArmsTheFastLaneLikeAFreshDetection() {
        BridgeTelemetry.resetForTests()
        val fiveMinAgo = System.currentTimeMillis() - 5 * 60_000L
        BridgeTelemetry.installPersistence(loadStamp = { fiveMinAgo }, saveStamp = null)
        // stalledRecently (the degraded pending poll's arm) ...
        assertTrue(BridgeTelemetry.stalledRecently(20 * 60_000L))
        // ... and millisSinceLastStall + the planner agree on PROBE lane,
        // exactly as if the stall had been detected by THIS process.
        val age = BridgeTelemetry.millisSinceLastStall(System.currentTimeMillis())
        assertNotNull(age)
        assertEquals(
            CaptureUploadPlanner.Mode.PROBE_THEN_BRIDGE,
            CaptureUploadPlanner.mode(age),
        )
        // A seed inside the 3-min skip-probe window goes straight to the
        // bridge — the BRIDGE_NOW verdict a fresh detection would earn.
        val twoMinAgo = System.currentTimeMillis() - 2 * 60_000L
        BridgeTelemetry.resetForTests()
        BridgeTelemetry.installPersistence(loadStamp = { twoMinAgo }, saveStamp = null)
        assertEquals(
            CaptureUploadPlanner.Mode.BRIDGE_NOW,
            CaptureUploadPlanner.mode(BridgeTelemetry.millisSinceLastStall(System.currentTimeMillis())),
        )
    }
}
