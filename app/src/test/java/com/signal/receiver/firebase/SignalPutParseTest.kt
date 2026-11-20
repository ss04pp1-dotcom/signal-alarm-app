package com.signal.receiver.firebase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.82 (the D1 round) — pins [SignalBridgeClient.parsePutResponse],
 * the PURE parser for the owner's /api/signal/put lane (org.json only, no
 * Firebase/Android classes — same pattern as SignalBridgeParseTest).
 */
class SignalPutParseTest {

    @Test
    fun `happy path ok mirrored pushed`() {
        val r = SignalBridgeClient.parsePutResponse(
            """{"ok":true,"signalId":"sig_abc","mirrored":true,"pushed":true}"""
        )
        assertTrue(r is SignalBridgeClient.PutSignalResult.Ok)
        r as SignalBridgeClient.PutSignalResult.Ok
        assertEquals("sig_abc", r.signalId)
        assertTrue(r.mirrored)
        assertTrue(r.pushed)
        assertFalse(r.deferred)
    }

    @Test
    fun `quota day ok not mirrored not pushed`() {
        val r = SignalBridgeClient.parsePutResponse(
            """{"ok":true,"signalId":"sig_x","mirrored":false,"pushed":false}"""
        )
        assertTrue(r is SignalBridgeClient.PutSignalResult.Ok)
        r as SignalBridgeClient.PutSignalResult.Ok
        assertFalse(r.mirrored)
        assertFalse(r.pushed)
    }

    @Test
    fun `deferred answer parses`() {
        val r = SignalBridgeClient.parsePutResponse(
            """{"ok":true,"signalId":"sig_y","mirrored":true,"pushed":false,"deferred":true}"""
        )
        assertTrue(r is SignalBridgeClient.PutSignalResult.Ok)
        r as SignalBridgeClient.PutSignalResult.Ok
        assertTrue(r.deferred)
        assertFalse(r.pushed)
    }

    @Test
    fun `refusal carries the error string`() {
        val r = SignalBridgeClient.parsePutResponse(
            """{"error":"rate_limited"}"""
        )
        assertTrue(r is SignalBridgeClient.PutSignalResult.Refused)
        assertEquals("rate_limited", (r as SignalBridgeClient.PutSignalResult.Refused).error)
    }

    @Test
    fun `shape deviations are link failures`() {
        assertTrue(
            SignalBridgeClient.parsePutResponse("{}") is
                SignalBridgeClient.PutSignalResult.LinkFailed
        )
        // ok:true but no signalId — the caller cannot use the answer.
        assertTrue(
            SignalBridgeClient.parsePutResponse("""{"ok":true,"mirrored":true}""") is
                SignalBridgeClient.PutSignalResult.LinkFailed
        )
        // not JSON at all
        assertTrue(
            SignalBridgeClient.parsePutResponse("gateway timeout") is
                SignalBridgeClient.PutSignalResult.LinkFailed
        )
        // ok:false with no error field (an unknown body)
        assertTrue(
            SignalBridgeClient.parsePutResponse("""{"ok":false}""") is
                SignalBridgeClient.PutSignalResult.LinkFailed
        )
    }
}
