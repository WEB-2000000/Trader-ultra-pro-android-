package com.sovereign.protocol.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.R
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.ExecutionLogUiEntry
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.util.Locale

@Composable
fun ExecutionsTab(
    snapshot: EngineSnapshot,
    modifier: Modifier = Modifier,
) {
    var selectedSymbol by remember { mutableStateOf("ALL") }

    val filteredExecutions = remember(snapshot.recentExecutions, selectedSymbol) {
        if (selectedSymbol == "ALL") {
            snapshot.recentExecutions
        } else {
            snapshot.recentExecutions.filter { it.symbol == selectedSymbol }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("executions_tab"),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Sub-8us Hot-Path StageProfiler Card
        item(key = "stage_profiler_card") {
            val withinTarget = snapshot.meanTickUs <= SovereignConfig.HOT_PATH_TARGET_US
            TerminalCard(
                modifier = Modifier.testTag("stage_profiler_card"),
                accentBorder = if (withinTarget) SovereignColors.Emerald.copy(alpha = 0.4f) else SovereignColors.Amber,
            ) {
                CardSectionHeader(
                    title = stringResource(R.string.profiler_title),
                    badge = {
                        StatusPill(
                            text = if (withinTarget) "SUB-8µs OK" else "BUDGET WARN",
                            textColor = if (withinTarget) SovereignColors.Emerald else SovereignColors.Amber,
                            bgColor = if (withinTarget) SovereignColors.EmeraldDim else SovereignColors.AmberDim,
                        )
                    },
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricCell(stringResource(R.string.label_mean_tick_latency), "${fmtNum(snapshot.meanTickUs, 2)} µs", if (withinTarget) SovereignColors.Emerald else SovereignColors.Amber, Modifier.weight(1f))
                    MetricCell(stringResource(R.string.label_p99_tick_latency), "${fmtNum(snapshot.p99TickUs, 2)} µs", SovereignColors.Cyan, Modifier.weight(1f))
                    MetricCell(stringResource(R.string.label_snapshot_budget), "${fmtNum(snapshot.snapshotUs, 1)} / 1000µs", SovereignColors.Violet, Modifier.weight(1.2f))
                    MetricCell(stringResource(R.string.label_total_ticks), "${snapshot.totalHotTicks}", modifier = Modifier.weight(0.9f))
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = SovereignColors.BorderSubtle)
                Spacer(Modifier.height(6.dp))
                snapshot.stageStats.forEach { st ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = st.stageName,
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 10.sp,
                            color = SovereignColors.TextSecondary,
                            modifier = Modifier.weight(1.3f),
                        )
                        Text(
                            text = String.format(Locale.US, "mean=%.2fµs  p99=%.2fµs", st.meanUs, st.p99Us),
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 10.sp,
                            color = if (st.meanUs <= st.budgetUs) SovereignColors.Emerald else SovereignColors.Amber,
                        )
                    }
                }
            }
        }

        // Pair Filter Chips
        item(key = "pair_filter_chips") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = selectedSymbol == "ALL",
                    onClick = { selectedSymbol = "ALL" },
                    label = { Text(stringResource(R.string.filter_all), fontFamily = JetBrainsMonoFamily, fontSize = 11.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = SovereignColors.EmeraldDim,
                        selectedLabelColor = SovereignColors.Emerald,
                    ),
                    modifier = Modifier.testTag("filter_chip_all"),
                )
                SovereignConfig.TRADING_PAIRS.forEachIndexed { i, sym ->
                    val shortSym = SovereignConfig.BASE_ASSETS[i]
                    FilterChip(
                        selected = selectedSymbol == sym,
                        onClick = { selectedSymbol = sym },
                        label = { Text(shortSym, fontFamily = JetBrainsMonoFamily, fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = SovereignColors.CyanDim,
                            selectedLabelColor = SovereignColors.Cyan,
                        ),
                        modifier = Modifier.testTag("filter_chip_$shortSym"),
                    )
                }
            }
        }

        // Execution Ring Header
        item(key = "ring_header") {
            CardSectionHeader(
                title = stringResource(R.string.executions_ring_title),
                badge = {
                    StatusPill(
                        text = "${filteredExecutions.size} ENTRIES",
                        textColor = SovereignColors.Cyan,
                        bgColor = SovereignColors.CyanDim,
                    )
                },
            )
        }

        if (filteredExecutions.isEmpty()) {
            item(key = "empty_exec_card") {
                TerminalCard(modifier = Modifier.testTag("empty_executions_card")) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ReceiptLong,
                            contentDescription = stringResource(R.string.cd_empty_state_icon),
                            tint = SovereignColors.Cyan,
                            modifier = Modifier.size(28.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.empty_executions_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = SovereignColors.TextPrimary,
                            )
                            Text(
                                text = stringResource(R.string.empty_executions_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = SovereignColors.TextSecondary,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }
            }
        } else {
            items(filteredExecutions, key = { it.id }) { entry ->
                ExecutionEntryRow(entry)
            }
        }

        // Recent Engine Event Console
        if (snapshot.recentEvents.isNotEmpty()) {
            item(key = "event_console_card") {
                TerminalCard(modifier = Modifier.testTag("event_console_card")) {
                    CardSectionHeader(title = "Actor Event Console")
                    snapshot.recentEvents.take(10).forEach { ev ->
                        Text(
                            text = "• $ev",
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 10.sp,
                            color = SovereignColors.TextSecondary,
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExecutionEntryRow(entry: ExecutionLogUiEntry) {
    val isBuy = entry.side == "BUY"
    val isCollar = entry.orderType == "COLLAR_IOC"
    val sideColor = if (isBuy) SovereignColors.Cyan else SovereignColors.Emerald
    val pnlColor = when {
        entry.profitUsdt > 0.0 -> SovereignColors.Emerald
        entry.profitUsdt < 0.0 -> SovereignColors.Crimson
        else -> SovereignColors.TextSecondary
    }
    TerminalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusPill(entry.side, sideColor, if (isBuy) SovereignColors.CyanDim else SovereignColors.EmeraldDim)
                Text(
                    text = entry.symbol,
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = SovereignColors.TextPrimary,
                )
                StatusPill(
                    text = if (isCollar) "COLLAR_IOC" else "0% MAKER",
                    textColor = if (isCollar) SovereignColors.Crimson else SovereignColors.Emerald,
                    bgColor = if (isCollar) SovereignColors.CrimsonDim else SovereignColors.EmeraldDim,
                )
            }
            Text(
                text = fmtTimeHms(entry.timestampMs),
                fontFamily = JetBrainsMonoFamily,
                fontSize = 10.sp,
                color = SovereignColors.TextMuted,
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = entry.detail,
                style = MaterialTheme.typography.bodySmall,
                color = SovereignColors.TextSecondary,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            if (entry.profitUsdt != 0.0) {
                Text(
                    text = String.format(Locale.US, "%+.4f (%+.2f%%)", entry.profitUsdt, entry.profitPct),
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                    color = pnlColor,
                )
            }
        }
    }
}
