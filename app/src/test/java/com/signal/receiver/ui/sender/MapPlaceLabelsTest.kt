package com.signal.receiver.ui.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.91 (the "map er upore je bivinno jaygar name lekha thake — rastar
 * name oitar kotha bolsilam" round) — behavior lock for the pure half of
 * [MapPlaceLabels], the on-map place/road labels drawn over the satellite
 * imagery. The contract these tests pin:
 *
 *   1. Overpass place nodes + named road ways become labels with the right
 *      kind and coordinates.
 *   2. Unnamed elements are skipped (no blank labels).
 *   3. Duplicate names collapse to ONE label at the NEAREST occurrence
 *      (one village mapped as several nodes, one highway as many way
 *      segments).
 *   4. Labels sort nearest-first and cap at MAX_PLACE_LABELS places +
 *      MAX_ROAD_LABELS roads (the 250 dp card must stay readable).
 *   5. A non-Overpass body -> null (the caller keeps the previous labels);
 *      an empty element list -> EMPTY (a valid "nothing named around").
 *   6. The cache cell rounds to 2 decimals (~1.1 km).
 *   7. The query carries the exact coordinate and both filters.
 */
class MapPlaceLabelsTest {

    private val lat = 24.3664207
    private val lng = 89.5476121

    private fun overpass(vararg elements: String) =
        """{"version":0.6,"generator":"test","elements":[${elements.joinToString(",")}]}"""

    private fun placeNode(name: String, nlat: Double, nlng: Double, kind: String = "village") =
        """{"type":"node","id":1,"lat":$nlat,"lon":$nlng,"tags":{"place":"$kind","name":"$name"}}"""

    private fun roadWay(name: String, wlat: Double, wlng: Double, highway: String = "primary") =
        """{"type":"way","id":2,"center":{"lat":$wlat,"lon":$wlng},"tags":{"highway":"$highway","name":"$name"}}"""

    @Test
    fun `place node and road way become labels with their kind and position`() {
        val labels = MapPlaceLabels.parseOverpass(
            overpass(
                placeNode("বড়হর", lat + 0.005, lng),
                roadWay("N5", lat, lng + 0.004),
            ),
            lat, lng,
        )!!
        assertEquals(2, labels.size)
        val place = labels.first { it.kind == MapPlaceLabels.MapPlaceLabel.Kind.PLACE }
        assertEquals("বড়হর", place.name)
        assertEquals(lat + 0.005, place.lat, 1e-9)
        val road = labels.first { it.kind == MapPlaceLabels.MapPlaceLabel.Kind.ROAD }
        assertEquals("N5", road.name)
    }

    @Test
    fun `unnamed elements are skipped`() {
        val labels = MapPlaceLabels.parseOverpass(
            overpass(
                """{"type":"node","id":3,"lat":$lat,"lon":$lng,"tags":{"place":"village"}}""",
                """{"type":"way","id":4,"center":{"lat":$lat,"lon":$lng},"tags":{"highway":"primary"}}""",
                roadWay("N5", lat, lng),
            ),
            lat, lng,
        )!!
        assertEquals(listOf("N5"), labels.map { it.name })
    }

    @Test
    fun `duplicate names keep only the nearest occurrence`() {
        // "Barohor" mapped as two nodes; the nearer one wins.
        val labels = MapPlaceLabels.parseOverpass(
            overpass(
                placeNode("Barohor", lat + 0.010, lng),
                placeNode("Barohor", lat + 0.001, lng),
            ),
            lat, lng,
        )!!
        assertEquals(1, labels.size)
        assertEquals(lat + 0.001, labels[0].lat, 1e-9)
    }

    @Test
    fun `labels sort nearest first and respect the caps`() {
        val many = (1..12).map { i ->
            placeNode("V$i", lat + i * 0.001, lng)
        }.joinToString(",")
        val manyRoads = (1..6).map { i ->
            roadWay("R$i", lat, lng + i * 0.001)
        }.joinToString(",")
        val labels = MapPlaceLabels.parseOverpass(overpass(many, manyRoads), lat, lng)!!
        val places = labels.filter { it.kind == MapPlaceLabels.MapPlaceLabel.Kind.PLACE }
        val roads = labels.filter { it.kind == MapPlaceLabels.MapPlaceLabel.Kind.ROAD }
        assertEquals(MapPlaceLabels.MAX_PLACE_LABELS, places.size)
        assertEquals(MapPlaceLabels.MAX_ROAD_LABELS, roads.size)
        // Nearest-first: V1 (0.001 away) before V2 (0.002 away)...
        assertEquals("V1", places[0].name)
        assertEquals("V2", places[1].name)
        assertEquals("R1", roads[0].name)
    }

    @Test
    fun `an empty element list is a valid empty answer`() {
        val labels = MapPlaceLabels.parseOverpass(overpass(), lat, lng)!!
        assertTrue(labels.isEmpty())
    }

    @Test
    fun `a non-overpass body returns null - keep the previous labels`() {
        assertNull(MapPlaceLabels.parseOverpass("<html>blocked</html>", lat, lng))
        assertNull(MapPlaceLabels.parseOverpass("not json at all", lat, lng))
    }

    @Test
    fun `cache cell rounds to two decimals - a live gps stream shares one lookup`() {
        assertEquals(
            MapPlaceLabels.cellKey(24.3664207, 89.5476121),
            MapPlaceLabels.cellKey(24.3669899, 89.5476543),
        )
        org.junit.Assert.assertNotEquals(
            MapPlaceLabels.cellKey(24.3664207, 89.5476121),
            MapPlaceLabels.cellKey(24.3764207, 89.5476121),
        )
    }

    @Test
    fun `the query carries the coordinate and both filters`() {
        val q = MapPlaceLabels.buildQuery(lat, lng)
        assertTrue(q.contains("(around:${MapPlaceLabels.RADIUS_M},24.3664207,89.5476121)"))
        assertTrue(q.contains("[place~"))
        assertTrue(q.contains("[highway~"))
        // The road filter demands a name — unnamed ways stay out.
        assertTrue(q.contains("[name]"))
    }

    @Test
    fun `distance is haversine-meters - one degree of latitude is about 111 km`() {
        val d = MapPlaceLabels.distanceM(24.0, 89.0, 25.0, 89.0)
        assertTrue("was $d", d in 110_000.0..112_000.0)
    }

    // -------------------------------------------------------------------------
    // v1.23.96: the Nominatim FAST tier (parseNominatim) — the measured
    // field answer for the rural point is e.g.
    // {"name":"কাজীপুর","address":{"town":"কাজীপুর","county":"কাজীপুর উপজেলা", ...}}
    // -------------------------------------------------------------------------

    private fun nominatim(name: String? = null, address: String? = null, display: String? = null): String {
        val n = when {
            name != null -> "\"name\":\"$name\""
            else -> "\"name\":\"\""
        }
        val a = when {
            address != null -> ",\"address\":$address"
            else -> ""
        }
        val d = when {
            display != null -> ",\"display_name\":\"$display\""
            else -> ""
        }
        return "{$n$a$d}"
    }

    @Test
    fun `nominatim town and county ride on ONE place label`() {
        val labels = MapPlaceLabels.parseNominatim(
            nominatim(
                name = "কাজীপুর",
                address = """{"town":"কাজীপুর","county":"কাজীপুর উপজেলা","state":"রাজশাহী বিভাগ"}""",
            ),
            lat, lng,
        )!!
        assertEquals(1, labels.size)
        assertEquals("কাজীপুর · কাজীপুর উপজেলা", labels[0].name)
        assertEquals(MapPlaceLabels.MapPlaceLabel.Kind.PLACE, labels[0].kind)
        assertEquals(lat, labels[0].lat, 1e-9)
        assertEquals(lng, labels[0].lng, 1e-9)
    }

    @Test
    fun `nominatim without county keeps the bare village name`() {
        val labels = MapPlaceLabels.parseNominatim(
            nominatim(
                name = "বড়হর",
                address = """{"village":"বড়হর"}""",
            ),
            lat, lng,
        )!!
        assertEquals(listOf("বড়হর"), labels.map { it.name })
    }

    @Test
    fun `nominatim most local key wins over broader ones`() {
        // village + town + city all present -> the village is the label.
        val labels = MapPlaceLabels.parseNominatim(
            nominatim(
                name = "সিরাজগঞ্জ",
                address = """{"city":"সিরাজগঞ্জ","town":"কাজীপুর","village":"ছোটহর"}""",
            ),
            lat, lng,
        )!!
        assertEquals("ছোটহর", labels[0].name)
    }

    @Test
    fun `nominatim duplicate county and place do not double the name`() {
        val labels = MapPlaceLabels.parseNominatim(
            nominatim(
                name = "কাজীপুর",
                address = """{"town":"কাজীপুর","county":"কাজীপুর"}""",
            ),
            lat, lng,
        )!!
        assertEquals("কাজীপুর", labels[0].name)
    }

    @Test
    fun `nominatim road is the fallback when no place exists`() {
        val labels = MapPlaceLabels.parseNominatim(
            nominatim(
                name = "",
                address = """{"road":"ঢাকা-রংপুর মহাসড়ক"}""",
            ),
            lat, lng,
        )!!
        assertEquals(1, labels.size)
        assertEquals("ঢাকা-রংপুর মহাসড়ক", labels[0].name)
        assertEquals(MapPlaceLabels.MapPlaceLabel.Kind.ROAD, labels[0].kind)
    }

    @Test
    fun `nominatim display_name first segment is the last resort`() {
        val labels = MapPlaceLabels.parseNominatim(
            nominatim(display = "কাজীপুর, সিরাজগঞ্জ জেলা, বাংলাদেশ"),
            lat, lng,
        )!!
        assertEquals("কাজীপুর", labels[0].name)
    }

    @Test
    fun `a body with no name at all is a valid empty answer`() {
        val labels = MapPlaceLabels.parseNominatim("{}", lat, lng)!!
        assertTrue(labels.isEmpty())
    }

    @Test
    fun `a non-nominatim body returns null - keep the previous labels`() {
        assertNull(MapPlaceLabels.parseNominatim("<html>blocked</html>", lat, lng))
        assertNull(MapPlaceLabels.parseNominatim("not json at all", lat, lng))
    }
}
