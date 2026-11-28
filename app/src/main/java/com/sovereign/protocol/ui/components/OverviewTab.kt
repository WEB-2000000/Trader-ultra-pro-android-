package com.sovereign.protocol.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.R
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.engine.PositionUiSnapshot
import com.sovereign.protocol.quant.SupervisorRegime
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OverviewTab(
    snapshot: EngineSnapshot,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("overview_tab_list"),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Status & Regime Ribbon
        item(key = "status_ribbon") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val (regimeColor, regimeBg) = when (snapshot.supervisorRegime) {
                    SupervisorRegime.TRENDING -> SovereignColors.Emerald to SovereignColors.EmeraldDim
                    SupervisorRegime.RANGING -> SovereignColors.Cyan to SovereignColors.CyanDim
                    SupervisorRegime.TOXIC_HALT -> SovereignColors.Crimson to SovereignColors.CrimsonDim
                }
                StatusPill("REGIME: ${snapshot.supervisorRegime.name}", regimeColor, regimeBg)
                StatusPill(
                    text = if (snapshot.feedMode == "DUAL_LEAD") stringResource(R.string.feed_dual_lead)
                    else stringResource(R.string.feed_mexc_standalone),
                    textColor = if (snapshot.feedMode == "DUAL_LEAD") SovereignColors.Emerald else SovereignColors.Amber,
                    bgColor = if (snapshot.feedMode == "DUAL_LEAD") SovereignColors.EmeraldDim else SovereignColors.AmberDim,
                )
                StatusPill(
                    text = if (snapshot.brainPersisted) "BRAIN: PERSISTED" else "BRAIN: ONLINE-RLS",
                    textColor = SovereignColors.Violet,
                    bgColor = SovereignColors.VioletDim,
                )
                StatusPill(
                    text = if (snapshot.riskOffActive) "RISK-OFF" else String.format(Locale.US, "BREADTH %.0f%%", snapshot.marketBreadth * 100.0),
                    textColor = if (snapshot.riskOffActive) SovereignColors.Crimson else SovereignColors.Emerald,
                    bgColor = if (snapshot.riskOffActive) SovereignColors.CrimsonDim else SovereignColors.EmeraldDim,
                )
                if (snapshot.btcShieldBlocked) {
                    StatusPill("BTC SHIELD", SovereignColors.Crimson, SovereignColors.CrimsonDim)
                }
                if (snapshot.globalStopShieldActive) {
                    StatusPill("GLOBAL SHIELD 90S", SovereignColors.Amber, SovereignColors.AmberDim)
                }
                if (snapshot.genesisWarmup) {
                    StatusPill("${stringResource(R.string.warmup_label)} ${snapshot.genesisWarmupRemainingSec}s", SovereignColors.Amber, SovereignColors.AmberDim)
                }
                if (snapshot.harvestModeActive) {
                    StatusPill(stringResource(R.string.harvest_mode_badge), SovereignColors.Emerald, SovereignColors.EmeraldDim)
                }
                if (snapshot.kpis.circuitBreakerTriggered) {
                    StatusPill(stringResource(R.string.circuit_breaker_badge), SovereignColors.Crimson, SovereignColors.CrimsonDim)
                }
                if (snapshot.halted) {
                    StatusPill(stringResource(R.string.halted_badge), SovereignColors.Crimson, SovereignColors.CrimsonDim)
                }
            }
        }

        // 4-Bucket Balance Conservation & Equity Card
        item(key = "portfolio_card") {
            val kpi = snapshot.kpis
            val pnlColor = if (kpi.netPnlUsdt >= 0.0) SovereignColors.Emerald else SovereignColors.Crimson
            val conservationColor = if (kpi.accountingInvariantOk) SovereignColors.Emerald else SovereignColors.Crimson
            TerminalCard(
                modifier = Modifier.testTag("portfolio_equity_card"),
                accentBorder = if (kpi.circuitBreakerTriggered) SovereignColors.Crimson else SovereignColors.BorderSubtle,
            ) {
                CardSectionHeader(
                    title = stringResource(R.string.card_portfolio_title),
                    badge = {
                        StatusPill(
                            text = String.format(Locale.US, "Δ %.4f", kpi.balanceConservationErrorUsdt),
                            textColor = conservationColor,
                            bgColor = if (kpi.accountingInvariantOk) SovereignColors.EmeraldDim else SovereignColors.CrimsonDim,
                        )
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column {
                        Text(
                            text = stringResource(R.string.label_total_equity),
                            style = MaterialTheme.typography.bodySmall,
                            color = SovereignColors.TextMuted,
                        )
                        Text(
                            text = fmtUsdt(kpi.totalEquityUsdt, 4),
                            fontFamily = JetBrainsMonoFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 26.sp,
                            color = SovereignColors.TextPrimary,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = stringResource(R.string.label_net_pnl),
                            style = MaterialTheme.typography.bodySmall,
                            color = SovereignColors.TextMuted,
                        )
                        Text(
                            text = String.format(Locale.US, "%+.4f (%+.2f%%)", kpi.netPnlUsdt, kpi.netPnlPct),
                            fontFamily = JetBrainsMonoFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            color = pnlColor,
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = SovereignColors.BorderSubtle)
                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricCell(stringResource(R.string.label_free_usdt), fmtUsdt(kpi.freeUsdt, 3), modifier = Modifier.weight(1f))
                    MetricCell(stringResource(R.string.label_locked_usdt), fmtUsdt(kpi.lockedOrderUsdt, 3), SovereignColors.Amber, modifier = Modifier.weight(1f))
                    MetricCell(stringResource(R.string.label_asset_value), fmtUsdt(kpi.openCryptoExposureUsdt, 3), SovereignColors.Cyan, modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricCell(
                        stringResource(R.string.label_realized_pnl),
                        String.format(Locale.US, "%+.4f", kpi.realizedPnlUsdt),
                        if (kpi.realizedPnlUsdt >= 0.0) SovereignColors.Emerald else SovereignColors.Crimson,
                        modifier = Modifier.weight(1f),
                    )
                    MetricCell(
                        stringResource(R.string.label_unrealized_pnl),
                        String.format(Locale.US, "%+.4f", kpi.unrealizedPnlUsdt),
                        if (kpi.unrealizedPnlUsdt >= 0.0) SovereignColors.Emerald else SovereignColors.Crimson,
                        modifier = Modifier.weight(1f),
                    )
                    MetricCell(
                        stringResource(R.string.label_drawdown),
                        String.format(Locale.US, "%.2f%% / 3.00%%", kpi.drawdownPct),
                        if (kpi.drawdownPct >= 2.0) SovereignColors.Crimson else SovereignColors.TextPrimary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Dual Cards on Tablet / Stacked on Phone: Profit-Lock Ratchet + Bayesian HMM/RLS Brain
        item(key = "ratchet_and_brain") {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val wide = maxWidth >= 680.dp
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                        ProfitLockCard(snapshot, Modifier.weight(1f))
                        BayesianBrainCard(snapshot, Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                        ProfitLockCard(snapshot, Modifier.fillMaxWidth())
                        BayesianBrainCard(snapshot, Modifier.fillMaxWidth())
                    }
                }
            }
        }

        // Maker Execution Summary Card
        item(key = "maker_telemetry_card") {
            val ex = snapshot.execStats
            TerminalCard(modifier = Modifier.testTag("maker_telemetry_card")) {
                CardSectionHeader(
                    title = "0% LIMIT_MAKER Execution Telemetry",
                    badge = {
                        StatusPill(
                            text = "SLOTS ${ex.activeSlotCount}/${ex.maxSlots}",
                            textColor = SovereignColors.Cyan,
                            bgColor = SovereignColors.CyanDim,
                        )
                    },
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricCell("Placed / Filled", "${ex.totalOrdersPlaced} / ${ex.totalFilledOrders}", modifier = Modifier.weight(1f))
                    MetricCell("Fill Rate", String.format(Locale.US, "%.1f%%", ex.fillRatePct), SovereignColors.Emerald, modifier = Modifier.weight(1f))
                    MetricCell("Slippage", String.format(Locale.US, "%+.2f bps", ex.avgSlippageBps), SovereignColors.Cyan, modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricCell("Adv Cancels", "${ex.totalAdverseCancels} (${String.format(Locale.US, "%.1f%%", ex.adverseCancelRatePct)})", SovereignColors.Amber, modifier = Modifier.weight(1f))
                    MetricCell("Cancel:Fill", String.format(Locale.US, "%.1fx", ex.cancelToFillRatio), modifier = Modifier.weight(1f))
                    MetricCell("W / L Waves", "${snapshot.waveWins} / ${snapshot.waveLosses}", SovereignColors.TextPrimary, modifier = Modifier.weight(1f))
                }
            }
        }

        // Active Spot Positions Header
        item(key = "positions_header") {
            CardSectionHeader(
                title = stringResource(R.string.card_active_positions_title),
                badge = {
                    StatusPill(
                        text = "${snapshot.positions.size} OPEN",
                        textColor = if (snapshot.positions.isNotEmpty()) SovereignColors.Emerald else SovereignColors.TextSecondary,
                        bgColor = if (snapshot.positions.isNotEmpty()) SovereignColors.EmeraldDim else SovereignColors.BgElevated,
                    )
                },
            )
        }

        if (snapshot.positions.isEmpty()) {
            item(key = "positions_empty") {
                TerminalCard(modifier = Modifier.testTag("empty_positions_card")) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AccountBalanceWallet,
                            contentDescription = stringResource(R.string.cd_empty_state_icon),
                            tint = SovereignColors.Cyan,
                            modifier = Modifier.size(28.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.empty_positions_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = SovereignColors.TextPrimary,
                            )
                            Text(
                                text = stringResource(R.string.empty_positions_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = SovereignColors.TextSecondary,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }
            }
        } else {
            items(snapshot.positions, key = { it.symbol }) { pos ->
                ActivePositionCard(pos)
            }
        }
    }
}

@Composable
private fun ProfitLockCard(snapshot: EngineSnapshot, modifier: Modifier) {
    val pl = snapshot.profitLock
    TerminalCard(modifier = modifier.testTag("profit_lock_card")) {
        CardSectionHeader(
            title = stringResource(R.string.card_profit_lock_title),
            badge = {
                StatusPill(
                    text = String.format(Locale.US, "Γ_vel %.2fx", pl.velocityMultiplier),
                    textColor = SovereignColors.Emerald,
                    bgColor = SovereignColors.EmeraldDim,
                )
            },
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell(stringResource(R.string.label_profit_floor), fmtUsdt(pl.lockedProfitFloorUsdt, 3), SovereignColors.Emerald, Modifier.weight(1f))
            MetricCell(stringResource(R.string.label_active_cushion), fmtUsdt(pl.activeCushionUsdt, 3), SovereignColors.Cyan, Modifier.weight(1f))
            MetricCell(stringResource(R.string.label_risk_throttle), String.format(Locale.US, "%.2fx", pl.riskThrottleFactor), modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell("HWM Equity", fmtUsdt(pl.realizedEquityHwmUsdt, 3), modifier = Modifier.weight(1f))
            MetricCell("Next Lock @", fmtUsdt(pl.nextProfitLockTargetUsdt, 2), SovereignColors.TextSecondary, Modifier.weight(1f))
            MetricCell("Loss Streak", "${pl.consecutiveLossStreak}", if (pl.consecutiveLossStreak > 0) SovereignColors.Amber else SovereignColors.TextPrimary, Modifier.weight(1f))
        }
    }
}

@Composable
private fun BayesianBrainCard(snapshot: EngineSnapshot, modifier: Modifier) {
    val b = snapshot.brainDiagnostics
    TerminalCard(modifier = modifier.testTag("bayesian_brain_card")) {
        CardSectionHeader(
            title = stringResource(R.string.card_bayesian_brain_title),
            badge = {
                StatusPill(
                    text = "Next ${snapshot.nextSupervisorRunInSec}s",
                    textColor = SovereignColors.Violet,
                    bgColor = SovereignColors.VioletDim,
                )
            },
        )
        Text(
            text = String.format(
                Locale.US,
                "HMM [T %.0f%% | R %.0f%% | X %.0f%%]",
                b.beliefs.trending * 100.0,
                b.beliefs.ranging * 100.0,
                b.beliefs.toxicHalt * 100.0,
            ),
            fontFamily = JetBrainsMonoFamily,
            fontSize = 11.sp,
            color = SovereignColors.TextSecondary,
        )
        LinearProgressIndicator(
            progress = { b.beliefs.trending.toFloat().coerceIn(0f, 1f) },
            color = SovereignColors.Emerald,
            trackColor = SovereignColors.BgElevated,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp)
                .height(4.dp),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell(stringResource(R.string.label_edge_score), fmtNum(b.edgeScore, 2, signed = true), if (b.edgeScore >= 0.0) SovereignColors.Emerald else SovereignColors.Crimson, Modifier.weight(1f))
            MetricCell(stringResource(R.string.label_entropy), fmtNum(b.orderflowEntropy, 2), SovereignColors.Cyan, Modifier.weight(1f))
            MetricCell(stringResource(R.string.label_surprise), fmtNum(b.klSurprise, 3), SovereignColors.Amber, Modifier.weight(1f))
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = snapshot.supervisorRationale,
            style = MaterialTheme.typography.bodySmall,
            color = SovereignColors.TextMuted,
        )
    }
}

@Composable
private fun ActivePositionCard(pos: PositionUiSnapshot) {
    val pnlColor = if (pos.unrealizedPnlUsdt >= 0.0) SovereignColors.Emerald else SovereignColors.Crimson
    TerminalCard(
        modifier = Modifier.testTag("position_card_${pos.baseAsset}"),
        accentBorder = if (pos.breakevenLocked) SovereignColors.Emerald.copy(alpha = 0.5f) else SovereignColors.BorderActive,
    ) {
        CardSectionHeader(
            title = "${pos.symbol} • ${pos.exitStageLabel}",
            badge = {
                StatusPill(
                    text = if (pos.breakevenLocked) "BE LOCKED" else "${pos.holdDurationSec}s HOLD",
                    textColor = if (pos.breakevenLocked) SovereignColors.Emerald else SovereignColors.Amber,
                    bgColor = if (pos.breakevenLocked) SovereignColors.EmeraldDim else SovereignColors.AmberDim,
                )
            },
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell("Entry / Mark", "${fmtPrice(pos.avgEntryPrice)} / ${fmtPrice(pos.currentPrice)}", modifier = Modifier.weight(1.4f))
            MetricCell("Value", fmtUsdt(pos.marketValueUsdt, 2), modifier = Modifier.weight(0.8f))
            MetricCell("uPnL", String.format(Locale.US, "%+.3f (%+.2f%%)", pos.unrealizedPnlUsdt, pos.unrealizedPnlPct), pnlColor, Modifier.weight(1.2f))
        }
    }
}
