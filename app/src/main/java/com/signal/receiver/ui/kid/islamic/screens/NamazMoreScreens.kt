package com.signal.receiver.ui.kid.islamic.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.IslamicPrefs
import com.signal.receiver.util.safeStartActivity

/** Namaz tab: rakat table + wudu + prayer essentials (static content). */
@Composable
fun NamazScreen(onBack: (() -> Unit)? = null) {
    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "নামাজ — নিয়ম ও নির্দেশনা", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionCard {
                Column {
                    SectionTitle("৫ ওয়াক্ত নামাজের রাকাত")
                    Spacer(Modifier.height(10.dp))
                    listOf(
                        Triple("ফজর", "সুন্নাত ২ + ফরজ ২", "মোট ৪ রাকাত"),
                        Triple("যোহর", "সুন্নাত ৪ + ফরজ ৪ + সুন্নাত ২", "মোট ১০ রাকাত"),
                        Triple("আসর", "ফরজ ৪", "মোট ৪ রাকাত"),
                        Triple("মাগরিব", "ফরজ ৩ + সুন্নাত ২", "মোট ৫ রাকাত"),
                        Triple("এশা", "ফরজ ৪ + সুন্নাত ২ + বিতর ৩", "মোট ৯ রাকাত"),
                    ).forEach { (name, detail, total) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .background(KidPalette.GreenSoft, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = name.take(1),
                                    color = KidPalette.GreenPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = name,
                                    color = KidPalette.TextDark,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(text = detail, color = KidPalette.TextGray, fontSize = 11.5.sp)
                            }
                            Text(
                                text = total,
                                color = KidPalette.GreenPrimary,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }

            SectionCard {
                Column {
                    SectionTitle("অজুর ফরজ ৪টি")
                    Spacer(Modifier.height(8.dp))
                    listOf(
                        "১. পুরো মুখমণ্ডল ধোয়া",
                        "২. দুই হাত কনুইসহ ধোয়া",
                        "৩. মাথার চার ভাগের এক ভাগ মাসাহ করা",
                        "৪. দুই পা টাখনুসহ ধোয়া",
                    ).forEach {
                        Text(
                            text = it,
                            color = KidPalette.TextDark.copy(alpha = 0.85f),
                            fontSize = 12.5.sp,
                            modifier = Modifier.padding(vertical = 3.dp),
                        )
                    }
                }
            }

            SectionCard {
                Column {
                    SectionTitle("নামাজের ফরজ ৭টি")
                    Spacer(Modifier.height(8.dp))
                    listOf(
                        "১. শরীর পবিত্র হওয়া",
                        "২. কাপড় পবিত্র হওয়া",
                        "৩. নামাজের স্থান পবিত্র হওয়া",
                        "৪. সতর ঢাকা",
                        "৫. ওয়াক্ত হওয়া",
                        "৬. কিবলামুখী হওয়া",
                        "৭. নিয়ত করা",
                    ).forEach {
                        Text(
                            text = it,
                            color = KidPalette.TextDark.copy(alpha = 0.85f),
                            fontSize = 12.5.sp,
                            modifier = Modifier.padding(vertical = 3.dp),
                        )
                    }
                }
            }

            SectionCard {
                Column {
                    SectionTitle("নামাজের নিয়মিত আমল")
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "প্রতিদিন ৫ ওয়াক্ত নামাজ সময়মতো আদায় করুন। হোম স্ক্রিনের নামাজের " +
                            "সময় কার্ডে চাপ দিয়ে পড়া নামাজে টিক দিতে পারবেন — দিন শেষে " +
                            "প্রোফাইলে আজকের অবদান দেখা যাবে।",
                        color = KidPalette.TextDark.copy(alpha = 0.8f),
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

/** Profile tab: guest identity + today's prayer stats + lifetime dhikr. */
@Composable
fun ProfileScreen() {
    val context = LocalContext.current
    // v1.23.57 (full audit I-4): re-key on the day — a Profile composed
    // across midnight used to keep showing YESTERDAY's checks (and the
    // "বাকি আছে" line) until an unrelated recomposition.
    val dayKey by produceState(IslamicPrefs.todayKey()) {
        while (true) {
            kotlinx.coroutines.delay(60_000L)
            val k = IslamicPrefs.todayKey()
            if (k != value) value = k
        }
    }
    val checks by IslamicPrefs.prayerChecksFlow(context, dayKey)
        .collectAsState(initial = emptySet())
    val dhikrTotal by IslamicPrefs.dhikrTotalFlow(context).collectAsState(initial = 0)

    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "প্রোফাইল")
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .background(KidPalette.GreenDark, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Person,
                    contentDescription = null,
                    tint = Color(0xFFA6CFC1),
                    modifier = Modifier.size(40.dp),
                )
            }
            Text(
                text = "অতিথি ব্যবহারকারী",
                color = KidPalette.TextDark,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "ইসলামিক লাইফে আপনাকে স্বাগতম",
                color = KidPalette.TextGray,
                fontSize = 12.sp,
            )

            SectionCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    SectionTitle("আজকের নামাজ")
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        StatBadge(
                            value = "${BengaliDigits.run { checks.size.toBn() }}/৫",
                            label = "পড়া হয়েছে",
                            tint = KidPalette.GreenPrimary,
                        )
                        StatBadge(
                            value = BengaliDigits.run { (5 - checks.size).coerceAtLeast(0).toBn() },
                            label = "বাকি আছে",
                            tint = KidPalette.Amber,
                        )
                        StatBadge(
                            value = BengaliDigits.run { dhikrTotal.toBn() },
                            label = "সর্বমোট জিকির",
                            tint = KidPalette.Teal,
                        )
                    }
                }
            }

            SectionCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    SectionTitle("দৈনিক অভ্যাস")
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "প্রতিদিন নামাজের ট্র্যাকিং, জিকির ও কুরআন তেলাওয়াতের মাধ্যমে আল্লাহর " +
                            "নৈকট্য অর্জন করুন। ছোট ছোট নিয়মিত আমলই সর্বোত্তম।",
                        color = KidPalette.TextDark.copy(alpha = 0.8f),
                        fontSize = 12.5.sp,
                        lineHeight = 19.sp,
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

/** "আরও" screen: about / share / coming-soon rows. */
@Composable
fun MoreScreen(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "আরও — বিভিন্ন সেবা", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MoreRow(
                icon = Icons.Outlined.Info,
                title = "আমাদের সম্পর্কে",
                subtitle = "Islamic Life — দৈনন্দিন ইসলামিক জীবনের সঙ্গী",
            ) {
                // About opens nothing external — keep everything in-app.
            }
            MoreRow(
                icon = Icons.Outlined.Share,
                title = "শেয়ার করুন",
                subtitle = "বন্ধুদের কাছে অ্যাপটি পৌঁছে দিন",
            ) {
                runCatching {
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(
                            android.content.Intent.EXTRA_TEXT,
                            "Islamic Life — নামাজের সময়, কুরআন, দোয়া ও জিকির এক অ্যাপে।",
                        )
                    }
                    context.safeStartActivity(
                        android.content.Intent.createChooser(send, "শেয়ার করুন"),
                    )
                }
            }
            MoreRow(
                icon = Icons.Outlined.RateReview,
                title = "রেটিং দিন",
                subtitle = "আপনার মতামত আমাদের এগিয়ে নেয়",
            ) {
                // Coming soon — deliberately inert.
            }
            SectionCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    SectionTitle("নোটিফিকেশন")
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "নতুন ফিচার যোগ হলে জানিয়ে দেওয়া হবে। এখন কোনো নোটিফিকেশন নেই।",
                        color = KidPalette.TextGray,
                        fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun MoreRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = KidPalette.White,
        shadowElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(0.dp),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .background(KidPalette.GreenSoft, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = KidPalette.GreenPrimary,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = KidPalette.TextDark,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(text = subtitle, color = KidPalette.TextGray, fontSize = 11.5.sp)
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                tint = KidPalette.TextGray,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/** Global search across surah names, duas and hadith. */
@Composable
fun SearchScreen(onOpenSurah: (Int) -> Unit, onBack: (() -> Unit)? = null) {
    // Round 2 fix (kidui#4): typed search text was lost on rotation — the
    // Quran list keeps its query rememberSaveable; the global search now
    // does too (same pattern, no behavior change beyond keeping the text).
    var query by rememberSaveable { mutableStateOf("") }
    // v1.23.33 (audit L-41 + L-38, CI compile fix): the 3-source scan is
    // keyed to the query (it used to re-run on EVERY recomposition) and is
    // computed HERE in composable scope — the LazyColumn block below is a
    // LazyListScope, not a @Composable, so remember() cannot live inside
    // it. Matching runs through BengaliDigits.searchKey so "112" matches
    // "১১২" both ways.
    val q = com.signal.receiver.ui.kid.islamic.BengaliDigits.searchKey(query)
    val blank = query.isBlank()
    val surahHits = remember(q) {
        com.signal.receiver.ui.kid.islamic.data.surahIndex.filter {
            com.signal.receiver.ui.kid.islamic.BengaliDigits.searchKey(it.nameBn).contains(q) ||
                com.signal.receiver.ui.kid.islamic.BengaliDigits.searchKey(it.meaningBn).contains(q) ||
                it.nameAr.contains(q) ||
                it.number.toString() == q
        }
    }
    val akHit = remember(q) {
        "আয়াতুল কুরসি".contains(q) || "কুরসি".contains(q)
    }
    val duaHits = remember(q) {
        com.signal.receiver.ui.kid.islamic.data.duaCategories.flatMap { c ->
            c.duas.filter {
                com.signal.receiver.ui.kid.islamic.BengaliDigits.searchKey(it.bn).contains(q)
            }.map { c.titleBn to it }
        }
    }
    val hadithHits = remember(q) {
        com.signal.receiver.ui.kid.islamic.data.hadithList.filter {
            com.signal.receiver.ui.kid.islamic.BengaliDigits.searchKey(it.bn).contains(q)
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "খুঁজুন", onBack = onBack)
        SearchField(query = query, onQuery = { query = it }, hint = "সূরা, দোয়া বা হাদিস লিখুন…")
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (blank) {
                item {
                    EmptyHint("উপরে কিছু লিখে খুঁজুন — সূরার নাম, দোয়া বা হাদিস")
                }
            } else {
                if (!akHit && surahHits.isEmpty() && duaHits.isEmpty() && hadithHits.isEmpty()) {
                    item { EmptyHint("কিছু পাওয়া যায়নি") }
                }
                if (akHit) {
                    item(key = "ak") {
                        SearchResultRow(
                            title = "আয়াতুল কুরসি",
                            subtitle = "কুরআন • সূরা বাকারা, আয়াত ২৫৫",
                        ) {
                            onOpenSurah(com.signal.receiver.ui.kid.islamic.data.AYATUL_KURSI_ROUTE)
                        }
                    }
                }
                items(surahHits, key = { "s${it.number}" }) { s ->
                    SearchResultRow(title = s.nameBn, subtitle = "কুরআন • ${s.meaningBn}") {
                        onOpenSurah(s.number)
                    }
                }
                // v1.23.33 (audit L-41): these rows used to LOOK tappable
                // (ripple, pressed state) while their onClick was empty —
                // visually inert text rows now.
                items(duaHits) { (cat, d) ->
                    SearchResultRow(
                        title = d.bn.take(60) + "…",
                        subtitle = "দোয়া • $cat",
                        clickable = false,
                    )
                }
                items(hadithHits) { h ->
                    SearchResultRow(
                        title = h.bn.take(60) + "…",
                        subtitle = "হাদিস • ${h.ref}",
                        clickable = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchResultRow(
    title: String,
    subtitle: String,
    // v1.23.33 (audit L-41): false = an inert text row (no ripple, no
    // pressed state) — dua/hadith search hits have nowhere to open.
    // (CI compile fix: onClick stays LAST so the trailing-lambda call
    // sites bind to it, not to this Boolean.)
    clickable: Boolean = true,
    onClick: () -> Unit = {},
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = KidPalette.White,
        shadowElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(0.dp)
            .then(if (clickable) Modifier.clickable(onClick = onClick) else Modifier),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = title,
                color = KidPalette.TextDark,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
            Text(text = subtitle, color = KidPalette.TextGray, fontSize = 11.sp)
        }
    }
}
