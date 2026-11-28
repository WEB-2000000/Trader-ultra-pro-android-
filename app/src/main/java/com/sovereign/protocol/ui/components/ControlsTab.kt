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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sovereign.protocol.R
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.ui.theme.JetBrainsMonoFamily
import com.sovereign.protocol.ui.theme.SovereignColors
import java.util.Locale

@Composable
fun ControlsTab(
    snapshot: EngineSnapshot,
    onToggleHalt: (Boolean) -> Unit,
    onToggleForceTrade: (Boolean) -> Unit,
    onRecalibrateBrain: () -> Unit,
    onClearQuarantines: () -> Unit,
    onResetCapital: () -> Unit,
    onResetCircuitBreaker: () -> Unit,
    onEmergencyFlatten: () -> Unit,
    onOpenApiSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("controls_tab"),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Operator Controls Card
        item(key = "operator_controls_card") {
            TerminalCard(modifier = Modifier.testTag("operator_controls_card")) {
                CardSectionHeader(
                    title = stringResource(R.string.controls_engine_title),
                    badge = {
                        StatusPill(
                            text = if (snapshot.paperTrading) stringResource(R.string.mode_paper) else stringResource(R.string.mode_live),
                            textColor = if (snapshot.paperTrading) SovereignColors.Cyan else SovereignColors.Emerald,
                            bgColor = if (snapshot.paperTrading) SovereignColors.CyanDim else SovereignColors.EmeraldDim,
                        )
                    },
                )

                // Halt / Resume + Emergency Flatten
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = { onToggleHalt(!snapshot.halted) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (snapshot.halted) SovereignColors.Emerald else SovereignColors.Amber,
                            contentColor = SovereignColors.BgCanvas,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("halt_resume_button"),
                    ) {
                        Text(
                            text = stringResource(if (snapshot.halted) R.string.action_resume_engine else R.string.action_halt_engine),
                            fontSize = 12.sp,
                        )
                    }
                    Button(
                        onClick = onEmergencyFlatten,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SovereignColors.Crimson,
                            contentColor = SovereignColors.TextPrimary,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("emergency_flatten_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.action_emergency_flatten),
                            fontSize = 12.sp,
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Paper Force Trade Mode Toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = stringResource(if (snapshot.forceTradeMode) R.string.action_force_trade_on else R.string.action_force_trade_off),
                            style = MaterialTheme.typography.titleSmall,
                            color = SovereignColors.TextPrimary,
                        )
                        Text(
                            text = if (snapshot.paperTrading) "Relaxes Paper conviction & fill probability gates for testing"
                            else "Locked strictly OFF in LIVE Spot mode",
                            style = MaterialTheme.typography.bodySmall,
                            color = SovereignColors.TextMuted,
                        )
                    }
                    Switch(
                        checked = snapshot.forceTradeMode,
                        enabled = snapshot.paperTrading,
                        onCheckedChange = onToggleForceTrade,
                        colors = SwitchDefaults.colors(checkedThumbColor = SovereignColors.Emerald),
                        modifier = Modifier.testTag("force_trade_switch"),
                    )
                }

                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = SovereignColors.BorderSubtle)
                Spacer(Modifier.height(10.dp))

                // Brain / Quarantine / Capital / CB Actions
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = onRecalibrateBrain,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("recalibrate_brain_button"),
                        ) {
                            Text(stringResource(R.string.action_recalibrate_brain), fontSize = 11.sp)
                        }
                        OutlinedButton(
                            onClick = onClearQuarantines,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("clear_quarantines_button"),
                        ) {
                            Text(stringResource(R.string.action_reset_quarantine), fontSize = 11.sp)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = onResetCapital,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("reset_paper_button"),
                        ) {
                            Text(stringResource(R.string.action_reset_paper), fontSize = 11.sp)
                        }
                        OutlinedButton(
                            onClick = onResetCircuitBreaker,
                            enabled = snapshot.kpis.circuitBreakerTriggered,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("reset_cb_button"),
                        ) {
                            Text(stringResource(R.string.action_reset_cb), fontSize = 11.sp)
                        }
                    }

                    Button(
                        onClick = onOpenApiSettings,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SovereignColors.BgElevated,
                            contentColor = SovereignColors.Cyan,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag("open_api_settings_button"),
                    ) {
                        Text(stringResource(R.string.action_api_settings), fontSize = 12.sp)
                    }
                }
            }
        }

        // 10-Criteria Live Capital Readiness Gate Checklist
        item(key = "readiness_gate_card") {
            val r = snapshot.readiness
            val c = r.criteria
            TerminalCard(
                modifier = Modifier.testTag("readiness_gate_card"),
                accentBorder = if (r.readyForLiveCapital) SovereignColors.Emerald else SovereignColors.BorderSubtle,
            ) {
                CardSectionHeader(
                    title = stringResource(R.string.readiness_title),
                    badge = {
                        StatusPill(
                            text = stringResource(if (r.readyForLiveCapital) R.string.readiness_unlocked else R.string.readiness_validating),
                            textColor = if (r.readyForLiveCapital) SovereignColors.Emerald else SovereignColors.Amber,
                            bgColor = if (r.readyForLiveCapital) SovereignColors.EmeraldDim else SovereignColors.AmberDim,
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
                rows.forEachIndexed { idx, (label, valStr, met) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = if (met) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                contentDescription = if (met) "Criterion met" else "Criterion pending",
                                tint = if (met) SovereignColors.Emerald else SovereignColors.TextMuted,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (met) SovereignColors.TextPrimary else SovereignColors.TextSecondary,
                            )
                        }
                        Text(
                            text = valStr,
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 11.sp,
                            color = if (met) SovereignColors.Emerald else SovereignColors.TextMuted,
                        )
                    }
                    if (idx < rows.lastIndex) {
                        HorizontalDivider(color = SovereignColors.BorderSubtle.copy(alpha = 0.45f))
                    }
                }
            }
        }
    }
}
