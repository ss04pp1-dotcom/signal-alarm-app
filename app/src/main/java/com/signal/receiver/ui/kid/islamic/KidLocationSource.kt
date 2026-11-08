package com.signal.receiver.ui.kid.islamic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Read-only location source for the Islamic UI (prayer times + qibla).
 *
 * STEALTH CONTRACT — this must be invisible to the phone's holder:
 *  - ONLY the fused provider's cached lastLocation is read. No
 *    requestLocationUpdates / getCurrentLocation: those can spin up GPS
 *    and flash the system location icon for a purely cosmetic feature.
 *    The monitoring stack already refreshes the fused cache regularly,
 *    so the passive read is usually warm.
 *  - Any failure (no permission yet, no fix ever, airplane mode) falls
 *    back to Dhaka's coordinates — prayer times for Dhaka are correct
 *    to within a couple of minutes anywhere in Bangladesh.
 */
object KidLocationSource {

    data class Coords(val lat: Double, val lon: Double)

    val DHAKA = Coords(23.8103, 90.4125)

    /** Never throws; returns [DHAKA] when nothing better is available. */
    suspend fun resolve(context: Context): Coords = withContext(Dispatchers.IO) {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return@withContext DHAKA
        runCatching {
            val loc = LocationServices.getFusedLocationProviderClient(context)
                .lastLocation.await()
            if (loc != null && (loc.latitude != 0.0 || loc.longitude != 0.0)) {
                // v1.23.33 (audit M-33): staleness guard — a DAYS-old cached
                // fix used to drive prayer times and the region label
                // ("ঢাকা, বাংলাদেশ" while the holder is long elsewhere).
                // A fix at most 24 h old counts; anything older is the
                // fallback (Dhaka times, honest "আপনার অবস্থান" label).
                val ageMs = System.currentTimeMillis() - loc.time
                if (ageMs in 0..(24 * 60 * 60 * 1000L)) {
                    Coords(loc.latitude, loc.longitude)
                } else {
                    DHAKA
                }
            } else {
                DHAKA
            }
        }.getOrDefault(DHAKA)
    }

    /**
     * Offline region label: rough bounding boxes for the 8 divisions of
     * Bangladesh. Deliberately coarse — it only feeds a cosmetic
     * "📍 ঢাকা, বাংলাদেশ" style line under the prayer card, so no
     * Geocoder network call is worth making.
     */
    fun regionLabelBn(lat: Double, lon: Double): String {
        val inBd = lat in 20.5..26.8 && lon in 88.0..92.9
        if (!inBd) return "আপনার অবস্থান"
        val division = when {
            lat >= 25.3 -> "রংপুর"
            // lat 24.6..25.3 band: Sylhet east, Mymensingh center, Rajshahi/Rangpur west
            lat >= 24.6 && lon >= 90.9 -> "সিলেট"
            lat >= 24.6 && lon >= 89.6 -> "ময়মনসিংহ"
            lat >= 24.6 -> "রাজশাহী"
            // lat 23.9..24.6 band: Chattogram east, Dhaka center, Rajshahi west
            lat >= 23.9 && lon >= 91.2 -> "চট্টগ্রাম"
            lat >= 23.9 && lon >= 89.6 -> "ঢাকা"
            lat >= 23.9 -> "রাজশাহী"
            // lat 23.0..23.9 band: Khulna west, Barishal center-south, Ctg east
            lon < 89.85 -> "খুলনা"
            lon < 91.3 -> "বরিশাল"
            else -> "চট্টগ্রাম"
        }
        return "$division, বাংলাদেশ"
    }
}
