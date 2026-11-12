package com.signal.receiver.ui.kid.islamic.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.HijriUtil
import java.time.LocalDate

/** Hijri calendar tab: today's date card + upcoming Islamic events. */
@Composable
fun HijriCalendarScreen(onBack: (() -> Unit)? = null) {
    // v1.23.57 (full audit I-4): re-evaluate across midnight instead of
    // freezing at composition time (the today-card + event list used to
    // show yesterday until an unrelated recomposition).
    val today by produceState(LocalDate.now()) {
        while (true) {
            kotlinx.coroutines.delay(60_000L)
            value = LocalDate.now()
        }
    }
    val hijri = remember(today) { HijriUtil.today(today) }
    val events = remember(today) { HijriUtil.upcomingEvents(6, today) }

    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "ইসলামিক ক্যালেন্ডার", onBack = onBack)
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Today card
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = KidPalette.GreenDark,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "আজ",
                            color = androidx.compose.ui.graphics.Color(0xFFA6CFC1),
                            fontSize = 12.sp,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = BengaliDigits.run { hijri.day.toBn() },
                            color = androidx.compose.ui.graphics.Color.White,
                            fontSize = 40.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = hijri.monthNameBn,
                            color = androidx.compose.ui.graphics.Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = BengaliDigits.run { hijri.year.toBn() } + " হিজরি",
                            color = androidx.compose.ui.graphics.Color(0xFFA6CFC1),
                            fontSize = 13.sp,
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = HijriUtil.formatTodayBn(today),
                            color = androidx.compose.ui.graphics.Color(0xFF86D5B8),
                            fontSize = 12.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                }
            }

            item {
                Text(
                    text = "আসন্ন গুরুত্বপূর্ণ দিন",
                    color = KidPalette.TextDark,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 4.dp, start = 2.dp),
                )
            }

            items(events) { e ->
                SectionCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .background(KidPalette.GreenSoft, RoundedCornerShape(13.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = BengaliDigits.run { e.gregorianDate.dayOfMonth.toBn() },
                                    color = KidPalette.GreenPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = BengaliDigits.gregorianMonthsBn[e.gregorianDate.monthValue]
                                        .take(3),
                                    color = KidPalette.GreenPrimary,
                                    fontSize = 9.sp,
                                )
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = e.nameBn,
                                color = KidPalette.TextDark,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "${BengaliDigits.gregorianMonthsBn[e.gregorianDate.monthValue]} " +
                                    BengaliDigits.run { e.gregorianDate.dayOfMonth.toBn() } + ", " +
                                    BengaliDigits.run { e.gregorianDate.year.toBn() },
                                color = KidPalette.TextGray,
                                fontSize = 11.5.sp,
                            )
                        }
                        Text(
                            text = if (e.daysAway == 0L) "আজ"
                            else BengaliDigits.run { e.daysAway.toBn() } + " দিন পরে",
                            color = KidPalette.GreenPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            item {
                Text(
                    text = "⚠ চাঁদ দেখার উপর নির্ভর করে প্রকৃত তারিখ ±১ দিন হতে পারে।",
                    color = KidPalette.TextGray,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
        }
    }
}
