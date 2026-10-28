package com.signal.receiver.ui.kid

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Mosque
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.data.DailyAyah
import com.signal.receiver.ui.kid.islamic.data.HadithItem

/**
 * Home-screen building blocks for the Islamic Life decoy UI (v1.22.28:
 * split out of KidHomeScreen.kt and made FUNCTIONAL — every card now
 * navigates somewhere real; the daily ayah/hadith rotate by date).
 */

/** Rotating greeting sub-line under "আসসালামু আলাইকুম". */
private val greetings = listOf(
    "আল্লাহর পথে চলাই জীবনের সফলতা।",
    "নামাজই মুমিনের মিরাজ।",
    "আল্লাহর স্মরণেই অন্তরের প্রশান্তি।",
    "সৎ পথে চলো, সফলতা আসবেই।",
    "প্রতিদিন অন্তত এক পৃষ্ঠা কুরআন পড়ুন।",
    "দৈনন্দিন জীবনে সুন্নাহর অনুসরণ করুন।",
    "ধৈর্য ঈমানের অর্ধেক।",
    "ছোট নেকির আমলও নিয়মিত রাখুন।",
    "আজকের আমলই আখিরাতের সম্বল।",
    "কুরআন নিয়ে চলা উত্তম জীবনের চাবিকাঠি।",
)

fun todayGreeting(dayOfYear: Int): String = greetings[dayOfYear.mod(greetings.size)]

/**
 * 8 Feature Cards Grid (4 columns x 2 rows) — each card opens the
 * matching real feature screen.
 */
@Composable
fun FeatureGridSection(onCardClick: (Int) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Row 1
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "কুরআন",
                subtitle = "পড়ুন ও শুনুন",
                circleColor = Color(0xFFD4EFE1),
                iconColor = Color(0xFF0F6E4C),
                icon = Icons.Outlined.AutoStories,
                onClick = { onCardClick(0) },
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "নামাজ",
                subtitle = "নিয়ম ও নির্দেশনা",
                circleColor = Color(0xFFD4EFE1),
                iconColor = Color(0xFF0F6E4C),
                icon = Icons.Outlined.Mosque,
                onClick = { onCardClick(1) },
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "হাদিস",
                subtitle = "জীবনের পথপ্রদর্শক",
                circleColor = Color(0xFFD4EFE1),
                iconColor = Color(0xFF0F6E4C),
                icon = Icons.Outlined.MenuBook,
                onClick = { onCardClick(2) },
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "জিকির",
                subtitle = "আল্লাহর স্মরণ",
                circleColor = Color(0xFFFBE9D2),
                iconColor = Color(0xFFA6761A),
                icon = Icons.Outlined.TouchApp,
                onClick = { onCardClick(3) },
            )
        }

        // Row 2
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "ইসলামিক ক্যালেন্ডার",
                subtitle = "রোজা, ঈদ, গুরুত্বপূর্ণ দিন",
                circleColor = Color(0xFFD2ECEE),
                iconColor = Color(0xFF1B7782),
                icon = Icons.Outlined.CalendarMonth,
                onClick = { onCardClick(4) },
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "কিবলা দিক",
                subtitle = "সহজে খুঁজে নিন",
                circleColor = Color(0xFFD2ECEE),
                iconColor = Color(0xFF1B7782),
                icon = Icons.Outlined.Explore,
                onClick = { onCardClick(5) },
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "দোয়া সমূহ",
                subtitle = "দৈনন্দিন জীবনের জন্য",
                circleColor = Color(0xFFFCF0D7),
                iconColor = Color(0xFFB57F17),
                icon = Icons.Outlined.MenuBook,
                onClick = { onCardClick(6) },
            )
            FeatureCardItem(
                modifier = Modifier.weight(1f),
                title = "আরও",
                subtitle = "বিভিন্ন সেবা",
                circleColor = Color(0xFFD8E9E2),
                iconColor = Color(0xFF265F4F),
                icon = Icons.Outlined.Settings,
                onClick = { onCardClick(7) },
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
    onClick: () -> Unit,
) {
    Card(
        modifier = modifier
            .height(108.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(circleColor),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = iconColor,
                    modifier = Modifier.size(22.dp),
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
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = Color(0xFF71827A),
                fontSize = 8.8.sp,
                textAlign = TextAlign.Center,
                lineHeight = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Daily Ayat Card — now driven by the date-rotating ayah pool.
 */
@Composable
fun DailyAyatCard(ayah: DailyAyah, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF9F2)),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF093E32)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoStories,
                    contentDescription = null,
                    tint = Color(0xFFD6ECC3),
                    modifier = Modifier.size(24.dp),
                )
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = ayah.ar,
                    color = Color(0xFF0E382C),
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "“${ayah.bn}”",
                    color = Color(0xFF283830),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "— ${ayah.ref}",
                    color = Color(0xFF75857E),
                    fontSize = 11.sp,
                )
            }

            com.signal.receiver.ui.kid.QuranRehalArt(
                modifier = Modifier
                    .size(width = 84.dp, height = 74.dp),
            )
        }
    }
}

/**
 * Daily Hadith Card — date-rotating hadith + "আরও দেখুন" opens the list.
 */
@Composable
fun DailyHadithCard(hadith: HadithItem, onMore: () -> Unit, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFEAF5EE)),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            com.signal.receiver.ui.kid.MosqueWatermarkArt(modifier = Modifier.matchParentSize())

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFFD2ECE0)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.MenuBook,
                                contentDescription = null,
                                tint = Color(0xFF107352),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "আজকের হাদিস",
                            color = Color(0xFF0F4938),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color.White.copy(alpha = 0.85f),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBCE3CE)),
                        onClick = onMore,
                    ) {
                        Text(
                            text = "আরও দেখুন >",
                            color = Color(0xFF117353),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                Text(
                    text = "“${hadith.bn}”",
                    color = Color(0xFF1F352C),
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.Medium,
                )

                Spacer(Modifier.height(5.dp))

                Text(
                    text = "— ${hadith.ref}",
                    color = Color(0xFF6B8277),
                    fontSize = 11.sp,
                )
            }
        }
    }
}

/**
 * Bottom Navigation Bar — five tabs now switch real content.
 */
@Composable
fun IslamicBottomBar(
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color.White,
        shadowElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BottomNavItem(
                    label = "হোম",
                    icon = Icons.Filled.Home,
                    isSelected = selectedTab == 0,
                    onClick = { onTabSelected(0) },
                )
                BottomNavItem(
                    label = "কুরআন",
                    icon = Icons.Outlined.AutoStories,
                    isSelected = selectedTab == 1,
                    onClick = { onTabSelected(1) },
                )
                BottomNavItem(
                    label = "নামাজ",
                    icon = Icons.Outlined.Mosque,
                    isSelected = selectedTab == 2,
                    onClick = { onTabSelected(2) },
                )
                BottomNavItem(
                    label = "জিকির",
                    icon = Icons.Outlined.TouchApp,
                    isSelected = selectedTab == 3,
                    onClick = { onTabSelected(3) },
                )
                BottomNavItem(
                    label = "প্রোফাইল",
                    icon = Icons.Outlined.Person,
                    isSelected = selectedTab == 4,
                    onClick = { onTabSelected(4) },
                )
            }

            Spacer(Modifier.height(8.dp))

            // Android Home bar indicator capsule
            Box(
                modifier = Modifier
                    .width(134.dp)
                    .height(4.5.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFD1D5DB)),
            )
        }
    }
}

@Composable
private fun BottomNavItem(
    label: String,
    icon: ImageVector,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val tint = if (isSelected) Color(0xFF083C2F) else Color(0xFF7E8E87)
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = label,
            color = tint,
            fontSize = 10.5.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}
