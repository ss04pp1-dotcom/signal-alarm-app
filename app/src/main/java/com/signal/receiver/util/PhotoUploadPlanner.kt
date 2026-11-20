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
}
