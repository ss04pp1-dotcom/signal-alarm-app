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
        // The honest second chunk still completes the gesture.
        val done = asm.feed(lines[1])
        assertEquals(g.steps, done!!.steps)
    }
}
