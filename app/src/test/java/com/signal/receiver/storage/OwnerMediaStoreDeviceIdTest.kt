package com.signal.receiver.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.85 (the "device change korle photo delete hoya jay" round) —
 * the pure boundaries of the PER-DEVICE photo vault's filename
 * discipline. The device ids come from remote-reported device docs, so
 * the store never trusts them to be path-safe: [OwnerMediaStore.sanitizeDeviceId]
 * is the single fold every photo slot name goes through, and these tests
 * pin its alphabet, its length cap and its blank-id refusal (a blank
 * token must never produce a colliding "front_.jpg" slot).
 */
class OwnerMediaStoreDeviceIdTest {

    @Test
    fun `sanitize - a boring uuid passes through untouched`() {
        val id = "3f2b8a4e-9c1d-4f6a-b2e7-8d5c1a9f0e2d"
        assertEquals(id, OwnerMediaStore.sanitizeDeviceId(id))
    }

    @Test
    fun `sanitize - hostile separators become underscores, never path parts`() {
        assertEquals("a_b_c", OwnerMediaStore.sanitizeDeviceId("a/b\\c"))
        assertEquals("a__b", OwnerMediaStore.sanitizeDeviceId("a..b"))
        // no slashes, no dots that could climb, no spaces
        val out = OwnerMediaStore.sanitizeDeviceId("a b/c:d*e")
        assertTrue(out.none { it == '/' || it == '\\' || it == '.' || it == ' ' || it == ':' || it == '*' })
    }

    @Test
    fun `sanitize - the length is capped at 64 and the result is never blank-padded junk`() {
        val long = "x".repeat(500)
        assertEquals(64, OwnerMediaStore.sanitizeDeviceId(long).length)
        // a blank / whitespace id folds to blank — the callers treat that
        // as "no device" and refuse the save/read, never a shared slot
        assertEquals("", OwnerMediaStore.sanitizeDeviceId("   "))
        assertEquals("", OwnerMediaStore.sanitizeDeviceId(""))
    }

    @Test
    fun `sanitize - distinct devices never fold to the same slot`() {
        val a = OwnerMediaStore.sanitizeDeviceId("device-A")
        val b = OwnerMediaStore.sanitizeDeviceId("device-B")
        assertTrue(a != b)
        // and the collision case the fold COULD create (two hostile ids
        // mapping to the same underscores) is a deliberate acceptance:
        // real device ids are uuid/hex and never contain hostile bytes —
        // the fold exists so a hostile id cannot ESCAPE the directory,
        // not to preserve its uniqueness.
    }
}
