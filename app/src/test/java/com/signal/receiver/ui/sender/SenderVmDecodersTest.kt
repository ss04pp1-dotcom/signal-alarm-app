package com.signal.receiver.ui.sender

import com.signal.receiver.util.PayloadCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.22.7 (audit H10 part 3 — verification): the pure helpers that moved
 * from SenderViewModel to SenderVmDecoders.kt are behavior-locked by these
 * tests. Every decoder round-trips a REAL enc2 payload through
 * [PayloadCrypto] (same envelope the kid phones write), so a regression in
 * the move — wrong visibility, lost statement, altered when-branch — fails
 * here instead of on a phone in the field.
 */
class SenderVmDecodersTest {

    private fun enc(payload: String): String {
        PayloadCrypto.setDerivedKey(
            PayloadCrypto.deriveKeyFromPassword("decoders-test-key")
        )
        return PayloadCrypto.encryptToPayload(payload.toByteArray(Charsets.UTF_8))
    }

    // ------------------------------------------------------------------
    // ChunkReorderer (v1.21.4 M8 + v1.21.5 N3 semantics)
    // ------------------------------------------------------------------

    @Test
    fun `reorderer emits in-order chunks immediately`() {
        val r = ChunkReorderer(stallMs = 60_000L)
        val out = r.offer(0, "a", "d0") + r.offer(1, "a", "d1")
        assertEquals(listOf(0 to "d0", 1 to "d1"), out.map { it.first to it.third })
    }

    @Test
    fun `reorderer buffers a hole and releases in seq order`() {
        val r = ChunkReorderer(stallMs = 60_000L)
        val first = r.offer(0, "a", "d0")
        // seq 2 arrives before seq 1 -> must be buffered, not emitted.
        val buffered = r.offer(2, "a", "d2")
        assertEquals(listOf(0 to "d0"), first.map { it.first to it.third })
        assertTrue(buffered.isEmpty())
        // seq 1 lands -> 1 then 2 both release, in order.
        val released = r.offer(1, "a", "d1")
        assertEquals(
            listOf(1 to "d1", 2 to "d2"),
            released.map { it.first to it.third },
        )
    }

    @Test
    fun `reorderer skips a hole after the stall`() {
        // lastEmitAt only advances on drains; with a fresh reorderer the
        // very first offer cannot stall-skip yet, so warm it up with a
        // drained chunk first, then punch a hole.
        val r = ChunkReorderer(stallMs = 0L)
        r.offer(5, "a", "d5") // defines base seq 5, drains immediately
        // seq 7 with seq 6 missing and stallMs=0 -> skip forward releases 7.
        val out = r.offer(7, "a", "d7")
        assertEquals(listOf(7 to "d7"), out.map { it.first to it.third })
    }

    @Test
    fun `reorderer flush drains the tail in seq order`() {
        val r = ChunkReorderer(stallMs = 60_000L)
        r.offer(0, "a", "d0")
        r.offer(3, "a", "d3")
        r.offer(1, "a", "d1") // 1 releases; 3 stays pending (2 missing)
        val flushed = r.flush()
        assertEquals(listOf(3 to "d3"), flushed.map { it.first to it.third })
        assertTrue(r.flush().isEmpty()) // nothing left
    }

    // v1.23.33 (audit M-13): the base-skip branch — a chunk arriving BELOW
    // the current nextSeq (a late duplicate / already-skipped hole filler
    // after a stall) must be silently IGNORED, never replayed and never
    // stuck in pending forever.
    @Test
    fun `reorderer ignores late chunks below the skip base`() {
        val r = ChunkReorderer(stallMs = 0L)
        // Base 5 drains; 7 stall-skips forward (6 gone forever) and drains.
        r.offer(5, "a", "d5")
        r.offer(7, "a", "d7")
        // NOW the missing 6 finally lands — nextSeq is 8; 6 < 8 must be
        // dropped on the floor (a replay would double-play / reorder).
        val out = r.offer(6, "a", "late6")
        assertTrue(out.isEmpty())
        // And a duplicate of an already-emitted seq is equally dead.
        assertTrue(r.offer(5, "a", "dup5").isEmpty())
        // The next REAL seq still flows normally.
        assertEquals(
            listOf(8 to "d8"),
            r.offer(8, "a", "d8").map { it.first to it.third },
        )
    }

    // Round 2 fix (sendervm#2): the pending ceiling — a flood of far-ahead
    // seqs (hostile/buggy kid, lost base chunk) must not grow the buffer
    // past CHUNK_REORDER_MAX_PENDING; the saturation skip-forward drains it
    // in seq order instead of buffering without bound.
    @Test
    fun `reorderer caps pending growth on a far-ahead flood`() {
        val r = ChunkReorderer(stallMs = 60_000L) // stall can never fire here
        r.offer(0, "a", "d0") // base drains; nextSeq = 1; seq 1 never comes
        val emitted = mutableListOf<Pair<Int, String>>()
        for (seq in 2..200) {
            emitted += r.offer(seq, "a", "d$seq").map { it.first to it.third }
        }
        // The cap released mid-flood (not only at flush time).
        assertTrue(emitted.isNotEmpty())
        val all = emitted + r.flush().map { it.first to it.third }
        // Everything offered eventually came out, strictly in seq order —
        // nothing replayed, nothing stuck in the buffer.
        assertEquals((2..200).map { it to "d$it" }, all)
    }

    // ------------------------------------------------------------------
    // CappedPcmQueue (v1.23.33 audit M-13 — the M-08 ceiling, now tested)
    // ------------------------------------------------------------------

    @Test
    fun `pcm queue caps queued bytes dropping the OLDEST audio`() {
        // 1000-byte cap, 400-byte chunks: after 4 chunks the queue must
        // have dropped the oldest until <= 1000 bytes remain.
        val q = CappedPcmQueue(maxBytes = 1_000L, dropNoticeBytes = Long.MAX_VALUE)
        q.offer(ByteArray(400)) // 400
        q.offer(ByteArray(400)) // 800
        q.offer(ByteArray(400)) // 1200 -> drop oldest -> 800
        assertEquals(800L, q.queuedBytes)
        assertEquals(2, q.size())
        q.offer(ByteArray(400)) // 1200 -> drop oldest -> 800
        assertEquals(800L, q.queuedBytes)
        assertEquals(2, q.size())
        // The oldest was dropped first: what survives is chunk 3 + 4.
        val a = q.poll(); val b = q.poll()
        assertNotNull(a); assertNotNull(b)
        assertTrue(a!!.size == 400 && b!!.size == 400)
        assertTrue(q.poll() == null) // drained
        assertEquals(0L, q.queuedBytes)
    }

    @Test
    fun `pcm queue never drops the chunk that was just offered`() {
        // size > 1 guard: a single HUGE chunk over the cap stays queued —
        // live playback always has something to play, even oversized.
        val q = CappedPcmQueue(maxBytes = 100L, dropNoticeBytes = Long.MAX_VALUE)
        q.offer(ByteArray(5_000))
        assertEquals(1, q.size())
        assertEquals(5_000L, q.queuedBytes)
    }

    @Test
    fun `pcm queue reports the loss note once per notice window`() {
        // 100-byte cap, 400-byte chunks: every offer drops 300 bytes of
        // oldest. notice threshold 300 -> a note on EVERY offer after the
        // first. With a huge threshold -> never a note (silent cap).
        val chatty = CappedPcmQueue(maxBytes = 100L, dropNoticeBytes = 300L)
        assertNull(chatty.offer(ByteArray(400))) // queue: [400], no drop yet
        assertNotNull(chatty.offer(ByteArray(400))) // dropped 300 -> note
        assertNotNull(chatty.offer(ByteArray(400))) // dropped 300 again -> note
        val quiet = CappedPcmQueue(maxBytes = 100L, dropNoticeBytes = 10_000L)
        assertNull(quiet.offer(ByteArray(400)))
        assertNull(quiet.offer(ByteArray(400))) // dropped 300, under 10k -> silent
    }

    @Test
    fun `pcm queue clear resets everything`() {
        val q = CappedPcmQueue(maxBytes = 100L, dropNoticeBytes = Long.MAX_VALUE)
        q.offer(ByteArray(400))
        q.offer(ByteArray(400))
        q.clear()
        assertEquals(0L, q.queuedBytes)
        assertEquals(0, q.size())
        assertTrue(q.poll() == null)
        // Usable again after clear.
        q.offer(ByteArray(50))
        assertEquals(50L, q.queuedBytes)
    }

    // ------------------------------------------------------------------
    // Report decoders — real enc2 round-trips
    // ------------------------------------------------------------------

    @Test
    fun `usage report round trip`() {
        val json = """[
            {"app":"WhatsApp","pkg":"com.whatsapp","min":42,"last":1700000000000},
            {"app":"Chrome","pkg":"com.android.chrome","min":7,"last":1700000009000}
        ]"""
        val rows = decodeUsageReport(enc(json))
        assertNotNull(rows)
        assertEquals(2, rows!!.size)
        assertEquals("WhatsApp", rows[0].app)
        assertEquals("com.whatsapp", rows[0].pkg)
        assertEquals(42L, rows[0].minutes)
        assertEquals(1700000000000L, rows[0].lastUsedMs)
        assertEquals("Chrome", rows[1].app)
    }

    @Test
    fun `usage report rejects garbage`() {
        assertNull(decodeUsageReport("not-a-payload"))
    }

    @Test
    fun `calls and sms report round trip`() {
        val json = """{
            "calls":[{"n":"+8801700000000","name":"Abul","ts":1700000000000,"dur":65,"type":"in"}],
            "sms":[{"a":"+8801800000000","b":"salam","ts":1700000001000,"box":"in"}]
        }"""
        val pair = decodeCallsSmsReport(enc(json))
        assertNotNull(pair)
        val (calls, sms) = pair!!
        assertEquals(1, calls.size)
        assertEquals("Abul", calls[0].name)
        assertEquals("in", calls[0].type)
        assertEquals(65L, calls[0].durSec)
        assertEquals(1, sms.size)
        assertEquals("salam", sms[0].body)
        assertEquals("in", sms[0].box)
    }

    @Test
    fun `calls and sms report tolerates empty object`() {
        val pair = decodeCallsSmsReport(enc("{}"))
        assertNotNull(pair)
        assertTrue(pair!!.first.isEmpty() && pair.second.isEmpty())
    }

    @Test
    fun `notification report round trip`() {
        val json = """[
            {"app":"Messenger","pkg":"com.facebook.orca","title":"Hi","text":"korcho?","ts":1700000000000}
        ]"""
        val rows = decodeNotifReport(enc(json))
        assertNotNull(rows)
        assertEquals(1, rows!!.size)
        assertEquals("korcho?", rows[0].text)
        assertEquals("com.facebook.orca", rows[0].pkg)
    }

    @Test
    fun `file listing round trip with truncation and path joining`() {
        val json = """{
            "path":"/sdcard/DCIM/",
            "root":"/sdcard",
            "total":642,
            "truncated":true,
            "entries":[
                {"n":"Camera","d":true,"s":0,"m":1700000000000},
                {"n":"IMG_1.jpg","d":false,"s":204800,"m":1700000001000}
            ]
        }"""
        val listing = decodeFileList(enc(json))
        assertNotNull(listing)
        assertEquals("/sdcard/DCIM/", listing!!.path)
        assertEquals(642, listing.total)
        assertTrue(listing.truncated)
        assertEquals(2, listing.entries.size)
        // Trailing-slash path joining: "/sdcard/DCIM/" + "IMG_1.jpg".
        assertEquals("/sdcard/DCIM/IMG_1.jpg", listing.entries[1].path)
        assertTrue(listing.entries[0].isDir)
        assertEquals(204800L, listing.entries[1].size)
    }

    @Test
    fun `file listing rejects entries without names`() {
        val json = """{"path":"/x","root":"/","total":1,"truncated":false,
            "entries":[{"n":"","d":false,"s":1,"m":1}]}"""
        val listing = decodeFileList(enc(json))
        assertNotNull(listing)
        assertTrue(listing!!.entries.isEmpty())
    }

    // ------------------------------------------------------------------
    // Formatters + failure texts
    // ------------------------------------------------------------------

    @Test
    fun `formatPosMs renders minutes and padded seconds`() {
        assertEquals("0:00", formatPosMs(0L))
        assertEquals("0:07", formatPosMs(7_000L))
        assertEquals("1:23", formatPosMs(83_000L))
        assertEquals("12:05", formatPosMs(725_000L))
        assertEquals("0:00", formatPosMs(-50L)) // negative clamps to zero
    }

    @Test
    fun `formatReportAge buckets honestly`() {
        val now = System.currentTimeMillis()
        assertEquals("from a previous request", formatReportAge(0L, 0L))
        assertTrue(formatReportAge(now - 30_000L, 0L).contains("just landed"))
        assertTrue(formatReportAge(now - 5 * 60_000L, 0L).contains("5 min"))
        assertTrue(formatReportAge(now - 60 * 60_000L, 0L).contains("1 h ago"))
        assertTrue(formatReportAge(now - 90 * 60_000L, 0L).contains("1 h 30 min"))
    }

    @Test
    fun `newRtSessionId shape`() {
        val id = newRtSessionId()
        assertEquals(20, id.length)
        assertTrue(id.all { it.isDigit() || it in 'a'..'f' })
    }

    @Test
    fun `guessMimeType covers the common families`() {
        assertEquals("image/jpeg", guessMimeType("photo.JPG"))
        assertEquals("video/mp4", guessMimeType("clip.mp4"))
        assertEquals("audio/wav", guessMimeType("rec.wav"))
        assertEquals("application/pdf", guessMimeType("doc.pdf"))
        assertEquals("application/zip", guessMimeType("backup.zip"))
        assertEquals("application/octet-stream", guessMimeType("weird.xyzzy"))
    }

    @Test
    fun `failure texts map known reasons and fall through honestly`() {
        assertTrue(usageFailureText("usage_access_missing").contains("Usage"))
        assertTrue(usageFailureText(null).contains("failed"))
        assertTrue(lockFailureText("device_admin_missing").contains("Protection"))
        assertTrue(callsSmsFailureText("callsms_permission_missing").contains("Calls"))
        assertTrue(notifFailureText("notif_listener_disabled").contains("Notification access"))
        assertTrue(fileFailureText("file_too_large").contains("20 MB"))
        assertTrue(fileFailureText("mystery_reason").contains("failed"))
    }

    // ------------------------------------------------------------------
    // v1.23.87 (the "admin feature phone refuse kore disse" round): the
    // device-admin-missing texts must carry the MANUAL second path (the
    // Open Device Admin List button), or a ROM that refuses the direct
    // activation dialog leaves the owner with no next step.
    // ------------------------------------------------------------------

    @Test
    fun `admin-missing failure texts name the device admin list fallback`() {
        assertTrue(lockFailureText("device_admin_missing").contains("Device Admin List"))
        assertTrue(pinFailureText("device_admin_missing").contains("Device Admin List"))
        assertTrue(wipeFailureText("device_admin_missing").contains("Device Admin List"))
    }

    // ------------------------------------------------------------------
    // v1.23.87 (the "high resolution er photo eto soto kno" round): the
    // photo size line — the honest per-lens dimensions + byte size the
    // Snapshots card prints under every photo.
    // ------------------------------------------------------------------

    @Test
    fun `photo meta sizes format as KB and MB with a dot decimal`() {
        // Delegates to the shared decimal formatter (formatFileSize), so the
        // exact shape matches the file manager everywhere.
        assertEquals("240.0 KB", PhotoMeta(1600, 1200, 240_000, isHd = false).sizeText())
        assertEquals("3.7 MB", PhotoMeta(4608, 3456, 3_700_000, isHd = true).sizeText())
        // The formatter's own decimal boundary: 999,999 bytes is still KB
        // (rounds up to "1000.0 KB"); 1,000,000 flips to MB.
        assertEquals("1000.0 KB", PhotoMeta(1000, 800, 999_999, isHd = false).sizeText())
        assertEquals("1.0 MB", PhotoMeta(1000, 800, 1_000_000, isHd = true).sizeText())
    }

    @Test
    fun `photo meta line names the copy HD or standard`() {
        val hd = PhotoMeta(4608, 3456, 3_700_000, isHd = true).line()
        assertTrue(hd.contains("4608×3456"))
        assertTrue(hd.contains("3.7 MB"))
        assertTrue(hd.endsWith("HD copy"))
        val standard = PhotoMeta(1600, 1200, 240_000, isHd = false).line()
        assertTrue(standard.contains("1600×1200"))
        assertTrue(standard.endsWith("standard"))
    }

    @Test
    fun `photo meta HD inference boundary separates preview from HD lanes`() {
        // The preview lane tops out at 1600 px; the HD lane's own floor
        // (the v1.23.87 A3 rung) is 2560 px. The hydration inference
        // boundary sits between them, so a saved copy is never misbadged.
        assertTrue(PhotoMeta.HD_INFER_MIN_PX > 1600)
        assertTrue(PhotoMeta.HD_INFER_MIN_PX < 2560)
    }

    // ------------------------------------------------------------------
    // v1.23.88 (the "HD copy eshechhe kintu shobi onek chhoto" round).
    // ------------------------------------------------------------------

    @Test
    fun `viewer decode puts every common sensor class at sample 1`() {
        // THE FIELD TRAP (the owner's 2026-11-20 screenshots): the v1.23.87
        // viewer ceiling of 2048 quantised the back lens's 2304 px HD copy
        // to sample 2 = 1152 px — the SAME pixels as the 1280-ceiling card,
        // so the "full-screen zoom" showed no HD detail at all. The card
        // keeps its 1280 ceiling (four photos in heap); the viewer's 4608
        // decodes every sensor class up to 16 MP NATIVE (worst case ONE
        // ~64 MB ARGB bitmap, native heap, transient).
        val card = 1280
        val viewer = 4608
        // Card ladder: sane at card size.
        assertEquals(2, stillDecodeSampleSize(2304, card))   // back HD 2026 field
        assertEquals(2, stillDecodeSampleSize(2448, card))   // front 8 MP landscape
        assertEquals(4, stillDecodeSampleSize(3264, card))   // front 8 MP portrait (longSide)
        assertEquals(4, stillDecodeSampleSize(4608, card))   // 16 MP full
        // Viewer ladder: the classes the field actually lands.
        assertEquals(1, stillDecodeSampleSize(2304, viewer)) // 4 MP binned
        assertEquals(1, stillDecodeSampleSize(2448, viewer)) // 8 MP front
        assertEquals(1, stillDecodeSampleSize(2560, viewer)) // the A3 rung
        assertEquals(1, stillDecodeSampleSize(3072, viewer)) // 3072-class sensor
        assertEquals(1, stillDecodeSampleSize(3264, viewer)) // 8 MP portrait front (longSide)
        assertEquals(1, stillDecodeSampleSize(4000, viewer)) // 12 MP binned / A2 output
        assertEquals(1, stillDecodeSampleSize(4608, viewer)) // 16 MP full
        assertEquals(2, stillDecodeSampleSize(6144, viewer)) // 6144-class -> 3072 px
        assertEquals(2, stillDecodeSampleSize(8000, viewer)) // 48 MP native -> 4000 px
        // The old bug, pinned so it can never return silently: at the
        // v1.23.87 ceiling the 2304 px photo had to fall to sample 2.
        assertEquals(2, stillDecodeSampleSize(2304, 2048))
        // Degenerate inputs stay at sample 1 (the plain decode path).
        assertEquals(1, stillDecodeSampleSize(0, viewer))
        assertEquals(1, stillDecodeSampleSize(-5, viewer))
        assertEquals(1, stillDecodeSampleSize(2304, 0))
    }

    @Test
    fun `pin failure text names the Android 7 locked-phone refusal honestly`() {
        // v1.23.88: on a locked phone the system refuses resetPassword
        // BEFORE any policy check (AOSP android-10.0.0_r41: "Cannot change
        // current password") — the text must say the CATEGORY is refused,
        // not send the owner re-trying different PINs.
        val locked = pinFailureText("password_change_locked")
        assertTrue(locked.contains("ALREADY has a screen lock"))
        assertTrue(locked.contains("Android 7+"))
        assertTrue(locked.contains("different PIN cannot help"))
        // The real policy refusal keeps its retry advice.
        assertTrue(pinFailureText("password_rejected").contains("Try a different one"))
    }
}
