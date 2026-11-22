package com.signal.receiver.ui.sender

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * =============================================================================
 * v1.23.91 (the "map er upore je bivinno jaygar name lekha thake — rastar
 * name oitar kotha bolsilam" round): the ON-MAP PLACE/ROAD LABELS for the
 * live tracking map.
 *
 * THE FIELD ASK (owner, 2026-11-21 08:48): the satellite map shows the
 * photo but NO names — the owner expects the Google-Maps-style overlay of
 * village names and road names on the imagery. Verified against the field
 * location (Ullapara rural, 2026-11-21):
 *   - Esri's reference-labels layer (World_Boundaries_and_Places) is EMPTY
 *     in Bangladesh (0 non-transparent pixels at z15-z19, rural AND Dhaka).
 *   - Esri's transportation overlay is empty in rural BD too.
 *   - OSM raster street tiles are blank at the exact rural tile (no mapped
 *     features) — a "street map mode" would show nothing there.
 *   - But OSM's DATA has the villages: this resolver queries the Overpass
 *     API for named places + named major roads AROUND the live point and
 *     the map draws them as always-on text labels ON the satellite photo
 *     (MapViewCompose, Marker.setTextIcon) — a real hybrid view without a
 *     labels tile layer.
 *
 * The contract mirrors [PlaceNameResolver] (v1.23.89):
 *  - CACHE: results keyed by the coordinate rounded to 2 decimals
 *    (~1.1 km cell) — a live GPS stream changes cells rarely; the lookup
 *    fires once per cell.
 *  - THROTTLE: minimum 60 s between NETWORK lookups (Overpass is a shared
 *    community service; labels move slower than the phone).
 *  - MIRRORS: five public endpoints tried in order (overpass-api.de,
 *    kumi.systems, osm.jp, private.coffee, osm.ch) — one flaky mirror
 *    must not blank the labels. v1.23.96 caps the per-call mirror tries
 *    at TWO (see [MIRRORS_PER_CALL]) so a globally slow Overpass can not
 *    burn a minute per attempt.
 *  - HONEST SILENCE: any failure (offline, non-200, timeout, unparsable
 *    body) returns null — the map keeps its previous labels or shows
 *    none. Never a placeholder, never a crash.
 *  - OWNER PHONE ONLY: called exclusively from the owner's tracking card.
 *
 * v1.23.96 (the "map er name sudhu loading obosthay ase" round): the
 * field truth — measured 2026-11-22 — is that the Overpass mirrors now
 * need 25-30+ s for even a bbox-scoped rural query (global overload;
 * the app's own 8 s read timeout never stood a chance), so the rich
 * label ladder failed on every field attempt and the owner stared at
 * the LOADING chip forever. TWO-TIER resolve now:
 *   1. [resolveAreaName] — Nominatim reverse (GET, ~0.5 s measured from
 *      the field region) returns the LOCAL AREA NAME (Bengali, via
 *      accept-language=bn,en) as one PLACE label at the live point.
 *      This is the 90% experience and it draws within a second.
 *   2. [resolve] — the full Overpass set (villages + roads around the
 *      point) still runs behind it as the RICH tier and replaces the
 *      fast label when it lands (best network, best hours).
 * Both tiers cache per cell and throttle their own lane; Nominatim's
 * usage policy (max 1 req/s, identifying UA) is respected by the same
 * 60 s throttle.
 * =============================================================================
 */
internal object MapPlaceLabels {

    private const val TAG = "MapPlaceLabels"

    /** Minimum gap between NETWORK lookups (the cache is checked first). */
    internal const val MIN_LOOKUP_INTERVAL_MS = 60_000L

    /** HTTP connect + read timeouts (ms). v1.23.96: 8 s -> 10 s — the
     * 2026-11-22 field measurements show healthy mirrors answering rural
     * queries in 8-15 s; 8 s killed even the winners. */
    private const val HTTP_TIMEOUT_MS = 10_000

    /** v1.23.96: at most this many Overpass mirrors per resolve() call —
     * a globally overloaded Overpass must not turn one label attempt
     * into a 5 x 10 s wait. The next attempt (the caller's retry ladder)
     * continues down the list via [nextMirrorStart]. */
    private const val MIRRORS_PER_CALL = 2

    /** v1.23.96: round-robin cursor into [MIRRORS] so consecutive
     * attempts start on DIFFERENT mirrors (an attempt that timed out on
     * mirror 1-2 tries 3-4 next time instead of re-dying on 1). */
    private val mirrorCursor = java.util.concurrent.atomic.AtomicInteger(0)

    /** Search radius around the live point (m). */
    internal const val RADIUS_M = 2500

    /** Max PLACE labels drawn (villages/towns) — the 250 dp card must stay readable. */
    internal const val MAX_PLACE_LABELS = 7

    /** Max ROAD labels drawn (nearest named trunk/primary/secondary/tertiary). */
    internal const val MAX_ROAD_LABELS = 2

    /** The Overpass mirrors, tried in order (v1.23.96: +private.coffee,
     * +osm.ch — the two extra public endpoints). */
    private val MIRRORS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://overpass.osm.jp/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.osm.ch/api/interpreter",
    )

    /** Cache keyed by "lat,lng" rounded to 2 decimals (~1.1 km cell). */
    private val cache = object : LinkedHashMap<String, List<MapPlaceLabel>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MapPlaceLabel>>) =
            size > 32
    }

    /** v1.23.96: the Nominatim (fast tier) cache — same cell keying, so
     * the rich tier's cached answers never shadow the fast tier's (and
     * vice versa: a cached fast answer must not make the rich tier
     * believe it already ran for this cell). */
    private val areaCache = object : LinkedHashMap<String, List<MapPlaceLabel>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MapPlaceLabel>>) =
            size > 32
    }

    @Volatile private var lastLookupAtMs = 0L

    /** v1.23.96: the fast tier's own throttle clock (Nominatim lane). */
    @Volatile private var lastAreaLookupAtMs = 0L

    /** One label to draw on the map. */
    internal data class MapPlaceLabel(
        val name: String,
        val kind: Kind,
        val lat: Double,
        val lng: Double,
    ) {
        enum class Kind { PLACE, ROAD }
    }

    /** The cache key: coordinate rounded to 2 decimals (~1.1 km). */
    internal fun cellKey(lat: Double, lng: Double): String =
        String.format(java.util.Locale.US, "%.2f,%.2f", lat, lng)

    /** Haversine distance in meters (pure; exposed for the unit test). */
    internal fun distanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6_371_000.0
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lng2 - lng1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * r * asin(sqrt(a))
    }

    /**
     * PURE — the Overpass QL query for named places + named major roads
     * around a point (exposed for the unit test).
     */
    internal fun buildQuery(lat: Double, lng: Double): String =
        "[out:json][timeout:20];" +
            "(node[place~\"^(town|village|hamlet|suburb|quarter|neighbourhood)\$\"]" +
            "(around:$RADIUS_M,${fmt(lat)},${fmt(lng)});" +
            "way[highway~\"^(trunk|primary|secondary|tertiary)\$][name]" +
            "(around:$RADIUS_M,${fmt(lat)},${fmt(lng)}););" +
            "out center 80;"

    private fun fmt(v: Double): String =
        String.format(java.util.Locale.US, "%.7f", v)

    /**
     * PURE — Overpass JSON -> the labels to draw, nearest first, deduped
     * by name, capped ([MAX_PLACE_LABELS] places + [MAX_ROAD_LABELS]
     * roads). Null when the body is not Overpass JSON (caller keeps the
     * previous labels); empty = a valid "nothing named around here".
     */
    internal fun parseOverpass(body: String, centerLat: Double, centerLng: Double): List<MapPlaceLabel>? =
        runCatching {
            val root = JSONObject(body)
            val elements = root.optJSONArray("elements") ?: return@runCatching emptyList<MapPlaceLabel>()
            val places = ArrayList<MapPlaceLabel>()
            val roads = ArrayList<MapPlaceLabel>()
            for (i in 0 until elements.length()) {
                val el = elements.optJSONObject(i) ?: continue
                val tags = el.optJSONObject("tags") ?: continue
                val name = tags.optString("name").trim()
                if (name.isEmpty()) continue
                when {
                    el.optString("type") == "node" && tags.has("place") -> {
                        val lat = el.optDouble("lat", Double.NaN)
                        val lng = el.optDouble("lon", Double.NaN)
                        if (!lat.isNaN() && !lng.isNaN()) {
                            places.add(MapPlaceLabel(name, MapPlaceLabel.Kind.PLACE, lat, lng))
                        }
                    }
                    el.optString("type") == "way" && tags.has("highway") -> {
                        val c = el.optJSONObject("center") ?: continue
                        val lat = c.optDouble("lat", Double.NaN)
                        val lng = c.optDouble("lon", Double.NaN)
                        if (!lat.isNaN() && !lng.isNaN()) {
                            roads.add(MapPlaceLabel(name, MapPlaceLabel.Kind.ROAD, lat, lng))
                        }
                    }
                }
            }
            // Nearest-first per group; dedupe by name (one village mapped
            // as several nodes / one highway as many way segments).
            val dedupedPlaces = places
                .groupBy { it.name }
                .map { (_, group) -> group.minBy { distanceM(centerLat, centerLng, it.lat, it.lng) } }
                .sortedBy { distanceM(centerLat, centerLng, it.lat, it.lng) }
                .take(MAX_PLACE_LABELS)
            val dedupedRoads = roads
                .groupBy { it.name }
                .map { (_, group) -> group.minBy { distanceM(centerLat, centerLng, it.lat, it.lng) } }
                .sortedBy { distanceM(centerLat, centerLng, it.lat, it.lng) }
                .take(MAX_ROAD_LABELS)
            dedupedPlaces + dedupedRoads
        }.getOrNull()

    /**
     * Resolve the RICH label set (the v1.23.91 Overpass tier: named
     * villages + major roads AROUND the point). Returns the cached list
     * instantly; null when throttled, offline or every mirror failed
     * (call again on the next GPS point — the cache makes a successful
     * answer sticky). An EMPTY list is a valid answer (nothing named
     * nearby) and is cached like any other.
     *
     * v1.23.96: only [MIRRORS_PER_CALL] mirrors are tried per call, and
     * the starting mirror rotates between calls — see [MIRRORS_PER_CALL].
     *
     * The throttle is armed AFTER an attempt completes, not before: the
     * caller (a Compose LaunchedEffect keyed on the ~1.1 km cell) is
     * CANCELLED mid-lookup when the phone crosses into a new cell — a
     * cancelled fetch must not eat the 60 s window or the labels for the
     * new area would never load (the old v1.23.89 resolver's callers are
     * never cancelled, so arming-before is fine THERE and wrong here).
     */
    suspend fun resolve(lat: Double, lng: Double): List<MapPlaceLabel>? = withContext(Dispatchers.IO) {
        val key = cellKey(lat, lng)
        synchronized(cache) { cache[key] }?.let { return@withContext it }
        val now = System.currentTimeMillis()
        if (now - lastLookupAtMs < MIN_LOOKUP_INTERVAL_MS) return@withContext null
        val query = buildQuery(lat, lng)
        val start = mirrorCursor.getAndAdd(MIRRORS_PER_CALL)
        val tried = (0 until MIRRORS_PER_CALL).mapNotNull { i ->
            MIRRORS[(start + i) % MIRRORS.size]
        }.distinct()
        val body = tried.firstNotNullOfOrNull { fetch(it, query) }
        lastLookupAtMs = System.currentTimeMillis()
        val parsed = body?.let { parseOverpass(it, lat, lng) } ?: return@withContext null
        synchronized(cache) { cache[key] = parsed }
        parsed
    }

    /**
     * v1.23.96: the FAST tier — the local AREA NAME for the live point
     * via Nominatim reverse geocoding (measured ~0.5 s from the field
     * region; answers in Bengali via accept-language). One PLACE label
     * at the point itself: "কাজীপুর · কাজীপুর উপজেলা" style — enough to
     * answer "phone ta kothay?" the moment the map opens, while the
     * rich Overpass tier fights the global overload in the background.
     *
     * Same contract as [resolve]: cached per cell, throttled per lane,
     * null on any failure, EMPTY when the point has no name at all.
     */
    suspend fun resolveAreaName(lat: Double, lng: Double): List<MapPlaceLabel>? =
        withContext(Dispatchers.IO) {
            val key = cellKey(lat, lng)
            synchronized(areaCache) { areaCache[key] }?.let { return@withContext it }
            val now = System.currentTimeMillis()
            if (now - lastAreaLookupAtMs < MIN_LOOKUP_INTERVAL_MS) return@withContext null
            val body = fetchNominatim(lat, lng)
            lastAreaLookupAtMs = System.currentTimeMillis()
            val parsed = body?.let { parseNominatim(it, lat, lng) } ?: return@withContext null
            synchronized(areaCache) { areaCache[key] = parsed }
            parsed
        }

    /**
     * PURE — Nominatim reverse JSON -> the labels to draw (exposed for
     * the unit test). The place chain walks the address from the most
     * local key to the broadest; the county (upazila) rides along on
     * the SAME label ("গ্রাম · উপজেলা") instead of stacking a second
     * chip at the identical point. A road name is the last resort; a
     * body without any name is a valid EMPTY answer; a non-Nominatim
     * body returns null (the caller keeps the previous labels).
     */
    internal fun parseNominatim(body: String, lat: Double, lng: Double): List<MapPlaceLabel>? =
        runCatching {
            val root = JSONObject(body)
            val address = root.optJSONObject("address")
            val place = address?.let { a ->
                listOf(
                    "neighbourhood", "quarter", "village", "hamlet",
                    "suburb", "town", "city",
                ).firstNotNullOfOrNull { k ->
                    a.optString(k).trim().takeIf { it.isNotEmpty() }
                }
            } ?: root.optString("name").trim().takeIf { it.isNotEmpty() }
            val county = address?.optString("county")?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (place != null && county != null && county != place) {
                return@runCatching listOf(
                    MapPlaceLabel("$place · $county", MapPlaceLabel.Kind.PLACE, lat, lng)
                )
            }
            if (place != null) {
                return@runCatching listOf(
                    MapPlaceLabel(place, MapPlaceLabel.Kind.PLACE, lat, lng)
                )
            }
            val road = address?.optString("road")?.trim()?.takeIf { it.isNotEmpty() }
                ?: root.optString("display_name").substringBefore(',').trim()
                    .takeIf { it.isNotEmpty() }
            if (road == null) emptyList() else listOf(
                MapPlaceLabel(road, MapPlaceLabel.Kind.ROAD, lat, lng)
            )
        }.getOrNull()

    /**
     * v1.23.96: the Nominatim reverse GET. The usage policy asks for an
     * identifying UA and <= 1 req/s — the 60 s lane throttle honors the
     * second, the UA the first. zoom=15 is the village/suburb rung.
     */
    private fun fetchNominatim(lat: Double, lng: Double): String? = runCatching {
        val url = java.net.URL(
            "https://nominatim.openstreetmap.org/reverse" +
                "?format=jsonv2&lat=${fmt(lat)}&lon=${fmt(lng)}" +
                "&zoom=15&accept-language=bn,en"
        )
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            conn.requestMethod = "GET"
            conn.setRequestProperty(
                "User-Agent",
                "SignalAlarm-owner-map/1.0 (on-map area name)"
            )
            if (conn.responseCode != 200) {
                Log.w(TAG, "nominatim HTTP ${conn.responseCode}")
                return@runCatching null
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.w(TAG, "nominatim failed: ${it.message}") }
        .getOrNull()

    /** One mirror POST; null on any failure (mirror order does the rest). */
    private fun fetch(mirror: String, query: String): String? = runCatching {
        val body = "data=" + URLEncoder.encode(query, "UTF-8")
        val conn = URL(mirror).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            conn.requestMethod = "POST"
            conn.doOutput = true
            // Overpass's usage policy asks for an identifying UA.
            conn.setRequestProperty(
                "User-Agent",
                "SignalAlarm-owner-map/1.0 (on-map place labels)"
            )
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) {
                Log.w(TAG, "overpass $mirror HTTP ${conn.responseCode}")
                return@runCatching null
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.w(TAG, "overpass $mirror failed: ${it.message}") }
        .getOrNull()
}
