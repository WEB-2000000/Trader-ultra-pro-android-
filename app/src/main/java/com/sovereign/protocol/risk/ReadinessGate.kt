package com.sovereign.protocol.risk

import kotlin.math.abs

/**
 * Sovereign Protocol — Live Readiness Telemetry & 7-Day Validation Gate.
 * 1:1 port of src/risk/readiness-gate.ts.
 */
data class PendingMarkoutProbe(
    val id: String,
    val symbol: String,
    val fillPrice: Double,
    val fillTsMs: Long,
)

data class ClosedTradeMetric(
    val profitUsdt: Double,
    val profitRatio: Double,
    val feeUsdt: Double,
    val notionalUsdt: Double,
    val timestampMs: Long,
)

data class ReadinessGateCriteria(
    val closedTradesMin200: Boolean = false,
    val fillRateMin60Pct: Boolean = false,
    val avgSlippageMaxMinus05Bps: Boolean = false,
    val avgMarkout5sMin05Bps: Boolean = false,
    val adverseFillMax38Pct: Boolean = false,
    val cancelToFillMax12: Boolean = false,
    val profitFactorMin135: Boolean = false,
    val netExpectancyMin8Bps: Boolean = false,
    val maxDrawdownBelow1Pct: Boolean = true,
    val zeroAccountingMismatch: Boolean = true,
) {
    fun allMet(): Boolean = closedTradesMin200 &&
        fillRateMin60Pct &&
        avgSlippageMaxMinus05Bps &&
        avgMarkout5sMin05Bps &&
        adverseFillMax38Pct &&
        cancelToFillMax12 &&
        profitFactorMin135 &&
        netExpectancyMin8Bps &&
        maxDrawdownBelow1Pct &&
        zeroAccountingMismatch

    fun metCount(): Int {
        var c = 0
        if (closedTradesMin200) c++
        if (fillRateMin60Pct) c++
        if (avgSlippageMaxMinus05Bps) c++
        if (avgMarkout5sMin05Bps) c++
        if (adverseFillMax38Pct) c++
        if (cancelToFillMax12) c++
        if (profitFactorMin135) c++
        if (netExpectancyMin8Bps) c++
        if (maxDrawdownBelow1Pct) c++
        if (zeroAccountingMismatch) c++
        return c
    }
}

data class ReadinessStatusSnapshot(
    val readyForLiveCapital: Boolean = false,
    val closedTrades: Int = 0,
    val requiredTrades: Int = 200,
    val fillRatePct: Double = 0.0,
    val avgSlippageBps: Double = 0.0,
    val avgMarkout5sBps: Double = 0.0,
    val markoutSampleCount: Int = 0,
    val adverseFillPct: Double = 0.0,
    val cancelToFillRatio: Double = 0.0,
    val profitFactor: Double = 0.0,
    val netExpectancyBps: Double = 0.0,
    val maxDrawdownPct: Double = 0.0,
    val accountingMismatchCount: Int = 0,
    val criteria: ReadinessGateCriteria = ReadinessGateCriteria(),
)

data class PersistedReadinessState(
    val version: Int = 1,
    val markout5sBpsHistory: List<Double>,
    val closedTrades: List<ClosedTradeMetric>,
    val maxDrawdownPct: Double,
    val accountingMismatchCount: Int,
)

class LiveReadinessMonitor {
    companion object {
        const val PENDING_PROBE_CAP = 500
        const val MARKOUT_HISTORY_CAP = 500
        const val CLOSED_TRADES_CAP = 1000
    }

    private val pendingProbes = arrayOfNulls<PendingMarkoutProbe>(PENDING_PROBE_CAP)
    private var pendingCount = 0

    private val markout5sBpsHistory = DoubleArray(MARKOUT_HISTORY_CAP)
    private var markoutHead = 0
    private var markoutCount = 0

    private val closedTrades = arrayOfNulls<ClosedTradeMetric>(CLOSED_TRADES_CAP)
    private var closedHead = 0
    private var closedCount = 0

    private var maxDrawdownPct = 0.0
    private var accountingMismatchCount = 0

    fun exportState(): PersistedReadinessState {
        val markouts = ArrayList<Double>(markoutCount)
        for (i in 0 until markoutCount) {
            markouts.add(markout5sBpsHistory[(markoutHead + i) % MARKOUT_HISTORY_CAP])
        }
        val trades = ArrayList<ClosedTradeMetric>(closedCount)
        for (i in 0 until closedCount) {
            closedTrades[(closedHead + i) % CLOSED_TRADES_CAP]?.let { trades.add(it) }
        }
        return PersistedReadinessState(
            version = 1,
            markout5sBpsHistory = markouts,
            closedTrades = trades,
            maxDrawdownPct = maxDrawdownPct,
            accountingMismatchCount = accountingMismatchCount,
        )
    }

    fun hydrateState(state: PersistedReadinessState?): Boolean {
        if (state == null) return false
        val markoutsRaw = state.markout5sBpsHistory.takeLast(MARKOUT_HISTORY_CAP)
        for (m in markoutsRaw) {
            if (!m.isFinite()) return false
        }
        val tradesRaw = state.closedTrades.takeLast(CLOSED_TRADES_CAP)
        for (t in tradesRaw) {
            if (!t.profitUsdt.isFinite() || !t.profitRatio.isFinite() || !t.feeUsdt.isFinite() || !t.notionalUsdt.isFinite()) {
                return false
            }
        }
        pendingCount = 0
        markout5sBpsHistory.fill(0.0)
        markoutHead = 0
        markoutCount = 0
        for (m in markoutsRaw) pushMarkout(m)

        closedHead = 0
        closedCount = 0
        for (tr in tradesRaw) recordClosedTrade(tr)

        maxDrawdownPct = if (state.maxDrawdownPct.isFinite() && state.maxDrawdownPct >= 0.0) state.maxDrawdownPct else 0.0
        accountingMismatchCount = if (state.accountingMismatchCount >= 0) state.accountingMismatchCount else 0
        return true
    }

    fun reset() {
        pendingCount = 0
        pendingProbes.fill(null)
        markout5sBpsHistory.fill(0.0)
        markoutHead = 0
        markoutCount = 0
        closedHead = 0
        closedCount = 0
        closedTrades.fill(null)
        maxDrawdownPct = 0.0
        accountingMismatchCount = 0
    }

    fun recordBuyFill(id: String, symbol: String, fillPrice: Double, fillTsMs: Long) {
        if (!fillPrice.isFinite() || fillPrice <= 0.0) return
        val probe = PendingMarkoutProbe(id, symbol, fillPrice, fillTsMs)
        if (pendingCount < PENDING_PROBE_CAP) {
            pendingProbes[pendingCount++] = probe
        } else {
            var oldestIdx = 0
            var oldestTs = pendingProbes[0]?.fillTsMs ?: Long.MAX_VALUE
            for (i in 1 until PENDING_PROBE_CAP) {
                val ts = pendingProbes[i]?.fillTsMs ?: Long.MAX_VALUE
                if (ts < oldestTs) {
                    oldestTs = ts
                    oldestIdx = i
                }
            }
            pendingProbes[oldestIdx] = probe
        }
    }

    private fun pushMarkout(markoutBps: Double) {
        if (markoutCount == MARKOUT_HISTORY_CAP) {
            markout5sBpsHistory[markoutHead] = markoutBps
            markoutHead = (markoutHead + 1) % MARKOUT_HISTORY_CAP
        } else {
            val tail = (markoutHead + markoutCount) % MARKOUT_HISTORY_CAP
            markout5sBpsHistory[tail] = markoutBps
            markoutCount++
        }
    }

    fun resolveMarkouts(
        nowMs: Long,
        getFairPrice: (String) -> Double?,
        onResolved: (String, Double, Long) -> Unit,
    ) {
        var i = pendingCount - 1
        while (i >= 0) {
            val probe = pendingProbes[i]
            if (probe == null || nowMs - probe.fillTsMs < 5_000L) {
                i--
                continue
            }
            val fair = getFairPrice(probe.symbol)
            if (fair != null && fair.isFinite() && fair > 0.0) {
                val markoutBps = ((fair - probe.fillPrice) / probe.fillPrice) * 1e4
                pushMarkout(markoutBps)
                onResolved(probe.symbol, markoutBps, nowMs)
                pendingProbes[i] = pendingProbes[pendingCount - 1]
                pendingProbes[--pendingCount] = null
            } else if (nowMs - probe.fillTsMs > 15_000L) {
                pendingProbes[i] = pendingProbes[pendingCount - 1]
                pendingProbes[--pendingCount] = null
            }
            i--
        }
    }

    fun recordClosedTrade(metric: ClosedTradeMetric) {
        if (closedCount == CLOSED_TRADES_CAP) {
            closedTrades[closedHead] = metric
            closedHead = (closedHead + 1) % CLOSED_TRADES_CAP
        } else {
            val tail = (closedHead + closedCount) % CLOSED_TRADES_CAP
            closedTrades[tail] = metric
            closedCount++
        }
    }

    fun observeAccountHealth(drawdownPct: Double, conservationDiffUsdt: Double) {
        if (drawdownPct.isFinite() && drawdownPct > maxDrawdownPct) {
            maxDrawdownPct = drawdownPct
        }
        if (!conservationDiffUsdt.isFinite() || conservationDiffUsdt >= 0.01) {
            accountingMismatchCount++
        }
    }

    fun getStatus(
        totalOrdersPlaced: Int,
        totalFilledOrders: Int,
        totalAdverseCancels: Int,
        totalStaleCancels: Int,
        avgSlippageBps: Double,
        ssotFillRatePct: Double? = null,
        ssotCancelToFillRatio: Double? = null,
    ): ReadinessStatusSnapshot {
        val fillRatePctResolved = ssotFillRatePct ?: if (totalOrdersPlaced > 0) {
            (totalFilledOrders.toDouble() / totalOrdersPlaced.toDouble()) * 100.0
        } else 0.0
        val totalCancels = totalAdverseCancels + totalStaleCancels
        val cancelToFillRatio = ssotCancelToFillRatio ?: if (totalFilledOrders > 0) {
            totalCancels.toDouble() / totalFilledOrders.toDouble()
        } else {
            totalCancels.toDouble()
        }

        var markoutSum = 0.0
        var adverseFills = 0
        for (i in 0 until markoutCount) {
            val m = markout5sBpsHistory[(markoutHead + i) % MARKOUT_HISTORY_CAP]
            markoutSum += m
            if (m < 0.0) adverseFills++
        }
        val avgMarkout5sBps = if (markoutCount > 0) markoutSum / markoutCount.toDouble() else 0.0
        val adverseFillPct = if (markoutCount > 0) adverseFills.toDouble() / markoutCount.toDouble() else 0.0

        var grossWin = 0.0
        var grossLoss = 0.0
        var netBpsSum = 0.0
        for (i in 0 until closedCount) {
            val tr = closedTrades[(closedHead + i) % CLOSED_TRADES_CAP] ?: continue
            if (tr.profitUsdt > 0.0) grossWin += tr.profitUsdt
            else if (tr.profitUsdt < 0.0) grossLoss += abs(tr.profitUsdt)
            netBpsSum += tr.profitRatio * 1e4
        }
        val profitFactor = when {
            grossLoss > 1e-12 -> grossWin / grossLoss
            grossWin > 0.0 -> 99.0
            else -> 0.0
        }
        val netExpectancyBps = if (closedCount > 0) netBpsSum / closedCount.toDouble() else 0.0

        val criteria = ReadinessGateCriteria(
            closedTradesMin200 = closedCount >= 200,
            fillRateMin60Pct = fillRatePctResolved >= 60.0,
            avgSlippageMaxMinus05Bps = totalFilledOrders > 0 && avgSlippageBps <= -0.5,
            avgMarkout5sMin05Bps = markoutCount > 0 && avgMarkout5sBps >= 0.5,
            adverseFillMax38Pct = markoutCount > 0 && adverseFillPct <= 0.38,
            cancelToFillMax12 = totalFilledOrders > 0 && cancelToFillRatio <= 12.0,
            profitFactorMin135 = profitFactor >= 1.35,
            netExpectancyMin8Bps = netExpectancyBps >= 8.0,
            maxDrawdownBelow1Pct = maxDrawdownPct < 1.0,
            zeroAccountingMismatch = accountingMismatchCount == 0,
        )

        return ReadinessStatusSnapshot(
            readyForLiveCapital = criteria.allMet(),
            closedTrades = closedCount,
            requiredTrades = 200,
            fillRatePct = fillRatePctResolved,
            avgSlippageBps = avgSlippageBps,
            avgMarkout5sBps = avgMarkout5sBps,
            markoutSampleCount = markoutCount,
            adverseFillPct = adverseFillPct * 100.0,
            cancelToFillRatio = cancelToFillRatio,
            profitFactor = profitFactor,
            netExpectancyBps = netExpectancyBps,
            maxDrawdownPct = maxDrawdownPct,
            accountingMismatchCount = accountingMismatchCount,
            criteria = criteria,
        )
    }
}
