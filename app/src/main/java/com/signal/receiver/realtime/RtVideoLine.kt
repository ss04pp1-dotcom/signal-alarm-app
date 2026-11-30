package com.signal.receiver.realtime

/**
 * =============================================================================
 * v1.25.05 (round-9, the "control er fps eto kom kno" round): the honest
 * steady-state "Live video: W × H @ fps" line.
 * =============================================================================
 *
 * FIELD FACTS (owner 2026-11-30): "Control er fps eto kom kno" — the fps
 * under the live video on the CONTROL screen reads far lower than the
 * motion actually shown. Three truths explain a genuinely low number, and
 * the line itself was adding a FOURTH, artificial one:
 *
 *  (1) CAMERA MODE CAP — the kid side deliberately captures the LARGEST
 *      full-FOV mode (the v1.22.2 "full room" era; the fast 24-30 fps
 *      modes are CENTER CROPS that hide 30-40% of the room). On the
 *      field-reported kid phone those big modes list ~15 fps max and the
 *      8 MP native readout ~7-10 — the fps is CLAMPED to the mode's
 *      hardware max, so ~14-15 (wide view ON: ~7-10) is the honest
 *      ceiling on THAT phone, not a bug.
 *
 *  (2) MAINTAIN_FRAMERATE (v1.20.1) — a weak link sheds PIXELS, not
 *      frames, so network dips soften the picture rather than cut the
 *      fps; a low fps is therefore rarely the network.
 *
 *  (3) REBUILD RAMP (round-7) — after every LIVE AUDIO broadcast ends,
 *      the whole video session rebuilds, and the first decoded seconds
 *      of EVERY rebuild ride the encoder's ramp-up (bandwidth estimate
 *      still climbing from the floor).
 *
 *  (4) THE ARTIFICIAL ONE — THIS round's fix. The line used to report
 *      ONCE, on the FIRST stats read after the FIRST decoded frame —
 *      i.e. sampled in the worst possible second (the ramp-up window,
 *      when inbound framesPerSecond still reads single digits) — and
 *      then latch forever. An owner watching a steady 15 fps stream
 *      could read "@ 4 fps" for the whole session. The line was built
 *      (v1.22.2) to make the capture VERIFIABLE in the field; a
 *      ramp-frozen number defeats its whole purpose.
 *
 * THE FIX: keep sampling after the first report (see
 * [RealtimeClient.startVideoFormatReport]) — MAX_REFRESHES re-reads, one
 * every 10 s, moving the line only when the rounded truth moves, so it
 * CONVERGES on the steady state instead of freezing in the ramp. A later
 * dip is reported as honestly as the climb (the netinfo line beside it
 * names the side); after the refresh window the line rests at the
 * settled value.
 *
 * Pure JVM on purpose (the RtDcOpenDecision idiom): no Android objects,
 * Locale-free rounding ([Math.round] keeps Western digits on Bengali
 * locales — "%.0f".format would print Bengali digits), trivially testable.
 * =============================================================================
 */
object RtVideoLine {

    /** v1.25.05: refresh re-reads after the first report — one every 10 s,
     * stopping after this many (the ramp converges well inside ~60 s; the
     * line then rests — a diagnostics path must not tick forever). */
    const val MAX_REFRESHES = 5

    /** The owner-facing line: "Live video: 2048 × 1536 @ 14 fps". The fps
     * part is omitted when stats cannot read it yet (fps <= 0) — the size
     * alone is still honest news. Null never happens for w/h > 0 callers;
     * the guard mirrors [key] for symmetry. */
    fun line(w: Int, h: Int, fps: Double): String {
        val b = StringBuilder("Live video: ").append(w).append(" × ").append(h)
        val rounded = key(w, h, fps)
        if (rounded != null && rounded.third >= 0) {
            b.append(" @ ").append(rounded.third).append(" fps")
        }
        return b.toString()
    }

    /** The change-detection key: rounded size + rounded fps (-1 while
     * unreadable), or null for an invalid read (w/h <= 0) — the caller
     * skips nulls entirely. Rounding is Locale-free on purpose (see class
     * header): Math.round, never a locale-following format. */
    fun key(w: Int, h: Int, fps: Double): Triple<Int, Int, Int>? {
        if (w <= 0 || h <= 0) return null
        val f = if (fps > 0.0) Math.round(fps).toInt() else -1
        return Triple(w, h, f)
    }
}
