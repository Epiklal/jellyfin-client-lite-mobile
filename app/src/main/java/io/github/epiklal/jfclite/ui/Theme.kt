package io.github.epiklal.jfclite.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import io.github.epiklal.jfclite.data.Prefs
import io.github.epiklal.jfclite.data.ThemeMode

/** Ob gerade das dunkle Design gilt: eigene Wahl, sonst wie das System. */
@Composable
fun Prefs.isDark(): Boolean = when (themeMode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

/** Systemfarben (Material You) gibt es erst ab Android 12. */
val dynamicColorAvailable: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@Composable
fun AppTheme(prefs: Prefs, dark: Boolean, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    var scheme = when {
        prefs.dynamicColor && dynamicColorAvailable -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> DarkRed
        else -> LightRed
    }
    if (dark && prefs.pureBlack) scheme = scheme.pureBlack()
    MaterialTheme(colorScheme = scheme, content = content)
}

// Rot aus dem App-Icon (#E63946), als vollständiges Material-3-Schema

private val LightRed = lightColorScheme(
    primary = Color(0xFFB8141F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDAD6),
    onPrimaryContainer = Color(0xFF410003),
    secondary = Color(0xFF775653),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDAD6),
    onSecondaryContainer = Color(0xFF2C1513),
    tertiary = Color(0xFF705C2E),
    onTertiary = Color.White,
    background = Color(0xFFFFF8F7),
    onBackground = Color(0xFF231918),
    surface = Color(0xFFFFF8F7),
    onSurface = Color(0xFF231918),
    surfaceVariant = Color(0xFFF5DDDA),
    onSurfaceVariant = Color(0xFF534341),
    surfaceTint = Color(0xFFB8141F),
    outline = Color(0xFF857371),
    outlineVariant = Color(0xFFD8C2BF),
    surfaceDim = Color(0xFFE8D6D4),
    surfaceBright = Color(0xFFFFF8F7),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFFFF0EE),
    surfaceContainer = Color(0xFFFCEAE8),
    surfaceContainerHigh = Color(0xFFF6E4E2),
    surfaceContainerHighest = Color(0xFFF1DEDC),
)

private val DarkRed = darkColorScheme(
    primary = Color(0xFFE63946),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF8C1D18),
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = Color(0xFFE7BDB8),
    onSecondary = Color(0xFF442926),
    secondaryContainer = Color(0xFF5D3F3C),
    onSecondaryContainer = Color(0xFFFFDAD6),
    tertiary = Color(0xFFDFC38C),
    onTertiary = Color(0xFF3E2E04),
    background = Color(0xFF181212),
    onBackground = Color(0xFFF1DEDC),
    surface = Color(0xFF181212),
    onSurface = Color(0xFFF1DEDC),
    surfaceVariant = Color(0xFF534341),
    onSurfaceVariant = Color(0xFFD8C2BF),
    surfaceTint = Color(0xFFE63946),
    outline = Color(0xFFA08C8A),
    outlineVariant = Color(0xFF534341),
    surfaceDim = Color(0xFF181212),
    surfaceBright = Color(0xFF3F3736),
    surfaceContainerLowest = Color(0xFF120D0D),
    surfaceContainerLow = Color(0xFF201A19),
    surfaceContainer = Color(0xFF251E1D),
    surfaceContainerHigh = Color(0xFF302827),
    surfaceContainerHighest = Color(0xFF3B3231),
)

/** Schwarzer Hintergrund für OLED-Displays; Flächen darüber bleiben leicht abgehoben. */
private fun ColorScheme.pureBlack() = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF0C0C0C),
    surfaceContainer = Color(0xFF141414),
    surfaceContainerHigh = Color(0xFF1C1C1C),
    surfaceContainerHighest = Color(0xFF262626),
)
