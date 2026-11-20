package com.signal.receiver.unlock

import com.signal.receiver.ui.control.RecordedStep
import com.signal.receiver.ui.control.UnlockGestureStore
import kotlin.math.hypot

/**
 * v1.23.29 KID-SIDE PATTERN RECORDER — the pattern-lock half of the unlock
 * recorder. The PIN recorder (v1.23.27) reads the keyguard PIN pad's
 * per-digit TYPE_VIEW_CLICKED events; the PATTERN pad is one silent custom
 * view with no buttons, so that channel carries nothing. But the AOSP
 * LockPatternView (verified against the android-10.0.0_r41 source) leaks
 * the draw through its own accessibility surface:
 *
 *  - The view is an [android.view.accessibility.AccessibilityNodeProvider]
 *    host (ExploreByTouchHelper, set unconditionally in the constructor):
 *    while a finger is DOWN the 9 dots exist as virtual child nodes, each
 *    carrying its REAL hit-rect bounds and its number ("Cell 5…").
 *  - `isClickable(virtualViewId)` is `!mPatternDrawLookup[row][col]` — a
 *    dot's node carries ACTION_CLICK only while it is NOT yet part of the
 *    pattern. Every dot the finger picks up DROPS its click action.
 *  - `notifyCellAdded()` calls `invalidateRoot()`, which SENDS a
 *    TYPE_WINDOW_CONTENT_CHANGED for the host — one per dot added, in draw
 *    order (ACTION_DOWN adds the first dot, each drag segment adds more,
 *    and AOSP auto-adds any intermediate dot the stroke passes through —
 *    exactly the sequence the keyguard will demand on replay).
 *
 * So the capture: snapshot the pad's virtual children, diff the
 * clickable-set, and each single new non-clickable dot is the next cell of
 * the pattern. The output is the SAME shape the owner records by hand in
 * DRAW mode — one "path" step through the dot centers — so the existing
 * replay / pull / PULL UNLOCK machinery works unchanged.
 *
 * HONESTY RULES (a wrong replay costs a real failed-attempt on the kid's
 * phone, and this app never guesses):
 *  - A snapshot that shows THREE OR MORE newly-used dots means we missed
 *    too much and the ORDER within it is unknowable — the burst is
 *    POISONED (observed, never replayed). Same for joining a draw already
 *    in progress (first snapshot already has 2+ used dots).
 *  - v1.23.86 (the pattern auto-unlock round): a snapshot with EXACTLY
 *    TWO newly-used dots is now RECOVERABLE when the previous drawn cell
 *    exists — AOSP's own fill-in-gap rule (verified in the same
 *    android-10.0.0_r41 source as everything else here) adds a straight
 *    line's intermediate dots BEFORE its endpoint, in that order. So when
 *    one of the two flips is an intermediate on the straight line from
 *    the last drawn cell to the other, the order is DETERMINED: the
 *    intermediate first, the endpoint second. This is the common fast
 *    straight-line draw (a quick 1→3 flick whose two add events coalesced
 *    into one a11y batch) — previously EVERY such burst poisoned, a fast
 *    drawer left almost no pattern trail in the store, and AUTO-UNLOCK
 *    had nothing to replay ("pattern lock khola jay na"). Two flips with
 *    NO straight-line reading still poison (the order really is
 *    unknowable — honest).
 *  - A pattern needs >= 4 cells (Android's own minimum) and every cell's
 *    position; anything less is kept as evidence but builds no step.
 *  - While [UnlockRecorder.controlSessionActive] the recorder discards:
 *    the owner's own replayed pattern stroke would re-record itself.
 *
 * REPLAY GEOMETRY — the detour rule. AOSP auto-adds a dot when the
 * stroke lands in its hit band: getRowHit/getColumnHit (verified in
 * android-10.0.0_r41) accept a coordinate within mHitFactor (0.6) of
 * a cell — a band ±0.3 cells wide around each center line, boundaries
 * inclusive, per axis (a hit needs BOTH axes). On the stock pad the
 * fill-in-gap heuristic adds the intermediate even when the stroke
 * only REACHES the far cell, so straight-line skips come from maker
 * pads; either way the replay must respect the band model. When
 * consecutive drawn cells have an intermediate dot that is NOT in the
 * sequence (the finger curved around it), the replay polyline must
 * curve too — one via-point off the skipped dot's center, on the side
 * and at a depth that clears EVERY dot's hit band (a naive fixed
 * offset lands on the next dot's band and types a different pattern);
 * no clear candidate means no replay (evidence kept, honest). Prefix
 * dots are safe to cross (their hit test is a no-op once used).
 *
 * Pure Kotlin, injectable clock, no Android imports — JVM-testable.
 */
class PatternRecorder(
    private val clock: () -> Long = System::currentTimeMillis,
) {

    companion object {
        /** Same burst model as the PIN recorder: 4 s of quiet closes. */
        const val BURST_GAP_MS = 4_000L

        /** Android's own minimum pattern length; shorter decodes are junk. */
        const val MIN_CELLS = 4

        /** The pad has exactly 9 dots. */
        const val MAX_CELLS = 9

        /**
         * Detour via-point preference, in units of the pad's WIDEST axis
         * span (a physically square pad maps wider in normalized X on a
         * portrait screen). [DETOUR_DEPTH_LADDER] walks down from here
         * toward the inter-row mid-gap when the roomier side is blocked;
         * every candidate is verified against every dot's hit band.
         */
        const val DETOUR_CELL_MULT = 0.85

        /**
         * AOSP's hit band, verified in android-10.0.0_r41
         * LockPatternView: getRowHit/getColumnHit accept a coordinate
         * within mHitFactor (0.6) of a cell — a band this many cells
         * either side of each center line, boundaries INCLUSIVE, sized
         * per axis in that axis's own cell span. A replay via-point must
         * sit strictly outside it for EVERY dot, on at least one axis.
         */
        const val HIT_HALF_CELLS = 0.30

        /** Fallback cell size (normalized) when positions are too few. */
        const val FALLBACK_CELL = 0.18

        /** Both sides of the skipped dot, roomier-first preference. */
        private val DETOUR_SIGNS = intArrayOf(1, -1)

        /** Detour depths tried per side, deepest first. */
        private val DETOUR_DEPTH_LADDER = doubleArrayOf(
            DETOUR_CELL_MULT, 0.70, 0.55, 0.45,
        )

        /**
         * v1.23.86 (the pattern auto-unlock round): decode a TWO-flip
         * burst using AOSP's fill-in-gap rule. When the previous drawn
         * cell [prev] exists and one flip is a straight-line intermediate
         * between [prev] and the other, AOSP added the intermediate FIRST
         * — the order is determined, not guessed. Returns the two cells in
         * draw order, or null when no straight-line reading exists (the
         * caller poisons honestly — the order really is unknowable).
         */
        fun recoverTwoFlip(
            prev: Int?,
            a: Int,
            b: Int,
            drawnPrefix: Set<Int>,
        ): Pair<Int, Int>? {
            if (prev == null) return null
            // a sits on the straight line prev->b (and is not yet drawn):
            // AOSP added a while the stroke traveled prev->b, then b.
            if (a in skippedIntermediates(prev, b, drawnPrefix)) return a to b
            // Symmetric: b is the intermediate on prev->a.
            if (b in skippedIntermediates(prev, a, drawnPrefix)) return b to a
            return null
        }

        /**
         * Extract a dot number (1..9) from a virtual child's text — the
         * AOSP string is "Cell %d added to pattern" (localized; Bengali
         * digits included). The full digit run is parsed, so "Cell 12"
         * rejects, and 0 rejects (dots are 1-based).
         */
        fun cellFromText(text: String?): Int? {
            if (text.isNullOrBlank()) return null
            var i = 0
            while (i < text.length) {
                val d = digitAt(text, i)
                if (d >= 0) {
                    var v = 0
                    var j = i
                    while (j < text.length) {
                        val dj = digitAt(text, j)
                        if (dj < 0) break
                        v = v * 10 + dj
                        if (v > 99) return null
                        j++
                    }
                    return if (v in 1..9) v else null
                }
                i++
            }
            return null
        }

        private fun digitAt(s: String, i: Int): Int {
            val c = s[i]
            return when {
                c in '0'..'9' -> c - '0'
                c in '০'..'৯' -> c - '০'
                else -> -1
            }
        }

        /**
         * Assign dot numbers 1..9 (row-major, top-left origin — the AOSP
         * virtual id convention) from POSITIONS alone, for pads whose text
         * does not parse (any locale). Only defined for exactly 9 dots:
         * sort by y into 3 rows, each row by x. Returns 0 for dots it
         * could not number.
         */
        fun gridNumbers(dots: List<RawDot>): List<Int> {
            if (dots.size != 9) return dots.map { 0 }
            val byY = dots.indices.sortedBy { dots[it].ny }
            val out = IntArray(dots.size)
            for (r in 0..2) {
                val row = byY.subList(r * 3, r * 3 + 3).sortedBy { dots[it].nx }
                for (c in 0..2) out[row[c]] = r * 3 + c + 1
            }
            return out.toList()
        }

        /** Adjacent-center distance of the observed pad (normalized). */
        fun cellSize(positions: Map<Int, Pair<Double, Double>>): Double {
            if (positions.size < 2) return FALLBACK_CELL
            var min = Double.MAX_VALUE
            val keys = positions.keys.toList()
            for (i in keys.indices) for (j in i + 1 until keys.size) {
                val a = positions[keys[i]]!!
                val b = positions[keys[j]]!!
                min = minOf(min, hypot(b.first - a.first, b.second - a.second))
            }
            return if (min.isFinite() && min > 0.01) min else FALLBACK_CELL
        }

        /**
         * Dots strictly between [a] and [b] on a shared row / column /
         * diagonal that are NOT in [drawnPrefix] (crossing an
         * already-drawn dot is a harmless no-op on AOSP — its hit test
         * ignores used cells). At most one exists on a 3x3.
         */
        fun skippedIntermediates(a: Int, b: Int, drawnPrefix: Set<Int>): List<Int> {
            val ra = (a - 1) / 3; val ca = (a - 1) % 3
            val rb = (b - 1) / 3; val cb = (b - 1) % 3
            val out = ArrayList<Int>(1)
            val dr = rb - ra; val dc = cb - ca
            val straight = (ra == rb && ca != cb) || (ca == cb && ra != rb) ||
                (kotlin.math.abs(dr) == kotlin.math.abs(dc) && dr != 0)
            if (straight) {
                val steps = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc))
                for (s in 1 until steps) {
                    val rr = ra + dr * s / steps
                    val cc = ca + dc * s / steps
                    val n = rr * 3 + cc + 1
                    if (n != a && n != b && n !in drawnPrefix) out.add(n)
                }
            }
            return out
        }

        /**
         * Adjacent-center span per axis (normalized). Real screens are
         * portrait: a physically square pad maps to cellX > cellY, and
         * AOSP sizes each axis's hit band in that axis's own span — so
         * both are measured. Same-row pairs give cellX, same-column
         * pairs cellY; missing axes fall back conservatively.
         */
        fun axisCellSpans(positions: Map<Int, Pair<Double, Double>>): Pair<Double, Double> {
            if (positions.size < 2) return FALLBACK_CELL to FALLBACK_CELL
            var minDx = Double.MAX_VALUE
            var minDy = Double.MAX_VALUE
            val keys = positions.keys.toList()
            for (i in keys.indices) for (j in i + 1 until keys.size) {
                val p = positions[keys[i]]!!
                val q = positions[keys[j]]!!
                val dx = kotlin.math.abs(q.first - p.first)
                val dy = kotlin.math.abs(q.second - p.second)
                if (dx > 1e-6 && dy <= dx * 0.45) minDx = minOf(minDx, dx) // same row
                if (dy > 1e-6 && dx <= dy * 0.45) minDy = minOf(minDy, dy) // same column
            }
            val x = if (minDx.isFinite() && minDx > 0.01) minDx else FALLBACK_CELL
            val y = if (minDy.isFinite() && minDy > 0.01) minDy else x
            return x to y
        }

        /**
         * The via-point that steers the replay polyline around skipped
         * dot [c]. The first cut placed it blindly at +0.85 cells
         * perpendicular — which can land inside the NEXT dot's hit band
         * (a detour around 2 dropping onto 5) and make the replay type a
         * different pattern. This one tries BOTH sides at descending
         * depths (in widest-axis units, clamped on-screen) and keeps the
         * candidate with the best worst-case band clearance against
         * EVERY dot — deeper wins ties, the roomier side naturally wins
         * because its clearance is larger. Null when nothing clears
         * every band: the caller then refuses to replay at all.
         */
        fun detourPoint(
            a: Pair<Double, Double>,
            b: Pair<Double, Double>,
            c: Pair<Double, Double>,
            cellX: Double,
            cellY: Double,
            all: List<Pair<Double, Double>>,
        ): Pair<Double, Double>? {
            val dx = b.first - a.first
            val dy = b.second - a.second
            val len = hypot(dx, dy)
            var px = 0.0
            var py = 1.0
            if (len >= 1e-9) { px = -dy / len; py = dx / len }
            val hx = HIT_HALF_CELLS * cellX
            val hy = HIT_HALF_CELLS * cellY
            val widest = maxOf(cellX, cellY)
            var best: Pair<Double, Double>? = null
            var bestScore = -Double.MAX_VALUE
            var bestDepth = -1.0
            for (sign in DETOUR_SIGNS) {
                for (f in DETOUR_DEPTH_LADDER) {
                    val t = sign * f * widest
                    val v = (
                        (c.first + px * t).coerceIn(0.02, 0.98)
                    ) to (
                        (c.second + py * t).coerceIn(0.02, 0.98)
                    )
                    var score = Double.MAX_VALUE
                    for (d in all) {
                        val cx = kotlin.math.abs(v.first - d.first) - hx
                        val cy = kotlin.math.abs(v.second - d.second) - hy
                        // safe against this dot iff EITHER axis sits outside its band
                        val clear = maxOf(cx, cy)
                        if (clear < score) score = clear
                    }
                    val depth = kotlin.math.abs(t)
                    if (score > bestScore + 1e-12 ||
                        (score > bestScore - 1e-12 && depth > bestDepth + 1e-12)
                    ) {
                        bestScore = score
                        bestDepth = depth
                        best = v
                    }
                }
            }
            return if (bestScore > 0.0) best else null
        }

        /**
         * Build the replayable path step from a captured sequence: the
         * polyline through the dot centers in draw order, curving around
         * every skipped intermediate. Null when anything needed is missing
         * — the caller then keeps the evidence but saves no replay.
         */
        fun buildPathStep(
            cells: List<Int>,
            positions: Map<Int, Pair<Double, Double>>,
            durationMs: Long,
            dtMs: Long,
        ): RecordedStep? {
            if (cells.size !in MIN_CELLS..MAX_CELLS) return null
            if (cells.toSet().size != cells.size) return null
            if (cells.any { it !in positions }) return null
            val (cellX, cellY) = axisCellSpans(positions)
            val everyDot = positions.values.toList()
            val pts = ArrayList<Pair<Double, Double>>(cells.size + 2)
            pts.add(positions[cells.first()]!!)
            val drawn = HashSet<Int>()
            drawn.add(cells.first())
            for (i in 1 until cells.size) {
                val a = cells[i - 1]
                val b = cells[i]
                for (c in skippedIntermediates(a, b, drawn)) {
                    val cp = positions[c] ?: return null
                    pts.add(
                        detourPoint(positions[a]!!, positions[b]!!, cp, cellX, cellY, everyDot)
                            ?: return null,
                    )
                }
                pts.add(positions[b]!!)
                drawn.add(b)
            }
            if (pts.size < 2) return null
            return RecordedStep(
                kind = "path",
                points = pts,
                durMs = durationMs.coerceIn(400L, 3_000L),
                dtMs = dtMs.coerceIn(UnlockGestureStore.MIN_DT_MS, UnlockGestureStore.MAX_DT_MS),
            )
        }
    }

    /** One observed pad dot in a snapshot (the service fills it from the tree). */
    data class RawDot(
        /** The node's text/contentDescription (localized "Cell N…"). */
        val text: String?,
        /** ACTION_CLICK present — AOSP: only while NOT yet part of the pattern. */
        val clickable: Boolean,
        /** Hit-rect center, normalized 0..1. */
        val nx: Double,
        val ny: Double,
    )

    /** One finalized pattern attempt. [step] is null when not replayable. */
    data class RecordedPattern(
        /** The captured draw order ("1", "5", "8"…). */
        val cells: List<Int>,
        /** The replay stroke, or null (observed only). */
        val step: RecordedStep?,
        val startedAtMs: Long,
        val unlocked: Boolean,
        val wrongTry: Boolean,
        val sawPattern: Boolean,
    )

    // ------------------------------------------------------------- state

    private var open = false
    private var sawPattern = false
    private var poisoned = false
    private var firstObservation = false
    private var startedAtMs = 0L
    private var lastActivityAtMs = 0L
    private var firstCellAtMs = 0L
    private var lastCellAtMs = 0L

    /** Draw-ordered used dots -> their positions. */
    private val usedCells = LinkedHashMap<Int, Pair<Double, Double>>()

    /** Last-seen position of every identified dot (all 9 when visible). */
    private val positions = HashMap<Int, Pair<Double, Double>>()

    /** The used-set the previous snapshot saw. */
    private var prevUsed: Set<Int> = emptySet()

    fun hasOpenBurst(): Boolean = synchronized(this) { open }

    /**
     * One pad snapshot. [lockedNow] gates the mid-draw clear signal (a
     * used dot turning clickable again while the keyguard still holds =
     * the attempt was wiped — and since the pad only wipes on the NEXT
     * attempt's first press, the same snapshot is the new attempt's first
     * observation: the closed burst and the fresh one are seeded atomically
     * here, or the second attempt would join itself mid-draw and poison).
     * Returns the finalized pattern when this snapshot closed a burst
     * (null otherwise — the new burst, if any, stays open).
     */
    fun onSnapshot(
        dots: List<RawDot>,
        lockedNow: Boolean,
        atMs: Long = clock(),
    ): RecordedPattern? = synchronized(this) {
        if (UnlockRecorder.controlSessionActive) {
            resetLocked()
            return null
        }
        if (dots.isEmpty()) return null
        if (!open) {
            open = true
            sawPattern = true
            firstObservation = true
            startedAtMs = atMs
            lastActivityAtMs = atMs
            firstCellAtMs = 0L
            lastCellAtMs = 0L
            usedCells.clear()
            positions.clear()
            prevUsed = emptySet()
            poisoned = false
        }
        lastActivityAtMs = atMs

        val ids = identify(dots)
        if (ids == null) {
            poisoned = true
            return null
        }
        for (i in dots.indices) positions[ids[i]] = dots[i].nx to dots[i].ny
        val used = HashSet<Int>()
        for (i in dots.indices) if (!dots[i].clickable) used.add(ids[i])

        var closedOut: RecordedPattern? = null
        if (lockedNow && usedCells.isNotEmpty() && prevUsed.any { it !in used }) {
            // The pad wiped itself while the keyguard still holds — a
            // cleared (wrong / too-short) attempt. Close it, and this very
            // snapshot (the new attempt's first state) reopens the burst.
            closedOut = finalizeLocked(unlocked = false, wrongTry = true)
            open = true
            sawPattern = true
            firstObservation = true
            startedAtMs = atMs
            lastActivityAtMs = atMs
            for (i in dots.indices) positions[ids[i]] = dots[i].nx to dots[i].ny
        }

        if (firstObservation) {
            firstObservation = false
            when {
                used.size == 1 -> {
                    // The first dot's own add event (AOSP adds on DOWN):
                    // exactly one used dot = we saw the draw from the start.
                    val n = used.first()
                    usedCells[n] = positions[n]!!
                    firstCellAtMs = atMs
                    lastCellAtMs = atMs
                }
                used.size >= 2 -> poisoned = true // joined mid-draw: order lost
                // 0 used: clean baseline before the first dot.
            }
        } else {
            val newFlips = used.filter { it !in prevUsed }
            when {
                newFlips.size == 1 -> {
                    val n = newFlips.first()
                    if (usedCells.containsKey(n)) {
                        poisoned = true // impossible re-flip: tree lied
                    } else {
                        usedCells[n] = positions[n]!!
                        if (firstCellAtMs == 0L) firstCellAtMs = atMs
                        lastCellAtMs = atMs
                    }
                }
                // v1.23.86: TWO flips are decodable when AOSP's auto-add
                // rule fixes their order off the previous drawn cell (see
                // [recoverTwoFlip]) — the fast straight-line draw that used
                // to poison every quick pattern. Both cells share this
                // snapshot's timestamp (the sub-tick order is exactly what
                // the rule recovers; the span stays ticker-granular).
                newFlips.size == 2 -> {
                    val pair = recoverTwoFlip(
                        prev = usedCells.keys.lastOrNull(),
                        a = newFlips[0],
                        b = newFlips[1],
                        drawnPrefix = usedCells.keys,
                    )
                    if (pair == null) {
                        poisoned = true // no straight-line reading: order lost
                    } else {
                        usedCells[pair.first] = positions[pair.first]!!
                        usedCells[pair.second] = positions[pair.second]!!
                        lastCellAtMs = atMs
                    }
                }
                newFlips.size >= 3 -> poisoned = true // missed events: order lost
            }
        }
        prevUsed = used
        closedOut
    }

    /** A keyguard announcement — the wrong-pattern nag closes the burst. */
    fun onAnnouncement(text: String, atMs: Long = clock()): RecordedPattern? =
        synchronized(this) {
            if (!UnlockRecorder.looksLikeWrongTry(text)) return null
            if (UnlockRecorder.controlSessionActive) return null
            if (!open) return null
            if (atMs - lastActivityAtMs > BURST_GAP_MS) return null
            finalizeLocked(unlocked = false, wrongTry = true)
        }

    /** The keyguard poll's answer: locked=false after a burst = it worked. */
    fun onKeyguardLocked(locked: Boolean, atMs: Long = clock()): RecordedPattern? =
        synchronized(this) {
            if (!open) return null
            if (locked) return null
            if (UnlockRecorder.controlSessionActive) {
                resetLocked()
                return null
            }
            finalizeLocked(unlocked = true, wrongTry = false)
        }

    /** Force-close whatever is open (service detaching; tests). */
    fun closeNow(atMs: Long = clock()): RecordedPattern? = synchronized(this) {
        if (!open) return null
        finalizeLocked(unlocked = false, wrongTry = false)
    }

    /** Close a burst gone quiet past the gap (abandoned draw). */
    fun closeIfIdle(atMs: Long = clock()): RecordedPattern? = synchronized(this) {
        if (!open) return null
        if (atMs - lastActivityAtMs <= BURST_GAP_MS) return null
        finalizeLocked(unlocked = false, wrongTry = false)
    }

    /** A control session went live — drop everything without saving. */
    fun discardOpenBurst(): Unit = synchronized(this) { resetLocked() }

    // ------------------------------------------------------------- inside

    /**
     * Identify every dot: unique valid text numbers win; a 9-dot snapshot
     * falls back to grid positions. Null when any dot stays unidentified
     * (its flips could not be tracked honestly).
     */
    private fun identify(dots: List<RawDot>): List<Int>? {
        val textIds = dots.map { cellFromText(it.text) }
        val counts = HashMap<Int, Int>()
        textIds.filterNotNull().forEach { counts[it] = (counts[it] ?: 0) + 1 }
        val allText = dots.indices.all { i ->
            textIds[i] != null && counts[textIds[i]!!] == 1
        }
        if (allText) return textIds.map { it!! }
        if (dots.size == 9) {
            val grid = gridNumbers(dots)
            val out = IntArray(dots.size)
            val seen = HashSet<Int>()
            for (i in dots.indices) {
                val t = textIds[i]
                val v = if (t != null && counts[t] == 1) t else grid[i]
                if (v == 0 || !seen.add(v)) return null
                out[i] = v
            }
            return out.toList()
        }
        return null
    }

    /** Caller holds [this]. */
    private fun finalizeLocked(unlocked: Boolean, wrongTry: Boolean): RecordedPattern? {
        val cells = ArrayList(usedCells.keys)
        val step = if (!poisoned && sawPattern && cells.size in MIN_CELLS..MAX_CELLS) {
            val span = if (lastCellAtMs > firstCellAtMs) lastCellAtMs - firstCellAtMs else 400L
            buildPathStep(
                cells = cells,
                positions = HashMap(positions),
                durationMs = span + 250L,
                dtMs = (firstCellAtMs - startedAtMs).coerceAtLeast(0L) + 200L,
            )
        } else null
        val out = RecordedPattern(
            cells = cells,
            step = step,
            startedAtMs = startedAtMs,
            unlocked = unlocked,
            wrongTry = wrongTry,
            sawPattern = sawPattern,
        )
        resetLocked()
        return out
    }

    private fun resetLocked() {
        open = false
        sawPattern = false
        poisoned = false
        firstObservation = false
        startedAtMs = 0L
        lastActivityAtMs = 0L
        firstCellAtMs = 0L
        lastCellAtMs = 0L
        usedCells.clear()
        positions.clear()
        prevUsed = emptySet()
    }
}
