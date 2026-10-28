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
