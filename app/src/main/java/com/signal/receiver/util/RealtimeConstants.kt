package com.signal.receiver.util

/**
 * v1.23.33 (audit M-61, cosmetic phase): this domain object was split out
 * of the 515-line Constants god-file — same package, same values, single
 * source of truth per feature domain. `Constants` keeps the cross-cutting
 * wire protocol + app shell; feature constants live next to their domain.
 */
object Realtime {
    // --- REALTIME (WebRTC P2P, v1.7.0) ---
    /** Hard safety cap — a direct realtime session never streams forever. */
    const val RT_SESSION_MAX_MS = 10 * 60 * 1000L        // 10 min
    /**
     * v1.23.20 (POWER & KEEP-ALIVE): how long BOTH sides of a realtime
     * session hold their CPU wake lock + Wi-Fi lock — the session cap
     * plus one minute of teardown margin. Kid side held a hardcoded
     * 11-minute lock before; the owner side held NOTHING: an owner who
     * locked the screen mid-session (live-audio listening with the phone
     * in the pocket — the classic nighttime use) let the ROM freeze the
     * cached process's network and the stream died while the kid side was
     * still sending. Both sides now hold the pair for the whole session.
     */
    const val RT_WAKE_LOCK_MS = RT_SESSION_MAX_MS + 60_000L
    /**
     * v1.23.43 (all-situations realtime audit, R-LOCKW): the OWNER side's
     * lock window. The kid's 10-minute cap runs from the KID's session
     * start, and the wake ladder deliberately lets the kid start up to
     * ~195 s late (the deep-doze FCM case the budget exists for) — so the
     * owner's worst designed end is 195 s + 10 min + 60 s of teardown
     * margin after the OWNER's start. The old single [RT_WAKE_LOCK_MS]
     * (11 min) left the last ~2 min of a max-length late-started session
     * running on a dozing owner phone (screen off, phone in the pocket —
     * the classic nighttime live-audio case): audio froze while the card
     * still said "live" over a link the frozen process could not receive.
     */
    const val RT_OWNER_WAKE_LOCK_MS = 855_000L
    /** Kid side: give up if the owner's SDP answer never arrives. */
    const val RT_ANSWER_TIMEOUT_MS = 40_000L
    /** Owner side: how long to wait for the kid to wake + offer (check +
     *  streams). Covers FCM delivery, app cold start and ICE setup.
     *  v1.7.3: 25 s -> 45 s — vivo/Honor ROMs often deliver high-priority
     *  FCM 10-60 s late when the app is backgrounded (not force-stopped);
     *  25 s gave up on wake-ups that were merely slow, not dead. */
    const val RT_CHECK_TIMEOUT_MS = 45_000L
    /**
     * v1.14.0: owner-side not-CONNECTED watchdog. Armed when an offer is
     * answered, re-armed by the kid's relay-only retry offer and by every
     * FAILED dispose, cancelled the moment the pc reaches CONNECTED. This
     * is what finally ends the "connecting" hang: a session that cannot
     * reach CONNECTED fails with the REAL reason instead of dangling.
     * Generous on purpose — a first attempt that is going to fail usually
     * does so in 5-15 s, and the kid needs room to publish its retry offer.
     * v1.22.10: 25 s -> 35 s. The deadline re-arms on every NEW offer, so
     * the only thing the extra 10 s buys is headroom for the SLOW WAKE
     * cases the owner reported ("first try says network blocked, then it
     * works"): a deep-dozing kid phone whose FCM push is throttled can take
     * 10-20 s just to create the session doc — under the old 25 s the
     * deadline fired while the kid was still waking, and the honest
     * "network is blocking" verdict landed on a session that was about to
     * connect. The cost is only a later failure MESSAGE, never a longer
     * successful connect (CONNECTED cancels the deadline instantly).
     */
    const val RT_CONNECT_TIMEOUT_MS = 35_000L
    /**
     * v1.23.13 (realtime re-audit): owner-side MID-STREAM link-loss grace.
     * Every other owner watchdog is a START-of-stream check (no-frames and
     * screen-frames retire at the FIRST frame; the connect deadline is
     * cancelled at CONNECTED; the net monitor only reports) — and a FAILED
     * arriving AFTER a real connect was deliberately ignored so the kid's
     * relay-retry could rebuild the link. But when the kid phone DIES
     * mid-stream (EMUI battery-manager kill, app swiped away, plane mode) it
     * can never write the terminal session status, no retry offer is coming,
     * and the owner's card sat on "Direct connection live" over a dead link
     * until the user tapped STOP. This grace window is armed on every
     * post-connect DISCONNECTED/FAILED and cancelled the moment the pc is
     * CONNECTED again (self-heal via continual gathering, or the kid's relay
     * retry). 45 s sits above ICE consent expiry (~30 s) and above the
     * relay-retry rebuild+connect path (offer + 35 s connect window), and
     * far below the kid's 10-minute cap that used to be the only bound.
     */
    const val RT_LINK_LOSS_GRACE_MS = 45_000L
    /**
     * v1.17.2: kid side — after the owner's ANSWER is applied, how long
     * attempt 1 (all transports) gets to reach CONNECTED before the
     * relay-only retry starts PROACTIVELY, without waiting for libwebrtc's
     * own FAILED verdict. That verdict only arrives after every doomed
     * direct pair has burned its full retransmit budget — 20-40+ s on a
     * router that silently drops peer-to-peer traffic — which is LONGER
     * than the owner's [RT_CONNECT_TIMEOUT_MS], so on such networks (the
     * 2026-10-19 14:12 WiFi failure: kid relay=6, owner relay=6, yet
     * "network is blocking") the designed relay rescue never got the
     * chance to run before the owner gave up. 15 s is generous for a
     * WORKING direct path (hole-punch pairs complete in ~1-3 s, slow ones
     * < 10 s) and still lands the retry offer ~8 s inside the owner's
     * window (which re-arms on the rebuild).
     */
    const val RT_DIRECT_GIVEUP_MS = 15_000L
    /**
     * v1.15.1: kid side, own TURN credential fetch FAILED — how long to poll
     * the session doc for the OWNER-SHARED credential copy before giving up
     * and building the engine STUN-only. The owner fetches and publishes its
     * creds before the wake push even leaves, so this window is usually
     * resolved on the first poll; it only ever runs on the failure path, so
     * the happy path gains zero latency.
     */
    const val RT_OWNER_ICE_WAIT_MS = 6_000L
    /** Screen frames over the realtime data channel — v1.20.3: 550 ms
     *  (~2 fps, the fastest cadence Android 11+ AccessibilityService
     *  takeScreenshot sustains without permanently tripping its rate limit)
     *  plus lighter 720 px / 38 KB JPEG frames so every frame fits in fewer
     *  SCTP packets and renders near-instantly like a continuous screen share. */
    const val RT_SCREEN_FRAME_INTERVAL_MS = 550L
    const val RT_SCREEN_MAX_DIM_PX = 720
    const val RT_SCREEN_MAX_RAW_BYTES = 38_000
    /**
     * v1.23.15: after a completed control gesture kicks the screen pump, the
     * result frame may come as soon as this far after the PREVIOUS capture.
     * This is the RATE-SAFE floor — it clears Android's takeScreenshot
     * interval window (~333 ms on AOSP) with margin, exactly like
     * ScreenshotService's MIN_SHOT_SPACING_MS gate. The old code waited the
     * full [RT_SCREEN_FRAME_INTERVAL_MS] cadence after a kick, which landed
     * the "early" frame at the same instant the plain cadence wait would
     * have fired — the v1.22.1 control-feedback kick was a timing no-op.
     */
    const val RT_SCREEN_KICK_MIN_GAP_MS = 400L
    /**
     * v1.11.0: how long the realtime service stays foreground AFTER a session
     * ends — the exact same "grace warm-hold" fix LIVE streams got in
     * v1.10.8/9. The kid ROM freezes the process ~30 s after the last work
     * stops; a frozen process then receives the owner's next REALTIME
     * command 2-6 MINUTES late (measured in the wild on CLK-LX2). Staying
     * foreground keeps the process warm so a restart inside this window
     * lands in ~2 s. The wake lock is released at session end, so the hold
     * costs only the cheap foreground service.
     */
    const val RT_WARM_HOLD_MS = 240_000L
    /**
     * v1.23.45 (audit R-3): the kid-side grace between the terminal
     * session-doc write (status=stop/failed + stopReason) and the doc's
     * DELETE. The owner's snapshot listener can coalesce a rapid
     * write-then-delete into a single "vanished" event — the terminal
     * snapshot never arrived and (before the owner-side tri-state belt)
     * the live card hung on "live" over a dead session. Holding the doc
     * for this long guarantees the terminal snapshot is deliverable; the
     * delete still lands well inside any observer's patience. Best-effort
     * only: a process death inside the window leaves the doc for the TTL
     * cron, exactly as a failed delete always has.
     */
    const val RT_TERMINAL_SNAPSHOT_GRACE_MS = 1_500L
    /**
     * v1.23.45 (audit R-5): how often the kid's screen-frame pump reports
     * its UPLINK telemetry (frames sent / dropped / bytes) through kidDiag.
     * CAMERA sessions get this for free from WebRTC's own stats (the owner
     * reads them through the net monitor) — the data-channel screen pump
     * had NOTHING: a frozen owner feed could not distinguish "the kid's
     * uplink died" from "my downlink died". ~40 small writes over a full
     * 10-minute session, the same order as the A3 poll's reads.
     */
    const val RT_UPLINK_DIAG_MS = 15_000L
}
