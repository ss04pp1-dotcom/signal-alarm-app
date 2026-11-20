package com.signal.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.74 — the pure boundaries of the photo upload fallback ladder
 * (the "network full but photos won't upload" field fix). Same
 * discipline as CaptureUploadPlannerTest: every boundary the ladder
 * keys on is pinned here, exact ms included (the v1.23.71 CI lesson —
 * a 1 ms unpinned boundary WILL flake).
 */
class PhotoUploadPlannerTest {

    // ---------------------------------------------------------- classify

    @Test
    fun `callTimeout firing exactly at the budget is a TIMEOUT`() {
        assertEquals(
            PhotoUploadPlanner.Kind.TIMEOUT,
            PhotoUploadPlanner.classify(60_000L, PhotoUploadPlanner.BRIDGE_A1_INNER_MS),
        )
    }

    @Test
    fun `one ms inside the slack boundary is still TIMEOUT`() {
        // budget - slack = 55_000 exactly is TIMEOUT (>=), so 55_001 is too
        assertEquals(
            PhotoUploadPlanner.Kind.TIMEOUT,
            PhotoUploadPlanner.classify(55_001L, 60_000L),
        )
    }

    @Test
    fun `exactly at budget minus slack is TIMEOUT`() {
        assertEquals(
            PhotoUploadPlanner.Kind.TIMEOUT,
            PhotoUploadPlanner.classify(55_000L, 60_000L),
        )
    }

    @Test
    fun `one ms before the slack boundary is a REJECT`() {
        assertEquals(
            PhotoUploadPlanner.Kind.REJECTED,
            PhotoUploadPlanner.classify(54_999L, 60_000L),
        )
    }

    @Test
    fun `a fast worker refusal is a REJECT`() {
        assertEquals(
            PhotoUploadPlanner.Kind.REJECTED,
            PhotoUploadPlanner.classify(2_500L, 60_000L),
        )
    }

    @Test
    fun `readTimeout-gap failures land in the timeout region on attempt 2`() {
        // attempt 2 budget 45 s: a slow-link readTimeout gap lands late
        assertEquals(
            PhotoUploadPlanner.Kind.TIMEOUT,
            PhotoUploadPlanner.classify(42_000L, PhotoUploadPlanner.BRIDGE_A2_INNER_MS),
        )
        assertEquals(
            PhotoUploadPlanner.Kind.REJECTED,
            PhotoUploadPlanner.classify(4_000L, PhotoUploadPlanner.BRIDGE_A2_INNER_MS),
        )
    }

    @Test
    fun `zero elapsed can never classify as TIMEOUT`() {
        assertEquals(
            PhotoUploadPlanner.Kind.REJECTED,
            PhotoUploadPlanner.classify(0L, PhotoUploadPlanner.BRIDGE_A1_INNER_MS),
        )
    }

    // ------------------------------------------------------- lensError

    @Test
    fun `lensError maps the three kinds honestly`() {
        assertNull(PhotoUploadPlanner.lensError("front", PhotoUploadPlanner.Kind.OK))
        assertEquals(
            "front_upload_timeout",
            PhotoUploadPlanner.lensError("front", PhotoUploadPlanner.Kind.TIMEOUT),
        )
        assertEquals(
            "back_upload_failed",
            PhotoUploadPlanner.lensError("back", PhotoUploadPlanner.Kind.REJECTED),
        )
    }

    // --------------------------------------------- photoSetFailureReason

    @Test
    fun `any OK lens means no set-failure reason`() {
        assertNull(
            PhotoUploadPlanner.photoSetFailureReason(PhotoUploadPlanner.Kind.OK, PhotoUploadPlanner.Kind.TIMEOUT),
        )
        assertNull(
            PhotoUploadPlanner.photoSetFailureReason(PhotoUploadPlanner.Kind.REJECTED, PhotoUploadPlanner.Kind.OK),
        )
    }

    @Test
    fun `any timeout lens makes the set reason the slow-link verdict`() {
        assertEquals(
            "photo_upload_timeout",
            PhotoUploadPlanner.photoSetFailureReason(PhotoUploadPlanner.Kind.TIMEOUT, PhotoUploadPlanner.Kind.TIMEOUT),
        )
        // mixed: capture-fail lens (never attempted, caller passes REJECTED)
        // + upload timeout on the other — the timeout is the dominant cause
        assertEquals(
            "photo_upload_timeout",
            PhotoUploadPlanner.photoSetFailureReason(PhotoUploadPlanner.Kind.REJECTED, PhotoUploadPlanner.Kind.TIMEOUT),
        )
        assertEquals(
            "photo_upload_timeout",
            PhotoUploadPlanner.photoSetFailureReason(PhotoUploadPlanner.Kind.TIMEOUT, PhotoUploadPlanner.Kind.REJECTED),
        )
    }

    @Test
    fun `all fast rejections keep the refused reason`() {
        assertEquals(
            "photo_upload_failed",
            PhotoUploadPlanner.photoSetFailureReason(PhotoUploadPlanner.Kind.REJECTED, PhotoUploadPlanner.Kind.REJECTED),
        )
    }

    @Test
    fun `the nothing-attempted default is the refused reason`() {
        assertEquals(
            "photo_upload_failed",
            PhotoUploadPlanner.photoSetFailureReason(null, null),
        )
    }

    // ------------------------------------------- budget pair discipline
    // (the ScreenshotBridgeBudgetTest rule: the transport's callTimeout
    // must never become the effective killer while the ladder's outer
    // bound still has room — outer > inner, both attempts.)

    @Test
    fun `attempt budgets keep outer above inner`() {
        assertTrue(
            "A1 outer must sit above A1 inner",
            PhotoUploadPlanner.BRIDGE_A1_OUTER_MS > PhotoUploadPlanner.BRIDGE_A1_INNER_MS,
        )
        assertTrue(
            "A2 outer must sit above A2 inner",
            PhotoUploadPlanner.BRIDGE_A2_OUTER_MS > PhotoUploadPlanner.BRIDGE_A2_INNER_MS,
        )
    }

    @Test
    fun `the raised attempt-1 ceiling genuinely exceeds the old 40s killer`() {
        // the field bug itself: the old 40 s whole-call ceiling killed a
        // ~440 KB envelope that legitimately needs up to ~55 s of transfer
        assertTrue(
            PhotoUploadPlanner.BRIDGE_A1_INNER_MS > 40_000L,
        )
    }

    @Test
    fun `the shrink target actually halves the wire payload`() {
        // ~150 KB raw -> ~200 KB base64/envelope vs ~320/440: the slow-link
        // retry must be a REAL diet, not a cosmetic one
        assertTrue(
            PhotoUploadPlanner.SHRINK_TARGET_BYTES * 4 / 3 < 240_000 * 4 / 3,
        )
        assertTrue(PhotoUploadPlanner.SHRINK_QUALITY_START > PhotoUploadPlanner.SHRINK_QUALITY_MIN)
    }

    // --------------------------------------------- v1.23.78 refusal tokens
    // (the "full network but the relay refused the photo upload" field
    // round: the worker's honest error string -> the banner's token)

    @Test
    fun `worker refusal errors map to their tokens`() {
        assertEquals("rate_limited", PhotoUploadPlanner.refusalToken("rate_limited"))
        assertEquals("gone", PhotoUploadPlanner.refusalToken("not_found"))
        assertEquals("too_large", PhotoUploadPlanner.refusalToken("bad_field: frontImageBase64"))
        assertEquals("app_check", PhotoUploadPlanner.refusalToken("app_check_failed"))
        assertEquals("auth", PhotoUploadPlanner.refusalToken("unauthorized: token expired"))
        assertEquals("auth", PhotoUploadPlanner.refusalToken("forbidden: not a paired kid session"))
        // v1.23.79 (round 2): the three stragglers the 2026-11-20 04:02
        // field pair proved were missing — an unmapped refusal folds into
        // the OLD combined "too slow or the relay refused" banner.
        assertEquals(
            "worker_error",
            PhotoUploadPlanner.refusalToken("internal_error")
        )
        assertEquals("empty", PhotoUploadPlanner.refusalToken("nothing_to_write"))
        assertEquals(
            "bad_payload",
            PhotoUploadPlanner.refusalToken("Invalid JSON body")
        )
        // v1.23.81 (the quota round): the Worker's honest daily-quota
        // verdict — proven live on 2026-11-20 (every Firestore read 429'd
        // on a perfect network; the uploads died inside the Worker's
        // read-first step).
        assertEquals(
            "quota",
            PhotoUploadPlanner.refusalToken("quota_exhausted")
        )
    }

    @Test
    fun `unknown and absent worker errors map to no token`() {
        assertNull(PhotoUploadPlanner.refusalToken(null))
        assertNull(PhotoUploadPlanner.refusalToken("weird new error"))
        assertNull(PhotoUploadPlanner.refusalToken("SERVICE_ACCOUNT secret not configured"))
    }

    @Test
    fun `deterministic refusals are not retried`() {
        // rate window (5 min), doc gone, oversize field: a 3 s settle
        // retry cannot change the answer — it just burns a budget slot
        // and an owner-side wait. v1.23.79: empty joins (a schema-empty
        // write is a client bug — the same empty write cannot succeed).
        // v1.23.81: quota joins (the daily quota refuses everything
        // until the Pacific-midnight reset — a retry inside the window
        // is doomed).
        assertFalse(PhotoUploadPlanner.retryAfterRefusal("rate_limited"))
        assertFalse(PhotoUploadPlanner.retryAfterRefusal("gone"))
        assertFalse(PhotoUploadPlanner.retryAfterRefusal("too_large"))
        assertFalse(PhotoUploadPlanner.retryAfterRefusal("empty"))
        assertFalse(PhotoUploadPlanner.retryAfterRefusal("quota"))
    }

    @Test
    fun `transient and unmapped refusals stay retryable`() {
        assertTrue(PhotoUploadPlanner.retryAfterRefusal("app_check"))
        assertTrue(PhotoUploadPlanner.retryAfterRefusal("auth"))
        assertTrue(PhotoUploadPlanner.retryAfterRefusal(null))
        // v1.23.79: the Worker's own storage hiccup is transient; a
        // transport-torn body is a one-off from this side's view.
        assertTrue(PhotoUploadPlanner.retryAfterRefusal("worker_error"))
        assertTrue(PhotoUploadPlanner.retryAfterRefusal("bad_payload"))
    }

    @Test
    fun `lensError carries the refusal token on a REJECTED`() {
        assertEquals(
            "front_upload_failed_rate_limited",
            PhotoUploadPlanner.lensError("front", PhotoUploadPlanner.Kind.REJECTED, "rate_limited"),
        )
        assertEquals(
            "back_upload_failed_gone",
            PhotoUploadPlanner.lensError("back", PhotoUploadPlanner.Kind.REJECTED, "gone"),
        )
        // no token -> the plain refusal reason (old kids / unmapped error)
        assertEquals(
            "front_upload_failed",
            PhotoUploadPlanner.lensError("front", PhotoUploadPlanner.Kind.REJECTED, null),
        )
        // a TIMEOUT is a link verdict — never carries a token
        assertEquals(
            "front_upload_timeout",
            PhotoUploadPlanner.lensError("front", PhotoUploadPlanner.Kind.TIMEOUT, "rate_limited"),
        )
    }

    @Test
    fun `composed lens reasons fit the worker's 64-char field cap`() {
        // frontPhotoError / backPhotoError are capped at 64 chars by the
        // sig-bridge schema — every token composition must fit
        for (t in listOf("rate_limited", "gone", "too_large", "app_check", "auth")) {
            assertTrue(
                "lens reason for token $t exceeds 64 chars",
                PhotoUploadPlanner.lensError("front", PhotoUploadPlanner.Kind.REJECTED, t)!!.length < 64,
            )
        }
        assertTrue(
            PhotoUploadPlanner.photoSetFailureReason(
                PhotoUploadPlanner.Kind.REJECTED, PhotoUploadPlanner.Kind.REJECTED, "rate_limited"
            )!!.length < 64,
        )
    }

    @Test
    fun `photoSetFailureReason carries the token only on the refused path`() {
        assertEquals(
            "photo_upload_failed_rate_limited",
            PhotoUploadPlanner.photoSetFailureReason(
                PhotoUploadPlanner.Kind.REJECTED, PhotoUploadPlanner.Kind.REJECTED, "rate_limited"
            ),
        )
        // any timeout lens still dominates with the slow-link verdict
        assertEquals(
            "photo_upload_timeout",
            PhotoUploadPlanner.photoSetFailureReason(
                PhotoUploadPlanner.Kind.TIMEOUT, PhotoUploadPlanner.Kind.REJECTED, "rate_limited"
            ),
        )
        // an OK lens means no set reason at all, token or not
        assertNull(
            PhotoUploadPlanner.photoSetFailureReason(
                PhotoUploadPlanner.Kind.OK, PhotoUploadPlanner.Kind.REJECTED, "rate_limited"
            ),
        )
    }

    @Test
    fun `Outcome companions cover the ladder's returns`() {
        assertEquals(PhotoUploadPlanner.Kind.OK, PhotoUploadPlanner.Outcome.OK.kind)
        assertNull(PhotoUploadPlanner.Outcome.OK.refusalToken)
        assertEquals(PhotoUploadPlanner.Kind.TIMEOUT, PhotoUploadPlanner.Outcome.TIMEOUT.kind)
        assertEquals("rate_limited", PhotoUploadPlanner.Outcome.rejected("rate_limited").refusalToken)
        assertNull(PhotoUploadPlanner.Outcome.rejected().refusalToken)
    }

    // ------------------------------------------- v1.23.83: the HD lane

    @Test
    fun `HD gate - exact minimum version speaks the lane`() {
        assertTrue(PhotoUploadPlanner.kidSupportsHdPhotos("1.23.83"))
    }

    @Test
    fun `HD gate - newer versions speak the lane, flavor suffixes trail`() {
        assertTrue(PhotoUploadPlanner.kidSupportsHdPhotos("1.23.99"))
        assertTrue(PhotoUploadPlanner.kidSupportsHdPhotos("1.24.0"))
        assertTrue(PhotoUploadPlanner.kidSupportsHdPhotos("2.0.0"))
        assertTrue(PhotoUploadPlanner.kidSupportsHdPhotos("1.23.83-kid"))
    }

    @Test
    fun `HD gate - older, unparseable, blank and missing versions never arm the watcher`() {
        assertFalse(PhotoUploadPlanner.kidSupportsHdPhotos("1.23.82"))
        assertFalse(PhotoUploadPlanner.kidSupportsHdPhotos("1.22.100"))
        assertFalse(PhotoUploadPlanner.kidSupportsHdPhotos("v1.23.83"))
        assertFalse(PhotoUploadPlanner.kidSupportsHdPhotos(""))
        assertFalse(PhotoUploadPlanner.kidSupportsHdPhotos(null))
    }

    @Test
    fun `HD key - the did-namespaced shape with the baked rotation`() {
        assertEquals(
            "dev_kid1/sig_abc/hd-front-r90",
            PhotoUploadPlanner.hdPhotoKey("dev_kid1", "sig_abc", "front", 90),
        )
        assertEquals(
            "dev_kid1/sig_abc/hd-back-r0",
            PhotoUploadPlanner.hdPhotoKey("dev_kid1", "sig_abc", "back", 0),
        )
    }

    @Test
    fun `HD key - rotation wraps modulo 360`() {
        assertEquals(
            "d/s/hd-front-r90",
            PhotoUploadPlanner.hdPhotoKey("d", "s", "front", 450),
        )
        assertEquals(
            "d/s/hd-front-r0",
            PhotoUploadPlanner.hdPhotoKey("d", "s", "front", 360),
        )
    }

    @Test
    fun `HD key - stays inside the Worker's media key alphabet`() {
        // MEDIA_KEY_RE on the Worker: ^[A-Za-z0-9_/.-]{1,200}$ (mirrored
        // here — MediaLaneClient itself is Android-entangled, not JVM).
        val re = Regex("^[A-Za-z0-9_/.-]{1,200}$")
        assertTrue(re.matches(PhotoUploadPlanner.hdPhotoKey("dev_kid1", "sig_abc-XYZ_9", "front", 270)))
        assertTrue(re.matches(PhotoUploadPlanner.hdPhotoKey("dev_kid1", "sig_abc", "back", 0)))
    }

    @Test
    fun `HD key parse - lens and rotation roundtrip`() {
        val key = PhotoUploadPlanner.hdPhotoKey("dev_kid1", "sig_abc", "front", 270)
        assertEquals("front", PhotoUploadPlanner.hdLensFromKey(key))
        assertEquals(270, PhotoUploadPlanner.hdRotationFromKey(key))
        val backKey = PhotoUploadPlanner.hdPhotoKey("dev_kid1", "sig_abc", "back", 0)
        assertEquals("back", PhotoUploadPlanner.hdLensFromKey(backKey))
        assertEquals(0, PhotoUploadPlanner.hdRotationFromKey(backKey))
    }

    @Test
    fun `HD key parse - foreign key shapes answer null`() {
        // the file lane's chunk key: "<did>/<signalId>/<seq>"
        assertNull(PhotoUploadPlanner.hdLensFromKey("dev_kid1/sig_abc/0"))
        assertNull(PhotoUploadPlanner.hdRotationFromKey("dev_kid1/sig_abc/0"))
        // a 2-segment or 4-segment key is not ours either
        assertNull(PhotoUploadPlanner.hdLensFromKey("dev_kid1/hd-front-r90"))
        assertNull(PhotoUploadPlanner.hdLensFromKey("a/b/hd-front-r90/extra"))
        assertNull(PhotoUploadPlanner.hdLensFromKey("a/b/hd-front-rXX"))
        assertNull(PhotoUploadPlanner.hdRotationFromKey("a/b/hd-front-rXX"))
    }

    @Test
    fun `HD guard - the envelope re-encode boundary is exactly 20 M chars`() {
        assertFalse(PhotoUploadPlanner.hdNeedsGuardReencode(19_999_999))
        assertTrue(PhotoUploadPlanner.hdNeedsGuardReencode(20_000_000))
        // the Worker's hard refusal is 25 M — the guard must fire first
        assertTrue(PhotoUploadPlanner.HD_ENVELOPE_MAX_CHARS < 25_000_000)
    }

    @Test
    fun `HD budgets - each rung is tighter than the one before, all positive`() {
        assertTrue(PhotoUploadPlanner.HD_PUT_A1_MS > PhotoUploadPlanner.HD_PUT_A2_MS)
        assertTrue(PhotoUploadPlanner.HD_PUT_A2_MS > PhotoUploadPlanner.HD_PUT_A3_MS)
        assertTrue(PhotoUploadPlanner.HD_PUT_A3_MS > 0)
        assertTrue(PhotoUploadPlanner.HD_REF_WRITE_MS in 1..60_000L)
    }

    @Test
    fun `HD owner ceiling - covers the kid's worst-case two-lens ladder`() {
        // 2 lenses x (attempt 1 + attempt 2 + attempt 3) + the ref writes
        // must fit inside the watcher's ceiling, or the owner retires
        // while the kid is still honestly fighting a slow link.
        val kidWorst = 2 * (
            PhotoUploadPlanner.HD_PUT_A1_MS +
                PhotoUploadPlanner.HD_PUT_A2_MS +
                PhotoUploadPlanner.HD_PUT_A3_MS
            ) +
            4 * PhotoUploadPlanner.HD_REF_WRITE_MS
        assertTrue(PhotoUploadPlanner.HD_OWNER_WATCH_MS >= kidWorst)
    }

    // ------------------------------------------------------------------
    // v1.23.85 (the "back camera high resolution ashe na" round)
    // ------------------------------------------------------------------

    @Test
    fun `HD guard ladder - native first, only smaller steps, descending and deduped`() {
        // A 108 MP-class sensor (12000 px long side): every rung available.
        assertEquals(
            listOf(12000, 8192, 6144, 5120, 4096),
            PhotoUploadPlanner.hdGuardDimCandidates(12000),
        )
        // A 16 MP 4:3 sensor (4000 px): the native alone — every fixed step
        // is at or above the sensor, and a rung above it would only burn a
        // re-encode of the identical picture.
        assertEquals(
            listOf(4000),
            PhotoUploadPlanner.hdGuardDimCandidates(4000),
        )
        // A rung exactly equal to a step dedupes (8192 native).
        assertEquals(
            listOf(8192, 6144, 5120, 4096),
            PhotoUploadPlanner.hdGuardDimCandidates(8192),
        )
        // A 5000 px sensor: native plus the one step below it.
        assertEquals(
            listOf(5000, 4096),
            PhotoUploadPlanner.hdGuardDimCandidates(5000),
        )
    }

    @Test
    fun `HD guard ladder - unparseable native falls back to the fixed steps`() {
        assertEquals(
            listOf(8192, 6144, 5120, 4096),
            PhotoUploadPlanner.hdGuardDimCandidates(0),
        )
    }

    @Test
    fun `HD A2 cap - still far above the preview, at the promised 4096`() {
        // The rescue ceiling must stay a real HD step up from the 1600 px
        // preview (>= 2.5x linear) and is pinned exactly at 4096 — the
        // number the v1.23.85 field round promised the owner.
        assertEquals(4096, PhotoUploadPlanner.HD_A2_MAX_DIM_PX)
        assertTrue(PhotoUploadPlanner.HD_A2_MAX_DIM_PX > 1600 * 5 / 2)
    }

    @Test
    fun `HD verbatim ceiling - a max-size original can never trip the cap`() {
        // base64 inflates by 4/3: the largest original we still encrypt
        // verbatim (12 MB) must stay under the 20 M-char guard boundary,
        // or the verbatim path would build an envelope the guard then has
        // to throw away.
        val maxVerbatimEnvelopeChars = PhotoUploadPlanner.HD_VERBATIM_MAX_BYTES * 4 / 3
        assertTrue(maxVerbatimEnvelopeChars < PhotoUploadPlanner.HD_ENVELOPE_MAX_CHARS)
        // And it must generously cover a normal camera's JPEG (a 12-50 MP
        // phone photo is 2-10 MB) so the happy path stays verbatim.
        assertTrue(PhotoUploadPlanner.HD_VERBATIM_MAX_BYTES >= 10_000_000)
    }

    @Test
    fun `HD wake lock - covers the kid's worst-case two-lens ladder`() {
        // The v1.23.85 doze fix: the re-armed lock must outlast the whole
        // ladder (the same inequality the owner's watcher ceiling holds),
        // or the CPU can suspend mid-back-lens upload on a slow link.
        // v1.23.87: the A3 rung joins the worst case.
        val kidWorst = 2 * (
            PhotoUploadPlanner.HD_PUT_A1_MS +
                PhotoUploadPlanner.HD_PUT_A2_MS +
                PhotoUploadPlanner.HD_PUT_A3_MS
            ) +
            4 * PhotoUploadPlanner.HD_REF_WRITE_MS
        assertTrue(PhotoUploadPlanner.HD_WAKELOCK_MS >= kidWorst)
    }

    // ------------------------------------------------------------------
    // v1.23.87 (the "shudhu 1 ta HD photo ashe" round): the A3 rung
    // ------------------------------------------------------------------

    @Test
    fun `HD A3 cap - pinned at 2560, above the preview, below the A2 cap`() {
        // The last-chance rung's contract: smaller than A2's 4096 (the
        // payload a dying link can still carry) but always BIGGER than the
        // 1600 px preview it rescues — a photo that ARRIVES beats a
        // bigger one that never does.
        assertEquals(2560, PhotoUploadPlanner.HD_A3_MAX_DIM_PX)
        assertTrue(PhotoUploadPlanner.HD_A3_MAX_DIM_PX < PhotoUploadPlanner.HD_A2_MAX_DIM_PX)
        assertTrue(PhotoUploadPlanner.HD_A3_MAX_DIM_PX > 1600)
    }

    @Test
    fun `HD A3 quality - a real diet below the A2 quality, still readable`() {
        assertTrue(PhotoUploadPlanner.HD_A3_QUALITY < PhotoUploadPlanner.HD_A2_QUALITY)
        assertTrue(PhotoUploadPlanner.HD_A3_QUALITY in 60..95)
    }

    @Test
    fun `HD A3 rung - a ~700 KB envelope genuinely fits a 40 kbps link`() {
        // The design math the rung was sized on: 2560 px q82 lands
        // ~500-900 KB raw (~650-1200 KB on the wire with base64 + AES
        // framing); 150 s * 40 kbps / 8 = 750 KB — the low end of the
        // envelope fits, and the A2 payload (1.5-2.5 MB) NEVER could.
        val a2Bytes = 1_500_000
        val budgetBytes = PhotoUploadPlanner.HD_PUT_A2_MS / 1000 * 40_000 / 8
        assertTrue(a2Bytes > budgetBytes) // A2 could not fit 40 kbps
        val a3Bytes = 700_000
        val a3BudgetBytes = PhotoUploadPlanner.HD_PUT_A3_MS / 1000 * 40_000 / 8
        assertTrue(a3Bytes <= a3BudgetBytes) // A3 fits
    }
}
