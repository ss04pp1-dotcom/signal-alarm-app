package com.signal.receiver.ui.sender

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import org.osmdroid.tileprovider.MapTileProviderArray
import org.osmdroid.tileprovider.modules.MapTileApproximater
import org.osmdroid.tileprovider.modules.MapTileDownloader
import org.osmdroid.tileprovider.modules.MapTileFileArchiveProvider
import org.osmdroid.tileprovider.modules.MapTileSqlCacheProvider
import org.osmdroid.tileprovider.modules.NetworkAvailabliltyCheck
import org.osmdroid.tileprovider.modules.SqlTileWriter
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileAreaBorderComputer
import org.osmdroid.util.MapTileAreaZoomComputer
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker

object EsriWorldImagery : OnlineTileSourceBase(
    // v1.22.5 (audit LOW): replaced the old GoogleHybrid source, which
    // scraped Google's unofficial mt1.google.com endpoint — a ToS violation
    // that breaks without warning when Google throttles it. Esri World
    // Imagery is the standard free satellite tileset for osmdroid.
    // v1.23.89: the max zoom drops 19 -> 18 — verified from the field
    // (2026-11-21): in Bangladesh Esri's z19 requests return the
    // "Map data not yet available" PLACEHOLDER tile (a valid 256x256 JPEG
    // with that text — the server's own "no imagery here" answer, so
    // osmdroid cannot tell it from real imagery and shows it). z18 is the
    // deepest REAL imagery in both rural (Ullapara) and metro (Dhaka)
    // probes.
    // v1.23.91: the source max STAYS 18 (that is what keeps the downloader
    // off the z19 placeholder rung — findNextAppropriateProvider declines
    // zooms beyond the source max), but the VIEW cap now goes one rung
    // higher: the OverzoomTileProvider below appends a MapTileApproximater
    // that serves z19 as an upscaled crop of the real z18 tile. Never a
    // placeholder, one extra pinch of honest enlargement.
    "EsriWorldImagery",
    0, 18, 256, "",
    arrayOf(
        "https://server.arcgisonline.com/ArcGIS/rest/services/" +
            "World_Imagery/MapServer/tile/{z}/{y}/{x}"
    ),
    "Esri, Maxar, Earthstar Geographics"
) {
    override fun getTileURLString(pMapTileIndex: Long): String {
        return getBaseUrl()
            .replace("{z}", MapTileIndex.getZoom(pMapTileIndex).toString())
            .replace("{x}", MapTileIndex.getX(pMapTileIndex).toString())
            .replace("{y}", MapTileIndex.getY(pMapTileIndex).toString())
    }
}

/**
 * v1.23.91 (the "er beshi zoom hoy na" half of the round): the ONLINE-FIRST
 * provider chain with a built-in over-zoom rung.
 *
 * Order: [sql-cache, archives, DOWNLOADER, approximater].
 *  - z <= 18: exactly today's behavior — real Esri tiles, downloaded,
    cached in the same SqlTileWriter database the default provider uses.
    The approximater sits BEHIND the downloader so a cached z17 parent can
    never preempt a real z18 download (osmdroid's default MapTileProviderBasic
    puts the approximater FIRST, offline-first — right for offline maps,
    wrong for a live satellite view).
 *  - z = 19 (one rung past the source max): findNextAppropriateProvider
 *    DISQUALIFIES the downloader (zoom 19 > source max 18 — this is the
 *    same gate that ended the v1.23.89 "Map data not yet available"
 *    placeholder disease), so the request lands on the approximater,
 *    which crops + upscales the real z18 parent tile. The approximater's
 *    own providers are the sql-cache AND the downloader — an uncached
 *    parent is fetched synchronously from Esri first, so over-zoom works
 *    on a fresh pan too, and the fetched parent lands in the cache for
 *    the next time.
 *  - The "2x ENLARGED" badge (LiveSatelliteMap) tells the owner they are
 *    past the real-imagery rung, so the softness is explained, not a bug.
 */
private fun buildOverzoomProvider(ctx: Context): MapTileProviderArray {
    val receiver = SimpleRegisterReceiver(ctx)
    val writer = SqlTileWriter()
    val cacheProvider = MapTileSqlCacheProvider(receiver, EsriWorldImagery)
    val archiveProvider = MapTileFileArchiveProvider(receiver, EsriWorldImagery)
    val downloader = MapTileDownloader(
        EsriWorldImagery, writer, NetworkAvailabliltyCheck(ctx)
    )
    val approximater = MapTileApproximater()
    approximater.addProvider(cacheProvider)
    approximater.addProvider(downloader)
    return MapTileProviderArray(
        EsriWorldImagery, receiver,
        arrayOf(cacheProvider, archiveProvider, downloader, approximater),
    ).apply {
        // The same smoothness wiring MapTileProviderBasic installs (the
        // zoom-out pre-computation + the background pre-cache), minus its
        // offline-first module order.
        tileCache.protectedTileComputers.add(MapTileAreaZoomComputer(-1))
        tileCache.protectedTileComputers.add(MapTileAreaBorderComputer(1))
        tileCache.setAutoEnsureCapacity(false)
        tileCache.setStressedMemory(false)
        tileCache.preCache.addProvider(cacheProvider)
        tileCache.preCache.addProvider(downloader)
    }
}

/**
 * Hardened osmdroid-in-Compose map.
 *
 * CRASH FIXES vs the old version:
 *  1. `MapView.onDetach()` was NEVER called (only onPause). osmdroid keeps
 *     tile-loader threads + the tile cache bound to the view; recreating the
 *     composable (leave/re-enter the tracking card) left zombie MapViews
 *     behind and eventually crashed the app. It is now released via
 *     AndroidView.onRelease.
 *  2. `animateTo` ran on EVERY recomposition — now only when the target
 *     actually moves.
 *  3. All view mutations are wrapped in runCatching so a tile-provider hiccup
 *     degrades to a static map instead of a crash.
 */
@Composable
fun LiveSatelliteMap(lat: Double, lng: Double, modifier: Modifier = Modifier) {
    // v1.23.33 (audit L-23): the OSMDroid config load, the cache mkdirs and
    // the marker-attach used to run as SIDE EFFECTS inside remember{}
    // blocks — composition must not touch disk or mutate view state, and
    // remember blocks can re-execute after process restore. All of it now
    // happens exactly once inside AndroidView.factory, where view
    // construction belongs.
    //
    // Only re-center when the target actually moved (prevents the
    // re-animate-on-every-recomposition storm that janked/crashed the map).
    val lastPoint = remember { doubleArrayOf(Double.NaN, Double.NaN) }

    // v1.23.91 (the "map er upore jaygar/rastar name" round): on-map place
    // + road labels. The satellite tileset carries no labels and Esri's
    // reference-labels layer is empty in Bangladesh (verified 2026-11-21),
    // so the names come from OSM DATA (Overpass, see MapPlaceLabels) and
    // are drawn as always-on text labels ON the imagery. Keyed on the
    // ~1.1 km CELL, not the raw point — a live GPS stream must not restart
    // (and cancel) the lookup every few seconds.
    //
    // v1.23.96 (the "map er name sudhu loading e ase" round): TWO-TIER
    // load. The v1.23.95 chip honestly said LOADING while its 4-attempt
    // Overpass ladder ran — but the Overpass mirrors now need 25-30+ s
    // for a rural query (measured 2026-11-22), so EVERY attempt timed
    // out and the chip read as stuck-forever. Now:
    //   stage 1 — Nominatim area name (fast, ~0.5 s) draws IMMEDIATELY;
    //   stage 2 — the rich Overpass set retries behind it (20 s gaps)
    //     and REPLACES the fast label when it lands.
    // The chip shows LOADING only while a tier is genuinely running
    // (labels still empty), and an honest gray AREA NAMES UNAVAILABLE
    // chip when BOTH tiers failed — never a fake eternal loading. The
    // whole ladder sits in try/finally: an effect cancelled mid-ladder
    // (cell change / leaving the card) can no longer strand the chip at
    // LOADING (the v1.23.95 bug).
    val labelCell = remember(lat, lng) { MapPlaceLabels.cellKey(lat, lng) }
    val labels = remember { mutableStateOf<List<MapPlaceLabels.MapPlaceLabel>>(emptyList()) }
    val labelsLoading = remember { mutableStateOf(false) }
    val labelsFailed = remember { mutableStateOf(false) }
    val drawnLabels = remember { mutableStateOf<List<MapPlaceLabels.MapPlaceLabel>?>(null) }
    val drawnLabelMarkers = remember { ArrayList<Marker>() }
    LaunchedEffect(labelCell) {
        labelsLoading.value = true
        labelsFailed.value = false
        try {
            // Stage 1: the fast area name — usually lands in under a
            // second and the owner sees WHERE the phone is immediately.
            MapPlaceLabels.resolveAreaName(lat, lng)?.let { fast ->
                if (labels.value.isEmpty()) labels.value = fast
            }
            // Stage 2: the rich set (villages + roads). Null (throttle /
            // offline / mirrors down) keeps the fast label; the ladder
            // retries a few times before giving up honestly.
            var attempt = 0
            while (attempt < 3) {
                val rich = MapPlaceLabels.resolve(lat, lng)
                if (rich != null) {
                    labels.value = rich
                    break
                }
                attempt++
                if (attempt < 3) delay(20_000)
            }
        } finally {
            // Cancellation-safe: a cell change mid-ladder resets the
            // chip before the next ladder re-arms it.
            labelsLoading.value = false
        }
        if (labels.value.isEmpty()) labelsFailed.value = true
    }

    // v1.23.91: the live view zoom (for the "2x ENLARGED" honesty badge
    // when the owner pinches past the deepest real-imagery rung).
    val viewZoom = remember { mutableStateOf(17.0) }

    Box(modifier = modifier) {
        AndroidView(
            modifier = Modifier.matchParentSize(),
            factory = { ctx ->
            // Initialize OSMDroid config once (private app storage — no
            // legacy storage permission needed).
            runCatching {
                val config = Configuration.getInstance()
                config.load(ctx, ctx.getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
                config.userAgentValue = ctx.packageName
                val basePath = java.io.File(ctx.cacheDir, "osmdroid")
                basePath.mkdirs()
                config.osmdroidBasePath = basePath
                val tileCache = java.io.File(config.osmdroidBasePath, "tiles")
                tileCache.mkdirs()
                config.osmdroidTileCache = tileCache
            }
            MapView(ctx, buildOverzoomProvider(ctx)).apply {
                setMultiTouchControls(true)
                // v1.23.91: 18 -> 19. Rung 18 is the deepest REAL Esri
                // imagery for Bangladesh (v1.23.89, field-verified); rung 19
                // is served by the approximater chain (a 2x upscaled crop of
                // the real z18 tile — see buildOverzoomProvider), with the
                // honesty badge below so the softness is a explained feature,
                // not a "map nosto holo" report.
                setMaxZoomLevel(19.0)
                controller.setZoom(17.0)
                // v1.23.91: feed the badge state from the view's zoom events
                // (double zoom levels — anything past 18.05 is over-zoom).
                addMapListener(object : MapListener {
                    override fun onScroll(event: ScrollEvent?): Boolean = false
                    override fun onZoom(event: ZoomEvent?): Boolean {
                        event?.zoomLevel?.let { viewZoom.value = it }
                        return false
                    }
                })
                // One marker, added once; update{} moves it. tag hands it
                // over without remember-held view state.
                val m = Marker(this).apply {
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                    title = "Target Location"
                }
                overlays.add(m)
                tag = m
                runCatching { onResume() }
            }
        },
        update = { view ->
            // v1.23.91: rebuild the label markers when a fresh label list
            // arrived (list identity — resolve() only emits new lists).
            // The pin marker is removed + re-added so it always draws ON
            // TOP of the labels.
            val currentLabels = labels.value
            if (drawnLabels.value !== currentLabels) {
                drawnLabels.value = currentLabels
                runCatching {
                    val pin = view.tag as? Marker
                    if (pin != null) view.overlays.remove(pin)
                    drawnLabelMarkers.forEach { view.overlays.remove(it) }
                    drawnLabelMarkers.clear()
                    val fontSize =
                        (view.resources.displayMetrics.density * 11).toInt().coerceAtLeast(18)
                    currentLabels.forEach { lbl ->
                        val m = Marker(view)
                        m.position = GeoPoint(lbl.lat, lbl.lng)
                        m.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                        m.title = lbl.name
                        m.setTextLabelBackgroundColor(
                            if (lbl.kind == MapPlaceLabels.MapPlaceLabel.Kind.ROAD)
                                0xCC37474F.toInt() else 0xCC1B5E20.toInt()
                        )
                        m.setTextLabelForegroundColor(android.graphics.Color.WHITE)
                        m.setTextLabelFontSize(fontSize)
                        m.setTextIcon(lbl.name)
                        view.overlays.add(m)
                        drawnLabelMarkers.add(m)
                    }
                    if (pin != null) view.overlays.add(pin)
                    view.invalidate()
                }
            }
            // v1.23.33 (audit L-23, CI compile fix): no labeled return —
            // the implicit label is @AndroidView here, not @update.
            val marker = view.tag as? Marker
            if (marker != null) {
                runCatching {
                    marker.position = GeoPoint(lat, lng)
                    marker.isEnabled = true
                    if (lastPoint[0] != lat || lastPoint[1] != lng) {
                        val firstFix = lastPoint[0].isNaN() || lastPoint[1].isNaN()
                        lastPoint[0] = lat
                        lastPoint[1] = lng
                        // Round 2 fix (senderui#8): only re-center when the
                        // target actually LEFT the visible viewport. The old
                        // code called animateTo on EVERY GPS update, so every
                        // fix yanked the camera out from under the owner's
                        // own pan/zoom gestures (the map kept snapping back
                        // mid-gesture). While the phone stays on screen the
                        // marker now moves alone; once it walks off screen
                        // the camera catches up exactly once. A first fix on
                        // a fresh view always centers (NaN sentinel).
                        val center = view.mapCenter
                        val halfLat = view.latitudeSpanDouble / 2.0
                        val halfLng = view.longitudeSpanDouble / 2.0
                        val inView = lat <= center.latitude + halfLat &&
                            lat >= center.latitude - halfLat &&
                            lng <= center.longitude + halfLng &&
                            lng >= center.longitude - halfLng
                        if (firstFix || !inView) {
                            view.controller.animateTo(GeoPoint(lat, lng))
                        }
                    }
                    view.invalidate()
                }
            }
        },
        // CRITICAL: release the osmdroid view (tile threads, caches) when the
        // composable leaves composition — this is what stopped the map crash.
        onRelease = { view ->
            runCatching { view.onPause() }
            runCatching { view.onDetach() }
            drawnLabelMarkers.clear()
        },
    )

        // v1.23.91: the over-zoom honesty badge — the owner pinched past
        // the deepest REAL imagery (18), and the map is now showing 2x
        // enlarged crops of the z18 photo. Saying so on-screen prevents
        // the "map ta blur / nosto" report that a silent enlargement
        // always produces.
        if (viewZoom.value > 18.05) {
            Text(
                "2x ENLARGED — satellite detail ends at max zoom",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .background(Color(0xCC000000), androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }

        // v1.23.95→v1.23.96: the label-ladder status chip. LOADING only
        // while a tier is ACTUALLY running and nothing is drawn yet
        // (with the Nominatim fast tier this is ~1 s); the gray
        // UNAVAILABLE verdict replaces it only after both tiers failed
        // every attempt — the honest answer instead of an eternal
        // "loading" that made the field read the feature as broken.
        if (labelsLoading.value && labels.value.isEmpty()) {
            Text(
                "LOADING AREA NAMES…",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .background(Color(0xCC1B5E20), androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        } else if (labelsFailed.value && labels.value.isEmpty()) {
            Text(
                "AREA NAMES UNAVAILABLE",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .background(Color(0xCC616161), androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}
