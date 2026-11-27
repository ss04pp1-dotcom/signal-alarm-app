package com.signal.receiver.ui.kid.islamic.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.IslamicPrefs
import com.signal.receiver.ui.kid.islamic.data.hadithList
import kotlinx.coroutines.launch

/** Dhikr mode: text, target, id (persisted per-mode counter). */
data class DhikrMode(val id: String, val ar: String, val bn: String, val target: Int?)

private val dhikrModes = listOf(
    DhikrMode("subhanallah", "سُبْحَانَ اللَّهِ", "সুবহানাল্লাহ", 33),
    DhikrMode("alhamdulillah", "الْحَمْدُ لِلَّهِ", "আলহামদুলিল্লাহ", 33),
    DhikrMode("allahuakbar", "اللَّهُ أَكْبَرُ", "আল্লাহু আকবার", 34),
    DhikrMode("lailaha", "لَا إِلَٰهَ إِلَّا اللَّهُ", "লা ইলাহা ইল্লাল্লাহ", 100),
    DhikrMode("astaghfirullah", "أَسْتَغْفِرُ اللَّهَ", "আস্তাগফিরুল্লাহ", 100),
    DhikrMode("darood", "صَلَّى اللَّهُ عَلَيْهِ وَسَلَّمَ", "দরুদ শরীফ", 100),
    DhikrMode("free", "ٱللَّهُ", "স্বাধীন জিকির", null),
)

/** Tasbih screen: big tap circle, per-mode saved count, haptic per tap. */
@Composable
fun DhikrScreen(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current

    // Round 2 fix (kidui#2): the chosen dhikr mode sat in a bare remember —
    // a rotation mid-session threw the holder back to the first chip while
    // the persisted count stayed on the old mode. Saveable, like the count.
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val mode = dhikrModes[selected]

    // Saved count for the active mode (plus the lifetime total).
    val savedCount by IslamicPrefs.dhikrCountFlow(context, mode.id)
        .collectAsState(initial = 0)
    val totalCount by IslamicPrefs.dhikrTotalFlow(context).collectAsState(initial = 0)

    // Keep a local echo for instant taps; DataStore write trails behind.
    var localCount by remember(mode.id) { mutableIntStateOf(-1) }
    // v1.23.57 (full audit I-3): reset in flight — each queued increment
    // emits its intermediate value on the DataStore flow, and a reset
    // pressed mid-burst used to be dragged back up by the sync effect
    // below (1, 2, 3 each satisfied localCount < savedCount), leaving the
    // echo showing 3 while the persisted count was 0. The gate stays shut
    // until the reset write actually committed.
    var resetPending by remember(mode.id) { mutableStateOf(false) }
    val count = if (localCount >= 0) localCount else savedCount
    // Sync the echo UP to the persisted count only when it is behind —
    // never overwrite a faster tapper mid-burst (increments are atomic
    // inside DataStore either way; this is purely the on-screen echo).
    LaunchedEffect(savedCount, mode.id) {
        if (!resetPending && savedCount > 0 && localCount < savedCount) {
            localCount = savedCount
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(KidPalette.GreenDark),
    ) {
        KidTopBar(title = "জিকির — ডিজিটাল তাসবিহ", onBack = onBack)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Mode chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
            ) {
                dhikrModes.forEachIndexed { i, m ->
                    DhikrChip(
                        text = m.bn,
                        selected = i == selected,
                        onClick = {
                            selected = i
                            localCount = -1
                        },
                    )
                    Spacer(Modifier.width(8.dp))
                }
            }

            Spacer(Modifier.height(28.dp))

            Text(
                text = mode.ar,
                color = Color(0xFFFFF9E6),
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = mode.bn + (mode.target?.let { " — লক্ষ্য ${BengaliDigits.run { it.toBn() }}" } ?: ""),
                color = Color(0xFFA6CFC1),
                fontSize = 13.sp,
            )

            Spacer(Modifier.height(32.dp))

            // The big tap circle
            val target = mode.target
            val progress = if (target != null && target > 0) {
                (count % target).toFloat() / target
            } else {
                ((count % 100).toFloat()) / 100f
            }
            Box(
                modifier = Modifier
                    .size(230.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF0E5243))
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        val next = count + 1
                        localCount = next
                        scope.launch { IslamicPrefs.incrementDhikr(context, mode.id) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = BengaliDigits.run { count.toBn() },
                        color = Color.White,
                        fontSize = 52.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (target != null) {
                        Text(
                            text = "/ ${BengaliDigits.run { target.toBn() }}",
                            color = Color(0xFFA6CFC1),
                            fontSize = 15.sp,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    // progress ring
                    Box(
                        modifier = Modifier
                            .size(width = 140.dp, height = 6.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.15f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress.coerceIn(0f, 1f))
                                .height(6.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF22C55E)),
                        )
                    }
                }
            }

            Spacer(Modifier.height(28.dp))

            Text(
                text = "বৃত্তে চাপ দিয়ে গুনুন",
                color = Color(0xFFA6CFC1),
                fontSize = 12.sp,
            )

            Spacer(Modifier.height(20.dp))

            // Reset + total
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0xFF0E5243),
                    onClick = {
                        // v1.23.57 (full audit I-3): -1 = echo falls back to
                        // the persisted count (0 once the reset lands), and
                        // resetPending shields the echo from the stale
                        // intermediate emissions still in the queue.
                        localCount = -1
                        resetPending = true
                        scope.launch {
                            runCatching { IslamicPrefs.resetDhikr(context, mode.id) }
                            resetPending = false
                        }
                    },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = null,
                            tint = Color(0xFFA6CFC1),
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("রিসেট", color = Color.White, fontSize = 12.5.sp)
                    }
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    text = "সর্বমোট জিকির: ${BengaliDigits.run { totalCount.toBn() }}",
                    color = Color(0xFFA6D5B8),
                    fontSize = 12.5.sp,
                )
            }
            Spacer(Modifier.height(30.dp))
        }
    }
}

@Composable
private fun DhikrChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (selected) Color(0xFF22C55E).copy(alpha = 0.25f) else Color(0xFF0E5243),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (selected) Color(0xFF22C55E) else Color.White.copy(alpha = 0.12f),
        ),
        onClick = onClick,
    ) {
        Text(
            text = text,
            color = if (selected) Color.White else Color(0xFFA6CFC1),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

/** Hadith tab: searchable list. */
@Composable
fun HadithScreen(onBack: (() -> Unit)? = null) {
    // Round 2 fix (kidui#3): typed search text was lost on rotation; the
    // Quran list screen already keeps its query saveable — same treatment.
    var query by rememberSaveable { mutableStateOf("") }
    val list = remember(query) {
        if (query.isBlank()) hadithList
        else hadithList.filter {
            it.bn.contains(query, ignoreCase = true) || it.ref.contains(query, ignoreCase = true)
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "হাদিস — জীবনের পথপ্রদর্শক", onBack = onBack)
        SearchField(query = query, onQuery = { query = it }, hint = "হাদিস খুঁজুন…")
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (list.isEmpty()) item { EmptyHint("কিছু পাওয়া যায়নি") }
            items(list) { h ->
                SectionCard {
                    Column {
                        Text(
                            text = "\"${h.bn}\"",
                            color = KidPalette.TextDark,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(text = "— ${h.ref}", color = KidPalette.TextGray, fontSize = 11.5.sp)
                    }
                }
            }
        }
    }
}
