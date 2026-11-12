package com.signal.receiver.ui.sender

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.51 (SNR-1): the regression pin for the deliverPhotos re-entry
 * guard. The controller itself is Android-entangled (SignalApp,
 * OwnerMediaStore, Firestore) and had ZERO unit coverage when the false
 * "Photos received but could not be decoded" verdicts shipped — every
 * single-lens failure on the kid (the documented Vivo / Oppo / Realme HAL
 * rebind class) finalized the owner's screen with a decode error ~2 s
 * after the front photo had decoded, saved and displayed FINE, because
 * the marker write re-emitted (front, null) and the old body folded
 * "nothing new" into the same branch as "junk payload".
 *
 * [hasNewPhotoLens] is the exact decision that now runs at the top of
 * deliverPhotos; these cases are the field shapes the four call sites
 * (live listener, marker drain, grace last-chance, ceiling/nudge ladder)
 * feed it.
 */
class PhotoLensReentryTest {

    private val front = "enc3:dev_kid1#1a2b3c4d:AAAA"
    private val back = "enc3:dev_kid1#1a2b3c4d:BBBB"

    @Test
    fun `the SNR-1 field shape - marker re-emission after the front latched - is nothing-new`() {
        // Back lens failed: back == null. The photoSetComplete marker write
        // re-emits (front, null) after the front photo already saved.
        assertFalse(hasNewPhotoLens(front, null, frontSaved = true, backSaved = false))
    }

    @Test
    fun `the mirror - front lens failed, marker re-emits (null, back)`() {
        assertFalse(hasNewPhotoLens(null, back, frontSaved = false, backSaved = true))
    }

    @Test
    fun `both lenses already latched is nothing-new (drain and ceiling re-reads)`() {
        assertFalse(hasNewPhotoLens(front, back, frontSaved = true, backSaved = true))
    }

    @Test
    fun `no payload at all is nothing-new`() {
        assertFalse(hasNewPhotoLens(null, null, frontSaved = false, backSaved = false))
    }

    @Test
    fun `a fresh front is new (the live listener's first delivery)`() {
        assertTrue(hasNewPhotoLens(front, null, frontSaved = false, backSaved = false))
    }

    @Test
    fun `a fresh back after the front latched is new (the slow-link second photo)`() {
        // The SNR-2 shape: back upload succeeds on attempt 2 at 61-91 s,
        // long after the front photo latched — this MUST deliver.
        assertTrue(hasNewPhotoLens(front, back, frontSaved = true, backSaved = false))
    }

    @Test
    fun `a fresh back alone is new (front capture failed on the kid)`() {
        assertTrue(hasNewPhotoLens(null, back, frontSaved = false, backSaved = false))
    }

    @Test
    fun `an unlatched lens stays new even when the other is latched (junk retries decode)`() {
        // Front payload was junk (latch never set): every re-emission must
        // keep retrying the decode instead of being swallowed as a no-op.
        assertTrue(hasNewPhotoLens(front, null, frontSaved = false, backSaved = true))
    }
}
