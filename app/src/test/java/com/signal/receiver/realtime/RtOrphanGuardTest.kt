package com.signal.receiver.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.53 (RT-B): the orphan guard that replaced the hard 10-minute
 * session cap ("10 minute por automatic off hoye jay"). Every verdict
 * below is load-bearing for the owner's complaint:
 *
 *  - a link that stays UP never ends the session (the cap used to);
 *  - a link that heals inside the grace never ends it either;
 *  - only a link dead for the WHOLE grace ends it — and says why;
 *  - a never-connected session is bounded by the belt, not by a timer
 *    that also kills healthy long streams.
 */
class RtOrphanGuardTest {

    private class Clock(var now: Long = 0L) {
        fun advance(ms: Long) {
            now += ms
        }
    }

    private fun guard(clock: Clock) = RtOrphanGuard(
        graceMs = 3 * 60_000L,
        neverConnectedBeltMs = 5 * 60_000L,
        clock = { clock.now },
    )

    @Test
    fun `a live link never ends the session`() {
        val clock = Clock()
        val g = guard(clock).also { it.onSessionStart() }
        g.onLinkUp()
        // Twelve 30-s ticks — the old cap died at tick 20 (10 min); the
        // guard must keep saying "keep streaming" for as long as the link
        // is up.
        repeat(24) {
            clock.advance(30_000L)
            assertNull("tick ${it + 1} must not end a live session", g.tick())
        }
        assertTrue(g.everConnected)
    }

    @Test
    fun `a dead link ends the session only after the full grace`() {
        val clock = Clock()
        val g = guard(clock).also { it.onSessionStart() }
        g.onLinkUp()
        g.onLinkDown()
        // One second short of the grace: still alive.
        clock.advance(3 * 60_000L - 1_000L)
        assertNull(g.tick())
        // Past the grace: the honest verdict.
        clock.advance(2_000L)
        assertEquals("link_dead", g.tick())
    }

    @Test
    fun `a healing link resets the dead clock and survives`() {
        val clock = Clock()
        val g = guard(clock).also { it.onSessionStart() }
        g.onLinkUp()
        // Drop, sit inside the grace, then heal (a relay retry rebuild or
        // an ICE self-heal — exactly what the grace window exists for).
        g.onLinkDown()
        clock.advance(2 * 60_000L)
        assertNull(g.tick())
        g.onLinkUp()
        clock.advance(2 * 60_000L)
        assertNull("a healed link must never carry the old dead clock", g.tick())
        // A LATER drop starts a FRESH grace, not the leftover of the old one.
        g.onLinkDown()
        clock.advance(3 * 60_000L - 1_000L)
        assertNull(g.tick())
    }

    @Test
    fun `flapping does not reset the dead clock`() {
        val clock = Clock()
        val g = guard(clock).also { it.onSessionStart() }
        g.onLinkUp()
        g.onLinkDown()
        // Repeated onLinkDown calls (DISCONNECTED flapping without any
        // CONNECTED in between) must not re-arm the clock from zero.
        clock.advance(90_000L)
        g.onLinkDown()
        clock.advance(90_000L)
        g.onLinkDown()
        assertEquals("flap must not reset the clock", "link_dead", g.tick())
    }

    @Test
    fun `a never-connected session is bounded by the belt`() {
        val clock = Clock()
        val g = guard(clock).also { it.onSessionStart() }
        // Setup phase, engine still connecting (no onLinkUp yet) — the
        // honest watchdogs normally end this far earlier; the belt is the
        // backstop when they leak.
        clock.advance(5 * 60_000L - 1_000L)
        assertNull(g.tick())
        clock.advance(2_000L)
        assertEquals("never_connected", g.tick())
        assertFalse(g.everConnected)
    }

    @Test
    fun `a late connect retires the belt`() {
        val clock = Clock()
        val g = guard(clock).also { it.onSessionStart() }
        clock.advance(4 * 60_000L) // inside the belt window…
        g.onLinkUp() // …but the link finally comes up
        clock.advance(10 * 60_000L) // …and streams long after the belt
        assertNull("a connected session is never ended by the belt", g.tick())
        assertTrue(g.everConnected)
    }

    @Test
    fun `each session gets a fresh guard`() {
        val clock = Clock()
        val a = guard(clock).also { it.onSessionStart() }
        a.onLinkUp()
        a.onLinkDown()
        clock.advance(3 * 60_000L)
        assertEquals("link_dead", a.tick())
        // The replacing session's guard knows nothing of the old one.
        val b = guard(clock).also { it.onSessionStart() }
        assertNull(b.tick())
        assertFalse(b.everConnected)
    }
}
