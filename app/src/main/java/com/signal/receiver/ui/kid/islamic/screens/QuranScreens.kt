package com.signal.receiver.ui.kid.islamic.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.DisposableQuranAudio
import com.signal.receiver.ui.kid.islamic.QuranAudioPlayer
import com.signal.receiver.ui.kid.islamic.data.AYATUL_KURSI_ROUTE
import com.signal.receiver.ui.kid.islamic.data.QuranCloudSource
import com.signal.receiver.ui.kid.islamic.data.QuranSurah
import com.signal.receiver.ui.kid.islamic.data.SurahIndexEntry
import com.signal.receiver.ui.kid.islamic.data.bundledSurah
import com.signal.receiver.ui.kid.islamic.data.findAyatulKursi
import com.signal.receiver.ui.kid.islamic.data.mushafPageText
import com.signal.receiver.ui.kid.islamic.data.mushafPages
import com.signal.receiver.ui.kid.islamic.data.surahIndex
import com.signal.receiver.ui.kid.islamic.data.surahIndexEntry

/**
 * Quran tab (v1.22.30): the FULL 114-surah index. 27 surahs ship their
 * text inside the APK; the rest stream from api.alquran.cloud on first
 * open and are cached on-device afterwards (green check icon). The
 * Ayatul-Kursi excerpt stays pinned at the top as its own golden card.
 */
@Composable
fun QuranListScreen(onOpenSurah: (Int) -> Unit, onBack: (() -> Unit)? = null) {
    var query by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current

    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "আল কুরআন — সম্পূর্ণ ১১৪ সূরা", onBack = onBack)
        SearchField(query = query, onQuery = { query = it }, hint = "সূরার নাম বা নম্বর লিখুন…")

        val q = query.trim()
        val filtered = remember(q) {
            if (q.isEmpty()) surahIndex
            else surahIndex.filter {
                it.nameBn.contains(q) || it.meaningBn.contains(q) ||
                    it.nameAr.contains(q) ||
                        it.number.toString() == q ||
                        // v1.23.33 (audit L-38): ASCII digits match too —
                        // the shared BengaliDigits converter (the private
                        // duplicate below is gone).
                        com.signal.receiver.ui.kid.islamic.BengaliDigits
                            .searchKey(it.number.toString()) ==
                            com.signal.receiver.ui.kid.islamic.BengaliDigits.searchKey(q)
            }
        }
        val akMatch = q.isNotEmpty() && ("আয়াতুল কুরসি".contains(q) || "কুরসি".contains(q))

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (q.isEmpty() || akMatch) {
                item(key = "ak") {
                    AyatulKursiCard(onClick = { onOpenSurah(AYATUL_KURSI_ROUTE) })
                }
            }
            if (q.isEmpty()) {
                item(key = "info") { CloudInfoHint() }
            }
            if (q.isNotEmpty() && filtered.isEmpty() && !akMatch) {
                item(key = "empty") {
                    Text(
                        text = "কোনো সূরা পাওয়া যায়নি",
                        color = KidPalette.TextGray,
                        fontSize = 12.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 18.dp),
                    )
                }
            }
            items(filtered, key = { it.number }) { entry ->
                // Recomputed every time the list (re)enters composition, so
                // the check icon flips as soon as a surah comes back cached.
                val cached = remember(entry.number) {
                    entry.bundled || QuranCloudSource.isCached(context, entry.number)
                }
                SurahIndexCard(entry = entry, cached = cached, onClick = { onOpenSurah(entry.number) })
            }
        }
    }
}

@Composable
private fun AyatulKursiCard(onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = KidPalette.AmberSoft,
        border = BorderStroke(1.dp, KidPalette.Amber.copy(alpha = 0.35f)),
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .background(KidPalette.Amber.copy(alpha = 0.14f), RoundedCornerShape(13.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoStories,
                    contentDescription = null,
                    tint = KidPalette.Amber,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "আয়াতুল কুরসি",
                    color = KidPalette.TextDark,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "সূরা বাকারা, আয়াত ২৫৫ • প্রতিদিন পড়ার আমল",
                    color = KidPalette.TextGray,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = "آية الكرسي",
                color = KidPalette.Amber,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun CloudInfoHint() {
    Text(
        text = "২৭টি সূরা অ্যাপেই সেভ করা • বাকি সূরা প্রথমবার খুললে ইন্টারনেট থেকে এসে সেভ হয়ে যায়",
        color = KidPalette.TextGray,
        fontSize = 11.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    )
}

@Composable
private fun SurahIndexCard(entry: SurahIndexEntry, cached: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = KidPalette.White,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .background(KidPalette.GreenSoft, RoundedCornerShape(13.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = BengaliDigits.run { entry.number.toBn() },
                    color = KidPalette.GreenPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.nameBn,
                    color = KidPalette.TextDark,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = (if (entry.meccan) "মক্কা" else "মদিনা") + " • " +
                        BengaliDigits.run { entry.ayahCount.toBn() } + " আয়াত • " + entry.meaningBn,
                    color = KidPalette.TextGray,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = entry.nameAr,
                color = KidPalette.GreenPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.width(10.dp))
            Icon(
                imageVector = if (cached) Icons.Outlined.DownloadDone else Icons.Outlined.CloudDownload,
                contentDescription = null,
                tint = if (cached) KidPalette.GreenPrimary else KidPalette.TextGray.copy(alpha = 0.55f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Surah detail with TWO reading modes (v1.22.29) and cloud loading for
 * the 87 non-bundled surahs (v1.22.30):
 *  - "আয়াত ও অর্থ" — ayah-by-ayah cards, Arabic + Bengali meaning, tap
 *    an ayah to hear that single ayah (the original behavior, kept).
 *  - "মুসহাফ পাঠ" — one continuous cream Quran page, justified Arabic
 *    flowing like a printed mushaf, with U+06DD ayah markers; surahs
 *    longer than 60 ayahs flow across ~30-ayah stacked pages.
 * Plus a whole-surah audio button (both modes) that auto-advances ayah
 * to ayah with a live progress line.
 */
@Composable
fun QuranSurahScreen(surahNumber: Int, onBack: () -> Unit) {
    val context = LocalContext.current

    // Route 0 = the pinned Ayatul-Kursi card; 1..114 = bundled text when
    // it ships in the APK, otherwise the cloud copy (cache-first).
    val bundled = remember(surahNumber) {
        if (surahNumber == AYATUL_KURSI_ROUTE) findAyatulKursi() else bundledSurah(surahNumber)
    }
    var cloudSurah by remember(surahNumber) { mutableStateOf<QuranSurah?>(null) }
    var cloudLoading by remember(surahNumber) { mutableStateOf(false) }
    var cloudError by remember(surahNumber) { mutableStateOf<String?>(null) }
    var retryKey by remember(surahNumber) { mutableStateOf(0) }

    val surah = bundled ?: cloudSurah

    DisposableQuranAudio()

    // Opening a different surah ends audio belonging to the previous one.
    LaunchedEffect(surahNumber) {
        QuranAudioPlayer.stopIfOtherSurah(surah?.number ?: surahNumber)
    }

    // Non-bundled surah: load from cache/network; retry re-runs this.
    LaunchedEffect(surahNumber, retryKey) {
        if (bundled != null || surahNumber !in 1..114) return@LaunchedEffect
        cloudLoading = true
        cloudError = null
        QuranCloudSource.loadSurah(context, surahNumber)
            .onSuccess { cloudSurah = it }
            .onFailure { cloudError = it.message ?: "সূরাটি আনা যায়নি" }
        cloudLoading = false
    }

    // false = ayah-by-ayah with meaning; true = continuous mushaf page.
    var readingMode by rememberSaveable(surahNumber) { mutableStateOf(false) }

    // Surface audio errors as an inline notice that auto-dismisses; the
    // shared player exposes them as compose state already.
    val errorNotice = QuranAudioPlayer.lastError
    LaunchedEffect(errorNotice) {
        if (errorNotice != null) {
            kotlinx.coroutines.delay(3500)
            QuranAudioPlayer.clearError()
        }
    }

    val listState = rememberLazyListState()

    // While a whole-surah session advances, keep the ayah list scrolled
    // to the ayah currently playing (ayah mode only — reading mode is a
    // continuous page).
    LaunchedEffect(QuranAudioPlayer.playingTag, readingMode) {
        if (readingMode) return@LaunchedEffect
        val tag = QuranAudioPlayer.playingTag ?: return@LaunchedEffect
        val active = surah?.number ?: return@LaunchedEffect
        if (QuranAudioPlayer.continuousSurah != active) return@LaunchedEffect
        val ayahNo = tag.substringAfter(':').toIntOrNull() ?: return@LaunchedEffect
        val idx = surah.ayahs.indexOfFirst { it.no == ayahNo }
        if (idx >= 0) runCatching { listState.animateScrollToItem(index = 2 + idx) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(
            title = surah?.nameBn ?: surahIndexEntry(surahNumber)?.nameBn ?: "কুরআন",
            onBack = onBack,
        )

        // Pinned ABOVE the list so the LazyColumn item indices below stay
        // deterministic (0 = mode switcher, 1 = header, 2.. = ayahs).
        if (errorNotice != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = KidPalette.AmberSoft,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                Text(
                    text = errorNotice,
                    color = KidPalette.Amber,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }

        when {
            surah != null -> SurahContent(
                surah = surah,
                readingMode = readingMode,
                onMode = { readingMode = it },
                listState = listState,
            )

            cloudLoading -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(KidPalette.BgLight)
                    .padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator(
                    color = KidPalette.GreenPrimary,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(40.dp),
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "সূরাটি ডাউনলোড হচ্ছে…",
                    color = KidPalette.TextDark,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "প্রথমবার ইন্টারনেট লাগে — এরপর থেকে অফলাইনেও পড়া যাবে",
                    color = KidPalette.TextGray,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                )
            }

            cloudError != null -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(KidPalette.BgLight)
                    .padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.CloudOff,
                    contentDescription = null,
                    tint = KidPalette.TextGray,
                    modifier = Modifier.size(38.dp),
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    text = cloudError ?: "",
                    color = KidPalette.TextDark,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                Surface(
                    onClick = { retryKey++ },
                    shape = RoundedCornerShape(20.dp),
                    color = KidPalette.GreenPrimary,
                ) {
                    Text(
                        text = "আবার চেষ্টা করুন",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    )
                }
            }

            else -> Text( // unreachable unless routed outside 0..114
                text = "সূরা পাওয়া যায়নি",
                color = KidPalette.TextGray,
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 40.dp),
            )
        }
    }
}

/** The loaded surah: mode switcher + header + ayah cards / mushaf pages. */
@Composable
private fun SurahContent(
    surah: QuranSurah,
    readingMode: Boolean,
    onMode: (Boolean) -> Unit,
    listState: androidx.compose.foundation.lazy.LazyListState,
) {
    // Computed OUTSIDE the LazyListScope (whose builder lambda is not a
    // composable context) — one list per surah, reused across recompositions.
    val mushafPages = remember(surah) { surah.mushafPages() }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .background(KidPalette.BgLight),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "mode") {
            ModeSwitcher(readingMode = readingMode, onMode = onMode)
        }
        item(key = "header") {
            SurahHeaderCard(surah = surah, readingMode = readingMode)
        }
        if (readingMode) {
            items(mushafPages.size, key = { "mushaf_p$it" }) { pageIndex ->
                MushafPage(surah = surah, page = mushafPages[pageIndex], isFirstPage = pageIndex == 0)
            }
        } else {
            items(surah.ayahs, key = { it.no }) { ayah ->
                AyahCard(
                    // The DATA number (2 for the Ayatul-Kursi excerpt), so
                    // the audio tag maps to the real everyayah 2:255 URL.
                    surahNumber = surah.number,
                    ayahNo = ayah.no,
                    arabic = ayah.ar,
                    bn = ayah.bn,
                )
            }
        }
    }
}

private val CreamText = Color(0xFFFFF9E6)
private val MintText = Color(0xFFA6CFC1)

/** Reading-mode "printed page" palette. */
private val PaperColor = Color(0xFFFFF9E6)
private val PaperInk = Color(0xFF2B2113)
private val PaperFrame = Color(0xFFD9C58A)
private val StopRed = Color(0xFFC0392B)

@Composable
private fun ModeSwitcher(readingMode: Boolean, onMode: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth()) {
        ModeChip(
            text = "আয়াত ও অর্থ",
            selected = !readingMode,
            modifier = Modifier.weight(1f),
        ) { onMode(false) }
        Spacer(Modifier.width(8.dp))
        ModeChip(
            text = "মুসহাফ পাঠ",
            selected = readingMode,
            modifier = Modifier.weight(1f),
        ) { onMode(true) }
    }
}

@Composable
private fun ModeChip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) KidPalette.GreenPrimary else KidPalette.White,
        shadowElevation = 1.dp,
    ) {
        Text(
            text = text,
            color = if (selected) Color.White else KidPalette.TextGray,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 9.dp),
        )
    }
}

@Composable
private fun SurahHeaderCard(surah: QuranSurah?, readingMode: Boolean) {
    val context = LocalContext.current
    val continuous = surah != null && QuranAudioPlayer.continuousSurah == surah.number
    val queueBusy = continuous && QuranAudioPlayer.buffering
    val singleAyah = (surah?.ayahCount ?: 0) <= 1

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = KidPalette.GreenDark,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = surah?.nameAr ?: "",
                color = CreamText,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${surah?.nameBn ?: ""} • ${surah?.meaningBn ?: ""}",
                color = MintText,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.Headphones,
                    contentDescription = null,
                    tint = MintText,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = if (readingMode) {
                        "মুসহাফ পাঠ মোড — নিরবচ্ছিন্ন পাতা"
                    } else {
                        "শুনতে চাইলে আয়াতে চাপ দিন"
                    },
                    color = MintText,
                    fontSize = 11.sp,
                )
            }

            Spacer(Modifier.height(12.dp))

            // Whole-surah audio: one tap, ayahs auto-advance to the end.
            Surface(
                onClick = {
                    val s = surah ?: return@Surface
                    QuranAudioPlayer.toggleSurah(context, s.number, s.ayahs.map { it.no })
                },
                shape = RoundedCornerShape(22.dp),
                color = Color.White,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (continuous) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = if (continuous) StopRed else KidPalette.GreenPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = when {
                            queueBusy -> "লোড হচ্ছে…"
                            continuous -> "বাজানো থামান"
                            singleAyah -> "আয়াতটি শুনুন"
                            else -> "পুরো সূরা শুনুন"
                        },
                        color = if (continuous) StopRed else KidPalette.GreenPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // Live progress while the whole surah plays.
            if (continuous && QuranAudioPlayer.continuousTotal > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "চলছে: আয়াত " +
                        BengaliDigits.run { (QuranAudioPlayer.continuousIndex + 1).toBn() } +
                        " / " +
                        BengaliDigits.run { QuranAudioPlayer.continuousTotal.toBn() },
                    color = MintText,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

/**
 * Reading mode: continuous, justified cream page like a printed mushaf.
 * Long surahs (> 60 ayahs) flow across ~30-ayah stacked pages so no
 * single Text ever has to shape a book-sized paragraph.
 */
@Composable
private fun MushafPage(surah: QuranSurah, page: List<com.signal.receiver.ui.kid.islamic.data.QuranAyah>, isFirstPage: Boolean) {
    val mushaf = remember(page) { page.mushafPageText() }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = PaperColor,
        border = BorderStroke(1.dp, PaperFrame),
        shadowElevation = 1.dp,
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            // Bismillah heads every surah in the mushaf except Al-Fatiha
            // (whose first ayah IS the bismillah), At-Tawbah (which has
            // no bismillah in the mushaf) and the Ayatul-Kursi excerpt
            // (which starts mid-surah, at 2:255).
            if (isFirstPage && surah.number != 1 && surah.number != 9 &&
                page.firstOrNull()?.no == 1
            ) {
                Text(
                    text = "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ",
                    color = PaperInk,
                    fontSize = 22.sp,
                    lineHeight = 40.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
            }
            Text(
                text = mushaf,
                color = PaperInk,
                fontSize = 23.sp,
                lineHeight = 44.sp,
                textAlign = TextAlign.Justify,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AyahCard(surahNumber: Int, ayahNo: Int, arabic: String, bn: String) {
    val context = LocalContext.current
    val tag = "$surahNumber:$ayahNo"
    val playing = QuranAudioPlayer.playingTag == tag
    val buffering = QuranAudioPlayer.buffering && QuranAudioPlayer.playingTag == tag

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (playing) KidPalette.Mint else KidPalette.White,
        shadowElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { QuranAudioPlayer.toggle(context, surahNumber, ayahNo) },
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .background(KidPalette.GreenSoft, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = BengaliDigits.run { ayahNo.toBn() },
                        color = KidPalette.GreenPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (playing || buffering) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (buffering) Icons.Outlined.GraphicEq else Icons.Filled.Pause,
                            contentDescription = null,
                            tint = KidPalette.GreenPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (buffering) "লোড হচ্ছে…" else "চলছে — থামাতে চাপ দিন",
                            color = KidPalette.GreenPrimary,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                } else {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = "শুনুন",
                        tint = KidPalette.GreenPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = arabic,
                color = KidPalette.TextDark,
                fontSize = 22.sp,
                lineHeight = 38.sp,
                textAlign = TextAlign.Right,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = bn,
                color = KidPalette.TextDark.copy(alpha = 0.8f),
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }
    }
}
