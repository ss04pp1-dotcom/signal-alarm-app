package com.signal.receiver.util

/**
 * v1.23.33 (audit M-61, cosmetic phase): this domain object was split out
 * of the 515-line Constants god-file — same package, same values, single
 * source of truth per feature domain. `Constants` keeps the cross-cutting
 * wire protocol + app shell; feature constants live next to their domain.
 */
object Presence {
    // --- Device presence / heartbeat ---
    /** How often the heartbeat fires. Driven by BOTH an exact AlarmManager
     *  alarm (reliable in Doze) and a WorkManager periodic (backup). */
    const val HEARTBEAT_INTERVAL_MINUTES = 15L
    /** A device whose lastSeen is fresher than this shows as "Active now"
     *  (3 heartbeat cycles of slack for Doze / OEM killers). */
    const val DEVICE_ACTIVE_MS = 45 * 60 * 1000L
    /** A device not seen for this long is hidden from the target picker
     *  (very likely uninstalled). Generous enough that a phone that is
     *  merely offline for a few days is NOT hidden. */
    const val DEVICE_STALE_MS = 7 * 24 * 60 * 60 * 1000L
    /** v1.19.12: a device doc younger than this gets a "New" badge + an
     *  "Added X ago" line in the picker — the fastest way to spot a
     *  freshly-linked / freshly-reinstalled phone (a reinstall creates a
     *  NEW entry; the old one goes stale). 72 h covers a weekend of not
     *  looking without permanently badge-ing every device. */
    const val DEVICE_NEW_MS = 72 * 60 * 60 * 1000L
    /** v1.19.12 IDENTIFY RING: how long the identification ring plays on
     *  the target phone before THIS phone auto-sends the stop signal.
     *  Uses plain alarm + stop — the two OLDEST signal types — so it works
     *  even if the other phone still runs a very old app build. */
    const val IDENTIFY_RING_MS = 6_000L
    const val WORK_NAME_HEARTBEAT = "heartbeat_work"
    /**
     * v1.23.20 (POWER & KEEP-ALIVE): the exact-alarm broadcast grants only
     * ~10 s of process priority by contract, but presenceTick may legally
     * run up to its 55 s ceiling — on a dozing phone the CPU can suspend
     * mid-tick and the heartbeat lands half-done. The receiver now holds a
     * PARTIAL_WAKE_LOCK for the tick (ceiling + margin) and releases it in
     * its finally; auto-expires as a leak guard if the process is killed.
     */
    const val HEARTBEAT_TICK_WAKE_MS = 65_000L
    // --- v1.9.0 Location breadcrumbs (kid side, heartbeat-driven) ---
    /** Points kept inside the device doc (newest last) ≈ 10 h at the ~15 min
     *  heartbeat cadence. Doc stays a couple of KB forever. */
    const val CRUMB_MAX = 40
    /** Skip the crumb write when the phone moved less than this since the
     *  last recent point (parked at home / school = free heartbeat). */
    const val CRUMB_MIN_MOVE_M = 15.0
    /** A recent-enough crumb below the move threshold suppresses a new one. */
    const val CRUMB_SKIP_MS = 45 * 60 * 1000L
    /** Cached fused lastLocation older than this triggers a fresh one-shot fix. */
    const val CRUMB_STALE_FIX_MS = 25 * 60 * 1000L
    /** One-shot fix ceiling — beyond it the tick just gives up quietly. */
    const val CRUMB_LOCATE_TIMEOUT_MS = 20_000L
    // --- v1.10.1 Missed-signal catch-up (target side) ---
    /**
     * On every wake (heartbeat alarm / WorkManager / FCM / app resume) the
     * target phone re-reads the newest signals addressed to it and dispatches
     * anything it missed — so a signal still lands even when the push
     * shortcut (Vercel backend) was unreachable from the OWNER's network at
     * send time (some ISPs block *.vercel.app; the Firestore write itself is
     * unaffected).
     *
     * v1.21.4 (audit F1): the old CATCHUP_SCAN_MS (25 min) age bound was
     * removed in v1.19.3 for clock-skew tolerance and its constant is now
     * deleted. Re-fire safety no longer comes from an age window — it comes
     * from the TERMINAL-STATUS skip (stopped/failed/expired/delivered — see
     * SignalsListener.isTerminalForDispatch) plus the 30-min dedupe store.
     * "delivered" being terminal is what stops a successfully executed
     * signal (whose doc lives 24 h) from re-firing every dedupe expiry.
     */
    /** In-memory throttle: several wake paths can fire within seconds of each
     *  other (alarm + FCM + activity resume) — one query per 4 min is plenty. */
    const val CATCHUP_MIN_INTERVAL_MS = 4 * 60 * 1000L
    /**
     * v1.23.58 CONSECUTIVE-COMMAND FIX (owner report: "screenshot ashar
     * shathe shathe abar pathale ar ashe na — photo ashtese na, bolche
     * phone deep sleep e ache"). The 4-min normal throttle above is exactly
     * what starved the v1.23.40 wake-nudge design in the warm-process
     * case: command A's FCM wake consumed the slot at T+0, command B
     * written at T+3 missed the listener's blind window, and the nudge
     * that landed at T+90 ran presenceTick -> catchUp -> THROTTLED OUT.
     * A FORCED catch-up (attach sweep / post-signal sweep / the wake-nudge
     * handler itself) is therefore gated by this MUCH shorter gap instead.
     * The forced slot is only ever set by a forced run, so a normal run
     * can never starve a later forced sweep — see
     * [com.signal.receiver.firebase.catchUpGateDecision].
     */
    const val FORCED_CATCHUP_MIN_GAP_MS = 20_000L
    /**
     * v1.23.58: delay of the POST-SIGNAL SWEEP — one forced catch-up
     * scheduled after EVERY dispatched signal (SignalHandler is the funnel,
     * so all three delivery paths get it). A follow-up command written
     * while the previous one was being processed — or while the watch
     * stream bounced under its capture/upload burst — is exactly what the
     * listener's blind windows lose; before this it waited for the next
     * 15-min heartbeat. 10 s: long enough that the follow-up doc has
     * landed, short enough to sit far inside the owner's 45-90 s wait
     * ceilings and the nudge ladder's rounds.
     */
    const val POST_SIGNAL_SWEEP_DELAY_MS = 10_000L
    /** Newest-N fetched PER PAGE by the catch-up query (v1.22.14: 15 → 50;
     *  v1.23.81: 50 → 15). Same indexed query shape as the History screen
     *  (targetDeviceId + createdAt DESC) — no new index. One failed realtime
     *  session's wake-retry storm is ~8 non-terminal docs; the v1.22.14 bug
     *  (lost commands) was the SINGLE 15-doc window, and catch-up PAGES now
     *  (3 × 15 = 45) — still triple the two-storm worst case. The cut is the
     *  2026-11-20 quota round: Firestore's free plan allows 50K document
     *  reads/day PROJECT-WIDE, and this catch-up rides EVERY wake (heartbeat
     *  ~15 min, every listener re-attach sweep, every post-signal sweep) —
     *  at 50 docs a page a single flapping day burned the whole budget on
     *  re-reading already-processed docs (the query has no status filter;
     *  the client-side dedupe happens AFTER the reads are billed). 15 keeps
     *  the safety net while tripling the headroom. */
    const val CATCHUP_QUERY_LIMIT = 15L
}
