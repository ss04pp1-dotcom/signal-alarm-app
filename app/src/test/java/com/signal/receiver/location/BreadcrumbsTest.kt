package com.signal.receiver.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.22.5 (audit LOW "test coverage"): [Breadcrumbs.parseCrumbs] is the ONE
 * parser both sides of the crumb array share — the kid writes rows through
 * it (via the shared Crumb type) and the owner's history reads them through
 * it. A parsing regression silently loses tracking history, so every shape
 * below is contract.
 */
class BreadcrumbsTest {

    private fun row(lat: Number, lng: Number, ts: Number) =
        mapOf<String, Any>("lat" to lat, "lng" to lng, "ts" to ts)

    @Test
    fun nullRawYieldsEmptyList() {
        assertTrue(Breadcrumbs.parseCrumbs(null).isEmpty())
    }

    @Test
    fun nonListRawYieldsEmptyList() {
        // A tampered doc could hold a string / number there.
        assertTrue(Breadcrumbs.parseCrumbs("not a list").isEmpty())
        assertTrue(Breadcrumbs.parseCrumbs(42).isEmpty())
    }

    @Test
    fun parsesWellFormedRows() {
        val crumbs = Breadcrumbs.parseCrumbs(
            listOf(row(23.8103, 90.4125, 1_770_000_000_000L), row(-33.8688, 151.2093, 12))
        )
        assertEquals(2, crumbs.size)
        assertEquals(23.8103, crumbs[0].lat, 1e-9)
        assertEquals(90.4125, crumbs[0].lng, 1e-9)
        assertEquals(1_770_000_000_000L, crumbs[0].ts)
        assertEquals(-33.8688, crumbs[1].lat, 1e-9)
        assertEquals(151.2093, crumbs[1].lng, 1e-9)
        assertEquals(12L, crumbs[1].ts)
    }

    @Test
    fun integerNumbersParseAsDoublesAndLongs() {
        // Firestore can hand back Int for small values and Long for big
        // ones; the parser accepts any Number.
        val crumbs = Breadcrumbs.parseCrumbs(listOf(row(24, 90, 5)))
        assertEquals(1, crumbs.size)
        assertEquals(24.0, crumbs[0].lat, 1e-9)
        assertEquals(90.0, crumbs[0].lng, 1e-9)
        assertEquals(5L, crumbs[0].ts)
    }

    @Test
    fun malformedRowsAreDroppedButSiblingsKept() {
        // One corrupted element must never throw away the whole history.
        val raw = listOf(
            row(1.0, 2.0, 3L),
            mapOf<String, Any>("lat" to "not a number", "lng" to 2.0, "ts" to 3L),
            "garbage",
            mapOf<String, Any>(),                       // no fields
            mapOf<String, Any>("lat" to 1.0, "ts" to 3L), // missing lng
            row(4.0, 5.0, 6L),
        )
        val crumbs = Breadcrumbs.parseCrumbs(raw)
        assertEquals(2, crumbs.size)
        assertEquals(1.0, crumbs[0].lat, 1e-9)
        assertEquals(4.0, crumbs[1].lat, 1e-9)
    }

    @Test
    fun emptyListYieldsEmptyList() {
        assertTrue(Breadcrumbs.parseCrumbs(emptyList<Any>()).isEmpty())
    }

    @Test
    fun preservesOrderNewestLast() {
        // The write path appends newest last and caps with takeLast(...) —
        // the reader relies on the array order, never re-sorts by ts.
        val raw = listOf(row(0.0, 0.0, 100L), row(0.0, 0.0, 5L))
        val crumbs = Breadcrumbs.parseCrumbs(raw)
        assertEquals(100L, crumbs[0].ts)
        assertEquals(5L, crumbs[1].ts)
    }
}
