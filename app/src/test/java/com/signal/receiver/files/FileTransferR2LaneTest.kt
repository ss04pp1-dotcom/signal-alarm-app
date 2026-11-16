package com.signal.receiver.files

import com.signal.receiver.util.FileTransfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.62 (RT-H) — pure-logic tests for the R2 media-lane download:
 * the version gate (which kid speaks the lane), the "|r2=1" wire flag,
 * and the object-key shape (must satisfy the Worker's
 * /^[A-Za-z0-9_/.-]{1,200}$/ media-key alphabet with real-world dids
 * and signal ids).
 */
class FileTransferR2LaneTest {

    // --- the version gate -------------------------------------------------

    @Test
    fun `exact minimum version speaks the lane`() {
        assertTrue(FileTransfer.kidSupportsR2Lane("1.23.62"))
    }

    @Test
    fun `kid flavor suffix is ignored`() {
        assertTrue(FileTransfer.kidSupportsR2Lane("1.23.62-kid"))
    }

    @Test
    fun `newer versions speak the lane`() {
        assertTrue(FileTransfer.kidSupportsR2Lane("1.23.63"))
        assertTrue(FileTransfer.kidSupportsR2Lane("1.24.0"))
        assertTrue(FileTransfer.kidSupportsR2Lane("2.0.0"))
        assertTrue(FileTransfer.kidSupportsR2Lane("1.23.62.1-kid"))
    }

    @Test
    fun `one patch below the minimum stays on the Firestore lane`() {
        assertFalse(FileTransfer.kidSupportsR2Lane("1.23.61"))
        assertFalse(FileTransfer.kidSupportsR2Lane("1.23.61-kid"))
    }

    @Test
    fun `older majors and minors stay on the Firestore lane`() {
        assertFalse(FileTransfer.kidSupportsR2Lane("1.22.99"))
        assertFalse(FileTransfer.kidSupportsR2Lane("1.23.7"))
        assertFalse(FileTransfer.kidSupportsR2Lane("0.9.9"))
    }

    @Test
    fun `blank missing and garbage versions stay on the Firestore lane`() {
        assertFalse(FileTransfer.kidSupportsR2Lane(null))
        assertFalse(FileTransfer.kidSupportsR2Lane(""))
        assertFalse(FileTransfer.kidSupportsR2Lane("unknown"))
        assertFalse(FileTransfer.kidSupportsR2Lane("v1.23.62"))
    }

    // --- the wire flag ----------------------------------------------------

    @Test
    fun `the flag is stripped when present`() {
        val (path, r2) = FileTransfer.stripR2Flag("/storage/emulated/0/DCIM/vid.mp4|r2=1")
        assertTrue(r2)
        assertEquals("/storage/emulated/0/DCIM/vid.mp4", path)
    }

    @Test
    fun `a plain path is untouched and not r2`() {
        val (path, r2) = FileTransfer.stripR2Flag("/storage/emulated/0/DCIM/vid.mp4")
        assertFalse(r2)
        assertEquals("/storage/emulated/0/DCIM/vid.mp4", path)
    }

    @Test
    fun `the flag only counts at the very end`() {
        // A mid-string occurrence is NOT a flag (a jailed path can never
        // contain "|" anyway, but the parser must not guess).
        val (path, r2) = FileTransfer.stripR2Flag("/a|r2=1/b")
        assertFalse(r2)
        assertEquals("/a|r2=1/b", path)
    }

    @Test
    fun `empty path with flag still rejects the blank remainder`() {
        val (path, r2) = FileTransfer.stripR2Flag("|r2=1")
        assertTrue(r2)
        assertEquals("", path) // runDownload's blank check rejects this
    }

    // --- the object key ---------------------------------------------------

    @Test
    fun `keys use the did namespace and match the worker alphabet`() {
        val key = FileTransfer.r2ChunkKey("dev_0123456789abcdef", "AbCdEf1234567890Ghij", 3)
        assertEquals("dev_0123456789abcdef/AbCdEf1234567890Ghij/3", key)
        assertTrue(com.signal.receiver.firebase.MediaLaneClient.KEY_RE.matches(key))
    }

    @Test
    fun `every seq and a long did stay inside the alphabet and length`() {
        for (seq in 0..63) {
            val key = FileTransfer.r2ChunkKey("dev_${"a".repeat(20)}", "S".repeat(20), seq)
            assertTrue(com.signal.receiver.firebase.MediaLaneClient.KEY_RE.matches(key))
        }
    }
}
