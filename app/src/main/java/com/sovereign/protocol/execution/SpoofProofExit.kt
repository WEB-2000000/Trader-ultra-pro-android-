package com.sovereign.protocol.execution

import com.sovereign.protocol.core.MathUtils.TickRoundMode
import com.sovereign.protocol.core.MathUtils.clip
import com.sovereign.protocol.core.MathUtils.roundToTick
import com.sovereign.protocol.quant.SupervisorRegime
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * Sovereign Protocol — Spoof-Proof Dynamic Stop Loss, Pre-Positioned TP0 Trap,
 * Convex Profit Floor & Liquidity-Walk Collar Exit.
 * 1:1 port of src/execution/spoof-proof-exit.ts.
 */
object SpoofProofConstants {
    const val SL_PERSISTENCE_MS: Long = 150L
    const val MAX_HOLD_HORIZON_MS: Long = 10_000L
    const val STAGE_1_MAKER_GRACE_MS: Long = 10_000L
    const val WIDE_SPREAD_MAKER_ONLY_BPS: Double = 8.0
    const val COLLAR_REPLENISH_PAUSE_MS: Long = 150L
    const val EMERGENCY_TAKER_FEE_RATE: Double = 0.0005
}

enum class EntryRegimeMode { CONTINUUM }
enum class ExitUrgency { TIME_STOP, PROFIT_TAKE, NORMAL_STOP, CATASTROPHE }
enum class ExitAction { HOLD, STAGE_1_MAKER_ESCAPE, STAGE_2_COLLAR_IOC }

data class ExitPositionState(
    val symbol: String,
    val baseAsset: String,
    val quantity: Double,
    val avgEntryPrice: Double,
    val totalCostUsdt: Double,
    val openedAtMs: Long,
    val highestPrice: Double,
    val breakevenLocked: Boolean,
    val slPctAtEntry: Double,
    val entryAtrBps: Double? = null,
    val maxAdverseExcursionBps: Double = 0.0,
    val entryMode: EntryRegimeMode? = EntryRegimeMode.CONTINUUM,
    val waveHighProfitFloorRatio: Double? = null,
    val exitStageLabel: String? = null,
    val pyramidCount: Int = 0,
    val trancheCount: Int = 1,
    val lastTrancheEntryPrice: Double = avgEntryPrice,
    val slBreachStartedAtMs: Long? = null,
    val exitStageStartedAtMs: Long? = null,
    val exitCollarCooldownUntilMs: Long? = null,
)

data class SpoofProofStopEvaluation(
    val action: ExitAction,
    val updatedPosition: ExitPositionState,
    val stopPrice: Double,
    val catastropheTriggered: Boolean,
    val exitUrgency: ExitUrgency? = null,
    val exitStageLabel: String,
    val reason: String? = null,
)

data class BidVwapResult(
    val vwapPrice: Double,
    val fillableQty: Double,
    val sweptLevels: Int,
)

data class CollarWalkExecution(
    val filledQty: Double,
    val avgFillPrice: Double,
    val grossProceeds: Double,
    val feeUsdt: Double,
    val partialDueToGap: Boolean,
    val collarPrice: Double,
)

object SpoofProofExit {
    fun computePrePositionedTp0Price(
        avgEntryPrice: Double,
        bestBid: Double,
        bestAsk: Double,
        tickSize: Double,
        squeezeIntensity: Double? = null,
        atrBps: Double? = null,
        bTrend: Double? = null,
        regime: SupervisorRegime? = null,
    ): Double {
        val step = if (tickSize.isFinite() && tickSize > 0.0) tickSize else 0.0001
        if (!(avgEntryPrice > 0.0 && avgEntryPrice.isFinite())) {
            return roundToTick(max(bestBid + step, bestAsk), step, TickRoundMode.CEIL)
        }
        val spreadRatio = if (bestAsk > bestBid && bestBid > 0.0) (bestAsk - bestBid) / bestBid else 0.0002
        val hasExpansionContext = squeezeIntensity != null || bTrend != null || atrBps != null || regime != null

        var tpRatio = clip(max(0.0022, 1.5 * spreadRatio + 0.0014), 0.0022, 0.0045)
        var maxRatioCap = 0.0045

        if (hasExpansionContext) {
            val sqz = clip(if (squeezeIntensity != null && squeezeIntensity.isFinite()) squeezeIntensity else 0.0, 0.0, 1.0)
            val bTr = clip(
                when {
                    bTrend != null && bTrend.isFinite() -> bTrend
                    regime == SupervisorRegime.RANGING -> 0.25
                    else -> 0.70
                },
                0.0,
                1.0,
            )
            val atrRatio = if (atrBps != null && atrBps.isFinite() && atrBps > 0.0) {
                clip(atrBps * 1e-4, 0.0015, 0.0090)
            } else {
                0.0025
            }

            if (sqz >= 0.45 || bTr >= 0.65) {
                maxRatioCap = 0.0085
                tpRatio = clip(max(tpRatio, 0.0032 + 0.0036 * sqz + 0.30 * atrRatio), 0.0028, maxRatioCap)
            } else if (spreadRatio >= 0.0007 && bTr < 0.55) {
                val insideAskRatio = if (bestAsk > avgEntryPrice) (bestAsk - step - avgEntryPrice) / avgEntryPrice else 0.0
                val candidateInside = if (insideAskRatio > 0.0018) insideAskRatio else tpRatio
                tpRatio = clip(max(0.0018, min(0.0034, candidateInside)), 0.0018, 0.0036)
                maxRatioCap = 0.0036
            } else if (bTr < 0.45 && sqz < 0.40) {
                tpRatio = clip(tpRatio, 0.0020, 0.0034)
                maxRatioCap = 0.0034
            }
        }

        val rawTp = avgEntryPrice * (1.0 + tpRatio)
        val minTickFloor = avgEntryPrice + 3.0 * step
        val maxTickCap = max(avgEntryPrice + 8.0 * step, avgEntryPrice * (1.0 + maxRatioCap))
        val clampedTp = clip(rawTp, minTickFloor, maxTickCap)
        val makerSafeFloor = roundToTick(bestBid + step, step, TickRoundMode.CEIL)
        val candidate = max(roundToTick(clampedTp, step, TickRoundMode.CEIL), makerSafeFloor)
        return if (candidate > bestBid + 1e-12) candidate else makerSafeFloor
    }

    fun computeSpoofProofFairPrice(
        binanceActive: Boolean,
        binanceKalmanLogPrice: Double,
        basisDelta: Double,
        mexcKalmanLogPrice: Double,
        mexcMicroPrice: Double,
    ): Double {
        val mexcKalmanPrice = if (mexcKalmanLogPrice != 0.0) exp(mexcKalmanLogPrice) else mexcMicroPrice
        if (binanceActive && binanceKalmanLogPrice != 0.0) {
            val adjBinance = exp(binanceKalmanLogPrice - basisDelta)
            return 0.35 * adjBinance + 0.40 * mexcKalmanPrice + 0.25 * mexcMicroPrice
        }
        return 0.60 * mexcKalmanPrice + 0.40 * mexcMicroPrice
    }

    fun evaluateSpoofProofStop(
        position: ExitPositionState,
        fairPrice: Double,
        atr1m: Double?,
        atrTrailMult: Double,
        hRatio: Double,
        nowMs: Long,
        circuitBreakerTriggered: Boolean,
        ofiEma: Double = 0.0,
        microPrice: Double = Double.NaN,
        midPrice: Double = Double.NaN,
        spreadRatio: Double = 0.0,
        trendElasticity: Double = 1.0,
        tickSize: Double = 0.0,
        regime: SupervisorRegime = SupervisorRegime.RANGING,
        bTrend: Double? = null,
        competingLeaderDominant: Boolean = false,
        bestCompetingVelocityScore: Double = 0.0,
        scoreGapToLeader: Double = 0.0,
        minNotionalUsdt: Double = 5.0,
    ): SpoofProofStopEvaluation {
        if (!fairPrice.isFinite() || fairPrice <= 0.0) {
            val wFloor = position.waveHighProfitFloorRatio
            val safeFloor = if (wFloor != null && wFloor > 0.0) {
                position.avgEntryPrice * (1.0 + wFloor)
            } else {
                position.avgEntryPrice * (1.0 - clip(if (position.slPctAtEntry > 0.0) position.slPctAtEntry else 0.0024, 0.0020, 0.0028))
            }
            return SpoofProofStopEvaluation(
                action = ExitAction.HOLD,
                updatedPosition = position,
                stopPrice = safeFloor,
                catastropheTriggered = false,
                exitStageLabel = position.exitStageLabel ?: "Time-Decay",
            )
        }

        val highestPrice = max(position.highestPrice, fairPrice)
        val elasticity = if (trendElasticity.isFinite()) clip(trendElasticity, 0.30, 1.00) else 1.0
        val adverseBps = if (position.avgEntryPrice > 0.0) {
            max(0.0, ((position.avgEntryPrice - fairPrice) / position.avgEntryPrice) * 1e4)
        } else 0.0
        val maxAdverseExcursionBps = max(position.maxAdverseExcursionBps, adverseBps)

        val atrRatioEntry = if (atr1m != null && atr1m.isFinite() && atr1m > 0.0) {
            atr1m / position.avgEntryPrice
        } else {
            position.slPctAtEntry / 1.5
        }
        val entryAtrBps = position.entryAtrBps ?: (atrRatioEntry * 1e4)
        val effectiveTrailMult = clip(atrTrailMult * (0.65 + 0.35 * elasticity), 1.2, 3.0)
        val atrRatioHigh = if (atr1m != null && atr1m.isFinite() && atr1m > 0.0) {
            if (highestPrice > 0.0) atr1m / highestPrice else 0.004
        } else {
            max(0.0025, position.slPctAtEntry / 1.5)
        }

        val gMax = max(0.0, (highestPrice - position.avgEntryPrice) / position.avgEntryPrice)
        val holdDurationMs = max(0L, nowMs - position.openedAtMs)
        val spreadR = if (spreadRatio.isFinite() && spreadRatio >= 0.0) spreadRatio else 0.0
        val spreadBps = spreadR * 1e4
        val wideSpread = spreadBps > SpoofProofConstants.WIDE_SPREAD_MAKER_ONLY_BPS
        val tickSafe = if (tickSize.isFinite() && tickSize > 0.0) tickSize else 0.0
        val tickRatio = if (position.avgEntryPrice > 0.0) tickSafe / position.avgEntryPrice else 0.0

        val rInit = clip(max(0.0020, max(3.5 * tickRatio + 2.0 * spreadR, 0.85 * atrRatioEntry)), 0.0020, 0.0028)
        val bTr = clip(
            when {
                bTrend != null && bTrend.isFinite() -> bTrend
                regime == SupervisorRegime.RANGING -> 0.25
                else -> 0.75
            },
            0.0,
            1.0,
        )
        val gBeLatch = if (bTr > 0.55) 0.0018 else 0.0014
        var breakevenLocked = position.breakevenLocked || gMax >= gBeLatch - 1e-9

        val stageFloorRatio: Double
        val exitStageLabel: String
        if (breakevenLocked) {
            val k0 = 0.48 - 0.18 * bTr
            val kConvex = k0 + (0.88 - k0) * tanh(max(0.0, gMax - gBeLatch) / 0.0065)
            stageFloorRatio = max(0.0004, kConvex * gMax)
            exitStageLabel = when {
                gMax >= 0.0140 - 1e-9 -> "Lock 88%"
                gMax >= 0.0080 - 1e-9 -> "Lock 80%"
                gMax >= 0.0035 - 1e-9 -> "Lock 55%"
                else -> "BE +4bps"
            }
            breakevenLocked = true
        } else {
            stageFloorRatio = -rInit
            exitStageLabel = "Time-Decay"
        }

        var waveHighProfitFloorRatio = position.waveHighProfitFloorRatio ?: 0.0
        if (breakevenLocked) {
            waveHighProfitFloorRatio = max(waveHighProfitFloorRatio, max(0.0004, stageFloorRatio))
        }
        val gainRatio = if (position.avgEntryPrice > 0.0) {
            (fairPrice - position.avgEntryPrice) / position.avgEntryPrice
        } else 0.0

        val trailScale = when {
            gMax >= 0.0090 -> 0.60
            gMax >= 0.0040 -> 0.80
            else -> 1.0
        }
        val trailMult = clip(1.50 * effectiveTrailMult * trailScale, 1.4, 3.6)
        val trailBuf = if (gMax < 0.0090) max(0.0030, trailMult * atrRatioHigh) else trailMult * atrRatioHigh
        val chandelierStop = highestPrice * (1.0 - trailBuf)
        val stageStopPrice = position.avgEntryPrice * (1.0 + stageFloorRatio)

        val effectiveStop = if (waveHighProfitFloorRatio > 0.0) {
            max(position.avgEntryPrice * (1.0 + waveHighProfitFloorRatio), chandelierStop)
        } else {
            stageStopPrice
        }

        // 1. Portfolio Circuit Breaker -> Stage 2 Collar IOC
        if (circuitBreakerTriggered) {
            return SpoofProofStopEvaluation(
                action = ExitAction.STAGE_2_COLLAR_IOC,
                updatedPosition = position.copy(
                    highestPrice = highestPrice,
                    breakevenLocked = breakevenLocked,
                    entryAtrBps = entryAtrBps,
                    maxAdverseExcursionBps = maxAdverseExcursionBps,
                    waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                    exitStageLabel = exitStageLabel,
                    slBreachStartedAtMs = position.slBreachStartedAtMs ?: nowMs,
                ),
                stopPrice = effectiveStop,
                catastropheTriggered = true,
                exitUrgency = ExitUrgency.CATASTROPHE,
                exitStageLabel = exitStageLabel,
                reason = "CIRCUIT_BREAKER_COLLAR_EXIT",
            )
        }

        // 2. Dwarf Partial-Fill Fast-Recycle
        val dwarfFloorUsdt = max(5.0, if (minNotionalUsdt.isFinite()) minNotionalUsdt else 5.0)
        val isDwarfStub = position.totalCostUsdt > 0.0 && position.totalCostUsdt < dwarfFloorUsdt - 1e-6
        if (isDwarfStub && holdDurationMs >= 20_000L && gainRatio >= 0.0002 - 1e-9) {
            val stageStartedAt = position.exitStageStartedAtMs ?: nowMs
            val dwarfFloorPrice = position.avgEntryPrice * 1.0002
            return SpoofProofStopEvaluation(
                action = ExitAction.STAGE_1_MAKER_ESCAPE,
                updatedPosition = position.copy(
                    highestPrice = highestPrice,
                    breakevenLocked = breakevenLocked,
                    entryAtrBps = entryAtrBps,
                    maxAdverseExcursionBps = maxAdverseExcursionBps,
                    waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                    exitStageLabel = "Dwarf Recycle",
                    slBreachStartedAtMs = null,
                    exitStageStartedAtMs = stageStartedAt,
                ),
                stopPrice = max(effectiveStop, dwarfFloorPrice),
                catastropheTriggered = false,
                exitUrgency = ExitUrgency.PROFIT_TAKE,
                exitStageLabel = "Dwarf Recycle",
                reason = String.format(
                    java.util.Locale.US,
                    "DWARF_PARTIAL_FAST_RECYCLE (cost=$%.2f < $%.2f, gain=+%.1fbps)",
                    position.totalCostUsdt,
                    dwarfFloorUsdt,
                    gainRatio * 1e4,
                ),
            )
        }

        // 3. 10s Max Hold Horizon Time-Stop (100% 0% Fee LIMIT_MAKER)
        if (holdDurationMs >= SpoofProofConstants.MAX_HOLD_HORIZON_MS && (!isDwarfStub || holdDurationMs >= 20_000L)) {
            val stageStartedAt = position.exitStageStartedAtMs ?: nowMs
            return SpoofProofStopEvaluation(
                action = ExitAction.STAGE_1_MAKER_ESCAPE,
                updatedPosition = position.copy(
                    highestPrice = highestPrice,
                    breakevenLocked = breakevenLocked,
                    entryAtrBps = entryAtrBps,
                    maxAdverseExcursionBps = maxAdverseExcursionBps,
                    waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                    exitStageLabel = "Time-Stop 10s",
                    slBreachStartedAtMs = position.slBreachStartedAtMs ?: nowMs,
                    exitStageStartedAtMs = stageStartedAt,
                ),
                stopPrice = effectiveStop,
                catastropheTriggered = false,
                exitUrgency = if (gainRatio >= 0.0002 - 1e-9) ExitUrgency.PROFIT_TAKE else ExitUrgency.TIME_STOP,
                exitStageLabel = "Time-Stop 10s",
                reason = String.format(
                    java.util.Locale.US,
                    "MAX_HOLD_10S_TIME_STOP (hold=%dms, gMax=+%.1fbps)",
                    holdDurationMs,
                    gMax * 1e4,
                ),
            )
        }

        // 4. Opportunity-Cost Rotation
        if (!isDwarfStub &&
            !breakevenLocked &&
            holdDurationMs >= 4_500L &&
            gainRatio >= 0.0002 - 1e-9 &&
            gainRatio <= 0.0008 &&
            ofiEma <= 0.05 &&
            competingLeaderDominant &&
            scoreGapToLeader >= 0.25 &&
            bestCompetingVelocityScore >= 1.0
        ) {
            val stageStartedAt = position.exitStageStartedAtMs ?: nowMs
            return SpoofProofStopEvaluation(
                action = ExitAction.STAGE_1_MAKER_ESCAPE,
                updatedPosition = position.copy(
                    highestPrice = highestPrice,
                    breakevenLocked = breakevenLocked,
                    entryAtrBps = entryAtrBps,
                    maxAdverseExcursionBps = maxAdverseExcursionBps,
                    waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                    exitStageLabel = "Opp Rotate",
                    slBreachStartedAtMs = null,
                    exitStageStartedAtMs = stageStartedAt,
                ),
                stopPrice = max(effectiveStop, position.avgEntryPrice * 1.0002),
                catastropheTriggered = false,
                exitUrgency = ExitUrgency.PROFIT_TAKE,
                exitStageLabel = "Opp Rotate",
                reason = String.format(
                    java.util.Locale.US,
                    "OPPORTUNITY_COST_ROTATION (hold=%dms, gain=+%.1fbps, gap=%.2f)",
                    holdDurationMs,
                    gainRatio * 1e4,
                    scoreGapToLeader,
                ),
            )
        }

        // 5. Microprice Flip Exit
        if (microPrice.isFinite() &&
            midPrice.isFinite() &&
            midPrice > 0.0 &&
            microPrice < midPrice &&
            ofiEma < -0.10 &&
            (holdDurationMs >= 1_500L || gainRatio >= 0.0002 - 1e-9)
        ) {
            val stageStartedAt = position.exitStageStartedAtMs ?: nowMs
            return SpoofProofStopEvaluation(
                action = ExitAction.STAGE_1_MAKER_ESCAPE,
                updatedPosition = position.copy(
                    highestPrice = highestPrice,
                    breakevenLocked = breakevenLocked,
                    entryAtrBps = entryAtrBps,
                    maxAdverseExcursionBps = maxAdverseExcursionBps,
                    waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                    exitStageLabel = "Micro Flip",
                    slBreachStartedAtMs = null,
                    exitStageStartedAtMs = stageStartedAt,
                ),
                stopPrice = effectiveStop,
                catastropheTriggered = false,
                exitUrgency = if (gainRatio > 0.0) ExitUrgency.PROFIT_TAKE else ExitUrgency.NORMAL_STOP,
                exitStageLabel = "Micro Flip",
                reason = String.format(
                    java.util.Locale.US,
                    "MICROPRICE_FLIP_EXIT (OFI=%.2f, hold=%dms)",
                    ofiEma,
                    holdDurationMs,
                ),
            )
        }

        // 6. Peak Pullback Exit
        val peakPullbackThreshold = max(0.00035, 0.40 * gMax)
        if (gMax >= 0.0006 - 1e-9 && fairPrice <= highestPrice * (1.0 - peakPullbackThreshold)) {
            val stageStartedAt = position.exitStageStartedAtMs ?: nowMs
            return SpoofProofStopEvaluation(
                action = ExitAction.STAGE_1_MAKER_ESCAPE,
                updatedPosition = position.copy(
                    highestPrice = highestPrice,
                    breakevenLocked = breakevenLocked,
                    entryAtrBps = entryAtrBps,
                    maxAdverseExcursionBps = maxAdverseExcursionBps,
                    waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                    exitStageLabel = "Peak Pullback",
                    slBreachStartedAtMs = null,
                    exitStageStartedAtMs = stageStartedAt,
                ),
                stopPrice = effectiveStop,
                catastropheTriggered = false,
                exitUrgency = ExitUrgency.PROFIT_TAKE,
                exitStageLabel = "Peak Pullback",
                reason = String.format(
                    java.util.Locale.US,
                    "PEAK_PULLBACK_MAKER (gMax=+%.1fbps, OFI=%.2f)",
                    gMax * 1e4,
                    ofiEma,
                ),
            )
        }

        // 7. Unified Convergent Stop & Hard Profit-Floor Exit
        if (fairPrice <= effectiveStop) {
            val breachStartedAt = position.slBreachStartedAtMs ?: nowMs
            val breachDurationMs = max(0L, nowMs - breachStartedAt)
            val persistentOrInstant = breakevenLocked ||
                breachDurationMs >= SpoofProofConstants.SL_PERSISTENCE_MS ||
                hRatio < -0.25

            if (!persistentOrInstant) {
                return SpoofProofStopEvaluation(
                    action = ExitAction.HOLD,
                    updatedPosition = position.copy(
                        highestPrice = highestPrice,
                        breakevenLocked = breakevenLocked,
                        entryAtrBps = entryAtrBps,
                        maxAdverseExcursionBps = maxAdverseExcursionBps,
                        waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                        exitStageLabel = exitStageLabel,
                        slBreachStartedAtMs = breachStartedAt,
                    ),
                    stopPrice = effectiveStop,
                    catastropheTriggered = false,
                    exitStageLabel = exitStageLabel,
                )
            }

            val stageStartedAt = position.exitStageStartedAtMs ?: nowMs
            val exitUrgency = when {
                waveHighProfitFloorRatio > 0.0 || breakevenLocked -> ExitUrgency.PROFIT_TAKE
                holdDurationMs >= SpoofProofConstants.MAX_HOLD_HORIZON_MS && gMax < 0.0018 -> ExitUrgency.TIME_STOP
                else -> ExitUrgency.NORMAL_STOP
            }

            val reasonStr = when {
                wideSpread -> String.format(java.util.Locale.US, "WIDE_SPREAD_MAKER_ONLY (%.1fbps > 8bps, %s)", spreadBps, exitStageLabel)
                waveHighProfitFloorRatio > 0.0 -> String.format(java.util.Locale.US, "PROFIT_FLOOR_STAGE1_MAKER (%s, P_fair $%.4f <= $%.4f)", exitStageLabel, fairPrice, effectiveStop)
                else -> String.format(java.util.Locale.US, "TIME_DECAY_STAGE1_MAKER (%s, hold=%dms, P_fair $%.4f <= $%.4f)", exitStageLabel, holdDurationMs, fairPrice, effectiveStop)
            }

            return SpoofProofStopEvaluation(
                action = ExitAction.STAGE_1_MAKER_ESCAPE,
                updatedPosition = position.copy(
                    highestPrice = highestPrice,
                    breakevenLocked = breakevenLocked,
                    entryAtrBps = entryAtrBps,
                    maxAdverseExcursionBps = maxAdverseExcursionBps,
                    waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                    exitStageLabel = exitStageLabel,
                    slBreachStartedAtMs = breachStartedAt,
                    exitStageStartedAtMs = stageStartedAt,
                ),
                stopPrice = effectiveStop,
                catastropheTriggered = false,
                exitUrgency = exitUrgency,
                exitStageLabel = exitStageLabel,
                reason = reasonStr,
            )
        }

        return SpoofProofStopEvaluation(
            action = ExitAction.HOLD,
            updatedPosition = position.copy(
                highestPrice = highestPrice,
                breakevenLocked = breakevenLocked,
                entryAtrBps = entryAtrBps,
                maxAdverseExcursionBps = maxAdverseExcursionBps,
                waveHighProfitFloorRatio = waveHighProfitFloorRatio,
                exitStageLabel = exitStageLabel,
                slBreachStartedAtMs = null,
                exitStageStartedAtMs = null,
            ),
            stopPrice = effectiveStop,
            catastropheTriggered = false,
            exitStageLabel = exitStageLabel,
        )
    }

    fun computeEffectiveBidVwap(
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        depthCount: Int,
        exitQty: Double,
        spoofScore: Double,
        l2WallDwellMs: Long,
    ): BidVwapResult {
        var remaining = max(0.0, exitQty)
        var totalNotional = 0.0
        var filledQty = 0.0
        var sweptLevels = 0
        val limit = min(20, min(depthCount, min(bidPrices.size, bidQtys.size)))
        val skipTransientL2 = spoofScore > 0.60 && l2WallDwellMs < 250L

        var i = 0
        while (i < limit && remaining > 1e-12) {
            val price = bidPrices[i]
            val qty = bidQtys[i]
            if (!price.isFinite() || price <= 0.0 || !qty.isFinite() || qty <= 0.0) {
                i++
                continue
            }
            if (skipTransientL2 && i == 1) {
                i++
                continue
            }
            val take = min(remaining, qty)
            totalNotional += take * price
            filledQty += take
            remaining -= take
            sweptLevels++
            i++
        }

        if (filledQty <= 0.0) {
            val fallback = if (limit > 0) bidPrices[0] else 0.0
            return BidVwapResult(fallback, 0.0, 0)
        }
        return BidVwapResult(totalNotional / filledQty, filledQty, sweptLevels)
    }

    fun computeExitCollarPrice(
        vwapBidPrice: Double,
        fairPrice: Double,
        atr1m: Double?,
    ): Double {
        val vwapFloor = vwapBidPrice * (1.0 - 0.0005)
        val atrBound = if (atr1m != null && atr1m.isFinite() && atr1m > 0.0) {
            min(0.5 * atr1m, 0.0025 * fairPrice)
        } else {
            0.0025 * fairPrice
        }
        val fairFloor = max(0.0, fairPrice - atrBound)
        return max(vwapFloor, fairFloor)
    }

    fun simulateCollarLimitSell(
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        depthCount: Int,
        exitQty: Double,
        collarPrice: Double,
        spoofScore: Double,
        l2WallDwellMs: Long,
    ): CollarWalkExecution {
        var remaining = max(0.0, exitQty)
        var filledQty = 0.0
        var grossProceeds = 0.0
        val skipTransientL2 = spoofScore > 0.60 && l2WallDwellMs < 250L
        val limit = min(20, min(depthCount, min(bidPrices.size, bidQtys.size)))

        var i = 0
        while (i < limit && remaining > 1e-12) {
            val price = bidPrices[i]
            val qty = bidQtys[i]
            if (!price.isFinite() || price <= 0.0 || !qty.isFinite() || qty <= 0.0) {
                i++
                continue
            }
            if (i == 1 && skipTransientL2) {
                i++
                continue
            }
            if (price < collarPrice - 1e-12) break
            val take = min(remaining, qty)
            filledQty += take
            grossProceeds += take * price
            remaining -= take
            i++
        }

        val feeUsdt = grossProceeds * SpoofProofConstants.EMERGENCY_TAKER_FEE_RATE
        return CollarWalkExecution(
            filledQty = filledQty,
            avgFillPrice = if (filledQty > 0.0) grossProceeds / filledQty else collarPrice,
            grossProceeds = grossProceeds,
            feeUsdt = feeUsdt,
            partialDueToGap = remaining > 1e-8,
            collarPrice = collarPrice,
        )
    }
}
