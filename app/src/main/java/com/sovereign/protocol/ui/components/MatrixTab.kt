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
import androidx.compose.material3.HorizontalDivider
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
import com.sovereign.protocol.engine.SymbolEngineStatus
import com.sovereign.protocol.engine.SymbolMicrostructureSnapshot
import com.sovereign.protocol.engine.SymbolStrategyLabel
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.util.Locale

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
        if (twoColumns) {
            val rows = snapshot.symbols.chunked(2)
            LazyColumn(
                contentPadding = PaddingValues(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "matrix_hdr") { MatrixHeader(snapshot) }
                items(rows, key = { it.first().symbol }) { pairRow ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        SymbolMatrixCard(pairRow[0], Modifier.weight(1f))
                        if (pairRow.size > 1) {
                            SymbolMatrixCard(pairRow[1], Modifier.weight(1f))
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "matrix_hdr") { MatrixHeader(snapshot) }
                items(snapshot.symbols, key = { it.symbol }) { item ->
                    SymbolMatrixCard(item, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun MatrixHeader(snapshot: EngineSnapshot) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.matrix_header_subtitle),
                style = MaterialTheme.typography.titleSmall,
                color = SovereignColors.TextPrimary,
            )
            Text(
                text = "Feed Jitter ${fmtNum(snapshot.feedHealth.ewmaFeedJitterMs, 1)}ms • Crossed Shield: ${snapshot.feedHealth.crossedShieldCount} • Stale: ${snapshot.feedHealth.staleSymbolsCount}",
                style = MaterialTheme.typography.bodySmall,
                color = SovereignColors.TextMuted,
            )
        }
        StatusPill(
            text = "${snapshot.symbols.count { it.status == SymbolEngineStatus.ACTIVE }}/10 LIVE",
            textColor = SovereignColors.Emerald,
            bgColor = SovereignColors.EmeraldDim,
        )
    }
}

@Composable
private fun SymbolMatrixCard(
    s: SymbolMicrostructureSnapshot,
    modifier: Modifier = Modifier,
) {
    val (stratColor, stratBg) = when (s.strategy) {
        SymbolStrategyLabel.IN_POSITION -> SovereignColors.Emerald to SovereignColors.EmeraldDim
        SymbolStrategyLabel.MAKER_BID -> SovereignColors.Cyan to SovereignColors.CyanDim
        SymbolStrategyLabel.HOLD -> SovereignColors.TextSecondary to SovereignColors.BgElevated
        SymbolStrategyLabel.WARMUP -> SovereignColors.Amber to SovereignColors.AmberDim
        SymbolStrategyLabel.STALE_HALT, SymbolStrategyLabel.HALTED -> SovereignColors.Crimson to SovereignColors.CrimsonDim
    }
    val border = when {
        s.quarantined -> SovereignColors.Crimson.copy(alpha = 0.6f)
        s.hasPosition -> SovereignColors.Emerald.copy(alpha = 0.55f)
        s.restingOrder != null -> SovereignColors.Cyan.copy(alpha = 0.5f)
        else -> SovereignColors.BorderSubtle
    }

    TerminalCard(
        modifier = modifier.testTag("matrix_pair_card_${s.index}"),
        accentBorder = border,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = s.symbol,
                        fontFamily = JetBrainsMonoFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = SovereignColors.TextPrimary,
                    )
                    if (s.sectorRank != null) {
                        StatusPill("#${s.sectorRank}", SovereignColors.Violet, SovereignColors.VioletDim)
                    }
                    if (s.squeezeActive) {
                        StatusPill("SQZ", SovereignColors.Amber, SovereignColors.AmberDim)
                    }
                    if (s.quarantined) {
                        StatusPill("Q ${s.quarantineRemainingSec}s", SovereignColors.Crimson, SovereignColors.CrimsonDim)
                    }
                }
                Text(
                    text = "${s.assetName} • tick=${s.rules.tickSize} min=$${fmtNum(s.rules.minNotional, 1)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = SovereignColors.TextMuted,
                )
            }
            StatusPill(s.strategy.name, stratColor, stratBg)
        }

        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = SovereignColors.BorderSubtle)
        Spacer(Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricCell(stringResource(R.string.label_best_bid), fmtPrice(s.bestBid), SovereignColors.Emerald, Modifier.weight(1f))
            MetricCell(stringResource(R.string.label_best_ask), fmtPrice(s.bestAsk), SovereignColors.Crimson, Modifier.weight(1f))
            MetricCell(stringResource(R.string.label_spread), s.spreadBps?.let { "${fmtNum(it, 2)} bps" } ?: "—", SovereignColors.Cyan, Modifier.weight(1f))
            MetricCell(stringResource(R.string.label_basis), "${fmtNum(s.basisBps, 1, signed = true)} bps", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val ofiVal = s.ofiEma ?: 0.0
            val velVal = s.kalmanVelocityZ ?: 0.0
            val hVal = s.hawkesHRatio ?: 0.0
            MetricCell(
                stringResource(R.string.label_ofi),
                fmtNum(ofiVal, 2, signed = true),
                if (ofiVal >= s.ofiGate) SovereignColors.Emerald else if (ofiVal < 0.0) SovereignColors.Crimson else SovereignColors.TextPrimary,
                Modifier.weight(1f),
            )
            MetricCell(
                stringResource(R.string.label_vel_z),
                fmtNum(velVal, 2, signed = true),
                if (velVal > 0.25) SovereignColors.Emerald else if (velVal < -0.5) SovereignColors.Crimson else SovereignColors.TextPrimary,
                Modifier.weight(1f),
            )
            MetricCell(
                stringResource(R.string.label_hawkes),
                fmtNum(hVal, 2, signed = true),
                if (hVal >= s.hawkesGate) SovereignColors.Emerald else SovereignColors.TextPrimary,
                Modifier.weight(1f),
            )
            MetricCell(
                "S_t / θ",
                "${fmtNum(s.continuumScore, 2)}/${fmtNum(s.continuumThreshold, 2)}",
                if (s.continuumScore >= s.continuumThreshold) SovereignColors.Emerald else SovereignColors.TextSecondary,
                Modifier.weight(1.1f),
            )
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
        Text(
            text = infoNote,
            fontFamily = JetBrainsMonoFamily,
            fontSize = 10.sp,
            color = if (s.restingOrder != null) SovereignColors.Cyan else SovereignColors.TextMuted,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
