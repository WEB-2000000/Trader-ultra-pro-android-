package com.sovereign.protocol.ui.components

import android.graphics.BlurMaskFilter
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.ui.theme.InterFamily
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import com.sovereign.protocol.ui.theme.SovereignShapeTokens
import kotlinx.coroutines.delay
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

private val TopEdgeHighlightBrush = Brush.horizontalGradient(
    colors = listOf(
        Color.Transparent,
        SovereignColors.InnerHighlight,
        SovereignColors.InnerHighlight,
        Color.Transparent,
    ),
)

private val DisabledGoldButtonBrush = Brush.linearGradient(
    listOf(SovereignColors.SwitchTrackOff, SovereignColors.SwitchTrackOff),
)

private val FloatingNavBackgroundBrush = Brush.verticalGradient(
    colors = listOf(
        Color(0xEB0B1F17),
        Color(0xF2061510),
    ),
)

private val FloatingNavActivePillBrush = Brush.linearGradient(
    listOf(SovereignColors.EmeraldBright, SovereignColors.Emerald),
)

private val EmptyStateCardBackgroundBrush = Brush.verticalGradient(
    listOf(
        SovereignColors.SurfaceTop.copy(alpha = 0.65f),
        SovereignColors.SurfaceBottom.copy(alpha = 0.65f),
    ),
)

@Composable
fun Modifier.softGlowShadow(
    color: Color,
    cornerRadius: Dp = SovereignShapeTokens.CardCorner,
    blurRadius: Dp = 24.dp,
    offsetY: Dp = 8.dp,
): Modifier {
    if (color.alpha <= 0f) return this
    val density = LocalDensity.current
    val blurPx = with(density) { blurRadius.toPx() }
    val cornerPx = with(density) { cornerRadius.toPx() }
    val yOffsetPx = with(density) { offsetY.toPx() }
    val paint = remember {
        Paint().apply {
            asFrameworkPaint().isAntiAlias = true
        }
    }
    val maskFilter = remember(blurPx) {
        if (blurPx > 0f) BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL) else null
    }
    val argb = color.toArgb()
    return this.drawBehind {
        drawIntoCanvas { canvas ->
            val frameworkPaint = paint.asFrameworkPaint()
            frameworkPaint.color = argb
            frameworkPaint.maskFilter = maskFilter
            canvas.drawRoundRect(
                left = 0f,
                top = yOffsetPx,
                right = size.width,
                bottom = size.height + yOffsetPx,
                radiusX = cornerPx,
                radiusY = cornerPx,
                paint = paint,
            )
        }
    }
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    borderBrush: Brush = SovereignColors.BorderGlassBrush,
    glowColor: Color = SovereignColors.EmeraldGlow,
    showHeroRadialGlow: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(20.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = SovereignShapeTokens.GlassCardShape
    Box(
        modifier = modifier
            .fillMaxWidth()
            .softGlowShadow(
                color = glowColor,
                cornerRadius = SovereignShapeTokens.CardCorner,
                blurRadius = 24.dp,
                offsetY = 8.dp,
            )
            .clip(shape)
            .background(brush = SovereignColors.SurfaceGlassBrush, shape = shape)
            .drawBehind {
                if (showHeroRadialGlow) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                SovereignColors.RadialGlow.copy(alpha = 0.22f),
                                SovereignColors.RadialGlow,
                                Color.Transparent,
                            ),
                            center = Offset(size.width * 0.25f, size.height * 0.36f),
                            radius = size.width * 0.65f,
                        ),
                        center = Offset(size.width * 0.25f, size.height * 0.36f),
                        radius = size.width * 0.65f,
                    )
                }
                // Subtle 6% white inner highlight along the top edge
                val pad = 20.dp.toPx()
                if (size.width > pad * 2f) {
                    drawLine(
                        brush = TopEdgeHighlightBrush,
                        start = Offset(pad, 1.dp.toPx()),
                        end = Offset(size.width - pad, 1.dp.toPx()),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            }
            .border(width = 1.dp, brush = borderBrush, shape = shape),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(contentPadding),
            content = content,
        )
    }
}

@Composable
fun TerminalCard(
    modifier: Modifier = Modifier,
    accentBorder: Color = SovereignColors.BorderSubtle,
    content: @Composable ColumnScope.() -> Unit,
) {
    val brush = remember(accentBorder) {
        if (accentBorder == SovereignColors.BorderSubtle) {
            SovereignColors.BorderGlassBrush
        } else {
            Brush.linearGradient(listOf(accentBorder, accentBorder.copy(alpha = 0.25f)))
        }
    }
    GlassCard(
        modifier = modifier,
        borderBrush = brush,
        content = content,
    )
}

@Composable
fun RaisedSurfaceBox(
    modifier: Modifier = Modifier,
    borderColor: Color = SovereignColors.BorderSubtle,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = SovereignShapeTokens.RaisedItemShape
    Column(
        modifier = modifier
            .clip(shape)
            .background(SovereignColors.SurfaceRaised, shape)
            .border(0.5.dp, borderColor, shape)
            .padding(contentPadding),
        content = content,
    )
}

@Composable
fun SubtleDivider(
    modifier: Modifier = Modifier,
    color: Color = SovereignColors.BorderSubtle,
) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 0.5.dp,
        color = color,
    )
}

@Composable
fun StatusPill(
    text: String,
    textColor: Color,
    bgColor: Color = textColor.copy(alpha = 0.14f),
    borderColor: Color = textColor.copy(alpha = 0.40f),
    pulsingDot: Boolean = false,
    dotColor: Color = SovereignColors.EmeraldBright,
    uppercase: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val effectiveBg = if (bgColor.alpha > 0.20f) textColor.copy(alpha = 0.14f) else bgColor
    val effectiveBorder = if (borderColor == textColor.copy(alpha = 0.40f)) textColor.copy(alpha = 0.40f) else borderColor
    val pulseAlpha = if (pulsingDot) {
        val pulseTransition = rememberInfiniteTransition(label = "pill_pulse")
        val animated by pulseTransition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2500, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "pill_pulse_alpha",
        )
        animated
    } else {
        1.0f
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier = modifier
                .clip(SovereignShapeTokens.PillShape)
                .background(effectiveBg, SovereignShapeTokens.PillShape)
                .border(1.dp, effectiveBorder, SovereignShapeTokens.PillShape)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (pulsingDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor.copy(alpha = pulseAlpha)),
                )
            }
            Text(
                text = if (uppercase) text.uppercase(Locale.US) else text,
                color = textColor,
                fontFamily = JetBrainsMonoFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                letterSpacing = 0.8.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(textDirection = TextDirection.Ltr),
            )
        }
    }
}

@Composable
fun LtrNumber(
    text: String,
    modifier: Modifier = Modifier,
    unit: String? = null,
    numericValue: Double? = null,
    baseColor: Color = SovereignColors.TextPrimary,
    muteWhenZero: Boolean = true,
    flashOnChange: Boolean = true,
    fontSize: TextUnit = 15.sp,
    minFontSize: TextUnit = 9.sp,
    fontWeight: FontWeight = FontWeight.Medium,
    textAlign: TextAlign = TextAlign.Start,
) {
    val isZero = muteWhenZero && numericValue != null && numericValue.isFinite() && abs(numericValue) < 1e-12
    val targetColor = if (isZero) SovereignColors.Neutral else baseColor

    var prevVal by remember { mutableStateOf(numericValue) }
    var flashColor by remember { mutableStateOf<Color?>(null) }

    LaunchedEffect(numericValue) {
        if (flashOnChange && numericValue != null && prevVal != null && numericValue.isFinite() && prevVal!!.isFinite()) {
            val diff = numericValue - prevVal!!
            if (abs(diff) > 1e-12) {
                flashColor = if (diff > 0.0) SovereignColors.Positive else SovereignColors.Negative
                prevVal = numericValue
                delay(150L)
                flashColor = null
            }
        } else {
            prevVal = numericValue
        }
    }

    val animatedColor by animateColorAsState(
        targetValue = flashColor ?: targetColor,
        animationSpec = tween(durationMillis = 150),
        label = "ltr_number_flash",
    )

    var fittedFontSize by remember(text, unit, fontSize) { mutableStateOf(fontSize) }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        val annotated = remember(text, unit, fittedFontSize) {
            buildAnnotatedString {
                append(text)
                if (!unit.isNullOrBlank()) {
                    append(" ")
                    withStyle(
                        SpanStyle(
                            color = SovereignColors.TextSecondary,
                            fontSize = fittedFontSize * 0.70f,
                            fontWeight = FontWeight.Normal,
                        ),
                    ) {
                        append(unit)
                    }
                }
            }
        }
        Text(
            text = annotated,
            modifier = modifier,
            color = animatedColor,
            fontFamily = JetBrainsMonoFamily,
            fontWeight = fontWeight,
            fontSize = fittedFontSize,
            textAlign = textAlign,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layoutResult ->
                if ((layoutResult.didOverflowWidth || layoutResult.hasVisualOverflow) &&
                    fittedFontSize.value > minFontSize.value
                ) {
                    fittedFontSize = (fittedFontSize.value - 1f).coerceAtLeast(minFontSize.value).sp
                }
            },
            style = TextStyle(
                fontFeatureSettings = "tnum",
                textDirection = TextDirection.Ltr,
            ),
        )
    }
}

@Composable
fun MetricCell(
    label: String,
    value: String,
    valueColor: Color = SovereignColors.TextPrimary,
    modifier: Modifier = Modifier,
    unit: String? = null,
    numericValue: Double? = null,
    muteWhenZero: Boolean = false,
    alignEnd: Boolean = false,
    fontSize: TextUnit = 15.sp,
    minFontSize: TextUnit = 9.sp,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = InterFamily,
                fontSize = 12.sp,
                textDirection = TextDirection.Ltr,
            ),
            color = SovereignColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        LtrNumber(
            text = value,
            unit = unit,
            numericValue = numericValue,
            baseColor = valueColor,
            muteWhenZero = muteWhenZero,
            fontSize = fontSize,
            minFontSize = minFontSize,
            fontWeight = FontWeight.Medium,
            textAlign = if (alignEnd) TextAlign.End else TextAlign.Start,
        )
    }
}

@Composable
fun CardSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    badge: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(
                fontFamily = InterFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 16.sp,
                lineHeight = 21.sp,
                textDirection = TextDirection.Ltr,
            ),
            color = SovereignColors.TextPrimary,
            maxLines = 2,
            overflow = TextOverflow.Visible,
            modifier = Modifier
                .weight(1f)
                .padding(end = 10.dp),
        )
        badge?.invoke()
    }
}

@Composable
fun GoldButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = tween(100),
        label = "gold_btn_scale",
    )
    val glowAlpha = if (!enabled) 0f else if (pressed) 0.38f else 0.22f

    Row(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .minimumInteractiveComponentSize()
            .defaultMinSize(minHeight = 48.dp)
            .softGlowShadow(
                color = SovereignColors.GoldSoft.copy(alpha = glowAlpha),
                cornerRadius = 24.dp,
                blurRadius = if (pressed) 22.dp else 16.dp,
                offsetY = 4.dp,
            )
            .clip(SovereignShapeTokens.PillShape)
            .background(
                brush = if (enabled) SovereignColors.GoldGradientBrush else DisabledGoldButtonBrush,
                shape = SovereignShapeTokens.PillShape,
            )
            .border(
                width = 1.dp,
                color = if (enabled) SovereignColors.Champagne.copy(alpha = 0.65f) else SovereignColors.BorderSubtle,
                shape = SovereignShapeTokens.PillShape,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = SovereignColors.TextOnGold),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun GradientActionButton(
    onClick: () -> Unit,
    gradient: Brush,
    glowColor: Color,
    borderColor: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = tween(100),
        label = "grad_btn_scale",
    )
    val activeGlow = if (!enabled) Color.Transparent else if (pressed) glowColor.copy(alpha = (glowColor.alpha * 1.5f).coerceAtMost(0.45f)) else glowColor

    Row(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .minimumInteractiveComponentSize()
            .defaultMinSize(minHeight = 48.dp)
            .softGlowShadow(
                color = activeGlow,
                cornerRadius = 24.dp,
                blurRadius = if (pressed) 22.dp else 16.dp,
                offsetY = 4.dp,
            )
            .clip(SovereignShapeTokens.PillShape)
            .background(brush = gradient, shape = SovereignShapeTokens.PillShape)
            .border(1.dp, borderColor, SovereignShapeTokens.PillShape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = Color.White),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun OutlinedEmeraldButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = tween(100),
        label = "outlined_btn_scale",
    )
    val borderColor = if (enabled) SovereignColors.Emerald.copy(alpha = 0.50f) else SovereignColors.BorderSubtle
    val glowColor = if (enabled && pressed) SovereignColors.EmeraldGlow else Color.Transparent

    Row(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .minimumInteractiveComponentSize()
            .defaultMinSize(minHeight = 48.dp)
            .softGlowShadow(
                color = glowColor,
                cornerRadius = 24.dp,
                blurRadius = 16.dp,
                offsetY = 2.dp,
            )
            .clip(SovereignShapeTokens.PillShape)
            .background(Color.Transparent, SovereignShapeTokens.PillShape)
            .border(BorderStroke(1.dp, borderColor), SovereignShapeTokens.PillShape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = SovereignColors.Emerald),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

data class FloatingNavItemSpec(
    val title: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String,
)

@Composable
fun FloatingNavBar(
    items: List<FloatingNavItemSpec>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = SovereignShapeTokens.FloatingNavShape
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .softGlowShadow(
                    color = SovereignColors.EmeraldGlow.copy(alpha = 0.20f),
                    cornerRadius = SovereignShapeTokens.NavCapsuleCorner,
                    blurRadius = 22.dp,
                    offsetY = 6.dp,
                )
                .clip(shape)
                .background(
                    brush = FloatingNavBackgroundBrush,
                    shape = shape,
                )
                .border(1.dp, SovereignColors.BorderGlassBrush, shape)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEachIndexed { idx, item ->
                val selected = idx == selectedIndex
                val interactionSource = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(24.dp))
                        .clickable(
                            interactionSource = interactionSource,
                            indication = ripple(color = SovereignColors.Emerald),
                            role = Role.Tab,
                            onClick = { onSelect(idx) },
                        )
                        .padding(vertical = 4.dp)
                        .testTag(item.testTag),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FloatingNavTabContent(
                        item = item,
                        selected = selected,
                    )
                }
            }
        }
    }
}

@Composable
private fun FloatingNavTabContent(
    item: FloatingNavItemSpec,
    selected: Boolean,
) {
    Box(
        modifier = Modifier
            .size(width = 48.dp, height = 32.dp)
            .let {
                if (selected) {
                    it
                        .softGlowShadow(
                            color = SovereignColors.EmeraldGlow,
                            cornerRadius = 16.dp,
                            blurRadius = 14.dp,
                            offsetY = 2.dp,
                        )
                        .clip(CircleShape)
                        .background(
                            brush = FloatingNavActivePillBrush,
                        )
                } else {
                    it.clip(CircleShape)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
            contentDescription = item.title,
            tint = if (selected) SovereignColors.NavActiveIcon else SovereignColors.TextMuted,
            modifier = Modifier.size(20.dp),
        )
    }
    Text(
        text = item.title,
        fontFamily = InterFamily,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        fontSize = 11.sp,
        color = if (selected) SovereignColors.Emerald else SovereignColors.TextMuted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(textDirection = TextDirection.Ltr),
    )
}

@Composable
fun EmptyStateCard(
    icon: ImageVector,
    iconContentDescription: String,
    title: String,
    hint: String,
    modifier: Modifier = Modifier,
) {
    val shape = SovereignShapeTokens.GlassCardShape
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                brush = EmptyStateCardBackgroundBrush,
                shape = shape,
            ),
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val radius = SovereignShapeTokens.CardCorner.toPx()
            drawRoundRect(
                color = SovereignColors.GoldSoft.copy(alpha = 0.35f),
                style = Stroke(
                    width = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f),
                ),
                cornerRadius = CornerRadius(radius, radius),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(SovereignColors.GoldDim)
                    .border(0.75.dp, SovereignColors.GoldSoft.copy(alpha = 0.45f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = iconContentDescription,
                    tint = SovereignColors.Champagne,
                    modifier = Modifier.size(22.dp),
                )
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontFamily = InterFamily,
                            fontWeight = FontWeight.Medium,
                            textDirection = TextDirection.Ltr,
                        ),
                        color = SovereignColors.TextPrimary,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = InterFamily,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            textDirection = TextDirection.Ltr,
                        ),
                        color = SovereignColors.TextSecondary,
                    )
                }
            }
        }
    }
}

private val POW10 = longArrayOf(
    1L,
    10L,
    100L,
    1_000L,
    10_000L,
    100_000L,
    1_000_000L,
    10_000_000L,
    100_000_000L,
)

private val HMS_FORMATTER = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.US) }
private val HMS_DATE = ThreadLocal.withInitial { Date() }

private fun appendFixed(sb: StringBuilder, v: Double, decimals: Int, signed: Boolean) {
    val safe = if (v.isFinite()) v else 0.0
    val d = decimals.coerceIn(0, 8)
    if (abs(safe) > 1e12) {
        val pattern = if (signed) "%+.${d}f" else "%.${d}f"
        sb.append(String.format(Locale.US, pattern, safe))
        return
    }
    val scale = POW10[d]
    val scaled = (abs(safe) * scale.toDouble()).roundToLong()
    val intPart = scaled / scale
    val fracPart = scaled % scale
    if (safe < 0.0 && scaled > 0L) {
        sb.append('-')
    } else if (signed) {
        sb.append(if (safe < 0.0 && java.lang.Double.doubleToRawLongBits(safe) < 0L && scaled == 0L) '+' else '+')
    }
    sb.append(intPart)
    if (d > 0) {
        sb.append('.')
        var div = POW10[d - 1]
        while (div >= 1L) {
            sb.append(('0'.code + ((fracPart / div) % 10L).toInt()).toChar())
            div /= 10L
        }
    }
}

private fun formatFixed(
    v: Double,
    decimals: Int,
    signed: Boolean,
    prefix: String = "",
    suffix: String = "",
): String {
    val sb = StringBuilder(prefix.length + decimals + suffix.length + 12)
    sb.append(prefix)
    appendFixed(sb, v, decimals, signed)
    sb.append(suffix)
    return sb.toString()
}

fun fmtUsdt(v: Double, decimals: Int = 2): String =
    formatFixed(if (v.isFinite()) v else 0.0, decimals, signed = false, prefix = "$")

fun fmtSignedUsdt(v: Double, decimals: Int = 3): String =
    formatFixed(if (v.isFinite()) v else 0.0, decimals, signed = true, suffix = " USDT")

fun fmtPrice(v: Double?): String {
    if (v == null || !v.isFinite() || v <= 0.0) return "—"
    val decimals = when {
        v >= 1000.0 -> 2
        v >= 10.0 -> 3
        v >= 0.1 -> 4
        else -> 5
    }
    return formatFixed(v, decimals, signed = false, prefix = "$")
}

fun fmtNum(v: Double?, decimals: Int = 2, signed: Boolean = false): String {
    if (v == null || !v.isFinite()) return "—"
    return formatFixed(v, decimals, signed)
}

fun fmtPct(v: Double?, decimals: Int = 2, signed: Boolean = false): String {
    if (v == null || !v.isFinite()) return "—"
    return formatFixed(v, decimals, signed, suffix = "%")
}

fun fmtParenPct(v: Double?, decimals: Int = 2, signed: Boolean = true): String {
    if (v == null || !v.isFinite()) return "(—)"
    return formatFixed(v, decimals, signed, prefix = "(", suffix = "%)")
}

fun fmtSpreadBps(v: Double?): String {
    if (v == null || !v.isFinite()) return "—"
    val decimals = if (abs(v) > 0.0 && abs(v) < 0.05) 3 else 2
    return formatFixed(v, decimals, signed = false)
}

fun fmtTickSize(tick: Double): String {
    if (!tick.isFinite() || tick <= 0.0) return "0"
    return BigDecimal.valueOf(tick).stripTrailingZeros().toPlainString()
}

fun fmtTimeHms(tsMs: Long): String {
    if (tsMs <= 0L) return "--:--:--"
    val date = HMS_DATE.get()!!
    date.time = tsMs
    return HMS_FORMATTER.get()!!.format(date)
}
