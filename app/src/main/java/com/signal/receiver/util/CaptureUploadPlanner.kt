package com.signal.receiver.util

/**
 * v1.23.65 (captures-faster round 2) — THE PURE CAPTURE-UPLOAD LADDER
 * DECISION, shared by ScreenshotService's screenshot lane and
 * CameraService's photo lane so the two can never drift apart again.
 *
 * THE FIELD SHAPE (the owner's 2026-11-16 screenshot, taken on v1.23.64):
 * the kid phone's channel line read "WEAK — 90 stalls, 622 bridge
 * rescues, 65 channel restarts, last stall 1 min ago", and the snapshot
 * toast said "Both photos received" — MINUTES after the tap. v1.23.64's
 * fast lane went into the SCREENSHOT path only; the photo path still ran
 * the old 2 x 45 s direct attempts with no stall detection, so every
 * photo burned ~91 s on a channel the phone itself had just proven dead,
 * twice (front + back are sequential), before the bridge rescued it.
 *
 * THE DECISION this object owns, given the AGE of the last detected
 * direct-channel stall (BridgeTelemetry.millisSinceLastStall):
 *
 *  - [Mode.DIRECT_LADDER]  never stalled, or the stall aged out of the
 *      20-min window: the honest full treatment — bounded direct
 *      attempts (timeout -> stamp + kick -> retry), bridge as the last
 *      resort. A healthy channel wins with cheap direct writes.
 *  - [Mode.PROBE_THEN_BRIDGE]  stalled within the last 20 min but NOT in
 *      the last [FRESH_STALL_SKIP_PROBE_MS]: one SHORT direct probe
 *      (the kick that followed the stamp may have genuinely healed the
 *      channel — a healthy-again channel still wins cheap), then
 *      straight to the bridge.
 *  - [Mode.BRIDGE_NOW]  the stall is MINUTES old: the previous ladder
 *      (or heartbeat) JUST proved this channel dead and there has been
 *      no heal signal since — the probe would stall its whole budget
 *      for nothing. Skip every direct attempt, no kick (it already
 *      ran when the stall was detected), straight to the HTTPS bridge.
 *
 * PURE KOTLIN (zero Android imports) so the boundary semantics — null,
 * the 3-min skip-probe edge, the 20-min window edge, the
 * backwards-clock tolerance — are pinned by the JVM suite.
 */
object CaptureUploadPlanner {

    /**
     * How recent a detected stall keeps ANY fast lane armed. Mirrors
     * ScreenshotService's v1.23.64 STALL_FAST_LANE_WINDOW_MS and
     * SignalsListener's DEGRADED_WINDOW_MS (the 20-min cover of the
     * heartbeat's ~15-min stamping; two missed stamps = aged out).
     */
    const val FAST_LANE_WINDOW_MS = 20 * 60_000L

    /**
     * How fresh a stall skips the direct probe ENTIRELY. The previous
     * ladder proved the channel dead this recently; a NAT black-hole
     * does not heal in minutes, and even a kick only re-forms the hole.
     * 3 min comfortably covers a back-to-back capture (the back photo
     * joining seconds behind the front) while still probing once the
     * stall is old enough that a kick + idle time COULD have healed it.
     */
    const val FRESH_STALL_SKIP_PROBE_MS = 3 * 60_000L

    /** The three ladder shapes — see the object doc. */
    enum class Mode { DIRECT_LADDER, PROBE_THEN_BRIDGE, BRIDGE_NOW }

    /**
     * The decision. [stallAgeMs] is null when nothing ever stalled this
     * process; negative ages (wall clock jumped backwards past the
     * stamp) count as fresh exactly like [BridgeTelemetry.stalledRecently]
     * treats them — never as "aged out".
     */
    fun mode(stallAgeMs: Long?): Mode = when {
        stallAgeMs == null -> Mode.DIRECT_LADDER
        stallAgeMs > FAST_LANE_WINDOW_MS -> Mode.DIRECT_LADDER
        stallAgeMs <= FRESH_STALL_SKIP_PROBE_MS -> Mode.BRIDGE_NOW
        else -> Mode.PROBE_THEN_BRIDGE
    }
}
