package com.signal.receiver.ui.kid.islamic

import java.time.LocalDate
import java.time.chrono.HijrahChronology
import java.time.chrono.HijrahDate

/**
 * Hijri calendar support built on the platform's validated Umm al-Qura
 * tables (java.time.chrono.HijrahChronology — available on every device
 * this app supports, minSdk 26). Bangladesh follows local moon sighting,
 * so computed dates can differ by +/-1 day; the UI notes this.
 */
object HijriUtil {

    data class HijriToday(
        val day: Int,
        val month: Int,       // 1..12
        val year: Int,
        val monthNameBn: String,
    )

    data class IslamicEvent(
        val nameBn: String,
        val hijriDay: Int,
        val hijriMonth: Int,
        val gregorianDate: LocalDate,
        val daysAway: Long,
    )

    val hijriMonthsBn = listOf(
        "", "মুহাররম", "সফর", "রবিউল আউয়াল", "রবিউস সানি", "জমাদিউল আউয়াল",
        "জমাদিউস সানি", "রজব", "শাবান", "রমজান", "শাওয়াল",
        "জিলকদ", "জিলহজ",
    )

    fun today(today: LocalDate = LocalDate.now()): HijriToday {
        val hd = HijrahChronology.INSTANCE.date(today)
        val m = hd.get(java.time.temporal.ChronoField.MONTH_OF_YEAR)
        val d = hd.get(java.time.temporal.ChronoField.DAY_OF_MONTH)
        val y = hd.get(java.time.temporal.ChronoField.YEAR)
        return HijriToday(d, m, y, hijriMonthsBn[m])
    }

    /** Format like "১৫ রমজান ১৪৪৭ হিজরি, বৃহস্পতিবার". */
    fun formatTodayBn(today: LocalDate = LocalDate.now()): String {
        val h = today(today)
        val wd = BengaliDigits.weekDaysBn[today.dayOfWeek.value] ?: ""
        return "${BengaliDigits.run { h.day.toBn() }} ${h.monthNameBn} " +
            "${BengaliDigits.run { h.year.toBn() }} হিজরি, $wd"
    }

    /** Gregorian date of an event (month/day in Hijri) for the given Hijri year. */
    private fun eventDate(hy: Int, hm: Int, hd: Int): LocalDate? = runCatching {
        LocalDate.from(HijrahChronology.INSTANCE.date(hy, hm, hd))
    }.getOrNull()

    /** The next [count] upcoming Islamic events from today (inclusive). */
    fun upcomingEvents(count: Int = 6, today: LocalDate = LocalDate.now()): List<IslamicEvent> {
        val h = today(today)
        val candidates = listOf(
            "ইসলামি নববর্ষ" to (1 to 1),
            "আশুরা (১০ মুহাররম)" to (1 to 10),
            "ঈদে মিলাদুন্নবী (সা.)" to (3 to 12),
            "শবে মেরাজ (২৭ রজব)" to (7 to 27),
            "শবে বরাত (১৫ শাবান)" to (8 to 15),
            "পবিত্র রমজান শুরু" to (9 to 1),
            "শবে কদর (২৭ রমজান)" to (9 to 27),
            "ঈদুল ফিতর" to (10 to 1),
            "আরাফার দিন (৯ জিলহজ)" to (12 to 9),
            "ঈদুল আযহা (কুরবানি)" to (12 to 10),
        )
        val result = mutableListOf<IslamicEvent>()
        for (yearOff in 0..2) {
            val hy = h.year + yearOff
            for ((name, md) in candidates) {
                val g = eventDate(hy, md.first, md.second) ?: continue
                val days = java.time.temporal.ChronoUnit.DAYS.between(today, g)
                if (days >= 0) result.add(IslamicEvent(name, md.second, md.first, g, days))
            }
        }
        // Each event occurs once per Hijri year; scanning 3 Hijri years can
        // surface the same event twice (this year's + next year's) — keep the
        // earliest occurrence of each name only.
        return result.sortedBy { it.gregorianDate }.distinctBy { it.nameBn }.take(count)
    }
}
