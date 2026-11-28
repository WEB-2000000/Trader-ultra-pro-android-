package com.sovereign.protocol.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TerminalCard(
    modifier: Modifier = Modifier,
    accentBorder: Color = SovereignColors.BorderSubtle,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = SovereignColors.BgCard,
        border = BorderStroke(1.dp, accentBorder),
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .background(
                    Brush.verticalGradient(
                        listOf(SovereignColors.BgElevated.copy(alpha = 0.35f), SovereignColors.BgCard),
                    )
                )
                .padding(14.dp),
            content = content,
        )
    }
}

@Composable
fun StatusPill(
    text: String,
    textColor: Color,
    bgColor: Color,
    borderColor: Color = textColor.copy(alpha = 0.35f),
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = textColor,
            fontFamily = JetBrainsMonoFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MetricCell(
    label: String,
    value: String,
    valueColor: Color = SovereignColors.TextPrimary,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = SovereignColors.TextMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            fontFamily = JetBrainsMonoFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
fun CardSectionHeader(
    title: String,
    badge: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = SovereignColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        badge?.invoke()
    }
}

fun fmtUsdt(v: Double, decimals: Int = 2): String =
    String.format(Locale.US, "$%.${decimals}f", if (v.isFinite()) v else 0.0)

fun fmtSignedUsdt(v: Double, decimals: Int = 3): String =
    String.format(Locale.US, "%+.${decimals}f USDT", if (v.isFinite()) v else 0.0)

fun fmtPrice(v: Double?): String {
    if (v == null || !v.isFinite() || v <= 0.0) return "—"
    return when {
        v >= 1000.0 -> String.format(Locale.US, "$%.2f", v)
        v >= 10.0 -> String.format(Locale.US, "$%.3f", v)
        v >= 0.1 -> String.format(Locale.US, "$%.4f", v)
        else -> String.format(Locale.US, "$%.5f", v)
    }
}

fun fmtNum(v: Double?, decimals: Int = 2, signed: Boolean = false): String {
    if (v == null || !v.isFinite()) return "—"
    val fmt = if (signed) "%+.${decimals}f" else "%.${decimals}f"
    return String.format(Locale.US, fmt, v)
}

fun fmtTimeHms(tsMs: Long): String {
    if (tsMs <= 0L) return "--:--:--"
    val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    return fmt.format(Date(tsMs))
}
