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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.ui.kid.islamic.BengaliDigits
import com.signal.receiver.ui.kid.islamic.data.duaCategories

/** Dua tab: category chips + dua cards (Arabic + Bengali + source). */
@Composable
fun DuaScreen(onBack: (() -> Unit)? = null) {
    // Round 2 fix (kidui#5): chosen category + expanded dua were bare
    // remember — a rotation reset the screen to category 0 and collapsed
    // the open dua mid-read. Saveable; nothing else changes.
    var selectedCat by rememberSaveable { mutableIntStateOf(0) }
    var expandedDua by rememberSaveable { mutableStateOf<Int?>(null) }
    val category = duaCategories[selectedCat]

    Column(modifier = Modifier.fillMaxSize()) {
        KidTopBar(title = "দোয়া সমূহ — দৈনন্দিন জীবনের জন্য", onBack = onBack)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(KidPalette.BgLight)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            androidx.compose.foundation.lazy.LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(duaCategories.size) { i ->
                    PillChip(
                        text = duaCategories[i].titleBn,
                        selected = i == selectedCat,
                        onClick = {
                            selectedCat = i
                            expandedDua = null
                        },
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(KidPalette.BgLight),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(category.duas.withIndex().toList()) { (index, dua) ->
                val expanded = expandedDua == index
                SectionCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expandedDua = if (expanded) null else index },
                    ) {
                        Text(
                            text = "${category.icon}  ${category.titleBn}",
                            color = KidPalette.GreenPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = dua.ar,
                            color = KidPalette.TextDark,
                            fontSize = 19.sp,
                            lineHeight = 33.sp,
                            textAlign = TextAlign.Right,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = dua.bn,
                            color = KidPalette.TextDark.copy(alpha = 0.8f),
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                        if (expanded) {
                            Spacer(Modifier.height(8.dp))
                            Text(text = "— ${dua.ref}", color = KidPalette.TextGray, fontSize = 11.5.sp)
                        }
                    }
                }
            }
        }
    }
}
