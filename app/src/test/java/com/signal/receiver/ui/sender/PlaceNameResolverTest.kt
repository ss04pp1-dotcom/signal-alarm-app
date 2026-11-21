package com.signal.receiver.ui.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * v1.23.89 (the "map er location er kono name dekha jay na" round) —
 * behavior lock for [PlaceNameResolver.composePlaceName], the pure half of
 * the owner's tracking-card place-name line. The contract these tests pin:
 *
 *   1. The smallest named place WINS and leads the line: village beats
 *      hamlet beats suburb beats town beats city (Nominatim's rural
 *      hierarchy — a village coordinate must never be labeled by the
 *      distant district town).
 *   2. The line is: place, upazila/county, district — up to three parts,
 *      comma-joined, every part trimmed.
 *   3. Blank parts are skipped, not rendered as dangling commas.
 *   4. Every part blank -> null (the UI shows NO line rather than an
 *      empty one — never a placeholder).
 *   5. The cache key rounds to 3 decimals (~110 m) — consecutive live GPS
 *      points in one spot share one lookup.
 */
class PlaceNameResolverTest {

    @Test
    fun `village county district compose the full line`() {
        assertEquals(
            "বড়হর, উল্লাপাড়া উপজেলা, সিরাজগঞ্জ জেলা",
            PlaceNameResolver.composePlaceName(
                village = "বড়হর",
                hamlet = null,
                suburb = null,
                town = null,
                city = null,
                county = "উল্লাপাড়া উপজেলা",
                stateDistrict = "সিরাজগঞ্জ জেলা",
            )
        )
    }

    @Test
    fun `village beats hamlet suburb town and city`() {
        assertEquals(
            "Village, County",
            PlaceNameResolver.composePlaceName(
                village = "Village",
                hamlet = "Hamlet",
                suburb = "Suburb",
                town = "Town",
                city = "City",
                county = "County",
                stateDistrict = null,
            )
        )
    }

    @Test
    fun `hamlet is the fallback when village is missing`() {
        assertEquals(
            "Hamlet, County",
            PlaceNameResolver.composePlaceName(
                village = "",
                hamlet = "Hamlet",
                suburb = null,
                town = null,
                city = null,
                county = "County",
                stateDistrict = null,
            )
        )
    }

    @Test
    fun `city leads when no smaller place exists`() {
        assertEquals(
            "Dhaka, Dhaka District",
            PlaceNameResolver.composePlaceName(
                village = null,
                hamlet = null,
                suburb = null,
                town = null,
                city = "Dhaka",
                county = null,
                stateDistrict = "Dhaka District",
            )
        )
    }

    @Test
    fun `district alone is a valid line`() {
        assertEquals(
            "সিরাজগঞ্জ জেলা",
            PlaceNameResolver.composePlaceName(
                village = null,
                hamlet = null,
                suburb = null,
                town = null,
                city = null,
                county = "  ",
                stateDistrict = "সিরাজগঞ্জ জেলা",
            )
        )
    }

    @Test
    fun `all blank parts produce null - no empty line`() {
        assertNull(
            PlaceNameResolver.composePlaceName(
                village = "",
                hamlet = "   ",
                suburb = null,
                town = "",
                city = null,
                county = " ",
                stateDistrict = "",
            )
        )
    }

    @Test
    fun `parts are trimmed`() {
        assertEquals(
            "Village, County, District",
            PlaceNameResolver.composePlaceName(
                village = " Village ",
                hamlet = null,
                suburb = null,
                town = null,
                city = null,
                county = "County",
                stateDistrict = " District ",
            )
        )
    }

    @Test
    fun `cache key rounds to three decimals`() {
        // Same ~110 m cell -> same key, one lookup for the whole sit.
        assertEquals(
            PlaceNameResolver.cacheKey(24.3664207, 89.5476121),
            PlaceNameResolver.cacheKey(24.3664899, 89.5476543),
        )
        // A genuinely different cell -> a different key.
        org.junit.Assert.assertNotEquals(
            PlaceNameResolver.cacheKey(24.3664207, 89.5476121),
            PlaceNameResolver.cacheKey(24.3690000, 89.5476121),
        )
    }
}
