package com.signal.receiver.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    // v1.23.31: the AUTO-UNLOCK brighten key is a first-class key — the
    // kid's runKey special-cases it (RealtimeService owns the dim layers),
    // and the owner's quick-key row + brightenAfterUnlock both send it.
    @Test
    fun brightKeyIsLegalAndPinned() {
        assertTrue("bright must be in KEYS", "bright" in ControlProtocol.KEYS)
        val cmd = ControlProtocol.parseCommand("""{"t":"key","n":9,"k":"bright"}""")
        assertTrue(cmd is ControlProtocol.Command.Key)
        cmd as ControlProtocol.Command.Key
        assertEquals("bright", cmd.action)
    }

    // v1.23.64: "dim" is the owner's stealth key (the near-black display
    // treatment, the pair of "bright") — pinned like "bright". The
    // v1.23.63 "arm" (BLACKOUT) key is RETIRED with the whole feature:
    // the honesty rule says the wire must not accept it anymore.
    @Test
    fun dimKeyIsLegalAndPinned() {
        assertTrue("dim must be in KEYS", "dim" in ControlProtocol.KEYS)
        val cmd = ControlProtocol.parseCommand("""{"t":"key","n":10,"k":"dim"}""")
        assertTrue(cmd is ControlProtocol.Command.Key)
        cmd as ControlProtocol.Command.Key
        assertEquals("dim", cmd.action)
        assertFalse("arm must NOT be a key", "arm" in ControlProtocol.KEYS)
        assertNull(ControlProtocol.parseCommand("""{"t":"key","n":10,"k":"arm"}"""))
        assertFalse("curtain must NOT be a key", "curtain" in ControlProtocol.KEYS)
        assertNull(ControlProtocol.parseCommand("""{"t":"key","n":10,"k":"curtain"}"""))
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
    fun parseAckRejectsNegativeSeq() {
        // Round 2 fix (rtclient#7): junk/hostile negative seqs are malformed
        // (parseCommand requires n >= 1); seq 0 stays the bad_message channel.
        assertNull(ControlProtocol.parseAck("ctl_ok:-1"))
        assertNull(ControlProtocol.parseAck("ctl_cancel:-7"))
        assertNull(ControlProtocol.parseAck("ctl_fail:-3:display_off"))
        assertNotNull(ControlProtocol.parseAck("ctl_ok:0"))
        assertNotNull(ControlProtocol.parseAck("ctl_fail:0:bad_message"))
    }

    @Test
    fun errorEncodingIsPrefixed() {
        assertTrue(
            ControlProtocol.encodeError("display_wake_failed")
                .startsWith(ControlProtocol.ERR_PREFIX)
        )
    }

    // ------------------------------------------- v1.23.27 unlock records pull

    @Test
    fun parsesUgpull() {
        val cmd = ControlProtocol.parseCommand("""{"t":"ugpull","n":5}""")
        assertTrue(cmd is ControlProtocol.Command.PullRecords)
        assertEquals(5L, (cmd as ControlProtocol.Command.PullRecords).seq)
    }

    @Test
    fun ugpullBuilderRoundTrips() {
        val json = ControlProtocol.ugpullJson(21)
        val cmd = ControlProtocol.parseCommand(json)
        assertTrue(cmd is ControlProtocol.Command.PullRecords)
        assertEquals(21L, (cmd as ControlProtocol.Command.PullRecords).seq)
    }

    private fun pullGesture(
        steps: Int,
        id: String = "trail1",
    ): com.signal.receiver.ui.control.UnlockGesture {
        val list = (1..steps).map {
            com.signal.receiver.ui.control.RecordedStep(
                kind = "tap",
                nx = (it % 10) / 10.0,
                ny = 0.8,
                dtMs = 200,
                digit = (it % 10).toString(),
            )
        }
        return com.signal.receiver.ui.control.UnlockGesture(
            id = id, name = "21:14 4279 unlocked", createdAtMs = 1_700_000_000_000L,
            targetDeviceId = "", steps = list,
        )
    }

    @Test
    fun ugrecEncodesParsesAndChunks() {
        val g = pullGesture(steps = 40)
        assertEquals(3, ControlProtocol.chunkCount(g))
        val lines = (0 until 3).map { ControlProtocol.encodeUgrec(g, it) }
        // Every line parses back into its slice, digits intact.
        val c0 = ControlProtocol.parseUgrec(lines[0])!!
        assertEquals("trail1", c0.gid)
        assertEquals(0, c0.idx)
        assertEquals(3, c0.total)
        assertEquals(16, c0.steps.size)
        assertEquals("2", c0.steps[1].digit) // step 2 of the trail
        val c2 = ControlProtocol.parseUgrec(lines[2])!!
        assertEquals(8, c2.steps.size) // 40 - 2*16
        // All steps reassemble to the original trail.
        assertEquals(g.steps, (0 until 3).flatMap { ControlProtocol.parseUgrec(lines[it])!!.steps })
        // Chunk bounds are enforced.
        assertNull(ControlProtocol.parseUgrec(lines[0].replace("\"i\":0", "\"i\":3")))
    }

    @Test
    fun chunkCountMath() {
        assertEquals(1, ControlProtocol.chunkCount(pullGesture(1)))
        assertEquals(1, ControlProtocol.chunkCount(pullGesture(16)))
        assertEquals(2, ControlProtocol.chunkCount(pullGesture(17)))
        assertEquals(4, ControlProtocol.chunkCount(pullGesture(64)))
    }

    @Test
    fun ugrecRejectsHostileShapes() {
        val g = pullGesture(steps = 4)
        val good = ControlProtocol.encodeUgrec(g, 0)
        // Not a ugrec line at all.
        assertNull(ControlProtocol.parseUgrec(good.removePrefix("ugrec:")))
        assertNull(ControlProtocol.parseUgrec("hello"))
        // Oversize payload — the length gate fires before parsing.
        assertNull(
            ControlProtocol.parseUgrec(
                ControlProtocol.REC_PREFIX + "x".repeat(ControlProtocol.MAX_UGREC_JSON + 10)
            )
        )
        // Bad index / totals.
        assertNull(ControlProtocol.parseUgrec(good.replace("\"i\":0", "\"i\":5")))
        assertNull(ControlProtocol.parseUgrec(good.replace("\"i\":0", "\"i\":-1")))
        assertNull(ControlProtocol.parseUgrec(good.replace("\"n\":1", "\"n\":0")))
        assertNull(
            ControlProtocol.parseUgrec(
                good.replace("\"n\":1", "\"n\":${ControlProtocol.MAX_UGREC_JSON}")
            )
        )
        // Blank / oversized gid.
        assertNull(ControlProtocol.parseUgrec(good.replace("\"trail1\"", "\"\"")))
        assertNull(
            ControlProtocol.parseUgrec(good.replace("\"trail1\"", "\"" + "x".repeat(65) + "\""))
        )
        // A malformed step inside poisons the whole chunk.
        assertNull(
            ControlProtocol.parseUgrec(
                good.replace("\"t\":\"tap\"", "\"t\":\"tap\",\"x\":9.9")
            )
        )
        // The ack parser stays blind to ugrec lines (different lanes).
        assertNull(ControlProtocol.parseAck(good))
    }

    @Test
    fun ugrecKeepsHonestDefaults() {
        val g = pullGesture(steps = 2)
        val stripped = ControlProtocol.encodeUgrec(g, 0)
            .replace("\"name\":\"21:14 4279 unlocked\"", "\"name\":\"\"")
            .replace("\"at\":1700000000000", "\"at\":0")
        val c = ControlProtocol.parseUgrec(stripped)!!
        assertEquals("Unlock", c.name) // blank name -> the honest default
        assertEquals(0L, c.atMs)
    }

    // --------------------------------------------- v1.23.28 replay step builder

    /**
     * commandForStep is the shared choke point both replay paths use —
     * whatever it builds MUST parse back as the command the kid expects.
     */
    @Test
    fun commandForStepBuildsParseableCommands() {
        val tap = com.signal.receiver.ui.control.RecordedStep(
            kind = "tap", nx = 0.31, ny = 0.52, dtMs = 200, digit = "4")
        val cmdT = ControlProtocol.parseCommand(ControlProtocol.commandForStep(11, tap))
        assertTrue(cmdT is ControlProtocol.Command.Tap)
        cmdT as ControlProtocol.Command.Tap
        assertEquals(11L, cmdT.seq)
        assertEquals(0.31, cmdT.nx, 1e-9)
        assertEquals(0.52, cmdT.ny, 1e-9)

        val swipe = com.signal.receiver.ui.control.RecordedStep(
            kind = "swipe", nx = 0.1, ny = 0.9, nx2 = 0.9, ny2 = 0.1,
            durMs = 350, dtMs = 200)
        val cmdS = ControlProtocol.parseCommand(ControlProtocol.commandForStep(12, swipe))
        assertTrue(cmdS is ControlProtocol.Command.Swipe)
        cmdS as ControlProtocol.Command.Swipe
        assertEquals(350L, cmdS.durationMs)

        val path = com.signal.receiver.ui.control.RecordedStep(
            kind = "path",
            points = (0..70).map { it / 70.0 to (it % 7) / 10.0 }, // 71 -> truncated to 64
            durMs = 900, dtMs = 200)
        val cmdP = ControlProtocol.parseCommand(ControlProtocol.commandForStep(13, path))
        assertTrue(cmdP is ControlProtocol.Command.Path)
        cmdP as ControlProtocol.Command.Path
        assertEquals(ControlProtocol.MAX_PATH_POINTS, cmdP.points.size)
        assertEquals(900L, cmdP.durationMs)

        val key = com.signal.receiver.ui.control.RecordedStep(
            kind = "key", action = "home", dtMs = 200)
        val cmdK = ControlProtocol.parseCommand(ControlProtocol.commandForStep(14, key))
        assertTrue(cmdK is ControlProtocol.Command.Key)
        cmdK as ControlProtocol.Command.Key
        assertEquals("home", cmdK.action)
    }

    // ------------------------------------------- v1.23.86 advanced touch adds

    /** The three new gesture kinds parse, clamp, and round-trip. */
    @Test
    fun parsesLongPress() {
        val cmd = ControlProtocol.parseCommand(
            """{"t":"long","n":5,"x":0.5,"y":0.31,"d":650}"""
        )
        assertTrue(cmd is ControlProtocol.Command.LongPress)
        cmd as ControlProtocol.Command.LongPress
        assertEquals(5L, cmd.seq)
        assertEquals(0.5, cmd.nx, 1e-9)
        assertEquals(0.31, cmd.ny, 1e-9)
        assertEquals(650L, cmd.durationMs)
        // A missing "d" defaults (the sender chose not to express the hold);
        // an out-of-band hold clamps into the protocol's own bounds.
        val defaulted = ControlProtocol.parseCommand(
            """{"t":"long","n":6,"x":0.5,"y":0.31}"""
        ) as ControlProtocol.Command.LongPress
        assertEquals(ControlProtocol.DEFAULT_LONG_MS, defaulted.durationMs)
        val clamped = ControlProtocol.parseCommand(
            """{"t":"long","n":7,"x":0.5,"y":0.31,"d":9999}"""
        ) as ControlProtocol.Command.LongPress
        assertEquals(ControlProtocol.MAX_LONG_MS, clamped.durationMs)
    }

    @Test
    fun parsesDoubleTap() {
        val cmd = ControlProtocol.parseCommand("""{"t":"dtap","n":8,"x":0.42,"y":0.6}""")
        assertTrue(cmd is ControlProtocol.Command.DTap)
        cmd as ControlProtocol.Command.DTap
        assertEquals(8L, cmd.seq)
        assertEquals(0.42, cmd.nx, 1e-9)
        assertEquals(0.6, cmd.ny, 1e-9)
    }

    @Test
    fun parsesPinchBothDirections() {
        val out = ControlProtocol.parseCommand(
            """{"t":"pinch","n":9,"x":0.5,"y":0.5,"s":1,"d":350}"""
        )
        assertTrue(out is ControlProtocol.Command.Pinch)
        out as ControlProtocol.Command.Pinch
        assertTrue(out.spread)
        assertEquals(350L, out.durationMs)
        val inCmd = ControlProtocol.parseCommand(
            """{"t":"pinch","n":10,"x":0.5,"y":0.5,"s":-1}"""
        )
        assertTrue(inCmd is ControlProtocol.Command.Pinch)
        assertFalse((inCmd as ControlProtocol.Command.Pinch).spread)
        val defaultedPinch = ControlProtocol.parseCommand(
            """{"t":"pinch","n":11,"x":0.5,"y":0.5,"s":1}"""
        ) as ControlProtocol.Command.Pinch
        assertEquals(ControlProtocol.DEFAULT_PINCH_MS, defaultedPinch.durationMs)
    }

    @Test
    fun rejectsMalformedAdvancedTouch() {
        // Out-of-range coordinates reject like every other kind.
        assertNull(ControlProtocol.parseCommand("""{"t":"long","n":1,"x":1.2,"y":0.5,"d":650}"""))
        assertNull(ControlProtocol.parseCommand("""{"t":"dtap","n":1,"x":-0.2,"y":0.5}"""))
        assertNull(ControlProtocol.parseCommand("""{"t":"pinch","n":1,"x":0.5,"y":9.0,"s":1}"""))
        // The pinch direction is exactly +1 / -1 — anything else is garbage.
        assertNull(ControlProtocol.parseCommand("""{"t":"pinch","n":1,"x":0.5,"y":0.5,"s":0}"""))
        assertNull(ControlProtocol.parseCommand("""{"t":"pinch","n":1,"x":0.5,"y":0.5,"s":2}"""))
    }

    @Test
    fun advancedTouchBuildersAndStepsRoundTrip() {
        val long = ControlProtocol.parseCommand(ControlProtocol.longJson(31, 0.3, 0.4, 700))
        assertEquals(700L, (long as ControlProtocol.Command.LongPress).durationMs)
        val dtap = ControlProtocol.parseCommand(ControlProtocol.dtapJson(32, 0.3, 0.4))
        assertTrue(dtap is ControlProtocol.Command.DTap)
        val pinchOut = ControlProtocol.parseCommand(
            ControlProtocol.pinchJson(33, 0.5, 0.5, spread = true)
        )
        assertTrue((pinchOut as ControlProtocol.Command.Pinch).spread)
        val pinchIn = ControlProtocol.parseCommand(
            ControlProtocol.pinchJson(34, 0.5, 0.5, spread = false)
        )
        assertFalse((pinchIn as ControlProtocol.Command.Pinch).spread)

        // The recorded-trail replay path: every new kind builds a command
        // the kid accepts, with the store's step fields intact.
        val rLong = com.signal.receiver.ui.control.RecordedStep(
            kind = "long", nx = 0.3, ny = 0.4, durMs = 800, dtMs = 300)
        assertEquals(800L, (ControlProtocol.parseCommand(
            ControlProtocol.commandForStep(41, rLong)
        ) as ControlProtocol.Command.LongPress).durationMs)
        val rDtap = com.signal.receiver.ui.control.RecordedStep(
            kind = "dtap", nx = 0.3, ny = 0.4, dtMs = 300)
        assertTrue(ControlProtocol.parseCommand(
            ControlProtocol.commandForStep(42, rDtap)
        ) is ControlProtocol.Command.DTap)
        val rPinchOut = com.signal.receiver.ui.control.RecordedStep(
            kind = "pinch", nx = 0.5, ny = 0.5, action = "out",
            durMs = 400, dtMs = 300)
        assertTrue((ControlProtocol.parseCommand(
            ControlProtocol.commandForStep(43, rPinchOut)
        ) as ControlProtocol.Command.Pinch).spread)
        val rPinchIn = com.signal.receiver.ui.control.RecordedStep(
            kind = "pinch", nx = 0.5, ny = 0.5, action = "in",
            durMs = 400, dtMs = 300)
        assertFalse((ControlProtocol.parseCommand(
            ControlProtocol.commandForStep(44, rPinchIn)
        ) as ControlProtocol.Command.Pinch).spread)
    }

    /**
     * The store's JSON round-trip for the new kinds — a recorded trail
     * must survive save + load + replay with its gesture parameters
     * (pinch direction included) intact.
     */
    @Test
    fun advancedTouchStepsSurviveStoreRoundTrip() {
        val store = com.signal.receiver.ui.control.UnlockGestureStore
        val steps = listOf(
            com.signal.receiver.ui.control.RecordedStep(
                kind = "long", nx = 0.31, ny = 0.52, durMs = 700, dtMs = 250),
            com.signal.receiver.ui.control.RecordedStep(
                kind = "dtap", nx = 0.62, ny = 0.48, dtMs = 250),
            com.signal.receiver.ui.control.RecordedStep(
                kind = "pinch", nx = 0.5, ny = 0.5, action = "out",
                durMs = 400, dtMs = 250),
            com.signal.receiver.ui.control.RecordedStep(
                kind = "pinch", nx = 0.5, ny = 0.5, action = "in",
                durMs = 250, dtMs = 250),
        )
        for (s in steps) {
            val clamped = store.clampStep(s)
            assertEquals(s.kind, clamped.kind)
            val back = store.stepFromJson(store.stepToJson(clamped))
            assertNotNull("step ${s.kind} must round-trip", back)
            back!!
            assertEquals(s.kind, back.kind)
            assertEquals(s.nx, back.nx, 1e-9)
            assertEquals(s.ny, back.ny, 1e-9)
            if (s.kind == "pinch") assertEquals(s.action, back.action)
            if (s.kind == "long") assertEquals(
                s.durMs.coerceIn(ControlProtocol.MIN_LONG_MS, ControlProtocol.MAX_LONG_MS),
                back.durMs,
            )
        }
        // clampStep keeps each kind inside its OWN duration band.
        assertEquals(
            ControlProtocol.MAX_LONG_MS,
            store.clampStep(
                com.signal.receiver.ui.control.RecordedStep(
                    kind = "long", nx = 0.1, ny = 0.1, durMs = 9_999, dtMs = 200)
            ).durMs,
        )
        assertEquals(
            ControlProtocol.MIN_PINCH_MS,
            store.clampStep(
                com.signal.receiver.ui.control.RecordedStep(
                    kind = "pinch", nx = 0.1, ny = 0.1, action = "out",
                    durMs = 0, dtMs = 200)
            ).durMs,
        )
        // A pinch without a direction never decodes.
        assertNull(
            store.stepFromJson(
                org.json.JSONObject("""{"t":"pinch","x":0.5,"y":0.5,"d":300,"dt":200}""")
            )
        )
    }

    // ------------------------------------------- v1.23.52 realtime audit adds

    /** UG-2: the pre-replay keyguard query parses + builds. */
    @Test
    fun lockQueryRoundTrip() {
        val cmd = ControlProtocol.parseCommand(ControlProtocol.lockqJson(21))
        assertTrue(cmd is ControlProtocol.Command.LockQuery)
        cmd as ControlProtocol.Command.LockQuery
        assertEquals(21L, cmd.seq)
        // It is NOT a gesture — never a Tap/Key, and a bad seq still rejects.
        assertNull(ControlProtocol.parseCommand("""{"t":"lockq","n":0}"""))
    }

    /** UG-6: the kid's pre-stream trail count line. */
    @Test
    fun ugTotalRoundTrip() {
        assertEquals(7, ControlProtocol.parseUgTotal(ControlProtocol.encodeUgTotal(7)))
        assertEquals(0, ControlProtocol.parseUgTotal(ControlProtocol.encodeUgTotal(0)))
        assertNull(ControlProtocol.parseUgTotal("ugtotal:"))
        assertNull(ControlProtocol.parseUgTotal("ugtotal:-1"))
        assertNull(ControlProtocol.parseUgTotal("ugtotal:1000"))
        assertNull(ControlProtocol.parseUgTotal("ugrec:{not a total}"))
        // Clamped, never throws.
        assertEquals(999, ControlProtocol.parseUgTotal(ControlProtocol.encodeUgTotal(99999)))
    }

    /**
     * UG-3: adaptive chunking. A trail of 64 FULL-PRECISION 64-point path
     * steps is ~40 KB per 16-step chunk at the old fixed size — every chunk
     * now comes in under the OLD owner's 12 KB parse cap (cross-version
     * safety), the whole trail reassembles bit-identical, and the chunk
     * count matches what the encoder claims.
     */
    @Test
    fun fatPathTrailChunksStayUnderTheOldOwnerCap() {
        val steps = (1..64).map { i ->
            com.signal.receiver.ui.control.RecordedStep(
                kind = "path",
                points = (0 until 64).map { p ->
                    String.format("%.17f", (p + i) / 128.0).toDouble() to
                        String.format("%.17f", (64 - p) / 128.0).toDouble()
                },
                durMs = 700, dtMs = 200)
        }
        val g = com.signal.receiver.ui.control.UnlockGesture(
            id = "fat1", name = "fat path trail", createdAtMs = 1L,
            targetDeviceId = "", steps = steps)
        val n = ControlProtocol.chunkCount(g)
        assertTrue("fat trail needs multiple chunks", n > 4)
        val asm = com.signal.receiver.ui.control.UnlockGestureStore.WireAssembler()
        var assembled: com.signal.receiver.ui.control.UnlockGesture? = null
        for (idx in 0 until n) {
            val line = ControlProtocol.encodeUgrec(g, idx)
            assertTrue(
                "chunk $idx must fit the OLD owner's 12 KB parse cap (${line.length})",
                line.length <= 12_000)
            val out = asm.feed(line)
            if (out != null) assembled = out
        }
        assertNotNull(assembled)
        assembled!!
        assertEquals(64, assembled.steps.size)
        assertEquals(steps, assembled.steps)
    }

    /** UG-3 companion: a NORMAL tap trail still chunks at the fixed 16. */
    @Test
    fun normalTrailKeepsTheStandardChunkCadence() {
        val steps = (1..32).map {
            com.signal.receiver.ui.control.RecordedStep(
                kind = "tap", nx = 0.2, ny = 0.8, dtMs = 200, digit = "4")
        }
        val g = com.signal.receiver.ui.control.UnlockGesture(
            id = "norm1", name = "normal", createdAtMs = 1L,
            targetDeviceId = "", steps = steps)
        assertEquals(2, ControlProtocol.chunkCount(g))
        val c0 = ControlProtocol.parseUgrec(ControlProtocol.encodeUgrec(g, 0))!!
        assertEquals(0, c0.idx)
        assertEquals(2, c0.total)
        assertEquals(16, c0.steps.size)
        // UG-12: the structured proven flag rides every chunk.
        assertFalse(c0.proven)
        val gp = g.copy(provenUnlocked = true)
        val c0p = ControlProtocol.parseUgrec(ControlProtocol.encodeUgrec(gp, 0))!!
        assertTrue(c0p.proven)
    }

    /**
     * v1.23.77 (deep-audit B-3): PER-CHUNK adaptive sizing. The old
     * encoder sized the WHOLE trail from a trial of chunk 0 alone — a
     * trail that OPENS with small tap steps (chunk 0 fits at the full 16)
     * but LATER carries 64-point path strokes chunked everything at 16,
     * and the fat later chunks came out ~3x over UGREC_WIRE_TARGET (old
     * owners silently drop them at their 12 KB parse cap). Every chunk
     * must now fit the target on its own, whatever mix of step sizes
     * precedes it, and the varying per-chunk sizes must still reassemble
     * through the receiver's (gid, idx) slot logic.
     */
    @Test
    fun mixedTrailSizesEveryChunkIndependently() {
        val taps = (1..16).map {
            com.signal.receiver.ui.control.RecordedStep(
                kind = "tap", nx = 0.3, ny = 0.7, dtMs = 200, digit = "4")
        }
        val fatPaths = (1..16).map { i ->
            com.signal.receiver.ui.control.RecordedStep(
                kind = "path",
                points = (0 until 64).map { p ->
                    String.format("%.17f", (p + i) / 128.0).toDouble() to
                        String.format("%.17f", (64 - p) / 128.0).toDouble()
                },
                durMs = 700, dtMs = 200)
        }
        val g = com.signal.receiver.ui.control.UnlockGesture(
            id = "mix1", name = "mixed trail", createdAtMs = 1L,
            targetDeviceId = "", steps = taps + fatPaths)
        val n = ControlProtocol.chunkCount(g)
        // 16 taps (one small chunk) + 16 fat paths (several shrunken ones).
        assertTrue("mixed trail needs several chunks", n > 1)
        val asm = com.signal.receiver.ui.control.UnlockGestureStore.WireAssembler()
        var assembled: com.signal.receiver.ui.control.UnlockGesture? = null
        for (idx in 0 until n) {
            val line = ControlProtocol.encodeUgrec(g, idx)
            assertTrue(
                "chunk $idx must fit the wire target (${line.length})",
                line.length <= ControlProtocol.UGREC_WIRE_TARGET)
            val chunk = ControlProtocol.parseUgrec(line)!!
            assertEquals("chunk $idx carries the plan's total", n, chunk.total)
            assertEquals(idx, chunk.idx)
            val out = asm.feed(line)
            if (out != null) assembled = out
        }
        assertNotNull("all chunks land -> gesture assembles", assembled)
        assertEquals(g.steps, assembled!!.steps)
    }

    /**
     * v1.23.77 (deep-audit B-4): a missing "d" on swipe/path is MALFORMED
     * — it used to be silently coerced to the 40 ms floor (a stroke the
     * sender never specified replayed as a near-instant flick). No test
     * pinned the old coercion, and every sender this app ever shipped
     * writes "d" unconditionally (swipeJson / pathJson / stepToJson), so
     * the reject is safe: parseCommand returns null and the kid acks the
     * same bad_message every other malformed shape gets.
     */
    @Test
    fun rejectsSwipeAndPathWithoutDuration() {
        assertNull(
            ControlProtocol.parseCommand(
                """{"t":"swipe","n":2,"x1":0.1,"y1":0.9,"x2":0.9,"y2":0.1}"""
            )
        )
        assertNull(
            ControlProtocol.parseCommand(
                """{"t":"path","n":3,"p":[[0.28,0.82],[0.5,0.86],[0.72,0.82]]}"""
            )
        )
        // A present-but-zero "d" is just as missing.
        assertNull(
            ControlProtocol.parseCommand(
                """{"t":"swipe","n":2,"x1":0.1,"y1":0.9,"x2":0.9,"y2":0.1,"d":0}"""
            )
        )
        // A present, positive "d" still parses — and still clamps.
        val ok = ControlProtocol.parseCommand(
            """{"t":"swipe","n":2,"x1":0.1,"y1":0.9,"x2":0.9,"y2":0.1,"d":5}"""
        )
        assertTrue(ok is ControlProtocol.Command.Swipe)
        assertEquals(ControlProtocol.MIN_DURATION_MS, (ok as ControlProtocol.Command.Swipe).durationMs)
    }
}
