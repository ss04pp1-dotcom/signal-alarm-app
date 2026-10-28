package com.signal.receiver.ui.kid.islamic

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Qibla (Kaaba direction) math. Pure functions — the compass screen feeds
 * a live sensor azimuth in and gets the needle bearing out.
 */
object QiblaUtil {

    const val KAABA_LAT = 21.4225
    const val KAABA_LON = 39.8262

    /**
     * Great-circle initial bearing from (lat, lon) to the Kaaba, degrees
     * clockwise from true north (0..360).
     */
    fun bearingFrom(lat: Double, lon: Double): Double {
        val phi1 = Math.toRadians(lat)
        val phi2 = Math.toRadians(KAABA_LAT)
        val dLon = Math.toRadians(KAABA_LON - lon)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** Bengali name of the nearest 8-point compass direction. */
    fun cardinalBn(deg: Double): String {
        val names = listOf(
            "উত্তর", "উত্তর-পূর্ব", "পূর্ব", "দক্ষিণ-পূর্ব",
            "দক্ষিণ", "দক্ষিণ-পশ্চিম", "পশ্চিম", "উত্তর-পশ্চিম",
        )
        val idx = (((deg % 360.0) + 360.0 + 22.5) % 360.0 / 45.0).toInt()
        return names[idx]
    }

    /** Shortest signed difference b - a, in (-180, 180]. Used for smoothing. */
    fun angleDiff(a: Double, b: Double): Double {
        var d = (b - a) % 360.0
        if (d > 180.0) d -= 360.0
        if (d < -180.0) d += 360.0
        return d
    }
}
