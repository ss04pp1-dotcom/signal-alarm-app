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

/**
 * Route id that opens the pinned Ayatul-Kursi card (v1.22.30). AK's
 * QuranSurah keeps number=2 so its audio tag stays the real 2:255 everyayah
 * URL — which is exactly why the surah index must NOT route plain 2 to it:
 * Al-Baqarah itself is a cloud surah now. The list card and the search hit
 * open AK through this constant instead.
 */
const val AYATUL_KURSI_ROUTE = 0

/** The bundled QuranSurah is the Ayatul-Kursi excerpt iff it looks like 2:255 alone. */
fun QuranSurah.isAyatulKursi(): Boolean =
    number == 2 && ayahCount == 1 && ayahs.firstOrNull()?.no == 255

fun findAyatulKursi(): QuranSurah? = quranSurahs.firstOrNull { it.isAyatulKursi() }

/**
 * Bundled full-text lookup that can never return the Ayatul-Kursi excerpt
 * for surah 2 — Al-Baqarah falls through to the cloud source instead.
 */
fun bundledSurah(number: Int): QuranSurah? =
    quranSurahs.firstOrNull { it.number == number && !it.isAyatulKursi() }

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
/**
 * Reading-mode pagination (v1.22.30): surahs up to 60 ayahs render as
 * ONE continuous page — byte-identical to the v1.22.29 look for every
 * bundled surah. Longer (cloud-fetched) surahs split into ~30-ayah
 * pages so a budget phone never has to shape ~100KB of Arabic inside a
 * single Text layout; the 10dp list gap between pages reads like
 * stacked mushaf pages.
 */
internal fun QuranSurah.mushafPages(): List<List<QuranAyah>> =
    if (ayahCount <= 60) listOf(ayahs) else ayahs.chunked(30)

/** Continuous mushaf text of ONE page-chunk. v1.23.33 (audit L-49): the ONE
 *  join implementation — the unused QuranSurah.mushafText() duplicate
 *  (a drifted, typo copy of this exact line) is gone. [CI compile fix: the
 *  body was lost with the deletion and is restored verbatim from the
 *  original.] */
internal fun List<QuranAyah>.mushafPageText(): String =
    joinToString(" ") { ayah -> ayah.ar + " \u06DD" + ayah.no.toArabicIndicDigits() }
