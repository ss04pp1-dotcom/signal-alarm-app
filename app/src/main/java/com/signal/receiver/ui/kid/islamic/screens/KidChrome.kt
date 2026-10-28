package com.signal.receiver.ui.kid.islamic.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared visual chrome for the Islamic Life sub-screens — matches the
 * home screen's dark-green header language so the decoy feels like one
 * coherent, real app.
 */
object KidPalette {
    val GreenDark = Color(0xFF07382E)
    val GreenPrimary = Color(0xFF0F6E4C)
    val GreenSoft = Color(0xFFD4EFE1)
    val Mint = Color(0xFFEAF5EE)
    val Amber = Color(0xFFA6761A)
    val AmberSoft = Color(0xFFFBE9D2)
    val Teal = Color(0xFF1B7782)
    val TealSoft = Color(0xFFD2ECEE)
    val TextDark = Color(0xFF162D24)
    val TextGray = Color(0xFF71827A)
    val BgLight = Color(0xFFF6F8F7)
    val White = Color.White
    val Check = Color(0xFF22C55E)
}

@Composable
fun KidTopBar(title: String, onBack: (() -> Unit)? = null) {
    Surface(color = KidPalette.GreenDark) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "ফিরে যান",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                }
            } else {
                Spacer(Modifier.width(48.dp))
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = title,
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    containerColor: Color = KidPalette.White,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        shadowElevation = 1.dp,
    ) {
        Box(modifier = Modifier.padding(14.dp)) { content() }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = KidPalette.TextDark,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier,
    )
}

@Composable
fun PillChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (selected) KidPalette.GreenPrimary else Color.White,
        shadowElevation = 1.dp,
        onClick = onClick,
    ) {
        Text(
            text = text,
            color = if (selected) Color.White else KidPalette.GreenPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

@Composable
fun EmptyHint(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 40.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = KidPalette.TextGray, fontSize = 13.sp)
    }
}

@Composable
fun StatBadge(value: String, label: String, tint: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .background(tint.copy(alpha = 0.18f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = value,
                color = tint,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(text = label, color = KidPalette.TextGray, fontSize = 10.5.sp)
    }
}

@Composable
fun RowSpacer() {
    Spacer(Modifier.height(12.dp))
}

@Composable
fun InfoLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, color = KidPalette.TextGray, fontSize = 12.5.sp)
        Text(value, color = KidPalette.TextDark, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
    }
}

/** Rounded search input used on the hadith / dua / global search screens. */
@Composable
fun SearchField(query: String, onQuery: (String) -> Unit, hint: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = KidPalette.White,
        shadowElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
            androidx.compose.material3.OutlinedTextField(
                value = query,
                onValueChange = onQuery,
                placeholder = {
                    Text(text = hint, color = KidPalette.TextGray, fontSize = 13.sp)
                },
                singleLine = true,
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedBorderColor = androidx.compose.ui.graphics.Color.Transparent,
                    cursorColor = KidPalette.GreenPrimary,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
