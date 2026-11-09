package com.signal.receiver.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * v1.23.33 (audit L-35): the file browser's path jail finally has a JVM
 * suite. The jail ([FileBrowser.jailedFile]) is the app's #1 security
 * control — every browse/download/peek path funnels through it (M-46 made
 * it the ONE copy) — yet it shipped with zero direct tests: only the
 * end-to-end listing flow touched it, and only on a device. These tests
 * pin the contract on a temp dir:
 *
 *   accept: the root itself, dirs and files under it, .. that STAYS inside;
 *   reject: blank, absolute paths outside, ../.. escapes, sibling dirs
 *           whose name merely STARTS with the root's name (the classic
 *           missing-slash prefix bug), and symlinks resolving outside.
 */
class FileBrowserTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun jailRoot(): File {
        val root = tmp.newFolder("storage")
        // A child that exists, so canonical paths are stable.
        File(root, "DCIM").mkdirs()
        File(root, "DCIM/photo.jpg").writeText("x")
        return root
    }

    // ------------------------------------------------------------ accepts

    @Test
    fun `root itself is accepted`() {
        val root = jailRoot()
        assertEquals(root.canonicalPath, FileBrowser.jailedFile(root.canonicalPath, root.canonicalPath)?.canonicalPath)
    }

    @Test
    fun `file directly under the root is accepted`() {
        val root = jailRoot()
        val p = File(root, "DCIM/photo.jpg").canonicalPath
        assertEquals(p, FileBrowser.jailedFile(p, root.canonicalPath)?.canonicalPath)
    }

    @Test
    fun `dotdot that stays inside the root is accepted`() {
        val root = jailRoot()
        val inside = File(root, "DCIM/../Music").canonicalPath
        File(inside).mkdirs()
        assertEquals(inside, FileBrowser.jailedFile(inside, root.canonicalPath)?.canonicalPath)
    }

    @Test
    fun `whitespace around the path is tolerated`() {
        val root = jailRoot()
        val p = File(root, "DCIM").canonicalPath
        assertEquals(p, FileBrowser.jailedFile("  $p  ", root.canonicalPath)?.canonicalPath)
    }

    // ------------------------------------------------------------ rejects

    @Test
    fun `blank and null are rejected`() {
        val root = jailRoot()
        assertNull(FileBrowser.jailedFile(null, root.canonicalPath))
        assertNull(FileBrowser.jailedFile("", root.canonicalPath))
        assertNull(FileBrowser.jailedFile("   ", root.canonicalPath))
    }

    @Test
    fun `absolute path outside the root is rejected`() {
        val root = jailRoot()
        assertNull(FileBrowser.jailedFile("/etc/passwd", root.canonicalPath))
        assertNull(FileBrowser.jailedFile("/data/data/com.other.app", root.canonicalPath))
        assertNull(FileBrowser.jailedFile("/proc/self/maps", root.canonicalPath))
    }

    @Test
    fun `dotdot escape out of the root is rejected`() {
        val root = jailRoot()
        val escape = File(root, "DCIM/../../..").canonicalPath
        assertNull(FileBrowser.jailedFile("$root/DCIM/../../..", root.canonicalPath))
        assertNull(FileBrowser.jailedFile(escape, root.canonicalPath))
    }

    @Test
    fun `sibling whose name starts with the root name is rejected (prefix-slash bug)`() {
        val root = jailRoot()
        val evil = File(root.parentFile, root.name + "-evil")
        evil.mkdirs()
        try {
            assertNull(FileBrowser.jailedFile(evil.canonicalPath, root.canonicalPath))
        } finally {
            evil.delete()
        }
    }

    @Test
    fun `parent of the root is rejected`() {
        val root = jailRoot()
        assertNull(FileBrowser.jailedFile(root.parentFile.canonicalPath, root.canonicalPath))
    }

    @Test
    fun `symlink resolving outside the root is rejected`() {
        val root = jailRoot()
        val outside = tmp.newFolder("outside")
        val link = File(root, "escape-link")
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
            assertNull(FileBrowser.jailedFile(link.canonicalPath, root.canonicalPath))
        } catch (_: java.nio.file.FileSystemException) {
            // Environments without symlink permission (some CI sandboxes):
            // the canonicalization contract is still exercised by the other
            // tests; skip rather than fail.
        } finally {
            runCatching { link.delete() }
        }
    }
}
