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
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Headphones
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.DisposableQuranAudio
import com.signal.receiver.ui.kid.islamic.QuranAudioPlayer
import com.signal.receiver.ui.kid.islamic.data.QuranSurah
import com.signal.receiver.ui.kid.islamic.data.findSurah
import com.signal.receiver.ui.kid.islamic.data.mushafText
import com.signal.receiver.ui.kid.islamic.data.quranSurahs

/** Quran tab: reading list of the bundled surahs. */
@Composable
fun QuranListScreen(onOpenSurah: (Int) -> Unit, onBack: (() -> Unit)? = null) {
    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "কুরআন — প্রিয় সূরা সমূহ", onBack = onBack)
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(quranSurahs) { surah ->
                SurahCard(surah = surah, onClick = { onOpenSurah(surah.number) })
            }
        }
    }
}

@Composable
private fun SurahCard(surah: QuranSurah, onClick: () -> Unit) {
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
                    text = BengaliDigits.run { surah.number.toBn() },
                    color = KidPalette.GreenPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = surah.nameBn,
                    color = KidPalette.TextDark,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "${surah.meaningBn} • ${BengaliDigits.run { surah.ayahCount.toBn() }} আয়াত",
                    color = KidPalette.TextGray,
                    fontSize = 11.5.sp,
                )
            }
            Text(
                text = surah.nameAr,
                color = KidPalette.GreenPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/**
 * Surah detail with TWO reading modes (v1.22.29):
 *  - "আয়াত ও অর্থ" — ayah-by-ayah cards, Arabic + Bengali meaning, tap
 *    an ayah to hear that single ayah (the original behavior, kept).
 *  - "মুসহাফ পাঠ" — one continuous cream Quran page, justified Arabic
 *    flowing like a printed mushaf, with U+06DD ayah markers.
 * Plus a whole-surah audio button (both modes) that auto-advances ayah
 * to ayah with a live progress line.
 */
@Composable
fun QuranSurahScreen(surahNumber: Int, onBack: () -> Unit) {
    val surah = remember(surahNumber) { findSurah(surahNumber) }
    DisposableQuranAudio()

    // Opening a different surah ends audio belonging to the previous one.
    LaunchedEffect(surahNumber) { QuranAudioPlayer.stopIfOtherSurah(surahNumber) }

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
    // single page).
    LaunchedEffect(QuranAudioPlayer.playingTag, readingMode) {
        if (readingMode) return@LaunchedEffect
        val tag = QuranAudioPlayer.playingTag ?: return@LaunchedEffect
        if (QuranAudioPlayer.continuousSurah != surahNumber) return@LaunchedEffect
        val ayahNo = tag.substringAfter(':').toIntOrNull() ?: return@LaunchedEffect
        val idx = surah?.ayahs?.indexOfFirst { it.no == ayahNo } ?: -1
        if (idx >= 0) runCatching { listState.animateScrollToItem(index = 2 + idx) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = surah?.nameBn ?: "কুরআন", onBack = onBack)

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

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "mode") {
                ModeSwitcher(readingMode = readingMode, onMode = { readingMode = it })
            }
            item(key = "header") {
                SurahHeaderCard(surah = surah, readingMode = readingMode)
            }
            if (readingMode) {
                item(key = "mushaf") {
                    surah?.let { MushafPage(surah = it) }
                }
            } else {
                items(surah?.ayahs ?: emptyList(), key = { it.no }) { ayah ->
                    AyahCard(
                        surahNumber = surahNumber,
                        ayahNo = ayah.no,
                        arabic = ayah.ar,
                        bn = ayah.bn,
                    )
                }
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

/** Reading mode: one continuous, justified cream page like a printed mushaf. */
@Composable
private fun MushafPage(surah: QuranSurah) {
    val mushaf = remember(surah) { surah.mushafText() }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = PaperColor,
        border = BorderStroke(1.dp, PaperFrame),
        shadowElevation = 1.dp,
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            // Bismillah heads every surah in the mushaf except Al-Fatiha
            // (whose first ayah IS the bismillah) and the Ayatul-Kursi
            // excerpt (which starts mid-surah, at 2:255).
            if (surah.number != 1 && surah.ayahs.firstOrNull()?.no == 1) {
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
