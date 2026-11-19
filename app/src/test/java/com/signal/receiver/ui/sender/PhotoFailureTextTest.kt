package com.signal.receiver.ui.sender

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
}
