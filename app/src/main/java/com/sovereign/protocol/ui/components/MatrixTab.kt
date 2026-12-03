package com.sovereign.protocol.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.R
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.engine.NativeKernelBridge
import com.sovereign.protocol.engine.ShadowSymbolTelemetry
import com.sovereign.protocol.engine.SymbolEngineStatus
import com.sovereign.protocol.engine.SymbolMicrostructureSnapshot
import com.sovereign.protocol.engine.SymbolStrategyLabel
import com.sovereign.protocol.ui.theme.InterFamily
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.util.Locale
import kotlin.math.abs

@Composable
fun MatrixTab(
    snapshot: EngineSnapshot,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .testTag("matrix_tab"),
    ) {
        val twoColumns = maxWidth >= 720.dp
        val listPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 28.dp)
        val shadowList = snapshot.shadowKernel.perSym
        val shadowActive = snapshot.shadowKernel.nativeLoaded && snapshot.shadowKernel.shadowEnabled
        if (twoColumns) {
            val rows = snapshot.symbols.chunked(2)
            LazyColumn(
                contentPadding = listPadding,
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "matrix_hdr", contentType = "header") { MatrixHeader(snapshot) }
                items(rows, key = { it.first().symbol }, contentType = { "matrix_pair_row" }) { pairRow ->
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                        val s0 = pairRow[0]
                        SymbolMatrixCard(
                            s = s0,
                            shadow = if (shadowActive) shadowList.getOrNull(s0.index) else null,
                            modifier = Modifier.weight(1f),
                        )
                        if (pairRow.size > 1) {
                            val s1 = pairRow[1]
                            SymbolMatrixCard(
                                s = s1,
                                shadow = if (shadowActive) shadowList.getOrNull(s1.index) else null,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                contentPadding = listPadding,
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "matrix_hdr", contentType = "header") { MatrixHeader(snapshot) }
                items(snapshot.symbols, key = { it.symbol }, contentType = { "matrix_card" }) { item ->
                    SymbolMatrixCard(
                        s = item,
                        shadow = if (shadowActive) shadowList.getOrNull(item.index) else null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun MatrixHeader(snapshot: EngineSnapshot) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = stringResource(R.string.matrix_header_subtitle),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 16.sp,
                    textDirection = TextDirection.Ltr,
                ),
                color = SovereignColors.TextPrimary,
            )
            Spacer(Modifier.height(3.dp))
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                val fh = snapshot.feedHealth
                val restTag = when {
                    fh.isRestFallbackActive -> " • REST(${fh.restFallbackCount})"
                    fh.restFallbackCount > 0L -> " • REST#${fh.restFallbackCount}"
                    else -> ""
                }
                Text(
                    text = "Jitter ${fmtNum(fh.ewmaFeedJitterMs, 1)}ms • Crossed: ${fh.crossedShieldCount} • Stale: ${fh.staleSymbolsCount} • Dropped: ${fh.staleFeedTicksDropped}$restTag",
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = InterFamily,
                        fontSize = 12.sp,
                        textDirection = TextDirection.Ltr,
                    ),
                    color = SovereignColors.TextSecondary,
                )
            }
        }
        val liveCount = snapshot.symbols.count { it.status == SymbolEngineStatus.ACTIVE }
        StatusPill(
            text = "$liveCount/10 LIVE",
            textColor = SovereignColors.Emerald,
            pulsingDot = liveCount > 0,
        )
    }
}

@Composable
private fun SymbolMatrixCard(
    s: SymbolMicrostructureSnapshot,
    shadow: ShadowSymbolTelemetry? = null,
    modifier: Modifier = Modifier,
) {
    val stratColor = when (s.strategy) {
        SymbolStrategyLabel.IN_POSITION -> SovereignColors.Emerald
        SymbolStrategyLabel.MAKER_BID -> SovereignColors.EmeraldBright
        SymbolStrategyLabel.HOLD -> SovereignColors.TextSecondary
        SymbolStrategyLabel.WARMUP -> SovereignColors.Warning
        SymbolStrategyLabel.STALE_HALT, SymbolStrategyLabel.HALTED -> SovereignColors.Negative
    }
    val borderBrush = when {
        s.quarantined -> Brush.linearGradient(listOf(SovereignColors.Negative, SovereignColors.Negative.copy(alpha = 0.25f)))
        s.hasPosition -> Brush.linearGradient(listOf(SovereignColors.Emerald, SovereignColors.Emerald.copy(alpha = 0.30f)))
        s.restingOrder != null -> Brush.linearGradient(listOf(SovereignColors.EmeraldBright, SovereignColors.Emerald.copy(alpha = 0.20f)))
        else -> SovereignColors.BorderGlassBrush
    }

    GlassCard(
        modifier = modifier.testTag("matrix_pair_card_${s.index}"),
        borderBrush = borderBrush,
        glowColor = when {
            s.quarantined -> SovereignColors.NegativeGlow
            s.hasPosition -> SovereignColors.EmeraldGlow
            else -> SovereignColors.EmeraldGlow.copy(alpha = 0.16f)
        },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = s.symbol,
                        fontFamily = JetBrainsMonoFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        color = SovereignColors.TextPrimary,
                        style = TextStyle(textDirection = TextDirection.Ltr),
                    )
                    if (s.sectorRank != null) {
                        StatusPill("#${s.sectorRank}", SovereignColors.Champagne)
                    }
                    if (s.squeezeActive) {
                        StatusPill("SQZ", SovereignColors.Warning)
                    }
                    if (s.quarantined) {
                        StatusPill("Q ${s.quarantineRemainingSec}s", SovereignColors.Negative)
                    }
                }
                Spacer(Modifier.height(2.dp))
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text(
                        text = "${s.assetName} • tick=${fmtTickSize(s.rules.tickSize)} min=$${fmtNum(s.rules.minNotional, 1)}",
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = InterFamily,
                            fontSize = 12.sp,
                            textDirection = TextDirection.Ltr,
                        ),
                        color = SovereignColors.TextSecondary,
                    )
                }
            }
            StatusPill(
                text = s.strategy.name,
                textColor = stratColor,
                pulsingDot = s.status == SymbolEngineStatus.ACTIVE,
            )
        }

        Spacer(Modifier.height(12.dp))
        SubtleDivider()
        Spacer(Modifier.height(12.dp))

        RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
            // 4x2 aligned grid: widened Bid/Ask & S_t/θ weights + auto-scaling tabular numbers
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MetricCell(
                    label = stringResource(R.string.label_best_bid),
                    value = fmtPrice(s.bestBid),
                    valueColor = if (s.bestBid != null && s.bestBid > 0.0) SovereignColors.Emerald else SovereignColors.Neutral,
                    numericValue = s.bestBid,
                    muteWhenZero = true,
                    alignEnd = true,
                    fontSize = 14.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier.weight(1.18f),
                )
                MetricCell(
                    label = stringResource(R.string.label_best_ask),
                    value = fmtPrice(s.bestAsk),
                    valueColor = if (s.bestAsk != null && s.bestAsk > 0.0) SovereignColors.Negative else SovereignColors.Neutral,
                    numericValue = s.bestAsk,
                    muteWhenZero = true,
                    alignEnd = true,
                    fontSize = 14.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier.weight(1.18f),
                )
                MetricCell(
                    label = stringResource(R.string.label_spread),
                    value = fmtSpreadBps(s.spreadBps),
                    unit = if (s.spreadBps != null) "bps" else null,
                    valueColor = if (s.spreadBps != null && s.spreadBps > 0.0) SovereignColors.Champagne else SovereignColors.Neutral,
                    numericValue = s.spreadBps,
                    muteWhenZero = true,
                    alignEnd = true,
                    fontSize = 14.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier.weight(0.84f),
                )
                MetricCell(
                    label = stringResource(R.string.label_basis),
                    value = fmtNum(s.basisBps, 1, signed = true),
                    unit = "bps",
                    valueColor = when {
                        s.basisBps > 1e-9 -> SovereignColors.Positive
                        s.basisBps < -1e-9 -> SovereignColors.Negative
                        else -> SovereignColors.Neutral
                    },
                    numericValue = s.basisBps,
                    muteWhenZero = true,
                    alignEnd = true,
                    fontSize = 14.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier.weight(0.80f),
                )
            }
            Spacer(Modifier.height(10.dp))
            SubtleDivider()
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val ofiVal = s.ofiEma ?: 0.0
                val velVal = s.kalmanVelocityZ ?: 0.0
                val hVal = s.hawkesHRatio ?: 0.0
                MetricCell(
                    label = stringResource(R.string.label_ofi),
                    value = fmtNum(ofiVal, 2, signed = true),
                    valueColor = when {
                        abs(ofiVal) < 1e-12 -> SovereignColors.Neutral
                        ofiVal >= s.ofiGate -> SovereignColors.Positive
                        ofiVal < 0.0 -> SovereignColors.Negative
                        else -> SovereignColors.TextPrimary
                    },
                    numericValue = ofiVal,
                    muteWhenZero = true,
                    alignEnd = true,
                    fontSize = 14.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier.weight(0.88f),
                )
                MetricCell(
                    label = stringResource(R.string.label_vel_z),
                    value = fmtNum(velVal, 2, signed = true),
                    valueColor = when {
                        abs(velVal) < 1e-12 -> SovereignColors.Neutral
                        velVal > 0.25 -> SovereignColors.Positive
                        velVal < -0.5 -> SovereignColors.Negative
                        else -> SovereignColors.TextPrimary
                    },
                    numericValue = velVal,
                    muteWhenZero = true,
                    alignEnd = true,
                    fontSize = 14.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier.weight(0.88f),
                )
                MetricCell(
                    label = stringResource(R.string.label_hawkes),
                    value = fmtNum(hVal, 2, signed = true),
                    valueColor = when {
                        abs(hVal) < 1e-12 -> SovereignColors.Neutral
                        hVal >= s.hawkesGate -> SovereignColors.Positive
                        hVal < 0.0 -> SovereignColors.Negative
                        else -> SovereignColors.TextPrimary
                    },
                    numericValue = hVal,
                    muteWhenZero = true,
                    alignEnd = true,
                    fontSize = 14.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier.weight(0.92f),
                )
                MetricCell(
                    label = "S_t / θ",
                    value = "${fmtNum(s.continuumScore, 2)}/${fmtNum(s.continuumThreshold, 2)}",
                    valueColor = when {
                        abs(s.continuumScore) < 1e-12 -> SovereignColors.Neutral
                        s.continuumScore >= s.continuumThreshold -> SovereignColors.Positive
                        else -> SovereignColors.TextSecondary
                    },
                    numericValue = s.continuumScore,
                    muteWhenZero = false,
                    alignEnd = true,
                    fontSize = 14.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier.weight(1.32f),
                )
            }
            Spacer(Modifier.height(10.dp))
            SubtleDivider()
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val sprOk = s.spreadBps != null && s.spreadBps + 1e-4 >= s.dynamicMinSpreadBps
                MetricCell(
                    label = stringResource(R.string.label_spread_floor_short),
                    value = fmtNum(s.dynamicMinSpreadBps, 2),
                    unit = "bps",
                    valueColor = when {
                        s.spreadBps == null -> SovereignColors.Champagne
                        sprOk -> SovereignColors.Emerald
                        else -> SovereignColors.Warning
                    },
                    numericValue = s.dynamicMinSpreadBps,
                    muteWhenZero = false,
                    alignEnd = true,
                    fontSize = 13.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("matrix_pair_spr_floor_${s.index}"),
                )
                MetricCell(
                    label = stringResource(R.string.label_lead_floor_short),
                    value = fmtNum(s.effectiveLeadFloorBps, 2, signed = true),
                    unit = "bps",
                    valueColor = if (s.effectiveLeadFloorBps < 0.0) SovereignColors.Champagne else SovereignColors.Warning,
                    numericValue = s.effectiveLeadFloorBps,
                    muteWhenZero = false,
                    alignEnd = true,
                    fontSize = 13.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("matrix_pair_lead_floor_${s.index}"),
                )
                MetricCell(
                    label = stringResource(R.string.label_kelly_notional_short),
                    value = String.format(Locale.US, "$%.2f", s.clampedKellyNotional),
                    valueColor = if (s.clampedKellyNotional >= 5.0) SovereignColors.Emerald else SovereignColors.Neutral,
                    numericValue = s.clampedKellyNotional,
                    muteWhenZero = true,
                    alignEnd = true,
                    fontSize = 13.sp,
                    minFontSize = 9.sp,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("matrix_pair_kelly_notional_${s.index}"),
                )
            }
        }

        val infoNote = when {
            s.restingOrder != null -> String.format(
                Locale.US,
                "RESTING %s @ %s • P_fill=%.0f%% • qAhead=%.4f",
                s.restingOrder.side,
                fmtPrice(s.restingOrder.price),
                s.restingOrder.fillProbability * 100.0,
                s.restingOrder.qAhead,
            )
            s.staleReason != null -> "BOOK: ${s.staleReason} (${s.bookAgeMs}ms)"
            s.lastRejectReason != null -> "GATE: ${s.lastRejectReason} • TTL=${s.quoteTtlMs}ms"
            else -> "TTL=${s.quoteTtlMs}ms • Lead=${fmtNum(s.leadDeltaBps, 1, signed = true)}bps"
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Text(
                text = infoNote,
                fontFamily = JetBrainsMonoFamily,
                fontSize = 11.sp,
                color = if (s.restingOrder != null) SovereignColors.Emerald else SovereignColors.TextMuted,
                style = TextStyle(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr),
                modifier = Modifier.padding(top = 10.dp),
            )
            if (shadow != null) {
                val bidStr = if (shadow.execBidPx > 0.0) fmtPrice(shadow.execBidPx) else "-"
                val actStr = NativeKernelBridge.actionName(shadow.lastActionCode)
                val regStr = NativeKernelBridge.regimeName(shadow.regimeCode)
                val shadowColor = when (shadow.regimeCode) {
                    NativeKernelBridge.REGIME_TOXIC_AVALANCHE -> SovereignColors.Negative
                    NativeKernelBridge.REGIME_TRANSIENT_EXPLOIT -> SovereignColors.Warning
                    else -> SovereignColors.Champagne
                }
                Text(
                    text = String.format(
                        Locale.US,
                        "NEON [%s]: VPIN=%.2f P_tox=%.2f c_g=%.2f t_ex=%.1fs Bid=%s [%s]",
                        regStr,
                        shadow.vpin,
                        shadow.pHatTox,
                        shadow.cGraph,
                        shadow.tExitS,
                        bidStr,
                        actStr,
                    ),
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.5.sp,
                    color = shadowColor,
                    style = TextStyle(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .testTag("matrix_pair_shadow_${s.index}"),
                )
            }
        }
    }
}
