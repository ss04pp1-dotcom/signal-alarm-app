package com.signal.receiver.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.22.0 SCREEN CONTROL — wire protocol round-trip tests (pure JVM).
 * The protocol is the contract between two phone builds that can be
 * versions apart; every shape and every rejection below is load-bearing.
 */
class ControlProtocolTest {

    // ---------------------------------------------------------- parse: valid

    @Test
    fun parsesTap() {
        val cmd = ControlProtocol.parseCommand("""{"t":"tap","n":1,"x":0.5,"y":0.31}""")
        assertTrue(cmd is ControlProtocol.Command.Tap)
        cmd as ControlProtocol.Command.Tap
        assertEquals(1L, cmd.seq)
        assertEquals(0.5, cmd.nx, 1e-9)
        assertEquals(0.31, cmd.ny, 1e-9)
    }

    @Test
    fun parsesSwipe() {
        val cmd = ControlProtocol.parseCommand(
            """{"t":"swipe","n":2,"x1":0.1,"y1":0.9,"x2":0.9,"y2":0.1,"d":300}"""
        )
        assertTrue(cmd is ControlProtocol.Command.Swipe)
        cmd as ControlProtocol.Command.Swipe
        assertEquals(300L, cmd.durationMs)
        assertEquals(0.9, cmd.nx2, 1e-9)
    }

    @Test
    fun parsesPath() {
        val cmd = ControlProtocol.parseCommand(
            """{"t":"path","n":3,"p":[[0.28,0.82],[0.5,0.86],[0.72,0.82]],"d":700}"""
        )
        assertTrue(cmd is ControlProtocol.Command.Path)
        cmd as ControlProtocol.Command.Path
        assertEquals(3, cmd.points.size)
        assertEquals(700L, cmd.durationMs)
        assertEquals(0.28, cmd.points[0].nx, 1e-9)
    }

    @Test
    fun parsesEveryKey() {
        for (k in ControlProtocol.KEYS) {
            val cmd = ControlProtocol.parseCommand("""{"t":"key","n":4,"k":"$k"}""")
            assertTrue("key $k must parse", cmd is ControlProtocol.Command.Key)
            cmd as ControlProtocol.Command.Key
            assertEquals(k, cmd.action)
        }
    }

    // --------------------------------------------------------- parse: reject

    @Test
    fun rejectsUnknownKey() {
        assertNull(ControlProtocol.parseCommand("""{"t":"key","n":5,"k":"format"}"""))
    }

    @Test
    fun rejectsOutOfRangeCoordinates() {
        assertNull(ControlProtocol.parseCommand("""{"t":"tap","n":6,"x":1.5,"y":0.5}"""))
        assertNull(ControlProtocol.parseCommand("""{"t":"tap","n":6,"x":-0.1,"y":0.5}"""))
    }

    @Test
    fun rejectsShortAndLongPaths() {
        assertNull(ControlProtocol.parseCommand("""{"t":"path","n":7,"p":[[0.1,0.1]],"d":400}"""))
        val long = (0 until 65).joinToString(",") { "[0.1,0.1]" }
        assertNull(ControlProtocol.parseCommand("""{"t":"path","n":7,"p":[$long],"d":400}"""))
    }

    @Test
    fun rejectsGarbageAndOversize() {
        assertNull(ControlProtocol.parseCommand("not json at all"))
        assertNull(ControlProtocol.parseCommand(null))
        assertNull(ControlProtocol.parseCommand("{\"t\":\"tap\""))
        // The length gate fires BEFORE any JSON parsing — one clean probe.
        val huge = "x".repeat(ControlProtocol.MAX_COMMAND_JSON + 100)
        assertNull(ControlProtocol.parseCommand(huge))
    }

    // ------------------------------------------------------------- builders

    @Test
    fun buildersRoundTripThroughParse() {
        val tap = ControlProtocol.tapJson(11, 0.25, 0.75)
        assertTrue(ControlProtocol.parseCommand(tap) is ControlProtocol.Command.Tap)

        val swipe = ControlProtocol.swipeJson(12, 0.1, 0.9, 0.9, 0.1, 250)
        val sw = ControlProtocol.parseCommand(swipe)
        assertTrue(sw is ControlProtocol.Command.Swipe)
        sw as ControlProtocol.Command.Swipe
        assertEquals(250L, sw.durationMs)

        val path = ControlProtocol.pathJson(
            13,
            listOf(
                ControlProtocol.Pt(0.2, 0.8),
                ControlProtocol.Pt(0.5, 0.85),
                ControlProtocol.Pt(0.8, 0.8),
            ),
            600,
        )
        assertTrue(ControlProtocol.parseCommand(path) is ControlProtocol.Command.Path)

        val key = ControlProtocol.keyJson(14, "home")
        assertTrue(ControlProtocol.parseCommand(key) is ControlProtocol.Command.Key)
    }

    @Test
    fun durationClampedIntoBounds() {
        // Below the floor — a 10 ms stroke is unusable; the builder clamps.
        val fast = ControlProtocol.swipeJson(1, 0.1, 0.1, 0.9, 0.9, 10)
        val f = ControlProtocol.parseCommand(fast) as ControlProtocol.Command.Swipe
        assertTrue(f.durationMs >= ControlProtocol.MIN_DURATION_MS)
        // Above the ceiling — 20 s of injected stroke would look broken.
        val slow = ControlProtocol.swipeJson(2, 0.1, 0.1, 0.9, 0.9, 20_000)
        val s = ControlProtocol.parseCommand(slow) as ControlProtocol.Command.Swipe
        assertTrue(s.durationMs <= ControlProtocol.MAX_DURATION_MS)
    }

    // ---------------------------------------------------------------- acks

    @Test
    fun ackRoundTrip() {
        val ok = ControlProtocol.parseAck(ControlProtocol.encodeAck(ControlProtocol.Ack.Ok, 9))
        assertNotNull(ok)
        assertEquals(9L, ok!!.first)
        assertTrue(ok.second is ControlProtocol.Ack.Ok)

        val cancel = ControlProtocol.parseAck(
            ControlProtocol.encodeAck(ControlProtocol.Ack.Cancelled, 10)
        )
        assertNotNull(cancel)
        assertTrue(cancel!!.second is ControlProtocol.Ack.Cancelled)

        val fail = ControlProtocol.parseAck(
            ControlProtocol.encodeAck(ControlProtocol.Ack.Failed("display_off"), 11)
        )
        assertNotNull(fail)
        assertTrue(fail!!.second is ControlProtocol.Ack.Failed)
        assertEquals("display_off", (fail.second as ControlProtocol.Ack.Failed).reason)
    }

    @Test
    fun parseAckIgnoresUnrelatedText() {
        assertNull(ControlProtocol.parseAck("camswap_ack"))
        assertNull(ControlProtocol.parseAck("pong:12345"))
        assertNull(ControlProtocol.parseAck(""))
    }

    @Test
    fun errorEncodingIsPrefixed() {
        assertTrue(
            ControlProtocol.encodeError("display_wake_failed")
                .startsWith(ControlProtocol.ERR_PREFIX)
        )
    }
}
