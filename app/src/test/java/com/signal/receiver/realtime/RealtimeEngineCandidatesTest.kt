package com.signal.receiver.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.IceCandidate

/**
 * v1.22.5 (audit LOW "test coverage"): JVM tests for the realtime engine's
 * PURE companion helpers — the ICE candidate wire format and the candidate
 * diagnostics that the relay-only retry decision reads. Only code with no
 * Android / no WebRTC factory init is covered here (CI runs these on both
 * flavors); the full engine needs a device.
 *
 * Why these two are contract:
 *  - candidateToString/stringToCandidate is the candidate wire format on
 *    the rt_sessions signaling doc — old and new phone builds must keep
 *    inter-operating.
 *  - countCandidates text ("host=… srflx=… relay=…") is what the kid diag
 *    writes and RealtimeService greps for "relay=0" when explaining a dead
 *    TURN allocation.
 */
class RealtimeEngineCandidatesTest {

    // ------------------------------------------------- countCandidates (diag)

    @Test
    fun emptySetCountsAllZeroesWithoutPrflx() {
        assertEquals("host=0 srflx=0 relay=0", RealtimeEngine.countCandidates(emptyList()))
    }

    @Test
    fun countsEachTyp() {
        val sdps = listOf(
            "candidate:1 1 udp 1 10.0.0.5 typ host",
            "candidate:2 1 udp 1 10.0.0.6 typ host",
            "candidate:3 1 udp 1 1.2.3.4 typ srflx",
            "candidate:4 1 tcp 1 9.9.9.9 typ relay",
        )
        assertEquals("host=2 srflx=1 relay=1", RealtimeEngine.countCandidates(sdps))
    }

    @Test
    fun prflxOnlyAppearsWhenNonZero() {
        val with = listOf("candidate:5 1 udp 1 5.6.7.8 typ prflx")
        assertEquals("host=0 srflx=0 relay=0 prflx=1", RealtimeEngine.countCandidates(with))
        val without = listOf("candidate:6 1 udp 1 5.6.7.8 typ srflx")
        assertEquals("host=0 srflx=1 relay=0", RealtimeEngine.countCandidates(without))
    }

    @Test
    fun stringsWithoutATypAreIgnoredNotCrashes() {
        val sdps = listOf("", "not a candidate at all", "candidate:7 1 udp 1 1.1.1.1 typ relay")
        assertEquals("host=0 srflx=0 relay=1", RealtimeEngine.countCandidates(sdps))
    }

    // ----------------------------------------- candidate wire format (rt doc)

    @Test
    fun candidateRoundTripsThroughTheWireString() {
        val original = IceCandidate("audio", 0, "candidate:1234 1 udp 2130706431 typ host")
        val encoded = RealtimeEngine.candidateToString(original)
        val decoded = RealtimeEngine.stringToCandidate(encoded)
        assertNotNull(decoded)
        assertEquals(original.sdpMid, decoded!!.sdpMid)
        assertEquals(original.sdpMLineIndex, decoded.sdpMLineIndex)
        assertEquals(original.sdp, decoded.sdp)
    }

    @Test
    fun wireStringUsesThePipeSeparatorAndKeepsSdpIntact() {
        val sdp = "candidate:999 1 udp 1694498815 typ relay"   // sdp has no '|'
        val encoded = RealtimeEngine.candidateToString(IceCandidate("0", 7, sdp))
        assertEquals(3, encoded.split("|").size)
        assertTrue(encoded.endsWith(sdp))
    }

    @Test
    fun malformedWireStringsYieldNullNeverAnException() {
        // A truncated / tampered doc field must degrade to null so the
        // flush loop can skip it instead of dying mid-session.
        assertNull(RealtimeEngine.stringToCandidate("no-separator"))
        assertNull(RealtimeEngine.stringToCandidate("audio|notanumber|sdp"))
        assertNull(RealtimeEngine.stringToCandidate(""))
    }

    @Test
    fun emptySdpStillParsesByDesign() {
        // "a|0|" (empty sdp) parses: separator + valid index is a valid
        // shape, the empty candidate simply never matches anything.
        val decoded = RealtimeEngine.stringToCandidate("a|0|")
        assertEquals("a", decoded!!.sdpMid)
        assertEquals(0, decoded.sdpMLineIndex)
        assertEquals("", decoded.sdp)
    }
}
