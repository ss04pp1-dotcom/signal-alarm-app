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
    )

    // ------------------------------------------------------------- state

    private var steps = ArrayList<RecordedStep>()
    private val digits = StringBuilder()
    private var startedAtMs = 0L
    private var lastClickAtMs = 0L
    private var open = false

    /** True while a burst is open — drives the keyguard poll loop. */
    fun hasOpenBurst(): Boolean = synchronized(this) { open }

    /**
     * One keyguard click. [digit] may be null (non-digit key); a null
     * position (no bounds from the event source) still counts the digit
     * toward [RecordedBurst.digits] but adds no step. Returns the
     * PREVIOUS burst when this click closes it by the gap rule.
     */
    fun onDigitClick(
        digit: Char?,
        nx: Double?,
        ny: Double?,
        atMs: Long = clock(),
    ): RecordedBurst? = synchronized(this) {
        if (controlSessionActive) return null // injected — never ours
        var closed: RecordedBurst? = null
        if (open && atMs - lastClickAtMs > BURST_GAP_MS) {
            closed = finalizeLocked(unlocked = false, wrongTry = false)
        }
        if (!open) {
            steps = ArrayList()
            digits.setLength(0)
            startedAtMs = atMs
            lastClickAtMs = atMs
            open = true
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
            steps = ArrayList()
            digits.setLength(0)
            startedAtMs = 0L
            lastClickAtMs = 0L
            open = false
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
            if (locked) return null
            if (controlSessionActive) {
                steps = ArrayList()
                digits.setLength(0)
                startedAtMs = 0L
                lastClickAtMs = 0L
                open = false
                return null
            }
            finalizeLocked(unlocked = true, wrongTry = false)
        }

    /** Force-close whatever is open (service detaching; tests). */
    fun closeNow(atMs: Long = clock()): RecordedBurst? = synchronized(this) {
        if (!open) return null
        finalizeLocked(unlocked = false, wrongTry = false)
    }

    /**
     * Poll-side housekeeping: close a burst that went quiet past the gap
     * (the kid abandoned a half-typed PIN). Returns it like any other
     * close — the caller decides to save it (it is still a real trail).
     */
    fun closeIfIdle(atMs: Long = clock()): RecordedBurst? = synchronized(this) {
        if (!open) return null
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
        steps = ArrayList()
        digits.setLength(0)
        startedAtMs = 0L
        lastClickAtMs = 0L
        open = false
    }

    // ------------------------------------------------------------- inside

    /** Caller holds [this]. Builds the burst or null (nothing replayable). */
    private fun finalizeLocked(unlocked: Boolean, wrongTry: Boolean): RecordedBurst? {
        val out = if (steps.isEmpty()) null else RecordedBurst(
            steps = ArrayList(steps),
            digits = digits.toString(),
            startedAtMs = startedAtMs,
            unlocked = unlocked,
            wrongTry = wrongTry,
        )
        steps = ArrayList()
        digits.setLength(0)
        startedAtMs = 0L
        lastClickAtMs = 0L
        open = false
        return out
    }
}
