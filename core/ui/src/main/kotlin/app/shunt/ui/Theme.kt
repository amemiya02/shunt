package app.shunt.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import app.shunt.model.ShuntSettings
import app.shunt.model.ThemeMode

// Brand: "electric cyan on graphite" — precise, instrument-like. Used when dynamic colour is off or unavailable.
private val LightScheme = lightColorScheme(
    primary = Color(0xFF00658C), onPrimary = Color.White,
    primaryContainer = Color(0xFFC5E7FF), onPrimaryContainer = Color(0xFF001E2D),
    secondary = Color(0xFF4E616D), onSecondary = Color.White,
    secondaryContainer = Color(0xFFD1E5F4), onSecondaryContainer = Color(0xFF0A1E28),
    tertiary = Color(0xFF7A5900), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDEA1), onTertiaryContainer = Color(0xFF261900),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF7F9FC), onBackground = Color(0xFF181C1F),
    surface = Color(0xFFF7F9FC), onSurface = Color(0xFF181C1F),
    surfaceVariant = Color(0xFFDDE3EA), onSurfaceVariant = Color(0xFF41484D),
    outline = Color(0xFF71787E), outlineVariant = Color(0xFFC1C7CE),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF1F4F7),
    surfaceContainer = Color(0xFFEBEEF1), surfaceContainerHigh = Color(0xFFE5E8EC),
    surfaceContainerHighest = Color(0xFFE0E3E6),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF7FD0FF), onPrimary = Color(0xFF00344A),
    primaryContainer = Color(0xFF004C6A), onPrimaryContainer = Color(0xFFC5E7FF),
    secondary = Color(0xFFB5C9D7), onSecondary = Color(0xFF20333E),
    secondaryContainer = Color(0xFF364955), onSecondaryContainer = Color(0xFFD1E5F4),
    tertiary = Color(0xFFF5BF48), onTertiary = Color(0xFF402D00),
    tertiaryContainer = Color(0xFF5C4300), onTertiaryContainer = Color(0xFFFFDEA1),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF101417), onBackground = Color(0xFFE0E3E6),
    surface = Color(0xFF101417), onSurface = Color(0xFFE0E3E6),
    surfaceVariant = Color(0xFF41484D), onSurfaceVariant = Color(0xFFC1C7CE),
    outline = Color(0xFF8B9298), outlineVariant = Color(0xFF41484D),
    surfaceContainerLowest = Color(0xFF0B0F11), surfaceContainerLow = Color(0xFF181C1F),
    surfaceContainer = Color(0xFF1C2023), surfaceContainerHigh = Color(0xFF272A2E),
    surfaceContainerHighest = Color(0xFF313539),
)

private fun ColorScheme.amoled(): ColorScheme = copy(
    background = Color.Black, surface = Color.Black,
    surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xFF0A0A0A),
    surfaceContainer = Color(0xFF101010), surfaceContainerHigh = Color(0xFF161616),
    surfaceContainerHighest = Color(0xFF1E1E1E),
)

/** Semantic colours M3 has no role for. */
@Immutable
data class ShuntColors(
    /** "Resume Ready", completed, verified. */
    val success: Color,
    val onSuccess: Color,
    /** "Single Stream", needs refresh, metered. */
    val warning: Color,
    val onWarning: Color,
)

val LocalShuntColors = staticCompositionLocalOf {
    ShuntColors(Color(0xFF1B7F4B), Color.White, Color(0xFFB25E00), Color.White)
}

/** All numerals that tick (speeds, sizes, percentages, ETA) must use this so digits do not jitter. */
val TextStyle.tabular: TextStyle get() = copy(fontFeatureSettings = "tnum")

@Composable
fun ShuntTheme(settings: ShuntSettings, content: @Composable () -> Unit) {
    val dark = when (settings.themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val context = LocalContext.current
    var scheme = when {
        settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> DarkScheme
        else -> LightScheme
    }
    if (dark && settings.amoledBlack) scheme = scheme.amoled()
    val extra = if (dark) ShuntColors(Color(0xFF7BDBA1), Color(0xFF00391D), Color(0xFFFFB870), Color(0xFF4A2800))
    else ShuntColors(Color(0xFF1B7F4B), Color.White, Color(0xFFB25E00), Color.White)
    androidx.compose.runtime.CompositionLocalProvider(LocalShuntColors provides extra) {
        MaterialTheme(colorScheme = scheme, typography = Typography(), content = content)
    }
}
