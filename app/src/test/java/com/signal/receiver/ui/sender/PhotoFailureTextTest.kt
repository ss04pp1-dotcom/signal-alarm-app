package com.signal.receiver.ui.sender

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.74 — the owner-facing photo failure texts for the two honest
 * upload verdicts (slow-link timeout vs relay refusal). The kid-side
 * ladder now writes both; the banner must not confuse them.
 */
class PhotoFailureTextTest {

    @Test
    fun `the timeout reason gets the slow-internet text`() {
        val t = photoFailureText("photo_upload_timeout")
        assertTrue(t.contains("too slow"))
        assertTrue(t.contains("smaller size"))
        assertTrue(t.contains("Wi-Fi"))
    }

    @Test
    fun `the refused reason keeps the upload-failure text`() {
        // also the reason every kid on v1.23.73- writes for ANY upload
        // failure — the text must keep covering the slow-link case too
        val t = photoFailureText("photo_upload_failed")
        assertTrue(t.contains("could not be uploaded"))
        assertTrue(t.contains("Try again"))
    }

    @Test
    fun `unknown reasons still fall to the generic text`() {
        val t = photoFailureText(null)
        assertTrue(t.contains("Snapshot failed"))
    }

    // v1.23.78 (the "full network but the relay refused the photo
    // upload" field round): the relay's refusal tokens now reach the
    // banner — each mapped token gets its own truthful, actionable text
    // instead of the blanket slow-or-refused guess.

    @Test
    fun `the rate-limit refusal says which window to wait out`() {
        val t = photoFailureText("photo_upload_failed_rate_limited")
        assertTrue(t.contains("rate limit"))
        assertTrue(t.contains("2–3 minutes"))
    }

    @Test
    fun `the gone refusal says the cloud copy was cleaned up`() {
        val t = photoFailureText("photo_upload_failed_gone")
        assertTrue(t.contains("cleaned up"))
    }

    @Test
    fun `the too-large refusal points at the app update`() {
        val t = photoFailureText("photo_upload_failed_too_large")
        assertTrue(t.contains("too large"))
        assertTrue(t.contains("update"))
    }

    @Test
    fun `the app-check refusal says the integrity check failed`() {
        val t = photoFailureText("photo_upload_failed_app_check")
        assertTrue(t.contains("integrity check"))
    }

    @Test
    fun `the auth refusal points at the session`() {
        val t = photoFailureText("photo_upload_failed_auth")
        assertTrue(t.contains("session"))
    }

    // v1.23.79 (round 2): the three Worker error strings that had no
    // token — an unmapped refusal used to fold into the OLD combined
    // "too slow or the relay refused" line, which guessed between a
    // network problem and a relay problem and named neither.

    @Test
    fun `the worker-error refusal names the relay's own problem`() {
        val t = photoFailureText("photo_upload_failed_worker_error")
        assertTrue(t.contains("its own side"))
        assertTrue(t.contains("storage write failed"))
    }

    // v1.23.81 (the quota round): the 2026-11-20 field state — the free
    // Firebase daily quota was dead (every read 429'd, proven live with
    // wrangler tail) and the banner finally names the real cause, the real
    // reset time, and the real permanent fix instead of "wait a few
    // minutes" (a daily quota does not heal in minutes).
    @Test
    fun `the quota refusal names the daily quota and its reset`() {
        val t = photoFailureText("photo_upload_failed_quota")
        assertTrue(t.contains("daily quota"))
        assertTrue(t.contains("midnight US Pacific"))
        assertTrue(t.contains("billing"))
        val s = screenshotFailureText("screenshot_upload_refused_quota")
        assertTrue(s.contains("daily quota"))
        assertTrue(s.contains("midnight US Pacific"))
        assertTrue(s.contains("billing"))
    }

    @Test
    fun `the empty refusal names the app bug`() {
        val t = photoFailureText("photo_upload_failed_empty")
        assertTrue(t.contains("empty write"))
        assertTrue(t.contains("Update"))
    }

    @Test
    fun `the bad-payload refusal names the corrupted body`() {
        val t = photoFailureText("photo_upload_failed_bad_payload")
        assertTrue(t.contains("malformed"))
        assertTrue(t.contains("corrupted"))
    }

    @Test
    fun `per-lens refusal reasons fall back to the set text shape`() {
        // per-lens reasons (front_upload_failed_rate_limited etc.) are
        // not keys of the SET table — they render through the lens
        // notes, never through photoFailureText; an unknown string must
        // still land on the generic snapshot-failure line, never crash
        val t = photoFailureText("front_upload_failed_rate_limited")
        assertTrue(t.contains("Snapshot failed"))
    }

    // v1.23.93 (re-applied from the v1.23.92 round): the honest
    // camera-subsystem verdict — ProcessCameraProvider.getInstance()
    // timing out is NOT a lens problem.

    @Test
    fun `camera_init_timeout says the camera SYSTEM did not start`() {
        val t = photoFailureText("camera_init_timeout")
        assertTrue(t.contains("camera system"))
        assertTrue(t.contains("did not start in time"))
        // and it must be clearly distinct from the lens-failure text
        assertFalse(t.contains("did not deliver a frame"))
    }

    @Test
    fun `camera_init_timeout live twin renders the stream wording`() {
        val t = friendlyLiveFailure("camera_init_timeout")
        assertTrue(t.contains("did not start in time"))
        assertFalse(t.contains("camera_init_timeout")) // no raw token leak
    }
}
