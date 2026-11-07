package com.signal.receiver.unlock

import com.signal.receiver.ui.control.RecordedStep
import com.signal.receiver.ui.control.UnlockGestureStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.27 KID-SIDE UNLOCK RECORDER — the burst state machine that turns
 * keyguard digit clicks into replayable trails. Pure JVM, injected clock;
 * every rule below is load-bearing for what lands in the phone's store
 * (and for what must NEVER land there — injected owner taps).
 */
class UnlockRecorderTest {

    @After
    fun resetGlobalFlag() {
        UnlockRecorder.controlSessionActive = false
    }

    // -------------------------------------------------------- digit labels

    @Test
    fun digitFromHandlesPlainVerboseAndBengali() {
        assertEquals('5', UnlockRecorder.digitFrom("5"))
        assertEquals('5', UnlockRecorder.digitFrom("Number 5"))
        assertEquals('3', UnlockRecorder.digitFrom("digit 3 button"))
        assertEquals('5', UnlockRecorder.digitFrom("৫"))
        assertEquals('7', UnlockRecorder.digitFrom("৭"))
        assertEquals('4', UnlockRecorder.digitFrom("৪২")) // first one wins
    }

    @Test
    fun digitFromRejectsNonDigits() {
        assertNull(UnlockRecorder.digitFrom(null))
        assertNull(UnlockRecorder.digitFrom(""))
        assertNull(UnlockRecorder.digitFrom("   "))
        assertNull(UnlockRecorder.digitFrom("Delete"))
        assertNull(UnlockRecorder.digitFrom("Emergency call"))
        assertNull(UnlockRecorder.digitFrom("OK"))
    }

    @Test
    fun wrongTryDetectorMatchesEnglishAndBengali() {
        assertTrue(UnlockRecorder.looksLikeWrongTry("Wrong PIN"))
        assertTrue(UnlockRecorder.looksLikeWrongTry("Incorrect pattern"))
        assertTrue(UnlockRecorder.looksLikeWrongTry("Please try again in 30 seconds"))
        assertTrue(UnlockRecorder.looksLikeWrongTry("ভুল পিন"))
        assertTrue(UnlockRecorder.looksLikeWrongTry("প্যাটার্ন মেলেনি"))
        assertFalse(UnlockRecorder.looksLikeWrongTry("Screen locked"))
        assertFalse(UnlockRecorder.looksLikeWrongTry(""))
    }

    // -------------------------------------------------------- burst + gap

    @Test
    fun gapClosesBurstAndReturnsItWithDigits() {
        val r = UnlockRecorder()
        assertNull(r.onDigitClick('4', 0.20, 0.80, 1_000))
        assertNull(r.onDigitClick('2', 0.40, 0.80, 1_300))
        assertNull(r.onDigitClick('7', 0.60, 0.80, 1_600))
        assertNull(r.onDigitClick('9', 0.80, 0.80, 1_900))
        // 5 s later — far past the 4 s gap: this click CLOSES the burst
        // and opens a fresh one for itself.
        val closed = r.onDigitClick('1', 0.20, 0.80, 6_900)
        assertNotNull(closed)
        closed!!
        assertEquals("4279", closed.digits)
        assertEquals(4, closed.steps.size)
        assertFalse(closed.unlocked)
        assertFalse(closed.wrongTry)
        assertEquals(1_000L, closed.startedAtMs)
        // The '1' opened a new burst.
        assertTrue(r.hasOpenBurst())
    }

    @Test
    fun pacingIsRecordedAndClamped() {
        val r = UnlockRecorder()
        // First step carries the MIN pause (nothing preceded it).
        r.onDigitClick('1', 0.2, 0.8, 1_000)
        // 10 ms later — clamped UP to MIN_DT_MS.
        r.onDigitClick('2', 0.4, 0.8, 1_010)
        // 3 s later — within the 4 s gap, but clamped DOWN to MAX_DT_MS.
        r.onDigitClick('3', 0.6, 0.8, 4_010)
        val burst = r.closeNow(5_000)!!
        assertEquals(
            UnlockGestureStore.MIN_DT_MS,
            burst.steps[0].dtMs,
        )
        assertEquals(UnlockGestureStore.MIN_DT_MS, burst.steps[1].dtMs)
        assertEquals(UnlockGestureStore.MAX_DT_MS, burst.steps[2].dtMs)
    }

    @Test
    fun positionlessClicksCountDigitsButAddNoSteps() {
        val r = UnlockRecorder()
        assertNull(r.onDigitClick('4', null, null, 1_000))
        assertNull(r.onDigitClick('2', null, null, 1_300))
        // The far-later click closes the old burst — which held NO
        // positioned taps, so it is dropped (null), never saved.
        assertNull(r.onDigitClick('7', null, null, 6_000))
        // The '7' opened a new (still positionless) burst — closing it
        // also yields nothing replayable.
        assertNull(r.closeNow(7_000))
    }

    @Test
    fun outOfRangePositionsAddNoSteps() {
        val r = UnlockRecorder()
        assertNull(r.onDigitClick('4', 1.5, 0.8, 1_000)) // nx > 1 — refused
        assertNull(r.onDigitClick('2', 0.4, 0.8, 1_300))
        val burst = r.closeNow(2_000)!!
        assertEquals(1, burst.steps.size)
        assertEquals("42", burst.digits)
    }

    @Test
    fun burstCapsAtStoreMaxSteps() {
        val r = UnlockRecorder()
        var t = 0L
        repeat(UnlockGestureStore.MAX_STEPS + 6) {
            assertNull(r.onDigitClick('5', 0.5, 0.5, t))
            t += 300L
        }
        val burst = r.closeNow(t)!!
        assertEquals(UnlockGestureStore.MAX_STEPS, burst.steps.size)
    }

    // ------------------------------------------------- the injection guard

    @Test
    fun controlSessionSwallowsEveryClick() {
        UnlockRecorder.controlSessionActive = true
        val r = UnlockRecorder()
        assertNull(r.onDigitClick('4', 0.2, 0.8, 1_000))
        assertNull(r.onDigitClick('2', 0.4, 0.8, 1_300))
        assertFalse(r.hasOpenBurst())
        UnlockRecorder.controlSessionActive = false
        // Real fingers again — recording resumes.
        assertNull(r.onDigitClick('7', 0.6, 0.8, 2_000))
        assertTrue(r.hasOpenBurst())
    }

    @Test
    fun discardOpenBurstDropsEverything() {
        val r = UnlockRecorder()
        r.onDigitClick('4', 0.2, 0.8, 1_000)
        r.onDigitClick('2', 0.4, 0.8, 1_300)
        assertTrue(r.hasOpenBurst())
        r.discardOpenBurst()
        assertFalse(r.hasOpenBurst())
        // Nothing survived: an unlock right after discards nobody.
        assertNull(r.onKeyguardLocked(false, 2_000))
    }

    // ------------------------------------------------------ close reasons

    @Test
    fun wrongPinAnnouncementClosesWarmBurstAsTry() {
        val r = UnlockRecorder()
        r.onDigitClick('4', 0.2, 0.8, 1_000)
        r.onDigitClick('2', 0.4, 0.8, 1_300)
        val burst = r.onAnnouncement("Wrong PIN. Try again.", 1_800)!!
        assertTrue(burst.wrongTry)
        assertFalse(burst.unlocked)
        assertEquals("42", burst.digits)
        assertFalse(r.hasOpenBurst())
    }

    @Test
    fun coldAnnouncementAndChatterAreIgnored() {
        val r = UnlockRecorder()
        // No burst open — chatter is nobody's.
        assertNull(r.onAnnouncement("Wrong PIN", 1_000))
        r.onDigitClick('4', 0.2, 0.8, 2_000)
        // Not a wrong-try text.
        assertNull(r.onAnnouncement("Clock 21:14", 2_500))
        // Warm non-wrong chatter — still ignored.
        assertNull(r.onAnnouncement("Screen locked", 2_500))
        // A wrong-try nag arriving LONG after the last click belongs to
        // nobody (the gap rule already closed that burst conceptually).
        assertNull(r.onAnnouncement("Wrong PIN", 8_000))
        assertTrue(r.hasOpenBurst()) // still open — nothing closed it
    }

    @Test
    fun keyguardUnlockClosesBurstAsTheGoodTrail() {
        val r = UnlockRecorder()
        r.onDigitClick('4', 0.2, 0.8, 1_000)
        r.onDigitClick('2', 0.4, 0.8, 1_300)
        // Still locked — nothing.
        assertNull(r.onKeyguardLocked(true, 1_600))
        assertTrue(r.hasOpenBurst())
        val burst = r.onKeyguardLocked(false, 2_000)!!
        assertTrue(burst.unlocked)
        assertFalse(burst.wrongTry)
        assertEquals(2, burst.steps.size)
    }

    @Test
    fun closeIfIdleOnlyFiresPastTheGap() {
        val r = UnlockRecorder()
        r.onDigitClick('4', 0.2, 0.8, 1_000)
        assertNull(r.closeIfIdle(3_000)) // 2 s quiet — still warm
        assertTrue(r.hasOpenBurst())
        val burst = r.closeIfIdle(6_000)!! // 5 s quiet — abandoned
        assertFalse(burst.unlocked)
        assertEquals("4", burst.digits)
    }

    @Test
    fun closeNowFinalizesWithoutVerdict() {
        val r = UnlockRecorder()
        assertNull(r.closeNow(1_000)) // nothing open
        r.onDigitClick('4', 0.2, 0.8, 1_000)
        val burst = r.closeNow(1_200)!!
        assertFalse(burst.unlocked)
        assertFalse(burst.wrongTry)
    }

    @Test
    fun stepsCarryTheDigitAnnotation() {
        val r = UnlockRecorder()
        r.onDigitClick('7', 0.60, 0.80, 1_000)
        val burst = r.closeNow(1_200)!!
        val step: RecordedStep = burst.steps[0]
        assertEquals("tap", step.kind)
        assertEquals(0.60, step.nx, 1e-9)
        assertEquals(0.80, step.ny, 1e-9)
        assertEquals("7", step.digit)
    }
}
