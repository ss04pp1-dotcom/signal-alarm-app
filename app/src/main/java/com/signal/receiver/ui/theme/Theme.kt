package com.signal.receiver.ui.theme

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import androidx.compose.ui.platform.LocalView

private val DarkColors = darkColorScheme(
    primary = Amber,
    onPrimary = OnDark,
    primaryContainer = DarkCard,
    onPrimaryContainer = Amber,
    secondary = Secondary,
    onSecondary = OnDark,
    background = DarkBg,
    onBackground = OnDark,
    surface = DarkBgElevated,
    onSurface = OnDark,
    surfaceVariant = DarkCard,
    onSurfaceVariant = Secondary,
    error = Error,
    onError = OnDark,
)

private val LightColors = lightColorScheme(
    primary = Amber,
    onPrimary = OnLight,
    primaryContainer = LightCard,
    onPrimaryContainer = Amber,
    secondary = Secondary,
    onSecondary = OnLight,
    background = LightBg,
    onBackground = OnLight,
    surface = LightBgElevated,
    onSurface = OnLight,
    surfaceVariant = LightCard,
    // v1.23.32 (audit H-15): this used to be Secondary (0xFFB0B0C0 — a
    // LIGHT gray), which is unreadable on the light surfaces of this very
    // scheme. Light-variant text now uses a dark gray. (The scheme is
    // currently unreachable — see SignalReceiverTheme — but it must not
    // carry a landmine for whenever it is re-enabled.)
    onSurfaceVariant = SecondaryDeep,
    error = Error,
    onError = OnLight,
)

/**
 * Local override that lets screens know whether the alarm emergency palette
 * should be used (overrides any color scheme decisions).
 */
val LocalEmergencyMode = compositionLocalOf { false }

@Composable
fun SignalReceiverTheme(
    // v1.23.32 (audit H-15): the console design is DARK-FIRST — every
    // owner screen hardcodes dark cards (DarkCard) with light / amber text
    // (20 spots in SenderScreen alone, plus History / PowerConsole / Home /
    // Settings). Following the SYSTEM light theme resolved onSurface /
    // onBackground to dark grays INSIDE those dark cards — dark text on a
    // dark card, unreadable in a dozen places. The half-built light scheme
    // is retired: the app now always renders its designed dark look (the
    // same reasoning as dynamicColor=false below — "brand should be
    // consistent"). The kid flavor is unaffected: its visible Islamic UI
    // hardcodes its own pastel palette.
    darkTheme: Boolean = true,
    dynamicColor: Boolean = false, // intentionally off — brand should be consistent
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        darkTheme -> DarkColors
        else -> LightColors
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? android.app.Activity)?.window
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(LocalEmergencyMode provides false) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            content = content,
        )
    }
}

/** Dedicated dark high-contrast palette for the full-screen alarm. */
@Composable
fun EmergencyTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalEmergencyMode provides true) {
        MaterialTheme(
            colorScheme = DarkColors.copy(
                primary = Red,
                onPrimary = Color.White,
                primaryContainer = Red.copy(alpha = 0.15f),
                onPrimaryContainer = Red,
                background = Color.Black,
                surface = Color(0xFF111114),
            ),
            typography = AppTypography,
            content = content,
        )
    }
}
