package com.signal.receiver.ui.sender

import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * v1.23.90: the regression pin for [LiveViewMirrorPolicy] — the live-view
 * mirror is FALSE for every lens, forever, until someone changes this
 * policy deliberately.
 *
 * The bug this pins shut: v1.9.0 un-mirrored the BACK lens but kept the
 * SELFIE mirror for the FRONT lens, so the owner's live view of a front
 * camera was horizontally flipped vs reality (field report 2026-11-21:
 * "realtime shoho shob jaygay dan bam ulta — dan ke bam dekhay bam ke
 * dan"). The owner is a REMOTE viewer, never the selfie subject: the
 * kid's stock Camera2Capturer sends RAW un-mirrored frames for BOTH
 * lenses (WebRTC never mirrors on the wire — the selfie preview is a
 * LOCAL-renderer convention), so mirroring any lens on the owner side
 * flips the true scene left-right and makes text/signage unreadable.
 *
 * Both renderer call sites (the small card + the fullscreen big view)
 * route through mirrorFor(); a future "bring the mirror back" change
 * must fail THIS test first — on purpose, in the open.
 */
class LiveViewMirrorPolicyTest {

    @Test
    fun `front lens - the old selfie mirror case - is NOT mirrored anymore`() {
        // The exact case that flipped the field user's view.
        assertFalse(LiveViewMirrorPolicy.mirrorFor("front"))
    }

    @Test
    fun `back lens stays un-mirrored`() {
        assertFalse(LiveViewMirrorPolicy.mirrorFor("back"))
    }

    @Test
    fun `blank side - not a camera session yet - defaults to un-mirrored`() {
        assertFalse(LiveViewMirrorPolicy.mirrorFor(""))
    }

    @Test
    fun `any other value the kid might report is un-mirrored too`() {
        // Future-proofing: an unknown lens label (an external USB camera,
        // a folded-state telephoto reported as "tele") must never fall
        // into a mirrored default.
        assertFalse(LiveViewMirrorPolicy.mirrorFor("tele"))
        assertFalse(LiveViewMirrorPolicy.mirrorFor("FRONT"))
        assertFalse(LiveViewMirrorPolicy.mirrorFor("unknown-lens"))
    }
}
