package com.sovereign.protocol.ui.theme

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection

private val SovereignDarkScheme = darkColorScheme(
    primary = SovereignColors.Emerald,
    onPrimary = SovereignColors.NavActiveIcon,
    primaryContainer = SovereignColors.EmeraldDim,
    onPrimaryContainer = SovereignColors.Emerald,
    secondary = SovereignColors.Champagne,
    onSecondary = SovereignColors.TextOnGold,
    secondaryContainer = SovereignColors.GoldDim,
    onSecondaryContainer = SovereignColors.Champagne,
    tertiary = SovereignColors.Info,
    onTertiary = SovereignColors.BgBase,
    tertiaryContainer = SovereignColors.InfoDim,
    onTertiaryContainer = SovereignColors.Info,
    background = SovereignColors.BgBase,
    onBackground = SovereignColors.TextPrimary,
    surface = SovereignColors.BgDeep,
    onSurface = SovereignColors.TextPrimary,
    surfaceVariant = SovereignColors.BgCard,
    onSurfaceVariant = SovereignColors.TextSecondary,
    outline = SovereignColors.BorderSubtle,
    outlineVariant = SovereignColors.BorderActive,
    error = SovereignColors.Negative,
    onError = SovereignColors.TextPrimary,
    errorContainer = SovereignColors.NegativeDim,
    onErrorContainer = SovereignColors.Negative,
)

@Composable
fun SovereignTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalLayoutDirection provides LayoutDirection.Ltr,
    ) {
        MaterialTheme(
            colorScheme = SovereignDarkScheme,
            typography = SovereignTypography,
            shapes = SovereignShapes,
        ) {
            CompositionLocalProvider(
                LocalTextStyle provides LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                content = content,
            )
        }
    }
}
