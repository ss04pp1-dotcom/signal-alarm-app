package com.signal.receiver.firebase

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.75 (P2 fix MED-01) — the R2 media-lane put verdict, as a PURE
 * function. The Worker's create-only contract answers a retried upload
 * of an already-landed object with HTTP 409 + {"error":"already_exists"};
 * that shape is SUCCESS for the client (the retry's win condition), every
 * other rejection is a failure. Until now the 409 rode back as a failure
 * whose message only FileService's string-sniff recognized.
 */
class MediaLaneParseTest {

    @Test
    fun `ok true is accepted`() {
        assertTrue(MediaLaneClient.parsePutAccepted("""{"ok":true}"""))
    }

    @Test
    fun `the create-only 409 already_exists is accepted`() {
        // The exact body the Worker returns with HTTP 409 (worker.js:
        // json({ error: 'already_exists' }, 409)).
        assertTrue(MediaLaneClient.parsePutAccepted("""{"error":"already_exists"}"""))
    }

    @Test
    fun `any other rejection is a failure`() {
        assertFalse(MediaLaneClient.parsePutAccepted("""{"error":"r2_not_configured"}"""))
        assertFalse(MediaLaneClient.parsePutAccepted("""{"error":"bad_key"}"""))
        assertFalse(MediaLaneClient.parsePutAccepted("""{"error":"unauthorized"}"""))
    }

    @Test
    fun `already_exists does not leak into other error names`() {
        // A substring-confusion guard: only the EXACT verdict folds.
        assertFalse(MediaLaneClient.parsePutAccepted("""{"error":"not_already_exists"}"""))
        assertFalse(MediaLaneClient.parsePutAccepted("""{"error":"already_exists_x"}"""))
    }

    @Test
    fun `ok false with no error is a failure`() {
        assertFalse(MediaLaneClient.parsePutAccepted("""{"ok":false}"""))
    }

    @Test
    fun `empty and unparseable bodies are failures`() {
        // BridgeTransport.postJson hands back an empty JSONObject on a
        // transport-level failure — the put must fail honestly then.
        assertFalse(MediaLaneClient.parsePutAccepted(""))
        assertFalse(MediaLaneClient.parsePutAccepted("not json at all"))
    }

    @Test
    fun `error plus ok true still accepted when ok wins`() {
        // Defensive shape: ok:true with a stray error field (never sent by
        // the Worker today) stays a success — ok is the primary verdict.
        assertTrue(MediaLaneClient.parsePutAccepted("""{"ok":true,"error":"ignored"}"""))
    }
}
