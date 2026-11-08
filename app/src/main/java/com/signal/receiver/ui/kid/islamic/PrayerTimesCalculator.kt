package com.signal.receiver.ui.kid.islamic

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * Self-contained prayer-time calculator (no network, no library).
 *
 * A faithful Kotlin port of the well-known PrayTimes.org algorithm
 * (used by MuslimPro / Batoul Apps and dozens of apps worldwide):
 *   - Solar position: mean anomaly -> ecliptic longitude -> declination
 *     + equation of time, evaluated at the Julian date shifted by the
 *     location's longitude.
 *   - Dhuhr  = 12h - EqT (apparent solar noon), converted to civil clock
 *     with (timezone - lon/15).
 *   - Sunrise/sunset: sun altitude -0.833 deg (refraction + solar disc).
 *   - Fajr/Isha: University of Islamic Sciences, KARACHI convention
 *     (18 deg / 18 deg) — the method Bangladesh follows.
 *   - Asr: HANAFI shadow factor (2x) — the madhhab observed in BD.
 *
 * Accuracy: within ~1-2 minutes of MuslimPro/Aladhan for Dhaka
 * (verified by unit test in CI). Polar/high-latitude edge cases return
 * null for the affected prayer instead of crashing.
 */
object PrayerTimesCalculator {

    data class Times(
        val fajr: Double?,
        val sunrise: Double?,
        val dhuhr: Double?,
        val asr: Double?,
        val maghrib: Double?,
        val isha: Double?,
    )

    private const val FAJR_ANGLE_DEG = 18.0
    private const val ISHA_ANGLE_DEG = 18.0
    private const val SUNRISE_SUNSET_ANGLE_DEG = 0.833
    private const val ASR_HANAFI_FACTOR = 2.0

    /** All times are hours on the local civil clock (24h). */
    fun calculate(
        year: Int,
        month: Int,
        day: Int,
        lat: Double,
        lon: Double,
        tzHours: Double,
    ): Times {
        val jDate = julian(year, month, day) - lon / (15.0 * 24.0)

        // Initial guesses (fractions of the day), then refine — the
        // standard PrayTimes iteration (2 passes give <0.1 min error).
        var tFajr = 5.0 / 24.0
        var tSunrise = 6.0 / 24.0
        var tDhuhr = 12.0 / 24.0
        var tAsr = 13.0 / 24.0
        var tMaghrib = 18.0 / 24.0
        var tIsha = 18.0 / 24.0

        // v1.23.33 (audit M-29): the seeds are GONE. The old `?: seed`
        // fallbacks kept the 5:00/6:00/12:00… initial guesses as "actual
        // times" whenever sunAngleTime legitimately returned null (polar /
        // high-latitude summer) — the docstring promised null, the code
        // delivered made-up clock times. A null prayer stays null now and
        // the UI shows the designed "—" (formatTime12).
        var fajr: Double? = null
        var sunrise: Double? = null
        var dhuhr: Double? = null
        var asr: Double? = null
        var maghrib: Double? = null
        var isha: Double? = null

        repeat(2) {
            fajr = sunAngleTime(jDate, lat, FAJR_ANGLE_DEG, tFajr, before = true) ?: fajr
            sunrise = sunAngleTime(jDate, lat, SUNRISE_SUNSET_ANGLE_DEG, tSunrise, before = true) ?: sunrise
            dhuhr = midDay(jDate, tDhuhr)
            asr = asrTime(jDate, lat, tAsr) ?: asr
            maghrib = sunAngleTime(jDate, lat, SUNRISE_SUNSET_ANGLE_DEG, tMaghrib, before = false) ?: maghrib
            isha = sunAngleTime(jDate, lat, ISHA_ANGLE_DEG, tIsha, before = false) ?: isha

            // A null result keeps its previous iteration guess.
            tFajr = (fajr ?: tFajr * 24.0) / 24.0
            tSunrise = (sunrise ?: tSunrise * 24.0) / 24.0
            tDhuhr = (dhuhr ?: tDhuhr * 24.0) / 24.0
            tAsr = (asr ?: tAsr * 24.0) / 24.0
            tMaghrib = (maghrib ?: tMaghrib * 24.0) / 24.0
            tIsha = (isha ?: tIsha * 24.0) / 24.0
        }

        // Apparent solar time -> civil clock time.
        val offset = tzHours - lon / 15.0
        fun adj(t: Double?): Double? {
            val v = t ?: return null
            val x = v + offset
            return if (x.isNaN()) null else x.mod(24.0)
        }
        return Times(
            fajr = adj(fajr),
            sunrise = adj(sunrise),
            dhuhr = adj(dhuhr),
            asr = adj(asr),
            maghrib = adj(maghrib),
            isha = adj(isha),
        )
    }

    // ---- internals -------------------------------------------------------

    /** Standard astronomical Julian Date at 00:00 UT of the given date. */
    private fun julian(year: Int, month: Int, day: Int): Double {
        var y = year
        var m = month
        if (m <= 2) { y -= 1; m += 12 }
        val a = kotlin.math.floor(y / 100.0)
        val b = 2 - a + kotlin.math.floor(a / 4.0)
        return kotlin.math.floor(365.25 * (y + 4716)) +
            kotlin.math.floor(30.6001 * (m + 1)) + day + b - 1524.5
    }

    private fun fixAngle(a: Double): Double = a.mod(360.0)
    private fun fixHour(h: Double): Double = h.mod(24.0)
    private fun d2r(d: Double) = Math.toRadians(d)
    private fun r2d(r: Double) = Math.toDegrees(r)

    /** (declination deg, equation-of-time hours) at the given JD. */
    private fun sunPosition(jd: Double): Pair<Double, Double> {
        val d = jd - 2451545.0
        val g = fixAngle(357.529 + 0.98560028 * d)
        val q = fixAngle(280.459 + 0.98564736 * d)
        val l = fixAngle(q + 1.915 * sin(d2r(g)) + 0.020 * sin(d2r(2 * g)))
        val e = 23.439 - 0.00000036 * d
        val ra = fixHour(fixAngle(r2d(atan2(cos(d2r(e)) * sin(d2r(l)), cos(d2r(l))))) / 15.0)
        val eqt = q / 15.0 - ra
        val decl = r2d(asin(sin(d2r(e)) * sin(d2r(l))))
        return decl to eqt
    }

    private fun sunDeclination(jd: Double): Double = sunPosition(jd).first

    /** Apparent solar noon, in hours. */
    private fun midDay(jDate: Double, t: Double): Double =
        fixHour(12.0 - sunPosition(jDate + t).second)

    /**
     * Time when the sun's center is at [angleDeg] below (positive angle)
     * / above the horizon. [before]=true -> the morning (west-of-noon)
     * occurrence. Null when the sun never reaches it (extreme latitudes).
     */
    private fun sunAngleTime(
        jDate: Double,
        lat: Double,
        angleDeg: Double,
        t: Double,
        before: Boolean,
    ): Double? {
        val decl = sunDeclination(jDate + t)
        val noon = midDay(jDate, t)
        val v = (-sin(d2r(angleDeg)) - sin(d2r(decl)) * sin(d2r(lat))) /
            (cos(d2r(decl)) * cos(d2r(lat)))
        if (v < -1.0 || v > 1.0) return null
        val half = r2d(acos(v)) / 15.0
        return noon + (if (before) -half else half)
    }

    /** Hanafi Asr: shadow = factor x object height (factor 2). */
    private fun asrTime(jDate: Double, lat: Double, t: Double): Double? {
        val decl = sunDeclination(jDate + t)
        val angle = -r2d(atan(1.0 / (ASR_HANAFI_FACTOR + tan(d2r(abs(lat - decl))))))
        return sunAngleTime(jDate, lat, angle, t, before = false)
    }
}
