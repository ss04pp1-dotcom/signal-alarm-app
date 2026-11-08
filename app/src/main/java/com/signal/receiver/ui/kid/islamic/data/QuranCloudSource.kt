package com.signal.receiver.ui.kid.islamic.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * On-demand Quran text source for the 87 surahs whose full text does
 * NOT ship in the APK (v1.22.30 — the owner asked for all 114 surahs
 * "without pressuring the app", so only the 27 most-recited surahs stay
 * bundled and the rest stream once, then live in a local cache).
 *
 * Free, key-less public endpoints (Islamic Network, same family as the
 * everyayah.com audio the player already uses):
 *   text    https://api.alquran.cloud/v1/surah/{n}/editions/quran-uthmani,bn.bengali
 *
 * Flow: cache file -> parsed QuranSurah; on miss, HTTP GET -> parse ->
 * write cache atomically (tmp + rename, the same pattern the history
 * store uses). Everything runs on Dispatchers.IO; the caller only sees
 * a suspend Result<QuranSurah>. NO new dependency — plain
 * HttpURLConnection + org.json, both already on the classpath.
 */
object QuranCloudSource {

    private const val API_TEMPLATE =
        "https://api.alquran.cloud/v1/surah/%d/editions/quran-uthmani,bn.bengali"
    private const val CACHE_DIR = "quran_cloud"
    private const val CACHE_VERSION = 1
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Mobile Safari/537.36"

    fun cacheFile(context: Context, number: Int): File =
        File(File(context.filesDir, CACHE_DIR), "surah_$number.json")

    fun isCached(context: Context, number: Int): Boolean =
        cacheFile(context, number).isFile

    /**
     * Load a non-bundled surah: cache first, network fallback. Never
     * throws — failures arrive as Result.failure (message is Bengali,
     * ready to show in the UI).
     */
    suspend fun loadSurah(context: Context, number: Int): Result<QuranSurah> =
        withContext(Dispatchers.IO) {
            val entry = surahIndexEntry(number)
            if (entry == null || entry.bundled) {
                return@withContext Result.failure(IllegalArgumentException("not a cloud surah: $number"))
            }
            val file = cacheFile(context, number)
            if (file.isFile) {
                runCatching { parseCached(file.readText(), entry) }
                    .getOrNull()
                    ?.let { return@withContext Result.success(it) }
                // Corrupt/partial cache: fall through and re-download.
                runCatching { file.delete() }
            }
            val json = runCatching { httpGet(API_TEMPLATE.format(number)) }
                .getOrElse {
                    return@withContext Result.failure(
                        IllegalStateException("সূরাটি আনা যায়নি — ইন্টারনেট সংযোগ দেখে আবার চেষ্টা করুন")
                    )
                }
            val surah = parseApi(json, entry)
                ?: return@withContext Result.failure(
                    IllegalStateException("সূরাটি পড়া যায়নি — কিছুক্ষণ পরে আবার চেষ্টা করুন")
                )
            writeCache(file, surah)
            Result.success(surah)
        }

    /** Plain blocking GET (IO dispatcher only). */
    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP $code from quran api")
            }
            return conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    /** Atomic tmp + rename so a killed download never poisons the cache. */
    private fun writeCache(file: File, surah: QuranSurah) {
        runCatching {
            file.parentFile?.mkdirs()
            // v1.23.33 (audit M-62): the shared atomic write (one of eight
            // drifting copies).
            com.signal.receiver.storage.AtomicWrite.write(file, cacheJson(surah))
        }
    }

    /** Compact on-disk format (v1): {"v":1,"a":[{"no":1,"ar":"..","bn":".."}]} */
    internal fun cacheJson(surah: QuranSurah): String {
        val arr = JSONArray()
        for (a in surah.ayahs) {
            arr.put(JSONObject().put("no", a.no).put("ar", a.ar).put("bn", a.bn))
        }
        return JSONObject().put("v", CACHE_VERSION).put("a", arr).toString()
    }

    /** Parse the on-disk cache format back into a QuranSurah. */
    internal fun parseCached(json: String, entry: SurahIndexEntry): QuranSurah? {
        return runCatching {
            val root = JSONObject(json)
            if (root.optInt("v") != CACHE_VERSION) return null
            val arr = root.optJSONArray("a") ?: return null
            val ayahs = ArrayList<QuranAyah>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val no = o.getInt("no")
                val ar = o.getString("ar").clean()
                val bn = o.getString("bn").clean()
                if (ar.isEmpty() || bn.isEmpty()) return null
                ayahs.add(QuranAyah(no, ar, bn))
            }
            if (ayahs.size != entry.ayahCount) return null
            QuranSurah(entry.number, entry.nameAr, entry.nameBn, entry.meaningBn, ayahs)
        }.getOrNull()
    }

    /**
     * Parse the alquran.cloud multi-edition response:
     * {"code":200,"data":[{quran-uthmani...},{bn.bengali...}]}
     * Edition order follows the request URL; ayahs are paired by
     * numberInSurah so a re-ordered or partial response cannot
     * mis-align Arabic with Bengali.
     *
     * alquran.cloud PREPENDS the bismillah onto ayah 1 of every surah
     * except At-Tawbah (codepoint-verified against the live API); the
     * Bengali edition does not carry it. It is stripped here because
     * the mushaf page renders its own bismillah header — and Fatiha
     * (whose ayah 1 IS the bismillah) never reaches this parser, being
     * bundled.
     */
    internal fun parseApi(json: String, entry: SurahIndexEntry): QuranSurah? {
        return runCatching {
            val data = JSONObject(json).optJSONArray("data") ?: return null
            if (data.length() < 2) return null
            val arabic = data.getJSONObject(0).optJSONArray("ayahs") ?: return null
            val bengali = data.getJSONObject(1).optJSONArray("ayahs") ?: return null

            val bnByNo = HashMap<Int, String>(bengali.length())
            for (i in 0 until bengali.length()) {
                val a = bengali.getJSONObject(i)
                bnByNo[a.optInt("numberInSurah")] = a.optString("text").clean()
            }

            val ayahs = ArrayList<QuranAyah>(arabic.length())
            for (i in 0 until arabic.length()) {
                val a = arabic.getJSONObject(i)
                val no = a.optInt("numberInSurah")
                val ar = a.optString("text").clean()
                val bn = bnByNo[no] ?: ""
                if (no < 1 || ar.isEmpty() || bn.isEmpty()) return null
                ayahs.add(QuranAyah(no, ar, bn))
            }
            if (ayahs.size != entry.ayahCount) return null
            ayahs.sortBy { it.no }
            if (entry.number != 1 && ayahs.firstOrNull()?.no == 1) {
                val first = ayahs[0]
                val stripped = first.ar.stripLeadingBismillah()
                if (stripped.isEmpty()) return null
                ayahs[0] = first.copy(ar = stripped)
            }
            QuranSurah(entry.number, entry.nameAr, entry.nameBn, entry.meaningBn, ayahs)
        }.getOrNull()
    }

    /** Strip the BOM alquran.cloud leaves on first ayahs + trim edges. */
    private fun String.clean(): String = replace("\uFEFF", "").trim()

    /**
     * Exact uthmani bismillah the API prefixes onto ayah 1 (38 chars,
     * codepoint-verified against the live API), plus the plain-alef
     * spelling defensively accepted in case the upstream normalizes.
     */
    private val bismillahPrefixes = listOf(
        "\u0628\u0650\u0633\u0652\u0645\u0650\u0020\u0671\u0644\u0644\u0651\u064E\u0647\u0650\u0020" +
            "\u0671\u0644\u0631\u0651\u064E\u062D\u0652\u0645\u064E\u0670\u0646\u0650\u0020" +
            "\u0671\u0644\u0631\u0651\u064E\u062D\u0650\u064A\u0645\u0650",
        "\u0628\u0650\u0633\u0652\u0645\u0650\u0020\u0627\u0644\u0644\u0651\u0647\u0650\u0020" +
            "\u0627\u0644\u0631\u0651\u064E\u062D\u0652\u0645\u064E\u0670\u0646\u0650\u0020" +
            "\u0627\u0644\u0631\u0651\u064E\u062D\u0650\u064A\u0645\u0650",
    )

    private fun String.stripLeadingBismillah(): String {
        for (p in bismillahPrefixes) {
            if (startsWith(p)) return removePrefix(p).trim()
        }
        return this
    }
}
