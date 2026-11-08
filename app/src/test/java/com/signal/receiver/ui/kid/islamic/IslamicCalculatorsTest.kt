package com.signal.receiver.ui.kid.islamic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.signal.receiver.ui.kid.islamic.data.findSurah
import com.signal.receiver.ui.kid.islamic.data.mushafPageText
import com.signal.receiver.ui.kid.islamic.data.quranSurahs
import com.signal.receiver.ui.kid.islamic.data.toArabicIndicDigits
import java.time.LocalDate
import kotlin.math.abs

/**
 * JVM unit tests for the Islamic Life calculators (run in CI for BOTH
 * flavors). The prayer-time expectations are anchored to published
 * Dhaka timetables (MuslimPro/Aladhan, Karachi 18/18 + Hanafi Asr —
 * the Bangladesh convention) for 2026-10-29; tolerance is generous
 * (±10 min) so minor solar-table differences never flake CI.
 */
class PrayerTimesCalculatorTest {

    private val lat = 23.8103   // Dhaka
    private val lon = 90.4125
    private val tz = 6.0

    private fun hours(h: Int, m: Int) = h + m / 60.0

    private fun assertClose(name: String, actual: Double?, expected: Double, tolMin: Double = 10.0) {
        assertNotNull("$name should compute for Dhaka", actual)
        val diffMin = abs(actual!! - expected) * 60.0
        assertTrue(
            "$name off by ${"%.1f".format(diffMin)} min (expected ~$expected, got $actual)",
            diffMin <= tolMin,
        )
    }

    @Test
    fun `dhaka 2026-10-29 matches published timetable`() {
        val t = PrayerTimesCalculator.calculate(2026, 10, 29, lat, lon, tz)
        // MuslimPro, Mirpur/Dhaka, 29 Oct 2026 (Karachi + Hanafi):
        assertClose("Fajr", t.fajr, hours(4, 46))
        assertClose("Dhuhr", t.dhuhr, hours(11, 42))
        assertClose("Asr", t.asr, hours(15, 45))
        assertClose("Maghrib", t.maghrib, hours(17, 23))
        assertClose("Isha", t.isha, hours(18, 39))
    }

    @Test
    fun `prayer ordering holds across the year`() {
        // Sanity over a spread of dates — never cross noon etc.
        for ((m, d) in listOf(1 to 15, 3 to 21, 6 to 21, 9 to 23, 12 to 21)) {
            val t = PrayerTimesCalculator.calculate(2026, m, d, lat, lon, tz)
            val f = t.fajr!!; val s = t.sunrise!!; val z = t.dhuhr!!
            val a = t.asr!!; val g = t.maghrib!!; val i = t.isha!!
            assertTrue("$m/$d fajr<sunrise", f < s)
            assertTrue("$m/$d sunrise<dhuhr", s < z)
            assertTrue("$m/$d dhuhr<asr", z < a)
            assertTrue("$m/$d asr<maghrib", a < g)
            assertTrue("$m/$d maghrib<isha", g < i)
        }
    }

    @Test
    fun `times differ between summer and winter`() {
        val jul = PrayerTimesCalculator.calculate(2026, 7, 1, lat, lon, tz)
        val dec = PrayerTimesCalculator.calculate(2026, 12, 21, lat, lon, tz)
        // Bangladesh seasons shift Fajr by well over an hour.
        assertTrue(abs(jul.fajr!! - dec.fajr!!) > 0.75)
        assertTrue(abs(jul.isha!! - dec.isha!!) > 0.75)
    }
}

class HijriUtilTest {

    @Test
    fun `hijri round trip is identity`() {
        // Converting a Gregorian date to Hijri and back must return the
        // same Gregorian date for the whole supported range.
        var d = LocalDate.of(2024, 1, 1)
        while (d.isBefore(LocalDate.of(2028, 1, 1))) {
            val hd = java.time.chrono.HijrahChronology.INSTANCE.date(d)
            val back = LocalDate.from(hd)
            assertEquals("round trip failed for $d", d, back)
            d = d.plusDays(11) // sparse sample: ~130 checks, still fast
        }
    }

    @Test
    fun `today helper returns valid month`() {
        val h = HijriUtil.today()
        assertTrue(h.month in 1..12)
        assertTrue(h.day in 1..30)
        assertTrue(h.year in 1440..1500)
        assertEquals(HijriUtil.hijriMonthsBn[h.month], h.monthNameBn)
    }

    @Test
    fun `upcoming events are sorted, today-or-later, non-empty`() {
        val events = HijriUtil.upcomingEvents(6)
        assertTrue(events.isNotEmpty())
        assertTrue(events.size <= 6)
        events.forEach { assertTrue(it.daysAway >= 0) }
        events.zipWithNext { a, b -> assertTrue(a.gregorianDate <= b.gregorianDate) }
        // Each event name must be unique in the result.
        assertEquals(events.size, events.map { it.nameBn }.toSet().size)
    }
}

class QiblaUtilTest {

    @Test
    fun `qibla from dhaka points west-northwest`() {
        // Published qibla for Dhaka is ~277.5 deg (west with a north
        // tilt — the great circle to Mecca bows north from South Asia).
        val b = QiblaUtil.bearingFrom(23.8103, 90.4125)
        assertTrue("bearing $b not in expected band", b in 272.0..283.0)
        assertTrue(QiblaUtil.cardinalBn(b).isNotEmpty())
    }

    @Test
    fun `qibla from kaaba itself is degenerate but safe`() {
        val b = QiblaUtil.bearingFrom(QiblaUtil.KAABA_LAT, QiblaUtil.KAABA_LON)
        assertTrue(b in 0.0..360.0) // no crash, no NaN
        assertTrue(!b.isNaN())
    }

    @Test
    fun `angle diff wraps shortest path`() {
        assertEquals(10.0, QiblaUtil.angleDiff(350.0, 0.0), 1e-9)
        assertEquals(-10.0, QiblaUtil.angleDiff(0.0, 350.0), 1e-9)
        assertEquals(179.0, QiblaUtil.angleDiff(1.0, 180.0), 1e-9)
    }
}

class BengaliDigitsTest {

    @Test
    fun `digit conversion`() {
        with(BengaliDigits) {
            assertEquals("৪:৫৬", "4:56".toBn())
            assertEquals("১০০", 100.toBn())
            assertEquals("ঢাকা ১২৩", "ঢাকা 123".toBn())
        }
    }

    @Test
    fun `time formatting 12h`() {
        assertEquals("৪:৪৬", BengaliDigits.formatTime12(4 + 46.0 / 60.0))
        assertEquals("১২:০৫", BengaliDigits.formatTime12(0 + 5.0 / 60.0)) // just after midnight
        assertEquals("১২:৩০", BengaliDigits.formatTime12(12.5))
        assertEquals("১১:৪২", BengaliDigits.formatTime12(11 + 42.0 / 60.0))
        assertEquals("৬:০১", BengaliDigits.formatTime12(6 + 1.0 / 60.0))
        assertEquals("—", BengaliDigits.formatTime12(null))
        assertEquals("—", BengaliDigits.formatTime12(Double.NaN))
    }

    @Test
    fun `bearing formatting rounds`() {
        assertEquals("২৫৮", BengaliDigits.formatBearing(257.6))
        assertEquals("৯০", BengaliDigits.formatBearing(90.0))
    }
}

class QuranMushafTextTest {

    @Test
    fun `arabic-indic digits convert`() {
        assertEquals("٢٥٥", 255.toArabicIndicDigits())
        assertEquals("٧", 7.toArabicIndicDigits())
        assertEquals("١١٤", 114.toArabicIndicDigits())
    }

    @Test
    fun `mushaf text marks every ayah exactly once`() {
        val s = findSurah(112)!! // Al-Ikhlas — 4 ayahs
        // v1.23.33 (audit L-49): the ONE join implementation is
        // List<QuranAyah>.mushafPageText() — the QuranSurah.mushafText()
        // duplicate is gone; the test rides the survivor.
        val m = s.ayahs.mushafPageText()
        assertEquals(s.ayahs.size, m.count { it == '\u06DD' })
        // Flow starts at the first ayah's Arabic and ends at the last marker.
        assertTrue(m.startsWith(s.ayahs.first().ar))
        assertTrue(m.endsWith("\u06DD" + s.ayahs.last().no.toArabicIndicDigits()))
    }

    @Test
    fun `every bundled surah has complete text and well-formed mushaf`() {
        assertTrue(quranSurahs.isNotEmpty())
        quranSurahs.forEach { s ->
            assertTrue("${s.nameBn} must have ayahs", s.ayahs.isNotEmpty())
            s.ayahs.forEach { a ->
                assertTrue("blank Arabic in ${s.nameBn}:${a.no}", a.ar.isNotBlank())
                assertTrue("blank Bengali in ${s.nameBn}:${a.no}", a.bn.isNotBlank())
            }
            assertEquals(
                "marker count mismatch in ${s.nameBn}",
                s.ayahs.size,
                s.ayahs.mushafPageText().count { it == '\u06DD' },
            )
        }
    }
}
