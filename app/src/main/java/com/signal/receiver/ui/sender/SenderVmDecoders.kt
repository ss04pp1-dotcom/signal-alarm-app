package com.signal.receiver.ui.sender

import com.signal.receiver.util.PayloadCrypto

// =============================================================================
// v1.22.7 (audit H10 part 3 — god-file split): the ViewModel's remaining
// PURE helpers moved out as top-level functions — payload decoders (usage /
// calls+SMS / notifications / file listings), reason → human-text failure
// mappers, small formatters, and the two self-contained stream/file helper
// classes (ChunkReorderer, DoneMarker/DecodedListing types). Bodies are
// VERBATIM moves; only the visibility changed from private-member to
// internal-top-level so the same-package call sites in SenderViewModel
// resolve unchanged (same technique as SenderVmParsers.kt in v1.22.5).
// Still IN the class on purpose: saveDownloadedFile (uses
// app.contentResolver), unlinkedTargetNote and every observer/collector
// coroutine (they read/write ViewModel state). wavToPcm moved on:
// v1.23.33 (H-21 phase 1) it left with the live-audio engine for
// SenderLiveAudioEngine.kt.
// =============================================================================

/** Round 2 fix (sendervm#2): the reorder buffer's pending-entry ceiling —
 *  see [ChunkReorderer.offer]. 64 is far above any legitimate burst (the
 *  kid uploads 2-3 chunks in parallel) and matches the file lane's own
 *  FILE_DOWNLOAD_MAX_CHUNKS window. */
private const val CHUNK_REORDER_MAX_PENDING = 64

/**
 * v1.21.4 (audit M8): LIVE chunk reorder buffer, one per active stream.
 * Chunks upload in PARALLEL on the kid side (Semaphore 2-3) and arrive
 * in Firestore snapshot order = doc-id LEXICOGRAPHIC — "{sid}__c10"
 * sorts BEFORE "{sid}__c9" — so from seq 10 onward the raw arrival
 * order swapped 2 s audio segments (garbled playback) and jittered
 * video frames. This buffer emits strictly in seq order; after a 3 s
 * stall with the next seq still missing it SKIPS the hole (one short
 * gap beats every later segment playing out of order forever).
 */
internal class ChunkReorderer(private val stallMs: Long = 3_000L) {
    private val lock = Any()
    private val pending = java.util.TreeMap<Int, Pair<String, String>>()
    private var nextSeq = -1
    private var lastEmitAt = 0L

    fun offer(seq: Int, kind: String, data: String): List<Triple<Int, String, String>> {
        val out = mutableListOf<Triple<Int, String, String>>()
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (nextSeq < 0) nextSeq = seq // first chunk defines the base
            if (seq >= nextSeq) pending[seq] = kind to data
            drainLocked(now, out)
            // Round 2 fix (sendervm#2): the skip-forward also fires when the
            // buffer SATURATES. The 3 s stall only bounds `pending` when time
            // passes between offers — a hostile/buggy kid streaming far-ahead
            // seqs (base chunk lost, tail flooding in within the window) grew
            // the buffer without bound; the cap drains it in seq order exactly
            // like a stall, keeping owner-side RAM bounded by the ceiling.
            if (pending.isNotEmpty() &&
                (pending.size > CHUNK_REORDER_MAX_PENDING ||
                    now - lastEmitAt >= stallMs)
            ) {
                // The next expected seq never landed (lost upload or
                // Firestore lag) — skip forward to the lowest pending.
                nextSeq = pending.firstKey()
                drainLocked(now, out)
            }
        }
        return out
    }

    /** v1.21.5 (audit N3): end-of-stream flush — everything still pending
     *  is emitted IN SEQ ORDER (holes skipped) so a lost chunk near the
     *  end no longer strands the tail in the buffer (never played, never
     *  deleted from Firestore) until the idle watchdog kills the
     *  session. Called by endLiveStreamLocally before the collectors
     *  die. */
    fun flush(): List<Triple<Int, String, String>> {
        val out = mutableListOf<Triple<Int, String, String>>()
        synchronized(lock) {
            while (!pending.isEmpty()) {
                val e = pending.firstEntry() ?: break
                out.add(Triple(e.key, e.value.first, e.value.second))
                pending.remove(e.key)
            }
        }
        return out
    }

    private fun drainLocked(now: Long, out: MutableList<Triple<Int, String, String>>) {
        while (true) {
            val e = pending.firstEntry() ?: break
            if (e.key != nextSeq) break
            out.add(Triple(e.key, e.value.first, e.value.second))
            pending.remove(e.key)
            nextSeq++
            lastEmitAt = now
        }
    }
}

/**
 * v1.23.33 (audit M-13 + M-08): the owner-side live-audio PCM queue,
 * lifted VERBATIM out of SenderViewModel's inline ArrayDeque arithmetic
 * (queuedBytes / droppedBytes / livePcmLock) so the byte-ceiling policy
 * is UNIT-TESTABLE — the M-08 overflow ceiling shipped with zero tests
 * because it lived as raw fields inside the ViewModel. Semantics
 * preserved exactly: queued PCM is capped at [maxBytes] (~60 s of
 * 8 kHz 16-bit mono); overflow drops the OLDEST audio (live monitoring
 * wants the RECENT end) but never the chunk that was just offered
 * (size > 1 guard), and once [dropNoticeBytes] (~5 s) has been dropped
 * since the last report, [offer] hands back an honest loss note for the
 * UI instead of a silent gap. Thread-safe on its own lock: the Firestore
 * snapshot thread offers, the pump thread polls, Main clears.
 */
internal class CappedPcmQueue(
    private val maxBytes: Long,
    private val dropNoticeBytes: Long,
) {
    private val lock = Any()
    private val q = ArrayDeque<ByteArray>()
    private var droppedBytes = 0L

    /** Bytes currently queued (exposed for tests + honest UI stats). */
    var queuedBytes = 0L
        private set

    fun size(): Int = synchronized(lock) { q.size }

    /**
     * Enqueue one decoded PCM chunk. Returns an overflow note for the UI
     * when enough audio was dropped since the last note (~5 s at 8 kHz
     * 16-bit mono = 16,000 bytes/s), else null.
     */
    fun offer(pcm: ByteArray): String? {
        var note: String? = null
        synchronized(lock) {
            queuedBytes += pcm.size
            q.addLast(pcm)
            while (queuedBytes > maxBytes && q.size > 1) {
                val dropped = q.removeFirst()
                queuedBytes -= dropped.size
                droppedBytes += dropped.size
            }
            if (droppedBytes >= dropNoticeBytes) {
                note = "audio lost in transit (~" + (droppedBytes / 16_000) +
                    " s) — sender outrunning playback"
                droppedBytes = 0L
            }
        }
        return note
    }

    /** Take the oldest queued chunk (null when empty). */
    fun poll(): ByteArray? = synchronized(lock) {
        q.removeFirstOrNull()?.also { queuedBytes -= it.size }
    }

    /** End-of-stream reset (called by the Main-thread stop path). */
    fun clear() = synchronized(lock) {
        q.clear()
        queuedBytes = 0L
        droppedBytes = 0L
    }
}

/** v1.10.7: human "when" for a recovered report. */
internal fun formatReportAge(deliveredAtMs: Long, createdAtMs: Long): String {
    val t = if (deliveredAtMs > 0) deliveredAtMs else createdAtMs
    if (t <= 0) return "from a previous request"
    val min = (System.currentTimeMillis() - t) / 60_000L
    return when {
        min < 1 -> "that just landed"
        min < 60 -> "from $min min ago"
        min % 60 == 0L -> "from ${min / 60} h ago"
        else -> "from ${min / 60} h ${min % 60} min ago"
    }
}

/** Encrypted payload -> ordered app-usage rows (null = undecodable). */
internal fun decodeUsageReport(payload: String): List<UsageAppEntry>? = runCatching {
    val bytes = PayloadCrypto.decodePayload(payload) ?: return null
    val arr = org.json.JSONArray(String(bytes, Charsets.UTF_8))
    List(arr.length()) { i ->
        val o = arr.getJSONObject(i)
        UsageAppEntry(
            app = o.optString("app"),
            pkg = o.optString("pkg"),
            minutes = o.optLong("min"),
            lastUsedMs = o.optLong("last"),
        )
    }
}.getOrNull()

/** Reason-aware failure text for the APP USAGE request. */
internal fun usageFailureText(reason: String?): String = when (reason) {
    "usage_access_missing" ->
        "App usage failed — on the OTHER phone open Settings, search \"Usage " +
            "access\" (Special app access), and allow it for this app. One time only."
    "usage_report_failed" ->
        "The other phone could not read its usage data. Try again."
    else ->
        "App usage request failed on the other phone."
}

/** Reason-aware failure text for the remote LOCK. */
internal fun lockFailureText(reason: String?): String = when (reason) {
    "device_admin_missing" ->
        "Lock failed — the Protection (device admin) is not active on the other " +
            "phone. On THAT phone open this app's Setup screen and activate the " +
            "\"Protection Against Removal\" card. If its Activate dialog is " +
            "refused, use the Open Device Admin List button there and flip the " +
            "toggle in Settings."
    "lock_failed" ->
        "The other phone refused the lock command. Try again."
    else ->
        "Lock command failed on the other phone."
}

/** v1.23.19 SECURITY POWERS: failure text for the remote PIN change.
 *  v1.23.88: the new honest "password_change_locked" reason — verified
 *  against the REAL AOSP android-10.0.0_r41
 *  DevicePolicyManagerService.resetPassword source this round: since
 *  Android 7 (N) a PLAIN device admin's resetPassword throws
 *  SecurityException("Cannot change current password") whenever a lock
 *  is ALREADY set (isLockScreenSecureUnchecked) — no PIN retry can ever
 *  beat that, and only device-owner privilege (granted via ADB/MDM
 *  provisioning, not from the phone) could. The old blanket
 *  "password_rejected → try a different one" advice sent the owner
 *  re-sending PINs at a phone whose system had refused the category. */
internal fun pinFailureText(reason: String?): String = when (reason) {
    "device_admin_missing" ->
        "Password change failed — the device admin is not active on the other " +
            "phone. On that phone: its Setup screen's \"Protection Against " +
            "Removal\" card (if the Activate dialog refuses: the Open Device " +
            "Admin List button, then flip the toggle). Locking still works."
    "password_change_locked" ->
        "That phone ALREADY has a screen lock (PIN/pattern) set. Android 7+ " +
            "forbids any app — including its device admin — from REPLACING an " +
            "existing lock remotely; the system refused it before your PIN was " +
            "even checked, so a different PIN cannot help. This power works " +
            "only on a phone with no lock set. Lock / wipe / camera block are " +
            "unaffected."
    "password_rejected" ->
        "The other phone refused that PIN (its password policy refused it). " +
            "Try a different one — 4-16 letters/digits."
    "password_invalid" ->
        "That PIN did not arrive intact (invalid format). Try sending it again."
    else ->
        "Password change failed on the other phone."
}

/** v1.23.19 SECURITY POWERS: failure text for the remote wipe. */
internal fun wipeFailureText(reason: String?): String = when (reason) {
    "device_admin_missing" ->
        "Wipe failed — the device admin is not active on the other phone " +
            "(its Setup screen's \"Protection Against Removal\" card; if the " +
            "Activate dialog refuses: the Open Device Admin List button, then " +
            "flip the toggle)."
    "wipe_failed" ->
        "The other phone refused the wipe command. Try again."
    else ->
        "Wipe command failed on the other phone."
}

/** v1.23.19: watch-login timestamp for the Security Powers card
 *  (epoch ms → "6 Nov, 16:15"; blank for non-positive input). */
internal fun formatUnlockTime(ms: Long): String {
    if (ms <= 0) return ""
    return runCatching {
        java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.ENGLISH)
            .format(java.util.Date(ms))
    }.getOrDefault("")
}

/**
 * v1.23.88 (the "HD copy eshechhe kintu shobi onek chhoto" round) — the
 * POWER-OF-TWO sample rule behind [decodeBase64Bitmap], lifted out as a
 * PURE function so the JVM suite can pin the card/viewer decode table.
 * BitmapFactory's inSampleSize only accepts powers of two, so a decode
 * "ceiling" is really a LADDER: the returned sample brings the photo's
 * longer side to <= ceiling, but any side between ceiling/2+1 and
 * ceiling lands at HALF the ceiling after quantization. THE FIELD TRAP
 * this pins (the owner's 2026-11-20 screenshots): the v1.23.87 viewer
 * ceiling of 2048 px decoded the back lens's 2304 px HD copy at sample 2
 * = 1152 px — the FULL-SCREEN viewer showed the SAME pixels as the
 * 1280-ceiling card, so the HD copy looked "still so small" even after
 * the honest "1728x2304 · 3.1 MB · HD copy" size line. The v1.23.88
 * viewer ceiling of 4608 puts every sensor class up to 16 MP (2304 /
 * 2448 / 2560 / 3072 / 3264 / 4000 / 4608 px) at sample 1 — the viewer
 * decodes them NATIVE.
 */
internal fun stillDecodeSampleSize(longSide: Int, ceiling: Int): Int {
    if (longSide <= 0 || ceiling <= 0) return 1
    var sample = 1
    while (longSide / sample > ceiling) sample *= 2
    return sample
}

/** Encrypted payload -> (calls, sms) rows (null = undecodable). */
internal fun decodeCallsSmsReport(payload: String): Pair<List<CallEntry>, List<SmsEntry>>? =
    runCatching {
        val bytes = PayloadCrypto.decodePayload(payload) ?: return null
        val o = org.json.JSONObject(String(bytes, Charsets.UTF_8))
        val calls = ArrayList<CallEntry>()
        val arr = o.optJSONArray("calls")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                calls.add(
                    CallEntry(
                        number = c.optString("n"),
                        name = c.optString("name"),
                        ts = c.optLong("ts"),
                        durSec = c.optLong("dur"),
                        type = c.optString("type"),
                    )
                )
            }
        }
        val sms = ArrayList<SmsEntry>()
        val sarr = o.optJSONArray("sms")
        if (sarr != null) {
            for (i in 0 until sarr.length()) {
                val s = sarr.getJSONObject(i)
                sms.add(
                    SmsEntry(
                        address = s.optString("a"),
                        body = s.optString("b"),
                        ts = s.optLong("ts"),
                        box = s.optString("box"),
                    )
                )
            }
        }
        calls to sms
    }.getOrNull()

/** Reason-aware failure text for the CALLS + SMS request. */
internal fun callsSmsFailureText(reason: String?): String = when (reason) {
    "callsms_permission_missing" ->
        "Calls + SMS failed — on the OTHER phone open this app's Setup screen " +
            "and grant the \"Calls & SMS\" card (Allow both permissions). One time only."
    "callsms_report_failed" ->
        "The other phone could not read its calls/SMS. Try again."
    else ->
        "Calls + SMS request failed on the other phone."
}

/** Encrypted payload -> notification rows, newest first (null = undecodable). */
internal fun decodeNotifReport(payload: String): List<NotifEntry>? = runCatching {
    val bytes = PayloadCrypto.decodePayload(payload) ?: return null
    val arr = org.json.JSONArray(String(bytes, Charsets.UTF_8))
    List(arr.length()) { i ->
        val o = arr.getJSONObject(i)
        NotifEntry(
            app = o.optString("app"),
            pkg = o.optString("pkg"),
            title = o.optString("title"),
            text = o.optString("text"),
            ts = o.optLong("ts"),
        )
    }
}.getOrNull()

/** Reason-aware failure text for the NOTIFICATIONS request. */
internal fun notifFailureText(reason: String?): String = when (reason) {
    "notif_listener_disabled" ->
        "Notification report failed — on the OTHER phone open Settings, search " +
            "\"Notification access\", and allow it for this app. One time only."
    "notif_report_failed" ->
        "The other phone could not read its notification buffer. Try again."
    else ->
        "Notification report request failed on the other phone."
}

/** "1:23" / "0:07" — shared by the seeking status and the slider labels. */
internal fun formatPosMs(ms: Long): String {
    val total = (ms.coerceAtLeast(0L) / 1000L)
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

/**
 * v1.17.0: the peek done-marker JSON, parsed once in
 * SenderViewModel.collectPeekChunks. kind/durMs/w/h/posMs are absent on old
 * kids — the opt defaults keep those answers byte-compatible with v1.16.0.
 */
internal data class DoneMarker(
    val name: String,
    val size: Long,
    val chunks: Int,
    val kind: String,
    val durMs: Long,
    val w: Int,
    val h: Int,
    val posMs: Long,
)

/** Decrypt + parse a file listing payload. */
internal data class DecodedListing(
    val path: String, val root: String,
    val total: Int, val truncated: Boolean,
    val entries: List<FileEntry>,
)

/**
 * v1.23.33 (audit L-15): one boundary for remote listing names — path
 * separators and parent hops become spaces, control characters are
 * stripped, over-long names are cut. Returns null when nothing safe
 * remains.
 */
internal fun sanitizeEntryName(raw: String): String? {
    val cleaned = raw
        .replace("/", " ")
        .replace("\\", " ")
        .replace(Regex("[\\u0000-\\u001f]"), "")
        .trim()
        .replace(Regex("\\s+"), " ")
    // "." / ".." as a WHOLE name are parent hops, not names — dots inside a
    // real filename ("photo.jpg") are kept.
    if (cleaned.isBlank() || cleaned == "." || cleaned == "..") return null
    return cleaned.take(255)
}

internal fun decodeFileList(payload: String): DecodedListing? = runCatching {
    val bytes = PayloadCrypto.decodePayload(payload) ?: return null
    val o = org.json.JSONObject(String(bytes, Charsets.UTF_8))
    val arr = o.optJSONArray("entries") ?: return null
    val entries = ArrayList<FileEntry>(arr.length())
    val dirPath = o.optString("path")
    for (i in 0 until arr.length()) {
        val e = arr.getJSONObject(i)
        // v1.23.33 (audit L-15): a remote listing name used to be joined
        // into a navigation path UNVALIDATED — "../..", a leading "/" or
        // control chars from a hostile/buggy kid could steer the file
        // browser. The kid-side jail still stops actual reads; this stops
        // the SPOOF at the decode boundary. Display name only, never a path.
        val name = sanitizeEntryName(e.optString("n")) ?: continue
        entries.add(
            FileEntry(
                name = name,
                path = if (dirPath.endsWith("/")) "$dirPath$name" else "$dirPath/$name",
                isDir = e.optBoolean("d"),
                size = e.optLong("s"),
                lastModified = e.optLong("m"),
            )
        )
    }
    DecodedListing(
        path = dirPath,
        root = o.optString("root"),
        total = o.optInt("total", entries.size),
        truncated = o.optBoolean("truncated"),
        entries = entries,
    )
}.getOrNull()

/** Reason-aware failure text for the FILE MANAGER. */
internal fun fileFailureText(reason: String?): String = when (reason) {
    "file_access_missing" ->
        "File manager failed — on the OTHER phone open this app, Setup, " +
            "item \"10. All Files Access\", and allow it (Settings → Apps → " +
            "the app's entry — \"Google Play service\" on the kid phone, " +
            "\"Signal Receiver\" on an owner phone — then Permissions → " +
            "Files and media → Allow management " +
            "of all files). One time only."
    "file_path_rejected" ->
        "That path was rejected on the other phone. Go back and reopen the folder."
    "file_read_failed" ->
        "The other phone could not read that file (moved or protected). Try again."
    // v1.23.70 (audit #25): a genuinely EMPTY file is not a read failure —
    // the kid now reports it honestly instead of the misleading
    // file_read_failed.
    "file_empty" ->
        "That file is empty (0 bytes) — there is nothing to download."
    "file_too_large" ->
        // v1.23.70 (audit #25): the honest lane-aware cap — the R2 media
        // lane (v1.23.62) carries up to 64 MB; only an older kid app is
        // still on the 20 MB Firestore lane.
        "That file is larger than the download cap (64 MB on an up-to-date " +
            "phone, 20 MB on an older app). Open it from a smaller copy if you " +
            "need it."
    "file_upload_failed" ->
        "The other phone lost its connection while streaming the file. Try again."
    "file_browse_failed" ->
        "The other phone could not read that folder (permission revoked or " +
            "folder deleted). Try again."
    "overlay_permission_missing" ->
        "File manager failed — on the OTHER phone enable \"Display over other " +
            "apps\" for this app (Setup item 0.2)."
    "image_unsupported" ->
        "That format is not previewable yet (HEIC etc.) — use DOWNLOAD for " +
            "this file."
    "image_decode_failed" ->
        "The other phone could not decode that image (corrupted or an " +
            "unreadable format). Try DOWNLOAD instead."
    "media_read_failed" ->
        "The other phone could not read that media file (corrupt container " +
            "or an unsupported codec). Try DOWNLOAD instead."
    "file_peek_launch_failed", "file_service_start_failed" ->
        "Could not start the preview on the other phone. Try again."
    else ->
        "File manager request failed on the other phone."
}

/** Rough mime guess so gallery/file apps preview the download nicely. */
internal fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "bmp" -> "image/bmp"
    "heic" -> "image/heic"
    "mp4" -> "video/mp4"
    "3gp" -> "video/3gpp"
    "mkv" -> "video/x-matroska"
    "webm" -> "video/webm"
    "mp3" -> "audio/mpeg"
    "m4a" -> "audio/mp4"
    "aac" -> "audio/aac"
    "wav" -> "audio/wav"
    "amr" -> "audio/amr"
    "ogg" -> "audio/ogg"
    "pdf" -> "application/pdf"
    "txt" -> "text/plain"
    "json" -> "application/json"
    "doc" -> "application/msword"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "xls" -> "application/vnd.ms-excel"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    "zip" -> "application/zip"
    "apk" -> "application/vnd.android.package-archive"
    else -> "application/octet-stream"
}

/** Fresh short session id (no dashes — friendly to Firestore doc ids). */
internal fun newRtSessionId(): String =
    java.util.UUID.randomUUID().toString().replace("-", "").take(20)
