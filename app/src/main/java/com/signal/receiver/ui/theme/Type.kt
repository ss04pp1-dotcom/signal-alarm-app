package com.signal.receiver.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Material 3 type scale, customized for an emergency-alarm app: oversized
// titles and large touch targets in the alarm screen, but otherwise default
// Material 3 typography for routine UI.
private val base = Typography()

val AppTypography = Typography(
    displayLarge = base.displayLarge.copy(fontWeight = FontWeight.Bold, fontSize = 64.sp),
    displayMedium = base.displayMedium.copy(fontWeight = FontWeight.Bold, fontSize = 48.sp),
    headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.SemiBold),
    headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
    titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = base.titleMedium.copy(fontWeight = FontWeight.Medium),
    bodyLarge = base.bodyLarge.copy(lineHeight = 22.sp),
    labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold),
)

// v1.22.3 (audit LOW): AlarmTitleStyle / AlarmMessageStyle removed — dead
// code with zero call sites (AlarmScreen styles its text inline).
