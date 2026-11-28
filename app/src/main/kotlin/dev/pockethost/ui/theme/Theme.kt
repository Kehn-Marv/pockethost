package dev.pockethost.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val DarkColors = darkColorScheme(
    primary = Palette.Accent,
    onPrimary = Palette.OnAccent,
    primaryContainer = Palette.SurfaceHigher,
    onPrimaryContainer = Palette.TextPrimary,
    secondary = Palette.Neutral,
    onSecondary = Palette.Ink,
    background = Palette.Ink,
    onBackground = Palette.TextPrimary,
    surface = Palette.Surface,
    onSurface = Palette.TextPrimary,
    surfaceVariant = Palette.SurfaceHigh,
    onSurfaceVariant = Palette.TextSecondary,
    outline = Palette.Outline,
    outlineVariant = Palette.OutlineSoft,
    error = Palette.Danger,
    onError = Palette.Ink,
)

private val LightColors = lightColorScheme(
    primary = Palette.Accent,
    onPrimary = Color.White,
    background = Palette.LightBg,
    onBackground = Palette.LightTextPrimary,
    surface = Palette.LightSurface,
    onSurface = Palette.LightTextPrimary,
    surfaceVariant = Palette.LightSurfaceHigh,
    onSurfaceVariant = Palette.LightTextSecondary,
    outline = Palette.LightOutline,
    error = Palette.Danger,
)

/**
 * Semantic status colours used across the app so a status looks identical everywhere.
 */
object StatusColors {
    val running = Palette.Positive
    val degraded = Palette.Warn
    val failed = Palette.Danger
    val idle = Palette.Neutral
    val accent = Palette.Accent
}

object Dimens {
    val screenPadding = 20.dp
    val cardPadding = 16.dp
    val itemSpacing = 12.dp
    val sectionSpacing = 28.dp
    val cornerLarge = 20.dp
    val corner = 14.dp
    val cornerSmall = 10.dp
}

@Composable
fun PocketHostTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = PocketHostTypography,
        content = content,
    )
}
