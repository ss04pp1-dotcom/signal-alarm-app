package com.signal.receiver.ui.kid.islamic

/**
 * Bengali digit / date formatting helpers for the Islamic Life UI.
 * All user-visible numbers in the decoy app are rendered in Bengali
 * numerals (০-৯) to match the surrounding Bengali text.
 */
object BengaliDigits {

    private val map = mapOf(
        '0' to '০', '1' to '১', '2' to '২', '3' to '৩', '4' to '৪',
        '5' to '৫', '6' to '৬', '7' to '৭', '8' to '৮', '9' to '৯',
    )

    /** "4:56" -> "৪:৫৬" (any non-digit char passes through unchanged). */
    fun String.toBn(): String = buildString {
        for (c in this@toBn) append(map[c] ?: c)
    }

    fun Int.toBn(): String = toString().toBn()

    fun Long.toBn(): String = toString().toBn()

    /**
     * Hours-as-double (24h, e.g. 16.75) -> Bengali 12-hour string like
     * "৪:৪৫". Purely visual; the AM/PM is implied by the prayer name.
     */
    fun formatTime12(hourDouble: Double?): String {
        if (hourDouble == null || hourDouble.isNaN()) return "—"
        val totalMin = kotlin.math.round(hourDouble * 60.0).toInt().mod(24 * 60)
        val h = totalMin / 60
        val m = totalMin % 60
        val h12 = when {
            h == 0 -> 12      // midnight hour -> 12:xx (রাত)
            h <= 12 -> h      // 1..12 stays
            else -> h - 12    // 13..23 -> 1..11 (দুপুর/বিকাল/সন্ধ্যা)
        }
        return "$h12:${m.toString().padStart(2, '0')}".toBn()
    }

    /** Bengali weekday names, indexed like java.time.DayOfWeek (1=Mon). */
    val weekDaysBn = mapOf(
        1 to "সোমবার", 2 to "মঙ্গলবার", 3 to "বুধবার", 4 to "বৃহস্পতিবার",
        5 to "শুক্রবার", 6 to "শনিবার", 7 to "রবিবার",
    )

    /** Bengali Gregorian month names, 1-12. */
    val gregorianMonthsBn = listOf(
        "", "জানুয়ারি", "ফেব্রুয়ারি", "মার্চ", "এপ্রিল", "মে", "জুন",
        "জুলাই", "আগস্ট", "সেপ্টেম্বর", "অক্টোবর", "নভেম্বর", "ডিসেম্বর",
    )

    /** Simple day-of-year, used for deterministic daily rotation of content. */
    fun dayOfYear(): Int = java.time.LocalDate.now().let { it.dayOfYear }

    /** Bearing/degree value -> rounded whole Bengali number ("২৫৯"). */
    fun formatBearing(deg: Double): String =
        kotlin.math.round(deg).toInt().toString().toBn()
}
