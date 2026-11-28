package com.sovereign.protocol.ui.theme

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

object SovereignColors {
    // Backgrounds
    val BgBase = Color(0xFF030A07)
    val BgDeep = Color(0xFF06120D)
    val SurfaceTop = Color(0xD90B1F17)     // #0B1F17 @ 85%
    val SurfaceBottom = Color(0xD9061510)  // #061510 @ 85%
    val SurfaceRaised = Color(0xB30E2A20)  // #0E2A20 @ 70%
    val RadialGlow = Color(0x1A0FBF7A)     // #0FBF7A @ 10%

    // Aliases for seamless compatibility
    val BgCanvas = BgBase
    val BgSurface = BgDeep
    val BgCard = Color(0xFF0B1F17)
    val BgElevated = Color(0xFF0E2A20)

    // Emerald (Primary)
    val Emerald = Color(0xFF19E6A1)
    val EmeraldBright = Color(0xFF5CFFC4)
    val EmeraldDeep = Color(0xFF0A8F63)
    val EmeraldGlow = Color(0x4019E6A1)    // #19E6A1 @ 25%
    val EmeraldDim = Color(0x2419E6A1)     // #19E6A1 @ 14%
    val EmeraldChipSelected = Color(0x2E19E6A1) // #19E6A1 @ 18%

    // Champagne / Gold (Luxury Accents)
    val Champagne = Color(0xFFE8D9B5)
    val GoldSoft = Color(0xFFC9B37E)
    val GoldDeep = Color(0xFF8C7A4B)
    val GoldGradientStart = Color(0xFFF1E4C3)
    val GoldGradientEnd = Color(0xFFB89F65)
    val GoldDim = Color(0x24C9B37E)

    // Text
    val TextPrimary = Color(0xFFF2F7F4)
    val TextSecondary = Color(0xFF9FB5AB)
    val TextMuted = Color(0xFF5F7A6E)
    val TextOnGold = Color(0xFF1A1408)

    // Semantic States
    val Positive = Color(0xFF19E6A1)
    val Negative = Color(0xFFFF5C7A)
    val NegativeDeep = Color(0xFFD93A5A)
    val NegativeDim = Color(0x24FF5C7A)
    val NegativeGlow = Color(0x33FF5C7A)  // 20%
    val Warning = Color(0xFFF2B84B)
    val WarningDeep = Color(0xFFC98F2B)
    val WarningDim = Color(0x24F2B84B)
    val Info = Color(0xFF5CC8FF)
    val InfoDim = Color(0x245CC8FF)
    val Neutral = Color(0xFF5F7A6E)

    // Semantic Aliases
    val Crimson = Negative
    val CrimsonDim = NegativeDim
    val Amber = Warning
    val AmberDim = WarningDim
    val Cyan = Emerald
    val CyanDim = EmeraldDim
    val Violet = Champagne
    val VioletDim = GoldDim

    // Borders & Highlights
    val BorderGlassStart = Color(0x7319E6A1) // #19E6A1 @ 45%
    val BorderGlassEnd = Color(0x1419E6A1)   // #19E6A1 @ 8%
    val BorderSubtle = Color(0x1F19E6A1)     // #19E6A1 @ 12%
    val BorderActive = Color(0x6619E6A1)     // #19E6A1 @ 40%
    val InnerHighlight = Color(0x0FFFFFFF)   // White @ 6%

    // Controls & Nav
    val SwitchTrackOff = Color(0xFF12261D)
    val NavActiveIcon = Color(0xFF03130D)

    // Reusable Brushes
    val SurfaceGlassBrush = Brush.verticalGradient(
        colors = listOf(SurfaceTop, SurfaceBottom),
    )

    val BorderGlassBrush = Brush.linearGradient(
        colors = listOf(BorderGlassStart, BorderGlassEnd),
    )

    val GoldGradientBrush = Brush.linearGradient(
        colors = listOf(GoldGradientStart, GoldGradientEnd),
    )

    val NegativeGradientBrush = Brush.linearGradient(
        colors = listOf(Negative, NegativeDeep),
    )

    val WarningGradientBrush = Brush.linearGradient(
        colors = listOf(Warning, WarningDeep),
    )

    val EmeraldGradientBrush = Brush.linearGradient(
        colors = listOf(Emerald, EmeraldDeep),
    )
}
