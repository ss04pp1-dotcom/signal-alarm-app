package com.signal.receiver.ui.sender

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * =============================================================================
 * v1.23.89 (the "map er location er kono name dekha jay na" round): the
 * owner-side REVERSE GEOCODER for the live tracking card.
 *
 * THE FIELD ASK (owner, 2026-11-21 06:03): the tracking card showed bare
 * coordinates (24.3664207, 89.5476121) over a satellite map with no place
 * name — the owner could not tell WHICH village/upazila the phone is in
 * without leaving the app. The satellite tileset carries no labels, and the
 * Esri reference-labels layer is empty at rural Bangladesh zooms (verified:
 * 0 non-transparent pixels at z15/z17/z18 for the field location).
 *
 * THE ANSWER: OpenStreetMap's Nominatim reverse-geocode API resolves the
 * exact village + upazila + district for a rural coordinate (verified for
 * the field location: village, upazila, district in Bangla). One HTTPS GET
 * per ~110 m cell, throttled and cached:
 *
 *  - CACHE: results keyed by the coordinate rounded to 3 decimals (~110 m)
 *    — a live GPS stream emits a point every few seconds, but consecutive
 *    points almost always round to the same cell; the lookup fires once per
 *    cell, not once per point.
 *  - THROTTLE: minimum 15 s between NETWORK lookups (Nominatim's policy
 *    asks for <= 1 req/s and sensible burst behavior; a live session here
 *    costs <= 4 lookups/min worst case, a brief check far below that).
 *  - HONEST SILENCE: any failure (no network, non-200, timeout, unparsable
 *    body) returns null — the card simply shows no name line. Never a
 *    placeholder, never a crash.
 *  - OWNER PHONE ONLY: this resolver is called exclusively from the owner's
 *    tracking collector (the kid phone never touches Nominatim).
 * =============================================================================
 */
internal object PlaceNameResolver {

    private const val TAG = "PlaceNameResolver"

    /** Minimum gap between NETWORK lookups (the cache is checked first). */
    internal const val MIN_LOOKUP_INTERVAL_MS = 15_000L

    /** HTTP connect + read timeouts (ms) — the collector must not hang. */
    private const val HTTP_TIMEOUT_MS = 8_000

    /** Cache keyed by "lat,lng" rounded to 3 decimals (~110 m cell). */
    private val cache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) =
            size > 64 // a whole day of driving fits in 64 cells; beyond that the oldest fade
    }

    @Volatile private var lastLookupAtMs = 0L

    /**
     * PURE — the address parts Nominatim returns, in local-first priority,
     * into the one line the tracking card shows: the smallest named place
     * first, then the upazila/county, then the district. Exposed for the
     * unit test ([PlaceNameResolverTest]); null when every part is blank
     * (the caller shows no line rather than an empty one).
     */
    internal fun composePlaceName(
        village: String?,
        hamlet: String?,
        suburb: String?,
        town: String?,
        city: String?,
        county: String?,
        stateDistrict: String?,
    ): String? {
        val place = listOfNotNull(
            village?.trim().orEmpty().ifBlank { null },
            hamlet?.trim().orEmpty().ifBlank { null },
            suburb?.trim().orEmpty().ifBlank { null },
            town?.trim().orEmpty().ifBlank { null },
            city?.trim().orEmpty().ifBlank { null },
        ).firstOrNull()
        val parts = listOfNotNull(
            place,
            county?.trim().orEmpty().ifBlank { null },
            stateDistrict?.trim().orEmpty().ifBlank { null },
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    /** The cache key: coordinate rounded to 3 decimals (~110 m). */
    internal fun cacheKey(lat: Double, lng: Double): String =
        String.format(java.util.Locale.US, "%.3f,%.3f", lat, lng)

    /**
     * Resolve the place name for a coordinate. Returns the cached value
     * instantly, or performs one throttled network lookup (null when
     * throttled, offline, or the answer is empty — call again on the next
     * GPS point; the cache makes the successful answer sticky).
     */
    suspend fun resolve(lat: Double, lng: Double): String? = withContext(Dispatchers.IO) {
        val key = cacheKey(lat, lng)
        synchronized(cache) { cache[key] }?.let { return@withContext it }
        val now = System.currentTimeMillis()
        if (now - lastLookupAtMs < MIN_LOOKUP_INTERVAL_MS) return@withContext null
        lastLookupAtMs = now
        runCatching {
            val url = URL(
                "https://nominatim.openstreetmap.org/reverse" +
                    "?lat=$lat&lon=$lng&format=jsonv2&zoom=14&accept-language=bn,en"
            )
            val conn = url.openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = HTTP_TIMEOUT_MS
                conn.readTimeout = HTTP_TIMEOUT_MS
                conn.instanceFollowRedirects = true
                // Nominatim's usage policy requires an identifying UA.
                conn.setRequestProperty(
                    "User-Agent",
                    "SignalAlarm-owner-map/1.0 (own-device location name lookup)"
                )
                conn.setRequestProperty("Accept", "application/json")
                if (conn.responseCode != 200) {
                    Log.w(TAG, "reverse geocode HTTP ${conn.responseCode}")
                    return@runCatching null
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                parsePlaceName(body)
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w(TAG, "reverse geocode failed: ${it.message}") }
            .getOrNull()
            ?.also { name ->
                synchronized(cache) { cache[key] = name }
            }
    }

    /** Parse Nominatim's jsonv2 body -> the composed line (null on nothing). */
    private fun parsePlaceName(body: String): String? = runCatching {
        val root = JSONObject(body)
        val addr = root.optJSONObject("address") ?: return@runCatching null
        val name = composePlaceName(
            village = addr.optString("village"),
            hamlet = addr.optString("hamlet"),
            suburb = addr.optString("suburb"),
            town = addr.optString("town"),
            city = addr.optString("city"),
            county = addr.optString("county"),
            stateDistrict = addr.optString("state_district"),
        )
        // Even without an address object breakdown, display_name's first
        // segments are better than nothing (e.g. a road + locality).
        name ?: root.optString("display_name")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(2)
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
    }.getOrNull()
}
