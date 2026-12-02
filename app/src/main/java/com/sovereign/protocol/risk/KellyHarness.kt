package com.sovereign.protocol.risk

import com.sovereign.protocol.config.SovereignTelemetryConfig
import com.sovereign.protocol.core.MathUtils.clip
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.tanh

/**
 * Sovereign Protocol — Bayesian-Smoothed Fractional Kelly, Ergodic Slot Allocation,
 * Irreversible Staircase Profit-Lock & Dual-Horizon Risk Control.
 * 1:1 port of src/risk/kelly-harness.ts.
 */
object KellyConstants {
    const val BETA_PRIOR_ALPHA: Double = 5.0
    const val BETA_PRIOR_BETA: Double = 5.0
    const val BREAKEVEN_DUST_THRESHOLD_RATIO: Double = 0.0002
    const val MIN_LOSS_DENOMINATOR_RATIO: Double = 0.003
    const val DEFAULT_PRIOR_WIN_RATIO: Double = 0.006
    const val MIN_RISK_BUDGET_RATIO: Double = 0.0025
    const val MAX_RISK_BUDGET_RATIO: Double = 0.025
    const val MAX_DRAWDOWN_RATIO: Double = 0.03
    const val MAX_EXPOSURE_RATIO_STANDARD: Double = 0.75
}

data class ClosedTradeStat(
    val pnlRatio: Double,
    val timestampMs: Long,
)

data class ProfitLockState(
    val initialCapitalUsdt: Double,
    val realizedEquityHwmUsdt: Double,
    val lockedProfitFloorUsdt: Double,
    val consecutiveLossStreak: Int,
    val lastLossAtMs: Long = 0L,
)

class MutableProfitLockStateHolder(
    var initialCapitalUsdt: Double = 10.0,
    var realizedEquityHwmUsdt: Double = 10.0,
    var lockedProfitFloorUsdt: Double = 9.70,
    var consecutiveLossStreak: Int = 0,
    var lastLossAtMs: Long = 0L,
)

class MutableDualHorizonControlResult(
    var lockCushionUsdt: Double = 0.0,
    var cbCushionUsdt: Double = 0.0,
    var activeCushionUsdt: Double = 0.0,
    var normalizedLockRatio: Double = 0.0,
    var tauLock: Double = 0.0,
    var streakDamping: Double = 1.0,
    var velocityMultiplier: Double = 1.0,
    var riskThrottleFactor: Double = 1.0,
)

class MutableFoldedSlotsResult(
    var maxSlots: Int = 1,
    var riskAvailUsdt: Double = 0.0,
)

class MutableDynamicSlotPlan(
    var maxSlots: Int = 1,
    var exposureCapRatio: Double = 0.98,
    var convictionFactor: Double = 1.0,
)

data class BayesianKellyStats(
    val sampleSize: Int,
    val wins: Int,
    val smoothedWinProb: Double,
    val avgWinRatio: Double,
    val avgLossRatio: Double,
    val payoffRatio: Double,
    val rawKellyStar: Double,
    val cappedKellyFraction: Double = min(rawKellyStar, SovereignTelemetryConfig.KELLY_P_BAYES_CAP * smoothedWinProb),
)

data class TopUpCompletionResult(
    val approved: Boolean,
    val topUpNotionalUsdt: Double,
    val floorNotional: Double,
    val targetTotalNotional: Double,
)

enum class SizingRejectReason {
    CIRCUIT_BREAKER_ACTIVE,
    PROFIT_FLOOR_REACHED,
    MAX_CONCURRENT_POSITIONS,
    EXPOSURE_CAP_REACHED,
    MICRO_ACCOUNT_SL_EXCEEDS_RISK_CAP,
    BELOW_EXCHANGE_MIN_NOTIONAL,
    INVALID_ACCOUNT_OR_SL,
}

data class KellySizingResult(
    val approved: Boolean,
    val notionalUsdt: Double,
    val riskBudgetRatio: Double,
    val rawKellyStar: Double,
    val smoothedWinProb: Double,
    val payoffRatio: Double,
    val sampleSize: Int,
    val isMicroAccount: Boolean,
    val maxConcurrentPositions: Int,
    val maxNotionalFraction: Double,
    val drawdownRatio: Double,
    val dynamicMaxSlots: Int = 1,
    val exposureCapRatio: Double = 0.98,
    val convictionFactor: Double = 1.0,
    val velocityMultiplier: Double? = null,
    val riskThrottleFactor: Double? = null,
    val activeCushionUsdt: Double? = null,
    val cappedKellyFraction: Double = 0.0,
    val rejectReason: SizingRejectReason? = null,
    val detail: String,
)

object KellyMath {
    private val LN10 = ln(10.0)

    fun computeWealthCoordinate(equityUsdt: Double): Double {
        val e = if (equityUsdt.isFinite()) equityUsdt else 10.0
        return clip(ln(max(10.0, e) / 10.0) / LN10, 0.0, 1.0)
    }

    fun computeDynamicSlotCount(equityUsdt: Double, minNotionalUsdt: Double = 5.0): Int {
        val e = if (equityUsdt.isFinite()) max(0.0, equityUsdt) else 0.0
        val effMin = max(5.0, if (minNotionalUsdt.isFinite()) minNotionalUsdt else 5.0)
        if (e < max(11.40, 2.28 * effMin)) return 1
        if (e < 3.5 * effMin) return 2
        return 3
    }

    fun computeErgodicExposureCapRatio(equityUsdt: Double): Double {
        val e = if (equityUsdt.isFinite()) max(0.0, equityUsdt) else 0.0
        if (e < 11.40) return 0.98
        if (e < 30.0) return 0.95
        return 0.85
    }

    fun resolveEffectiveMinNotional(equityUsdt: Double, minNotionalUsdt: Double): Double {
        val baseMin = max(0.1, if (minNotionalUsdt.isFinite()) minNotionalUsdt else 5.0)
        return if (equityUsdt >= 25.0) max(5.0, baseMin) else baseMin
    }

    fun computeIrreversibleProfitFloor(
        initialCapitalUsdt: Double,
        highWaterMarkEquityUsdt: Double,
        previousFloorUsdt: Double,
        maxDrawdownRatio: Double = KellyConstants.MAX_DRAWDOWN_RATIO,
        minNotionalUsdt: Double = 5.0,
    ): Double {
        val initialCap = if (initialCapitalUsdt.isFinite() && initialCapitalUsdt > 0.0) initialCapitalUsdt else 100.0
        val hwm = if (highWaterMarkEquityUsdt.isFinite() && highWaterMarkEquityUsdt > 0.0) {
            max(initialCap, highWaterMarkEquityUsdt)
        } else {
            initialCap
        }
        val ddRatio = clip(if (maxDrawdownRatio.isFinite()) maxDrawdownRatio else KellyConstants.MAX_DRAWDOWN_RATIO, 0.005, 0.25)
        val minNotional = if (minNotionalUsdt.isFinite() && minNotionalUsdt > 0.0) minNotionalUsdt else 5.0

        val baseFloor = (1.0 - ddRatio) * initialCap
        val prevFloor = if (previousFloorUsdt.isFinite() && previousFloorUsdt > 0.0) {
            max(previousFloorUsdt, baseFloor)
        } else {
            baseFloor
        }

        val u = computeWealthCoordinate(hwm)
        val lambdaLock = 0.35 + 0.45 * u
        val stepSize = 0.50
        val completedSteps = max(0.0, floor((hwm - initialCap) / stepSize))
        val rawLock = if (completedSteps >= 1.0) initialCap + lambdaLock * (completedSteps * stepSize) else baseFloor

        val deltaRunway = max(0.015 * hwm, 4.0 * max(5.0, minNotional) * 0.0025)
        val solvencyCap = hwm - deltaRunway
        val nextFloor = max(prevFloor, max(baseFloor, min(rawLock, solvencyCap)))
        return if (nextFloor.isFinite()) nextFloor else baseFloor
    }

    fun computeTopUpCompletionNotional(
        equityUsdt: Double,
        freeUsdt: Double,
        openCryptoExposureUsdt: Double,
        currentPositionValueUsdt: Double,
        slPct: Double,
        minNotionalUsdt: Double,
        continuumScore: Double = 0.26,
        compositeToxicity: Double = 0.0,
        spoofScore: Double = 0.0,
        liquidityVacuum: Double = 0.0,
        lockedProfitFloorUsdt: Double? = null,
        peakEquityUsdt: Double,
        maxDrawdownRatio: Double = KellyConstants.MAX_DRAWDOWN_RATIO,
        dynamicMaxSlots: Int? = null,
    ): TopUpCompletionResult {
        val eq = if (equityUsdt.isFinite()) max(0.0, equityUsdt) else 0.0
        val minNotional = resolveEffectiveMinNotional(eq, minNotionalUsdt)
        val dynamicSlots = if (dynamicMaxSlots != null && dynamicMaxSlots >= 1) {
            min(3, dynamicMaxSlots)
        } else {
            computeDynamicSlotCount(eq, minNotional)
        }
        val exposureCapRatio = computeErgodicExposureCapRatio(eq)
        val perSlotCap = (exposureCapRatio * eq) / dynamicSlots.toDouble()
        val floorNotional = when {
            dynamicSlots >= 2 -> min(perSlotCap, max(minNotional, if (eq >= 50.0) 20.0 * (eq / 100.0) else 5.50))
            eq >= 50.0 -> max(minNotional, 35.0 * (eq / 100.0))
            eq >= 10.0 -> 0.70 * exposureCapRatio * eq
            else -> minNotional
        }

        if (eq < 10.0 ||
            !freeUsdt.isFinite() || freeUsdt <= 0.0 ||
            !openCryptoExposureUsdt.isFinite() || openCryptoExposureUsdt < 0.0 ||
            !currentPositionValueUsdt.isFinite() || currentPositionValueUsdt < 0.0 ||
            !slPct.isFinite() || slPct <= 0.0 ||
            currentPositionValueUsdt >= floorNotional - 1e-9
        ) {
            return TopUpCompletionResult(false, 0.0, floorNotional, floorNotional)
        }

        val u = computeWealthCoordinate(eq)
        val wBase = 0.98 - (0.98 - 0.70) * u.pow(1.4)
        val wLow = max(0.60, wBase - 0.05)
        val wHigh = min(0.98, wBase + 0.05)

        val safeCompTox = if (compositeToxicity.isFinite()) compositeToxicity else 0.0
        val safeSpoof = if (spoofScore.isFinite()) spoofScore else 0.0
        val safeLiqVac = if (liquidityVacuum.isFinite()) liquidityVacuum else 0.0
        val toxEff = clip(max(safeCompTox, max(safeSpoof, safeLiqVac)), 0.0, 0.85)
        val sVal = if (continuumScore.isFinite()) continuumScore else 0.26
        val wAlloc = if (eq < 25.0) {
            clip(0.95 + 0.03 * clip((sVal - 0.26) / 0.30, 0.0, 1.0) * (1.0 - toxEff), 0.95, 0.98)
        } else {
            clip(wLow + (wHigh - wLow) * clip((sVal - 0.26) / 0.30, 0.0, 1.0) * (1.0 - toxEff), wLow, wHigh)
        }

        val ddRatio = clip(if (maxDrawdownRatio.isFinite()) maxDrawdownRatio else KellyConstants.MAX_DRAWDOWN_RATIO, 0.005, 0.25)
        val peak = if (peakEquityUsdt.isFinite()) max(eq, peakEquityUsdt) else eq
        val cbCushion = max(0.0, eq - (1.0 - ddRatio) * peak)
        val lockCushion = if (lockedProfitFloorUsdt != null && lockedProfitFloorUsdt.isFinite()) {
            max(0.0, eq - max(0.0, lockedProfitFloorUsdt))
        } else {
            cbCushion
        }
        val cBind = min(lockCushion, cbCushion)

        val perSlotTarget = if (dynamicSlots >= 2) {
            perSlotCap * (0.90 + 0.10 * clip((sVal - 0.26) / 0.30, 0.0, 1.0) * (1.0 - toxEff))
        } else {
            max(floorNotional, wAlloc * (freeUsdt + currentPositionValueUsdt))
        }
        val targetTotalNotional = min(
            exposureCapRatio * eq,
            min(
                if (dynamicSlots >= 2) min(perSlotCap, max(floorNotional, perSlotTarget)) else perSlotTarget,
                cBind / slPct,
            ),
        )
        val remainingExposureCap = max(0.0, exposureCapRatio * eq - openCryptoExposureUsdt)
        val delta = min(targetTotalNotional - currentPositionValueUsdt, min(freeUsdt, remainingExposureCap))
        val approved = delta.isFinite() && delta >= minNotional - 1e-9 && cBind >= 1.5 * minNotional * slPct

        return TopUpCompletionResult(
            approved = approved,
            topUpNotionalUsdt = if (approved) round(delta * 1e6) / 1e6 else 0.0,
            floorNotional = floorNotional,
            targetTotalNotional = targetTotalNotional,
        )
    }

    private fun fastTanhKelly(x: Double): Double {
        if (x.isNaN() || x == 0.0) return 0.0
        if (x >= 4.97) return 1.0
        if (x <= -4.97) return -1.0
        if (x > 3.2) {
            val e = exp(-2.0 * x)
            return (1.0 - e) / (1.0 + e)
        }
        if (x < -3.2) {
            val e = exp(2.0 * x)
            return (e - 1.0) / (e + 1.0)
        }
        val x2 = x * x
        val num = x * (135135.0 + x2 * (17325.0 + x2 * (378.0 + x2)))
        val den = 135135.0 + x2 * (62370.0 + x2 * (3150.0 + 28.0 * x2))
        return num / den
    }

    fun computeRollingEdgeBoost(closedTrades: List<ClosedTradeStat>): Double {
        if (closedTrades.isEmpty()) return 0.0
        var counted = 0
        var wins15 = 0
        var winSum15 = 0.0
        var lossSum15 = 0.0
        var i = closedTrades.size - 1
        while (i >= 0 && counted < 15) {
            val r = closedTrades[i].pnlRatio
            if (r.isFinite() && abs(r) >= KellyConstants.BREAKEVEN_DUST_THRESHOLD_RATIO) {
                counted++
                if (r > 0.0) {
                    wins15++
                    winSum15 += r
                } else {
                    lossSum15 += abs(r)
                }
            }
            i--
        }
        if (counted < 5) return 0.0
        val winRate15 = wins15.toDouble() / counted.toDouble()
        val profitFactor15 = when {
            lossSum15 > 1e-9 -> winSum15 / lossSum15
            winSum15 > 0.0 -> 10.0
            else -> 0.0
        }
        if (winRate15 >= 0.60 && profitFactor15 > 1.40) {
            return 0.25 *
                clip((winRate15 - 0.55) / 0.30, 0.0, 1.0) *
                clip((profitFactor15 - 1.2) / 1.5, 0.0, 1.0)
        }
        return 0.0
    }

    fun computeDualHorizonControlInto(
        equityUsdt: Double,
        peakEquityUsdt: Double,
        lockedProfitFloorUsdt: Double,
        consecutiveLossStreak: Int = 0,
        uncertainty: Double = 0.0,
        edgeScore: Double = 0.0,
        maxDrawdownRatio: Double = KellyConstants.MAX_DRAWDOWN_RATIO,
        closedTrades: List<ClosedTradeStat> = emptyList(),
        out: MutableDualHorizonControlResult,
        rollEdgeBoostOverride: Double = Double.NaN,
    ): MutableDualHorizonControlResult {
        val equity = if (equityUsdt.isFinite()) max(0.0, equityUsdt) else 0.0
        val peak = if (peakEquityUsdt.isFinite()) max(equity, peakEquityUsdt) else equity
        val floor = if (lockedProfitFloorUsdt.isFinite()) max(0.0, lockedProfitFloorUsdt) else 0.0
        val ddRatio = clip(if (maxDrawdownRatio.isFinite()) maxDrawdownRatio else KellyConstants.MAX_DRAWDOWN_RATIO, 0.005, 0.25)
        val streak = consecutiveLossStreak.coerceIn(0, 8)
        val unc = clip(if (uncertainty.isFinite()) uncertainty else 0.0, 0.0, 1.0)
        val edge = clip(if (edgeScore.isFinite()) edgeScore else 0.0, -1.0, 1.0)

        val lockCushionUsdt = max(0.0, equity - floor)
        val cbCushionUsdt = max(0.0, equity - (1.0 - ddRatio) * peak)
        val activeCushionUsdt = min(lockCushionUsdt, cbCushionUsdt)
        val normalizedLockRatio = lockCushionUsdt / max(ddRatio * equity, 1e-9)
        val tauLock = fastTanhKelly(lockCushionUsdt / max(0.015 * equity, 1e-9))
        val streakDamping = if (streak == 0) 1.0 else exp(-0.25 * streak)

        val rollEdgeBoost = if (rollEdgeBoostOverride.isFinite()) {
            rollEdgeBoostOverride
        } else {
            computeRollingEdgeBoost(closedTrades)
        }

        val baseVelocity = if (normalizedLockRatio > 1.0 && unc < 0.6666666666666666 && edge > -1.0) {
            1.0 +
                0.45 *
                fastTanhKelly(normalizedLockRatio - 1.0) *
                max(0.0, 1.0 - 1.5 * unc) *
                clip(0.5 + 0.5 * edge, 0.0, 1.0)
        } else {
            1.0
        }
        val velocityMultiplier = clip(baseVelocity + rollEdgeBoost, 1.0, 1.45)

        val curDrawdownRatio = if (peak > 0.0) max(0.0, (peak - equity) / peak) else 0.0
        var riskThrottleFactor = tauLock * streakDamping * velocityMultiplier
        if (lockCushionUsdt > 1.00 && curDrawdownRatio < 0.015) {
            riskThrottleFactor = max(0.40, riskThrottleFactor)
        }

        out.lockCushionUsdt = lockCushionUsdt
        out.cbCushionUsdt = cbCushionUsdt
        out.activeCushionUsdt = activeCushionUsdt
        out.normalizedLockRatio = normalizedLockRatio
        out.tauLock = tauLock
        out.streakDamping = streakDamping
        out.velocityMultiplier = velocityMultiplier
        out.riskThrottleFactor = riskThrottleFactor
        return out
    }

    fun foldMaxSlotsByRiskBudgetInto(
        equityUsdt: Double,
        minNotionalUsdt: Double,
        slPct: Double,
        baseMaxSlots: Int,
        openPositionsCount: Int,
        activeCushionUsdt: Double,
        openSlRiskUsdt: Double,
        gammaBuf: Double = 1.0,
        out: MutableFoldedSlotsResult,
    ): MutableFoldedSlotsResult {
        val gBuf = if (gammaBuf.isFinite() && gammaBuf > 0.0) gammaBuf else 1.0
        val openRisk = max(0.0, if (openSlRiskUsdt.isFinite()) openSlRiskUsdt else 0.0)
        val activeCushion = max(0.0, if (activeCushionUsdt.isFinite()) activeCushionUsdt else 0.0)
        val riskAvailUsdt = max(0.0, activeCushion / gBuf - openRisk)
        val baseSlots = baseMaxSlots.coerceIn(1, 3)
        val minNotional = resolveEffectiveMinNotional(equityUsdt, minNotionalUsdt)
        val perSlotRisk = max(1e-6, minNotional * max(0.001, slPct))
        val affordableNewSlots = floor(riskAvailUsdt / perSlotRisk).toInt()

        out.maxSlots = max(1, min(baseSlots, openPositionsCount + max(0, affordableNewSlots)))
        out.riskAvailUsdt = riskAvailUsdt
        return out
    }

    fun computeDynamicSlotPlanInto(
        equityUsdt: Double,
        minNotionalUsdt: Double,
        bTrend: Double,
        bToxic: Double,
        uncertainty: Double,
        edgeScore: Double,
        marketBreadth: Double,
        out: MutableDynamicSlotPlan,
    ): MutableDynamicSlotPlan {
        val equity = if (equityUsdt.isFinite()) max(0.0, equityUsdt) else 0.0
        val minNotional = resolveEffectiveMinNotional(equity, minNotionalUsdt)
        val dynamicSlots = computeDynamicSlotCount(equity, minNotional)
        val exposureCap = computeErgodicExposureCapRatio(equity)

        if (equity < 50.0) {
            out.maxSlots = dynamicSlots
            out.exposureCapRatio = exposureCap
            out.convictionFactor = 1.0
            return out
        }

        val bTr = clip(if (bTrend.isFinite()) bTrend else 0.25, 0.0, 1.0)
        val bTox = clip(if (bToxic.isFinite()) bToxic else 0.10, 0.0, 1.0)
        val unc = clip(if (uncertainty.isFinite()) uncertainty else 0.10, 0.0, 1.0)
        val edge = clip(if (edgeScore.isFinite()) edgeScore else 0.0, -1.0, 1.0)
        val breadth = clip(if (marketBreadth.isFinite()) marketBreadth else 0.50, 0.0, 1.0)

        val conviction = clip(
            0.55 + 0.35 * bTr + 0.30 * breadth + 0.20 * max(0.0, edge) - 0.50 * unc - 0.60 * bTox,
            0.25,
            1.35,
        )

        out.maxSlots = dynamicSlots
        out.exposureCapRatio = exposureCap
        out.convictionFactor = conviction
        return out
    }

    fun computeBayesianKellyStats(closedTrades: List<ClosedTradeStat>): BayesianKellyStats {
        var wins = 0
        var losses = 0
        var winSum = 0.0
        var lossSum = 0.0

        for (i in closedTrades.indices) {
            val r = closedTrades[i].pnlRatio
            if (!r.isFinite() || abs(r) < KellyConstants.BREAKEVEN_DUST_THRESHOLD_RATIO) continue
            if (r > 0.0) {
                wins++
                winSum += r
            } else {
                losses++
                lossSum += abs(r)
            }
        }

        val sampleSize = wins + losses
        val smoothedWinProb = (wins + KellyConstants.BETA_PRIOR_ALPHA) /
            (sampleSize + KellyConstants.BETA_PRIOR_ALPHA + KellyConstants.BETA_PRIOR_BETA)

        val shrinkWeight = sampleSize.toDouble() / (sampleSize + 15.0)
        val empWin = if (wins > 0) winSum / wins else KellyConstants.DEFAULT_PRIOR_WIN_RATIO
        val avgWinRatio = shrinkWeight * empWin + (1.0 - shrinkWeight) * KellyConstants.DEFAULT_PRIOR_WIN_RATIO

        val empLoss = if (losses > 0) lossSum / losses else KellyConstants.MIN_LOSS_DENOMINATOR_RATIO
        val avgLossRatio = shrinkWeight * empLoss + (1.0 - shrinkWeight) * KellyConstants.MIN_LOSS_DENOMINATOR_RATIO

        val payoffRatio = avgWinRatio / max(avgLossRatio, KellyConstants.MIN_LOSS_DENOMINATOR_RATIO)
        val rawKellyStar = if (payoffRatio > 0.0) max(0.0, smoothedWinProb - (1.0 - smoothedWinProb) / payoffRatio) else 0.0
        val cappedKellyFraction = SovereignTelemetryConfig.computeCappedKellyFraction(
            rawKellyStar.toFloat(),
            smoothedWinProb.toFloat(),
        ).toDouble()

        return BayesianKellyStats(
            sampleSize = sampleSize,
            wins = wins,
            smoothedWinProb = smoothedWinProb,
            avgWinRatio = avgWinRatio,
            avgLossRatio = avgLossRatio,
            payoffRatio = payoffRatio,
            rawKellyStar = rawKellyStar,
            cappedKellyFraction = cappedKellyFraction,
        )
    }
}

class KellyHarness(val maxDrawdownRatio: Double = KellyConstants.MAX_DRAWDOWN_RATIO) {
    private val dualScratch = MutableDualHorizonControlResult()
    private var cachedTradesRef: List<ClosedTradeStat>? = null
    private var cachedTradesSize: Int = -1
    private var cachedLastTradeTs: Long = Long.MIN_VALUE
    private var cachedBayesianStats: BayesianKellyStats? = null
    private var cachedRollEdgeBoost: Double = 0.0

    private fun ensureStatsCached(closedTrades: List<ClosedTradeStat>): BayesianKellyStats {
        val sz = closedTrades.size
        val lastTs = if (sz > 0) closedTrades[sz - 1].timestampMs else 0L
        val existing = cachedBayesianStats
        if (existing != null && cachedTradesRef === closedTrades && cachedTradesSize == sz && cachedLastTradeTs == lastTs) {
            return existing
        }
        val computedStats = KellyMath.computeBayesianKellyStats(closedTrades)
        val computedRoll = KellyMath.computeRollingEdgeBoost(closedTrades)
        cachedTradesRef = closedTrades
        cachedTradesSize = sz
        cachedLastTradeTs = lastTs
        cachedBayesianStats = computedStats
        cachedRollEdgeBoost = computedRoll
        return computedStats
    }

    fun computeDrawdownRatio(totalEquityUsdt: Double, peakEquityUsdt: Double): Double {
        if (!totalEquityUsdt.isFinite() || !peakEquityUsdt.isFinite() || peakEquityUsdt <= 0.0) return 0.0
        return max(0.0, (peakEquityUsdt - totalEquityUsdt) / peakEquityUsdt)
    }

    fun isDrawdownBreached(totalEquityUsdt: Double, peakEquityUsdt: Double): Boolean =
        computeDrawdownRatio(totalEquityUsdt, peakEquityUsdt) >= maxDrawdownRatio

    fun sizePosition(
        equityUsdt: Double,
        freeUsdt: Double,
        openCryptoExposureUsdt: Double,
        openPositionsCount: Int,
        slPct: Double,
        minNotionalUsdt: Double,
        closedTrades: List<ClosedTradeStat>,
        peakEquityUsdt: Double,
        circuitBreakerTriggered: Boolean = false,
        openSlRiskUsdt: Double = 0.0,
        dynamicMaxSlots: Int? = null,
        exposureCapRatio: Double? = null,
        convictionFactor: Double = 1.0,
        lockedProfitFloorUsdt: Double? = null,
        consecutiveLossStreak: Int = 0,
        uncertainty: Double = 0.0,
        edgeScore: Double = 0.0,
        continuumScore: Double = 0.26,
        compositeToxicity: Double = 0.0,
        gammaBuf: Double = 1.0,
        spoofScore: Double = 0.0,
        liquidityVacuum: Double = 0.0,
        harvestModeActive: Boolean = false,
    ): KellySizingResult {
        val stats = ensureStatsCached(closedTrades)
        val cachedRoll = cachedRollEdgeBoost
        val cappedKelly = stats.cappedKellyFraction
        val drawdownRatio = computeDrawdownRatio(equityUsdt, peakEquityUsdt)

        if (!equityUsdt.isFinite() || equityUsdt <= 0.0 ||
            !freeUsdt.isFinite() || freeUsdt < 0.0 ||
            !openCryptoExposureUsdt.isFinite() || openCryptoExposureUsdt < 0.0 ||
            !slPct.isFinite() || slPct <= 0.0
        ) {
            return KellySizingResult(
                approved = false,
                notionalUsdt = 0.0,
                riskBudgetRatio = 0.0,
                rawKellyStar = stats.rawKellyStar,
                smoothedWinProb = stats.smoothedWinProb,
                payoffRatio = stats.payoffRatio,
                sampleSize = stats.sampleSize,
                isMicroAccount = false,
                maxConcurrentPositions = 1,
                maxNotionalFraction = 0.0,
                drawdownRatio = drawdownRatio,
                cappedKellyFraction = cappedKelly,
                rejectReason = SizingRejectReason.INVALID_ACCOUNT_OR_SL,
                detail = "Invalid equity, free balance, or stop-loss distance.",
            )
        }

        if (circuitBreakerTriggered || drawdownRatio >= maxDrawdownRatio) {
            return KellySizingResult(
                approved = false,
                notionalUsdt = 0.0,
                riskBudgetRatio = 0.0,
                rawKellyStar = stats.rawKellyStar,
                smoothedWinProb = stats.smoothedWinProb,
                payoffRatio = stats.payoffRatio,
                sampleSize = stats.sampleSize,
                isMicroAccount = equityUsdt < 2.0 * minNotionalUsdt,
                maxConcurrentPositions = 1,
                maxNotionalFraction = 0.0,
                drawdownRatio = drawdownRatio,
                cappedKellyFraction = cappedKelly,
                rejectReason = SizingRejectReason.CIRCUIT_BREAKER_ACTIVE,
                detail = String.format(java.util.Locale.US, "Drawdown %.2f%% >= %.2f%% limit.", drawdownRatio * 100.0, maxDrawdownRatio * 100.0),
            )
        }

        val effectiveSlPct = min(slPct, SovereignTelemetryConfig.MAX_STOP_LOSS_RATIO)
        val minNotional = max(SovereignTelemetryConfig.MIN_ORDER_NOTIONAL_USDT, KellyMath.resolveEffectiveMinNotional(equityUsdt, minNotionalUsdt))
        if (equityUsdt < SovereignTelemetryConfig.MIN_ELIGIBLE_EQUITY_USDT - 1e-9) {
            return KellySizingResult(
                approved = false,
                notionalUsdt = 0.0,
                riskBudgetRatio = 0.0,
                rawKellyStar = stats.rawKellyStar,
                smoothedWinProb = stats.smoothedWinProb,
                payoffRatio = stats.payoffRatio,
                sampleSize = stats.sampleSize,
                isMicroAccount = true,
                maxConcurrentPositions = 1,
                maxNotionalFraction = 0.0,
                drawdownRatio = drawdownRatio,
                dynamicMaxSlots = 1,
                cappedKellyFraction = cappedKelly,
                rejectReason = SizingRejectReason.BELOW_EXCHANGE_MIN_NOTIONAL,
                detail = String.format(java.util.Locale.US, "Equity $%.2f < $%.2f minNotional eligibility gate.", equityUsdt, SovereignTelemetryConfig.MIN_ELIGIBLE_EQUITY_USDT),
            )
        }

        val isMicroAccount = equityUsdt < max(15.0, 2.0 * minNotional)
        val dual = if (lockedProfitFloorUsdt != null && lockedProfitFloorUsdt.isFinite()) {
            KellyMath.computeDualHorizonControlInto(
                equityUsdt = equityUsdt,
                peakEquityUsdt = peakEquityUsdt,
                lockedProfitFloorUsdt = lockedProfitFloorUsdt,
                consecutiveLossStreak = consecutiveLossStreak,
                uncertainty = uncertainty,
                edgeScore = edgeScore,
                maxDrawdownRatio = maxDrawdownRatio,
                closedTrades = closedTrades,
                out = dualScratch,
                rollEdgeBoostOverride = cachedRoll,
            )
        } else null

        val convFactor = if (convictionFactor.isFinite()) clip(convictionFactor, 0.25, 1.35) else 1.0
        val openSlRisk = max(0.0, if (openSlRiskUsdt.isFinite()) openSlRiskUsdt else 0.0)
        val gBuf = if (gammaBuf.isFinite() && gammaBuf > 0.0) gammaBuf else 1.0
        val defaultDynamicSlots = KellyMath.computeDynamicSlotCount(equityUsdt, minNotional)
        val maxConcurrentPositions = when {
            equityUsdt < SovereignTelemetryConfig.TWO_SLOT_EQUITY_USDT -> 1
            harvestModeActive -> 1
            dynamicMaxSlots != null && dynamicMaxSlots >= 1 -> min(3, dynamicMaxSlots)
            else -> defaultDynamicSlots
        }

        val defaultCapRatio = KellyMath.computeErgodicExposureCapRatio(equityUsdt)
        val effExposureCap = if (exposureCapRatio != null && exposureCapRatio.isFinite()) {
            min(defaultCapRatio, max(0.25, exposureCapRatio))
        } else {
            defaultCapRatio
        }

        val uWealth = KellyMath.computeWealthCoordinate(equityUsdt)
        val wBase = 0.98 - (0.98 - 0.70) * uWealth.pow(1.4)
        val wLow = max(0.60, wBase - 0.05)
        val wHigh = min(0.98, wBase + 0.05)
        val safeCompTox = if (compositeToxicity.isFinite()) compositeToxicity else 0.0
        val safeSpoof = if (spoofScore.isFinite()) spoofScore else 0.0
        val safeLiqVac = if (liquidityVacuum.isFinite()) liquidityVacuum else 0.0
        val toxEff = clip(max(safeCompTox, max(safeSpoof, safeLiqVac)), 0.0, 0.85)
        val sVal = if (continuumScore.isFinite()) continuumScore else 0.26
        val wAlloc = clip(wLow + (wHigh - wLow) * clip((sVal - 0.26) / 0.30, 0.0, 1.0) * (1.0 - toxEff), wLow, wHigh)

        val maxNotionalFraction = when {
            maxConcurrentPositions >= 2 -> effExposureCap / maxConcurrentPositions.toDouble()
            isMicroAccount || equityUsdt < 50.0 -> effExposureCap
            else -> wAlloc
        }

        if (dual != null && dual.lockCushionUsdt < 1.5 * minNotional * effectiveSlPct) {
            return KellySizingResult(
                approved = false,
                notionalUsdt = 0.0,
                riskBudgetRatio = 0.0,
                rawKellyStar = stats.rawKellyStar,
                smoothedWinProb = stats.smoothedWinProb,
                payoffRatio = stats.payoffRatio,
                sampleSize = stats.sampleSize,
                isMicroAccount = isMicroAccount,
                maxConcurrentPositions = maxConcurrentPositions,
                maxNotionalFraction = maxNotionalFraction,
                drawdownRatio = drawdownRatio,
                dynamicMaxSlots = maxConcurrentPositions,
                exposureCapRatio = effExposureCap,
                convictionFactor = convFactor,
                velocityMultiplier = dual.velocityMultiplier,
                riskThrottleFactor = dual.riskThrottleFactor,
                activeCushionUsdt = dual.activeCushionUsdt,
                rejectReason = SizingRejectReason.PROFIT_FLOOR_REACHED,
                detail = String.format(java.util.Locale.US, "Lock cushion $%.4f < 1.5x min-lot SL risk $%.4f.", dual.lockCushionUsdt, 1.5 * minNotional * effectiveSlPct),
            )
        }

        if (openPositionsCount >= maxConcurrentPositions) {
            return KellySizingResult(
                approved = false,
                notionalUsdt = 0.0,
                riskBudgetRatio = 0.0,
                rawKellyStar = stats.rawKellyStar,
                smoothedWinProb = stats.smoothedWinProb,
                payoffRatio = stats.payoffRatio,
                sampleSize = stats.sampleSize,
                isMicroAccount = isMicroAccount,
                maxConcurrentPositions = maxConcurrentPositions,
                maxNotionalFraction = maxNotionalFraction,
                drawdownRatio = drawdownRatio,
                dynamicMaxSlots = maxConcurrentPositions,
                exposureCapRatio = effExposureCap,
                convictionFactor = convFactor,
                velocityMultiplier = dual?.velocityMultiplier,
                riskThrottleFactor = dual?.riskThrottleFactor,
                activeCushionUsdt = dual?.activeCushionUsdt,
                rejectReason = SizingRejectReason.MAX_CONCURRENT_POSITIONS,
                detail = "Open positions $openPositionsCount >= limit $maxConcurrentPositions.",
            )
        }

        if (isMicroAccount) {
            if (freeUsdt < minNotional - 1e-9) {
                return KellySizingResult(
                    approved = false,
                    notionalUsdt = 0.0,
                    riskBudgetRatio = 0.0,
                    rawKellyStar = stats.rawKellyStar,
                    smoothedWinProb = stats.smoothedWinProb,
                    payoffRatio = stats.payoffRatio,
                    sampleSize = stats.sampleSize,
                    isMicroAccount = true,
                    maxConcurrentPositions = 1,
                    maxNotionalFraction = 0.98,
                    drawdownRatio = drawdownRatio,
                    dynamicMaxSlots = 1,
                    exposureCapRatio = effExposureCap,
                    convictionFactor = convFactor,
                    velocityMultiplier = dual?.velocityMultiplier,
                    riskThrottleFactor = dual?.riskThrottleFactor,
                    activeCushionUsdt = dual?.activeCushionUsdt,
                    rejectReason = SizingRejectReason.BELOW_EXCHANGE_MIN_NOTIONAL,
                    detail = String.format(java.util.Locale.US, "Free USDT $%.2f < MEXC minNotional $%.2f.", freeUsdt, minNotional),
                )
            }
            if (equityUsdt * effectiveSlPct > KellyConstants.MAX_RISK_BUDGET_RATIO * equityUsdt + 1e-12) {
                return KellySizingResult(
                    approved = false,
                    notionalUsdt = 0.0,
                    riskBudgetRatio = 0.0,
                    rawKellyStar = stats.rawKellyStar,
                    smoothedWinProb = stats.smoothedWinProb,
                    payoffRatio = stats.payoffRatio,
                    sampleSize = stats.sampleSize,
                    isMicroAccount = true,
                    maxConcurrentPositions = 1,
                    maxNotionalFraction = 0.98,
                    drawdownRatio = drawdownRatio,
                    dynamicMaxSlots = 1,
                    exposureCapRatio = effExposureCap,
                    convictionFactor = convFactor,
                    velocityMultiplier = dual?.velocityMultiplier,
                    riskThrottleFactor = dual?.riskThrottleFactor,
                    activeCushionUsdt = dual?.activeCushionUsdt,
                    rejectReason = SizingRejectReason.MICRO_ACCOUNT_SL_EXCEEDS_RISK_CAP,
                    detail = String.format(java.util.Locale.US, "Micro-account SL %.2f%% exceeds 2.50%% max equity risk.", effectiveSlPct * 100.0),
                )
            }
        }

        val rawMaxExposureUsdt = equityUsdt * effExposureCap
        val maxExposureUsdt = if (isMicroAccount && openCryptoExposureUsdt <= 1e-9 &&
            equityUsdt >= minNotional - 1e-9 && rawMaxExposureUsdt < minNotional
        ) {
            min(equityUsdt, minNotional + 0.05)
        } else {
            rawMaxExposureUsdt
        }
        val remainingExposureCap = min(freeUsdt, max(0.0, maxExposureUsdt - openCryptoExposureUsdt))
        if (remainingExposureCap < minNotional - 1e-9 && freeUsdt >= minNotional - 1e-9) {
            return KellySizingResult(
                approved = false,
                notionalUsdt = 0.0,
                riskBudgetRatio = 0.0,
                rawKellyStar = stats.rawKellyStar,
                smoothedWinProb = stats.smoothedWinProb,
                payoffRatio = stats.payoffRatio,
                sampleSize = stats.sampleSize,
                isMicroAccount = isMicroAccount,
                maxConcurrentPositions = maxConcurrentPositions,
                maxNotionalFraction = maxNotionalFraction,
                drawdownRatio = drawdownRatio,
                dynamicMaxSlots = maxConcurrentPositions,
                exposureCapRatio = effExposureCap,
                convictionFactor = convFactor,
                velocityMultiplier = dual?.velocityMultiplier,
                riskThrottleFactor = dual?.riskThrottleFactor,
                activeCushionUsdt = dual?.activeCushionUsdt,
                rejectReason = SizingRejectReason.EXPOSURE_CAP_REACHED,
                detail = String.format(java.util.Locale.US, "Non-USDT exposure $%.2f near %.0f%% cap.", openCryptoExposureUsdt, effExposureCap * 100.0),
            )
        }

        val cBind = dual?.activeCushionUsdt ?: (equityUsdt * maxDrawdownRatio)
        val cushionCapNotional = max(0.0, cBind / gBuf - openSlRisk) / effectiveSlPct
        val hardcodedSlotTarget = max(minNotional, SovereignTelemetryConfig.HARDCODED_SLOT_NOTIONAL_USDT)
        val notionalUsdt: Double
        val fRisk: Double

        if (isMicroAccount && maxConcurrentPositions == 1) {
            val notionalCap = if (openCryptoExposureUsdt <= 1e-9 && equityUsdt >= minNotional - 1e-9 &&
                equityUsdt * maxNotionalFraction < minNotional
            ) {
                min(equityUsdt, minNotional + 0.05)
            } else {
                equityUsdt * maxNotionalFraction
            }
            val wMicro = clip(0.95 + 0.03 * clip((sVal - 0.26) / 0.30, 0.0, 1.0) * (1.0 - toxEff), 0.95, 0.98)
            val freeCapForMicro = if (wMicro * freeUsdt >= minNotional - 1e-9) wMicro * freeUsdt else freeUsdt
            val microCeiling = min(freeCapForMicro, min(notionalCap, min(freeUsdt, min(remainingExposureCap, cushionCapNotional))))
            notionalUsdt = min(microCeiling, hardcodedSlotTarget)
            fRisk = (notionalUsdt * effectiveSlPct) / equityUsdt
            if (notionalUsdt < minNotional - 1e-9) {
                val profitFloorBound = cushionCapNotional < minNotional && freeUsdt >= minNotional
                return KellySizingResult(
                    approved = false,
                    notionalUsdt = 0.0,
                    riskBudgetRatio = fRisk,
                    rawKellyStar = stats.rawKellyStar,
                    smoothedWinProb = stats.smoothedWinProb,
                    payoffRatio = stats.payoffRatio,
                    sampleSize = stats.sampleSize,
                    isMicroAccount = isMicroAccount,
                    maxConcurrentPositions = maxConcurrentPositions,
                    maxNotionalFraction = maxNotionalFraction,
                    drawdownRatio = drawdownRatio,
                    dynamicMaxSlots = maxConcurrentPositions,
                    exposureCapRatio = effExposureCap,
                    convictionFactor = convFactor,
                    velocityMultiplier = dual?.velocityMultiplier,
                    riskThrottleFactor = dual?.riskThrottleFactor,
                    activeCushionUsdt = dual?.activeCushionUsdt,
                    cappedKellyFraction = cappedKelly,
                    rejectReason = if (profitFloorBound) SizingRejectReason.PROFIT_FLOOR_REACHED else SizingRejectReason.BELOW_EXCHANGE_MIN_NOTIONAL,
                    detail = if (profitFloorBound) {
                        String.format(java.util.Locale.US, "Cushion cap $%.2f < minNotional $%.2f.", cushionCapNotional, minNotional)
                    } else {
                        String.format(java.util.Locale.US, "Computed notional $%.2f < MEXC minNotional $%.2f.", notionalUsdt, minNotional)
                    },
                )
            }
        } else if (maxConcurrentPositions >= 2) {
            val perSlotCapUsdt = (effExposureCap * equityUsdt) / maxConcurrentPositions.toDouble()
            val slotWeight = 0.90 + 0.10 * clip((sVal - 0.26) / 0.30, 0.0, 1.0) * (1.0 - toxEff)
            val preferredFloor = min(perSlotCapUsdt, max(minNotional, if (equityUsdt >= 50.0) 20.0 * (equityUsdt / 100.0) else 5.50))
            val desiredNotional = min(perSlotCapUsdt, max(preferredFloor, perSlotCapUsdt * slotWeight))
            notionalUsdt = min(hardcodedSlotTarget, min(desiredNotional, min(perSlotCapUsdt, min(freeUsdt, min(remainingExposureCap, cushionCapNotional)))))
            fRisk = (notionalUsdt * effectiveSlPct) / equityUsdt
            val cashSufficient = freeUsdt >= preferredFloor - 1e-9 && remainingExposureCap >= preferredFloor - 1e-9
            val effectiveMinFloor = if (cashSufficient) minNotional else preferredFloor
            if (notionalUsdt < effectiveMinFloor - 1e-9) {
                val profitFloorBound = cushionCapNotional < minNotional && freeUsdt >= minNotional
                return KellySizingResult(
                    approved = false,
                    notionalUsdt = 0.0,
                    riskBudgetRatio = fRisk,
                    rawKellyStar = stats.rawKellyStar,
                    smoothedWinProb = stats.smoothedWinProb,
                    payoffRatio = stats.payoffRatio,
                    sampleSize = stats.sampleSize,
                    isMicroAccount = isMicroAccount,
                    maxConcurrentPositions = maxConcurrentPositions,
                    maxNotionalFraction = maxNotionalFraction,
                    drawdownRatio = drawdownRatio,
                    dynamicMaxSlots = maxConcurrentPositions,
                    exposureCapRatio = effExposureCap,
                    convictionFactor = convFactor,
                    velocityMultiplier = dual?.velocityMultiplier,
                    riskThrottleFactor = dual?.riskThrottleFactor,
                    activeCushionUsdt = dual?.activeCushionUsdt,
                    rejectReason = if (profitFloorBound) SizingRejectReason.PROFIT_FLOOR_REACHED else SizingRejectReason.BELOW_EXCHANGE_MIN_NOTIONAL,
                    detail = if (profitFloorBound) {
                        String.format(java.util.Locale.US, "Cushion cap $%.2f < minNotional $%.2f.", cushionCapNotional, minNotional)
                    } else {
                        String.format(java.util.Locale.US, "Computed notional $%.2f < required floor $%.2f.", notionalUsdt, effectiveMinFloor)
                    },
                )
            }
        } else {
            val preferredFloor = if (equityUsdt >= 50.0) max(minNotional, 35.0 * (equityUsdt / 100.0)) else minNotional
            val desiredNotional = min(hardcodedSlotTarget, max(preferredFloor, wAlloc * freeUsdt))
            notionalUsdt = if (equityUsdt >= 50.0) {
                min(desiredNotional, min(effExposureCap * equityUsdt, min(freeUsdt, min(remainingExposureCap, cushionCapNotional))))
            } else {
                min(desiredNotional, min(freeUsdt, min(remainingExposureCap, cushionCapNotional)))
            }
            fRisk = (notionalUsdt * effectiveSlPct) / equityUsdt
            val cashSufficient = freeUsdt >= preferredFloor - 1e-9 && remainingExposureCap >= preferredFloor - 1e-9
            val effectiveMinFloor = if (cashSufficient) minNotional else preferredFloor
            if (notionalUsdt < effectiveMinFloor - 1e-9) {
                val profitFloorBound = cushionCapNotional < minNotional && freeUsdt >= minNotional
                return KellySizingResult(
                    approved = false,
                    notionalUsdt = 0.0,
                    riskBudgetRatio = fRisk,
                    rawKellyStar = stats.rawKellyStar,
                    smoothedWinProb = stats.smoothedWinProb,
                    payoffRatio = stats.payoffRatio,
                    sampleSize = stats.sampleSize,
                    isMicroAccount = isMicroAccount,
                    maxConcurrentPositions = maxConcurrentPositions,
                    maxNotionalFraction = maxNotionalFraction,
                    drawdownRatio = drawdownRatio,
                    dynamicMaxSlots = maxConcurrentPositions,
                    exposureCapRatio = effExposureCap,
                    convictionFactor = convFactor,
                    velocityMultiplier = dual?.velocityMultiplier,
                    riskThrottleFactor = dual?.riskThrottleFactor,
                    activeCushionUsdt = dual?.activeCushionUsdt,
                    rejectReason = if (profitFloorBound) SizingRejectReason.PROFIT_FLOOR_REACHED else SizingRejectReason.BELOW_EXCHANGE_MIN_NOTIONAL,
                    detail = if (profitFloorBound) {
                        String.format(java.util.Locale.US, "Cushion cap $%.2f < minNotional $%.2f.", cushionCapNotional, minNotional)
                    } else {
                        String.format(java.util.Locale.US, "Computed notional $%.2f < required floor $%.2f.", notionalUsdt, effectiveMinFloor)
                    },
                )
            }
        }

        val cappedTargetNotional = min(notionalUsdt, hardcodedSlotTarget)
        val roundedNotional = max(minNotional, round(cappedTargetNotional * 1e6) / 1e6)
        val effectiveRiskRatio = (roundedNotional * effectiveSlPct) / equityUsdt
        return KellySizingResult(
            approved = true,
            notionalUsdt = roundedNotional,
            riskBudgetRatio = effectiveRiskRatio,
            rawKellyStar = stats.rawKellyStar,
            smoothedWinProb = stats.smoothedWinProb,
            payoffRatio = stats.payoffRatio,
            sampleSize = stats.sampleSize,
            isMicroAccount = isMicroAccount,
            maxConcurrentPositions = maxConcurrentPositions,
            maxNotionalFraction = maxNotionalFraction,
            drawdownRatio = drawdownRatio,
            dynamicMaxSlots = maxConcurrentPositions,
            exposureCapRatio = effExposureCap,
            convictionFactor = convFactor,
            velocityMultiplier = dual?.velocityMultiplier,
            riskThrottleFactor = dual?.riskThrottleFactor,
            activeCushionUsdt = dual?.activeCushionUsdt,
            cappedKellyFraction = cappedKelly,
            detail = String.format(
                java.util.Locale.US,
                "Kelly*=%.1f%% Cap=%.1f%% Risk=%.2f%% Notional=$%.2f",
                stats.rawKellyStar * 100.0,
                cappedKelly * 100.0,
                fRisk * 100.0,
                roundedNotional,
            ),
        )
    }
}
