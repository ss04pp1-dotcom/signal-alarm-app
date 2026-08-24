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

object EsriSatellite : OnlineTileSourceBase(
    "EsriSatellite",
    0, 19, 256, ".png",
    arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/")
) {
    override fun getTileURLString(pMapTileIndex: Long): String {
        return baseUrl + MapTileIndex.getZoom(pMapTileIndex) + "/" + MapTileIndex.getY(pMapTileIndex) + "/" + MapTileIndex.getX(pMapTileIndex)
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
            setTileSource(EsriSatellite)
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

    // Update position whenever lat/lng changes
    marker.position = geoPoint
    mapView.controller.animateTo(geoPoint)

    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose {
            mapView.onPause()
        }
    }

    AndroidView(
        factory = { mapView },
        modifier = modifier
    )
}
