package com.signal.receiver.ui.control

import com.signal.receiver.realtime.ControlProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    // -------------------------------- v1.25.01 position-inferred annotation

    /**
     * The correct-PIN round: a label-less positioned tap (a ROM a11y
     * quirk that cost the owner real digits — "4 steps · digits 1-9-5"
     * for a 1953 PIN) is annotated from the keypad geometry this phone's
     * own trails already learned.
     */
    @Test
    fun annotateDigitsFillsLabellessTapsFromLearnedGeometry() {
        // The kid phone's learned keypad: 1 at (0.11,0.71), 9 at (0.78,0.52)...
        val learned = mapOf(
            "1" to (0.11 to 0.71), "2" to (0.50 to 0.71), "3" to (0.89 to 0.71),
            "9" to (0.78 to 0.52),
        )
        val steps = listOf(
            tapStep("1", 0.11, 0.71),
            tapStep("9", 0.78, 0.52),
            tapStep("", 0.11, 0.71),  // the '1' press, label lost
            tapStep("", 0.50, 0.71),  // the '2' press, label lost
        )
        val out = UnlockGestureStore.annotateDigits(steps, learned)
        assertEquals("1", out[0].digit)
        assertEquals("9", out[1].digit)
        assertEquals("inferred from position", "1", out[2].digit)
        assertEquals("inferred from position", "2", out[3].digit)
        // Positions (what the replay actually sends) are untouched.
        assertEquals(steps[2].nx, out[2].nx, 1e-12)
        assertEquals(steps[3].ny, out[3].ny, 1e-12)
    }

    @Test
    fun annotateDigitsNeverGuesses() {
        // Four learned digits (the map-size floor), two of them so close
        // that a tap between them is ambiguous.
        val learned = mapOf(
            "1" to (0.30 to 0.60), "2" to (0.34 to 0.60),
            "9" to (0.78 to 0.52), "5" to (0.50 to 0.30),
        )
        // A tap equidistant between "1" and "2" stays label-less.
        val between = listOf(tapStep("", 0.32, 0.60))
        assertTrue("ambiguous position must stay blank",
            UnlockGestureStore.annotateDigits(between, learned)[0].digit.isEmpty())
        // A tap far from every learned digit stays label-less.
        val far = listOf(tapStep("", 0.05, 0.05))
        assertTrue("no learned digit nearby must stay blank",
            UnlockGestureStore.annotateDigits(far, learned)[0].digit.isEmpty())
        // A map with fewer than 4 learned digits is not trusted at all.
        val tinyMap = mapOf("1" to (0.11 to 0.71))
        val lone = listOf(tapStep("", 0.11, 0.71))
        assertTrue("tiny map must not annotate",
            UnlockGestureStore.annotateDigits(lone, tinyMap)[0].digit.isEmpty())
        // Non-tap steps and already-labeled steps pass through untouched.
        val mixed = listOf(
            tapStep("7", 0.11, 0.71),
            RecordedStep(kind = "key", action = "home", dtMs = 200),
        )
        assertEquals(mixed, UnlockGestureStore.annotateDigits(mixed, learned))
    }

    // ---------------------------------------------- v1.23.28 best-trail pick

    @Test
    fun bestUnlockTrailPrefersNewestUnlocked() {
        // v1.25.01: every candidate now carries a full 4-tap PIN shape —
        // the replayShaped gate (below) drops anything shorter.
        val wrong = gesture(
            id = "w", name = "21:14 1111 wrong", atMs = 3_000L,
            steps = (1..4).map { tapStep("1") },
        )
        val older = gesture(
            id = "o", name = "20:00 4279 unlocked", atMs = 2_000L,
            steps = listOf(tapStep("4"), tapStep("2"), tapStep("7"), tapStep("9")),
        )
        val newer = gesture(
            id = "n", name = "21:02 9999 unlocked", atMs = 4_000L,
            steps = (1..4).map { tapStep("9") },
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
            steps = listOf(tapStep("1"), tapStep("2"), tapStep("3"), tapStep("4")),
        )
        val best = UnlockGestureStore.bestUnlockTrail(listOf(pattern, digit))!!
        assertEquals("p", best.id)
    }

    @Test
    fun bestUnlockTrailFallsBackToAnyDigitTrail() {
        // No "unlocked" name anywhere — newest digit trail wins over the
        // older unnamed one, and over a newer but digit-less trail.
        val unnamed = gesture(id = "u", name = "21:00 55", atMs = 2_000L,
            steps = listOf(tapStep("5"), tapStep("5"), tapStep("5"), tapStep("5")))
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
        val b = gesture(id = "b", atMs = 9_000L, steps = (1..4).map { tapStep("") })
        assertEquals("b", UnlockGestureStore.bestUnlockTrail(listOf(a, b))!!.id)
        assertNull(UnlockGestureStore.bestUnlockTrail(emptyList()))
    }

    /**
     * v1.25.01 (the correct-PIN round): the replayShaped gate — a trail
     * with fewer than 4 positioned taps (or a <4-point pattern) can never
     * type an unlock, no matter what its name or proven flag claims. A
     * pre-v1.25.01 kid promoted one-digit fingerprint-era fragments to
     * "proven"; AUTO-UNLOCK must refuse them, not type them.
     */
    @Test
    fun bestUnlockTrailRefusesDegenerateFragments() {
        val oneDigit = gesture(
            id = "frag", name = "09:11 5 unlocked", atMs = 9_000L,
            steps = listOf(tapStep("5")),
        ).copy(provenUnlocked = true)
        val threeTaps = gesture(
            id = "half", name = "17:28 195 unlocked", atMs = 8_000L,
            steps = listOf(tapStep("1"), tapStep("9"), tapStep("5")),
        ).copy(provenUnlocked = true)
        val shortPattern = gesture(
            id = "sp", name = "07:00 pattern 1-2 unlocked", atMs = 7_000L,
            steps = listOf(RecordedStep(kind = "path",
                points = listOf(0.2 to 0.2, 0.8 to 0.8), durMs = 500, dtMs = 200)),
        ).copy(provenUnlocked = true)
        assertNull("a 1-digit fragment is never a PIN",
            UnlockGestureStore.bestUnlockTrail(listOf(oneDigit)))
        assertNull("3 positioned taps cannot type a PIN",
            UnlockGestureStore.bestUnlockTrail(listOf(threeTaps)))
        assertNull("a 2-dot path cannot be a pattern",
            UnlockGestureStore.bestUnlockTrail(listOf(shortPattern)))
        assertNull("all-degenerate stores yield no pick at all",
            UnlockGestureStore.bestUnlockTrail(listOf(oneDigit, threeTaps, shortPattern)))
        // ...but the SAME store with one honest 4-tap trail picks it.
        val honest = gesture(
            id = "ok", name = "22:28 1975 unlocked", atMs = 6_000L,
            steps = listOf(tapStep("1"), tapStep("9"), tapStep("7"), tapStep("5")),
        ).copy(provenUnlocked = true)
        assertEquals("ok", UnlockGestureStore.bestUnlockTrail(
            listOf(oneDigit, threeTaps, shortPattern, honest))!!.id)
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

    // ------------------------------------------- v1.23.52 realtime audit adds

    /**
     * UG-4: `total` bounds CHUNKS (<= 64), not steps — a hostile peer can
     * legally send 64 chunks x 16 steps = 1024 steps. The assembled TOTAL
     * step count is capped to the store's own MAX_STEPS; overrun drops the
     * whole gesture.
     */
    @Test
    fun assemblerDropsATotalStepOverrun() {
        // 4 chunks x 16 steps = 64 steps == MAX_STEPS -> the boundary passes.
        val asm = UnlockGestureStore.WireAssembler()
        var boundary: UnlockGesture? = null
        for (idx in 0 until 4) {
            val out = asm.feed(chunkLine("ovf1", idx, 4, steps = 16))
            if (out != null) boundary = out
        }
        assertNotNull("exactly MAX_STEPS steps must assemble", boundary)
        assertEquals(64, boundary!!.steps.size)

        // 5 x 16 = 80 steps > MAX_STEPS -> dropped whole.
        val asm2 = UnlockGestureStore.WireAssembler()
        var delivered: UnlockGesture? = null
        for (idx in 0 until 5) {
            val out = asm2.feed(chunkLine("ovf2", idx, 5, steps = 16))
            if (out != null) delivered = out
        }
        assertNull("an 80-step assembly must be dropped whole", delivered)
    }

    /** UG-13: the FIRST landed chunk's name/atMs own the gesture; a
     *  mismatching later chunk drops the part (M-25 semantics extended). */
    @Test
    fun assemblerFirstChunkWinsProvenanceAndMismatchDrops() {
        val asm = UnlockGestureStore.WireAssembler()
        // Chunk 1 lands FIRST (out of order) — its name/atMs own the gid.
        assertNull(asm.feed(chunkLine("mm1", 1, 2, steps = 2, name = "first", atMs = 111)))
        // Chunk 0 disagrees on name -> the part is dropped, never completes.
        assertNull(asm.feed(chunkLine("mm1", 0, 2, steps = 2, name = "OTHER", atMs = 111)))
        // Even the completing duplicate cannot resurrect it.
        assertNull(asm.feed(chunkLine("mm1", 1, 2, steps = 2, name = "first", atMs = 111)))

        // Same shape, atMs disagreement, chunks in order.
        val asm2 = UnlockGestureStore.WireAssembler()
        assertNull(asm2.feed(chunkLine("mm2", 0, 2, steps = 2, name = "n", atMs = 5)))
        assertNull(asm2.feed(chunkLine("mm2", 1, 2, steps = 2, name = "n", atMs = 6)))
        assertNull("atMs mismatch must drop the part", asm2.feed(chunkLine("mm2", 0, 2, steps = 2, name = "n", atMs = 5)))

        // The happy path: consistent chunks complete with the first's provenance.
        val asm3 = UnlockGestureStore.WireAssembler()
        assertNull(asm3.feed(chunkLine("mm3", 0, 2, steps = 2, name = "ok", atMs = 7)))
        val g = asm3.feed(chunkLine("mm3", 1, 2, steps = 2, name = "ok", atMs = 7))!!
        assertEquals("ok", g.name)
        assertEquals(7L, g.createdAtMs)
    }

    /** UG-12: the structured proven flag rides the wire and lands on the
     *  assembled gesture; bestUnlockTrail promotes it over the name. */
    @Test
    fun provenFlagRidesTheWireAndOutranksTheNameHeuristic() {
        val g = gesture(id = "prov1", name = "12:00 4279", steps = (1..3).map { tapStep("4") })
        val lines = UnlockGestureStore.wireChunks(g.copy(provenUnlocked = true))
        val asm = UnlockGestureStore.WireAssembler()
        var assembled: UnlockGesture? = null
        for (l in lines) {
            val out = asm.feed(l)
            if (out != null) assembled = out
        }
        assertNotNull(assembled)
        assertTrue(assembled!!.provenUnlocked)

        // A name-matched trail (no flag) loses to a flag-proven one even when
        // NEWER — the wire name is kid-controlled text, the flag is not.
        val nameOnlyNew = gesture(id = "n1", name = "23:00 9999 unlocked", atMs = 2_000L)
        val flagProvenOld = gesture(id = "p1", name = "10:00 1111", atMs = 1_000L)
            .copy(provenUnlocked = true)
        val best = UnlockGestureStore.bestUnlockTrail(listOf(nameOnlyNew, flagProvenOld))!!
        assertEquals("p1", best.id)

        // Old-kid compatibility: with NO flag anywhere, the name heuristic
        // still applies (a pre-v1.23.52 pull must not regress).
        val bestLegacy = UnlockGestureStore.bestUnlockTrail(listOf(nameOnlyNew))!!
        assertEquals("n1", bestLegacy.id)
    }

    /** Builds one synthetic ugrec wire line for the assembler tests. */
    private fun chunkLine(
        gid: String,
        idx: Int,
        total: Int,
        steps: Int,
        name: String = "synthetic",
        atMs: Long = 1_700_000_000_000L,
    ): String {
        val arr = org.json.JSONArray()
        repeat(steps) { i ->
            arr.put(UnlockGestureStore.stepToJson(tapStep(((i % 10)).toString(), nx = (idx + i) / 64.0)))
        }
        return ControlProtocol.REC_PREFIX + org.json.JSONObject()
            .put("g", gid)
            .put("i", idx)
            .put("n", total)
            .put("name", name)
            .put("at", atMs)
            .put("steps", arr)
            .toString()
    }
}
