package com.signal.receiver.realtime

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.54 (RT-C) — pure-JVM tests for the HTTPS signaling bridge's
 * response parser ([RealtimeSignaling.parseBridgeSession]). The bridge is
 * the kid's out-of-band session-doc read when its Firestore gRPC channel
 * dies on a carrier NAT; these tests pin the wire contract so an app
 * update and a Worker update can never silently drift apart.
 */
class RtBridgeParseTest {

    private fun fullBody(): String {
        val session = JSONObject()
            .put("kind", "check")
            .put("status", "pending")
            .put("offerSdp", "v=0 offer")
            .put("answerSdp", "v=0 answer")
            .put("kidCandidates", listOf("candidate:1", "candidate:2"))
            .put("ownerCandidates", listOf("candidate:o1"))
            .put("kidDiag", "turn: available (relay possible)")
            .put("ownerIce", "{\"iceServers\":[]}")
            .put("kidIce", JSONObject.NULL)
            .put("stopReason", JSONObject.NULL)
        return JSONObject().put("ok", true).put("session", session).toString()
    }

    @Test
    fun `full session parses with every field`() {
        val s = RealtimeSignaling.parseBridgeSession(fullBody())
        assertTrue("parse failed", s != null)
        s!!
        assertEquals("check", s.kind)
        assertEquals("v=0 offer", s.offerSdp)
        assertEquals("v=0 answer", s.answerSdp)
        assertEquals(2, s.kidCandidates.size)
        assertEquals("candidate:1", s.kidCandidates[0])
        assertEquals(1, s.ownerCandidates.size)
        assertEquals("pending", s.status)
        assertEquals("turn: available (relay possible)", s.kidDiag)
        assertEquals("{\"iceServers\":[]}", s.ownerIce)
        assertNull(s.kidIce)
        assertNull(s.stopReason)
    }

    @Test
    fun `ok false yields null`() {
        assertNull(RealtimeSignaling.parseBridgeSession(JSONObject().put("ok", false).toString()))
    }

    @Test
    fun `missing session object yields null`() {
        assertNull(RealtimeSignaling.parseBridgeSession(JSONObject().put("ok", true).toString()))
    }

    @Test
    fun `absent fields map to defaults`() {
        val body = JSONObject()
            .put("ok", true)
            .put("session", JSONObject().put("status", "live"))
            .toString()
        val s = RealtimeSignaling.parseBridgeSession(body)!!
        assertEquals("live", s.status)
        assertEquals("", s.kind)
        assertNull(s.answerSdp)
        assertNull(s.offerSdp)
        assertTrue(s.kidCandidates.isEmpty())
        assertTrue(s.ownerCandidates.isEmpty())
        assertNull(s.kidDiag)
        assertNull(s.ownerIce)
    }

    @Test
    fun `empty candidate arrays map to empty lists`() {
        val body = JSONObject()
            .put("ok", true)
            .put(
                "session",
                JSONObject()
                    .put("status", "pending")
                    .put("kidCandidates", emptyList<Any>())
                    .put("ownerCandidates", emptyList<Any>())
            )
            .toString()
        val s = RealtimeSignaling.parseBridgeSession(body)!!
        assertTrue(s.kidCandidates.isEmpty())
        assertTrue(s.ownerCandidates.isEmpty())
    }

    @Test
    fun `garbage yields null not a crash`() {
        assertNull(RealtimeSignaling.parseBridgeSession("not json at all"))
        assertNull(RealtimeSignaling.parseBridgeSession("{\"ok\":true,\"session\":\"a string\"}"))
    }

    @Test
    fun `answer delivered over the bridge is byte-identical to the direct read`() {
        // THE field that matters: the owner's answer, exactly as the Worker
        // served it from the server's doc. The consume path compares
        // lastAppliedAnswer against this string — it must survive the JSON
        // round-trip untouched (no trimming, no coercion).
        val big = "v=0\r\no=- 4611731400430051336 2 IN IP4 127.0.0.1\r\n" +
            "s=-\r\nt=0 0\r\na=group:BUNDLE 0 1\r\n" +
            "a=fingerprint:sha-256 AB:CD:EF:01:02:03:04:05:06:07:08:09:0A:0B:0C:0D:0E:0F:10:11:12:13:14:15:16:17:18:19:1A:1B:1C:1D\r\n" +
            "a=setup:passive\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        val body = JSONObject()
            .put("ok", true)
            .put("session", JSONObject().put("status", "pending").put("answerSdp", big))
            .toString()
        assertEquals(big, RealtimeSignaling.parseBridgeSession(body)!!.answerSdp)
    }
}
