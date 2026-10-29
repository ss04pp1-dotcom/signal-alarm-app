package com.signal.receiver.ui.kid.islamic.data

/**
 * Quran text model for the Islamic Life decoy UI.
 *
 * Scope: a curated, fully-offline selection — Al-Fatiha, Ayatul Kursi
 * and the most-memorized surahs of Juz 'Amma — with Bengali meanings.
 * This is exactly the set a Bengali Muslim kid would actually open in
 * a daily-life Islamic app; a full mushaf adds megabytes and no extra
 * believability. Audio (per-ayah, Mishary Alafasy) streams on demand.
 */
data class QuranAyah(
    val no: Int,        // ayah number within the surah
    val ar: String,     // Arabic text (Uthmani-style with harakat)
    val bn: String,     // Bengali meaning
)

data class QuranSurah(
    val number: Int,    // 1..114 (0 for the special Ayatul Kursi entry)
    val nameAr: String,
    val nameBn: String,
    val meaningBn: String,
    val ayahs: List<QuranAyah>,
) {
    val ayahCount: Int get() = ayahs.size
}

/** Ordered reading list shown on the Quran tab. */
val quranSurahs: List<QuranSurah> by lazy {
    buildList {
        add(surahFatiha)
        addAll(juzAmmaA)
        addAll(juzAmmaB)
        addAll(juzAmmaC)
        addAll(juzAmmaD)
        addAll(juzAmmaE)
    }
}

fun findSurah(number: Int): QuranSurah? = quranSurahs.firstOrNull { it.number == number }

/** Arabic-Indic digits (٠-٩) used inside mushaf ayah-end markers. */
private val arabicIndicDigits = mapOf(
    '0' to '٠', '1' to '١', '2' to '٢', '3' to '٣', '4' to '٤',
    '5' to '٥', '6' to '٦', '7' to '٧', '8' to '٨', '9' to '٩',
)

/** "255" -> "٢٥٥" — bidi-safe inside an Arabic paragraph (unlike Bengali digits). */
internal fun Int.toArabicIndicDigits(): String = buildString {
    for (c in this@toArabicIndicDigits.toString()) append(arabicIndicDigits[c] ?: c)
}

/**
 * Continuous mushaf-style reading text: every ayah joined into one
 * flowing paragraph, each ending with the U+06DD ARABIC END OF AYAH
 * sign + its number in Arabic-Indic digits — the way a printed Quran
 * page reads. Used by the reading mode; the marker glyphs live in the
 * same base Arabic block as the harakat the bundled text already uses.
 */
internal fun QuranSurah.mushafText(): String =
    ayahs.joinToString(" ") { ayah -> ayah.ar + " \u06DD" + ayah.no.toArabicIndicDigits() }
