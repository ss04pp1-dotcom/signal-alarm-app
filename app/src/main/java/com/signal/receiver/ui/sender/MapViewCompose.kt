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
    "EsriWorldImagery",
    0, 19, 256, "",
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
    val context = LocalContext.current

    // Initialize OSMDroid config once (private app storage — no legacy
    // storage permission needed).
    remember {
        val config = Configuration.getInstance()
        config.load(context, context.getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
        config.userAgentValue = context.packageName
        val basePath = java.io.File(context.cacheDir, "osmdroid")
        basePath.mkdirs()
        config.osmdroidBasePath = basePath
        val tileCache = java.io.File(config.osmdroidBasePath, "tiles")
        tileCache.mkdirs()
        config.osmdroidTileCache = tileCache
    }

    val mapView = remember {
        MapView(context).apply {
            setTileSource(EsriWorldImagery)
            setMultiTouchControls(true)
            controller.setZoom(17.0)
        }
    }

    // One marker, added once. Position is updated in AndroidView.update.
    val marker = remember(mapView) {
        Marker(mapView).apply {
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            title = "Target Location"
        }
    }
    remember(mapView) { mapView.overlays.add(marker) }

    // Only re-center when the target actually moved (prevents the
    // re-animate-on-every-recomposition storm that janked/crashed the map).
    val lastPoint = remember { doubleArrayOf(Double.NaN, Double.NaN) }

    DisposableEffect(mapView) {
        runCatching { mapView.onResume() }
        onDispose {
            runCatching { mapView.onPause() }
        }
    }

    AndroidView(
        factory = { mapView },
        modifier = modifier,
        update = { view ->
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
        },
        // CRITICAL: release the osmdroid view (tile threads, caches) when the
        // composable leaves composition — this is what stopped the map crash.
        onRelease = { view ->
            runCatching { view.onPause() }
            runCatching { view.onDetach() }
        },
    )
}
