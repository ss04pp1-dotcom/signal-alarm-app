package com.signal.receiver.util

/**
 * v1.23.33 (audit M-61, cosmetic phase): this domain object was split out
 * of the 515-line Constants god-file — same package, same values, single
 * source of truth per feature domain. `Constants` keeps the cross-cutting
 * wire protocol + app shell; feature constants live next to their domain.
 */
object Realtime {
    // --- REALTIME (WebRTC P2P, v1.7.0) ---
    /**
     * v1.23.53 (RT-B, owner field order): the 10-minute hard session cap is
     * GONE — "10 minute por automatic off" was the single biggest complaint
     * about realtime. A direct session now runs as long as the LINK lives:
     * the kid-side orphan guard ([RT_ORPHAN_GRACE_MS]) ends a session only
     * when the pc has been down for real, and every bound that used to lean
     * on the cap (wake locks, the owner's lock window, the control session's
     * dim-wake cap) now renews on a cadence instead of expiring.
     *
     * Why a grace and not "run forever": an orphaned kid (owner phone dead,
     * battery pulled, plane mode — no terminal status write is coming) would
     * otherwise hold the mic/camera hot and the CPU awake FOREVER. The old
     * cap ended that stream after 10 min even while the owner was watching;
     * the guard ends it only after the link itself has been dead for this
     * long — 3 min sits comfortably above one full relay-retry rebuild
     * (15 s direct give-up + offer + 35 s connect window) plus ICE consent
     * expiry (~30 s), so a self-healing or rebuilding link is NEVER cut.
     */
    const val RT_ORPHAN_GRACE_MS = 3 * 60_000L
    /**
     * v1.23.53 (RT-B): the never-connected belt — a session that never
     * reached CONNECTED is normally ended much earlier by its own honest
     * watchdogs (kid answer watchdog ~45 s, owner connect deadline 35 s,
     * relay retry ~95 s total). This belt only fires if every one of those
     * somehow leaked; it exists so "no cap" can never mean "a stuck
     * connecting session holds the mic forever".
     */
    const val RT_NEVER_CONNECTED_BELT_MS = 5 * 60_000L
    /**
     * v1.23.53 (RT-B): one wake-lock acquisition window on BOTH sides. The
     * lock is re-taken fresh every [RT_LOCK_RENEW_MS] while the session is
     * live (the R-LOCK release+acquire pattern), so an unbounded session
     * never outlives its CPU lock — and a crashed process still loses the
     * lock within one window instead of holding it forever.
     */
    const val RT_LOCK_WINDOW_MS = 5 * 60_000L
    /**
     * v1.23.53 (RT-B): wake-lock renewal cadence — strictly shorter than
     * [RT_LOCK_WINDOW_MS] so the fresh window always lands before the old
     * one expires. The kid renews inside the session scope; the owner
     * renews while its client is not stopped.
     */
    const val RT_LOCK_RENEW_MS = 4 * 60_000L
    /** Kid side: give up if the owner's SDP answer never arrives. */
    const val RT_ANSWER_TIMEOUT_MS = 40_000L
    /**
     * Round 2 fix (rtservice#4): kid-side bound for the "pc CONNECTED but
     * the SCTP data channel never opened" stuck state. The screen kinds'
     * whole feed rides the data channel, and the pump waits for it with NO
     * deadline: a pc that reaches CONNECTED while the channel stays CLOSED
     * (a DTLS/SCTP negotiation glitch) hung the session FOREVER — the
     * orphan guard only fires on a DOWN link, the never-connected belt
     * retires at the first CONNECTED, and no other watchdog distinguishes
     * "connected, channel dead" — so the mic (screen_audio / control) and
     * the CPU lock stayed held while the owner watched a black screen.
     * 30 s after CONNECTED is far above a healthy DTLS/SCTP handshake
     * (~1-3 s even via relay) and still bounds the hang honestly.
     * v1.25.03 (round-7): this is now the BASE window — see
     * [RT_DC_OPEN_EXTEND_SLICE_MS]; a link whose handshake is provably
     * still moving (DTLS "connecting", or bytes still arriving on the
     * selected pair) earns extension slices instead of the flat kill,
     * restoring the 1.23.99 "slow relay eventually connects" outcomes
     * the flat 30 s took away.
     */
    const val RT_DC_OPEN_TIMEOUT_MS = 30_000L
    /**
     * v1.25.03 (round-7): one extension slice for the ADAPTIVE DC-open
     * watchdog. When the current window (base or already-extended)
     * expires and [com.signal.receiver.realtime.RtDcOpenDecision] still
     * sees progress, the deadline moves forward by this much —
     * re-checked, not blank-chequered, so a link that stalls LATER is
     * still caught within one slice of the stall.
     */
    const val RT_DC_OPEN_EXTEND_SLICE_MS = 15_000L
    /**
     * v1.25.03 (round-7): the hard ceiling of every extension combined —
     * a session whose channel has not opened 90 s after CONNECTED is
     * dead no matter what the snapshots say (the slowest relay handshakes
     * 1.23.99 ever delivered landed in 40-60 s; 90 s covers them with
     * margin while still ending the mic/CPU-lock hold honestly far below
     * the old infinite hang).
     */
    const val RT_DC_OPEN_EXTEND_CAP_MS = 90_000L
    /** Owner side: how long to wait for the kid to wake + offer (check +
     *  streams). Covers FCM delivery, app cold start and ICE setup.
     *  v1.7.3: 25 s -> 45 s — vivo/Honor ROMs often deliver high-priority
     *  FCM 10-60 s late when the app is backgrounded (not force-stopped);
     *  25 s gave up on wake-ups that were merely slow, not dead.
     *  v1.23.79 (the realtime field round): 45 s -> 60 s. The 2026-11-19
     *  22:01 field check ("CHECK REALTIME" failed with "the network blocks
     *  the connection" while BOTH sides held relay candidates — kid
     *  host=4 srflx=3 relay=18, owner host=2 srflx=2 relay=6) died inside
     *  this window while the kid's offer chain was still mid-flight; the
     *  honest verdict landed on a session that had not yet finished
     *  TRYING. The extra 15 s costs nothing on the happy path (any offer
     *  cancels the wait) and only buys slow-wake cases more room. */
    const val RT_CHECK_TIMEOUT_MS = 60_000L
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
     * v1.23.79 (the realtime field round): 35 s -> 50 s. The 2026-11-19
     * 22:01 field check is the exact shape the R-EXT extensions were
     * built for, with the kid's relay-retry chain layered on top: a late
     * answer apply on a BD-NAT stalled read, watchdog E at answer+15 s,
     * the relay-only rebuild, the owner re-answering the retry offer and
     * relay-pair ICE on a congested uplink — the whole chain legitimately
     * spans 35-60 s, and the old 35 s shot sessions whose rescue was
     * still in flight ("full relay candidates on BOTH sides, yet the
     * verdict said network blocked"). Still only a LATER honest verdict,
     * never a longer successful connect.
     */
    const val RT_CONNECT_TIMEOUT_MS = 50_000L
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

    // ------------------------------------------- v1.23.86 control HD feed
    //
    // "control e screen er resulation onek low... lekha thik vabe bojha
    // jay na eto kom" — the CONTROL feed is the one place the owner READS
    // text off the other phone (to know what to tap), and the shared
    // 720 px / 38 KB watch profile made every label a smear. The control
    // session now runs its own HD frame profile with an ADAPTIVE ladder:
    //
    //  - HD (the default): 1080 px longest side / 96 KB JPEG / 700 ms
    //    cadence. A 1080x2400 panel lands at 486x1080 — text is legible
    //    at reading distance; screen content (text on flat backgrounds)
    //    compresses cleanly, so 96 KB holds the quality loop high where
    //    the watch profile's 38 KB floor was already crushing it. The
    //    byte rate (~137 KB/s ≈ 1.1 Mbps) sits under the camera relay
    //    lane's 3 Mbps ceiling; the 700 ms cadence (vs the watch kinds'
    //    550 ms) trades ~0.4 fps for the bigger frames.
    //  - SD (the fallback): exactly the old watch profile (720 px /
    //    38 KB / 550 ms). The ladder steps down when the link proves it
    //    cannot carry HD — 3 dropped frames (SCTP backpressure) inside
    //    the last 12 sends — and steps back up after 12 consecutive
    //    clean sends, so a weak-link session still steers (just softer)
    //    and recovers the sharp feed the moment the link allows.
    //  - The watch kinds (rt_screen / rt_screen_audio) keep the fixed
    //    720 px profile: they are glance views, not reading surfaces.
    const val RT_CONTROL_HD_MAX_DIM_PX = 1080
    const val RT_CONTROL_HD_MAX_RAW_BYTES = 96_000
    const val RT_CONTROL_HD_FRAME_INTERVAL_MS = 700L

    /** The adaptive ladder's step-down trigger: drops inside the window. */
    const val RT_CONTROL_HD_DEMOTE_DROPS = 3

    /** The window (in sends) the drop count is judged over. */
    const val RT_CONTROL_HD_WINDOW_SENDS = 12

    /** The step-back-up trigger: consecutive clean sends at SD. */
    const val RT_CONTROL_HD_PROMOTE_CLEAN = 12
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
     * uplink died" from "my downlink died". ~40 small writes per 10 min
     * of session (sessions are unbounded since v1.23.53 RT-B), the same
     * order as the A3 poll's reads.
     */
    const val RT_UPLINK_DIAG_MS = 15_000L
    /**
     * v1.23.69 (stability round): unlock-records pull pacing. The kid's
     * pull answer streams wire chunks back on the ORDERED reliable "rtc"
     * control lane; un-paced, a multi-hundred-KB trail clogged the SCTP
     * buffer and head-of-line-blocked the owner's interactive taps for
     * the whole transfer on a slow link. Every PULL_CHUNKS_PER_BEAT
     * chunks the sender pauses PULL_BEAT_MS — shallow buffer, the taps
     * interleave, and the whole pull still completes in a few seconds.
     */
    const val PULL_CHUNKS_PER_BEAT = 8
    const val PULL_BEAT_MS = 40L
}
