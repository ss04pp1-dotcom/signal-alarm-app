package com.signal.receiver.calls.rec

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.0 — pure-JVM codec tests for the call recorder's local metadata
 * (the kid-side [CallRecEntry] JSON round-trip) and the audio-source
 * fallback chain semantics (mirrors ControlProtocolTest's approach: real
 * org.json on the test classpath).
 */
class CallRecModelsTest {

    private fun sample() = CallRecEntry(
        recId = "r1761840000_ab12",
        startedAt = 1761840000000L,
        endedAt = 1761840123000L,
        number = "+8801234567890",
        name = "Mom",
        dir = "in",
        durSec = 123L,
        bytes = 900_000L,
        format = "amr",
        silent = false,
        src = "VOICE_COMMUNICATION",
    )

    @Test
    fun `entry json round trip keeps every field`() {
        val e = sample()
        val back = CallRecEntry.fromJson(e.toJson())
        assertEquals(e, back)
    }

    @Test
    fun `silent entry round trip keeps the flag`() {
        val e = sample().copy(silent = true, src = "MIC", number = "", name = "")
        val back = CallRecEntry.fromJson(e.toJson())
        assertEquals(e, back)
        assertTrue(back!!.silent)
    }

    @Test
    fun `blank recId is rejected`() {
        val e = sample().copy(recId = "")
        assertNull(CallRecEntry.fromJson(e.toJson()))
    }

    @Test
    fun `garbage json is rejected`() {
        assertNull(CallRecEntry.fromJson("not json at all"))
        assertNull(CallRecEntry.fromJson(JSONObject().put("v", 1).toString()))
    }

    @Test
    fun `missing optional fields fall back to honest defaults`() {
        val raw = JSONObject()
            .put("recId", "r1_abcd")
            .put("startedAt", 5L)
            .toString()
        val e = CallRecEntry.fromJson(raw)!!
        assertEquals("r1_abcd", e.recId)
        assertEquals("unknown", e.dir)
        assertEquals("amr", e.format)
        assertEquals(0L, e.durSec)
        assertFalse(e.silent)
    }

    // -------------------------------------------------------- source chain

    @Test
    fun `next uses the pinned source when it is valid`() {
        assertEquals("MIC", CallRecSources.next("MIC"))
        assertEquals("VOICE_CALL", CallRecSources.next("VOICE_CALL"))
    }

    @Test
    fun `next falls back to the chain head for unknown or blank pins`() {
        assertEquals(CallRecSources.CHAIN.first(), CallRecSources.next(""))
        assertEquals(CallRecSources.CHAIN.first(), CallRecSources.next("BOGUS"))
    }

    @Test
    fun `rotate walks the chain and wraps`() {
        assertEquals("MIC", CallRecSources.rotate("VOICE_COMMUNICATION"))
        assertEquals("VOICE_RECOGNITION", CallRecSources.rotate("MIC"))
        assertEquals("VOICE_CALL", CallRecSources.rotate("VOICE_RECOGNITION"))
        assertEquals("VOICE_COMMUNICATION", CallRecSources.rotate("VOICE_CALL"))
    }

    @Test
    fun `every rotation lands inside the chain`() {
        var cur = CallRecSources.CHAIN.first()
        repeat(10) {
            cur = CallRecSources.rotate(cur)
            assertTrue(CallRecSources.CHAIN.contains(cur))
        }
    }

    @Test
    fun `audio source constants match the requested names`() {
        assertEquals(
            android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            CallRecSources.audioSourceConst("VOICE_COMMUNICATION"),
        )
        assertEquals(
            android.media.MediaRecorder.AudioSource.MIC,
            CallRecSources.audioSourceConst("anything-else"),
        )
    }
}
