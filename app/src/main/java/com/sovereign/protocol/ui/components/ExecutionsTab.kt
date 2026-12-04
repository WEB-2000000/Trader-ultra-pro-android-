package com.sovereign.protocol.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.R
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.ExecutionLogUiEntry
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.ui.theme.InterFamily
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import com.sovereign.protocol.ui.theme.SovereignShapeTokens
import kotlin.math.abs

private val ProfilerWarningBorderBrush = Brush.linearGradient(
    listOf(SovereignColors.Warning, SovereignColors.Warning.copy(alpha = 0.25f)),
)
private val ExecFillBorderBrush = Brush.linearGradient(
    listOf(SovereignColors.Emerald, SovereignColors.Emerald.copy(alpha = 0.28f)),
)
private val ExecCbBorderBrush = Brush.linearGradient(
    listOf(SovereignColors.Negative, SovereignColors.Negative.copy(alpha = 0.28f)),
)

@Composable
fun ExecutionsTab(
    snapshot: EngineSnapshot,
    modifier: Modifier = Modifier,
) {
    var selectedSymbol by remember { mutableStateOf("ALL") }
    var fillsOnly by remember { mutableStateOf(false) }

    val symbolFiltered = remember(snapshot.recentExecutions, selectedSymbol) {
        if (selectedSymbol == "ALL") {
            snapshot.recentExecutions
        } else {
            snapshot.recentExecutions.filter { it.symbol == selectedSymbol }
        }
    }
    val fillCountMatchingSymbol = remember(symbolFiltered) {
        symbolFiltered.count { isExecutedFillAction(it.action) }
    }
    val filteredExecutions = remember(symbolFiltered, fillsOnly) {
        if (!fillsOnly) symbolFiltered else symbolFiltered.filter { isExecutedFillAction(it.action) }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("executions_tab"),
        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Sub-8us Hot-Path StageProfiler Card
        item(key = "stage_profiler_card", contentType = "profiler") {
            val meanWithinTarget = snapshot.meanTickUs <= SovereignConfig.HOT_PATH_TARGET_US
            val p99WithinTarget = snapshot.p99TickUs <= SovereignConfig.HOT_PATH_P99_TARGET_US
            val withinTarget = meanWithinTarget && p99WithinTarget
            GlassCard(
                modifier = Modifier.testTag("stage_profiler_card"),
                borderBrush = if (withinTarget) {
                    SovereignColors.BorderGlassBrush
                } else {
                    ProfilerWarningBorderBrush
                },
            ) {
                CardSectionHeader(
                    title = stringResource(R.string.profiler_title),
                    badge = {
                        StatusPill(
                            text = when {
                                withinTarget -> "SUB-8µs OK"
                                !p99WithinTarget -> "P99 BUDGET WARN"
                                else -> "BUDGET WARN"
                            },
                            textColor = if (withinTarget) SovereignColors.Emerald else SovereignColors.Warning,
                        )
                    },
                )

                // 2x2 raised KPI grid so Snapshot Budget ("0.0 / 1000 µs") never truncates
                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        MetricCell(
                            label = stringResource(R.string.label_mean_tick_latency),
                            value = fmtNum(snapshot.meanTickUs, 2),
                            unit = "µs",
                            valueColor = when {
                                abs(snapshot.meanTickUs) < 1e-12 -> SovereignColors.Neutral
                                meanWithinTarget -> SovereignColors.Emerald
                                else -> SovereignColors.Warning
                            },
                            numericValue = snapshot.meanTickUs,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_p99_tick_latency),
                            value = fmtNum(snapshot.p99TickUs, 2),
                            unit = "µs",
                            valueColor = when {
                                abs(snapshot.p99TickUs) < 1e-12 -> SovereignColors.Neutral
                                !p99WithinTarget -> SovereignColors.Warning
                                else -> SovereignColors.TextPrimary
                            },
                            numericValue = snapshot.p99TickUs,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    SubtleDivider()
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        MetricCell(
                            label = stringResource(R.string.label_snapshot_budget),
                            value = fmtNum(snapshot.snapshotUs, 1),
                            unit = "/ 1000 µs",
                            valueColor = if (abs(snapshot.snapshotUs) < 1e-12) SovereignColors.Neutral else SovereignColors.Champagne,
                            numericValue = snapshot.snapshotUs,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_total_ticks),
                            value = "${snapshot.totalHotTicks}",
                            valueColor = if (snapshot.totalHotTicks == 0L) SovereignColors.Neutral else SovereignColors.TextPrimary,
                            numericValue = snapshot.totalHotTicks.toDouble(),
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                SubtleDivider()
                Spacer(Modifier.height(10.dp))

                // Fixed-column Stage Profiler table
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "STAGE",
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 10.sp,
                            letterSpacing = 0.8.sp,
                            color = SovereignColors.TextMuted,
                            modifier = Modifier.weight(1.4f),
                        )
                        Text(
                            text = "MEAN",
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 10.sp,
                            letterSpacing = 0.8.sp,
                            color = SovereignColors.TextMuted,
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(78.dp),
                        )
                        Text(
                            text = "P99",
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 10.sp,
                            letterSpacing = 0.8.sp,
                            color = SovereignColors.TextMuted,
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(78.dp),
                        )
                    }

                    snapshot.stageStats.forEachIndexed { idx, st ->
                        val isSnapshot = st.stageName.contains("SNAPSHOT", ignoreCase = true)
                        val rowBg = if (isSnapshot) SovereignColors.GoldDim else Color.Transparent
                        val stageLabelColor = if (isSnapshot) SovereignColors.Champagne else SovereignColors.TextSecondary
                        val meanZero = abs(st.meanUs) < 1e-12
                        val p99Zero = abs(st.p99Us) < 1e-12
                        val meanColor = when {
                            isSnapshot && !meanZero -> SovereignColors.Champagne
                            meanZero -> SovereignColors.Neutral
                            st.meanUs <= st.budgetUs -> SovereignColors.Emerald
                            else -> SovereignColors.Warning
                        }
                        val p99Color = when {
                            isSnapshot && !p99Zero -> SovereignColors.Champagne
                            p99Zero -> SovereignColors.Neutral
                            st.p99Us <= st.budgetUs -> SovereignColors.TextPrimary
                            else -> SovereignColors.Warning
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(rowBg)
                                .then(
                                    if (isSnapshot) {
                                        Modifier.border(0.5.dp, SovereignColors.GoldSoft.copy(alpha = 0.30f), RoundedCornerShape(10.dp))
                                    } else {
                                        Modifier
                                    },
                                )
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = st.stageName,
                                fontFamily = JetBrainsMonoFamily,
                                fontWeight = if (isSnapshot) FontWeight.SemiBold else FontWeight.Normal,
                                fontSize = 11.sp,
                                color = stageLabelColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1.4f),
                            )
                            Text(
                                text = "${fmtNum(st.meanUs, 2)} µs",
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 11.sp,
                                color = meanColor,
                                textAlign = TextAlign.End,
                                style = TextStyle(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr),
                                modifier = Modifier.width(78.dp),
                            )
                            Text(
                                text = "${fmtNum(st.p99Us, 2)} µs",
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 11.sp,
                                color = p99Color,
                                textAlign = TextAlign.End,
                                style = TextStyle(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr),
                                modifier = Modifier.width(78.dp),
                            )
                        }
                        if (idx < snapshot.stageStats.lastIndex && !isSnapshot) {
                            SubtleDivider(color = SovereignColors.BorderSubtle.copy(alpha = 0.6f))
                        }
                    }
                }
            }
        }

        // Event Mode Toggle (ALL EVENTS vs EXECUTED FILLS) + Pair Filter Chips
        item(key = "pair_filter_chips", contentType = "filters") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LuxuryFilterChip(
                        label = stringResource(R.string.filter_all_events),
                        selected = !fillsOnly,
                        onClick = { fillsOnly = false },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_mode_all"),
                    )
                    LuxuryFilterChip(
                        label = "${stringResource(R.string.filter_executed_fills)} ($fillCountMatchingSymbol)",
                        selected = fillsOnly,
                        onClick = { fillsOnly = true },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_mode_fills"),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LuxuryFilterChip(
                        label = stringResource(R.string.filter_all),
                        selected = selectedSymbol == "ALL",
                        onClick = { selectedSymbol = "ALL" },
                        modifier = Modifier.testTag("filter_chip_all"),
                    )
                    SovereignConfig.TRADING_PAIRS.forEachIndexed { i, sym ->
                        val shortSym = SovereignConfig.BASE_ASSETS[i]
                        LuxuryFilterChip(
                            label = shortSym,
                            selected = selectedSymbol == sym,
                            onClick = { selectedSymbol = sym },
                            modifier = Modifier.testTag("filter_chip_$shortSym"),
                        )
                    }
                }
            }
        }

        // Execution Ring Header
        item(key = "ring_header", contentType = "header") {
            CardSectionHeader(
                title = stringResource(R.string.executions_ring_title),
                badge = {
                    StatusPill(
                        text = "$fillCountMatchingSymbol FILLS / ${symbolFiltered.size}",
                        textColor = if (fillCountMatchingSymbol > 0) SovereignColors.Emerald else SovereignColors.TextSecondary,
                    )
                },
            )
        }

        if (filteredExecutions.isEmpty()) {
            item(key = "empty_exec_card", contentType = "empty") {
                EmptyStateCard(
                    icon = Icons.AutoMirrored.Outlined.ReceiptLong,
                    iconContentDescription = stringResource(R.string.cd_empty_state_icon),
                    title = stringResource(R.string.empty_executions_title),
                    hint = stringResource(R.string.empty_executions_hint),
                    modifier = Modifier.testTag("empty_executions_card"),
                )
            }
        } else {
            items(filteredExecutions, key = { it.id }, contentType = { "execution_row" }) { entry ->
                ExecutionEntryRow(entry)
            }
        }

        // Recent Engine Event Console
        if (snapshot.recentEvents.isNotEmpty()) {
            item(key = "event_console_card", contentType = "console") {
                GlassCard(modifier = Modifier.testTag("event_console_card")) {
                    CardSectionHeader(title = "Actor Event Console")
                    RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                        snapshot.recentEvents.take(10).forEachIndexed { idx, ev ->
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = "• $ev",
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 11.sp,
                                    color = SovereignColors.TextSecondary,
                                    style = TextStyle(textDirection = TextDirection.Ltr),
                                    modifier = Modifier.padding(vertical = 3.dp),
                                )
                            }
                            if (idx < snapshot.recentEvents.take(10).lastIndex) {
                                SubtleDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LuxuryFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = SovereignShapeTokens.PillShape
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor = if (selected) SovereignColors.EmeraldChipSelected else SovereignColors.SurfaceRaised
    val borderColor = if (selected) SovereignColors.Emerald else SovereignColors.BorderSubtle
    val textColor = if (selected) SovereignColors.Emerald else SovereignColors.TextSecondary

    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(shape)
            .background(bgColor, shape)
            .border(BorderStroke(1.dp, borderColor), shape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = SovereignColors.Emerald),
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontFamily = JetBrainsMonoFamily,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = 11.sp,
            letterSpacing = 0.8.sp,
            color = textColor,
            maxLines = 1,
            style = TextStyle(textDirection = TextDirection.Ltr),
        )
    }
}

private fun isExecutedFillAction(action: String): Boolean =
    action == "BUY_FILLED" ||
        action == "TP0_PLACED" ||
        action == "EXIT_FILLED" ||
        action == "CIRCUIT_BREAKER" ||
        action == "DWARF_RECYCLE"

@Composable
private fun ExecutionEntryRow(entry: ExecutionLogUiEntry) {
    val isBuy = entry.side == "BUY"
    val isCollar = entry.orderType == "COLLAR_IOC"
    val sideColor = if (isBuy) SovereignColors.Champagne else SovereignColors.Emerald
    val (lifecycleLabel, lifecycleColor) = when (entry.action) {
        "QUOTE_PLACED" -> "PLACED BID" to SovereignColors.TextSecondary
        "TOPUP_PLACED" -> "TOP-UP BID" to SovereignColors.Champagne
        "BUY_FILLED" -> "FILLED BUY" to SovereignColors.EmeraldBright
        "TP0_PLACED" -> "TP0 TRAP" to SovereignColors.Champagne
        "EXIT_FILLED" -> "FILLED SELL" to SovereignColors.Emerald
        "ADVERSE_CANCEL" -> "EVICTED" to SovereignColors.Warning
        "STALE_CANCEL" -> "EXPIRED" to SovereignColors.TextMuted
        "BENIGN_REQUOTE" -> "REQUOTED" to SovereignColors.TextSecondary
        "EXIT_REQUOTE" -> "EXIT RATCHET" to SovereignColors.Emerald
        "DWARF_RECYCLE" -> "FAST RECYCLE" to SovereignColors.Warning
        "CIRCUIT_BREAKER" -> "CB COLLAR" to SovereignColors.Negative
        "HARVEST_LOCK" -> "HARVEST 1-SLOT" to SovereignColors.GoldSoft
        else -> (if (isCollar) "COLLAR_IOC" else "0% MAKER") to SovereignColors.Emerald
    }
    val borderBrush = when (entry.action) {
        "BUY_FILLED", "EXIT_FILLED" -> ExecFillBorderBrush
        "CIRCUIT_BREAKER" -> ExecCbBorderBrush
        else -> SovereignColors.BorderGlassBrush
    }
    val pnlColor = when {
        entry.profitUsdt > 1e-12 -> SovereignColors.Positive
        entry.profitUsdt < -1e-12 -> SovereignColors.Negative
        else -> SovereignColors.Neutral
    }
    GlassCard(borderBrush = borderBrush) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
            ) {
                StatusPill(entry.side, sideColor)
                Text(
                    text = entry.symbol,
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = SovereignColors.TextPrimary,
                    style = TextStyle(textDirection = TextDirection.Ltr),
                )
                StatusPill(
                    text = lifecycleLabel,
                    textColor = lifecycleColor,
                    pulsingDot = entry.action == "BUY_FILLED" || entry.action == "EXIT_FILLED",
                )
            }
            Text(
                text = fmtTimeHms(entry.timestampMs),
                fontFamily = JetBrainsMonoFamily,
                fontSize = 11.sp,
                color = SovereignColors.TextMuted,
                style = TextStyle(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = entry.detail,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = InterFamily,
                    fontSize = 12.sp,
                    textDirection = TextDirection.Ltr,
                ),
                color = SovereignColors.TextSecondary,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp),
            )
            if (entry.profitUsdt != 0.0) {
                LtrNumber(
                    text = fmtNum(entry.profitUsdt, 4, signed = true),
                    unit = fmtParenPct(entry.profitPct, 2, signed = true),
                    numericValue = entry.profitUsdt,
                    baseColor = pnlColor,
                    muteWhenZero = true,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.End,
                )
            } else {
                Text(
                    text = if (isCollar) "COLLAR_IOC" else "0% MAKER",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp,
                    color = if (isCollar) SovereignColors.Negative else SovereignColors.TextMuted,
                    style = TextStyle(textDirection = TextDirection.Ltr),
                )
            }
        }
    }
}
