package com.signal.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.22.5 (audit LOW "test coverage"): pure-helper tests for [Extensions].
 * These functions run on the owner UI (history rows, device names) and on
 * the kid side (device registration) — the formatting contracts below are
 * visible in screenshots, so regressions are user-facing.
 */
class ExtensionsTest {

    // ------------------------------------------------------------- truncate

    @Test
    fun truncateKeepsShortValuesVerbatim() {
        assertEquals("hello", Extensions.truncate("hello", 20))
    }

    @Test
    fun truncateKeepsExactLengthValueVerbatim() {
        assertEquals("12345", Extensions.truncate("12345", 5))
    }

    @Test
    fun truncateAppendsEllipsisForOverlongValues() {
        val out = Extensions.truncate("123456789", 5)
        assertEquals(5, out.length)
        assertTrue(out.endsWith("…"))
        assertEquals("1234…", out)
    }

    @Test
    fun truncateNeverGrowsTheString() {
        val long = "x".repeat(500)
        assertTrue(Extensions.truncate(long, 50).length <= 50)
    }

    // --------------------------------------------------------- relativeTime

    @Test
    fun relativeTimeBuckets() {
        val now = 1_000_000_000_000L
        assertEquals("just now", Extensions.relativeTime(now - 59_000, now))
        assertEquals("5 min ago", Extensions.relativeTime(now - 5 * 60_000, now))
        assertEquals("2 h ago", Extensions.relativeTime(now - 2 * 3_600_000, now))
        assertEquals("3 d ago", Extensions.relativeTime(now - 3 * 86_400_000, now))
    }

    @Test
    fun relativeTimeHandlesClockSkewAsJustNow() {
        // A kid phone with a fast clock can report a future timestamp — the
        // display degrades to "just now", never a negative bucket.
        assertEquals("just now", Extensions.relativeTime(60_000, 0))
    }

    // ---------------------------------------------------------- newDeviceId

    @Test
    fun newDeviceIdHasStableShape() {
        for (i in 1..50) {
            val id = Extensions.newDeviceId()
            assertTrue("prefix: $id", id.startsWith("dev_"))
            // "dev_" + 20 hex-ish chars
            assertEquals(24, id.length)
            assertTrue(id.substring(4).all { c -> c.isLetterOrDigit() })
        }
    }

    @Test
    fun newDeviceIdIsUniquePerCall() {
        val ids = (1..200).map { Extensions.newDeviceId() }.toSet()
        assertEquals(200, ids.size)
    }

    @Test
    fun newDeviceIdContainsNoDashes() {
        // The v4 UUID dashes are stripped before take(20) — the id travels
        // inside Firestore doc names and chunk ids where dashes confuse the
        // {id}__c{seq} split.
        assertNotEquals("", Extensions.newDeviceId().replace("-", ""))
        assertTrue(Extensions.newDeviceId().contains("-").not())
    }
}
