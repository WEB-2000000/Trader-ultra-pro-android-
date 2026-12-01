package com.sovereign.protocol.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.R
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.engine.PositionUiSnapshot
import com.sovereign.protocol.quant.SupervisorRegime
import com.sovereign.protocol.ui.theme.InterFamily
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.PlayfairDisplayFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.util.Locale
import kotlin.math.abs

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
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Status & Regime Ribbon
        item(key = "status_ribbon", contentType = "ribbon") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val regimeColor = when (snapshot.supervisorRegime) {
                    SupervisorRegime.TRENDING -> SovereignColors.Emerald
                    SupervisorRegime.RANGING -> SovereignColors.Champagne
                    SupervisorRegime.TOXIC_HALT -> SovereignColors.Negative
                }
                StatusPill("REGIME: ${snapshot.supervisorRegime.name}", regimeColor)
                StatusPill(
                    text = if (snapshot.feedMode == "DUAL_LEAD") stringResource(R.string.feed_dual_lead)
                    else stringResource(R.string.feed_mexc_standalone),
                    textColor = if (snapshot.feedMode == "DUAL_LEAD") SovereignColors.Emerald else SovereignColors.Warning,
                )
                StatusPill(
                    text = if (snapshot.brainPersisted) "BRAIN: PERSISTED" else "BRAIN: ONLINE-RLS",
                    textColor = SovereignColors.GoldSoft,
                )
                StatusPill(
                    text = if (snapshot.riskOffActive) "RISK-OFF" else String.format(Locale.US, "BREADTH %.0f%%", snapshot.marketBreadth * 100.0),
                    textColor = when {
                        snapshot.riskOffActive -> SovereignColors.Negative
                        snapshot.marketBreadth > 0.0 -> SovereignColors.Emerald
                        else -> SovereignColors.TextSecondary
                    },
                )
                if (snapshot.btcShieldBlocked) {
                    StatusPill("BTC SHIELD", SovereignColors.Negative)
                }
                if (snapshot.globalStopShieldActive) {
                    StatusPill("GLOBAL SHIELD 90S", SovereignColors.Warning)
                }
                if (snapshot.genesisWarmup) {
                    StatusPill("${stringResource(R.string.warmup_label)} ${snapshot.genesisWarmupRemainingSec}s", SovereignColors.Warning)
                }
                if (snapshot.harvestModeActive) {
                    StatusPill(stringResource(R.string.harvest_mode_badge), SovereignColors.Emerald)
                }
                if (snapshot.kpis.circuitBreakerTriggered) {
                    StatusPill(stringResource(R.string.circuit_breaker_badge), SovereignColors.Negative)
                }
                if (snapshot.halted) {
                    StatusPill(stringResource(R.string.halted_badge), SovereignColors.Negative)
                }
            }
        }

        // Hero Card: 4-Bucket Balance Conservation & Equity
        item(key = "portfolio_card", contentType = "hero") {
            val kpi = snapshot.kpis
            val pnlColor = when {
                kpi.netPnlUsdt > 1e-12 -> SovereignColors.Positive
                kpi.netPnlUsdt < -1e-12 -> SovereignColors.Negative
                else -> SovereignColors.Neutral
            }
            val conservationColor = if (kpi.accountingInvariantOk) SovereignColors.Positive else SovereignColors.Negative

            GlassCard(
                modifier = Modifier.testTag("portfolio_equity_card"),
                borderBrush = if (kpi.circuitBreakerTriggered) {
                    Brush.linearGradient(listOf(SovereignColors.Negative, SovereignColors.Negative.copy(alpha = 0.25f)))
                } else {
                    SovereignColors.BorderGlassBrush
                },
                glowColor = if (kpi.circuitBreakerTriggered) SovereignColors.NegativeGlow else SovereignColors.EmeraldGlow,
                showHeroRadialGlow = true,
            ) {
                CardSectionHeader(
                    title = stringResource(R.string.card_portfolio_title),
                    badge = {
                        StatusPill(
                            text = String.format(Locale.US, "Δ %.4f", kpi.balanceConservationErrorUsdt),
                            textColor = conservationColor,
                        )
                    },
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.label_total_equity),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = InterFamily,
                                fontSize = 12.sp,
                            ),
                            color = SovereignColors.TextSecondary,
                        )
                        Spacer(Modifier.height(2.dp))
                        HeroEquityAmount(amount = kpi.totalEquityUsdt)
                    }

                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = stringResource(R.string.label_net_pnl),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = InterFamily,
                                fontSize = 12.sp,
                            ),
                            color = SovereignColors.TextSecondary,
                        )
                        Spacer(Modifier.height(4.dp))
                        LtrNumber(
                            text = String.format(Locale.US, "%+.4f", kpi.netPnlUsdt),
                            unit = String.format(Locale.US, "(%+.2f%%)", kpi.netPnlPct),
                            numericValue = kpi.netPnlUsdt,
                            baseColor = pnlColor,
                            muteWhenZero = true,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.End,
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                SubtleDivider()
                Spacer(Modifier.height(14.dp))

                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MetricCell(
                            label = stringResource(R.string.label_free_usdt),
                            value = fmtUsdt(kpi.freeUsdt, 3),
                            valueColor = SovereignColors.TextPrimary,
                            numericValue = kpi.freeUsdt,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_locked_usdt),
                            value = fmtUsdt(kpi.lockedOrderUsdt, 3),
                            valueColor = if (kpi.lockedOrderUsdt > 1e-9) SovereignColors.Warning else SovereignColors.Neutral,
                            numericValue = kpi.lockedOrderUsdt,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_asset_value),
                            value = fmtUsdt(kpi.openCryptoExposureUsdt, 3),
                            valueColor = if (kpi.openCryptoExposureUsdt > 1e-9) SovereignColors.Emerald else SovereignColors.Neutral,
                            numericValue = kpi.openCryptoExposureUsdt,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    SubtleDivider()
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MetricCell(
                            label = stringResource(R.string.label_realized_pnl),
                            value = String.format(Locale.US, "%+.4f", kpi.realizedPnlUsdt),
                            valueColor = if (kpi.realizedPnlUsdt > 1e-12) SovereignColors.Positive else if (kpi.realizedPnlUsdt < -1e-12) SovereignColors.Negative else SovereignColors.Neutral,
                            numericValue = kpi.realizedPnlUsdt,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_unrealized_pnl),
                            value = String.format(Locale.US, "%+.4f", kpi.unrealizedPnlUsdt),
                            valueColor = if (kpi.unrealizedPnlUsdt > 1e-12) SovereignColors.Positive else if (kpi.unrealizedPnlUsdt < -1e-12) SovereignColors.Negative else SovereignColors.Neutral,
                            numericValue = kpi.unrealizedPnlUsdt,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_drawdown),
                            value = String.format(Locale.US, "%.2f%%", kpi.drawdownPct),
                            unit = "/ 3.00%",
                            valueColor = when {
                                kpi.drawdownPct >= 2.0 -> SovereignColors.Negative
                                kpi.drawdownPct > 0.0 -> SovereignColors.Warning
                                else -> SovereignColors.Neutral
                            },
                            numericValue = kpi.drawdownPct,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // Profit-Lock Ratchet & Kelly + Bayesian HMM + 6D RLS Brain
        item(key = "ratchet_and_brain", contentType = "cards") {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val wide = maxWidth >= 680.dp
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                        ProfitLockCard(snapshot, Modifier.weight(1f))
                        BayesianBrainCard(snapshot, Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                        ProfitLockCard(snapshot, Modifier.fillMaxWidth())
                        BayesianBrainCard(snapshot, Modifier.fillMaxWidth())
                    }
                }
            }
        }

        // Maker Execution Summary Card
        item(key = "maker_telemetry_card", contentType = "telemetry") {
            val ex = snapshot.execStats
            GlassCard(modifier = Modifier.testTag("maker_telemetry_card")) {
                CardSectionHeader(
                    title = "0% LIMIT_MAKER Execution Telemetry",
                    badge = {
                        StatusPill(
                            text = "SLOTS ${ex.activeSlotCount}/${ex.maxSlots}",
                            textColor = if (ex.activeSlotCount > 0) SovereignColors.Emerald else SovereignColors.Champagne,
                        )
                    },
                )
                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MetricCell(
                            label = "Placed / Filled",
                            value = "${ex.totalOrdersPlaced} / ${ex.totalFilledOrders}",
                            valueColor = if (ex.totalOrdersPlaced == 0) SovereignColors.Neutral else SovereignColors.TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = "Fill Rate",
                            value = String.format(Locale.US, "%.1f", ex.fillRatePct),
                            unit = "%",
                            valueColor = if (ex.fillRatePct > 0.0) SovereignColors.Emerald else SovereignColors.Neutral,
                            numericValue = ex.fillRatePct,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = "Slippage",
                            value = String.format(Locale.US, "%+.2f", ex.avgSlippageBps),
                            unit = "bps",
                            valueColor = when {
                                ex.avgSlippageBps < -1e-9 -> SovereignColors.Emerald
                                ex.avgSlippageBps > 1e-9 -> SovereignColors.Warning
                                else -> SovereignColors.Neutral
                            },
                            numericValue = ex.avgSlippageBps,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    SubtleDivider()
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MetricCell(
                            label = "Adv Cancels",
                            value = "${ex.totalAdverseCancels}",
                            unit = String.format(Locale.US, "(%.1f%%)", ex.adverseCancelRatePct),
                            valueColor = if (ex.totalAdverseCancels > 0) SovereignColors.Warning else SovereignColors.Neutral,
                            numericValue = ex.totalAdverseCancels.toDouble(),
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = "Cancel:Fill",
                            value = String.format(Locale.US, "%.1f", ex.cancelToFillRatio),
                            unit = "x",
                            valueColor = if (ex.cancelToFillRatio > 0.0) SovereignColors.TextPrimary else SovereignColors.Neutral,
                            numericValue = ex.cancelToFillRatio,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = "W / L Waves",
                            value = "${snapshot.waveWins} / ${snapshot.waveLosses}",
                            valueColor = if (snapshot.waveWins + snapshot.waveLosses == 0) SovereignColors.Neutral else SovereignColors.TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // C++20 NEON Shadow Kernel Comparison Card
        item(key = "shadow_kernel_card", contentType = "shadow_kernel") {
            val sk = snapshot.shadowKernel
            val skRegimeColor = when (sk.regimeCode) {
                2 -> SovereignColors.Negative
                1 -> SovereignColors.Warning
                else -> if (sk.nativeLoaded && sk.shadowEnabled) SovereignColors.Emerald else SovereignColors.Neutral
            }
            val skBadgeText = when {
                !sk.nativeLoaded -> "JVM FALLBACK"
                !sk.shadowEnabled -> "KOTLIN FALLBACK"
                else -> "PRIMARY ${sk.regimeLabel}"
            }
            val skDeltaOk = sk.conservationDeltaUsd < 0.001

            GlassCard(
                modifier = Modifier.testTag("shadow_kernel_card"),
                borderBrush = if (sk.regimeCode == 2) {
                    Brush.linearGradient(listOf(SovereignColors.Negative, SovereignColors.Negative.copy(alpha = 0.25f)))
                } else {
                    SovereignColors.BorderGlassBrush
                },
            ) {
                CardSectionHeader(
                    title = stringResource(R.string.card_shadow_kernel_title),
                    badge = {
                        StatusPill(
                            text = skBadgeText,
                            textColor = skRegimeColor,
                            pulsingDot = sk.nativeLoaded && sk.shadowEnabled && sk.totalTicks > 0L,
                        )
                    },
                )
                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MetricCell(
                            label = stringResource(R.string.label_shadow_parity),
                            value = String.format(Locale.US, "%.1f%%", sk.parityScorePct),
                            unit = String.format(Locale.US, "(%.1fbps)", sk.parityAvgBps),
                            valueColor = if (sk.nativeLoaded && sk.totalTicks > 0L) SovereignColors.Emerald else SovereignColors.Neutral,
                            numericValue = sk.parityScorePct,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_shadow_p99),
                            value = if (sk.hotP99Ns > 0L) "${sk.hotP99Ns}" else "0",
                            unit = "ns",
                            valueColor = if (sk.hotP99Ns in 1L..7_999L) SovereignColors.Emerald else if (sk.hotP99Ns >= 8_000L) SovereignColors.Warning else SovereignColors.Neutral,
                            numericValue = sk.hotP99Ns.toDouble(),
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_shadow_snap),
                            value = String.format(Locale.US, "%.1f", sk.snapshotUs),
                            unit = "µs",
                            valueColor = if (sk.snapshotUs > 0.0 && sk.snapshotUs < 1000.0) SovereignColors.Champagne else SovereignColors.Neutral,
                            numericValue = sk.snapshotUs,
                            muteWhenZero = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    SubtleDivider()
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MetricCell(
                            label = stringResource(R.string.label_shadow_tox),
                            value = String.format(Locale.US, "%.2f / %.2f", sk.maxVpin, sk.maxPTox),
                            valueColor = if (sk.maxPTox >= 0.72) SovereignColors.Negative else if (sk.maxVpin > 0.0 || sk.maxPTox > 0.0) SovereignColors.TextPrimary else SovereignColors.Neutral,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_shadow_rvga),
                            value = "${sk.rVgaUpdates} / ${sk.totalTicks}",
                            valueColor = if (sk.totalTicks > 0L) SovereignColors.TextPrimary else SovereignColors.Neutral,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_shadow_delta),
                            value = String.format(Locale.US, "%.4f", sk.conservationDeltaUsd),
                            valueColor = if (skDeltaOk) SovereignColors.Positive else SovereignColors.Negative,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // Active Spot Positions Header
        item(key = "positions_header", contentType = "header") {
            CardSectionHeader(
                title = stringResource(R.string.card_active_positions_title),
                badge = {
                    StatusPill(
                        text = "${snapshot.positions.size} OPEN",
                        textColor = if (snapshot.positions.isNotEmpty()) SovereignColors.Emerald else SovereignColors.TextSecondary,
                    )
                },
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        if (snapshot.positions.isEmpty()) {
            item(key = "positions_empty", contentType = "empty") {
                EmptyStateCard(
                    icon = Icons.Outlined.AccountBalanceWallet,
                    iconContentDescription = stringResource(R.string.cd_empty_state_icon),
                    title = stringResource(R.string.empty_positions_title),
                    hint = stringResource(R.string.empty_positions_hint),
                    modifier = Modifier.testTag("empty_positions_card"),
                )
            }
        } else {
            items(snapshot.positions, key = { it.symbol }, contentType = { "position" }) { pos ->
                ActivePositionCard(pos)
            }
        }
    }
}

@Composable
private fun HeroEquityAmount(amount: Double) {
    val safeAmount = if (amount.isFinite()) amount else 0.0
    val formatted = String.format(Locale.US, "%.4f", safeAmount)
    val dotIdx = formatted.indexOf('.')
    val wholePart = if (dotIdx >= 0) formatted.substring(0, dotIdx) else formatted
    val fracPart = if (dotIdx >= 0) formatted.substring(dotIdx) else ".0000"

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        val text = buildAnnotatedString {
            withStyle(
                SpanStyle(
                    fontFamily = PlayfairDisplayFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 40.sp,
                    color = SovereignColors.TextPrimary,
                ),
            ) {
                append("$")
                append(wholePart)
            }
            withStyle(
                SpanStyle(
                    fontFamily = PlayfairDisplayFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 27.sp,
                    color = SovereignColors.Champagne,
                ),
            ) {
                append(fracPart)
            }
        }
        Text(
            text = text,
            maxLines = 1,
            softWrap = false,
            style = TextStyle(
                textDirection = TextDirection.Ltr,
                shadow = Shadow(
                    color = SovereignColors.EmeraldBright.copy(alpha = 0.28f),
                    offset = Offset(0f, 0f),
                    blurRadius = 22f,
                ),
            ),
        )
    }
}

@Composable
private fun ProfitLockCard(snapshot: EngineSnapshot, modifier: Modifier) {
    val pl = snapshot.profitLock
    GlassCard(modifier = modifier.testTag("profit_lock_card")) {
        CardSectionHeader(
            title = stringResource(R.string.card_profit_lock_title),
            badge = {
                StatusPill(
                    text = String.format(Locale.US, "Γ_vel %.2fx", pl.velocityMultiplier),
                    textColor = SovereignColors.Emerald,
                    uppercase = false,
                )
            },
        )
        RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCell(
                    label = stringResource(R.string.label_profit_floor),
                    value = fmtUsdt(pl.lockedProfitFloorUsdt, 3),
                    valueColor = SovereignColors.Emerald,
                    numericValue = pl.lockedProfitFloorUsdt,
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = stringResource(R.string.label_active_cushion),
                    value = fmtUsdt(pl.activeCushionUsdt, 3),
                    valueColor = SovereignColors.Champagne,
                    numericValue = pl.activeCushionUsdt,
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = stringResource(R.string.label_risk_throttle),
                    value = String.format(Locale.US, "%.2f", pl.riskThrottleFactor),
                    unit = "x",
                    valueColor = SovereignColors.TextPrimary,
                    numericValue = pl.riskThrottleFactor,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(10.dp))
            SubtleDivider()
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCell(
                    label = "HWM Equity",
                    value = fmtUsdt(pl.realizedEquityHwmUsdt, 3),
                    valueColor = SovereignColors.TextPrimary,
                    numericValue = pl.realizedEquityHwmUsdt,
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = "Next Lock @",
                    value = fmtUsdt(pl.nextProfitLockTargetUsdt, 2),
                    valueColor = SovereignColors.TextSecondary,
                    numericValue = pl.nextProfitLockTargetUsdt,
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = "Loss Streak",
                    value = "${pl.consecutiveLossStreak}",
                    valueColor = if (pl.consecutiveLossStreak > 0) SovereignColors.Warning else SovereignColors.Neutral,
                    numericValue = pl.consecutiveLossStreak.toDouble(),
                    muteWhenZero = true,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun BayesianBrainCard(snapshot: EngineSnapshot, modifier: Modifier) {
    val b = snapshot.brainDiagnostics
    GlassCard(modifier = modifier.testTag("bayesian_brain_card")) {
        CardSectionHeader(
            title = stringResource(R.string.card_bayesian_brain_title),
            badge = {
                StatusPill(
                    text = "Next ${snapshot.nextSupervisorRunInSec}s",
                    textColor = SovereignColors.Champagne,
                )
            },
        )
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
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
                style = TextStyle(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr),
            )
        }
        Spacer(Modifier.height(8.dp))
        HmmBeliefBar(
            trending = b.beliefs.trending.toFloat().coerceIn(0f, 1f),
            ranging = b.beliefs.ranging.toFloat().coerceIn(0f, 1f),
            toxic = b.beliefs.toxicHalt.toFloat().coerceIn(0f, 1f),
        )
        Spacer(Modifier.height(12.dp))
        RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val edgeColor = when {
                    b.edgeScore > 1e-12 -> SovereignColors.Positive
                    b.edgeScore < -1e-12 -> SovereignColors.Negative
                    else -> SovereignColors.Neutral
                }
                MetricCell(
                    label = stringResource(R.string.label_edge_score),
                    value = fmtNum(b.edgeScore, 2, signed = true),
                    valueColor = edgeColor,
                    numericValue = b.edgeScore,
                    muteWhenZero = true,
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = stringResource(R.string.label_entropy),
                    value = fmtNum(b.orderflowEntropy, 2),
                    valueColor = SovereignColors.TextPrimary,
                    numericValue = b.orderflowEntropy,
                    muteWhenZero = true,
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = stringResource(R.string.label_surprise),
                    value = fmtNum(b.klSurprise, 3),
                    valueColor = if (abs(b.klSurprise) > 1e-9) SovereignColors.Warning else SovereignColors.Neutral,
                    numericValue = b.klSurprise,
                    muteWhenZero = true,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = snapshot.supervisorRationale,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = InterFamily,
                fontSize = 12.sp,
                textDirection = TextDirection.Ltr,
            ),
            color = SovereignColors.TextSecondary,
        )
    }
}

@Composable
private fun HmmBeliefBar(
    trending: Float,
    ranging: Float,
    toxic: Float,
) {
    val total = (trending + ranging + toxic).coerceAtLeast(0.001f)
    val tFrac = (trending / total).coerceIn(0f, 1f)
    val rFrac = (ranging / total).coerceIn(0f, 1f)
    val xFrac = (toxic / total).coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(50))
                .background(SovereignColors.SwitchTrackOff),
        ) {
            val w = size.width
            val h = size.height
            val tWidth = w * tFrac
            val rWidth = w * rFrac
            val xWidth = w * xFrac

            if (tWidth > 0f) {
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        listOf(SovereignColors.EmeraldDeep, SovereignColors.Emerald, SovereignColors.EmeraldBright),
                        startX = 0f,
                        endX = tWidth.coerceAtLeast(1f),
                    ),
                    topLeft = Offset.Zero,
                    size = Size(tWidth, h),
                    cornerRadius = CornerRadius(h / 2f, h / 2f),
                )
            }
            if (rWidth > 0f) {
                drawRect(
                    color = SovereignColors.GoldSoft.copy(alpha = 0.72f),
                    topLeft = Offset(tWidth, 0f),
                    size = Size(rWidth, h),
                )
            }
            if (xWidth > 0f) {
                drawRect(
                    color = SovereignColors.Negative.copy(alpha = 0.85f),
                    topLeft = Offset(tWidth + rWidth, 0f),
                    size = Size(xWidth, h),
                )
            }
        }
        // Glowing dot marker at the trending belief boundary
        Canvas(modifier = Modifier.fillMaxWidth().height(14.dp)) {
            val dotX = (size.width * tFrac).coerceIn(7.dp.toPx(), size.width - 7.dp.toPx())
            val dotY = size.height / 2f
            drawCircle(
                color = SovereignColors.EmeraldGlow,
                radius = 7.dp.toPx(),
                center = Offset(dotX, dotY),
            )
            drawCircle(
                color = SovereignColors.EmeraldBright,
                radius = 3.5.dp.toPx(),
                center = Offset(dotX, dotY),
            )
        }
    }
}

@Composable
private fun ActivePositionCard(pos: PositionUiSnapshot) {
    val pnlColor = when {
        pos.unrealizedPnlUsdt > 1e-12 -> SovereignColors.Positive
        pos.unrealizedPnlUsdt < -1e-12 -> SovereignColors.Negative
        else -> SovereignColors.Neutral
    }
    GlassCard(
        modifier = Modifier.testTag("position_card_${pos.baseAsset}"),
        borderBrush = if (pos.breakevenLocked) {
            Brush.linearGradient(listOf(SovereignColors.Emerald, SovereignColors.Emerald.copy(alpha = 0.25f)))
        } else {
            SovereignColors.BorderGlassBrush
        },
    ) {
        CardSectionHeader(
            title = "${pos.symbol} • ${pos.exitStageLabel}",
            badge = {
                StatusPill(
                    text = if (pos.breakevenLocked) "BE LOCKED" else "${pos.holdDurationSec}s HOLD",
                    textColor = if (pos.breakevenLocked) SovereignColors.Emerald else SovereignColors.Warning,
                )
            },
        )
        RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCell(
                    label = "Entry / Mark",
                    value = "${fmtPrice(pos.avgEntryPrice)} / ${fmtPrice(pos.currentPrice)}",
                    modifier = Modifier.weight(1.4f),
                )
                MetricCell(
                    label = "Value",
                    value = fmtUsdt(pos.marketValueUsdt, 2),
                    numericValue = pos.marketValueUsdt,
                    modifier = Modifier.weight(0.8f),
                )
                MetricCell(
                    label = "uPnL",
                    value = String.format(Locale.US, "%+.3f", pos.unrealizedPnlUsdt),
                    unit = String.format(Locale.US, "(%+.2f%%)", pos.unrealizedPnlPct),
                    valueColor = pnlColor,
                    numericValue = pos.unrealizedPnlUsdt,
                    muteWhenZero = true,
                    alignEnd = true,
                    modifier = Modifier.weight(1.2f),
                )
            }
        }
    }
}
