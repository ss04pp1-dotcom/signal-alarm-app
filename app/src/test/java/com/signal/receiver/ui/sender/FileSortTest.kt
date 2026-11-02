package com.signal.receiver.ui.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.4 — behavior lock for the file-browser ordering (owner request
 * 2026-11-01: "files er sort-by: notungulo prothome ashbe — erokom filter
 * korar option rakho"). The contract these tests pin:
 *
 *   1. Directories ALWAYS form the first block, in EVERY mode — a parent
 *      must be able to navigate folders even in a 500-file listing.
 *   2. NEWEST (the DEFAULT): within each block, newer lastModified first.
 *   3. OLDEST / NAME / LARGEST apply within each block as named.
 *   4. Ties are stable (case-insensitive name order), and the function
 *      never mutates the input list.
 */
class FileSortTest {

    private fun entry(
        name: String,
        isDir: Boolean = false,
        size: Long = 0,
        m: Long,
    ) = FileEntry(name = name, path = "/x/$name", isDir = isDir, size = size, lastModified = m)

    private val mixed = listOf(
        entry("banana.jpg", m = 100),        // file, older
        entry("FolderOld", isDir = true, m = 100),
        entry("apple.jpg", m = 300),         // file, newest
        entry("FolderNew", isDir = true, m = 900),
        entry("Cherry.jpg", m = 200),        // file, middle (case-insensitive name order)
        entry("big_video.mp4", size = 9_000_000, m = 50),
        entry("tiny.txt", size = 10, m = 400),
    )

    @Test
    fun `dirs always first in every mode`() {
        FileSortMode.entries.forEach { mode ->
            val out = sortFileEntries(mixed, mode)
            val firstFileIdx = out.indexOfFirst { !it.isDir }
            val lastDirIdx = out.indexOfLast { it.isDir }
            assertTrue(
                "mode $mode must keep all dirs before all files (firstFile=$firstFileIdx, lastDir=$lastDirIdx)",
                firstFileIdx == -1 || lastDirIdx < firstFileIdx,
            )
        }
    }

    @Test
    fun `newest default puts newest files first`() {
        val out = sortFileEntries(mixed, FileSortMode.NEWEST)
        // Dir block first (newest dir first), then files newest-first:
        // tiny.txt(400) > apple(300) > Cherry(200) > banana(100) > video(50).
        assertEquals("FolderNew", out[0].name)
        assertEquals("FolderOld", out[1].name)
        val files = out.filter { !it.isDir }
        assertEquals(listOf(400L, 300L, 200L, 100L, 50L), files.map { it.lastModified })
        assertEquals("tiny.txt", files[0].name)
    }

    @Test
    fun `oldest reverses the file order`() {
        val files = sortFileEntries(mixed, FileSortMode.OLDEST).filter { !it.isDir }
        assertEquals(listOf(50L, 100L, 200L, 300L, 400L), files.map { it.lastModified })
        assertEquals("big_video.mp4", files[0].name)
    }

    @Test
    fun `name mode ignores mtime and size`() {
        val out = sortFileEntries(mixed, FileSortMode.NAME)
        assertEquals("FolderNew", out[0].name) // dirs block, alphabetical
        assertEquals("FolderOld", out[1].name)
        val files = out.filter { !it.isDir }.map { it.name }
        assertEquals(listOf("apple.jpg", "banana.jpg", "big_video.mp4", "Cherry.jpg", "tiny.txt"), files)
    }

    @Test
    fun `largest puts the video first`() {
        val files = sortFileEntries(mixed, FileSortMode.LARGEST).filter { !it.isDir }
        assertEquals("big_video.mp4", files[0].name)
        assertEquals(9_000_000L, files[0].size)
        assertEquals("tiny.txt", files[1].name) // 10 B beats the 0-byte rest
    }

    @Test
    fun `newest ties fall back to name order`() {
        val tied = listOf(
            entry("b.txt", m = 100),
            entry("a.txt", m = 100),
            entry("C.txt", m = 100),
        )
        assertEquals(
            listOf("a.txt", "b.txt", "C.txt"),
            sortFileEntries(tied, FileSortMode.NEWEST).map { it.name },
        )
    }

    @Test
    fun `sorter never mutates the input`() {
        val input = mixed.toMutableList()
        sortFileEntries(input, FileSortMode.LARGEST)
        assertEquals(mixed, input)
    }

    @Test
    fun `newest is the default mode in the UI state`() {
        // The whole request: NEW files must come FIRST out of the box.
        assertEquals(FileSortMode.NEWEST, FileBrowserUiState().sortMode)
    }

    @Test
    fun `empty and single-entry listings survive every mode`() {
        FileSortMode.entries.forEach { mode ->
            assertTrue(sortFileEntries(emptyList(), mode).isEmpty())
            val one = sortFileEntries(listOf(entry("only.jpg", m = 5)), mode)
            assertEquals(1, one.size)
            assertEquals("only.jpg", one[0].name)
        }
    }
}
