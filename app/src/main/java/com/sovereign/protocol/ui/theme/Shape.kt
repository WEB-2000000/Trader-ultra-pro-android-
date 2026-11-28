package com.sovereign.protocol.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

object SovereignShapeTokens {
    val CardCorner = 24.dp
    val RaisedCorner = 16.dp
    val NavCapsuleCorner = 32.dp
    val PillShape = RoundedCornerShape(50)
    val GlassCardShape = RoundedCornerShape(CardCorner)
    val RaisedItemShape = RoundedCornerShape(RaisedCorner)
    val FloatingNavShape = RoundedCornerShape(NavCapsuleCorner)
}

val SovereignShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = SovereignShapeTokens.RaisedItemShape,
    large = SovereignShapeTokens.GlassCardShape,
    extraLarge = SovereignShapeTokens.FloatingNavShape,
)
