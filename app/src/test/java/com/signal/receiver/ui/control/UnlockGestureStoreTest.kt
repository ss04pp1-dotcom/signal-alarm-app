package com.signal.receiver.ui.control

import com.signal.receiver.realtime.ControlProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.27 UNLOCK GESTURE STORE — the digit annotation round-trip, the
 * display hint, and the ugrec WIRE ASSEMBLER that rebuilds complete trails
 * from chunks that may arrive out of order, interleaved, duplicated or
 * never at all. Pure JVM — only the store's pure functions are exercised
 * (the file-backed list/save paths stay on the device).
 */
class UnlockGestureStoreTest {

    private fun tapStep(digit: String, nx: Double = 0.2, ny: Double = 0.8, dt: Long = 200): RecordedStep =
        RecordedStep(kind = "tap", nx = nx, ny = ny, dtMs = dt, digit = digit)

    private fun gesture(
        id: String = "g1",
        steps: List<RecordedStep> = (1..4).map { tapStep(((it % 10)).toString()) },
        name: String = "Test trail",
        atMs: Long = 1_700_000_000_000L,
    ) = UnlockGesture(id = id, name = name, createdAtMs = atMs, targetDeviceId = "kid-1", steps = steps)

    // ------------------------------------------------------ digit on the wire

    @Test
    fun stepJsonCarriesSingleDigitAnnotation() {
        val o = UnlockGestureStore.stepToJson(tapStep("7"))
        assertEquals("7", o.optString("dg"))
        val back = UnlockGestureStore.stepFromJson(o)!!
        assertEquals("7", back.digit)
        assertEquals(0.2, back.nx, 1e-9)
        assertEquals(200L, back.dtMs)
    }

    @Test
    fun digitAnnotationAbsentStaysEmpty() {
        val o = UnlockGestureStore.stepToJson(tapStep(""))
        assertTrue(!o.has("dg"))
        val back = UnlockGestureStore.stepFromJson(o)!!
        assertEquals("", back.digit)
    }

    @Test
    fun multiCharOrNonDigitAnnotationsAreDropped() {
        // A hostile / corrupt file must not smuggle arbitrary text in.
        for (bad in listOf("42", "7x", "", "abc", "৫")) {
            val o = UnlockGestureStore.stepToJson(tapStep(""))
                .put("dg", bad)
            val back = UnlockGestureStore.stepFromJson(o)!!
            assertEquals("dg=[$bad]", "", back.digit)
        }
    }

    @Test
    fun nonTapStepsSurviveTheRoundTripToo() {
        val swipe = RecordedStep("swipe", nx = 0.1, ny = 0.9, nx2 = 0.9, ny2 = 0.1, durMs = 300, dtMs = 250)
        val key = RecordedStep("key", action = "home", dtMs = 300)
        val backS = UnlockGestureStore.stepFromJson(UnlockGestureStore.stepToJson(swipe))!!
        val backK = UnlockGestureStore.stepFromJson(UnlockGestureStore.stepToJson(key))!!
        assertEquals(swipe, backS)
        assertEquals(key, backK)
    }

    // ------------------------------------------------------------- digitsHint

    @Test
    fun digitsHintJoinsAnnotatedDigits() {
        val steps = listOf(tapStep("4"), tapStep("2"), tapStep("7"), tapStep("9"))
        assertEquals("4·2·7·9", UnlockGestureStore.digitsHint(steps))
    }

    @Test
    fun digitsHintEmptyWithoutAnnotations() {
        val steps = listOf(tapStep(""), tapStep(""))
        assertEquals("", UnlockGestureStore.digitsHint(steps))
        assertEquals("", UnlockGestureStore.digitsHint(emptyList()))
    }

    @Test
    fun digitsHintIsLengthCapped() {
        val steps = (1..30).map { tapStep(((it % 10)).toString()) }
        assertTrue(UnlockGestureStore.digitsHint(steps).length <= 48)
    }

    // ---------------------------------------------------------- clamp + name

    @Test
    fun clampStepEnforcesBounds() {
        val wild = RecordedStep(
            "tap", nx = 0.5, ny = 0.5, dtMs = 5L,
            points = (1..80).map { 0.1 to 0.2 },
            durMs = 99_000L,
        )
        val c = UnlockGestureStore.clampStep(wild)
        assertEquals(UnlockGestureStore.MIN_DT_MS, c.dtMs)
        assertEquals(ControlProtocol.MAX_DURATION_MS, c.durMs)
        assertEquals(UnlockGestureStore.MAX_POINTS_PER_STEP, c.points.size)
    }

    @Test
    fun cleanNameTrimsCapsAndDefaults() {
        assertEquals("My unlock", UnlockGestureStore.cleanName("  My unlock  "))
        assertEquals(
            "Unlock",
            UnlockGestureStore.cleanName("   "),
        )
        assertTrue(UnlockGestureStore.cleanName("x".repeat(100)).length == UnlockGestureStore.MAX_NAME_LEN)
    }

    // ----------------------------------------------------------- wire chunks

    @Test
    fun wireChunksSplitByProtocolChunkSize() {
        val g = gesture(steps = (1..40).map { tapStep("1") })
        val lines = UnlockGestureStore.wireChunks(g)
        assertEquals(3, ControlProtocol.chunkCount(g))
        assertEquals(3, lines.size)
        lines.forEach { assertTrue(it.startsWith(ControlProtocol.REC_PREFIX)) }
    }

    @Test
    fun wireChunksOfEmptyGestureIsNothing() {
        assertTrue(UnlockGestureStore.wireChunks(gesture(steps = emptyList())).isEmpty())
    }

    // --------------------------------------------------------- the assembler

    @Test
    fun assemblerFiresExactlyOnceWhenAllChunksLand() {
        val g = gesture(id = "abc", steps = (1..40).map { tapStep((it % 10).toString()) })
        val lines = UnlockGestureStore.wireChunks(g)
        val asm = UnlockGestureStore.WireAssembler()
        assertNull(asm.feed(lines[0]))
        assertNull(asm.feed(lines[1]))
        val done = asm.feed(lines[2])
        assertEquals(g.steps, done!!.steps)
        assertEquals("abc", done.id)
        assertEquals("Test trail", done.name)
        // Re-feeding every chunk again must NEVER fire a second time.
        lines.forEach { assertNull(asm.feed(it)) }
    }

    @Test
    fun assemblerAcceptsOutOfOrderChunks() {
        val g = gesture(id = "ooo", steps = (1..20).map { tapStep("2") }) // 2 chunks
        val lines = UnlockGestureStore.wireChunks(g)
        val asm = UnlockGestureStore.WireAssembler()
        assertNull(asm.feed(lines[1]))
        val done = asm.feed(lines[0]) // the LAST-landed chunk completes it
        assertEquals(g.steps, done!!.steps)
    }

    @Test
    fun assemblerTracksInterleavedGesturesIndependently() {
        val g1 = gesture(id = "one", steps = (1..20).map { tapStep("1") }) // 2 chunks
        val g2 = gesture(id = "two", steps = (1..35).map { tapStep("2") }) // 3 chunks
        val l1 = UnlockGestureStore.wireChunks(g1)
        val l2 = UnlockGestureStore.wireChunks(g2)
        val asm = UnlockGestureStore.WireAssembler()
        assertNull(asm.feed(l2[0]))
        assertNull(asm.feed(l1[0]))
        assertNull(asm.feed(l2[1]))
        val got1 = asm.feed(l1[1])!!
        assertEquals("one", got1.id)
        assertEquals(g1.steps, got1.steps)
        val got2 = asm.feed(l2[2])!!
        assertEquals("two", got2.id)
        assertEquals(g2.steps, got2.steps)
    }

    @Test
    fun duplicateChunkSlotsAreAbsorbed() {
        val g = gesture(id = "dup", steps = (1..20).map { tapStep("3") })
        val lines = UnlockGestureStore.wireChunks(g)
        val asm = UnlockGestureStore.WireAssembler()
        assertNull(asm.feed(lines[0]))
        assertNull(asm.feed(lines[0])) // duplicate slot — ignored
        val done = asm.feed(lines[1])
        assertEquals(g.steps, done!!.steps)
    }

    @Test
    fun partialGesturesNeverFire() {
        val g = gesture(id = "part", steps = (1..40).map { tapStep("4") }) // 3 chunks
        val lines = UnlockGestureStore.wireChunks(g)
        val asm = UnlockGestureStore.WireAssembler()
        assertNull(asm.feed(lines[0]))
        assertNull(asm.feed(lines[1]))
        // The last chunk never arrived — nothing fires, nothing crashes.
        assertNull(asm.feed("ugrec:garbage"))
        assertNull(asm.feed("unrelated text"))
        assertNull(asm.feed(""))
    }

    @Test
    fun totalMismatchForSameGidIsRejected() {
        val g = gesture(id = "mm", steps = (1..20).map { tapStep("5") }) // total 2
        val lines = UnlockGestureStore.wireChunks(g)
        val asm = UnlockGestureStore.WireAssembler()
        assertNull(asm.feed(lines[0]))
        // Hand-craft a SAME-gid chunk claiming a different total.
        val hostile = JSONObject(lines[1].removePrefix(ControlProtocol.REC_PREFIX))
            .put("n", 3)
            .put("i", 2)
        assertNull(asm.feed(ControlProtocol.REC_PREFIX + hostile.toString()))
        // v1.23.33 (audit M-25): the mismatch DROPS the held part — the
        // honest second chunk alone can no longer complete the gesture
        // (its chunk-0 sibling was freed together with the poisoned part),
        // so a hostile total can never leave a gid half-stuck forever...
        assertNull(asm.feed(lines[1]))
        // ...but an honest FULL re-send completes it: chunk 0 re-fills the
        // fresh part that now holds chunk 1.
        val done = asm.feed(lines[0])
        assertEquals(g.steps, done!!.steps)
    }

    // ---------------------------------------------- v1.23.28 real-position guide

    @Test
    fun digitPositionsNewestTrailOwnsItsDigits() {
        val old = gesture(
            id = "old", atMs = 1_000L,
            steps = listOf(tapStep("1", 0.10, 0.50), tapStep("2", 0.20, 0.60)),
        )
        val new = gesture(
            id = "new", atMs = 2_000L,
            steps = listOf(tapStep("1", 0.31, 0.52), tapStep("9", 0.69, 0.76)),
        )
        val map = UnlockGestureStore.digitPositions(listOf(old, new))
        // "1" appears in both — the NEWER trail wins.
        assertEquals(0.31 to 0.52, map["1"])
        // "2" only exists in the older trail — it fills the gap.
        assertEquals(0.20 to 0.60, map["2"])
        // "9" only exists in the newer trail.
        assertEquals(0.69 to 0.76, map["9"])
    }

    @Test
    fun digitPositionsIgnoresNonTapNonDigitAndOutOfRange() {
        val swipe = RecordedStep(kind = "swipe", nx = 0.1, ny = 0.1, nx2 = 0.2, ny2 = 0.2,
            durMs = 300, dtMs = 200, digit = "7")
        val path = RecordedStep(kind = "path", points = listOf(0.1 to 0.1, 0.2 to 0.2),
            durMs = 300, dtMs = 200)
        val noPos = tapStep("3").copy(nx = -1.0, ny = 0.5)
        val key = RecordedStep(kind = "key", action = "home", dtMs = 200)
        val g = gesture(id = "mixed", steps = listOf(swipe, path, noPos, key))
        val map = UnlockGestureStore.digitPositions(listOf(g))
        assertTrue("nothing usable must be learned", map.isEmpty())
    }

    @Test
    fun digitPositionsEmptyIsSafe() {
        assertTrue(UnlockGestureStore.digitPositions(emptyList()).isEmpty())
    }

    // ---------------------------------------------- v1.23.28 best-trail pick

    @Test
    fun bestUnlockTrailPrefersNewestUnlocked() {
        val wrong = gesture(
            id = "w", name = "21:14 1111 wrong", atMs = 3_000L,
            steps = listOf(tapStep("1"), tapStep("1")),
        )
        val older = gesture(
            id = "o", name = "20:00 4279 unlocked", atMs = 2_000L,
            steps = listOf(tapStep("4"), tapStep("2")),
        )
        val newer = gesture(
            id = "n", name = "21:02 9999 unlocked", atMs = 4_000L,
            steps = listOf(tapStep("9"), tapStep("9")),
        )
        val best = UnlockGestureStore.bestUnlockTrail(listOf(wrong, older, newer))!!
        assertEquals("n", best.id)
    }

    @Test
    fun bestUnlockTrailPromotesProvenPatternOverNewerDigitTrail() {
        // v1.23.29: a kid-recorded pattern that UNLOCKED must outrank a
        // plain (unproven) digit trail even when the digit trail is
        // newer — a wrong-PIN try must never beat a proven pattern.
        val pattern = gesture(
            id = "p", name = "14:32 pattern 1-5-8-2 unlocked", atMs = 1_000L,
            steps = listOf(
                RecordedStep(kind = "path",
                    points = listOf(0.3 to 0.4, 0.5 to 0.55, 0.7 to 0.7, 0.5 to 0.4),
                    durMs = 900, dtMs = 300),
            ),
        )
        val digit = gesture(
            id = "d", name = "15:00 1234", atMs = 9_000L,
            steps = listOf(tapStep("1"), tapStep("2")),
        )
        val best = UnlockGestureStore.bestUnlockTrail(listOf(pattern, digit))!!
        assertEquals("p", best.id)
    }

    @Test
    fun bestUnlockTrailFallsBackToAnyDigitTrail() {
        // No "unlocked" name anywhere — newest digit trail wins over the
        // older unnamed one, and over a newer but digit-less trail.
        val unnamed = gesture(id = "u", name = "21:00 55", atMs = 2_000L,
            steps = listOf(tapStep("5")))
        val pattern = gesture(
            id = "p", name = "kid pattern", atMs = 5_000L,
            steps = listOf(RecordedStep(kind = "path", points = listOf(0.1 to 0.1, 0.9 to 0.9),
                durMs = 700, dtMs = 200)),
        )
        val best = UnlockGestureStore.bestUnlockTrail(listOf(unnamed, pattern))!!
        assertEquals("u", best.id)
    }

    @Test
    fun bestUnlockTrailFallsBackToNewestOverall() {
        // Only owner-recorded (digit-less) trails — newest one is the pick.
        val a = gesture(id = "a", atMs = 1_000L, steps = listOf(
            RecordedStep(kind = "key", action = "home", dtMs = 200)))
        val b = gesture(id = "b", atMs = 9_000L, steps = listOf(
            RecordedStep(kind = "tap", nx = 0.5, ny = 0.5, dtMs = 200)))
        assertEquals("b", UnlockGestureStore.bestUnlockTrail(listOf(a, b))!!.id)
        assertNull(UnlockGestureStore.bestUnlockTrail(emptyList()))
    }

    // ------------------------------------------------------------------
    // v1.23.33 (audit L-35): the REPLAY ENGINE wire test. Both replay
    // paths (the owner's UnlockReplayViewModel and the in-session pull
    // replay) funnel every recorded step through the ONE shared builder
    // ControlProtocol.commandForStep — a drift there breaks replay with no
    // test failing. Every step kind must build a command that parses back
    // to the equivalent live command with the caller's seq intact.
    // ------------------------------------------------------------------

    @Test
    fun `commandForStep replays a recorded TAP as a live tap with the seq`() {
        val json = ControlProtocol.commandForStep(77, RecordedStep(kind = "tap", nx = 0.3, ny = 0.7, dtMs = 120))
        val cmd = ControlProtocol.parseCommand(json)
        assertTrue(cmd is ControlProtocol.Command.Tap)
        cmd as ControlProtocol.Command.Tap
        assertEquals(77L, cmd.seq)
        assertEquals(0.3, cmd.nx, 1e-9)
        assertEquals(0.7, cmd.ny, 1e-9)
    }

    @Test
    fun `commandForStep replays a recorded SWIPE with its duration`() {
        val json = ControlProtocol.commandForStep(
            78,
            RecordedStep(kind = "swipe", nx = 0.1, ny = 0.2, nx2 = 0.8, ny2 = 0.9, durMs = 250),
        )
        val cmd = ControlProtocol.parseCommand(json)
        assertTrue(cmd is ControlProtocol.Command.Swipe)
        cmd as ControlProtocol.Command.Swipe
        assertEquals(78L, cmd.seq)
        assertEquals(250L, cmd.durationMs)
        assertEquals(0.8, cmd.nx2, 1e-9)
        assertEquals(0.9, cmd.ny2, 1e-9)
    }

    @Test
    fun `commandForStep replays a recorded PATH with its points`() {
        val pts = listOf(0.2 to 0.8, 0.5 to 0.85, 0.8 to 0.8)
        val json = ControlProtocol.commandForStep(
            79,
            RecordedStep(kind = "path", points = pts, durMs = 600),
        )
        val cmd = ControlProtocol.parseCommand(json)
        assertTrue(cmd is ControlProtocol.Command.Path)
        cmd as ControlProtocol.Command.Path
        assertEquals(79L, cmd.seq)
        assertEquals(600L, cmd.durationMs)
        assertEquals(3, cmd.points.size)
        assertEquals(0.5, cmd.points[1].nx, 1e-9)
    }

    @Test
    fun `commandForStep maps an unknown kind to a KEY command (never a crash)`() {
        // RecordedStep's contract mirrors ControlProtocol's shapes; if a
        // future kind lands without a builder branch, the shared choke
        // point degrades to a key press — pinned so the choice is visible.
        val json = ControlProtocol.commandForStep(80, RecordedStep(kind = "future", action = "back", dtMs = 50))
        val cmd = ControlProtocol.parseCommand(json)
        assertTrue(cmd is ControlProtocol.Command.Key)
        cmd as ControlProtocol.Command.Key
        assertEquals(80L, cmd.seq)
        assertEquals("back", cmd.action)
    }
}
