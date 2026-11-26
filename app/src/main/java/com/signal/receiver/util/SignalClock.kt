package com.signal.receiver.util

/**
 * v1.23.45 (audit R-6): a process-wide CLOCK-SKEW-SAFE "now" for signal
 * expiry decisions.
 *
 * WHY THIS EXISTS
 * ===============
 * Every signal delivery path used to compare the OWNER-written `createdAt`
 * against THIS phone's wall clock (`Signal.isExpired`). A kid phone whose
 * clock is set >24 h ahead (auto-time off, dead RTC battery — clock skew is
 * seen in the wild on these phones; the realtime wake path went clock-free
 * in v1.19.3 for exactly this class) computed `now - createdAt > TTL` for
 * EVERY freshly sent signal and silently dropped its ENTIRE command stream
 * as "expired" — alarms, locks, snapshots, everything.
 *
 * WHAT THIS DOES
 * ==============
 * The FCM server stamps every push with `sentTime` — a healthy
 * infrastructure clock, delivered for free with every message. The first
 * such sample becomes an ANCHOR: server time + the monotonic clock's
 * elapsed time since = a running estimate of TRUE wall time that is immune
 * to this phone's wall-clock jumps (only its slow drift rides along, which
 * is irrelevant over a process lifetime).
 *
 * Consumers:
 *  - FcmService: compares `createdAt` against the push's own `sentTime`
 *    directly (zero local-clock involvement) and feeds the anchor.
 *  - SignalsListener (fallback listener + catch-up sweep): compares
 *    `createdAt` against [nowMs] — the anchor's extrapolation when a
 *    sample exists, the plain local clock before the first one (the
 *    never-improved fallback, unchanged in behavior for healthy clocks).
 *
 * Pure JVM (System.nanoTime) so unit tests can exercise it freely.
 */
object SignalClock {

    /** Newest server/infrastructure clock sample (epoch ms); 0 = none yet. */
    @Volatile private var anchorServerMs: Long = 0L

    /** [System.nanoTime] at the moment the anchor was taken. */
    @Volatile private var anchorNanos: Long = 0L

    /** Audit round (high, spine#4): true when the current anchor is a
     *  RESTORED persisted offset estimate rather than a live server
     *  sample. A live sample always supersedes a restored estimate. */
    @Volatile private var anchorIsRestored = false

    /** Audit round (high, spine#4): optional hook fired whenever a LIVE
     *  server sample (re-)anchors the clock, with the resulting offset
     *  (true wall time − local clock). App code persists the offset so a
     *  rebooted process with dead FCM still starts skew-corrected. Pure
     *  JVM (nullable var, no Android dependency) so tests stay Robolectric-
     *  free; [resetForTest] clears it. */
    @Volatile var onAnchorUpdated: ((offsetMs: Long) -> Unit)? = null

    /**
     * Feed one server/infrastructure clock sample (epoch ms). Cheap
     * (two volatile writes) — call on EVERY FCM message; newer samples
     * simply re-anchor (drift correction).
     *
     * v1.23.51 (SNR-5): MONOTONIC anchor. A push that sat in Doze for
     * hours carries a sentTime far in the PAST; re-anchoring on it would
     * drag nowMs() backward and make fresh signals look expired again
     * (the exact disease this object cures). A sample older than the
     * current anchor is now ignored — only forward movement is accepted.
     * Direction-safe either way: with the guard, delayed pushes leave the
     * newer extrapolation in place.
     */
    fun onServerTime(serverMs: Long) {
        if (serverMs <= 0L) return
        val current = anchorServerMs
        if (current > 0L && serverMs < current) {
            // Audit round (high, spine#4): a live sample BEHIND a RESTORED
            // estimate is one of two things — a push that sat in Doze (its
            // sentTime is old) or a persisted offset that went stale (the
            // clock got fixed since it was written). Either way the
            // estimate must not win: DROP it and stay un-anchored; the next
            // fresh live sample re-anchors cleanly. (Against a LIVE anchor
            // the original SNR-5 ignore still applies.)
            if (anchorIsRestored) {
                anchorServerMs = 0L
                anchorNanos = 0L
                anchorIsRestored = false
            }
            return
        }
        anchorServerMs = serverMs
        anchorNanos = System.nanoTime()
        anchorIsRestored = false
        onAnchorUpdated?.invoke(anchoredOffsetMs())
    }

    /**
     * Best estimate of TRUE wall time right now: the newest server sample
     * extrapolated with the monotonic clock. Before any sample exists this
     * is exactly `System.currentTimeMillis()` — the old behavior, no
     * regression for healthy clocks.
     */
    fun nowMs(): Long {
        val s = anchorServerMs
        if (s <= 0L) return System.currentTimeMillis()
        val deltaMs = (System.nanoTime() - anchorNanos) / 1_000_000L
        if (deltaMs < 0L) return System.currentTimeMillis() // clock weirdness — stand down
        return s + deltaMs
    }

    /** v1.23.51 (SNR-5): test-only — the anchor is process-wide singleton
     *  state; unit tests need a clean slate between cases. */
    fun resetForTest() {
        anchorServerMs = 0L
        anchorNanos = 0L
        anchorIsRestored = false
        onAnchorUpdated = null
    }

    /** Audit round (high, spine#4): the live-anchored offset (true wall
     *  time − local clock) in ms; 0 when there is no anchor. Used by app
     *  code to persist the skew between boots. */
    fun anchoredOffsetMs(): Long {
        val s = anchorServerMs
        if (s <= 0L) return 0L
        val deltaMs = (System.nanoTime() - anchorNanos) / 1_000_000L
        if (deltaMs < 0L) return 0L
        return (s + deltaMs) - System.currentTimeMillis()
    }

    /** Audit round (high, spine#4): restore a previously persisted clock
     *  offset at process start, BEFORE any live server sample exists.
     *  Clock skew on these phones is a stable wrong offset (auto-time
     *  off, dead RTC), so the last known offset stays meaningful across
     *  boots. Never overrides a live anchor; any live sample supersedes
     *  the restored estimate (see [onServerTime]). */
    fun onOffsetRestored(offsetMs: Long) {
        if (offsetMs == 0L) return
        if (anchorServerMs > 0L) return // a live anchor always wins
        anchorServerMs = System.currentTimeMillis() + offsetMs
        anchorNanos = System.nanoTime()
        anchorIsRestored = true
    }
}
