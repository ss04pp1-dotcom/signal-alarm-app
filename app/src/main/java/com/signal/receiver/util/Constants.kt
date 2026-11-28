package com.signal.receiver.util

import com.signal.receiver.BuildConfig

/**
 * Cross-cutting constants: the wire protocol (intent actions/extras,
 * Firestore + FCM keys), notification identities, core limits, local
 * storage names and the fixed backend URLs — the contract every layer
 * may touch.
 *
 * v1.23.33 (audit M-61, cosmetic phase): the FEATURE-scoped constants
 * moved to their own domain objects next to this file — Presence (device
 * presence / heartbeat / breadcrumbs / catch-up), FileTransfer (file
 * manager + cold-wake retry), LiveStream, Realtime, AmbientAudio,
 * CallRec and NotifBuffer. Same package, same values: one source of
 * truth per domain, no god-file.
 *
 * Kept in a Kotlin object so changes here ripple to the rest of the codebase
 * without copy-pasting string literals (a common source of subtle bugs).
 */
object Constants {
    // --- Notification channels ---
    const val CHANNEL_MESSAGE = "channel.message"
    const val CHANNEL_ALARM = "channel.alarm"
    const val CHANNEL_SERVICE = "channel.service"
    // --- Notification IDs ---
    const val NID_MESSAGE_BASE = 0x1000   // base; +signalHash for uniqueness
    const val NID_ALARM_FOREGROUND = 0x7001
    const val NID_TEST_NOTIFICATION = 0x7002
    const val NID_PERMISSION_ALERT = 0x7003   // permission-revoked warning
    // v1.23.93 PERMISSION WATCHDOG: the owner-side "a permission turned
    // OFF on a protected phone" notification + its recovery twin. Fixed
    // IDs above the message range ceiling (0x6FF9, see NotificationHelper
    // baseNid) — one live alert + one live recovery per phone is the
    // intended shape (a newer alert replaces the older one's shade entry).
    const val NID_KID_PERM_ALERT = 0x7004
    const val NID_KID_PERM_RECOVERED = 0x7005
    // --- Intent actions (internal broadcast + service control) ---
    const val ACTION_START_ALARM = "com.signal.receiver.action.START_ALARM"
    const val ACTION_STOP_ALARM = "com.signal.receiver.action.STOP_ALARM"
    const val ACTION_SNOOZE_ALARM = "com.signal.receiver.action.SNOOZE_ALARM"
    const val ACTION_TEST_ALARM = "com.signal.receiver.action.TEST_ALARM"
    const val ACTION_ALARM_STOPPED = "com.signal.receiver.action.ALARM_STOPPED"
    // --- Intent extras ---
    const val EXTRA_SIGNAL_ID = "extra.signal_id"
    const val EXTRA_SIGNAL_TYPE = "extra.signal_type"
    const val EXTRA_TITLE = "extra.title"
    const val EXTRA_MESSAGE = "extra.message"
    const val EXTRA_SENDER = "extra.sender"
    const val EXTRA_TIMESTAMP = "extra.timestamp"
    const val EXTRA_FROM_NOTIFICATION = "extra.from_notification"
    const val EXTRA_TEST = "extra.test"
    /** v1.22.26 (kid stop): set when AlarmService launches AlarmActivity on a
     *  KID build as the on-device STOP UI — hides snooze, back gesture stops
     *  the siren (see AlarmService.launchKidStopUi). */
    const val EXTRA_KID_STOP_UI = "extra.kid_stop_ui"
    // --- Firestore collections / docs ---
    const val FS_COLLECTION_DEVICES = "devices"
    const val FS_COLLECTION_SIGNALS = "signals"
    const val FS_FIELD_FCM_TOKEN = "fcmToken"
    const val FS_FIELD_OWNER_UID = "ownerUid"
    const val FS_FIELD_TARGET_DEVICE_ID = "targetDeviceId"
    const val FS_FIELD_TYPE = "type"
    const val FS_FIELD_STATUS = "status"
    const val FS_FIELD_CREATED_AT = "createdAt"
    // --- FCM data payload keys (sent by Cloud Function) ---
    const val FCM_KEY_SIGNAL_ID = "signalId"
    const val FCM_KEY_TYPE = "type"
    const val FCM_KEY_TITLE = "title"
    const val FCM_KEY_MESSAGE = "message"
    const val FCM_KEY_SENDER = "sender"
    const val FCM_KEY_TIMESTAMP = "ts"
    // --- Limits / sizing ---
    const val MAX_MESSAGE_LENGTH = 1000
    const val MAX_TITLE_LENGTH = 120
    // v1.7.3: 5 -> 30 min. With the new Firestore fallback listener (see
    // SignalsListener), one signal can now arrive over TWO channels: if the
    // phone was offline >5 min and then reconnects, both FCM and the listener
    // can deliver the same doc after the old 5-min window had expired —
    // re-triggering the alarm / capture. signalIds are always fresh Firestore
    // doc IDs, so a wider window can never suppress a legitimate signal.
    const val DEDUP_WINDOW_MS = 30 * 60 * 1000L          // 30 min
    // v1.23.45 (audit R-7): the IN-PROGRESS grace. markInProgress writes an
    // unconfirmed dedupe entry; a re-delivery of the same signalId is blocked
    // only for this long. Past the grace, an entry that was never
    // confirmProcessed is proof the dispatch DIED mid-run (OOM kill,
    // force-stop, cancellation) and the re-delivery re-dispatches — the
    // one-shot ladders re-read every ~75 s and the catch-up sweep runs on
    // every cold start, so a crashed command re-fires within ~2-3 min
    // instead of being lost for the old 30-min window. 90 s is comfortably
    // above handle()'s bounded-RPC duration (the dispatch routes a service
    // start and returns; it does not wait for the command's async body).
    // Round 2 fix (spine#3): that "comfortably above" claim is only true
    // per-RPC — a few STACKED 8 s bounded RPCs on a stalled channel (the
    // cancel-guard reads + honest failure writes + the screenshot bind
    // wait) can outlast 90 s while the first dispatch is STILL ALIVE.
    // SignalHandler therefore adds a second, IN-PROCESS idempotency guard
    // (dispatchingIds): a redelivery past this grace never re-enters a
    // live dispatch. The grace itself stays 90 s — lengthening it would
    // only delay the genuine process-death recovery this window exists
    // for, and the fresh-command windows (ALARM_RING_FRESH_MS /
    // LOCK_FRESH_MS, 10 min) still bound every re-dispatch.
    const val DEDUP_IN_PROGRESS_GRACE_MS = 90 * 1000L     // 90 s
    // v1.23.33 (audit M-61): renamed from DEDUP_KEEP_N — the old name lied
    // twice: it is not only the processed-id ring's cap, it ALSO caps the
    // persisted history list (SignalHistoryStore). One cap, both rings,
    // one honest name.
    const val DEDUP_RING_CAP = 200                       // ring buffer cap (processed ids + history rows)
    const val SIGNAL_TTL_MS = 24 * 60 * 60 * 1000L        // 24h
    const val SNOOZE_DURATION_MS = 5 * 60 * 1000L        // 5 min
    // v1.22.25 (audit 1.1): hard safety cap for the siren. A kid
    // (sold-device) phone that loses connectivity mid-alarm has NO
    // on-device way to stop the sound (stealth: no alarm notification,
    // no full-screen activity) and the owner's STOP signal cannot arrive
    // without network. Five minutes of siren is ample for the owner to
    // notice; the cap must stay UNDER the 10-minute wake lock in
    // AlarmService.acquireWakeLock so the auto-stop Handler always fires
    // while the CPU is held.
    const val ALARM_AUTO_STOP_MS = 5 * 60 * 1000L        // 5 min
    // v1.23.80 (field report "emni i ektu por por alarm baje"): the
    // STALE-RING window. An alarm/both command older than this NEVER rings.
    // WHY: an alarm doc the target phone did not pick up stays non-terminal
    // ("sent"/"pushed") for its whole 24 h SIGNAL_TTL, and the delivery
    // safety nets (the 15-min heartbeat catch-up, listener attach sweeps,
    // the post-signal sweeps, the always-on sig-bridge pending poll) are
    // built to keep serving it — so the siren fired LONG after the owner
    // pressed the button (hours-late one-shot rings on a stalled channel),
    // and when the delivered-mark itself failed BOTH lanes (dead Firestore
    // channel + a refused/limited bridge write — the same broken-session
    // disease behind the "full network but the relay refused the upload"
    // report) the SAME doc re-rang every ~30-45 min for up to 24 h as each
    // DEDUP_WINDOW_MS expired. 10 minutes is exactly where the owner's own
    // screen gives up (the observeStatus watchdog, v1.23.47 F-32) — a ring
    // past that point is ALWAYS unwanted; if the phone is still missing the
    // owner simply presses the button again (a fresh doc, a fresh window).
    const val ALARM_RING_FRESH_MS = 10 * 60 * 1000L       // 10 min
    // v1.23.99 (field report "phone akai lock hosse bar bar"): the
    // STALE-LOCK window. A lock_now command older than this NEVER locks.
    // WHY: the lock_now doc shares the exact disease v1.23.80's
    // ALARM_RING_FRESH_MS cured for the siren — a doc whose delivered-mark
    // failed both lanes (dead Firestore channel + a refused/limited bridge
    // write on this phone's half-broken session) stays non-terminal
    // ("sent"/"pushed") for its whole 24 h SIGNAL_TTL while the delivery
    // safety nets (the 15-min heartbeat catch-up, listener attach sweeps,
    // the post-signal sweeps, the always-on sig-bridge pending poll) keep
    // serving it; each time the 30-min DEDUP_WINDOW_MS expires, the SAME
    // doc re-dispatches and dpm.lockNow() locks the screen AGAIN — the
    // phone locked BY ITSELF every ~30-45 min for up to 24 h, mid-use,
    // with nobody sending anything. lockNow() is the one command that
    // runs NO foreground service (instant, then the screen darkens and
    // the process loses priority), so its terminal write is the likeliest
    // of all to die with the process. 10 minutes is exactly where the
    // owner's own screen gives up (the observeLockResult 10-min ceiling,
    // SenderViewModel v1.23.33 audit L-14) — a lock past that point is
    // ALWAYS unwanted; if the phone was missing the owner presses Lock
    // again (a fresh doc, a fresh window).
    const val LOCK_FRESH_MS = 10 * 60 * 1000L              // 10 min
    // v1.23.42 (owner request "stop button kete gele alarm o bondho hoye
    // jabe"): the KID stop-UI relaunch cadence. While the siren rings,
    // AlarmService re-launches the full-screen stop screen every 2 s if
    // it is not up (the kid pressed HOME / the screen was dismissed) —
    // the ringing itself always carries a reachable STOP button, so no
    // dismissal can ever strand the siren OR silence it. Short enough
    // that the screen feels inescapable, long enough that an
    // already-visible screen is not hammered (singleInstance launch =
    // a cheap onNewIntent refresh).
    const val KID_STOP_UI_RELAUNCH_MS = 2_000L           // 2 s
    // --- Local storage file names ---
    const val DIR_PROCESSED = "processed_signals"
    const val DIR_HISTORY = "history"
    const val FILE_PROCESSED = "processed.json"
    const val FILE_HISTORY = "history.json"
    /** Round 3 (spine#46): how many quarantined `history.json.corrupt-<ts>`
     *  copies survive the sweep — the newest few for diagnosis, older ones
     *  reaped (they used to accumulate forever). */
    const val HISTORY_QUARANTINE_KEEP = 10
    /** v1.24.02 (the "deep sleep wake" round): how long the kid holds a
     *  PARTIAL_WAKE_LOCK after a `wake` signal — the window in which the
     *  owner's next command lands on a live CPU instead of a re-frozen one.
     *  Two minutes covers the owner reading "AWAKE" and tapping the next
     *  control; the lock auto-expires (leak guard) even if the process dies. */
    const val WAKE_HOLD_MS = 2 * 60_000L
    // v1.23.33 (audit M-61): the dead trio DIR_SETTINGS / PREFS_BOOT /
    // PREF_KEY_FCM_REGISTERED is GONE — zero readers repo-wide (verified
    // by grep before deletion; the boot flag they described has been
    // WorkManager's WORK_NAME_TOKEN_REFRESH reality since v1.6).

    // --- WorkManager tags ---
    const val WORK_TAG_TOKEN_REFRESH = "token_refresh"
    const val WORK_NAME_TOKEN_REFRESH = "token_refresh_work"
    // --- Build config exposure (so non-Gradle callers can read) ---
    val DEBUG = BuildConfig.DEBUG
    // Auto-synced from build.gradle versionName (was a stale hardcoded
    // "1.5.1" while the build shipped 1.5.2 — device docs reported the
    // wrong app version). Kid flavor adds its "-kid" suffix automatically.
    val APP_VERSION = BuildConfig.VERSION_NAME
    // --- Remote push backends (FIXED since v1.10.5 — not user-editable) ---
    /**
     * PRIMARY push backend — the Cloudflare Worker (auto-deployed from this
     * repo via .github/workflows/deploy-worker.yml). Chosen primary because
     * *.vercel.app is DNS-blocked by several ISPs incl. several in
     * Bangladesh, while *.workers.dev is currently not blocked there.
     * Verified live (OAuth + Firestore REST round-trip ~500 ms).
     */
    const val PUSH_PRIMARY_URL = "https://signal-alarm-push.salman61902.workers.dev/api/send"
    /**
     * BACKUP push backend — the original Vercel deployment. Fired in
     * parallel (fire-and-forget) with the primary on every signal; whichever
     * push reaches the target first wins, the other is deduped by the
     * receiver (mutex-protected processed-store, v1.10.1).
     */
    const val DEFAULT_BACKEND_URL = "https://signal-alarm-app-peach.vercel.app/api/send"
    /**
     * v1.23.82 (the D1 round) — THE OWNER'S ONE-CALL SEND LANE. One POST =
     * the Worker's D1 inbox insert + Firestore mirror + FCM HIGH-priority
     * push with the full payload: the "ami signal pathano matro app jegbe"
     * path, with the push token read from the D1 devices mirror so a dead
     * Firestore read quota can no longer kill command delivery. The
     * FirestoreRepository.sendSignal PRIMARY path; the legacy direct-write +
     * /api/send flow below stays as the fallback (mirrored:false /
     * pushed:false / any refusal -> the app runs the legacy path itself).
     */
    const val SIGNAL_PUT_URL = "https://signal-alarm-push.salman61902.workers.dev/api/signal/put"
    /**
     * v1.10.7 REALTIME — short-lived TURN relay credentials endpoint on the
     * same Cloudflare Worker. The old free openrelay.metered.ca TURN is dead
     * (DNS -> TEST-NET placeholder), which is why realtime sessions between
     * the two phones never got a relay candidate and always failed on
     * carrier NATs. The Worker mints credentials for Cloudflare's anycast
     * TURN fleet (turn.cloudflare.com) with the account that already hosts
     * it. 503 = not configured -> the app silently falls back to STUN-only.
     */
    const val PUSH_TURN_URL = "https://signal-alarm-push.salman61902.workers.dev/api/turn"
    /**
     * v1.19.1 WORKER PAIRING CHANNEL — the two routes a freshly installed,
     * not-yet-linked kid phone uses while the LOCKED Firestore rules deny it
     * every direct database access. /api/pair/register publishes this
     * phone's device doc (incl. its RSA linkPublicKey) through the worker's
     * service account; /api/pair/poll fetches the pending account_link
     * ciphertext the owner sent. Both require a Firebase ID token of this
     * project (anonymous allowed — the worker binds polls to the exact
     * anonymous session that registered the device). See PairLinkClient.
     */
    const val PAIR_REGISTER_URL = "https://signal-alarm-push.salman61902.workers.dev/api/pair/register"
    const val PAIR_POLL_URL = "https://signal-alarm-push.salman61902.workers.dev/api/pair/poll"
    /** v1.22.6 — link diagnostics: the kid phone reports a FAILED account-link
     *  apply (decrypt / sign-in / crash) through the Worker, which stamps the
     *  reason onto the signal doc (service-account write — an anonymous kid
     *  cannot write it under the locked rules) so the owner's watcher shows
     *  the true failure instead of "No response". */
    const val PAIR_REPORT_URL = "https://signal-alarm-push.salman61902.workers.dev/api/pair/report"
    /** v1.21.0 — kid-session pairing: swaps the kid phone's shared-account
     *  session for a custom token carrying { role:"kid", did }. The Worker
     *  gates it with the RULES_KID_READY deploy flag (503 = defer). */
    const val PAIR_TOKEN_URL = "https://signal-alarm-push.salman61902.workers.dev/api/pair/token"
    /** v1.21.0 — base URL of the Worker (no path); the new authenticated
     *  security routes live here: /api/pair/token + /api/key. */
    const val PUSH_BASE_URL = "https://signal-alarm-push.salman61902.workers.dev"
    /**
     * v1.23.54 (RT-C) — THE HTTPS SIGNALING BRIDGE for the kid's realtime
     * sessions. When the kid phone's Firestore gRPC channel dies mid-session
     * on a carrier NAT (the 2026-11-12 CLK-LX2 field failures: 27 relay
     * candidates WRITTEN, zero reads completed, the honest diag could not
     * travel over the dead channel it was reporting), these two plain-HTTPS
     * routes on the Worker are the out-of-band path: /session reads the
     * rt_sessions doc (server truth, same binding as the rules — the did
     * claim must match the doc's targetDid), /write posts the kid's honest
     * kidDiag / status / stopReason (the ONLY fields it accepts, same caps
     * as the kid-aware-9 rules). The kid falls back to these ONLY when the
     * direct wire-only Firestore read fails — the healthy path never pays
     * the extra hop. Owner side never calls them (its Firestore channel is
     * the one that works).
     */
    const val RT_BRIDGE_SESSION_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/rt-bridge/session"
    const val RT_BRIDGE_WRITE_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/rt-bridge/write"
    /**
     * v1.23.55 — THE RECORDINGS UPLOAD BRIDGE (the RT-C cure, applied to
     * the call-recording queue). The kid's chunk / meta / badge-state
     * writes ride the SAME Firestore gRPC channel that dies silently on
     * the BD carrier NAT — which is exactly how recordings ended up
     * "waiting for network" forever (2026-11-12 field report: 2 stuck on
     * CLK-LX2 while earlier ones synced fine). This one plain-HTTPS route
     * on the Worker is the out-of-band path: op=chunk|meta writes the
     * recording docs through the service account (same did binding + caps
     * as the rules), op=state patches the kid's own device-doc badge so
     * the owner's honest "X waiting" line can never freeze stale. The kid
     * falls back to it ONLY when the direct Firestore write fails.
     */
    const val REC_BRIDGE_WRITE_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/rec-bridge/write"
    /**
     * v1.23.59 (RT-D) — THE SIGNALS + PRESENCE LANES of the HTTPS bridge.
     * The 2026-11-13 field report on v1.23.58: a screenshot completes in
     * 1-3 s locally, then the RESULT write rides the same dead gRPC
     * channel (25 s stall -> kick -> 10 s stall -> upload timeout, the
     * JPEG dies in the kid's memory); catch-up's page-0 query is
     * direct-only (an FCM-held ROM waits for the 15-min heartbeat); and
     * the heartbeat's lastSeen write has NO lane at all when the device
     * doc exists in paired state (pair/register answers 409 device_exists
     * by design) — so lastSeen froze and the owner's CHECK banner said
     * "phone is deeply asleep" while the phone was awake and capture-fine.
     * These three plain-HTTPS routes are the out-of-band cures:
     * /api/sig-bridge/write posts the kid's result fields on ITS OWN
     * command doc (encrypted payloads, mediaFieldsBounded caps mirrored),
     * /api/sig-bridge/pending polls the newest 50 commands addressed to
     * this did (dispatch fields only), /api/dev-bridge/write refreshes the
     * caller's OWN device-doc liveness with a server-stamped lastSeen.
     * All three are FALLBACK-only — the healthy path never pays the hop.
     */
    const val SIG_BRIDGE_WRITE_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/sig-bridge/write"
    const val SIG_BRIDGE_PENDING_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/sig-bridge/pending"
    const val DEV_BRIDGE_WRITE_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/dev-bridge/write"

    /**
     * v1.23.60 (RT-E) — THE LIVE-CHUNK UPLOAD LANE, the last direct-only
     * kid write to get its out-of-band escape. The kid's LIVE fallback
     * streams (audio / video / screen) and the file manager's chunked
     * downloads all publish through FirestoreRepository.writeLiveChunk —
     * a plain .set() on the shared gRPC channel that dies silently on the
     * BD carrier NAT. When it stalls, the LIVE card freezes mid-stream
     * and a file download dies halfway while the bytes sit in the kid's
     * memory. This one plain-HTTPS route creates the SAME hybrid-shape
     * chunk docs through the service account (parent-signal did binding,
     * did stamped from the token, create-only, server-stamped
     * createdAt/expiresAt) — see writeLiveChunkResilient for the
     * sticky-lane ladder that keeps a healthy stream on the direct path.
     */
    const val LIVE_BRIDGE_WRITE_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/live-bridge/write"

    /**
     * v1.23.61 (RT-F) — THE OWNER-SIDE READ BRIDGE. Every prior lane
     * rescued the KID's writes; the owner's reads (the last-chance
     * result reads, the realtime answer poll, the LIVE chunk listener)
     * stayed gRPC-only — and the owner rides the same BD carrier NAT.
     * One plain-HTTPS POST with a doc path from a fixed family
     * (signals/<id>, rt_sessions/<id>, devices/<did>), answered with the
     * collection's read whitelist under the same role/ownership binding
     * the write lanes enforce. FALLBACK-ONLY at every call site.
     */
    const val READ_BRIDGE_GET_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/read-bridge/get"

    /**
     * v1.23.61 (audit idea 5) — THE R2 MEDIA LANE (infrastructure;
     * staged activation). /api/media/put uploads one ENCRYPTED blob to
     * the Worker's R2 bucket (create-only, did-bound), /api/media/get
     * streams it back, /api/media/delete sweeps it. The routes answer
     * 503 r2_not_configured until the MEDIA_R2 binding is created —
     * the same staged-activation pattern the RATE_LIMIT_KV binding
     * shipped with in v1.23.6. The app-side MediaLaneClient exists and
     * is parse-tested; the file-manager migration is the next train.
     */
    const val MEDIA_PUT_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/media/put"
    const val MEDIA_GET_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/media/get"
    const val MEDIA_DELETE_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/media/delete"

    /**
     * v1.23.61 (audit idea 7) — the App Check telemetry readout. The
     * Worker counts per-day verdicts (ok / absent / invalid) in KV as
     * each route runs; this owner-only route returns the recent
     * windows so the ENFORCE_APP_CHECK flip becomes a DATA decision
     * instead of a guess.
     */
    const val APPCHECK_STATS_URL =
        "https://signal-alarm-push.salman61902.workers.dev/api/appcheck-stats"

    // v1.21.10 (audit H): RT_STALE_SKIP_MS REMOVED — dead since v1.19.3,
    // when the realtime staleness checks went CLOCK-FREE (they read the
    // rt_sessions doc's terminal status instead of comparing wall clocks;
    // see RealtimeSignaling.readSessionDocStatus). The constant had zero
    // readers and its comment described the pre-v1.19.3 world.
}
