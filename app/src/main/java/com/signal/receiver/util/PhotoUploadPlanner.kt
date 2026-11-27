package com.signal.receiver.util

/**
 * v1.23.74 (the "network full but photos won't upload" field fix) — THE
 * PHOTO UPLOAD FALLBACK PLANNER.
 *
 * THE FIELD SHAPE (the owner's 2026-11-19 06:24 screenshot, v1.23.73):
 * 4G bars full, the SCREENSHOT arrived and its cloud copy deleted fine,
 * but the stealth snapshot answered "photos were taken ... could not be
 * uploaded — its internet connection was too slow or dropped". Both
 * captures ride the same HTTPS bridge (the BD-NAT disease makes
 * BRIDGE_NOW the kid phone's permanent planner verdict), and the photo
 * is simply the FATTEST capture payload the app ships: ~240 KB raw JPEG
 * -> ~320 KB Base64 -> ~440 KB enc3 envelope, vs the screenshot's
 * downscaled frame. On a congested BD 4G uplink (~60-100 kbps effective)
 * that envelope legitimately needs 35-60 s of pure transfer — the photo
 * bridge's v1.23.65 whole-call ceiling (40 s) killed the write
 * mid-transfer while OkHttp's own writeTimeout (30 s GAP-based) kept
 * declaring the link alive, because a trickling uplink resets the gap
 * clock on every socket write. "Full bars" says nothing about uplink
 * throughput.
 *
 * THE LADDER this planner owns (kid side, per lens):
 *   attempt 1 — full-quality envelope at the RAISED ceiling
 *     ([BRIDGE_A1_INNER_MS] / [BRIDGE_A1_OUTER_MS]): the honest
 *     slow-link budget. At ~100 kbps the ~440 KB envelope + TLS + the
 *     worker hop fits; this alone cures the field case.
 *   on TIMEOUT — the link proved SLOW, not dead: shrink the JPEG to
 *     [SHRINK_TARGET_BYTES] raw (~200 KB envelope) and retry once at
 *     [BRIDGE_A2_INNER_MS]. A smaller photo beats no photo.
 *   on FAST REJECT — the worker answered quickly (4xx / 5xx / auth /
 *     rate): payload size is irrelevant, so the retry reuses the SAME
 *     bytes after a short settle ([REJECT_RETRY_SETTLE_MS]) for
 *     transient blips and rate windows.
 *
 * THE HONEST REASONS: a lens that still fails reports
 * "front_upload_timeout" / "back_upload_timeout" (slow link) instead of
 * the blanket "front_upload_failed" (server refused), and the
 * both-lenses-failed marker carries "photo_upload_timeout" — the
 * owner's banner can finally say "internet too slow for photos"
 * truthfully instead of guessing between setup and network.
 *
 * TIMEOUT vs REJECT classification: the shared transport folds every
 * OkHttp failure into an empty body (the postJson contract every lane
 * already depends on), so the one honest signal left is HOW LONG the
 * attempt ran — callTimeout fires AT the budget, readTimeout gaps land
 * in the same region on a slow link, while a refusal answers well
 * inside it. [classify] pins that boundary; [FAST_FAIL_SLACK_MS] covers
 * the encrypt headroom + the worker's own answering time.
 *
 * PURE KOTLIN (zero Android imports) so the boundaries are pinned by
 * the JVM suite — the CaptureUploadPlanner discipline.
 */
object PhotoUploadPlanner {

    /** Attempt 1 (full quality) whole-call transport ceiling. */
    const val BRIDGE_A1_INNER_MS = 60_000L

    /** Attempt 1 ladder-level outer bound — encrypt headroom above the
     *  inner (the ScreenshotBridgeBudgetTest discipline: the transport's
     *  callTimeout must never become the effective killer while the
     *  ladder's budget still has room). */
    const val BRIDGE_A1_OUTER_MS = 65_000L

    /** Attempt 2 (shrunk on timeout / same bytes on reject) ceiling. */
    const val BRIDGE_A2_INNER_MS = 45_000L

    /** Attempt 2 outer bound. */
    const val BRIDGE_A2_OUTER_MS = 50_000L

    /** A failure this close to the budget's end counts as a timeout
     *  (the worker's answering time + the encrypt headroom). */
    const val FAST_FAIL_SLACK_MS = 5_000L

    /** Settle before the fast-reject retry (rate windows / 5xx blips). */
    const val REJECT_RETRY_SETTLE_MS = 3_000L

    /** The shrunk-retry target RAW JPEG size (pre-Base64, pre-crypto). */
    const val SHRINK_TARGET_BYTES = 150_000

    /** JPEG quality ladder for the shrink (start, step -10, floor). */
    const val SHRINK_QUALITY_START = 55
    const val SHRINK_QUALITY_MIN = 35

    /** One downscale pass if the quality ladder alone cannot reach the
     *  target (this is a rescue, not a diet — one pass keeps the retry
     *  snappy and ~0.56x the area is always enough from <= 240 KB). */
    const val SHRINK_DOWNSCALE_FACTOR = 0.75f

    // =========================================================================
    // v1.23.83 (the "full-resolution photo" round) — THE HD LANE CONSTANTS.
    //
    // THE OWNER'S ASK (2026-11-20): the front/back camera photos were being
    // downscaled to 1600 px and ~240 KB. That diet exists for ONE reason:
    // the preview photo rides the Firestore COMMAND DOC, and two lenses +
    // the signal fields must fit the 1 MiB document cap. That ceiling can
    // never hold a real 12 MP JPEG (3-5 MB) — so the HD copy rides a
    // DIFFERENT carrier: the Worker's R2 media lane (MEDIA_MAX_BODY_CHARS
    // = 25 M chars ≈ 18.7 MB binary per object, free tier, quota-free),
    // and the doc only ever carries a ~60-char REFERENCE key. The preview
    // (fast, small, old-app compatible) still lands exactly as before; the
    // HD original uploads right after it and REPLACES the saved copy on
    // the owner's phone when it arrives.
    // =========================================================================

    /** First kid version that uploads HD photo copies to R2. The owner only
     * arms the HD watcher when the TARGET device's doc reports >= this —
     * an old kid never writes refs and the watcher would be a wasted
     * listener (the FileTransfer.R2_MIN_KID_VERSION gate discipline). */
    const val HD_MIN_KID_VERSION = "1.23.83"

    /** HD attempt 1 (the camera's ORIGINAL JPEG bytes, verbatim) whole-call
     * transport ceiling. A ~3-5 MB envelope on a ~200 kbps BD 4G uplink
     * legitimately needs 2-4 minutes; 240 s covers every link the small
     * photo's own 60 s ladder could carry ~440 KB through. */
    const val HD_PUT_A1_MS = 240_000L

    /** HD attempt 2 (a quality-85 re-encode of the SAME full resolution)
     * ceiling — smaller bytes, tighter budget; a slower link than this
     * falls to A3. */
    const val HD_PUT_A2_MS = 180_000L

    /** v1.23.87 (the "shudhu 1 ta HD photo ashe" round): HD attempt 3 —
     * the LAST-CHANCE rung. The v1.23.85 A2 rescue capped a monster at
     * 4096 px / q85 (~1.5-2.5 MB), which still needs a sustained
     * ~70-110 kbps uplink for its whole 180 s — on the rural BD links the
     * owner's kid phone actually lives on, the SECOND lens's A2 dies with
     * the front's smaller envelope already landed: exactly the field
     * report "shudhu 1 ta high resolution er photo ashe". A3 re-encodes
     * at 2560 px / q82 (~500-900 KB) — a payload a ~30-40 kbps link can
     * genuinely carry inside 150 s. 2560 px is still 1.6x the 1600 px
     * preview's LINEAR resolution (2.56x the pixels) — a photo that
     * ARRIVES beats a 4096 px one that never does (the same honesty the
     * v1.23.85 cap was built on). Never runs unless A1 AND A2 both
     * failed, so a healthy link never sees it. */
    const val HD_PUT_A3_MS = 150_000L

    /** The ref-field write budget (a ~60-char string; 20 s is generous). */
    const val HD_REF_WRITE_MS = 20_000L

    /** The re-encode quality of HD attempt 2. The RESOLUTION never drops
     * below what the camera gave (capped at [HD_A2_MAX_DIM_PX] only for
     * 16 MP+ monsters — v1.23.85) — only the JPEG quality of a photo that
     * already proved too fat for the link at its camera-native quality. */
    const val HD_A2_QUALITY = 85

    /** v1.23.87: the A3 re-encode's quality — see [HD_PUT_A3_MS]. */
    const val HD_A3_QUALITY = 82

    /** v1.23.85 (the "back camera high resolution ashe na" round): the
     * A2 rescue re-encode's RESOLUTION CEILING — 4096 px on the longest
     * side. WHY: the v1.23.83 A2 re-encoded at the SAME resolution, so a
     * 50-108 MP back camera (a 6-15 MB JPEG) was still a 4-10 MB envelope
     * after the quality drop — on a BD 4G uplink that burns the whole
     * 180 s A2 budget and the HD copy NEVER lands (the exact field
     * report: the front camera's smaller JPEG arrives, the back camera's
     * monster does not, while the owner was told "full-resolution copies
     * upload in the background"). 4096 px is still 2.56x the preview's
     * 1600 px LINEAR resolution (6.5x the pixel count) — a genuinely
     * clear photo that actually ARRIVES beats a full-sensor photo that
     * never does. Cameras at or below 4096 px (every phone <= 16 MP 4:3)
     * are untouched by the cap. */
    const val HD_A2_MAX_DIM_PX = 4096

    /** v1.23.87: the A3 rung's resolution ceiling — see [HD_PUT_A3_MS].
     * Pinned ABOVE the preview lane's 1600 px so the last-chance rung is
     * always a real upgrade over the standard copy it rescues. */
    const val HD_A3_MAX_DIM_PX = 2560

    /** v1.23.85: the verbatim-attempt byte ceiling. Above this the original
     * JPEG is never even encrypted-verbatim: a 12-20 MB monster (100 MP+
     * sensors) costs a ~40-60 MB in-memory envelope chain (AES ct + base64
     * String) — an OOM risk on 2-3 GB kid phones (the encrypt's runCatching
     * folds an OOM into "skipping the HD copy", another silent never-lands
     * path) — and no uplink that could not carry a 12 MB envelope in 240 s
     * is going to carry a 20 MB one. The guard ladder below takes it from
     * the top instead. 12 MB ~= a 40-50 MP JPEG — every normal camera keeps
     * the verbatim happy path. */
    const val HD_VERBATIM_MAX_BYTES = 12_000_000

    /** v1.23.85: the CPU wake-lock budget for the whole HD ladder (2 lenses
     * x (240 s + 180 s) + 4 ref writes ~= 920 s worst case + margin). The
     * capture chain's own 480 s lock expired mid-back-HD on slow links —
     * doze suspended the CPU mid-transfer, the socket stalled, and the
     * BACK lens (always the second upload) died while the front's smaller
     * envelope had already landed. Re-armed to this budget right before
     * the ladder starts (CameraService.rearmWakeLockForHd). */
    const val HD_WAKELOCK_MS = 1_300_000L

    /** The guard-path re-encode quality for monsters: a 100 MP-class JPEG
     * can exceed the Worker's 25 M-char envelope cap on its own; decode +
     * rotate + re-encode at 90 keeps the full pixel count under the cap. */
    const val HD_GUARD_QUALITY = 90

    /** The envelope-size guard: the Worker refuses data >= 25,000,000
     * chars (bad_field). The honest app re-encodes before ever sending a
     * envelope at or above this bound (20 M leaves headroom for the JSON
     * framing). */
    const val HD_ENVELOPE_MAX_CHARS = 20_000_000

    /** The owner's HD watcher ceiling: the kid's worst-case HD ladder is
     * v1.23.87: 2 lenses x (240 s + 180 s + 150 s) + 4 ref writes =
     * 1220 s — the ceiling covers it whole (the unit test pins this
     * inequality) so the owner never retires while the kid is still
     * honestly fighting a slow link. After this the watcher retires with
     * the honest per-lens verdict — the preview copy stays saved, the
     * R2 object (if any) TTL-sweeps after 7 days. */
    const val HD_OWNER_WATCH_MS = 1_260_000L

    /** One lens's upload outcome. */
    enum class Kind { OK, TIMEOUT, REJECTED }

    /**
     * v1.23.78 (the "full network but the relay refused the photo
     * upload" field round): one lens's upload outcome PLUS the relay's
     * honest refusal token when it refused ([Kind.REJECTED] only — a
     * TIMEOUT is a link verdict and carries no token). Null token on a
     * REJECTED = an unmapped/unknown refusal (the owner text stays on
     * the generic "the relay refused" line, which is still true).
     */
    data class Outcome(val kind: Kind, val refusalToken: String? = null) {
        companion object {
            val OK = Outcome(Kind.OK)
            val TIMEOUT = Outcome(Kind.TIMEOUT)
            fun rejected(token: String? = null) = Outcome(Kind.REJECTED, token)
        }
    }

    /**
     * v1.23.78: map the Worker's sig-bridge error string to a compact
     * token the kid can append to its per-lens / set reasons (64-char
     * cap on frontPhotoError/backPhotoError/failReason — every composed
     * token below fits with room to spare). Null = unmapped: keep the
     * plain "*_upload_failed" reason.
     */
    fun refusalToken(workerError: String?): String? = when {
        workerError == null -> null
        workerError.contains("rate_limited") -> "rate_limited"
        workerError.contains("not_found") -> "gone"
        workerError.contains("bad_field") -> "too_large"
        workerError.contains("app_check") -> "app_check"
        workerError.contains("unauthorized") -> "auth"
        workerError.contains("forbidden") -> "auth"
        // v1.23.79 (the "full network tarporo eita bole" round 2): the
        // 2026-11-20 04:02 field pair — a photo refusal AND a screenshot
        // upload failure 11 s apart on a perfect network — both landed on
        // banner texts that GUESSED, because the Worker's remaining error
        // strings were unmapped. A refusal whose token is null folds into
        // the OLD combined "too slow or the relay refused" line, which
        // sent the owner chasing a network problem that was not there.
        // The three stragglers the Worker has answered with since v1.23.59
        // and nothing ever mapped: internal_error (the Worker's OWN
        // Firestore write failed — its storage hiccuped; a relay-side
        // problem, not the kid's network, and usually transient),
        // nothing_to_write (a schema-empty write — a client bug,
        // deterministic) and "Invalid JSON body" (a transport-corrupted
        // body — deterministic from this side's view).
        workerError.contains("internal_error") -> "worker_error"
        // v1.23.81 (the quota round): the Worker's HONEST quota verdict —
        // Firestore's free daily quota answered 429 "Quota exceeded." to
        // every read on 2026-11-20 (proven live with wrangler tail), the
        // photo/screenshot uploads died inside the Worker's read-first
        // step while the banner said "its storage write failed — wait a
        // few minutes" (a lie for a DAILY quota). Deterministic: retries
        // cannot help until the Pacific-midnight reset, so the ladder
        // skips them and the owner's banner says what actually happened.
        workerError.contains("quota_exhausted") -> "quota"
        workerError.contains("nothing_to_write") -> "empty"
        workerError.contains("Invalid JSON") -> "bad_payload"
        else -> null
    }

    /**
     * v1.23.78: may the ladder RETRY the same lens after the relay
     * refused with this token? rate_limited is deterministic inside the
     * 5-min window — a 3 s settle retry just burns another budget slot
     * and another owner-side wait; gone means the command doc no longer
     * exists (nothing left to write to); too_large is a deterministic
     * field-cap refusal (the same bytes can never fit). Everything else
     * (app_check / auth / internal errors / unmapped) stays retryable —
     * one settle retry is cheap and genuinely catches transient
     * windows.
     * v1.23.79: empty joins the deterministic set (a schema-empty write
     * is a client bug — the same empty write cannot succeed). bad_payload
     * STAYS retryable: the Worker answered 400 on this exact body, but a
     * transport-torn body is a one-off from this side's view and one
     * same-bytes retry after the settle catches the torn write; the
     * retry's failure is what proves the corruption deterministic.
     */
    fun retryAfterRefusal(token: String?): Boolean = when (token) {
        "rate_limited", "gone", "too_large", "empty" -> false
        // v1.23.81: quota joins the deterministic set — the database
        // refuses every read until its daily reset; a retry inside the
        // same window is a doomed budget slot + a wasted owner-side wait.
        "quota" -> false
        else -> true
    }

    /**
     * Classify a FAILED bridge attempt by how long it ran. [elapsedMs]
     * against the attempt's TRANSPORT budget [budgetMs]: a failure at or
     * beyond budget - [FAST_FAIL_SLACK_MS] ran its transfer budget out
     * (callTimeout fires at the budget; readTimeout gaps land in the
     * same region on a slow link) — the slow-link verdict. A failure
     * well inside the budget means the worker (or DNS/TLS) answered and
     * refused — size is irrelevant, retrying smaller is wasted effort.
     */
    fun classify(elapsedMs: Long, budgetMs: Long): Kind =
        if (elapsedMs >= budgetMs - FAST_FAIL_SLACK_MS) Kind.TIMEOUT else Kind.REJECTED

    /**
     * The per-lens error string for the photoSetComplete marker
     * ("front"/"back" + suffix). Null when the lens uploaded OK.
     * v1.23.78: a REJECTED lens appends the relay's refusal token when
     * known ("front_upload_failed_rate_limited" …) so the owner's
     * banner can say WHICH refusal it was instead of guessing.
     */
    fun lensError(lens: String, kind: Kind, refusalToken: String? = null): String? = when (kind) {
        Kind.OK -> null
        Kind.TIMEOUT -> lens + "_upload_timeout"
        Kind.REJECTED -> lens + "_upload_failed" +
            (if (refusalToken != null) "_" + refusalToken else "")
    }

    /**
     * The both-lenses-failed marker reason. Null when EITHER lens
     * uploaded OK (the caller has its own per-lens / capture-failure
     * paths for that — this is only consulted when nothing landed).
     * "photo_upload_timeout" when ANY failing lens timed out (a mixed
     * capture-fail + upload-timeout set is still a slow-link story —
     * the timeout is the honest dominant cause); "photo_upload_failed"
     * only when every failure was a fast rejection.
     */
    fun photoSetFailureReason(front: Kind?, back: Kind?, refusalToken: String? = null): String? {
        if (front == Kind.OK || back == Kind.OK) return null
        return if (front == Kind.TIMEOUT || back == Kind.TIMEOUT) {
            "photo_upload_timeout"
        } else {
            "photo_upload_failed" +
                (if (refusalToken != null) "_" + refusalToken else "")
        }
    }

    // =====================================================================
    // v1.23.83 — the HD lane's PURE helpers (JVM-tested, zero Android
    // imports — the CaptureUploadPlanner discipline).
    // =====================================================================

    /**
     * PURE — does the target kid's reported appVersion upload HD photo
     * copies? The exact [FileTransfer.kidSupportsR2Lane] parse: anchored
     * at the start (flavor suffixes like "-kid" trail), unparseable /
     * blank / missing versions answer FALSE (never arm a watcher on a
     * version guess).
     */
    fun kidSupportsHdPhotos(appVersion: String?): Boolean {
        val m = Regex("""^(\d+)\.(\d+)\.(\d+)""").find(appVersion.orEmpty()) ?: return false
        val (maj, min, pat) = m.destructured
        // Round 2 fix (files#3): same hardening as FileTransfer's R2 gate
        // (files#2) — a version component wider than Int used to throw
        // NumberFormatException into the owner's watcher-arming path.
        // Unparseable answers FALSE ("never arm a watcher on a version
        // guess").
        val have = listOf(maj, min, pat).mapNotNull { it.toIntOrNull() }
        if (have.size != 3) return false
        val want = HD_MIN_KID_VERSION.split('.').map { it.toInt() }
        for (i in have.indices) {
            if (have[i] != want[i]) return have[i] > want[i]
        }
        return true
    }

    /**
     * PURE — the R2 object key of one lens's HD copy:
     * "<did>/<signalId>/hd-<lens>-r<rotation>". The kid's did prefix is
     * the Worker's namespace rule (handleMediaPut refuses keys outside
     * the caller's own did); the rotation suffix is the capture-time
     * rotationDegrees the owner needs to display the ORIGINAL bytes
     * upright (the original JPEG's EXIF is not always honored by every
     * decoder — the value is deterministic and free here, exactly the
     * information the small pipeline bakes into its pixels).
     */
    fun hdPhotoKey(did: String, signalId: String, lens: String, rotationDegrees: Int): String =
        "$did/$signalId/hd-$lens-r${rotationDegrees % 360}"

    /** PURE — the lens ("front"/"back") encoded in an [hdPhotoKey], or
     *  null for any other key shape. */
    fun hdLensFromKey(key: String): String? {
        val seg = key.split('/')
        if (seg.size != 3) return null
        val m = Regex("""^hd-([a-z]+)-r(\d+)$""").find(seg[2]) ?: return null
        return m.groupValues[1]
    }

    /** PURE — the rotation degrees encoded in an [hdPhotoKey], or null. */
    fun hdRotationFromKey(key: String): Int? {
        val seg = key.split('/')
        if (seg.size != 3) return null
        val m = Regex("""^hd-([a-z]+)-r(\d+)$""").find(seg[2]) ?: return null
        return m.groupValues[2].toIntOrNull()
    }

    /**
     * PURE — does this envelope need the guard re-encode before an R2
     * upload? The Worker refuses data >= 25 M chars; the honest app
     * re-encodes (same resolution, [HD_GUARD_QUALITY]) at or above
     * [HD_ENVELOPE_MAX_CHARS] so the refusal can never happen.
     */
    fun hdNeedsGuardReencode(envelopeChars: Int): Boolean =
        envelopeChars >= HD_ENVELOPE_MAX_CHARS

    /**
     * PURE (v1.23.85) — the guard path's DIMENSION LADDER, longest-side
     * candidates in DESCENDING order for a sensor whose native longest
     * side is [nativeMaxSide]: the native size first (full pixel count,
     * zero downscale), then the 8192 / 6144 / 5120 / 4096 steps (each
     * roughly a third of the area of the one above — a JPEG that could
     * not fit the 20 M-char envelope one step up virtually always fits
     * one step down). The first candidate whose re-encoded envelope fits
     * under [HD_ENVELOPE_MAX_CHARS] wins; a non-positive / unparseable
     * native falls back to the fixed steps so the ladder always has a
     * rung to try. The 4096 floor mirrors [HD_A2_MAX_DIM_PX]: below it
     * the HD copy stops being meaningfully higher-resolution than the
     * preview and an honest skip ("the preview stays") beats a lie.
     */
    fun hdGuardDimCandidates(nativeMaxSide: Int): List<Int> {
        val steps = listOf(8192, 6144, 5120, 4096)
        // Unknown / unparseable native: the fixed steps remain as genuine
        // reduction rungs (decodeScaled caps whatever the real size is).
        if (nativeMaxSide <= 0) return steps
        // Known native: the native size first, then only the steps BELOW
        // it (a rung above the sensor decodes to the identical picture —
        // decodeScaled never upscales — and would only burn a re-encode).
        return (listOf(nativeMaxSide) + steps.filter { it < nativeMaxSide })
            .distinct()
            .sortedDescending()
    }

    /**
     * v1.23.92 (the "network full but photo never arrived" field fix) —
     * the settle delay before re-binding the camera HAL after a just-stopped
     * live video / realtime camera session, SCALED BY MANUFACTURER. The prior
     * flat 1_200L raced the HAL teardown on Huawei/Xiaomi ROMs and silently
     * dropped the front photo's first bind attempt — exactly the field
     * report's signature (screenshot lane unaffected because it never
     * touches the camera HAL).
     *
     * PURE: the [manufacturer] / [brand] parameters are passed from
     * Build.MANUFACTURER / Build.BRAND so the boundary logic (Huawei/Honor,
     * Xiaomi/Redmi/Poco, the 1.2 s default) is pinned by the JVM suite.
     */
    fun liveCameraSettleMs(manufacturer: String?, brand: String?): Long {
        val mfr = (manufacturer ?: "").lowercase()
        val b = (brand ?: "").lowercase()
        return when {
            "huawei" in mfr || "honor" in mfr || "harmony" in b -> 3_000L
            "xiaomi" in mfr || "redmi" in b || "poco" in b -> 2_500L
            else -> 1_200L
        }
    }
}
