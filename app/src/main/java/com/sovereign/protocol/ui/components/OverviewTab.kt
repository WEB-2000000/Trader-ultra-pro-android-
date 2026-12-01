package com.sovereign.protocol.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import com.sovereign.protocol.config.DataState
import com.sovereign.protocol.config.RestingQuoteUiSnapshot
import com.sovereign.protocol.config.SovereignTelemetryConfig
import com.sovereign.protocol.config.TelemetryHealthLevel
import com.sovereign.protocol.engine.PositionUiSnapshot
import com.sovereign.protocol.quant.SupervisorRegime
import com.sovereign.protocol.ui.theme.InterFamily
import com.sovereign.protocol.ui.theme.PlayfairDisplayFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.util.Locale

private fun healthColor(level: TelemetryHealthLevel): Color = when (level) {
    TelemetryHealthLevel.OPTIMAL -> SovereignColors.Positive
    TelemetryHealthLevel.WARNING -> SovereignColors.Warning
    TelemetryHealthLevel.CRITICAL -> SovereignColors.Negative
}

/**
 * 3-Tier Cockpit Overview Screen fed exclusively from the unified SSOT [DataState] StateFlow.
 * - Tier 1 (Top): Total Equity, Net PnL, Drawdown, Kernel Status (EXPLOIT vs BENIGN)
 * - Tier 2 (Middle): BrainCard (HMM belief bar, RLS Edge LCB, Flow Entropy, KL Surprise)
 * - Tier 3 (Bottom): Unified Execution Telemetry (SSOT Fill Rate, Cancel:Fill, Adv Cancels) &
 *   zero-lag Active Spot Positions + Resting Quotes.
 */
@Composable
fun OverviewScreen(
    dataState: DataState,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("overview_tab_list"),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // ==================== TIER 1 (TOP): Equity, Net PnL, Drawdown, Kernel Status ====================
        item(key = "tier1_equity_kernel", contentType = "tier1") {
            val kernelHealth = SovereignTelemetryConfig.kernelStatusHealth(
                kernelStatusCode = dataState.kernelStatusCode,
                halted = dataState.halted,
                circuitBreakerTriggered = dataState.circuitBreakerTriggered,
            )
            val kernelColor = healthColor(kernelHealth)
            val pnlColor = healthColor(SovereignTelemetryConfig.netPnlHealth(dataState.netPnlUsdt))
            val drawdownColor = healthColor(
                SovereignTelemetryConfig.drawdownHealth(
                    drawdownPct = dataState.drawdownPct,
                    circuitBreakerTriggered = dataState.circuitBreakerTriggered,
                ),
            )
            val kernelBadgeText = when {
                dataState.circuitBreakerTriggered -> stringResource(R.string.circuit_breaker_badge)
                dataState.halted -> stringResource(R.string.halted_badge)
                else -> dataState.kernelStatus
            }

            GlassCard(
                modifier = Modifier.testTag("portfolio_equity_card"),
                borderBrush = if (kernelHealth == TelemetryHealthLevel.CRITICAL) {
                    Brush.linearGradient(listOf(SovereignColors.Negative, SovereignColors.Negative.copy(alpha = 0.25f)))
                } else {
                    SovereignColors.BorderGlassBrush
                },
                glowColor = if (kernelHealth == TelemetryHealthLevel.CRITICAL) SovereignColors.NegativeGlow else SovereignColors.EmeraldGlow,
                showHeroRadialGlow = true,
            ) {
                CardSectionHeader(
                    title = stringResource(R.string.card_portfolio_title),
                    badge = {
                        StatusPill(
                            text = kernelBadgeText,
                            textColor = kernelColor,
                            pulsingDot = !dataState.halted && !dataState.circuitBreakerTriggered,
                            dotColor = kernelColor,
                            modifier = Modifier.testTag("tier1_kernel_status_pill"),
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
                                textDirection = TextDirection.Ltr,
                            ),
                            color = SovereignColors.TextSecondary,
                        )
                        Spacer(Modifier.height(2.dp))
                        HeroEquityAmount(amount = dataState.totalEquityUsdt)
                    }

                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = stringResource(R.string.label_net_pnl),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = InterFamily,
                                fontSize = 12.sp,
                                textDirection = TextDirection.Ltr,
                            ),
                            color = SovereignColors.TextSecondary,
                        )
                        Spacer(Modifier.height(4.dp))
                        LtrNumber(
                            text = String.format(Locale.US, "%+.4f", dataState.netPnlUsdt),
                            unit = String.format(Locale.US, "(%+.2f%%)", dataState.netPnlPct),
                            numericValue = dataState.netPnlUsdt,
                            baseColor = pnlColor,
                            muteWhenZero = false,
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
                            label = stringResource(R.string.label_drawdown),
                            value = String.format(Locale.US, "%.2f%%", dataState.drawdownPct),
                            unit = "/ 3.00%",
                            valueColor = drawdownColor,
                            numericValue = dataState.drawdownPct,
                            muteWhenZero = false,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_free_usdt),
                            value = fmtUsdt(dataState.freeUsdt, 2),
                            valueColor = SovereignColors.TextPrimary,
                            numericValue = dataState.freeUsdt,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_locked_usdt),
                            value = fmtUsdt(dataState.lockedUsdt, 2),
                            valueColor = if (dataState.lockedUsdt > 1e-9) SovereignColors.Warning else SovereignColors.Positive,
                            numericValue = dataState.lockedUsdt,
                            muteWhenZero = false,
                            modifier = Modifier.weight(0.9f),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_asset_value),
                            value = fmtUsdt(dataState.spotAssetsUsdt, 2),
                            valueColor = if (dataState.spotAssetsUsdt > 1e-9) SovereignColors.Positive else SovereignColors.TextSecondary,
                            numericValue = dataState.spotAssetsUsdt,
                            muteWhenZero = false,
                            modifier = Modifier.weight(0.9f),
                        )
                    }
                }
            }
        }

        // ==================== TIER 2 (MIDDLE): BrainCard (HMM Visual Bar, RLS Edge, Entropy, Surprise) ====================
        item(key = "tier2_brain", contentType = "tier2") {
            BrainCard(
                dataState = dataState,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ==================== TIER 3 (BOTTOM): Unified SSOT Execution Telemetry ====================
        item(key = "tier3_execution_telemetry", contentType = "tier3") {
            val fillColor = healthColor(
                SovereignTelemetryConfig.fillRateHealth(dataState.fillRatePct, dataState.totalOrdersPlaced),
            )
            val cancelToFillColor = healthColor(
                SovereignTelemetryConfig.cancelToFillHealth(dataState.cancelToFillRatio, dataState.totalOrdersPlaced),
            )
            val advCancelColor = healthColor(
                SovereignTelemetryConfig.adverseCancelHealth(dataState.adverseCancelRatePct, dataState.adverseCancels),
            )
            val gt = dataState.gateTelemetry

            GlassCard(modifier = Modifier.testTag("maker_telemetry_card")) {
                CardSectionHeader(
                    title = stringResource(R.string.card_execution_telemetry_title),
                    badge = {
                        StatusPill(
                            text = "SLOTS ${dataState.activeSlotCount}/${dataState.maxSlots}",
                            textColor = if (dataState.activeSlotCount > 0) SovereignColors.Positive else SovereignColors.Warning,
                        )
                    },
                )
                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MetricCell(
                            label = stringResource(R.string.label_fill_rate),
                            value = String.format(Locale.US, "%.1f", dataState.fillRatePct),
                            unit = "%",
                            valueColor = fillColor,
                            numericValue = dataState.fillRatePct,
                            muteWhenZero = false,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("overview_fill_rate"),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_cancel_to_fill),
                            value = String.format(Locale.US, "%.1f", dataState.cancelToFillRatio),
                            unit = "x",
                            valueColor = cancelToFillColor,
                            numericValue = dataState.cancelToFillRatio,
                            muteWhenZero = false,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("overview_cancel_to_fill"),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_adv_cancels),
                            value = "${dataState.adverseCancels}",
                            unit = String.format(Locale.US, "(%.1f%%)", dataState.adverseCancelRatePct),
                            valueColor = advCancelColor,
                            numericValue = dataState.adverseCancels.toDouble(),
                            muteWhenZero = false,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("overview_adv_cancels"),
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
                            label = stringResource(R.string.label_dyn_min_spread),
                            value = String.format(Locale.US, "%.2f", gt.dynamicMinSpreadBps),
                            unit = "bps",
                            valueColor = SovereignColors.Positive,
                            numericValue = gt.dynamicMinSpreadBps,
                            muteWhenZero = false,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("overview_dyn_min_spread"),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_lead_drift_floor),
                            value = fmtNum(gt.effectiveLeadFloorBps, 2, signed = true),
                            unit = "bps",
                            valueColor = if (gt.effectiveLeadFloorBps < 0.0) SovereignColors.Positive else SovereignColors.Warning,
                            numericValue = gt.effectiveLeadFloorBps,
                            muteWhenZero = false,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("overview_lead_floor"),
                        )
                        MetricCell(
                            label = stringResource(R.string.label_clamped_kelly),
                            value = String.format(Locale.US, "$%.2f", gt.clampedKellyNotional),
                            unit = "${dataState.totalOrdersPlaced}/${dataState.totalFilledOrders}",
                            valueColor = if (gt.clampedKellyNotional >= 5.0) SovereignColors.Positive else SovereignColors.Warning,
                            numericValue = gt.clampedKellyNotional,
                            muteWhenZero = false,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("overview_clamped_kelly"),
                        )
                    }
                }
            }
        }

        // ==================== TIER 3 (BOTTOM): Zero-Lag Active Spot Positions & Resting Quotes ====================
        item(key = "positions_and_quotes_header", contentType = "header") {
            val activeTotal = dataState.positions.size + dataState.restingQuotes.size
            CardSectionHeader(
                title = stringResource(R.string.card_active_positions_title),
                badge = {
                    StatusPill(
                        text = "${dataState.positions.size} POS • ${dataState.restingQuotes.size} QUOTES",
                        textColor = if (activeTotal > 0) SovereignColors.Positive else SovereignColors.Warning,
                    )
                },
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        if (dataState.positions.isEmpty() && dataState.restingQuotes.isEmpty()) {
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
            items(
                items = dataState.restingQuotes,
                key = { "quote_${it.symbol}_${it.side}_${it.source}" },
                contentType = { "resting_quote" },
            ) { quote ->
                ActiveRestingQuoteCard(quote)
            }
            items(
                items = dataState.positions,
                key = { "pos_${it.symbol}" },
                contentType = { "position" },
            ) { pos ->
                ActivePositionCard(pos)
            }
        }
    }
}

/**
 * Tier 2 Brain Card: Displays dominant HMM state, visual belief bar (without redundant HMM[...] text line),
 * and strictly Green/Yellow/Red color-coded key metrics (RLS Edge LCB, Flow Entropy, KL Surprise).
 */
@Composable
fun BrainCard(
    dataState: DataState,
    modifier: Modifier = Modifier,
) {
    val regimeColor = when (dataState.hmmRegime) {
        SupervisorRegime.TRENDING -> SovereignColors.Positive
        SupervisorRegime.RANGING -> SovereignColors.Warning
        SupervisorRegime.TOXIC_HALT -> SovereignColors.Negative
    }
    val edgeColor = healthColor(SovereignTelemetryConfig.edgeHealth(dataState.rlsEdgeLcb))
    val entropyColor = healthColor(SovereignTelemetryConfig.entropyHealth(dataState.flowEntropy))
    val surpriseColor = healthColor(SovereignTelemetryConfig.surpriseHealth(dataState.klSurprise))

    GlassCard(
        modifier = modifier.testTag("bayesian_brain_card"),
        borderBrush = if (dataState.hmmRegime == SupervisorRegime.TOXIC_HALT) {
            Brush.linearGradient(listOf(SovereignColors.Negative, SovereignColors.Negative.copy(alpha = 0.25f)))
        } else {
            SovereignColors.BorderGlassBrush
        },
    ) {
        CardSectionHeader(
            title = stringResource(R.string.card_bayesian_brain_title),
            badge = {
                StatusPill(
                    text = dataState.hmmRegime.name,
                    textColor = regimeColor,
                    modifier = Modifier.testTag("brain_hmm_state_pill"),
                )
            },
        )
        HmmBeliefBar(
            trending = dataState.hmmTrendingBelief,
            ranging = dataState.hmmRangingBelief,
            toxic = dataState.hmmToxicBelief,
        )
        Spacer(Modifier.height(12.dp))
        RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetricCell(
                    label = stringResource(R.string.label_edge_score),
                    value = fmtNum(dataState.rlsEdgeLcb, 2, signed = true),
                    valueColor = edgeColor,
                    numericValue = dataState.rlsEdgeLcb,
                    muteWhenZero = false,
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = stringResource(R.string.label_entropy),
                    value = fmtNum(dataState.flowEntropy, 2),
                    valueColor = entropyColor,
                    numericValue = dataState.flowEntropy,
                    muteWhenZero = false,
                    modifier = Modifier.weight(1f),
                )
                MetricCell(
                    label = stringResource(R.string.label_surprise),
                    value = fmtNum(dataState.klSurprise, 3),
                    valueColor = surpriseColor,
                    numericValue = dataState.klSurprise,
                    muteWhenZero = false,
                    modifier = Modifier.weight(1f),
                )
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
            .height(14.dp)
            .testTag("brain_hmm_belief_bar"),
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
                        listOf(SovereignColors.EmeraldDeep, SovereignColors.Positive, SovereignColors.EmeraldBright),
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
                    color = SovereignColors.Warning.copy(alpha = 0.80f),
                    topLeft = Offset(tWidth, 0f),
                    size = Size(rWidth, h),
                )
            }
            if (xWidth > 0f) {
                drawRect(
                    color = SovereignColors.Negative.copy(alpha = 0.88f),
                    topLeft = Offset(tWidth + rWidth, 0f),
                    size = Size(xWidth, h),
                )
            }
        }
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
private fun ActiveRestingQuoteCard(quote: RestingQuoteUiSnapshot) {
    val sideColor = if (quote.side == "BUY") SovereignColors.Positive else SovereignColors.Warning
    val sideLabel = if (quote.side == "BUY") "MAKER_BID" else "MAKER_SELL"
    GlassCard(
        modifier = Modifier.testTag("resting_quote_card_${quote.baseAsset}_${quote.side}"),
        borderBrush = Brush.linearGradient(listOf(sideColor.copy(alpha = 0.70f), sideColor.copy(alpha = 0.20f))),
    ) {
        CardSectionHeader(
            title = "${quote.symbol} • $sideLabel",
            badge = {
                StatusPill(
                    text = quote.state,
                    textColor = sideColor,
                    pulsingDot = true,
                    dotColor = sideColor,
                )
            },
        )
        RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCell(
                    label = "Limit Price",
                    value = fmtPrice(quote.price),
                    valueColor = sideColor,
                    modifier = Modifier.weight(1.1f),
                )
                MetricCell(
                    label = "Notional",
                    value = fmtUsdt(quote.notionalUsdt, 2),
                    numericValue = quote.notionalUsdt,
                    muteWhenZero = false,
                    modifier = Modifier.weight(0.9f),
                )
                MetricCell(
                    label = "P(Fill) / Source",
                    value = if (quote.fillProbability > 0.0) String.format(Locale.US, "%.0f%%", quote.fillProbability * 100.0) else quote.source,
                    valueColor = SovereignColors.TextPrimary,
                    alignEnd = true,
                    modifier = Modifier.weight(1.1f),
                )
            }
        }
    }
}

@Composable
private fun ActivePositionCard(pos: PositionUiSnapshot) {
    val pnlColor = healthColor(SovereignTelemetryConfig.netPnlHealth(pos.unrealizedPnlUsdt))
    GlassCard(
        modifier = Modifier.testTag("position_card_${pos.baseAsset}"),
        borderBrush = if (pos.breakevenLocked) {
            Brush.linearGradient(listOf(SovereignColors.Positive, SovereignColors.Positive.copy(alpha = 0.25f)))
        } else {
            SovereignColors.BorderGlassBrush
        },
    ) {
        CardSectionHeader(
            title = "${pos.symbol} • ${pos.exitStageLabel}",
            badge = {
                StatusPill(
                    text = if (pos.breakevenLocked) "BE LOCKED" else "${pos.holdDurationSec}s HOLD",
                    textColor = if (pos.breakevenLocked) SovereignColors.Positive else SovereignColors.Warning,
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
                    muteWhenZero = false,
                    alignEnd = true,
                    modifier = Modifier.weight(1.2f),
                )
            }
        }
    }
}
