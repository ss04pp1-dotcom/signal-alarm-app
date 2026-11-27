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
     *  first 500 + a truncated flag so the owner knows to open subfolders
     *  instead.
     *  Round 2 fix (files#4): doc drift — the truncation window has been
     *  dirs-first then NEWEST-first within each group since v1.23.4 (see
     *  FileBrowser), not "both alphabetical" as this comment still said,
     *  so the shipped 500 are the NEWEST entries. */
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

    /** v1.23.40 ONE-SHOT WAKE NUDGE -------------------------------------*/
    // THE GAP THIS CLOSES (port of the unshipped v1.23.33 post-mortem,
    // riding on the v1.23.39 late-verdict watch): the cold-wake ladder
    // above protects REALTIME and LIVE — but a ONE-SHOT command (screenshot
    // / admin power) got a single FCM push and nothing else. On the same
    // frozen-ROM clock the field measured (CLK-LX2: first push 2-6 MINUTES
    // late, any push that penetrates wakes the process, the next lands in
    // ~2 s), a one-shot that hits the frozen window simply vanished: the
    // owner's 45 s screenshot ceiling expired, the Power card sat on
    // "waiting…" for the 24 h TTL. The nudge is a dedicated wake_nudge
    // SIGNAL (not a re-send of the command — no double execution): its
    // high-priority FCM push wakes the kid, FcmService's presence tick
    // runs catchUp on the spot, and the STILL-WAITING original command
    // dispatches through the normal path. Old kid apps that cannot parse
    // the new type still wake + tick (the presence tick fires for ANY
    // data payload before the parse).
    /** Gap between automatic one-shot wake nudges. */
    const val NUDGE_INTERVAL_MS = 75_000L
    /** Screenshot / power: up to 4 nudges ≈ 5 extra minutes of waking. */
    const val NUDGE_MAX_SENDS = 4

    // --- v1.23.62 (RT-H) THE R2 MEDIA LANE DOWNLOAD -----------------------
    // The file manager's chunked downloads move their PAYLOAD off Firestore
    // (hard 1 MB/doc cap → 512 KB chunks + the 20 MB ceiling) onto the
    // Worker's R2 media lane (/api/media/put|get|delete, activated 2026-11-
    // 16 — deploy #79). One R2 object per chunk, keys "<did>/<signalId>/
    // <seq>" (the Worker enforces the writer's did namespace). The tiny
    // per-chunk NOTIFICATION doc (kind "file", EMPTY data — ~400 bytes via
    // the same writeLiveChunkResilient ladder) keeps the owner's live
    // progress UX and the done-marker settle flow byte-identical to the
    // Firestore lane; only the payload carrier changes.
    /** One R2 chunk (raw bytes) before encryption. 8 MB → ~10.7 MB envelope
     *  string, far under the Worker's 25M-char body cap; 8 puts for a max
     *  file also clears the Worker's 30-puts-per-5-min kid limit easily. */
    const val R2_FILE_CHUNK_BYTES = 8L * 1024 * 1024
    /** Largest single file on the R2 lane (owner assembles in RAM — do not
     *  raise without streaming the assemble to disk first). */
    const val R2_FILE_MAX_BYTES = 64L * 1024 * 1024
    /** Per-chunk R2 upload ceiling on the kid (8 MB on a slow uplink is
     *  honest work; the old 45 s Firestore budget would abort it). */
    const val R2_FILE_PUT_BUDGET_MS = 120_000L
    /** Owner settle window at the done marker for the R2 lane — missing
     *  seqs are PULLED from R2 here, and 8 MB pulls are slow. The old
     *  15 s window only waited for already-delivered chunk docs. */
    const val R2_FILE_SETTLE_BUDGET_MS = 360_000L
    /** The wire suffix that opts a download into the R2 lane (appended to
     *  the command's path, exactly the peek "|pos=<ms>" pattern). */
    const val R2_FLAG_SUFFIX = "|r2=1"
    /** First kid version that understands [R2_FLAG_SUFFIX]. The owner only
     *  appends the flag when the TARGET device's doc reports >= this —
     *  an old kid would jail "path|r2=1" as a literal path and fail. */
    const val R2_MIN_KID_VERSION = "1.23.62"

    /**
     * PURE (JVM-tested) — does the target kid's reported appVersion speak
     * the R2 lane? ANCHORED at the start (flavor suffixes like "-kid"
     * trail; a "v1.23.62" style string is NOT a version this app writes);
     * unparseable/blank/missing versions answer FALSE (the old Firestore
     * lane — never break a download on a version guess).
     */
    fun kidSupportsR2Lane(appVersion: String?): Boolean {
        val m = Regex("""^(\d+)\.(\d+)\.(\d+)""").find(appVersion.orEmpty()) ?: return false
        val (maj, min, pat) = m.destructured
        // Round 2 fix (files#2): a tampered/compromised device doc can carry
        // a version component wider than Int ("99999999999.1.1") — the old
        // toInt() threw NumberFormatException straight into the owner's
        // download coroutine. Unparseable answers FALSE, the documented
        // contract ("never break a download on a version guess").
        val have = listOf(maj, min, pat).mapNotNull { it.toIntOrNull() }
        if (have.size != 3) return false
        val want = R2_MIN_KID_VERSION.split('.').map { it.toInt() }
        // Element-wise compare (Kotlin Lists are not Comparable).
        for (i in have.indices) {
            if (have[i] != want[i]) return have[i] > want[i]
        }
        return true
    }

    /**
     * PURE (JVM-tested) — split an incoming download path into (path, r2).
     * The flag is only recognized at the very END (a legitimate jailed
     * path can never end in "|" — the jail alphabet rejects it).
     */
    fun stripR2Flag(rawPath: String): Pair<String, Boolean> =
        if (rawPath.endsWith(R2_FLAG_SUFFIX))
            rawPath.removeSuffix(R2_FLAG_SUFFIX) to true
        else rawPath to false

    /** PURE (JVM-tested) — the R2 object key for one chunk. */
    fun r2ChunkKey(kidDid: String, signalId: String, seq: Int): String =
        "$kidDid/$signalId/$seq"
}
