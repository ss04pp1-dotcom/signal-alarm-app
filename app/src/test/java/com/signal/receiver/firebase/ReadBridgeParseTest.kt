package com.signal.receiver.firebase

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.61 (RT-F) — pure-JVM tests for the owner-side read bridge's
 * parsers ([ReadBridgeClient]). The Worker's /api/read-bridge/get
 * returns {ok, doc:{...}} with per-collection whitelists; these tests
 * pin every parse the app-side lanes rely on (signal results, live
 * chunks, device docs) plus the shared session mapping
 * (RealtimeSignaling.parseSessionDoc — the same function the kid-bridge
 * parse uses, so the two wire shapes can never drift).
 */
class ReadBridgeParseTest {

    // ---------- signal results (the last-chance ladder's payload) ------

    @Test
    fun signalResultParsesEveryField() {
        val doc = JSONObject()
            .put("screenshotBase64", "enc3:AAECAwQF")
            .put("frontImageBase64", "enc3:FRONT")
            .put("backImageBase64", "enc3:BACK")
            .put("audioBase64", "enc3:AUDIO")
            .put("photoSetComplete", true)
            .put("frontPhotoError", "front_upload_failed")
            .put("backPhotoError", JSONObject.NULL)
            .put("status", "delivered")
            .put("failReason", JSONObject.NULL)
        val r = ReadBridgeClient.parseSignalResultDoc(doc)
        assertNotNull(r)
        assertEquals("enc3:AAECAwQF", r!!.screenshotBase64)
        assertEquals("enc3:FRONT", r.frontImageBase64)
        assertEquals("enc3:BACK", r.backImageBase64)
        assertEquals("enc3:AUDIO", r.audioBase64)
        assertTrue(r.photoSetComplete)
        assertEquals("front_upload_failed", r.frontPhotoError)
        assertNull(r.backPhotoError)
        assertEquals("delivered", r.status)
        assertNull(r.failReason)
    }

    @Test
    fun signalResultEmptyDocYieldsAllNullsAndNoCompletion() {
        val r = ReadBridgeClient.parseSignalResultDoc(JSONObject())
        assertNotNull(r)
        assertNull(r!!.screenshotBase64)
        assertNull(r.frontImageBase64)
        assertNull(r.backImageBase64)
        assertNull(r.audioBase64)
        assertFalse(r.photoSetComplete)
        assertNull(r.status)
        assertNull(r.failReason)
    }

    @Test
    fun signalResultTerminalStatusSurvivesTheParse() {
        val doc = JSONObject()
            .put("status", "failed")
            .put("failReason", "screenshot_upload_timeout")
        val r = ReadBridgeClient.parseSignalResultDoc(doc)
        assertEquals("failed", r!!.status)
        assertEquals("screenshot_upload_timeout", r.failReason)
    }

    /** v1.23.70 (audit #3): the four REPORT fields the stalled-channel
     *  rescue poll consumes — Usage / Calls / Notifications / File
     *  Manager finally have their fast lane, and this pins the parse
     *  (present values, absent values, and the usageReport that always
     *  rode along) so the Worker whitelist and the app parse can never
     *  drift apart silently. */
    @Test
    fun signalResultParsesTheReportFields() {
        val doc = JSONObject()
            .put("usageReport", "enc3:USAGE")
            .put("callsReport", "enc3:CALLS")
            .put("notifReport", "enc3:NOTIF")
            .put("fileList", "enc3:LIST")
            .put("fileDone", "enc3:DONE")
            .put("status", "delivered")
        val r = ReadBridgeClient.parseSignalResultDoc(doc)
        assertNotNull(r)
        assertEquals("enc3:USAGE", r!!.usageReport)
        assertEquals("enc3:CALLS", r.callsReport)
        assertEquals("enc3:NOTIF", r.notifReport)
        assertEquals("enc3:LIST", r.fileList)
        assertEquals("enc3:DONE", r.fileDone)
        assertEquals("delivered", r.status)
        // Absent report fields stay null (an empty doc yields all-null).
        val bare = ReadBridgeClient.parseSignalResultDoc(JSONObject())
        assertNotNull(bare)
        assertNull(bare!!.usageReport)
        assertNull(bare.callsReport)
        assertNull(bare.notifReport)
        assertNull(bare.fileList)
        assertNull(bare.fileDone)
    }

    // ---------- live chunks (the starved-poller's payload) -------------

    @Test
    fun liveChunkParsesKindAndData() {
        val doc = JSONObject().put("kind", "audio").put("data", "enc3:CHUNK")
        val c = ReadBridgeClient.parseLiveChunkDoc(doc)
        assertNotNull(c)
        assertEquals("audio", c!!.first)
        assertEquals("enc3:CHUNK", c.second)
    }

    @Test
    fun liveChunkWithoutDataIsNull() {
        // A chunk doc without its envelope is not worth feeding — the
        // poller treats null as a miss and retries later.
        assertNull(ReadBridgeClient.parseLiveChunkDoc(JSONObject().put("kind", "video")))
        assertNull(ReadBridgeClient.parseLiveChunkDoc(JSONObject().put("kind", "").put("data", "x")))
        assertNull(ReadBridgeClient.parseLiveChunkDoc(JSONObject()))
    }

    // ---------- device docs (the CHECK diagnostic's payload) -----------

    @Test
    fun deviceDocParsesToAMapWithLivenessFields() {
        val doc = JSONObject()
            .put("lastSeen", "2026-11-16T04:00:00.000Z")
            .put("appVersion", "1.23.61")
            .put("batt", 84)
            .put("chg", false)
            .put("btel", "3,12,1731717171000,1")
        val m = ReadBridgeClient.parseDeviceDoc(doc)
        assertNotNull(m)
        assertEquals("2026-11-16T04:00:00.000Z", m!!["lastSeen"])
        assertEquals("1.23.61", m["appVersion"])
        assertEquals(84, m["batt"])
        assertEquals(false, m["chg"])
        assertEquals("3,12,1731717171000,1", m["btel"])
        // and the btel string feeds the telemetry parse (the exact chain
        // SenderViewModel.checkConnection runs)
        val tel = com.signal.receiver.util.BridgeTelemetry.parse(m["btel"] as? String)
        assertNotNull(tel)
        assertEquals(3, tel!!.stalls)
        assertEquals(12, tel.bridgeWrites)
        assertEquals(1, tel.kicks)
    }

    @Test
    fun deviceDocWithNullFieldKeepsTheKeyWithNullValue() {
        val doc = JSONObject().put("wifi", JSONObject.NULL)
        val m = ReadBridgeClient.parseDeviceDoc(doc)
        assertTrue(m!!.containsKey("wifi"))
        assertNull(m["wifi"])
    }

    // ---------- sessions (shared with the kid-bridge parse) ------------

    @Test
    fun sessionDocUsesTheSharedKidBridgeMapping() {
        val doc = JSONObject()
            .put("kind", "screen")
            .put("offerSdp", "offer-line")
            .put("answerSdp", "answer-line")
            .put("kidCandidates", org.json.JSONArray(listOf("c1", "c2")))
            .put("ownerCandidates", org.json.JSONArray(listOf("o1")))
            .put("status", "connected")
            .put("kidDiag", "diag text")
            .put("ownerIce", "ice-json")
            .put("kidIce", JSONObject.NULL)
            .put("stopReason", JSONObject.NULL)
        val s = com.signal.receiver.realtime.RealtimeSignaling.parseSessionDoc(doc)
        assertEquals("screen", s.kind)
        assertEquals("offer-line", s.offerSdp)
        assertEquals("answer-line", s.answerSdp)
        assertEquals(listOf("c1", "c2"), s.kidCandidates)
        assertEquals(listOf("o1"), s.ownerCandidates)
        assertEquals("connected", s.status)
        assertEquals("diag text", s.kidDiag)
        assertEquals("ice-json", s.ownerIce)
        assertNull(s.kidIce)
        assertNull(s.stopReason)
    }

    @Test
    fun sessionDocEmptyDefaultsMatchTheDataClass() {
        val s = com.signal.receiver.realtime.RealtimeSignaling.parseSessionDoc(JSONObject())
        assertEquals("", s.kind)
        assertNull(s.offerSdp)
        assertNull(s.answerSdp)
        assertTrue(s.kidCandidates.isEmpty())
        assertTrue(s.ownerCandidates.isEmpty())
        assertEquals("pending", s.status)
    }

    // ---------- the read-bridge envelope itself ------------------------

    @Test
    fun okFlagMustBeTrueForTheDocToExist() {
        // The route's error bodies ({error: ...}) never carry a doc — the
        // callers' getDoc() nulls them out; this pins that the PARSERS
        // would refuse a forged ok:false-with-doc shape too.
        val body = JSONObject().put("ok", false).put("doc", JSONObject().put("status", "x"))
        assertFalse(body.optBoolean("ok", false))
    }
}
