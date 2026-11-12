package com.signal.receiver.util

/**
 * v1.23.33 (audit M-61, cosmetic phase): this domain object was split out
 * of the 515-line Constants god-file — same package, same values, single
 * source of truth per feature domain. `Constants` keeps the cross-cutting
 * wire protocol + app shell; feature constants live next to their domain.
 */
object LiveStream {
    // --- LIVE broadcast (near-live chunk streaming) ---
    /** Audio chunk length (WAV, 8 kHz mono 16-bit ≈ 32 KB per chunk).
     *  v1.6.0: 5 s → 2 s — the owner now hears things ~3-4 s after they
     *  happen instead of ~8-10 s. Shorter chunks also cancel faster on STOP. */
    const val LIVE_AUDIO_CHUNK_SEC = 2
    /** v1.23.53 (RT-B): LIVE audio cap raised 10 min -> 30 min — the same
     *  "auto off" complaint, the cloud-chunk sibling of the realtime cap.
     *  It stays a CAP (unlike realtime, now cap-less via the orphan guard)
     *  because every 2 s chunk is a Firestore WRITE + later delete on the
     *  free tier: a forgotten overnight stream at 18K writes/h would eat
     *  the daily quota and take SIGNALING down with it. 30 min = 900
     *  chunks ≈ 29 MB per session, 3× the old ceiling. Realtime (direct
     *  P2P, zero cloud writes) has no such budget and no such cap. */
    const val LIVE_AUDIO_MAX_CHUNKS = 900   // 900 × 2 s = 30 min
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
}
