package com.signal.receiver.ui.kid.islamic.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
            contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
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

/** Surah detail: ayah-by-ayah Arabic + Bengali, tap an ayah to hear it. */
@Composable
fun QuranSurahScreen(surahNumber: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val surah = remember(surahNumber) { findSurah(surahNumber) }
    DisposableQuranAudio()

    // Surface audio errors as an inline notice that auto-dismisses; the
    // shared player exposes them as compose state already.
    val errorNotice = QuranAudioPlayer.lastError
    LaunchedEffect(errorNotice) {
        if (errorNotice != null) {
            kotlinx.coroutines.delay(3500)
            QuranAudioPlayer.clearError()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = surah?.nameBn ?: "কুরআন", onBack = onBack)
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (errorNotice != null) {
                item {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = KidPalette.AmberSoft,
                    ) {
                        Text(
                            text = errorNotice ?: "",
                            color = KidPalette.Amber,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = KidPalette.GreenDark,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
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
                                text = "শুনতে চাইলে আয়াতে চাপ দিন",
                                color = MintText,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            }
            items(surah?.ayahs ?: emptyList()) { ayah ->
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

private val CreamText = androidx.compose.ui.graphics.Color(0xFFFFF9E6)
private val MintText = androidx.compose.ui.graphics.Color(0xFFA6CFC1)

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
