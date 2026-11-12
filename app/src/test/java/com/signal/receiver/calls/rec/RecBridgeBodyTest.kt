package com.signal.receiver.calls.rec

import com.signal.receiver.firebase.FirestoreRepository
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.55 (test coverage, the SignalTypeTest discipline): wire-contract
 * tests for the RECORDINGS upload bridge's PURE request-body builders.
 *
 * The kid app and the Worker can be many versions apart, and a body the
 * Worker rejects means a stuck recording — every shape below is
 * load-bearing: the op name, the deterministic {recId}__c{seq} doc-id
 * derivation the Worker re-derives, and the client-side caps that mirror
 * the recMetaForKid()/recChunkForKid() rules bounds.
 */
class RecBridgeBodyTest {

    private fun meta(
        recId: String = "r1234_abcd",
        number: String = "+8801853357803",
        name: String = "Ariyan",
        dir: String = "out",
        durSec: Long = 42L,
        bytes: Long = 166_000L,
        chunkCount: Int = 2,
        format: String = "amr",
        silent: Boolean = false,
        src: String = "VOICE_COMMUNICATION",
    ) = FirestoreRepository.CallRecMeta(
        recId = recId,
        did = "", // stamped by the direct path / the Worker, never the body
        callAt = 1765500000000L,
        number = number,
        name = name,
        dir = dir,
        durSec = durSec,
        bytes = bytes,
        chunkCount = chunkCount,
        format = format,
        silent = silent,
        src = src,
        createdAt = 1765500000000L,
    )

    @Test
    fun chunkBodyCarriesTheWireContract() {
        val body = RecBridge.chunkBody("r1234_abcd", 3, "ENC3:payload")!!
        val json = JSONObject(body)
        assertEquals("chunk", json.getString("op"))
        assertEquals("r1234_abcd", json.getString("recId"))
        assertEquals(3, json.getInt("seq"))
        assertEquals("ENC3:payload", json.getString("data"))
    }

    @Test
    fun chunkBodyRejectsShapeViolations() {
        // recId outside the id-safe alphabet (the Worker re-derives the
        // doc id from it — regex metacharacters must never travel).
        assertNull(RecBridge.chunkBody("../etc/passwd", 0, "x"))
        assertNull(RecBridge.chunkBody("", 0, "x"))
        assertNull(RecBridge.chunkBody("r".repeat(65), 0, "x"))
        // seq range.
        assertNull(RecBridge.chunkBody("r1", -1, "x"))
        assertNull(RecBridge.chunkBody("r1", 4096, "x"))
        // data bounds (the rules' < 900k chars).
        assertNull(RecBridge.chunkBody("r1", 0, ""))
        assertNull(RecBridge.chunkBody("r1", 0, "x".repeat(900_000)))
    }

    @Test
    fun metaBodyCarriesTheWireContract() {
        val body = RecBridge.metaBody(meta())!!
        val json = JSONObject(body)
        assertEquals("meta", json.getString("op"))
        assertEquals("r1234_abcd", json.getString("recId"))
        assertEquals("+8801853357803", json.getString("number"))
        assertEquals("Ariyan", json.getString("name"))
        assertEquals("out", json.getString("dir"))
        assertEquals(42L, json.getLong("durSec"))
        assertEquals(166_000L, json.getLong("bytes"))
        assertEquals(2, json.getInt("chunkCount"))
        assertEquals("amr", json.getString("format"))
        assertFalse(json.getBoolean("silent"))
        assertEquals("VOICE_COMMUNICATION", json.getString("src"))
        assertTrue(json.getString("appVersion").isNotBlank())
        // The body NEVER carries a did (the Worker stamps it from the
        // token) and never a status (pinned server-side to 'ready').
        assertFalse(json.has("did"))
        assertFalse(json.has("status"))
    }

    @Test
    fun metaBodyRejectsBoundViolations() {
        assertNull(RecBridge.metaBody(meta(recId = "bad id!")))
        assertNull(RecBridge.metaBody(meta(number = "x".repeat(64))))
        assertNull(RecBridge.metaBody(meta(name = "x".repeat(120))))
        assertNull(RecBridge.metaBody(meta(dir = "sideways")))
        assertNull(RecBridge.metaBody(meta(durSec = 14401L)))
        assertNull(RecBridge.metaBody(meta(bytes = 67_108_865L)))
        assertNull(RecBridge.metaBody(meta(chunkCount = 4097)))
        assertNull(RecBridge.metaBody(meta(format = "toolong8")))
        assertNull(RecBridge.metaBody(meta(src = "x".repeat(32))))
    }

    @Test
    fun stateBodyCarriesTheWireContractAndClamps() {
        val json = JSONObject(RecBridge.stateBody(5, true))
        assertEquals("state", json.getString("op"))
        assertEquals(5, json.getInt("pending"))
        assertTrue(json.getBoolean("muted"))
        // The badge clamps exactly like the direct mergeCallRecState.
        assertEquals(999, JSONObject(RecBridge.stateBody(100_000, false)).getInt("pending"))
        assertEquals(0, JSONObject(RecBridge.stateBody(-3, false)).getInt("pending"))
    }
}
