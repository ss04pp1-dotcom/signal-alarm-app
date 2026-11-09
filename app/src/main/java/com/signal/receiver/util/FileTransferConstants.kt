package com.signal.receiver.util

/**
 * v1.23.33 (audit M-61, cosmetic phase): this domain object was split out
 * of the 515-line Constants god-file — same package, same values, single
 * source of truth per feature domain. `Constants` keeps the cross-cutting
 * wire protocol + app shell; feature constants live next to their domain.
 */
object FileTransfer {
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
}
