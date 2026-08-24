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
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker

object GoogleHybrid : OnlineTileSourceBase(
    "GoogleHybrid",
    0, 20, 256, ".png",
    arrayOf("https://mt1.google.com/vt/lyrs=y")
) {
    override fun getTileURLString(pMapTileIndex: Long): String {
        return getBaseUrl() + "&x=" + MapTileIndex.getX(pMapTileIndex) + "&y=" + MapTileIndex.getY(pMapTileIndex) + "&z=" + MapTileIndex.getZoom(pMapTileIndex)
    }
}

@Composable
fun LiveSatelliteMap(lat: Double, lng: Double, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    
    // Initialize OSMDroid config if not done
    remember {
        val config = Configuration.getInstance()
        config.load(context, context.getSharedPreferences("osmdroid", Context.MODE_PRIVATE))
        config.userAgentValue = context.packageName
        
        // Ensure it uses private app storage for cache to avoid requiring WRITE_EXTERNAL_STORAGE
        val basePath = java.io.File(context.cacheDir, "osmdroid")
        basePath.mkdirs()
        config.osmdroidBasePath = basePath
        
        val tileCache = java.io.File(config.osmdroidBasePath, "tiles")
        tileCache.mkdirs()
        config.osmdroidTileCache = tileCache
    }

    val mapView = remember {
        MapView(context).apply {
            setTileSource(GoogleHybrid)
            setMultiTouchControls(true)
            controller.setZoom(17.0)
        }
    }
    
    // Manage marker and center map
    val geoPoint = GeoPoint(lat, lng)
    
    // Create or update marker
    val marker = remember(mapView) {
        Marker(mapView).apply {
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            title = "Target Location"
            mapView.overlays.add(this)
        }
    }

    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose {
            mapView.onPause()
        }
    }

    AndroidView(
        factory = { mapView },
        modifier = modifier,
        update = { view ->
            marker.position = geoPoint
            view.controller.animateTo(geoPoint)
        }
    )
}
