package com.sovereign.protocol.ui.components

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.R
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.ui.theme.InterFamily
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.util.Locale

@Composable
fun ControlsTab(
    snapshot: EngineSnapshot,
    onToggleHalt: (Boolean) -> Unit,
    onToggleForceTrade: (Boolean) -> Unit,
    onToggleShadowMode: (Boolean) -> Unit,
    onRecalibrateBrain: () -> Unit,
    onClearQuarantines: () -> Unit,
    onResetCapital: () -> Unit,
    onResetCircuitBreaker: () -> Unit,
    onEmergencyFlatten: () -> Unit,
    onOpenApiSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onRetryRoot: (() -> Unit)? = null,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("controls_tab"),
        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Engine & Safety Controls Card
        item(key = "operator_controls_card", contentType = "controls") {
            GlassCard(modifier = Modifier.testTag("operator_controls_card")) {
                CardSectionHeader(
                    title = stringResource(R.string.controls_engine_title),
                    badge = {
                        StatusPill(
                            text = if (snapshot.paperTrading) stringResource(R.string.mode_paper) else stringResource(R.string.mode_live),
                            textColor = SovereignColors.Emerald,
                            pulsingDot = snapshot.connected,
                        )
                    },
                )

                // Top Row: Emergency Flatten & Halt/Resume Engine with generous spacing
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GradientActionButton(
                        onClick = onEmergencyFlatten,
                        gradient = SovereignColors.NegativeGradientBrush,
                        glowColor = SovereignColors.NegativeGlow,
                        borderColor = SovereignColors.Negative.copy(alpha = 0.50f),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("emergency_flatten_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.action_emergency_flatten),
                            fontFamily = InterFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(textDirection = TextDirection.Ltr),
                        )
                    }

                    GradientActionButton(
                        onClick = { onToggleHalt(!snapshot.halted) },
                        gradient = if (snapshot.halted) SovereignColors.EmeraldGradientBrush else SovereignColors.WarningGradientBrush,
                        glowColor = if (snapshot.halted) SovereignColors.EmeraldGlow else SovereignColors.Warning.copy(alpha = 0.22f),
                        borderColor = if (snapshot.halted) SovereignColors.Emerald.copy(alpha = 0.55f) else SovereignColors.Warning.copy(alpha = 0.50f),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("halt_resume_button"),
                    ) {
                        Text(
                            text = stringResource(if (snapshot.halted) R.string.action_resume_engine else R.string.action_halt_engine),
                            fontFamily = InterFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp,
                            color = if (snapshot.halted) SovereignColors.NavActiveIcon else SovereignColors.TextOnGold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(textDirection = TextDirection.Ltr),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Paper Force Trade Mode Toggle inside RaisedSurfaceBox
                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                text = stringResource(if (snapshot.forceTradeMode) R.string.action_force_trade_on else R.string.action_force_trade_off),
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = InterFamily,
                                    fontWeight = FontWeight.Medium,
                                    textDirection = TextDirection.Ltr,
                                ),
                                color = SovereignColors.TextPrimary,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = if (snapshot.paperTrading) {
                                    "Relaxes Paper conviction & fill probability gates for testing"
                                } else {
                                    "Locked strictly OFF in LIVE Spot mode"
                                },
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = InterFamily,
                                    fontSize = 12.sp,
                                    textDirection = TextDirection.Ltr,
                                ),
                                color = SovereignColors.TextSecondary,
                            )
                        }
                        Switch(
                            checked = snapshot.forceTradeMode,
                            enabled = snapshot.paperTrading,
                            onCheckedChange = onToggleForceTrade,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = SovereignColors.Emerald,
                                checkedBorderColor = SovereignColors.EmeraldBright.copy(alpha = 0.6f),
                                uncheckedThumbColor = SovereignColors.TextMuted,
                                uncheckedTrackColor = SovereignColors.SwitchTrackOff,
                                uncheckedBorderColor = SovereignColors.BorderSubtle,
                                disabledCheckedThumbColor = SovereignColors.TextMuted,
                                disabledCheckedTrackColor = SovereignColors.SwitchTrackOff,
                                disabledUncheckedThumbColor = SovereignColors.TextMuted.copy(alpha = 0.6f),
                                disabledUncheckedTrackColor = SovereignColors.SwitchTrackOff.copy(alpha = 0.6f),
                            ),
                            modifier = Modifier
                                .then(
                                    if (snapshot.forceTradeMode) {
                                        Modifier.softGlowShadow(
                                            color = SovereignColors.EmeraldGlow,
                                            cornerRadius = 16.dp,
                                            blurRadius = 12.dp,
                                            offsetY = 0.dp,
                                        )
                                    } else {
                                        Modifier
                                    },
                                )
                                .testTag("force_trade_switch"),
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                // C++20 NEON Shadow Mode Toggle
                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(
                                text = stringResource(
                                    if (snapshot.shadowKernel.shadowEnabled) R.string.action_shadow_mode_on
                                    else R.string.action_shadow_mode_off
                                ),
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = InterFamily,
                                    fontWeight = FontWeight.Medium,
                                    textDirection = TextDirection.Ltr,
                                ),
                                color = SovereignColors.TextPrimary,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = if (snapshot.shadowKernel.nativeLoaded) {
                                    "Runs C++20 ARM64 NEON RG-1..RG-5 vertically as Primary Hot-Path Kernel"
                                } else {
                                    "Native NDK kernel inactive in host JVM environment"
                                },
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = InterFamily,
                                    fontSize = 12.sp,
                                    textDirection = TextDirection.Ltr,
                                ),
                                color = SovereignColors.TextSecondary,
                            )
                        }
                        Switch(
                            checked = snapshot.shadowKernel.shadowEnabled,
                            enabled = snapshot.shadowKernel.nativeLoaded,
                            onCheckedChange = onToggleShadowMode,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = SovereignColors.Emerald,
                                checkedBorderColor = SovereignColors.EmeraldBright.copy(alpha = 0.6f),
                                uncheckedThumbColor = SovereignColors.TextMuted,
                                uncheckedTrackColor = SovereignColors.SwitchTrackOff,
                                uncheckedBorderColor = SovereignColors.BorderSubtle,
                                disabledCheckedThumbColor = SovereignColors.TextMuted,
                                disabledCheckedTrackColor = SovereignColors.SwitchTrackOff,
                                disabledUncheckedThumbColor = SovereignColors.TextMuted.copy(alpha = 0.6f),
                                disabledUncheckedTrackColor = SovereignColors.SwitchTrackOff.copy(alpha = 0.6f),
                            ),
                            modifier = Modifier.testTag("shadow_mode_switch"),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                SubtleDivider()
                Spacer(Modifier.height(14.dp))

                // 2x2 Secondary Outlined Emerald Grid + Full-width Gold Action Button
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedEmeraldButton(
                            onClick = onRecalibrateBrain,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("recalibrate_brain_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.action_recalibrate_brain),
                                fontFamily = InterFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                color = SovereignColors.Emerald,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                style = TextStyle(textDirection = TextDirection.Ltr),
                            )
                        }
                        OutlinedEmeraldButton(
                            onClick = onClearQuarantines,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("clear_quarantines_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.action_reset_quarantine),
                                fontFamily = InterFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                color = SovereignColors.Emerald,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                style = TextStyle(textDirection = TextDirection.Ltr),
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedEmeraldButton(
                            onClick = onResetCapital,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("reset_paper_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.action_reset_paper),
                                fontFamily = InterFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                color = SovereignColors.Emerald,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                style = TextStyle(textDirection = TextDirection.Ltr),
                            )
                        }
                        val cbEnabled = snapshot.kpis.circuitBreakerTriggered
                        OutlinedEmeraldButton(
                            onClick = onResetCircuitBreaker,
                            enabled = cbEnabled,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("reset_cb_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.action_reset_cb),
                                fontFamily = InterFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 11.sp,
                                color = if (cbEnabled) SovereignColors.Emerald else SovereignColors.TextMuted,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                style = TextStyle(textDirection = TextDirection.Ltr),
                            )
                        }
                    }

                    Spacer(Modifier.height(2.dp))

                    GoldButton(
                        onClick = onOpenApiSettings,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("open_api_settings_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.action_api_settings),
                            fontFamily = InterFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = SovereignColors.TextOnGold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(textDirection = TextDirection.Ltr),
                        )
                    }
                }
            }
        }

        // Hardware, Wi-Fi & Root Affinity Card
        item(key = "hardware_affinity_card", contentType = "hardware") {
            val hw = snapshot.hardwareTelemetry
            val statusColor = when {
                hw.proactiveShieldActive -> SovereignColors.Negative
                hw.rootOptimized && hw.a76Pinned -> SovereignColors.Positive
                else -> SovereignColors.Warning
            }
            val badgeText = when {
                hw.proactiveShieldActive -> stringResource(R.string.hardware_shield_active)
                hw.rootOptimized -> stringResource(R.string.hardware_root_optimized)
                else -> stringResource(R.string.hardware_standard_mode)
            }
            GlassCard(modifier = Modifier.testTag("controls_hardware_card")) {
                CardSectionHeader(
                    title = stringResource(R.string.hardware_optimizer_title),
                    badge = {
                        StatusPill(
                            text = badgeText,
                            textColor = statusColor,
                            pulsingDot = hw.rootOptimized && !hw.proactiveShieldActive,
                            dotColor = statusColor,
                            modifier = Modifier.testTag("controls_root_optimized_pill"),
                        )
                    },
                )
                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MetricCell(
                            label = stringResource(R.string.hardware_label_link),
                            value = when {
                                !hw.hasWifiTelemetry -> "NO SAMPLE"
                                !hw.wifiConnected -> "OFFLINE"
                                else -> "${if (hw.is5Ghz) "5G" else "2.4G"} ${hw.rssiDbm}dBm"
                            },
                            unit = if (hw.hasWifiTelemetry && hw.linkSpeedMbps > 0) "${hw.linkSpeedMbps}Mbps" else null,
                            valueColor = if (hw.hasWifiTelemetry && hw.wifiConnected && hw.is5Ghz && hw.rssiDbm >= -74) {
                                SovereignColors.Positive
                            } else if (!hw.hasWifiTelemetry) {
                                SovereignColors.Warning
                            } else {
                                SovereignColors.Negative
                            },
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.hardware_label_affinity),
                            value = if (hw.a76Pinned) "A76 (0xc0)" else "DEFAULT",
                            valueColor = if (hw.a76Pinned) SovereignColors.Positive else SovereignColors.Warning,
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
                            label = stringResource(R.string.hardware_label_tcp_ps),
                            value = "${hw.congestionControl.uppercase(Locale.US)} / ${if (hw.powerSaveOff) "PS:OFF" else "PS:STD"}",
                            valueColor = if (hw.powerSaveOff) SovereignColors.Positive else SovereignColors.Warning,
                            modifier = Modifier.weight(1f),
                        )
                        MetricCell(
                            label = stringResource(R.string.hardware_label_thermal),
                            value = if (hw.maxTempC > 0.0) "${fmtNum(hw.maxTempC, 1)}°C" else "--°C",
                            unit = "RXdrop:${hw.rxDropDelta}",
                            valueColor = if (hw.rxDropDelta > 0L) SovereignColors.Negative else SovereignColors.Positive,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (!hw.rootOptimized) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val lockTag = when {
                            hw.wifiLockHeld && hw.wakeLockHeld -> "Wi-Fi + Wake locks held"
                            hw.wifiLockHeld -> "Wi-Fi lock held"
                            hw.wakeLockHeld -> "Wake lock held"
                            else -> stringResource(R.string.hardware_standard_note)
                        }
                        val noteText = hw.lastRootError?.takeIf { it.isNotBlank() }?.let { "$it ($lockTag)" } ?: lockTag
                        Text(
                            text = noteText,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = InterFamily,
                                fontSize = 11.sp,
                                textDirection = TextDirection.Ltr,
                            ),
                            color = SovereignColors.TextSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 10.dp)
                                .testTag("controls_root_diagnostic_note"),
                        )
                        if (onRetryRoot != null) {
                            OutlinedEmeraldButton(
                                onClick = onRetryRoot,
                                modifier = Modifier.testTag("retry_root_button"),
                            ) {
                                Text(
                                    text = stringResource(R.string.action_retry_root),
                                    fontFamily = InterFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 11.sp,
                                    color = SovereignColors.Emerald,
                                    maxLines = 1,
                                    style = TextStyle(textDirection = TextDirection.Ltr),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 10-Criteria Live Capital Readiness Gate Checklist
        item(key = "readiness_gate_card", contentType = "readiness") {
            val r = snapshot.readiness
            val c = r.criteria
            GlassCard(
                modifier = Modifier.testTag("readiness_gate_card"),
                borderBrush = if (r.readyForLiveCapital) {
                    Brush.linearGradient(listOf(SovereignColors.Emerald, SovereignColors.Emerald.copy(alpha = 0.25f)))
                } else {
                    SovereignColors.BorderGlassBrush
                },
            ) {
                CardSectionHeader(
                    title = stringResource(R.string.readiness_title),
                    badge = {
                        StatusPill(
                            text = stringResource(if (r.readyForLiveCapital) R.string.readiness_unlocked else R.string.readiness_validating),
                            textColor = if (r.readyForLiveCapital) SovereignColors.Emerald else SovereignColors.Warning,
                        )
                    },
                )
                val rows = listOf(
                    Triple("Closed Trades >= 200", "${r.closedTrades} / ${r.requiredTrades}", c.closedTradesMin200),
                    Triple("Fill Rate >= 60.0%", String.format(Locale.US, "%.1f%%", r.fillRatePct), c.fillRateMin60Pct),
                    Triple("Avg Slippage <= -0.5 bps", String.format(Locale.US, "%+.2f bps", r.avgSlippageBps), c.avgSlippageMaxMinus05Bps),
                    Triple("5s Markout >= +0.5 bps", String.format(Locale.US, "%+.2f bps (%d)", r.avgMarkout5sBps, r.markoutSampleCount), c.avgMarkout5sMin05Bps),
                    Triple("Adverse Fill <= 38.0%", String.format(Locale.US, "%.1f%%", r.adverseFillPct), c.adverseFillMax38Pct),
                    Triple("Cancel:Fill Ratio <= 12.0x", String.format(Locale.US, "%.1fx", r.cancelToFillRatio), c.cancelToFillMax12),
                    Triple("Profit Factor >= 1.35", String.format(Locale.US, "%.2f", r.profitFactor), c.profitFactorMin135),
                    Triple("Net Expectancy >= +8.0 bps", String.format(Locale.US, "%+.2f bps", r.netExpectancyBps), c.netExpectancyMin8Bps),
                    Triple("Max Drawdown < 1.00%", String.format(Locale.US, "%.2f%%", r.maxDrawdownPct), c.maxDrawdownBelow1Pct),
                    Triple("Zero Accounting Mismatches", "${r.accountingMismatchCount} errors", c.zeroAccountingMismatch),
                )

                RaisedSurfaceBox(modifier = Modifier.fillMaxWidth()) {
                    rows.forEachIndexed { idx, (conditionLabel, currentVal, met) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Left: Check/Empty icon + Current Value in JetBrains Mono
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (met) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                    contentDescription = if (met) "Criterion met" else "Criterion pending",
                                    tint = if (met) SovereignColors.Emerald else SovereignColors.TextMuted,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .then(
                                            if (met) {
                                                Modifier.softGlowShadow(
                                                    color = SovereignColors.EmeraldGlow,
                                                    cornerRadius = 9.dp,
                                                    blurRadius = 8.dp,
                                                    offsetY = 0.dp,
                                                )
                                            } else {
                                                Modifier
                                            },
                                        ),
                                )
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = currentVal,
                                        fontFamily = JetBrainsMonoFamily,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 12.sp,
                                        color = if (met) SovereignColors.Emerald else SovereignColors.TextMuted,
                                        style = TextStyle(fontFeatureSettings = "tnum", textDirection = TextDirection.Ltr),
                                    )
                                }
                            }

                            // Right: Passing Condition in Inter
                            Text(
                                text = conditionLabel,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = InterFamily,
                                    fontSize = 12.sp,
                                    textDirection = TextDirection.Ltr,
                                ),
                                color = if (met) SovereignColors.TextPrimary else SovereignColors.TextSecondary,
                                textAlign = TextAlign.End,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 10.dp),
                            )
                        }
                        if (idx < rows.lastIndex) {
                            SubtleDivider()
                        }
                    }
                }
            }
        }
    }
}
