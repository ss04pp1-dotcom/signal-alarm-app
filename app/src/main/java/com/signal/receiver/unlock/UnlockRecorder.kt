package com.signal.receiver.unlock

import com.signal.receiver.ui.control.RecordedStep
import com.signal.receiver.ui.control.UnlockGestureStore

/**
 * v1.23.27 KID-SIDE UNLOCK RECORDER — the "record the kid's own unlock"
 * half of Unlock Replay. The owner already proved the platform facts:
 * injected taps LAND on the keyguard (control works while the feed is
 * black), and the kid flavor's accessibility service is allowed to
 * observe view events. On the kid phones' Android-10-era ROMs the
 * keyguard PIN pad is a normal accessible view tree — every digit press
 * arrives at [com.signal.receiver.screenshot.ScreenshotService]'s
 * onAccessibilityEvent as a TYPE_VIEW_CLICKED from the system UI, WITH
 * the button's label AND its on-screen bounds (the kid config v1.23.27
 * re-adds canRetrieveWindowContent + the two event types). This state
 * machine turns those events into the SAME shape the owner records by
 * hand: a [RecordedStep] trail with positions + pacing, ready for the
 * existing replay engine.
 *
 * THE BURST MODEL (why a state machine, not a log):
 *  - One unlock attempt = one BURST of keyguard clicks. A burst OPENS
 *    on the first click after quiet, EXTENDS while clicks stay within
 *    [BURST_GAP_MS] of each other, and CLOSES on the first of: a long
 *    quiet gap, a "wrong PIN" announcement, or the keyguard actually
 *    unlocking (the poll in ScreenshotService reports that).
 *  - A closed burst with at least one POSITIONED tap becomes a saved
 *    recording (the caller names + persists it); bursts with only digit
 *    labels and no positions are dropped — there is no honest way to
 *    replay a position-free digit, and guessing keypad geometry would
 *    type wrong PINs (wrong attempts COUNT on that phone).
 *
 * THE INJECTION GUARD — the most important rule here. The owner's own
 * control/replay sessions inject taps on this same keyguard through
 * this same accessibility service, and those injected presses produce
 * the very same VIEW_CLICKED events. Without a guard, the owner's
 * replay would be recorded as a fresh "kid unlock", endlessly feeding
 * itself and overwriting the real trails. While
 * [controlSessionActive] is true (set by RealtimeService for the whole
 * lifetime of a control session) every event is ignored and any open
 * burst is DISCARDED — recorded trails only ever contain fingers that
 * were physically on the glass.
 *
 * Pure Kotlin, injectable clock, no Android imports — JVM-testable.
 */
class UnlockRecorder(
    private val clock: () -> Long = System::currentTimeMillis,
) {

    companion object {
        /**
         * Clicks spaced further apart than this end the burst. A human
         * PIN entry has ~300-800 ms between digits; a wrong-PIN pause +
         * retyping is two bursts by design (the retry is a separate
         * trail named "try" — the owner replays the one that unlocked).
         */
        const val BURST_GAP_MS = 4_000L

        /**
         * v1.23.52 (realtime audit UG-15): the digit-annotation ceiling.
         * Steps are capped at MAX_STEPS but `digits` grew without bound —
         * a weird ROM's anomalous keyguard click storm (auto-tapper,
         * a11y event flood, positionless clicks) built a giant string and
         * poisoned the burst's name. The cap sits ABOVE the legit ceiling
         * (MAX_STEPS positioned digit clicks + slack) so an honest burst
         * never trips it; only machine-speed noise does — that burst is
         * discarded, not saved.
         */
        const val MAX_DIGITS = 96

        /**
         * v1.25.01 (the correct-PIN round): how long an OPEN burst keeps
         * collecting clicks AFTER the keyguard was first observed unlocked.
         * The completing digit's TYPE_VIEW_CLICKED is dispatched through
         * the same congested a11y pipe that is simultaneously animating
         * the bouncer away — it can land AFTER our 800 ms poll has already
         * seen `isKeyguardLocked == false`. Before v1.25.01 the poll
         * finalized the burst the instant it saw the unlock, and the
         * straggler click was then dropped by the service's
         * "unlocked + no burst open" gate — every such trail was saved
         * ONE DIGIT SHORT ("195" for a 1953 PIN) while still claiming
         * "unlocked". The grace holds the burst open for stragglers;
         * 1.5 s covers the slowest budget-ROM a11y delivery with margin,
         * and is far under any human-scale event.
         */
        const val UNLOCK_GRACE_MS = 1_500L

        /**
         * v1.25.01: a burst accepts at most this many post-unlock straggler
         * clicks — the real case is ONE (the completing digit); three is
         * generous slack while still bounding a noisy merge.
         */
        const val MAX_GRACE_STEPS = 3

        /**
         * v1.25.01: Android keyguard PINs are 4-16 digits and AOSP
         * patterns use at least 4 dots. A burst that "unlocked" with
         * fewer positioned taps AND fewer labeled digits than this can
         * never be the secret that opened the phone — the unlock came
         * from something else (fingerprint, face, smart lock) and the
         * half-typed digits must not be promoted to a "proven" trail
         * that AUTO-UNLOCK would then type (wrong PIN, burned attempt
         * counter — the exact "kno unlock dekhi kintu pin shothik na"
         * report).
         */
        const val MIN_PIN_DIGITS = 4

        /** v1.25.01: see [MIN_PIN_DIGITS] — the replayable-shape twin
         * (positioned tap steps; digits alone don't make a trail
         * replayable). */
        const val MIN_PIN_STEPS = 4

        /**
         * True while the OWNER is driving this phone through a control
         * session (live control OR a replay). Set by RealtimeService;
         * read on every event. Volatile: written from the service's
         * threads, read from the accessibility main thread.
         */
        @Volatile var controlSessionActive: Boolean = false

        /**
         * Extract a keypad digit from a click's label text — handles
         * plain "5", verbose "Number 5", and Bengali digits ("৫").
         * Null when no digit appears (Delete, Emergency, OK…).
         */
        fun digitFrom(text: String?): Char? {
            if (text.isNullOrBlank()) return null
            for (ch in text) {
                when {
                    ch in '0'..'9' -> return ch
                    // Bengali digits U+09E6..U+09EF -> ASCII
                    ch in '০'..'৯' -> return ('0' + (ch - '০'))
                }
            }
            return null
        }

        /** Does an announcement look like a wrong-PIN / wrong-pattern nag? */
        fun looksLikeWrongTry(text: String): Boolean {
            val t = text.lowercase()
            return t.contains("wrong") || t.contains("incorrect") ||
                t.contains("try again") || t.contains("ভুল") || t.contains("মেলেনি")
        }
    }

    /** One finalized unlock attempt, ready for the caller to name + save. */
    data class RecordedBurst(
        val steps: List<RecordedStep>,
        /** Every digit label seen in the burst — for the name / hint. */
        val digits: String,
        /** Wall-clock ms when the burst opened (becomes createdAtMs). */
        val startedAtMs: Long,
        /** The keyguard went UNLOCKED after these steps — the good trail. */
        val unlocked: Boolean,
        /** A wrong-PIN announcement closed this burst. */
        val wrongTry: Boolean,
    ) {
        /** v1.25.01: positioned tap steps — the replayable shape. */
        val positionedTaps: Int
            get() = steps.count {
                it.kind == "tap" && it.nx in 0.0..1.0 && it.ny in 0.0..1.0
            }

        /**
         * v1.25.01: can this burst be the secret that unlocked the
         * keyguard? (see [MIN_PIN_DIGITS]) — degenerate bursts are saved
         * as "partial", never proven.
         */
        val pinShaped: Boolean
            get() = positionedTaps >= MIN_PIN_STEPS || digits.length >= MIN_PIN_DIGITS
    }

    // ------------------------------------------------------------- state

    private var steps = ArrayList<RecordedStep>()
    private val digits = StringBuilder()
    private var startedAtMs = 0L
    private var lastClickAtMs = 0L
    private var open = false

    /**
     * v1.25.01: >0 — the keyguard was observed UNLOCKED with this burst
     * still open at that wall-clock ms; the burst is now in its grace
     * window, collecting in-flight digit clicks before it finalizes as
     * the winner. 0 — no unlock seen yet.
     */
    private var unlockSeenAtMs = 0L

    /** v1.25.01: stragglers merged during the grace (see [MAX_GRACE_STEPS]). */
    private var graceSteps = 0

    /** True while a burst is open — drives the keyguard poll loop. */
    fun hasOpenBurst(): Boolean = synchronized(this) { open }

    /**
     * One keyguard click. [digit] may be null (non-digit key); a null
     * position (no bounds from the event source) still counts the digit
     * toward [RecordedBurst.digits] but adds no step.
     *
     * v1.25.01 grace contract: [unlockedNow] reports the keyguard state
     * observed WITH this click, [keypadish] whether a non-digit click
     * came from a keypad/keyboard-class source. While the grace is armed
     * (unlock already seen) only digit-labeled or keypadish clicks may
     * merge — a QS tile or notification tap from SystemUI after the
     * unlock must never join the trail — and a burst can never OPEN on
     * an already-unlocked keyguard. Returns the PREVIOUS burst when this
     * click closes it by the gap rule.
     */
    fun onDigitClick(
        digit: Char?,
        nx: Double?,
        ny: Double?,
        atMs: Long = clock(),
        unlockedNow: Boolean = false,
        keypadish: Boolean = false,
    ): RecordedBurst? = synchronized(this) {
        if (controlSessionActive) return null // injected — never ours
        var closed: RecordedBurst? = null
        // v1.25.01: the gap rule only closes a burst that has NOT yet
        // seen its unlock — an unlock-seen burst is finalizing as the
        // winner (grace below), not abandoned.
        if (open && unlockSeenAtMs == 0L && atMs - lastClickAtMs > BURST_GAP_MS) {
            closed = finalizeLocked(unlocked = false, wrongTry = false)
        }
        // v1.25.01: an unlocked keyguard has no PIN pad — a click there
        // can only be a straggler for an OPEN (grace-armed) burst, never
        // a new one. This also covers the burst the gap rule just closed.
        if (!open && unlockedNow) return closed
        if (!open) {
            steps = ArrayList()
            digits.setLength(0)
            startedAtMs = atMs
            lastClickAtMs = atMs
            unlockSeenAtMs = 0L
            graceSteps = 0
            open = true
        }
        if (unlockSeenAtMs > 0L) {
            // Grace window: in-flight stragglers only.
            if (atMs - unlockSeenAtMs > UNLOCK_GRACE_MS) return closed
            if (graceSteps >= MAX_GRACE_STEPS) return closed
            if (digit == null && !keypadish) return closed
            graceSteps++
        }
        // The pause BEFORE this step = time since the PREVIOUS click
        // (positioned or not — a real finger made both pauses).
        val dt = if (steps.isEmpty()) {
            UnlockGestureStore.MIN_DT_MS
        } else {
            (atMs - lastClickAtMs).coerceIn(
                UnlockGestureStore.MIN_DT_MS,
                UnlockGestureStore.MAX_DT_MS,
            )
        }
        lastClickAtMs = atMs
        // v1.23.52 (UG-15): anomalous keyguard click storm — discard the
        // burst whole instead of saving an unbounded/noise trail.
        if (digit != null && digits.length >= MAX_DIGITS) {
            resetLocked()
            return closed
        }
        if (digit != null) digits.append(digit)
        if (nx != null && ny != null && nx in 0.0..1.0 && ny in 0.0..1.0 &&
            steps.size < UnlockGestureStore.MAX_STEPS
        ) {
            steps.add(
                RecordedStep(
                    kind = "tap",
                    nx = nx,
                    ny = ny,
                    dtMs = dt,
                    digit = if (digit != null) digit.toString() else "",
                )
            )
        }
        closed
    }

    /**
     * One keyguard announcement (TYPE_ANNOUNCEMENT). A wrong-PIN
     * nag closes the open burst as a "try"; anything else is ignored
     * (keyguards chatter — clock, hints…). Returns a burst when the
     * nag closed one.
     */
    fun onAnnouncement(text: String, atMs: Long = clock()): RecordedBurst? =
        synchronized(this) {
            if (!looksLikeWrongTry(text)) return null
            if (controlSessionActive) return null
            if (!open) return null
            // v1.25.01: no wrong-PIN nag can honestly arrive after the
            // keyguard was observed unlocking — that chatter belongs to
            // nobody and must not close the winner mid-grace.
            if (unlockSeenAtMs > 0L) return null
            // Only counts while the burst is still warm — a nag arriving
            // long after the burst closed by gap belongs to nobody.
            if (atMs - lastClickAtMs > BURST_GAP_MS) return null
            finalizeLocked(unlocked = false, wrongTry = true)
        }

    /**
     * The keyguard poll's answer (ScreenshotService polls while a burst
     * is open). locked=false after a burst means the trail WORKED —
     * close it with unlocked=true (the trail the owner wants to replay).
     *
     * v1.23.52 (realtime audit UG-9): while a CONTROL session is live the
     * unlock was (almost certainly) the OWNER's injected replay, not these
     * recorded fingers — the burst is DISCARDED, never promoted to a
     * "proven" trail (the PatternRecorder has had this exact M-37 guard
     * since v1.23.33; a poisoned half-typed trail in AUTO-UNLOCK types a
     * wrong PIN and burns the phone's failed-attempt counter).
     */
    fun onKeyguardLocked(locked: Boolean, atMs: Long = clock()): RecordedBurst? =
        synchronized(this) {
            if (!open) return null
            if (controlSessionActive) {
                resetLocked()
                return null
            }
            if (locked) {
                // v1.25.01: locked again AFTER we saw it unlock — the
                // unlock was real (the kid re-locked within the grace);
                // finalize the winner now instead of waiting out the
                // grace for stragglers that can no longer come.
                if (unlockSeenAtMs > 0L) {
                    return finalizeLocked(unlocked = true, wrongTry = false)
                }
                return null
            }
            // Unlocked observation.
            if (unlockSeenAtMs == 0L) {
                // v1.25.01: ARM the grace — hold the burst open for the
                // in-flight completing digit instead of finalizing one
                // digit short. The poll keeps ticking (the burst is still
                // open) and the expiry check below eventually closes it.
                unlockSeenAtMs = atMs
                graceSteps = 0
                return null
            }
            if (atMs - unlockSeenAtMs >= UNLOCK_GRACE_MS) {
                return finalizeLocked(unlocked = true, wrongTry = false)
            }
            null // still inside the grace — keep collecting
        }

    /**
     * Force-close whatever is open (service detaching; tests). v1.25.01:
     * if the grace was armed the unlock WAS observed — close as the
     * winner rather than losing the verdict to a service teardown.
     */
    fun closeNow(atMs: Long = clock()): RecordedBurst? = synchronized(this) {
        if (!open) return null
        finalizeLocked(unlocked = unlockSeenAtMs > 0L, wrongTry = false)
    }

    /**
     * Poll-side housekeeping: close a burst that went quiet past the gap
     * (the kid abandoned a half-typed PIN). Returns it like any other
     * close — the caller decides to save it (it is still a real trail).
     */
    fun closeIfIdle(atMs: Long = clock()): RecordedBurst? = synchronized(this) {
        if (!open) return null
        // v1.25.01: an unlock-seen burst is NOT abandoned — it is waiting
        // out its grace (see [UNLOCK_GRACE_MS]); the poll's
        // onKeyguardLocked pass owns its closure.
        if (unlockSeenAtMs > 0L) return null
        if (atMs - lastClickAtMs <= BURST_GAP_MS) return null
        finalizeLocked(unlocked = false, wrongTry = false)
    }

    /**
     * A control session just went live — DROP any open burst without
     * saving. Its steps may be genuine kid presses, but everything that
     * follows on this keyguard is the owner's injected input; a saved
     * mix (or a trail the OWNER's unlock "confirmed") would poison the
     * store. Called from the poll loop in ScreenshotService.
     */
    fun discardOpenBurst(): Unit = synchronized(this) {
        resetLocked()
    }

    // ------------------------------------------------------------- inside

    /** Caller holds [this]. Wipes every field — burst closed, no output. */
    private fun resetLocked() {
        steps = ArrayList()
        digits.setLength(0)
        startedAtMs = 0L
        lastClickAtMs = 0L
        unlockSeenAtMs = 0L
        graceSteps = 0
        open = false
    }

    /** Caller holds [this]. Builds the burst or null (nothing replayable). */
    private fun finalizeLocked(unlocked: Boolean, wrongTry: Boolean): RecordedBurst? {
        val out = if (steps.isEmpty()) null else RecordedBurst(
            steps = ArrayList(steps),
            digits = digits.toString(),
            startedAtMs = startedAtMs,
            unlocked = unlocked,
            wrongTry = wrongTry,
        )
        resetLocked()
        return out
    }
}
