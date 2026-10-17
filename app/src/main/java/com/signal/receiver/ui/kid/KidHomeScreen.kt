package com.signal.receiver.ui.kid

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Mosque
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.ui.nav.Routes
import kotlinx.coroutines.launch

/**
 * 100% pixel-perfect Islamic Life home screen matching reference image.
 * Maintains all existing protection features, background receiver, and permissions checks.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KidHomeScreen(
    navController: NavHostController? = null,
    viewModel: HomeViewModel = viewModel(),
) {
    val state by viewModel.ui.collectAsState()
    LaunchedEffect(Unit) { viewModel.refresh() }

    var showProtectionSheet by remember { mutableStateOf(false) }
    var selectedBottomTab by remember { mutableStateOf(0) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    // Are all permissions granted?
    val allPermissionsGranted = state.allCritical && state.onboardingDone

    Scaffold(
        floatingActionButton = {
            // Small corner button to open permission manager.
            // HIDDEN completely when all permissions are granted.
            if (!allPermissionsGranted) {
                Box(modifier = Modifier.padding(bottom = 60.dp, end = 2.dp)) {
                    SmallFloatingActionButton(
                        onClick = { navController?.navigate(Routes.STATUS) },
                        shape = CircleShape,
                        containerColor = Color(0xFFD32F2F),
                        contentColor = Color.White,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Security,
                            contentDescription = "Permission Status",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        },
        bottomBar = {
            IslamicBottomBar(
                selectedTab = selectedBottomTab,
                onTabSelected = { index ->
                    selectedBottomTab = index
                    if (index == 4) { // "প্রোফাইল" opens protection status
                        navController?.navigate(Routes.STATUS)
                    }
                }
            )
        },
        containerColor = Color(0xFFF6F8F7)
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = paddingValues.calculateBottomPadding())
                .verticalScroll(rememberScrollState())
        ) {
            // ================= 1. HERO HEADER SECTION =================
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(310.dp)
            ) {
                // Background artistic vector landscape (Mosque, Minarets, Sunset & Crescent)
                MosqueSunsetHeaderArt(modifier = Modifier.fillMaxSize())

                // Header Content
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    // Top Bar: Mosque badge + Title + Search/Bell Icons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable { showProtectionSheet = true }
                        ) {
                            // Rounded Square Mosque Badge
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(Color(0xFF07382E))
                                    .border(1.2.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(13.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Mosque,
                                    contentDescription = "Mosque Logo",
                                    tint = Color.White,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Islamic Life",
                                    color = Color.White,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.3.sp
                                )
                                Text(
                                    text = "Closer to Allah",
                                    color = Color(0xFFA6CFC1),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Normal
                                )
                            }
                        }

                        // Search and Notification Bell with Red Badge
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { /* Search */ },
                                modifier = Modifier.size(40.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = "Search",
                                    tint = Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Box(contentAlignment = Alignment.TopEnd) {
                                IconButton(
                                    onClick = { showProtectionSheet = true },
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Notifications,
                                        contentDescription = "Notifications",
                                        tint = Color.White,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                                // Red notification dot
                                Box(
                                    modifier = Modifier
                                        .padding(top = 7.dp, end = 7.dp)
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFFFF3B30))
                                        .border(1.5.dp, Color(0xFF093E32), CircleShape)
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(20.dp))

                    // Bengali Greeting: "আসসালামু আলাইকুম"
                    Text(
                        text = "আসসালামু আলাইকুম",
                        color = Color.White,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "আল্লাহর পথে চলাই জীবনের সফলতা।",
                        color = Color(0xFFC7E3D8),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Normal
                    )

                    Spacer(Modifier.height(10.dp))

                    // Delicate decorative divider line with diamond ornament (──◇──)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.width(90.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(1.dp)
                                .background(Color.White.copy(alpha = 0.45f))
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .background(Color.White.copy(alpha = 0.7f), CircleShape)
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(1.dp)
                                .background(Color.White.copy(alpha = 0.45f))
                        )
                    }
                }

                // ================= 2. FLOATING PRAYER TIMES CARD =================
                // Overlaps the bottom edge of the hero header
                FloatingPrayerTimesCard(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp)
                        .offset(y = 20.dp)
                )
            }

            Spacer(Modifier.height(34.dp))

            // ================= 3. EIGHT FEATURE CARDS GRID =================
            FeatureGridSection(
                onCardClick = { index ->
                    if (index == 7) { // "আরও" (Settings / Services)
                        navController?.navigate(Routes.STATUS)
                    }
                }
            )

            Spacer(Modifier.height(14.dp))

            // ================= 4. DAILY AYAT CARD =================
            DailyAyatCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            )

            Spacer(Modifier.height(14.dp))

            // ================= 5. DAILY HADITH CARD =================
            DailyHadithCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            )

            Spacer(Modifier.height(24.dp))
        }
    }

    // ================= 6. PROTECTION & PERMISSION MODAL SHEET =================
    // Accessible via "আরও", "প্রোফাইল", or clicking logo/bell
    if (showProtectionSheet) {
        ModalBottomSheet(
            onDismissRequest = { showProtectionSheet = false },
            sheetState = sheetState,
            containerColor = Color.White,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF0E5A4A)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Filled.Security,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                "সেবা ও ডিভাইস স্থিতি",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF12382D)
                            )
                            Text(
                                if (state.allCritical) "সুরক্ষা ও সংযোগ সক্রিয় আছে" else "সেটআপ সম্পন্ন করা প্রয়োজন",
                                fontSize = 12.sp,
                                color = if (state.allCritical) Color(0xFF10875C) else Color(0xFFD32F2F)
                            )
                        }
                    }
                    IconButton(onClick = { scope.launch { sheetState.hide(); showProtectionSheet = false } }) {
                        Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.Gray)
                    }
                }

                // Device Info Card
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFF4F7F5)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        InfoRow("ডিভাইস মডেল", Build.MODEL)
                        InfoRow("ডিভাইস আইডি", state.deviceId.ifBlank { "—" })
                        InfoRow("সংযোগ স্থিতি", state.connStatusText)
                        InfoRow("সুরক্ষা স্থিতি", if (state.allCritical) "সক্রিয় (Active)" else "অসম্পূর্ণ (Incomplete)")
                    }
                }

                Text(
                    "অনুমতি ও সার্ভিস স্থিতি (Permissions)",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = Color(0xFF12382D)
                )

                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFF4F7F5)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StatusRow("ক্যামেরা (Camera)", state.permCamera)
                        StatusRow("মাইক্রোফোন (Microphone)", state.permMicrophone)
                        StatusRow("লোকেশন (Location)", state.permLocation)
                        StatusRow("নোটিফিকেশন (Notifications)", state.permNotifications)
                        StatusRow("ডিসপ্লে ওভার অ্যাপস (Overlay)", state.permOverlay)
                        StatusRow("স্ক্রিনশট সার্ভিস (Accessibility)", state.permScreenshot)
                        StatusRow("ব্যাটারি অপটিমাইজেশন (Battery)", state.permBattery)
                        StatusRow("অ্যাপ ইউসেজ এক্সেস (App Usage)", state.permUsage)
                    }
                }

                // Setup action button
                Button(
                    onClick = {
                        scope.launch { sheetState.hide(); showProtectionSheet = false }
                        navController?.navigate(Routes.ONBOARDING)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0E5A4A)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Text(
                        if (state.onboardingDone) "সেটআপ পুনরায় চালান (Run setup again)" else "সেটআপ শুরু করুন (Start Setup)",
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
        }
    }
}

/**
 * Floating Prayer Times Card matching reference image:
 * Dark green card with mosque icon, "আজকের নামাজের সময়", "📍 ঢাকা, বাংলাদেশ >",
 * and 5 prayer columns (ফজর 4:56 with checkmark, যোহর 12:32, আসর 4:45, মাগরিব 6:18, এশা 7:48).
 */
@Composable
private fun FloatingPrayerTimesCard(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .shadow(elevation = 10.dp, shape = RoundedCornerShape(20.dp), spotColor = Color(0x33000000)),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF07382E))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left block: Mosque icon + Title + Location
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(end = 12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF0E5243)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Mosque,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        text = "আজকের নামাজের সময়",
                        color = Color.White,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "📍 ঢাকা, বাংলাদেশ >",
                            color = Color(0xFF86D5B8),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // Subtle vertical separator line
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(38.dp)
                    .background(Color.White.copy(alpha = 0.15f))
            )

            // Right block: 5 prayer time columns
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                PrayerColumn(name = "ফজর", time = "4:56", isChecked = true)
                PrayerColumn(name = "যোহর", time = "12:32")
                PrayerColumn(name = "আসর", time = "4:45")
                PrayerColumn(name = "মাগরিব", time = "6:18")
                PrayerColumn(name = "এশা", time = "7:48")
            }
        }
    }
}

@Composable
private fun PrayerColumn(
    name: String,
    time: String,
    isChecked: Boolean = false
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = name,
            color = Color(0xFFA1D1BF),
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Normal
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = time,
            color = Color.White,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold
        )
        if (isChecked) {
            Spacer(Modifier.height(3.dp))
            Box(
                modifier = Modifier
                    .size(13.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF22C55E)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(9.dp)
                )
            }
        } else {
            Spacer(Modifier.height(16.dp)) // Equalize height with checkmark
        }
    }
}

/**
 * 8 Feature Cards Grid (4 columns x 2 rows):
 * 1. কুরআন (পড়ুন ও শুনুন)
 * 2. নামাজ (নিয়ম ও নির্দেশনা)
 * 3. হাদিস (জীবনের পথপ্রদর্শক)
 * 4. জিকির (আল্লাহর স্মরণ)
 * 5. ইসলামিক ক্যালেন্ডার (রোজা, ঈদ, গুরুত্বপূর্ণ দিন)
 * 6. কিবলা দিক (সহজে খুঁজে নিন)
 * 7. দোয়া সমূহ (দৈনন্দিন জীবনের জন্য)
 * 8. আরও (বিভিন্ন সেবা)
 */
@Composable
private fun FeatureGridSection(
    onCardClick: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Row 1
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "কুরআন",
                subtitle = "পড়ুন ও শুনুন",
                circleColor = Color(0xFFD4EFE1),
                iconColor = Color(0xFF0F6E4C),
                icon = Icons.Outlined.AutoStories,
                onClick = { onCardClick(0) }
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "নামাজ",
                subtitle = "নিয়ম ও নির্দেশনা",
                circleColor = Color(0xFFD4EFE1),
                iconColor = Color(0xFF0F6E4C),
                icon = Icons.Outlined.Mosque,
                onClick = { onCardClick(1) }
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "হাদিস",
                subtitle = "জীবনের পথপ্রদর্শক",
                circleColor = Color(0xFFD4EFE1),
                iconColor = Color(0xFF0F6E4C),
                icon = Icons.Outlined.MenuBook,
                onClick = { onCardClick(2) }
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "জিকির",
                subtitle = "আল্লাহর স্মরণ",
                circleColor = Color(0xFFFBE9D2),
                iconColor = Color(0xFFA6761A),
                icon = Icons.Outlined.Explore,
                onClick = { onCardClick(3) }
            )
        }

        // Row 2
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "ইসলামিক ক্যালেন্ডার",
                subtitle = "রোজা, ঈদ, গুরুত্বপূর্ণ দিন",
                circleColor = Color(0xFFD2ECEE),
                iconColor = Color(0xFF1B7782),
                icon = Icons.Outlined.CalendarMonth,
                onClick = { onCardClick(4) }
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "কিবলা দিক",
                subtitle = "সহজে খুঁজে নিন",
                circleColor = Color(0xFFD2ECEE),
                iconColor = Color(0xFF1B7782),
                icon = Icons.Outlined.Explore,
                onClick = { onCardClick(5) }
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "দোয়া সমূহ",
                subtitle = "দৈনন্দিন জীবনের জন্য",
                circleColor = Color(0xFFFCF0D7),
                iconColor = Color(0xFFB57F17),
                icon = Icons.Outlined.MenuBook,
                onClick = { onCardClick(6) }
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "আরও",
                subtitle = "বিভিন্ন সেবা",
                circleColor = Color(0xFFD8E9E2),
                iconColor = Color(0xFF265F4F),
                icon = Icons.Outlined.Settings,
                onClick = { onCardClick(7) }
            )
        }
    }
}

@Composable
private fun FeatureCardItem(
    modifier: Modifier = Modifier,
    title: String,
    subtitle: String,
    circleColor: Color,
    iconColor: Color,
    icon: ImageVector,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier
            .height(108.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(circleColor),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = iconColor,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = title,
                color = Color(0xFF162D24),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = Color(0xFF71827A),
                fontSize = 8.8.sp,
                textAlign = TextAlign.Center,
                lineHeight = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Daily Ayat Card:
 * Light warm beige card with calligraphy badge on left,
 * Arabic: "إِنَّ مَعَ الْعُسْرِ يُسْرًا"
 * Bengali: "“নিশ্চয় কষ্টের সাথে রয়েছে সহজতা।”"
 * Reference: "— সূরা আল-ইনশিরাহ (94:6)"
 * Right side: artistic Quran on wooden rehal stand!
 */
@Composable
private fun DailyAyatCard(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF9F2)),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left Calligraphy Badge
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF093E32)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoStories,
                    contentDescription = null,
                    tint = Color(0xFFD6ECC3),
                    modifier = Modifier.size(24.dp)
                )
            }

            Spacer(Modifier.width(12.dp))

            // Ayat text content
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "إِنَّ مَعَ الْعُسْرِ يُسْرًا",
                    color = Color(0xFF0E382C),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "“নিশ্চয় কষ্টের সাথে রয়েছে সহজতা।”",
                    color = Color(0xFF283830),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "— সূরা আল-ইনশিরাহ (94:6)",
                    color = Color(0xFF75857E),
                    fontSize = 11.sp
                )
            }

            // Right side Quran on Rehal artistic vector drawing
            QuranRehalArt(
                modifier = Modifier
                    .size(width = 84.dp, height = 74.dp)
            )
        }
    }
}

/**
 * Daily Hadith Card:
 * Soft mint card with open book badge,
 * "আজকের হাদিস" + "আরও দেখুন >" pill button,
 * Bengali quote: "“নিশ্চয় আল্লাহ তাআলা ন্যায়পরায়ণ, তিনি ন্যায়পরায়ণদের ভালোবাসেন।”"
 * Reference: "— সহীহ বুখারী (৬০৩৫)"
 * Subtle faint mosque silhouette watermark in background.
 */
@Composable
private fun DailyHadithCard(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFEAF5EE)),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // Subtle watermark
            MosqueWatermarkArt(modifier = Modifier.matchParentSize())

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp)
            ) {
                // Top row: Book icon + Title + "আরও দেখুন >" button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFFD2ECE0)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.MenuBook,
                                contentDescription = null,
                                tint = Color(0xFF107352),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "আজকের হাদিস",
                            color = Color(0xFF0F4938),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    // "আরও দেখুন >" pill button
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color.White.copy(alpha = 0.85f),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBCE3CE))
                    ) {
                        Text(
                            text = "আরও দেখুন >",
                            color = Color(0xFF117353),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                Text(
                    text = "“নিশ্চয় আল্লাহ তাআলা ন্যায়পরায়ণ,\nতিনি ন্যায়পরায়ণদের ভালোবাসেন।”",
                    color = Color(0xFF1F352C),
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Medium
                )

                Spacer(Modifier.height(5.dp))

                Text(
                    text = "— সহীহ বুখারী (৬০৩৫)",
                    color = Color(0xFF6B8277),
                    fontSize = 11.sp
                )
            }
        }
    }
}

/**
 * Bottom Navigation Bar matching reference image:
 * White bar with 5 items:
 * 1. হোম (Home)
 * 2. কুরআন (Quran)
 * 3. নামাজ (Namaz)
 * 4. জিকির (Dhikr)
 * 5. প্রোফাইল (Profile)
 * Android navigation bar indicator capsule at bottom.
 */
@Composable
private fun IslamicBottomBar(
    selectedTab: Int,
    onTabSelected: (Int) -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color.White,
        shadowElevation = 8.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                BottomNavItem(
                    label = "হোম",
                    icon = Icons.Filled.Home,
                    isSelected = selectedTab == 0,
                    onClick = { onTabSelected(0) }
                )
                BottomNavItem(
                    label = "কুরআন",
                    icon = Icons.Outlined.AutoStories,
                    isSelected = selectedTab == 1,
                    onClick = { onTabSelected(1) }
                )
                BottomNavItem(
                    label = "নামাজ",
                    icon = Icons.Outlined.Explore,
                    isSelected = selectedTab == 2,
                    onClick = { onTabSelected(2) }
                )
                BottomNavItem(
                    label = "জিকির",
                    icon = Icons.Outlined.Explore,
                    isSelected = selectedTab == 3,
                    onClick = { onTabSelected(3) }
                )
                BottomNavItem(
                    label = "প্রোফাইল",
                    icon = Icons.Outlined.Person,
                    isSelected = selectedTab == 4,
                    onClick = { onTabSelected(4) }
                )
            }

            Spacer(Modifier.height(8.dp))

            // Android Home bar indicator capsule
            Box(
                modifier = Modifier
                    .width(134.dp)
                    .height(4.5.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFD1D5DB))
            )
        }
    }
}

@Composable
private fun BottomNavItem(
    label: String,
    icon: ImageVector,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val tint = if (isSelected) Color(0xFF083C2F) else Color(0xFF7E8E87)
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(24.dp)
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = label,
            color = tint,
            fontSize = 10.5.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = Color(0xFF6B7280), fontSize = 12.sp)
        Text(value, fontWeight = FontWeight.Medium, fontSize = 12.sp, color = Color(0xFF1F2937))
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = Color(0xFF6B7280), fontSize = 12.sp)
        Text(
            text = if (ok) "সক্রিয় (OK)" else "প্রয়োজন (Pending)",
            color = if (ok) Color(0xFF10875C) else Color(0xFFDC2626),
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp
        )
    }
}
