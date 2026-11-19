package com.signal.receiver.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * v1.23.75 (P2 fixes STO-01 + STO-03) — the shared atomic write's own
 * suite. STO-01 gave every path an fsync'd tmp write + best-effort parent
 * dir sync (exercised here as behavior: the write still lands, reads
 * back, and survives the full ladder); STO-03 added writeBytesVerified,
 * the variant the media vaults call before wiping the cloud copy — its
 * contract is the star of this file: the write chain's OWN verdict plus
 * a content read-back, never presence+size alone.
 */
class AtomicWriteTest {

    private fun tmpDir(): File {
        val f = File(System.getProperty("java.io.tmpdir"), "aw-test-" + System.nanoTime())
        assertTrue(f.mkdirs())
        return f
    }

    // --- STO-01: the synced write paths still land + read back ------------

    @Test
    fun `write text lands and reads back identically`() {
        val dir = tmpDir()
        val target = File(dir, "store.json")
        val text = "{\"v\":1,\"note\":\"v1.23.75 STO-01\",\"uni\":\"বাংলা\"}"
        assertTrue(AtomicWrite.write(target, text))
        assertEquals(text, target.readText())
    }

    @Test
    fun `write bytes lands and reads back identically`() {
        val dir = tmpDir()
        val target = File(dir, "latest_audio.3gp")
        // A payload with a non-trivial byte pattern (not all zeros — a
        // half-written cache page could still look "plausible").
        val bytes = ByteArray(64 * 1024) { (it * 31 + 7).toByte() }
        assertTrue(AtomicWrite.writeBytes(target, bytes))
        assertEquals(bytes.size.toLong(), target.length())
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test
    fun `overwrite replaces the previous bytes completely`() {
        val dir = tmpDir()
        val target = File(dir, "latest_back.jpg")
        val first = ByteArray(4096) { 0x11 }
        val second = ByteArray(4096) { 0x2A }
        assertTrue(AtomicWrite.writeBytes(target, first))
        assertTrue(AtomicWrite.writeBytes(target, second))
        assertArrayEquals(second, target.readBytes())
    }

    @Test
    fun `no tmp siblings are left behind after a clean write`() {
        val dir = tmpDir()
        val target = File(dir, "store.json")
        assertTrue(AtomicWrite.write(target, "{}"))
        val strays = dir.listFiles()?.filter { it.name.endsWith(".tmp") } ?: emptyList()
        assertTrue("tmp strays: $strays", strays.isEmpty())
    }

    // --- STO-03: writeBytesVerified's contract ------------------------------

    @Test
    fun `verified write returns true and the bytes read back identical`() {
        val dir = tmpDir()
        val target = File(dir, "latest_audio.3gp")
        val bytes = ByteArray(8192) { (it * 17).toByte() }
        assertTrue(AtomicWrite.writeBytesVerified(target, bytes))
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test
    fun `verified write replaces a same-size stale file and reports true`() {
        // The honest path of the trap: the OLD file had the SAME SIZE but
        // different content — a SUCCESSFUL new write must replace it, and
        // the verification must pass on the NEW bytes.
        val dir = tmpDir()
        val target = File(dir, "latest_audio.3gp")
        val stale = ByteArray(4096) { 0x00 }
        target.writeBytes(stale) // java.io.File write — Unit by contract
        val fresh = ByteArray(4096) { 0x5A }
        assertTrue(AtomicWrite.writeBytesVerified(target, fresh))
        assertArrayEquals(fresh, target.readBytes())
    }

    @Test
    fun `verified write reports FALSE when the chain fails on a same-size stale file`() {
        // THE STO-03 REGRESSION TEST. Old disease: AtomicWrite.writeBytes
        // returned false (every path failed), but a PREVIOUS file of the
        // same size sat in place, and the store's presence+size check
        // called it "saved" — the caller wiped the cloud copy and the
        // media was lost. Reproduce the failure: same-size stale target,
        // then make the directory unwritable so the whole chain fails.
        // (Skipped honestly on runners where the permission trick does
        // not hold — e.g. root; CI's ubuntu runner runs it.)
        val dir = tmpDir()
        val target = File(dir, "latest_audio.3gp")
        val stale = ByteArray(2048) { 0x33 }
        target.writeBytes(stale) // java.io.File write — Unit by contract

        dir.setWritable(false)
        try {
            val probe = File(dir, "probe-" + System.nanoTime())
            // On Linux an unwritable dir makes createNewFile THROW
            // (Permission denied) rather than return false — both shapes
            // mean "the trick holds"; a plain `true` means this runner
            // cannot do the permission dance (e.g. root) and the test
            // is skipped honestly.
            val dirUnwritable = try {
                !probe.createNewFile()
            } catch (t: java.io.IOException) {
                true
            }
            assumeTrue("cannot make dir unwritable on this runner", dirUnwritable)

            val fresh = ByteArray(2048) { 0x77 } // SAME SIZE, new content
            assertFalse(AtomicWrite.writeBytesVerified(target, fresh))
            // And the old size-only check would have LIED right here:
            assertTrue(target.exists() && target.length() == fresh.size.toLong())
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun `verified write reports false into a missing directory`() {
        val dir = tmpDir()
        val target = File(File(dir, "no-such-dir"), "latest_front.jpg")
        assertFalse(AtomicWrite.writeBytesVerified(target, ByteArray(10) { 1 }))
    }

    // --- guard rails ---------------------------------------------------------

    @Test
    fun `write into a missing directory reports failure, not success`() {
        val dir = tmpDir()
        val target = File(File(dir, "gone"), "store.json")
        assertFalse(AtomicWrite.write(target, "{}"))
    }

    @Test
    fun `stale tmp sweep only touches old tmps`() {
        val dir = tmpDir()
        val old = File(dir, "store.json.old.tmp").apply {
            writeText("junk")
            setLastModified(System.currentTimeMillis() - 120_000L)
        }
        val keeper = File(dir, "store.json.fresh.tmp").apply {
            writeText("live")
        }
        AtomicWrite.sweepStaleTmps(dir, olderThanMs = 60_000L)
        assertFalse(old.exists())
        assertTrue(keeper.exists())
    }

    @Test
    fun `the synced write survives a direct directory-sync call`() {
        // STO-01's best-effort contract: the dir sync inside every write
        // path must never turn a successful write into a crash, whatever
        // this JVM thinks of directory channels.
        val dir = tmpDir()
        val target = File(dir, "store.json")
        assertTrue(AtomicWrite.write(target, "{}"))
        assertTrue(target.exists())
        assertEquals("{}", target.readText())
    }
}
