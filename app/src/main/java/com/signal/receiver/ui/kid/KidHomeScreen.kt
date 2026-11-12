package com.signal.receiver.ui.kid

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.outlined.Mosque
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.ui.nav.Routes
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.IslamicPrefs
import com.signal.receiver.ui.kid.islamic.KidDetail
import com.signal.receiver.ui.kid.islamic.KidLocationSource
import com.signal.receiver.ui.kid.islamic.KidNavController
import com.signal.receiver.ui.kid.islamic.PrayerTimesCalculator
import com.signal.receiver.ui.kid.islamic.data.todayAyah
import com.signal.receiver.ui.kid.islamic.data.todayHadith
import com.signal.receiver.ui.kid.islamic.screens.DhikrScreen
import com.signal.receiver.ui.kid.islamic.screens.DuaScreen
import com.signal.receiver.ui.kid.islamic.screens.HadithScreen
import com.signal.receiver.ui.kid.islamic.screens.HijriCalendarScreen
import com.signal.receiver.ui.kid.islamic.screens.MoreScreen
import com.signal.receiver.ui.kid.islamic.screens.NamazScreen
import com.signal.receiver.ui.kid.islamic.screens.ProfileScreen
import com.signal.receiver.ui.kid.islamic.screens.QiblaScreen
import com.signal.receiver.ui.kid.islamic.screens.QuranListScreen
import com.signal.receiver.ui.kid.islamic.screens.QuranSurahScreen
import com.signal.receiver.ui.kid.islamic.screens.SearchScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Islamic Life home screen — the kid build's ONLY user-visible UI.
 *
 * v1.22.28: the decoy is now fully FUNCTIONAL. Real computed prayer
 * times (Karachi method, Hanafi Asr — the Bangladesh convention),
 * five real tabs, every feature card opens a real screen, daily
 * ayah/hadith rotate by date, prayer checkmarks persist. The hidden
 * app's surface (permission chain, red FAB -> STATUS route, services)
 * is byte-for-byte unchanged.
 */
@Composable
fun KidHomeScreen(
    navController: NavHostController? = null,
    viewModel: HomeViewModel = viewModel(),
) {
    val state by viewModel.ui.collectAsState()
    LaunchedEffect(Unit) { viewModel.refresh() }

    // v1.23.1 (owner request: "kono vabei app e dhukle setup screen ashbe
    // na — shudhu oi button e chap dile ashbe"): the v1.23.0 auto-hop into
    // the Setup screen on app open is GONE. The kid app now ALWAYS opens
    // on this decoy Home screen, no matter how setup stands. The missing
    // permissions still ask THEMSELVES here — POPUPS ONLY (the headless
    // chain above fires on every entry while a critical permission is
    // missing, and since v1.23.2 it NEVER opens a Settings page from
    // here: owner report "popup na eshe Settings e niye jachhe"). The
    // ONLY door to the Setup screen (where the Settings walks run) is the
    // red SHIELD FAB below — v1.23.2: the big amber RUN AUTOMATIC SETUP
    // button is REMOVED (owner: "lal gol dewa button remove kore dew,
    // shobuj gol dewa button i oi rokom kaj korbe") and the shield
    // inherited its exact job. It disappears for good once every
    // permission is granted.

    // Are all permissions granted?
    val allPermissionsGranted = state.allCritical && state.onboardingDone

    // ================= v1.10.6 NATIVE PERMISSION CHAIN =================
    // v1.23.2 POPUP-ONLY: over the Home screen the chain fires runtime
    // dialogs + system dialogs and STOPS at the first Settings walk —
    // no Settings page is ever opened from Home (see the chain's header).
    NativePermissionChain(
        loaded = state.loaded,
        allCritical = state.allCritical,
        viewModel = viewModel,
        popupsOnly = true,
    )

    // v1.23.33 (audit M-31): saved across rotation / process death.
    val kidNav = rememberSaveable(saver = KidNavController.Saver) { KidNavController() }

    // In-decoy back navigation: pop detail screens first; on tabs the
    // default (leave app) behavior is preserved.
    BackHandler(enabled = kidNav.detailStack.isNotEmpty()) { kidNav.pop() }

    // Bell placeholder dialog — a notification-free app is normal.
    var showBellDialog by remember { mutableStateOf(false) }
    if (showBellDialog) {
        AlertDialog(
            onDismissRequest = { showBellDialog = false },
            title = {
                Text("🔔 নোটিফিকেশন", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            },
            text = {
                Text("এখন কোনো নতুন নোটিফিকেশন নেই।", fontSize = 13.sp)
            },
            confirmButton = {
                TextButton(onClick = { showBellDialog = false }) { Text("ঠিক আছে") }
            },
        )
    }

    Scaffold(
        floatingActionButton = {
            // v1.23.2: the shield inherited the big amber button's exact
            // job (owner: "shobuj gol dewa button i oi rokom kaj korbe") —
            // ONE press opens the Setup screen AND re-arms the chain (the
            // arm also clears any session halt, so the asks always
            // restart). It will NOT show anymore once all permissions are
            // given ("shob permission dile hide hoye jabe").
            //
            // v1.23.48 (F-38 REVERT — owner field report "Ei button diye
            // setup screen e jete parsi na kno? Abar kono permission
            // chasse na"): v1.23.47's long-press gate was the audit's
            // call, not the owner's — and it broke the owner's whole
            // setup flow TWICE over: the tap did nothing (the owner could
            // no longer reach the Setup screen), and because the tap no
            // longer called requestOwnerArm(), F-35's 10-minute arm
            // window never opened, so the permission chain stopped asking
            // entirely. The disguise trade-off is the SAME one the owner
            // accepted from v1.23.2: the button only exists while a
            // permission is still missing (it hides for good once
            // allCritical + onboardingDone), and the 7-tap title cadence
            // remains as the silent path. One tap = the owner's spec.
            if (!allPermissionsGranted) {
                Box(modifier = Modifier.padding(bottom = 60.dp, end = 2.dp)) {
                    SmallFloatingActionButton(
                        onClick = {
                            NativeChainSession.requestOwnerArm()
                            navController?.navigate(Routes.ONBOARDING) {
                                launchSingleTop = true
                            }
                        },
                        shape = CircleShape,
                        containerColor = Color(0xFFD32F2F),
                        contentColor = Color.White,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Security,
                            // v1.23.33 (audit L-37): everything around this
                            // icon is Bengali/religious — an English TalkBack
                            // label broke the disguise for screen-reader
                            // users.
                            contentDescription = "সেটিংস",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        },
        bottomBar = {
            if (kidNav.detailStack.isEmpty()) {
                IslamicBottomBar(
                    selectedTab = kidNav.selectedTab,
                    onTabSelected = { kidNav.selectTab(it) },
                )
            }
        },
        containerColor = Color(0xFFF6F8F7),
    ) { paddingValues ->
        val bottomPadding = if (kidNav.detailStack.isEmpty()) {
            paddingValues.calculateBottomPadding()
        } else {
            0.dp
        }

        // ---- detail stack (feature screens, full-screen with back) ----
        val detail = kidNav.detailStack.lastOrNull()
        if (detail != null) {
            when (detail) {
                KidDetail.QuranList -> QuranListScreen(
                    onOpenSurah = { kidNav.openSurah(it) },
                    onBack = { kidNav.pop() },
                )
                is KidDetail.QuranSurah -> QuranSurahScreen(
                    surahNumber = detail.surahNumber,
                    onBack = { kidNav.pop() },
                )
                KidDetail.Namaz -> NamazScreen(onBack = { kidNav.pop() })
                KidDetail.HadithList -> HadithScreen(onBack = { kidNav.pop() })
                KidDetail.Dhikr -> DhikrScreen(onBack = { kidNav.pop() })
                KidDetail.HijriCalendar -> HijriCalendarScreen(onBack = { kidNav.pop() })
                KidDetail.Qibla -> QiblaScreen(onBack = { kidNav.pop() })
                KidDetail.DuaList -> DuaScreen(onBack = { kidNav.pop() })
                KidDetail.SearchAll -> SearchScreen(
                    onOpenSurah = { kidNav.openSurah(it) },
                    onBack = { kidNav.pop() },
                )
                KidDetail.More -> MoreScreen(onBack = { kidNav.pop() })
            }
            return@Scaffold
        }

        // ---- root tabs ----
        when (kidNav.selectedTab) {
            0 -> HomeTabContent(
                bottomPadding = bottomPadding,
                onOpenSearch = { kidNav.push(KidDetail.SearchAll) },
                onBell = { showBellDialog = true },
                onCardClick = { idx ->
                    when (idx) {
                        0 -> kidNav.push(KidDetail.QuranList)
                        1 -> kidNav.push(KidDetail.Namaz)
                        2 -> kidNav.push(KidDetail.HadithList)
                        3 -> kidNav.push(KidDetail.Dhikr)
                        4 -> kidNav.push(KidDetail.HijriCalendar)
                        5 -> kidNav.push(KidDetail.Qibla)
                        6 -> kidNav.push(KidDetail.DuaList)
                        7 -> kidNav.push(KidDetail.More)
                    }
                },
                onMoreHadith = { kidNav.push(KidDetail.HadithList) },
            )
            1 -> QuranListScreen(onOpenSurah = { kidNav.openSurah(it) })
            2 -> NamazScreen()
            3 -> DhikrScreen()
            else -> ProfileScreen()
        }
    }
}

/** Home tab: hero header + live prayer card + feature grid + daily cards. */
@Composable
private fun HomeTabContent(
    bottomPadding: androidx.compose.ui.unit.Dp,
    onOpenSearch: () -> Unit,
    onBell: () -> Unit,
    onCardClick: (Int) -> Unit,
    onMoreHadith: () -> Unit,
) {
    // v1.23.57 (full audit I-4): day-rollover tick for the day-scoped
    // content (greeting / ayah / hadith) — they used to freeze at
    // composition time and refresh only on an unrelated recomposition.
    val dayOfYearTick by produceState(BengaliDigits.dayOfYear()) {
        while (true) {
            kotlinx.coroutines.delay(60_000L)
            val d = BengaliDigits.dayOfYear()
            if (d != value) value = d
        }
    }

    // ================= v1.22.33 OWNER TRIGGER (7-tap) =================
    // Seven quick taps on the "Islamic Life" title — a hidden way to
    // re-arm the permission chain (same as the shield FAB, but without
    // opening the Setup screen). Nothing reacts on
    // screen: no ripple, no toast, no counter — the chain simply re-runs
    // its missing steps while the owner holds the phone. The kid has no
    // reason to tap a static title seven times in three and a half
    // seconds.
    var titleTaps by remember { mutableIntStateOf(0) }
    var lastTitleTapAt by remember { mutableLongStateOf(0L) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = bottomPadding)
            .verticalScroll(rememberScrollState()),
    ) {
        // ================= 1. HERO HEADER SECTION =================
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(310.dp),
        ) {
            // Background artistic vector landscape
            MosqueSunsetHeaderArt(modifier = Modifier.fillMaxSize())

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                // Top Bar: Mosque badge + Title + Search/Bell Icons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.pointerInput(Unit) {
                            detectTapGestures {
                                val now = System.currentTimeMillis()
                                if (now - lastTitleTapAt > 3500L) titleTaps = 0
                                lastTitleTapAt = now
                                titleTaps += 1
                                if (titleTaps >= 7) {
                                    titleTaps = 0
                                    NativeChainSession.requestOwnerArm()
                                }
                            }
                        },
                    ) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(13.dp))
                                .background(Color(0xFF07382E))
                                .border(1.2.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(13.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Mosque,
                                contentDescription = "Mosque Logo",
                                tint = Color.White,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Islamic Life",
                                color = Color.White,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.3.sp,
                            )
                            Text(
                                text = "Closer to Allah",
                                color = Color(0xFFA6CFC1),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Normal,
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = onOpenSearch,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = "Search",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Box(contentAlignment = Alignment.TopEnd) {
                            IconButton(
                                onClick = onBell,
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Notifications,
                                    contentDescription = "Notifications",
                                    tint = Color.White,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .padding(top = 7.dp, end = 7.dp)
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFFF3B30))
                                    .border(1.5.dp, Color(0xFF093E32), CircleShape),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(20.dp))

                // Bengali Greeting
                Text(
                    text = "আসসালামু আলাইকুম",
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = todayGreeting(dayOfYearTick),
                    color = Color(0xFFC7E3D8),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Normal,
                )

                Spacer(Modifier.height(10.dp))

                // Decorative divider (──◇──)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.width(90.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(1.dp)
                            .background(Color.White.copy(alpha = 0.45f)),
                    )
                    Spacer(Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .background(Color.White.copy(alpha = 0.7f), CircleShape),
                    )
                    Spacer(Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(1.dp)
                            .background(Color.White.copy(alpha = 0.45f)),
                    )
                }
            }

            // ================= 2. LIVE PRAYER TIMES CARD =================
            FloatingPrayerTimesCard(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 16.dp)
                    .offset(y = 20.dp),
            )
        }

        Spacer(Modifier.height(34.dp))

        // (v1.23.2: the big amber RUN AUTOMATIC SETUP button that lived
        // here is REMOVED — the red shield FAB inherited its job, so the
        // feature grid now starts right under the prayer card.)

        // ================= 3. EIGHT FEATURE CARDS GRID =================
        FeatureGridSection(onCardClick = onCardClick)

        Spacer(Modifier.height(14.dp))

        // ================= 4. DAILY AYAT CARD =================
        DailyAyatCard(
            ayah = todayAyah(dayOfYearTick),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        )

        Spacer(Modifier.height(14.dp))

        // ================= 5. DAILY HADITH CARD =================
        DailyHadithCard(
            hadith = todayHadith(dayOfYearTick),
            onMore = onMoreHadith,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        )

        Spacer(Modifier.height(24.dp))
    }
}

// ---------------------------------------------------------------------------
// Live prayer-times card
// ---------------------------------------------------------------------------

private data class PrayerEntryUi(
    val name: String,
    val hour: Double?,
    val checked: Boolean,
    val isNext: Boolean,
)

private data class PrayerCardUi(
    val locationLabel: String,
    val entries: List<PrayerEntryUi>,
)

@Composable
private fun FloatingPrayerTimesCard(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // v1.23.33 (audit M-32): a MINUTE ticker owns the day — the "আজ" key,
    // the prayer computation and the next-prayer highlight used to freeze
    // at the first composition and showed YESTERDAY's times all day after
    // a midnight crossing. Recomputed on every day change (and the next
    // highlight every minute).
    var todayKey by remember { mutableStateOf(IslamicPrefs.todayKey()) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(60_000L)
            val k = IslamicPrefs.todayKey()
            if (k != todayKey) todayKey = k
        }
    }
    val dateKey = todayKey
    val checks by IslamicPrefs.prayerChecksFlow(context, dateKey)
        .collectAsState(initial = emptySet())

    var ui by remember { mutableStateOf<PrayerCardUi?>(null) }

    // Compute today's times once per DAY key (passive location read;
    // Dhaka fallback makes this work even with no fix at all).
    LaunchedEffect(dateKey) {
        withContext(Dispatchers.IO) {
            val coords = KidLocationSource.resolve(context)
            val zone = ZoneId.systemDefault()
            val now = LocalDateTime.now(zone)
            val tz = zone.rules.getOffset(now.atZone(zone).toInstant()).totalSeconds / 3600.0
            val t = PrayerTimesCalculator.calculate(
                now.year, now.monthValue, now.dayOfMonth, coords.lat, coords.lon, tz,
            )
            val hours = listOf(t.fajr, t.dhuhr, t.asr, t.maghrib, t.isha)
            val names = listOf("ফজর", "যোহর", "আসর", "মাগরিব", "এশা")
            val nowHour = now.hour + now.minute / 60.0
            val nextIdx = hours.indexOfFirst { it != null && it > nowHour }
                .let { if (it >= 0) it else 0 } // after Isha -> tomorrow's Fajr
            ui = PrayerCardUi(
                locationLabel = KidLocationSource.regionLabelBn(coords.lat, coords.lon),
                entries = names.mapIndexed { i, n ->
                    PrayerEntryUi(n, hours[i], checks.contains(n), i == nextIdx)
                },
            )
        }
    }

    // Keep checkmarks + the next-prayer highlight live without recomputing
    // the astronomy (v1.23.33, audit M-32): a minute counter keys the map.
    val minuteTick by produceState(0L) {
        while (true) {
            kotlinx.coroutines.delay(60_000L)
            value = System.currentTimeMillis()
        }
    }
    val current = ui
    if (current != null) {
        // minuteTick keeps this recomposing every 60 s (the read below is
        // the recomposition dependency).
        val tickGate = minuteTick >= 0L
        val nowHourTick = java.util.Calendar.getInstance()
            .get(java.util.Calendar.HOUR_OF_DAY) +
            java.util.Calendar.getInstance().get(java.util.Calendar.MINUTE) / 60.0
        // v1.23.57 (full audit I-2): roll to TOMORROW'S FAJR after Isha —
        // the M-32 computation above (.let { if (it >= 0) it else 0 }) was
        // dead code here: with no prayer left today, NO column carried the
        // green highlight from Isha until midnight. Same fallback, index 0.
        val nextIdx = current.entries.indexOfFirst { it.hour != null && it.hour > nowHourTick }
            .let { if (it >= 0) it else 0 }
        val entries = current.entries.mapIndexed { i, e ->
            e.copy(
                checked = checks.contains(e.name),
                isNext = if (tickGate) (i == nextIdx) else e.isNext,
            )
        }
        PrayerTimesCardContent(
            locationLabel = current.locationLabel,
            entries = entries,
            onToggle = { name ->
                scope.launch { IslamicPrefs.togglePrayerCheck(context, dateKey, name) }
            },
            modifier = modifier,
        )
    } else {
        // Placeholder keeps the layout height while computing.
        PrayerTimesCardContent(
            locationLabel = "অবস্থান নির্ণয় হচ্ছে…",
            entries = listOf("ফজর", "যোহর", "আসর", "মাগরিব", "এশা").map {
                PrayerEntryUi(it, null, false, false)
            },
            onToggle = {},
            modifier = modifier,
        )
    }
}

@Composable
private fun PrayerTimesCardContent(
    locationLabel: String,
    entries: List<PrayerEntryUi>,
    onToggle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .shadow(elevation = 10.dp, shape = RoundedCornerShape(20.dp), spotColor = Color(0x33000000)),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF07382E)),
    ) {
        // v1.22.29: two stacked rows instead of one squeezed row — the five
        // prayer columns used to share whatever width was left NEXT TO the
        // mosque icon + title + location block, which on narrow screens left
        // ~15dp per column (text wrapped letter-by-letter, এশা fell off the
        // card). Now the header takes the full width and the prayer columns
        // split the full card width evenly.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            // ---- header: mosque icon + title + location ----
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Color(0xFF0E5243)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Mosque,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "আজকের নামাজের সময়",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "📍 $locationLabel",
                        color = Color(0xFF86D5B8),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.height(9.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Color.White.copy(alpha = 0.14f)),
            )
            Spacer(Modifier.height(7.dp))

            // ---- five prayer columns, evenly splitting the full width ----
            Row(modifier = Modifier.fillMaxWidth()) {
                entries.forEach { e ->
                    PrayerColumn(
                        name = e.name,
                        time = BengaliDigits.formatTime12(e.hour),
                        isChecked = e.checked,
                        isNext = e.isNext,
                        onClick = { onToggle(e.name) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun PrayerColumn(
    name: String,
    time: String,
    isChecked: Boolean,
    isNext: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
    ) {
        Text(
            text = name,
            color = if (isNext) Color(0xFF22C55E) else Color(0xFFA1D1BF),
            fontSize = 10.5.sp,
            fontWeight = if (isNext) FontWeight.Bold else FontWeight.Normal,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = time,
            color = Color.White,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
        )
        if (isChecked) {
            Spacer(Modifier.height(3.dp))
            Box(
                modifier = Modifier
                    .size(13.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF22C55E)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(9.dp),
                )
            }
        } else {
            Spacer(Modifier.height(16.dp)) // Equalize height with checkmark
        }
    }
}
