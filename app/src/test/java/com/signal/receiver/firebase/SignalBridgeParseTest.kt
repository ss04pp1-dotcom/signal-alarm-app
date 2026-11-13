package com.signal.receiver.firebase

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.59 (RT-D) — pure-JVM tests for the signals+presence bridge's
 * response parser ([SignalBridgeClient.parsePendingList]). The pending
 * poll is the kid's out-of-band catch-up when its Firestore gRPC channel
 * is black-holed; these tests pin the wire contract so an app update and
 * a Worker update can never silently drift apart.
 */
class SignalBridgeParseTest {

    private fun fullBody(): String {
        val s1 = JSONObject()
            .put("signalId", "sig_a")
            .put("type", "screenshot")
            .put("title", "Screenshot")
            .put("message", "")
            .put("senderName", "Owner")
            .put("createdAt", "2026-11-13T04:00:00.000Z")
            .put("status", "pushed")
        val s2 = JSONObject()
            .put("signalId", "sig_b")
            .put("type", "photo")
            .put("title", "Photo")
            .put("message", "front")
            .put("senderName", JSONObject.NULL)
            .put("createdAt", JSONObject.NULL)
            .put("status", JSONObject.NULL)
        return JSONObject()
            .put("ok", true)
            .put("signals", listOf(s1, s2))
            .toString()
    }

    @Test
    fun `full pending list parses with every field`() {
        val now = 1_763_000_000_000L
        val list = SignalBridgeClient.parsePendingList(fullBody(), now)
        assertNotNull("parse failed", list)
        list!!
        assertEquals(2, list.size)
        val a = list[0]
        assertEquals("sig_a", a.signalId)
        assertEquals("screenshot", a.type)
        assertEquals("Screenshot", a.title)
        assertEquals("", a.message)
        assertEquals("Owner", a.senderName)
        assertEquals("pushed", a.status)
        // RFC3339 -> epoch millis
        assertEquals(1794542400000L, a.createdAtMs)
        val b = list[1]
        assertEquals("sig_b", b.signalId)
        assertNull(b.senderName)
        assertNull(b.status)
        // absent createdAt -> the caller's now (same tolerance as
        // SignalsListener.parse for a doc without a timestamp)
        assertEquals(now, b.createdAtMs)
    }

    @Test
    fun `empty list parses to empty`() {
        val body = JSONObject().put("ok", true).put("signals", listOf<String>()).toString()
        val list = SignalBridgeClient.parsePendingList(body, 0L)
        assertNotNull(list)
        assertTrue(list!!.isEmpty())
    }

    @Test
    fun `not ok body returns null`() {
        val body = JSONObject().put("ok", false).put("error", "rate_limited").toString()
        assertNull(SignalBridgeClient.parsePendingList(body, 0L))
    }

    @Test
    fun `missing signals array returns null`() {
        val body = JSONObject().put("ok", true).toString()
        assertNull(SignalBridgeClient.parsePendingList(body, 0L))
    }

    @Test
    fun `garbage body returns null`() {
        assertNull(SignalBridgeClient.parsePendingList("not json at all", 0L))
        assertNull(SignalBridgeClient.parsePendingList("{}", 0L))
    }

    @Test
    fun `rows without signalId are skipped, unparseable dates fall back to now`() {
        val s1 = JSONObject().put("type", "screenshot") // no signalId -> skipped
        val s2 = JSONObject()
            .put("signalId", "sig_c")
            .put("type", "alarm")
            .put("title", "")
            .put("message", "")
            .put("createdAt", "not-a-date") // unparseable -> now
            .put("status", "sent")
        val body = JSONObject().put("ok", true).put("signals", listOf(s1, s2)).toString()
        val now = 1_763_999_999_999L
        val list = SignalBridgeClient.parsePendingList(body, now)
        assertNotNull(list)
        assertEquals(1, list!!.size)
        assertEquals("sig_c", list[0].signalId)
        assertEquals(now, list[0].createdAtMs)
    }
}
