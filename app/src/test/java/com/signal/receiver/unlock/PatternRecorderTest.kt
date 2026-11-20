package com.signal.receiver.unlock

import com.signal.receiver.ui.control.UnlockGestureStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * v1.23.29 KID-SIDE PATTERN RECORDER — the AOSP LockPatternView leaks a
 * draw through its ExploreByTouchHelper surface (used dots lose
 * ACTION_CLICK, one TYPE_WINDOW_CONTENT_CHANGED per add, real hit-rect
 * bounds per virtual child). These tests pin every honesty rule of the
 * snapshot-diff state machine and the replay geometry it produces —
 * especially the ORDER guarantee (never save a sequence whose order we
 * could not see) and the DETOUR (never replay a straight line through a
 * dot the finger curved around — that would type a different pattern and
 * burn a failed attempt on the kid's phone).
 */
class PatternRecorderTest {

    @After
    fun resetGlobalFlag() {
        UnlockRecorder.controlSessionActive = false
    }

    // A standard 3x3 pad fixture: rows top->bottom, cols left->right,
    // dot n at row (n-1)/3, col (n-1)%3. Numbers are AOSP virtual ids.
    private val padX = doubleArrayOf(0.30, 0.50, 0.70)
    private val padY = doubleArrayOf(0.40, 0.55, 0.70)

    private fun center(n: Int): Pair<Double, Double> =
        padX[(n - 1) % 3] to padY[(n - 1) / 3]

    private fun cellSize(): Double = padX[1] - padX[0]

    /** A full 9-dot snapshot; [used] dots carry no click action. */
    private fun snap(used: Set<Int>): List<PatternRecorder.RawDot> =
        (1..9).map { n ->
            PatternRecorder.RawDot(
                text = "Cell $n added to pattern",
                clickable = n !in used,
                nx = center(n).first,
                ny = center(n).second,
            )
        }

    // ---------------------------------------------------------- text ids

    @Test
    fun cellFromTextParsesAospAndLocalizedForms() {
        assertEquals(5, PatternRecorder.cellFromText("Cell 5 added to pattern"))
        assertEquals(1, PatternRecorder.cellFromText("Cell 1"))
        assertEquals(9, PatternRecorder.cellFromText("9"))
        assertEquals(5, PatternRecorder.cellFromText("সেল ৫ যোগ করা হয়েছে"))
    }

    @Test
    fun cellFromTextRejectsJunk() {
        assertNull(PatternRecorder.cellFromText(null))
        assertNull(PatternRecorder.cellFromText(""))
        assertNull(PatternRecorder.cellFromText("Pattern started"))
        assertNull(PatternRecorder.cellFromText("Cell 0"))   // dots are 1-based
        assertNull(PatternRecorder.cellFromText("Cell 12"))  // full run parses -> 12
        assertNull(PatternRecorder.cellFromText("Cell 99"))
    }

    @Test
    fun gridNumbersAssignsRowMajorFromPositions() {
        // Text missing entirely (any locale): identity from geometry alone.
        val dots = (1..9).shuffled(java.util.Random(7)).map { n ->
            PatternRecorder.RawDot(null, true, center(n).first, center(n).second)
        }
        val ids = PatternRecorder.gridNumbers(dots)
        assertEquals((1..9).toSet(), ids.toSet()) // bijection
        dots.indices.forEach { i ->
            val trueN = (1..9).first { n ->
                center(n).first == dots[i].nx && center(n).second == dots[i].ny
            }
            assertEquals(trueN, ids[i])
        }
        // Not defined for other sizes.
        assertEquals(listOf(0), PatternRecorder.gridNumbers(listOf(dots[0])))
    }

    // ----------------------------------------------------- happy capture

    @Test
    fun capturesDrawOrderAndBuildsReplayablePath() {
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        // Down on dot 5 (AOSP adds the first cell on ACTION_DOWN), then
        // drags 2 -> 8 -> 6, one add per event.
        t += 150; assertNull(rec.onSnapshot(snap(setOf(5)), true, t))
        t += 150; assertNull(rec.onSnapshot(snap(setOf(5, 2)), true, t))
        t += 150; assertNull(rec.onSnapshot(snap(setOf(5, 2, 8)), true, t))
        t += 150; assertNull(rec.onSnapshot(snap(setOf(5, 2, 8, 6)), true, t))
        val done = rec.onKeyguardLocked(false, t + 400)
        assertNotNull(done)
        done!!
        assertTrue(done.unlocked)
        assertFalse(done.wrongTry)
        assertEquals(listOf(5, 2, 8, 6), done.cells)
        val step = done.step
        assertNotNull(step)
        step!!
        assertEquals("path", step.kind)
        // Polyline: center(5), center(2), center(8), center(6) — no
        // skipped intermediates on these segments.
        assertEquals(
            listOf(center(5), center(2), center(8), center(6)),
            step.points,
        )
        assertTrue(step.durMs in 400..3_000)
        assertTrue(step.dtMs in UnlockGestureStore.MIN_DT_MS..UnlockGestureStore.MAX_DT_MS)
    }

    @Test
    fun firstSnapshotWithExactlyOneUsedDotRecordsIt() {
        // No clean all-clickable baseline observed: the first snapshot IS
        // the first dot's add event (one used dot) — that is still honest.
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1, 4)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1, 4, 7)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1, 4, 7, 2)), true, t))
        val done = rec.onKeyguardLocked(false, t + 300)
        assertEquals(listOf(1, 4, 7, 2), done?.cells)
        assertNotNull(done?.step)
    }

    // ------------------------------------------------- honesty: ordering

    @Test
    fun joiningMidDrawPoisonsTheTrail() {
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        // First sight already shows TWO used dots: we missed the start,
        // their order is unknowable — never replay this burst. Only the
        // honestly-seen suffix is kept as evidence.
        t += 100; assertNull(rec.onSnapshot(snap(setOf(3, 7)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(3, 7, 5)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(3, 7, 5, 1)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(3, 7, 5, 1, 9)), true, t))
        val done = rec.onKeyguardLocked(false, t + 200)
        assertNotNull(done)
        assertEquals(listOf(5, 1, 9), done!!.cells) // the seen suffix only
        assertNull(done.step)                        // but no replay
    }

    @Test
    fun twoNewFlipsInOneSnapshotPoisonTheTrail() {
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        t += 100; assertNull(rec.onSnapshot(snap(emptySet()), true, t))   // clean baseline
        t += 100; assertNull(rec.onSnapshot(snap(setOf(4)), true, t))
        // Missed an event: next observation shows dots 8 AND 9 both new.
        // v1.23.86: 8 is NOT an intermediate on 4->9 (dr=1, dc=2 — not a
        // straight line) and 9 is not one on 4->8 (adjacent diagonal, no
        // intermediate) — no AOSP auto-add reading exists, the order
        // really is lost: the trail stays poisoned (honest).
        t += 400; assertNull(rec.onSnapshot(snap(setOf(4, 8, 9, 2, 6)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(4, 8, 9, 2, 6, 1)), true, t))
        val done = rec.onKeyguardLocked(false, t + 200)
        assertNotNull(done)
        assertNull(done!!.step)
    }

    // ------------------------------------- v1.23.86 two-flip recovery

    @Test
    fun recoverTwoFlipDecodesTheAospAutoAddOrder() {
        // prev=1, flips {2,3}: 2 is the intermediate on the straight line
        // 1->3 — AOSP added it first. The symmetric input order decodes the
        // same way.
        assertEquals(2 to 3, PatternRecorder.recoverTwoFlip(1, 2, 3, setOf(1)))
        assertEquals(2 to 3, PatternRecorder.recoverTwoFlip(1, 3, 2, setOf(1)))
        // Diagonal skip through the center: 5 is the intermediate 1->9.
        assertEquals(5 to 9, PatternRecorder.recoverTwoFlip(1, 9, 5, setOf(1)))
        assertEquals(5 to 9, PatternRecorder.recoverTwoFlip(1, 5, 9, setOf(1)))
        // No previous drawn cell: the order is unknowable.
        assertNull(PatternRecorder.recoverTwoFlip(null, 2, 3, emptySet()))
        // Non-collinear pair: no auto-add reading exists.
        assertNull(PatternRecorder.recoverTwoFlip(5, 1, 9, setOf(5)))
        assertNull(PatternRecorder.recoverTwoFlip(4, 8, 9, setOf(4)))
        // An intermediate already in the prefix cannot flip again — the
        // pair cannot be an auto-add shape, poison.
        assertNull(PatternRecorder.recoverTwoFlip(1, 5, 9, setOf(1, 5)))
    }

    @Test
    fun fastStraightLineDrawNoLongerPoisons() {
        // v1.23.86 (the pattern auto-unlock round): a quick 1->3 flick
        // whose two add events coalesced into one a11y batch — the exact
        // shape that poisoned EVERY fast pattern before (AUTO-UNLOCK then
        // had no pattern trail: "pattern lock khola jay na"). AOSP's
        // fill-in-gap rule fixes the order: 2 (the intermediate) before 3.
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1)), true, t))
        // The batched snapshot: dots 2 AND 3 both new.
        t += 150; assertNull(rec.onSnapshot(snap(setOf(1, 2, 3)), true, t))
        t += 150; assertNull(rec.onSnapshot(snap(setOf(1, 2, 3, 6)), true, t))
        val done = rec.onKeyguardLocked(false, t + 300)
        assertNotNull(done)
        assertEquals(listOf(1, 2, 3, 6), done!!.cells)
        val step = done.step
        assertNotNull("the recovered burst must replay", step)
        step!!
        // Straight through the drawn intermediates: no detours needed.
        assertEquals(
            listOf(center(1), center(2), center(3), center(6)),
            step.points,
        )
    }

    @Test
    fun fastDiagonalThroughCenterNoLongerPoisons() {
        // Same recovery on the diagonal: a quick 1->9 flick auto-adds 5 on
        // the way; both events arriving in one snapshot is now decodable.
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1)), true, t))
        t += 150; assertNull(rec.onSnapshot(snap(setOf(1, 5, 9)), true, t))
        t += 150; assertNull(rec.onSnapshot(snap(setOf(1, 5, 9, 6)), true, t))
        val done = rec.onKeyguardLocked(false, t + 300)
        assertNotNull(done)
        assertEquals(listOf(1, 5, 9, 6), done!!.cells)
        // 5 IS in the sequence: the polyline passes straight through it.
        assertEquals(
            listOf(center(1), center(5), center(9), center(6)),
            done.step!!.points,
        )
    }

    @Test
    fun tooFewCellsBuildsNoStep() {
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        t += 100; assertNull(rec.onSnapshot(snap(setOf(2)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(2, 4)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(2, 4, 6)), true, t))
        val done = rec.onKeyguardLocked(false, t + 200)
        assertEquals(listOf(2, 4, 6), done?.cells)
        assertNull(done?.step) // Android itself requires >= 4 dots
    }

    @Test
    fun unidentifiedDotsPoisonTheTrail() {
        val rec = PatternRecorder(clock = { 0L })
        // 8 dots with no text, and the grid fallback needs all 9.
        val dots = (2..9).map { n ->
            PatternRecorder.RawDot(null, true, center(n).first, center(n).second)
        }
        assertNull(rec.onSnapshot(dots, true, 1_000L))
        val done = rec.onKeyguardLocked(false, 1_400L)
        assertNull(done?.step)
    }

    // --------------------------------------------------- close conditions

    @Test
    fun clearClosesWrongTryAndSeedsTheNextAttempt() {
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1, 5)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1, 5, 9)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(1, 5, 9, 3)), true, t))
        // Attempt 2 begins inside this same snapshot: the old dots are
        // clickable again (wipe) and its own first dot (2) is already used.
        val closed = rec.onSnapshot(snap(setOf(2)), true, t + 500)
        assertNotNull(closed)
        closed!!
        assertTrue(closed.wrongTry)
        assertFalse(closed.unlocked)
        assertEquals(listOf(1, 5, 9, 3), closed.cells)
        assertNotNull(closed.step) // a wipe-after-draw trail still replays; its name says "wrong"
        // The new attempt is already open with its first dot recorded.
        assertTrue(rec.hasOpenBurst())
        t += 100; assertNull(rec.onSnapshot(snap(setOf(2, 4)), true, t + 600))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(2, 4, 6)), true, t + 700))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(2, 4, 6, 8)), true, t + 800))
        val done = rec.onKeyguardLocked(false, t + 900)
        assertEquals(listOf(2, 4, 6, 8), done?.cells)
        assertNotNull(done?.step)
    }

    @Test
    fun wrongPatternAnnouncementClosesTheBurst() {
        val rec = PatternRecorder(clock = { 0L })
        var t = 0L
        t += 100; assertNull(rec.onSnapshot(snap(setOf(5)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(5, 8)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(5, 8, 1)), true, t))
        t += 100; assertNull(rec.onSnapshot(snap(setOf(5, 8, 1, 6)), true, t))
        val done = rec.onAnnouncement("Wrong pattern. Try again.", t + 50)
        assertNotNull(done)
        assertTrue(done!!.wrongTry)
        assertEquals(listOf(5, 8, 1, 6), done.cells)
    }

    @Test
    fun gapCloseFinalizesAnAbandonedDraw() {
        val rec = PatternRecorder(clock = { 0L })
        assertNull(rec.onSnapshot(snap(setOf(7)), true, 1_000L))
        assertNull(rec.onSnapshot(snap(setOf(7, 4)), true, 1_200L))
        assertNull(rec.onSnapshot(snap(setOf(7, 4, 1)), true, 1_400L))
        assertNull(rec.onSnapshot(snap(setOf(7, 4, 1, 8)), true, 1_600L))
        assertNull(rec.closeIfIdle(atMs = 4_500L)) // 2900 ms since activity: still open
        val done = rec.closeIfIdle(atMs = 6_000L)
        assertNotNull(done)
        assertEquals(listOf(7, 4, 1, 8), done!!.cells)
        assertFalse(done.unlocked)
        assertFalse(done.wrongTry)
        assertNotNull(done.step)
    }

    @Test
    fun unlockWithoutOpenBurstIsIgnored() {
        val rec = PatternRecorder(clock = { 0L })
        assertNull(rec.onKeyguardLocked(false, 100L))
        assertNull(rec.closeNow(200L))
        assertFalse(rec.hasOpenBurst())
    }

    // ------------------------------------------------ injection guard

    @Test
    fun controlSessionDiscardsAndBlocksRecording() {
        val rec = PatternRecorder(clock = { 0L })
        assertNull(rec.onSnapshot(snap(setOf(5)), true, 1_000L))
        assertTrue(rec.hasOpenBurst())
        UnlockRecorder.controlSessionActive = true
        // Any observation while the owner drives the phone: drop it all.
        assertNull(rec.onSnapshot(snap(setOf(5, 2)), true, 1_100L))
        assertFalse(rec.hasOpenBurst())
        // And nothing opens while the session is live.
        assertNull(rec.onSnapshot(snap(setOf(1)), true, 1_200L))
        assertFalse(rec.hasOpenBurst())
        UnlockRecorder.controlSessionActive = false
    }

    // ------------------------------------------------ replay geometry

    @Test
    fun skippedIntermediateGetsADetour() {
        // 1 -> 3 straight would cross 2's hit rect; the finger that drew
        // 1,3 curved around 2 (or 2 would have been auto-added between).
        val cells = listOf(1, 3, 4, 7)
        val positions = (1..9).associateWith { center(it) }
        val step = PatternRecorder.buildPathStep(cells, positions, 900L, 200L)!!
        // 5 points: 1, detour(2), 3, 4, 7
        assertEquals(5, step.points.size)
        assertEquals(center(1), step.points[0])
        assertEquals(center(3), step.points[2])
        assertEquals(center(4), step.points[3])
        assertEquals(center(7), step.points[4])
        val via = step.points[1]
        val d = hypot(via.first - center(2).first, via.second - center(2).second)
        // comfortably outside AOSP's 0.6-cell hit half-extent
        assertTrue("detour too close: $d vs cell ${cellSize()}", d > 0.7 * cellSize())
        // and the via-point is not ON any dot center
        (1..9).forEach { n ->
            assertTrue(hypot(via.first - center(n).first, via.second - center(n).second) > 0.05)
        }
    }

    @Test
    fun laterDrawnIntermediateStillGetsDetoured() {
        // Sequence 1,9,5: the 1->9 segment avoided 5 (else 5 would sit
        // between them); the replay must curve even though 5 is in the
        // overall sequence.
        val cells = listOf(1, 9, 5, 6)
        val positions = (1..9).associateWith { center(it) }
        val step = PatternRecorder.buildPathStep(cells, positions, 900L, 200L)!!
        // points: 1, detour(5), 9, 5, 6
        assertEquals(5, step.points.size)
        val via = step.points[1]
        val d = hypot(via.first - center(5).first, via.second - center(5).second)
        assertTrue(d > 0.7 * cellSize())
    }

    @Test
    fun prefixIntermediateIsCrossedNotDetoured() {
        // Sequence 2,1,3,7: segment 1->3 crosses 2 — but 2 is already drawn
        // (prefix), so AOSP ignores its hit band: crossed, no detour. The
        // 3->7 segment, though, passes over 5 (undrawn in the prefix): a
        // straight line would auto-add 5 mid-stroke, so THAT crossing
        // still gets its via-point.
        val cells = listOf(2, 1, 3, 7)
        val positions = (1..9).associateWith { center(it) }
        val step = PatternRecorder.buildPathStep(cells, positions, 900L, 200L)!!
        assertEquals(5, step.points.size)
        assertEquals(
            listOf(center(2), center(1), center(3), center(7)),
            step.points.filterIndexed { i, _ -> i != 3 },
        )
        val via = step.points[3]
        val d = hypot(via.first - center(5).first, via.second - center(5).second)
        assertTrue(d > 0.7 * cellSize())
    }

    @Test
    fun autoAddedIntermediateStaysOnTheLine() {
        // A straight 1->9 through 5 auto-adds 5 in the real draw, so the
        // captured sequence contains it: the polyline simply passes through.
        val cells = listOf(1, 5, 9, 6)
        val positions = (1..9).associateWith { center(it) }
        val step = PatternRecorder.buildPathStep(cells, positions, 900L, 200L)!!
        assertEquals(listOf(center(1), center(5), center(9), center(6)), step.points)
    }

    @Test
    fun everyViaPointClearsEveryDotsBand() {
        // The bug CI caught in the first cut: the detour around a skipped
        // dot went blindly +0.85 cells perpendicular and could land inside
        // the NEXT dot's AOSP hit band (a detour around 2 dropping onto 5)
        // — the replay would have auto-added the neighbor and typed a
        // different pattern. AOSP's band is ±0.3 cells per axis around
        // each center, boundaries inclusive (android-10.0.0_r41
        // getRowHit/getColumnHit); every via must sit outside it for every
        // dot on at least one axis — including the mid-pad detours.
        val positions = (1..9).associateWith { center(it) }
        val cellX = cellSize()
        val cellY = padY[1] - padY[0]
        val sequences = listOf(
            listOf(1, 3, 4, 7),   // detour around 2 (edge row: room above)
            listOf(1, 9, 5, 6),   // detour around 5 (pad center)
            listOf(2, 1, 3, 7),   // prefix cross + detour around 5
            listOf(4, 6, 7, 1),   // detour around 5 for a horizontal segment
            listOf(2, 8, 4, 6),   // detour around 5 for a vertical segment
        )
        for (cells in sequences) {
            val step = PatternRecorder.buildPathStep(cells, positions, 900L, 200L)
            assertNotNull("no replayable step for $cells", step)
            val vias = step!!.points.filter { v ->
                (1..9).none { n -> center(n) == v }
            }
            assertTrue("no via-point in $cells", vias.isNotEmpty())
            vias.forEach { v ->
                (1..9).forEach { n ->
                    val c = center(n)
                    val inX = kotlin.math.abs(v.first - c.first) <= 0.3 * cellX
                    val inY = kotlin.math.abs(v.second - c.second) <= 0.3 * cellY
                    assertFalse("via $v sits inside dot $n's band ($cells)", inX && inY)
                }
            }
        }
    }

    @Test
    fun buildPathStepRejectsBadSequences() {
        val positions = (1..9).associateWith { center(it) }
        assertNull(PatternRecorder.buildPathStep(listOf(1, 5, 9), positions, 900L, 200L))   // 3 cells
        assertNull(PatternRecorder.buildPathStep(listOf(1, 5, 9, 5), positions, 900L, 200L)) // repeat
        assertNull(PatternRecorder.buildPathStep(listOf(1, 5, 9, 12), positions, 900L, 200L)) // off-pad
        val partial = mapOf(1 to center(1), 5 to center(5))
        assertNull(PatternRecorder.buildPathStep(listOf(1, 5, 9, 6), partial, 900L, 200L))  // missing pos
        // durations are clamped to a human band
        val step = PatternRecorder.buildPathStep(listOf(1, 5, 9, 6), positions, 10L, 99L)!!
        assertEquals(400L, step.durMs)
        assertEquals(UnlockGestureStore.MIN_DT_MS, step.dtMs)
        val step2 = PatternRecorder.buildPathStep(listOf(1, 5, 9, 6), positions, 99_999L, 99_999L)!!
        assertEquals(3_000L, step2.durMs)
        assertEquals(UnlockGestureStore.MAX_DT_MS, step2.dtMs)
    }

    @Test
    fun capturedStepSurvivesStoreAndWireRoundtrips() {
        val cells = listOf(1, 3, 4, 7)
        val positions = (1..9).associateWith { center(it) }
        val step = PatternRecorder.buildPathStep(cells, positions, 1_100L, 300L)!!
        val clamped = UnlockGestureStore.clampStep(step)
        assertEquals(step.points, clamped.points)
        val json = UnlockGestureStore.stepToJson(clamped)
        val back = UnlockGestureStore.stepFromJson(json)!!
        assertEquals("path", back.kind)
        assertEquals(step.points.size, back.points.size)
        // and the wire: ugrec chunks reassemble into the same stroke
        val g = com.signal.receiver.ui.control.UnlockGesture(
            id = "p1", name = "14:32 pattern 1-3-4-7 unlocked",
            createdAtMs = 1L, targetDeviceId = "",
            steps = listOf(back),
        )
        val chunks = UnlockGestureStore.wireChunks(g)
        assertTrue(chunks.isNotEmpty())
        val asm = UnlockGestureStore.WireAssembler()
        var out: com.signal.receiver.ui.control.UnlockGesture? = null
        chunks.forEach { c -> out = asm.feed(c) ?: out }
        assertEquals(1, out!!.steps.size)
        assertEquals(step.points, out!!.steps[0].points)
    }
}
