package com.signal.receiver.util

import com.signal.receiver.BuildConfig

/**
 * App-wide constants. Single source of truth for keys, channel IDs, intent actions,
 * Firestore collections, and FCM payload keys.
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

    // --- Local storage file names ---
    const val DIR_PROCESSED = "processed_signals"
    const val DIR_HISTORY = "history"
    const val FILE_PROCESSED = "processed.json"
    const val FILE_HISTORY = "history.json"

    // v1.23.33 (audit M-61): the dead trio DIR_SETTINGS / PREFS_BOOT /
    // PREF_KEY_FCM_REGISTERED is GONE — zero readers repo-wide (verified
    // by grep before deletion; the boot flag they described has been
    // WorkManager's WORK_NAME_TOKEN_REFRESH reality since v1.6).

    // --- WorkManager tags ---
    const val WORK_TAG_TOKEN_REFRESH = "token_refresh"
    const val WORK_NAME_TOKEN_REFRESH = "token_refresh_work"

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

    // --- v1.12.0 FILE MANAGER (real-time browse + chunked download) ---
    /** Max entries per directory listing. Keeps the encrypted JSON well
     *  under the 1 MB Firestore doc limit even with long file names:
     *  500 × ~120 bytes ≈ 60 KB → ~80 KB base64. Bigger folders return the
     *  first 500 (dirs first, then files, both alphabetical) + a truncated
     *  flag so the owner knows to open subfolders instead. */
    const val FILE_LIST_MAX_ENTRIES = 500
    /** One download chunk (raw bytes) before base64 + encryption. 512 KB →
     *  ~683 KB base64 → stays safely under the 1 MB doc limit with the
     *  "enc1:" envelope overhead, and writes/propagates fast. */
    const val FILE_DOWNLOAD_CHUNK_BYTES = 512 * 1024
    /** Largest single file the kid will stream back (20 MB ≈ 40 chunk docs).
     *  Bigger files fail with a clear reason instead of burning quota. */
    const val FILE_DOWNLOAD_MAX_BYTES = 20L * 1024 * 1024
    /** Safety cap in chunks — always > FILE_DOWNLOAD_MAX_BYTES / chunk size. */
    const val FILE_DOWNLOAD_MAX_CHUNKS = 64

    /** v1.16.0 PHOTO PEEK — longest edge of the preview the kid sends back. */
    const val FILE_PEEK_MAX_DIM_PX = 1080
    /** v1.16.0 PHOTO PEEK — the compressed preview must fit ONE chunk with
     *  room to spare (chunk = 512 KB); quality steps down until it does. */
    const val FILE_PEEK_MAX_BYTES = 480 * 1024

    // --- Ambient audio recording ---
    const val AUDIO_DURATION_MIN_SEC = 5
    const val AUDIO_DURATION_MAX_SEC = 300      // AMR-NB ≈ 1 KB/s → ~400 KB base64, safely under the 1 MB doc limit
    const val AUDIO_DURATION_DEFAULT_SEC = 10
    const val DIR_PENDING_AUDIO = "pending_audio"
    const val WORK_NAME_PENDING_AUDIO = "pending_audio_upload"

    // --- LIVE broadcast (near-live chunk streaming) ---
    /** Audio chunk length (WAV, 8 kHz mono 16-bit ≈ 32 KB per chunk).
     *  v1.6.0: 5 s → 2 s — the owner now hears things ~3-4 s after they
     *  happen instead of ~8-10 s. Shorter chunks also cancel faster on STOP. */
    const val LIVE_AUDIO_CHUNK_SEC = 2
    /** Safety caps so a forgotten stream stops by itself (10 min audio). */
    const val LIVE_AUDIO_MAX_CHUNKS = 300   // 300 × 2 s = 10 min
    /** Front-camera cadence — one JPEG every ~1.2 s (was ~3 s + per-frame
     *  camera rebind latency, i.e. one frame every 5-7 s in practice). */
    const val LIVE_VIDEO_FRAME_INTERVAL_MS = 1_200L
    /** ~4.5 min of live video at the 1.2 s cadence, then auto-stop. */
    const val LIVE_VIDEO_MAX_FRAMES = 225
    /** Screen-view cadence — one accessibility screenshot every ~1.5 s.
     *  Kept comfortably above the system's takeScreenshot rate limit;
     *  hitting it just skips that frame (soft retry on the next tick). */
    const val LIVE_SCREEN_FRAME_INTERVAL_MS = 1_500L
    /** ~5 min of live screen, then auto-stop. */
    const val LIVE_SCREEN_MAX_FRAMES = 200
    /** Live-screen frames: downscaled to ≤1080 px on the long side (keeps
     *  on-screen text readable), JPEG kept ≤60 KB so each Firestore write
     *  lands quickly (small docs propagate faster). */
    const val LIVE_SCREEN_MAX_DIM_PX = 1080
    const val LIVE_SCREEN_MAX_RAW_BYTES = 60_000
    const val LIVE_FIELD_STREAM_ID = "liveStreamId"
    /** v1.10.9: how long the service stays foreground AFTER a stream ends
     *  (the "grace warm-hold"). The kid ROM freezes the app process ~30 s
     *  after the last work stops; a frozen process then receives the next
     *  LIVE command 2-6 MINUTES late (measured in the wild on CLK-LX2:
     *  120 s, 277 s, 361 s, 367 s). Staying foreground keeps the process
     *  warm, so a restart inside this window lands in ~2 s, exactly like
     *  the first command of the day. v1.10.8 used 75 s; raised to 4 min
     *  because the wake lock is now released at stream end (the hold is
     *  only the cheap foreground service — no CPU-awake cost). */
    const val LIVE_WARM_HOLD_MS = 240_000L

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

    // --- v1.13.0 COLD-WAKE RETRY -----------------------------------------
    // THE BUG THIS KILLS: after a LONG idle the kid process is deep-frozen.
    // Measured (CLK-LX2): the first push takes 2-6 MINUTES to deliver — but
    // once ANY push penetrates, the process wakes and every following push
    // lands in ~2 s. The old owner flow sent ONE push and failed at 45 s
    // (realtime) or just waited (live), forcing the user to do the manual
    // "stop, tap again, now it works" dance. The owner now re-sends the
    // wake command on a cadence — the manual workaround, automated:
    // whatever push penetrates the frozen process wakes it, and the NEXT
    // fresh push (delivered ~2 s later) starts the session.
    /** Gap between automatic wake re-sends (realtime + live + files). */
    const val WAKE_RETRY_INTERVAL_MS = 25_000L
    /** Realtime / live: up to 7 pushes ≈ 2.5 min of automatic retrying. */
    const val WAKE_RETRY_MAX_PUSHES = 7
    /** File manager: lighter budget (3 pushes ≈ 50 s). */
    const val FILES_WAKE_MAX_PUSHES = 3

    // --- v1.19.10 owner-side LIVE honesty timers ---
    // The kid writes "delivered" the moment it picks the command up, BEFORE
    // the stream service even starts. If no chunk doc lands within this
    // window the stream died on that phone (deep freeze right after pickup,
    // or an OLD kid app whose every chunk write is being refused by the
    // deployed rules and which has no UploadGuard to say so) — the owner
    // closes the session honestly instead of sitting on
    // "starting the stream..." forever.
    const val LIVE_DELIVERED_NO_DATA_MS = 120_000L
    // Data WAS flowing and then went silent for this long (chunk cadence is
    // 1.2-2 s, so this is 20+ missed chunks) — the stream hit its max length
    // or the phone went offline mid-stream. Close as finished instead of
    // leaving a stale "streaming..." card up forever.
    const val LIVE_IDLE_FINISH_MS = 45_000L

    // --- v1.9.0 Notification listener buffer (kid side) ---
    /** On-disk ring buffer of captured notifications: newest 300 kept, older
     *  than 48 h dropped on every write. Feeds the remote NOTIFICATIONS
     *  report; nothing is uploaded live. */
    const val DIR_NOTIF_BUFFER = "notif_buffer"
    const val FILE_NOTIF_BUFFER = "buffer.json"
    const val NOTIF_BUFFER_MAX = 300
    const val NOTIF_BUFFER_TTL_MS = 48 * 60 * 60 * 1000L
    const val NOTIF_TITLE_MAX_CHARS = 120
    const val NOTIF_TEXT_MAX_CHARS = 400

    // --- v1.23.0 AUTOMATIC CALL RECORDER (kid side) ---
    /** Firestore collection holding the store-and-forward recording docs
     *  (meta {recId} + chunks {recId}__c{seq}). NOT covered by the Worker's
     *  TTL sweep — a recording lives there until the OWNER's phone has
     *  received it (the owner's app then deletes the docs). */
    const val FS_COLLECTION_CALL_RECS = "call_recordings"
    /** Kid-side pending dir (filesDir/callrec): {recId}.amr + {recId}.meta
     *  (meta JSON encrypted at rest via PendingAudioCrypto, alias
     *  "callrec_wrap"). A file leaves this dir ONLY after every chunk of
     *  its upload was acked by Firestore — then both local files go. */
    const val DIR_CALLREC = "callrec"
    /** Owner-side local vault (filesDir/callrec_owned): {recId}.amr +
     *  index.json. The cloud copy is deleted only after the audio landed
     *  HERE; entries stay until the owner explicitly deletes them. */
    const val DIR_CALLREC_OWNED = "callrec_owned"
    const val WORK_NAME_CALLREC_UPLOAD = "callrec_upload"
    /** One upload chunk (raw audio bytes) before encryption + base64:
     *  512 KB -> ~683 KB base64 + enc3 envelope stays safely under both the
     *  900 KB rules bound and Firestore's 1 MB doc limit. Same size the
     *  file manager's downloads use. */
    const val CALLREC_CHUNK_BYTES = 512 * 1024
    /** Safety cap in chunks (64 x 512 KB = 32 MB ≈ 7 h of AMR-WB). */
    const val CALLREC_MAX_CHUNKS = 64
    /** Safety cap for a single recording — auto-stops after 2 h so a
     *  forgotten/off-hook-stuck modem can never fill the disk. */
    const val CALLREC_MAX_DURATION_SEC = 7200
    /** MediaRecorder.getMaxAmplitude() runs 0..32767. A whole call whose
     *  sampled max never crossed this floor produced digital silence — the
     *  ROM mutes the mic during calls for third-party apps (an EMUI/AOSP-10
     *  behavior). The kid then flags the meta "silent" so the owner sees
     *  an honest empty-file badge instead of a dead player. */
    const val CALLREC_SILENT_AMPLITUDE = 250
    /** How often the recorder samples maxAmplitude while a call runs. */
    const val CALLREC_AMPLITUDE_POLL_MS = 2_000L
    /** v1.23.11 IN-CALL RESCUE grace: when the current audio source has
     *  produced NOTHING above the silence floor for this long (measured
     *  from the attempt's start), the recorder stops it and re-arms the
     *  next chain source on the SAME call. 8 s = 4 amplitude samples —
     *  long enough that a working source on a connected call shows signal
     *  (someone speaks), short enough that a ROM-muted source costs only
     *  the first seconds of the call instead of the whole call. */
    const val CALLREC_RESCUE_GRACE_MS = 8_000L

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
    /** Newest-N fetched PER PAGE by the catch-up query (v1.22.14: 15 → 50).
     *  Same indexed query shape as the History screen (targetDeviceId +
     *  createdAt DESC) — no new index. One failed realtime session's
     *  wake-retry storm is ~8 non-terminal docs; the old 15-doc single
     *  window lost older undelivered commands to two such storms. The
     *  listener now pages up to 3 × 50 (150 docs, 24 h TTL-bounded). */
    const val CATCHUP_QUERY_LIMIT = 50L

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

    // v1.21.10 (audit H): RT_STALE_SKIP_MS REMOVED — dead since v1.19.3,
    // when the realtime staleness checks went CLOCK-FREE (they read the
    // rt_sessions doc's terminal status instead of comparing wall clocks;
    // see RealtimeSignaling.readSessionDocStatus). The constant had zero
    // readers and its comment described the pre-v1.19.3 world.
}
