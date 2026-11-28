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
    fun keyguardUnlockArmsGraceThenFinalizesAsTheGoodTrail() {
        val r = UnlockRecorder()
        r.onDigitClick('4', 0.2, 0.8, 1_000)
        r.onDigitClick('2', 0.4, 0.8, 1_300)
        r.onDigitClick('7', 0.6, 0.8, 1_600)
        r.onDigitClick('9', 0.8, 0.8, 1_900)
        // Still locked — nothing.
        assertNull(r.onKeyguardLocked(true, 2_100))
        assertTrue(r.hasOpenBurst())
        // v1.25.01: the unlock observation ARMS the grace instead of
        // finalizing — the burst stays open for the completing digit's
        // possibly in-flight click.
        assertNull("unlock must arm the grace, not finalize", r.onKeyguardLocked(false, 2_300))
        assertTrue("burst must stay open through the grace", r.hasOpenBurst())
        // A wrong-PIN nag can no longer close the winner mid-grace.
        assertNull(r.onAnnouncement("Wrong PIN", 2_400))
        assertTrue(r.hasOpenBurst())
        // closeIfIdle must not treat the winner as abandoned either.
        assertNull(r.closeIfIdle(20_000))
        assertTrue(r.hasOpenBurst())
        // Grace expiry — the winner finalizes with everything in it.
        val burst = r.onKeyguardLocked(false, 2_300 + UnlockRecorder.UNLOCK_GRACE_MS)!!
        assertTrue(burst.unlocked)
        assertFalse(burst.wrongTry)
        assertEquals(4, burst.steps.size)
        assertEquals("4279", burst.digits)
        assertTrue(burst.pinShaped)
        assertFalse(r.hasOpenBurst())
    }

    /**
     * v1.25.01 (the correct-PIN round), THE headline race: the completing
     * digit's click event is still in the a11y pipe when the poll already
     * saw the keyguard unlock. Before the grace the poll finalized the
     * burst WITHOUT that digit ("195" for a 1953 PIN) and the straggler
     * was then dropped by the unlocked-no-burst gate.
     */
    @Test
    fun graceMergesTheInFlightLastDigit() {
        val r = UnlockRecorder()
        r.onDigitClick('1', 0.2, 0.8, 1_000)
        r.onDigitClick('9', 0.4, 0.8, 1_300)
        r.onDigitClick('5', 0.6, 0.8, 1_600)
        // The poll sees the unlock FIRST (800 ms cadence) and arms the
        // grace; the '3' click lands 250 ms later, keyguard already
        // unlocked — exactly the M-37 shape.
        assertNull(r.onKeyguardLocked(false, 1_900))
        assertNull("straggler must merge, not finalize",
            r.onDigitClick('3', 0.8, 0.8, 2_150, unlockedNow = true))
        assertTrue(r.hasOpenBurst())
        // Grace expiry closes the winner — WITH the completing digit.
        val burst = r.onKeyguardLocked(false, 1_900 + UnlockRecorder.UNLOCK_GRACE_MS)!!
        assertTrue(burst.unlocked)
        assertEquals("1953", burst.digits)
        assertEquals(4, burst.steps.size)
        assertEquals(4, burst.positionedTaps)
    }

    /** The straggler may also land BEFORE any poll saw the unlock. */
    @Test
    fun lateCompletingClickRecordsThenArmsTheGrace() {
        val r = UnlockRecorder()
        r.onDigitClick('1', 0.2, 0.8, 1_000)
        r.onDigitClick('9', 0.4, 0.8, 1_300)
        r.onDigitClick('5', 0.6, 0.8, 1_600)
        // Keyguard ALREADY unlocked when the '3' event is delivered, no
        // poll has fired yet (the v1.23.33 M-37 case) — the click still
        // records, and now ARMS the grace instead of closing instantly.
        assertNull(r.onDigitClick('3', 0.8, 0.8, 1_750, unlockedNow = true))
        assertTrue(r.hasOpenBurst())
        assertNull(r.onKeyguardLocked(false, 1_800)) // grace armed by the click
        val burst = r.onKeyguardLocked(false, 1_800 + UnlockRecorder.UNLOCK_GRACE_MS)!!
        assertEquals("1953", burst.digits)
        assertTrue(burst.unlocked)
    }

    /**
     * QS tiles / notification taps fire from SystemUI after the unlock —
     * they are NOT digits and NOT keypad-class, and must never join the
     * winning trail during the grace.
     */
    @Test
    fun graceRejectsNonDigitNonKeypadNoise() {
        val r = UnlockRecorder()
        r.onDigitClick('4', 0.2, 0.8, 1_000)
        r.onDigitClick('2', 0.4, 0.8, 1_300)
        r.onDigitClick('7', 0.6, 0.8, 1_600)
        r.onDigitClick('9', 0.8, 0.8, 1_900)
        assertNull(r.onKeyguardLocked(false, 2_000)) // grace armed
        assertNull("a QS-tile-shaped click must be ignored",
            r.onDigitClick(null, 0.5, 0.1, 2_300, unlockedNow = true, keypadish = false))
        assertNull("a keypadish straggler (backspace) may merge",
            r.onDigitClick(null, 0.9, 0.9, 2_500, unlockedNow = true, keypadish = true))
        val burst = r.onKeyguardLocked(false, 2_000 + UnlockRecorder.UNLOCK_GRACE_MS)!!
        assertEquals("4279", burst.digits) // no phantom digit joined
        assertEquals(5, burst.steps.size) // 4 digits + the keypadish straggler
    }

    /** The grace merge is bounded — a late or endless stream stays out. */
    @Test
    fun graceIsTimeAndCountBounded() {
        val r = UnlockRecorder()
        repeat(4) { r.onDigitClick('7', 0.5, 0.5, 1_000 + it * 300L) }
        assertNull(r.onKeyguardLocked(false, 2_200))
        // Beyond the grace window — junk, ignored.
        assertNull(r.onDigitClick('9', 0.5, 0.5, 2_200 + UnlockRecorder.UNLOCK_GRACE_MS + 400,
            unlockedNow = true))
        val burst = r.onKeyguardLocked(false, 2_200 + UnlockRecorder.UNLOCK_GRACE_MS + 800)!!
        assertEquals("7777", burst.digits)
        // And a fresh burst can never OPEN on an unlocked keyguard.
        assertFalse(r.hasOpenBurst())
        assertNull(r.onDigitClick('5', 0.5, 0.5, 99_999, unlockedNow = true))
        assertFalse("no burst may open on an unlocked keyguard", r.hasOpenBurst())
    }

    /** The cap on grace merges (MAX_GRACE_STEPS). */
    @Test
    fun graceCapsStragglerMerges() {
        val r = UnlockRecorder()
        repeat(4) { r.onDigitClick('7', 0.5, 0.5, 1_000 + it * 300L) }
        assertNull(r.onKeyguardLocked(false, 2_200))
        var t = 2_300L
        repeat(UnlockRecorder.MAX_GRACE_STEPS + 3) {
            r.onDigitClick('1', 0.5, 0.5, t, unlockedNow = true)
            t += 100L
        }
        val burst = r.onKeyguardLocked(false, 2_200 + UnlockRecorder.UNLOCK_GRACE_MS)!!
        assertEquals("only the first merges past the cap",
            "7777" + "1".repeat(UnlockRecorder.MAX_GRACE_STEPS), burst.digits)
    }

    /** The kid re-locked within the grace — the unlock WAS real; close now. */
    @Test
    fun relockDuringGraceFinalizesTheWinner() {
        val r = UnlockRecorder()
        repeat(4) { r.onDigitClick('4', 0.5, 0.5, 1_000 + it * 300L) }
        assertNull(r.onKeyguardLocked(false, 2_200))
        val burst = r.onKeyguardLocked(true, 2_900)!!
        assertTrue(burst.unlocked)
        assertFalse(r.hasOpenBurst())
    }

    /** Service detaching mid-grace — the unlock was observed; keep it. */
    @Test
    fun closeNowDuringGraceKeepsTheUnlockVerdict() {
        val r = UnlockRecorder()
        repeat(4) { r.onDigitClick('4', 0.5, 0.5, 1_000 + it * 300L) }
        assertNull(r.onKeyguardLocked(false, 2_200))
        val burst = r.closeNow(2_500)!!
        assertTrue(burst.unlocked)
        assertFalse(r.hasOpenBurst())
    }

    /**
     * v1.25.01: the fingerprint-era fragment — one digit typed, phone
     * unlocked with a finger. The burst is still honest about the unlock
     * but is NOT pinShaped, so the caller saves it as "partial" and
     * AUTO-UNLOCK never picks it.
     */
    @Test
    fun degenerateUnlockedBurstIsNotPinShaped() {
        val r = UnlockRecorder()
        r.onDigitClick('5', 0.5, 0.5, 1_000)
        assertNull(r.onKeyguardLocked(false, 1_300))
        val burst = r.onKeyguardLocked(false, 1_300 + UnlockRecorder.UNLOCK_GRACE_MS)!!
        assertTrue(burst.unlocked)
        assertFalse("a 1-digit burst can never be the PIN", burst.pinShaped)
        assertEquals(1, burst.positionedTaps)
        // 4 positioned taps (even label-less) ARE a possible PIN.
        val r2 = UnlockRecorder()
        repeat(4) { r2.onDigitClick(null, 0.5, 0.5, 1_000 + it * 300L, keypadish = true) }
        assertNull(r2.onKeyguardLocked(false, 2_400))
        val burst2 = r2.onKeyguardLocked(false, 2_400 + UnlockRecorder.UNLOCK_GRACE_MS)!!
        assertTrue(burst2.pinShaped)
        // 3 positioned taps + 4 labeled digits (one positionless) also pass.
        val r3 = UnlockRecorder()
        r3.onDigitClick('1', 0.2, 0.8, 1_000)
        r3.onDigitClick('9', 0.4, 0.8, 1_300)
        r3.onDigitClick('5', null, null, 1_600) // positionless label
        r3.onDigitClick('3', 0.6, 0.8, 1_900)
        assertNull(r3.onKeyguardLocked(false, 2_200))
        val burst3 = r3.onKeyguardLocked(false, 2_200 + UnlockRecorder.UNLOCK_GRACE_MS)!!
        assertTrue(burst3.pinShaped)
        assertEquals("1953", burst3.digits)
        assertEquals(3, burst3.positionedTaps)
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

    // ------------------------------------------------ v1.23.52 realtime audit

    /**
     * UG-9: an unlock observed while a CONTROL session is live was (almost
     * certainly) the OWNER's injected replay, not these recorded fingers —
     * the burst is DISCARDED, never promoted to a "proven" trail. A poisoned
     * half-typed trail in AUTO-UNLOCK types a wrong PIN.
     */
    @Test
    fun keyguardUnlockDuringControlSessionDiscardsTheBurst() {
        val r = UnlockRecorder()
        r.onDigitClick('4', 0.2, 0.8, 1_000)
        r.onDigitClick('2', 0.4, 0.8, 1_300)
        assertTrue(r.hasOpenBurst())
        UnlockRecorder.controlSessionActive = true
        // The owner's replay finishes the unlock — the poll reports it.
        assertNull("injected unlock must NOT close the burst as a good trail", r.onKeyguardLocked(false, 1_600))
        assertFalse("the burst must be fully discarded", r.hasOpenBurst())
        // And nothing survived for a later close either.
        assertNull(r.closeNow(2_000))
    }

    /**
     * UG-15: an anomalous keyguard click storm must not build an unbounded
     * digit string — the burst is poisoned and dropped at the ceiling. The
     * ceiling sits ABOVE the legit 64-step burst (see burstCapsAtStoreMaxSteps),
     * so only machine-speed noise trips it. The overrun click must stay
     * INSIDE the gap window (a 4 s pause would gap-close the burst legally).
     */
    @Test
    fun digitStormPoisonsAndDropsTheBurst() {
        val maxDigits = UnlockRecorder.MAX_DIGITS
        val r2 = UnlockRecorder()
        var t = 100_000L
        // Fill to the ceiling with within-gap clicks — all fine so far.
        repeat(maxDigits) {
            assertNull(r2.onDigitClick('2', 0.2, 0.8, t))
            t += 100L
        }
        assertTrue(r2.hasOpenBurst())
        // One more digit WITHIN the gap: poisoned — no burst, no steps, nothing.
        assertNull("overrunning burst must be dropped, not closed", r2.onDigitClick('9', 0.4, 0.8, t + 100))
        assertFalse(r2.hasOpenBurst())
        assertNull(r2.closeNow(t + 10_000))
    }
}
