package com.signal.receiver.ui.sender

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.util.GeoPoint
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
    // probes; the view-level cap below keeps the pinch gesture from ever
    // reaching the placeholder rung.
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

    AndroidView(
        modifier = modifier,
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
            MapView(ctx).apply {
                setTileSource(EsriWorldImagery)
                setMultiTouchControls(true)
                // v1.23.89: the view-level mirror of the source cap above —
                // zoom gestures stop at 18, the deepest REAL Esri imagery in
                // Bangladesh; one more pinch used to paint the whole map
                // with "Map data not yet available" placeholders.
                setMaxZoomLevel(18.0)
                controller.setZoom(17.0)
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
            // v1.23.33 (audit L-23, CI compile fix): no labeled return —
            // the implicit label is @AndroidView here, not @update.
            val marker = view.tag as? Marker
            if (marker != null) {
                runCatching {
                    marker.position = GeoPoint(lat, lng)
                    marker.isEnabled = true
                    if (lastPoint[0] != lat || lastPoint[1] != lng) {
                        lastPoint[0] = lat
                        lastPoint[1] = lng
                        view.controller.animateTo(GeoPoint(lat, lng))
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
        },
    )
}
