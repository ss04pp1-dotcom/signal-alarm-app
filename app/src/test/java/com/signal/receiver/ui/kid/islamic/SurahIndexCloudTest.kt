package com.signal.receiver.ui.kid.islamic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.signal.receiver.ui.kid.islamic.data.AYATUL_KURSI_ROUTE
import com.signal.receiver.ui.kid.islamic.data.QuranAyah
import com.signal.receiver.ui.kid.islamic.data.QuranCloudSource
import com.signal.receiver.ui.kid.islamic.data.QuranSurah
import com.signal.receiver.ui.kid.islamic.data.SurahIndexEntry
import com.signal.receiver.ui.kid.islamic.data.bundledSurah
import com.signal.receiver.ui.kid.islamic.data.findAyatulKursi
import com.signal.receiver.ui.kid.islamic.data.isAyatulKursi
import com.signal.receiver.ui.kid.islamic.data.mushafPages
import com.signal.receiver.ui.kid.islamic.data.mushafPageText
import com.signal.receiver.ui.kid.islamic.data.quranSurahs
import com.signal.receiver.ui.kid.islamic.data.surahIndex
import com.signal.receiver.ui.kid.islamic.data.surahIndexEntry

/**
 * JVM unit tests for the v1.22.30 full-Quran expansion (run in CI for
 * BOTH flavors): the 114-surah index integrity, the Ayatul-Kursi
 * routing rules, the alquran.cloud response parser (org.json:json
 * shadows the android stub on the test classpath) and the on-disk
 * cache round trip.
 */
class SurahIndexCloudTest {

    private fun ikhlasEntry(ayahCount: Int = 4) =
        SurahIndexEntry(112, "الإخلاص", "সূরা আল-ইখলাস", "একনিষ্ঠতা", ayahCount, true, false)

    // ---------------- index integrity ----------------

    @Test
    fun `index has exactly surahs 1 to 114`() {
        assertEquals(114, surahIndex.size)
        assertEquals((1..114).toList(), surahIndex.map { it.number })
    }

    @Test
    fun `ayah counts sum to 6236`() {
        assertEquals(6236, surahIndex.sumOf { it.ayahCount })
    }

    @Test
    fun `bundled flags match the APK texts exactly`() {
        val inApk = quranSurahs.filter { !it.isAyatulKursi() }.map { it.number }.toSet()
        assertEquals(27, inApk.size)
        assertEquals(inApk, surahIndex.filter { it.bundled }.map { it.number }.toSet())
    }

    @Test
    fun `bundled index counts agree with the bundled texts`() {
        surahIndex.filter { it.bundled }.forEach { e ->
            val s = bundledSurah(e.number)
            assertNotNull("bundled surah ${e.number} must resolve", s)
            assertEquals("surah ${e.number} ayah count", s!!.ayahCount, e.ayahCount)
        }
    }

    @Test
    fun `every entry has non-blank names and meanings`() {
        surahIndex.forEach {
            assertTrue("ar name blank for ${it.number}", it.nameAr.isNotBlank())
            assertTrue("bn name blank for ${it.number}", it.nameBn.isNotBlank())
            assertTrue("meaning blank for ${it.number}", it.meaningBn.isNotBlank())
        }
    }

    @Test
    fun `surahIndexEntry lookup works both ways`() {
        assertEquals(2, surahIndexEntry(2)?.number)
        assertEquals("সূরা আল-বাকারা", surahIndexEntry(2)?.nameBn)
        assertNull(surahIndexEntry(0))
        assertNull(surahIndexEntry(115))
    }

    // ---------------- Ayatul-Kursi routing ----------------

    @Test
    fun `ayatul kursi routes around the bundled excerpt`() {
        val ak = findAyatulKursi()
        assertNotNull(ak)
        assertTrue(ak!!.isAyatulKursi())
        assertEquals(0, AYATUL_KURSI_ROUTE)
        // The real Al-Baqarah must NOT resolve to the AK excerpt.
        assertNull(bundledSurah(2))
        // Every other bundled surah still resolves as before.
        assertEquals(7, bundledSurah(1)!!.ayahCount)
    }

    // ---------------- alquran.cloud parser ----------------

    @Test
    fun `parseApi pairs editions, strips BOM and the ayah-1 bismillah`() {
        // The live API prefixes the uthmani bismillah onto ayah 1 of
        // every surah except At-Tawbah (JSON \u escapes = the exact
        // codepoints verified against api.alquran.cloud).
        val json = """
            {"code":200,"data":[
              {"number":112,"name":"x","englishName":"x","numberOfAyahs":2,"ayahs":[
                {"number":6222,"text":"\uFEFF\u0628\u0650\u0633\u0652\u0645\u0650\u0020\u0671\u0644\u0644\u0651\u064E\u0647\u0650\u0020\u0671\u0644\u0631\u0651\u064E\u062D\u0652\u0645\u064E\u0670\u0646\u0650\u0020\u0671\u0644\u0631\u0651\u064E\u062D\u0650\u064A\u0645\u0650 قُلْ هُوَ ٱللَّهُ أَحَدٌ","numberInSurah":1},
                {"number":6223,"text":"ٱللَّهُ ٱلصَّمَدُ","numberInSurah":2}]},
              {"number":112,"name":"y","englishName":"y","numberOfAyahs":2,"ayahs":[
                {"number":6222,"text":"বলুন, তিনিই আল্লাহ, এক-অদ্বিতীয়।","numberInSurah":1},
                {"number":6223,"text":"আল্লাহ অমুখাপেক্ষী।","numberInSurah":2}]}
            ]}
        """.trimIndent()
        val surah = QuranCloudSource.parseApi(json, ikhlasEntry(ayahCount = 2))
        assertNotNull(surah)
        assertEquals(112, surah!!.number)
        assertEquals(2, surah.ayahCount)
        assertEquals(1, surah.ayahs[0].no)
        // BOM gone AND the API's prepended bismillah gone (the mushaf
        // page renders its own header — it must not appear twice).
        assertEquals("قُلْ هُوَ ٱللَّهُ أَحَدٌ", surah.ayahs[0].ar)
        assertFalse(surah.ayahs[0].ar.startsWith("\uFEFF"))
        assertFalse(surah.ayahs[0].ar.startsWith("\u0628"))
        assertEquals("বলুন, তিনিই আল্লাহ, এক-অদ্বিতীয়।", surah.ayahs[0].bn)
        assertEquals("আল্লাহ অমুখাপেক্ষী।", surah.ayahs[1].bn)
    }

    @Test
    fun `parseApi keeps Fatiha's own bismillah as ayah 1`() {
        val bismillah =
            "\u0628\u0650\u0633\u0652\u0645\u0650\u0020\u0671\u0644\u0644\u0651\u064E\u0647\u0650\u0020" +
                "\u0671\u0644\u0631\u0651\u064E\u062D\u0652\u0645\u064E\u0670\u0646\u0650\u0020" +
                "\u0671\u0644\u0631\u0651\u064E\u062D\u0650\u064A\u0645\u0650"
        val json = """
            {"code":200,"data":[
              {"number":1,"ayahs":[{"number":1,"text":"$bismillah","numberInSurah":1}]},
              {"number":1,"ayahs":[{"number":1,"text":"পরম করুণাময় অসীম দয়ালু আল্লাহর নামে।","numberInSurah":1}]}
            ]}
        """.trimIndent()
        val fatiha = SurahIndexEntry(1, "الفاتحة", "সূরা আল-ফাতিহা", "সূচনা", 1, true, true)
        val surah = QuranCloudSource.parseApi(json, fatiha)
        assertNotNull(surah)
        assertEquals(bismillah, surah!!.ayahs[0].ar)
    }

    @Test
    fun `parseApi rejects wrong counts and broken shapes`() {
        val twoAyahJson = """
            {"code":200,"data":[
              {"number":112,"ayahs":[{"number":1,"text":"a","numberInSurah":1},
                                      {"number":2,"text":"b","numberInSurah":2}]},
              {"number":112,"ayahs":[{"number":1,"text":"ক","numberInSurah":1},
                                      {"number":2,"text":"খ","numberInSurah":2}]}
            ]}
        """.trimIndent()
        // Index says 4 ayahs, response carries 2 -> refuse to guess.
        assertNull(QuranCloudSource.parseApi(twoAyahJson, ikhlasEntry(ayahCount = 4)))
        // Empty edition array / non-JSON / missing Bengali ayah.
        assertNull(QuranCloudSource.parseApi("""{"code":200,"data":[]}""", ikhlasEntry(2)))
        assertNull(QuranCloudSource.parseApi("not json at all", ikhlasEntry(2)))
        val missingBn = """
            {"code":200,"data":[
              {"number":112,"ayahs":[{"number":1,"text":"a","numberInSurah":1}]},
              {"number":112,"ayahs":[]}
            ]}
        """.trimIndent()
        assertNull(QuranCloudSource.parseApi(missingBn, ikhlasEntry(1)))
    }

    // ---------------- on-disk cache round trip ----------------

    @Test
    fun `cache round trip preserves every ayah`() {
        val ak = findAyatulKursi()!!
        val entry = SurahIndexEntry(2, ak.nameAr, ak.nameBn, ak.meaningBn, 1, false, false)
        val back = QuranCloudSource.parseCached(QuranCloudSource.cacheJson(ak), entry)
        assertNotNull(back)
        assertEquals(2, back!!.number)
        assertEquals(ak.ayahs, back.ayahs)
    }

    @Test
    fun `parseCached rejects version and count mismatches`() {
        val ak = findAyatulKursi()!!
        assertNull(QuranCloudSource.parseCached("""{"v":99,"a":[]}""", SurahIndexEntry(2, "x", "y", "z", 1, false, false)))
        assertNull(
            QuranCloudSource.parseCached(
                QuranCloudSource.cacheJson(ak),
                SurahIndexEntry(2, "x", "y", "z", 5, false, false),
            )
        )
    }

    // ---------------- reading-mode pagination ----------------

    @Test
    fun `mushaf pages split long surahs and keep every ayah marker`() {
        val short = bundledSurah(87)!! // 19 ayahs -> ONE page (v1.22.29 look)
        assertEquals(1, short.mushafPages().size)

        val long = QuranSurah(
            number = 2, nameAr = "x", nameBn = "y", meaningBn = "z",
            ayahs = (1..95).map { QuranAyah(it, "آية $it", "অর্থ $it") },
        )
        val pages = long.mushafPages()
        assertTrue(pages.size > 1)
        assertEquals(95, pages.sumOf { it.size })
        assertEquals((1..95).toList(), pages.flatten().map { it.no })

        val allText = pages.joinToString("") { it.mushafPageText() }
        assertEquals(95, Regex("\u06DD").findAll(allText).count())
        assertTrue(allText.contains("\u06DD٩٥")) // ayah 95 marker in Arabic-Indic digits
    }
}
