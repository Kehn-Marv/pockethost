package dev.pockethost.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * PocketHost palette. Dark-first, low-chroma surfaces with a single confident accent, chosen for a
 * calm developer tool rather than a colourful dashboard.
 */
internal object Palette {
    val Ink = Color(0xFF0E1116)
    val Surface = Color(0xFF151A21)
    val SurfaceHigh = Color(0xFF1C222B)
    val SurfaceHigher = Color(0xFF232B35)
    val Outline = Color(0xFF2C3540)
    val OutlineSoft = Color(0xFF222A33)

    val TextPrimary = Color(0xFFE7ECF3)
    val TextSecondary = Color(0xFF9AA6B4)
    val TextTertiary = Color(0xFF66717E)

    val Accent = Color(0xFF4F9DF7)
    val AccentPressed = Color(0xFF3E86D8)
    val OnAccent = Color(0xFF06121F)

    val Positive = Color(0xFF53C98A)
    val Warn = Color(0xFFE2B34A)
    val Danger = Color(0xFFE06C6C)
    val Neutral = Color(0xFF7D8894)

    // Light scheme (secondary; the product defaults to dark).
    val LightBg = Color(0xFFF6F7F9)
    val LightSurface = Color(0xFFFFFFFF)
    val LightSurfaceHigh = Color(0xFFEFF2F6)
    val LightOutline = Color(0xFFD9DFE6)
    val LightTextPrimary = Color(0xFF131720)
    val LightTextSecondary = Color(0xFF55606C)
}
