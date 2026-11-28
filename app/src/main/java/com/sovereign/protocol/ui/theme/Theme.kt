package com.sovereign.protocol.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

object SovereignColors {
    val BgCanvas = Color(0xFF0B0F17)
    val BgSurface = Color(0xFF0D121C)
    val BgCard = Color(0xFF111827)
    val BgElevated = Color(0xFF162032)
    val BorderSubtle = Color(0xFF1E293B)
    val BorderActive = Color(0xFF334155)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)

    val Emerald = Color(0xFF10B981)
    val EmeraldDim = Color(0x2210B981)
    val Crimson = Color(0xFFF43F5E)
    val CrimsonDim = Color(0x22F43F5E)
    val Amber = Color(0xFFF59E0B)
    val AmberDim = Color(0x22F59E0B)
    val Violet = Color(0xFF8B5CF6)
    val VioletDim = Color(0x228B5CF6)
    val Cyan = Color(0xFF06B6D4)
    val CyanDim = Color(0x2206B6D4)
}

private val SovereignDarkScheme = darkColorScheme(
    primary = SovereignColors.Emerald,
    onPrimary = Color(0xFF022C22),
    primaryContainer = SovereignColors.EmeraldDim,
    onPrimaryContainer = SovereignColors.Emerald,
    secondary = SovereignColors.Cyan,
    onSecondary = Color(0xFF042F2E),
    secondaryContainer = SovereignColors.CyanDim,
    onSecondaryContainer = SovereignColors.Cyan,
    tertiary = SovereignColors.Violet,
    onTertiary = Color.White,
    tertiaryContainer = SovereignColors.VioletDim,
    onTertiaryContainer = SovereignColors.Violet,
    background = SovereignColors.BgCanvas,
    onBackground = SovereignColors.TextPrimary,
    surface = SovereignColors.BgSurface,
    onSurface = SovereignColors.TextPrimary,
    surfaceVariant = SovereignColors.BgCard,
    onSurfaceVariant = SovereignColors.TextSecondary,
    outline = SovereignColors.BorderSubtle,
    outlineVariant = SovereignColors.BorderActive,
    error = SovereignColors.Crimson,
    onError = Color.White,
    errorContainer = SovereignColors.CrimsonDim,
    onErrorContainer = SovereignColors.Crimson,
)

private val SovereignShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
)

@Composable
fun SovereignTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        MaterialTheme(
            colorScheme = SovereignDarkScheme,
            typography = SovereignTypography,
            shapes = SovereignShapes,
            content = content,
        )
    }
}
