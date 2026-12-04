package com.sovereign.protocol.execution

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.config.SovereignTelemetryConfig
import com.sovereign.protocol.core.ExecutionLogRingBuffer
import com.sovereign.protocol.core.MathUtils.EPS
import com.sovereign.protocol.core.MathUtils.TickRoundMode
import com.sovereign.protocol.core.MathUtils.roundToStep
import com.sovereign.protocol.core.MathUtils.roundToTick
import com.sovereign.protocol.quant.AdaptiveFunctions
import com.sovereign.protocol.risk.ClosedTradeStat
import com.sovereign.protocol.risk.KellyConstants
import com.sovereign.protocol.risk.KellyMath
import com.sovereign.protocol.risk.MutableProfitLockStateHolder
import com.sovereign.protocol.risk.ProfitLockState
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Sovereign Protocol — Zero-Fee LIMIT_MAKER Execution & 4-Bucket Balance Conservation Engine.
 * 1:1 port of src/execution/maker-executor.ts:
 * - Invariant 1: 100% Halal Spot-Only (1x)
 * - Invariant 2: 0% Fee LIMIT_MAKER postOnly entries/exits; COLLAR_IOC strictly for Circuit Breaker
 * - Invariant 3: allowTickImprove = false (Reprice = 0 on entries at bestBid)
 * - Invariant 4: 4-Bucket Balance Conservation (< $0.001 / < $0.01)
 */
object MakerConstants {
    const val HAZARD_PULL_THRESHOLD: Double = 0.55
    const val LOSS_STREAK_DEADBAND_RATIO: Double = 0.0005
    const val POST_EXIT_COOLDOWN_WIN_MS: Long = 150_000L
    const val POST_EXIT_COOLDOWN_LOSS_MS: Long = 60_000L
    const val DUST_POSITION_NOTIONAL_USDT: Double = 0.25

    fun getPostExitCooldownDurationMs(pnlRatio: Double): Long =
        if (pnlRatio > 0.0002) POST_EXIT_COOLDOWN_WIN_MS else POST_EXIT_COOLDOWN_LOSS_MS
}

data class SymbolRules(
    val symbol: String,
    val tickSize: Double,
    val stepSize: Double,
    val minAmount: Double,
    val minNotional: Double,
) {
    companion object {
        fun defaultForIndex(idx: Int): SymbolRules {
            val i = idx.coerceIn(0, SovereignConfig.PAIR_COUNT - 1)
            val step = SovereignConfig.DEFAULT_STEP_SIZES[i]
            return SymbolRules(
                symbol = SovereignConfig.TRADING_PAIRS[i],
                tickSize = SovereignConfig.DEFAULT_TICK_SIZES[i],
                stepSize = step,
                minAmount = step,
                minNotional = SovereignConfig.DEFAULT_MIN_NOTIONAL_USDT,
            )
        }
    }
}

data class PrivateOrderEvent(
    val orderId: String,
    val symbol: String,
    val side: OrderSide,
    val status: String,
    val price: Double,
    val filled: Double,
    val timestampMs: Long,
)

data class PrivateMyTradeEvent(
    val orderId: String?,
    val symbol: String,
    val side: OrderSide,
    val price: Double,
    val amount: Double,
    val feeCost: Double,
    val timestampMs: Long,
)

enum class OrderLifecycleState {
    IDLE,
    PENDING_NEW,
    OPEN,
    PARTIALLY_FILLED,
    PENDING_CANCEL,
    CANCELLED,
    FILLED,
    REJECTED;

    val isTerminal: Boolean
        get() = this == CANCELLED || this == FILLED || this == REJECTED

    val isActive: Boolean
        get() = this == PENDING_NEW || this == OPEN || this == PARTIALLY_FILLED || this == PENDING_CANCEL
}

enum class CancelTriggerType { LEAD_ESCAPE, FLOW_FLIP, STALE_OR_RUNAWAY, BENIGN_REQUOTE }

data class AdverseCancelDecision(
    val shouldCancel: Boolean,
    val reason: String? = null,
    val triggerType: CancelTriggerType? = null,
    val bypassMinHold: Boolean = false,
    val nextLeadBreachCount: Int = 0,
    val subCode: Int = ExecutionLogRingBuffer.SUB_NONE,
    val metricVal: Double = 0.0,
)

data class SellRequoteDecision(
    val shouldRequote: Boolean,
    val newSellPrice: Double,
    val reason: String? = null,
)

class MutableSellRequoteDecision {
    var shouldRequote: Boolean = false
    var newSellPrice: Double = 0.0
    var reason: String? = null
}

data class RestingOrder(
    val tracked: QueueTrackedOrder,
    val clientOrderId: String,
    val exchangeOrderId: String? = null,
    val state: OrderLifecycleState,
    val leadBreachCount: Int = 0,
    val squeezePreArmed: Boolean = false,
    val quoteTtlMs: Long = 3_500L,
    val entryMode: EntryRegimeMode? = EntryRegimeMode.CONTINUUM,
    val slPct: Double = 0.0024,
    val entryAtrBps: Double = 2.0,
    val signalScore: Double = 0.0,
    val midPriceAtPlacement: Double = 0.0,
    val nonce: Long = 0L,
    val stateTickId: Long = 0L,
    val cancelRequestedAtMs: Long? = null,
    val statusQueryInFlight: Boolean = false,
) {
    val orderId: String get() = tracked.orderId
    val symbol: String get() = tracked.symbol
    val side: OrderSide get() = tracked.side
    val orderPrice: Double get() = tracked.orderPrice
    val amount: Double get() = tracked.amount
    val filled: Double get() = tracked.filled
    val createdAtMs: Long get() = tracked.createdAtMs
    val qAhead: Double get() = tracked.qAhead
    val expectedFillTimeMs: Double get() = tracked.expectedFillTimeMs
    val fillProbability: Double get() = tracked.fillProbability
    val reason: String get() = tracked.reason
    val isExitOrder: Boolean get() = tracked.isExitOrder
}

enum class ExecutedOrderType { LIMIT_MAKER, COLLAR_IOC, EMERGENCY_TAKER }

data class ExecutedTradeEvent(
    val id: String,
    val symbol: String,
    val side: OrderSide,
    val orderType: ExecutedOrderType,
    val price: Double,
    val amount: Double,
    val valueUsdt: Double,
    val feeUsdt: Double,
    val profitUsdt: Double,
    val profitRatio: Double,
    val profitPct: Double,
    val timestampMs: Long,
    val reason: String,
    val entryAtrBps: Double? = null,
    val maxAdverseExcursionBps: Double? = null,
    val slPct: Double? = null,
    val orderComplete: Boolean = true,
)

data class CancelStat(
    val totalOrdersPlaced: Int,
    val totalFilledOrders: Int,
    val totalAdverseCancels: Int,
    val totalStaleCancels: Int,
    val totalBenignRequotes: Int,
    val totalSlippageBpsSum: Double,
)

data class AccountMetricsSnapshot(
    val usdtBalance: Double,
    val freeUsdt: Double,
    val lockedOrderUsdt: Double,
    val restingOrdersValueUsdt: Double,
    val assetBalances: Map<String, Double>,
    val lockedAssetBalances: Map<String, Double>,
    val openCryptoExposureUsdt: Double,
    val totalEquityUsdt: Double,
    val totalRealizedPnlUsdt: Double,
    val unrealizedPnlUsdt: Double,
    val peakEquityUsdt: Double,
    val drawdownPct: Double,
    val openPositionsCount: Int,
    val balanceConservationErrorUsdt: Double,
    val accountingInvariantOk: Boolean,
)

class HotAccountScalars(
    var freeUsdt: Double = 0.0,
    var lockedOrderUsdt: Double = 0.0,
    var openCryptoExposureUsdt: Double = 0.0,
    var totalEquityUsdt: Double = 0.0,
    var unrealizedPnlUsdt: Double = 0.0,
    var drawdownPct: Double = 0.0,
    var peakEquityUsdt: Double = 0.0,
    var openPositionsCount: Int = 0,
    var balanceConservationErrorUsdt: Double = 0.0,
    var accountingInvariantOk: Boolean = true,
    var activeSlotCount: Int = 0,
    var maxSlots: Int = 1,
)

data class PostExitCooldownRecord(
    val closedAtMs: Long,
    val pnlRatio: Double,
)

data class PersistedPortfolioV2(
    val version: Int = 2,
    val initialCapitalUsdt: Double,
    val usdtBalance: Double,
    val freeUsdt: Double,
    val lockedOrderUsdt: Double,
    val peakEquityUsdt: Double,
    val realizedPnlUsdt: Double,
    val realizedEquityHwmUsdt: Double,
    val lockedProfitFloorUsdt: Double,
    val consecutiveLossStreak: Int,
    val lastLossAtMs: Long,
    val tradeCount: Int,
    val circuitBreakerTriggered: Boolean,
    val positions: List<ExitPositionState>,
    val closedTrades: List<ClosedTradeStat>,
    val totalOrdersPlaced: Int = 0,
    val totalFilledOrders: Int = 0,
    val totalAdverseCancels: Int = 0,
    val totalStaleCancels: Int = 0,
    val totalBenignRequotes: Int = 0,
    val totalSlippageBpsSum: Double = 0.0,
)

interface LiveOrderClient {
    fun createPostOnlyLimitOrderAsync(
        symbol: String,
        side: OrderSide,
        amount: Double,
        price: Double,
        clientOrderId: String,
        onAccepted: (exchangeOrderId: String) -> Unit,
        onRejected: (errorMsg: String) -> Unit,
    )

    fun createCollarIocSellAsync(
        symbol: String,
        amount: Double,
        collarPrice: Double,
    )

    fun cancelOrderAsync(
        exchangeOrderIdOrClientId: String,
        symbol: String,
        onSuccess: () -> Unit,
        onError: () -> Unit,
    )

    fun queryOrderStatusAsync(
        exchangeOrderIdOrClientId: String,
        symbol: String,
        onResult: (status: String, filled: Double, price: Double) -> Unit,
        onError: () -> Unit,
    ) {}
}

object MakerPricing {
    /**
     * Invariant 3: Resting BUY limit_maker sits strictly at bestBid (floor-aligned, allowTickImprove = false).
     */
    fun computeMakerBuyPrice(
        bestBid: Double,
        bestAsk: Double,
        tickSize: Double,
    ): Double {
        val finalPrice = roundToTick(bestBid, tickSize, TickRoundMode.FLOOR)
        return if (finalPrice > 0.0 && finalPrice < bestAsk) finalPrice else roundToTick(bestBid, tickSize, TickRoundMode.FLOOR)
    }

    fun computeMakerSellPrice(
        bestBid: Double,
        bestAsk: Double,
        tickSize: Double,
        fairPrice: Double = bestAsk,
    ): Double {
        val spread = bestAsk - bestBid
        var candidate = bestAsk
        if (spread >= 2.0 * tickSize - EPS) {
            val minValid = roundToTick(bestBid + tickSize, tickSize, TickRoundMode.CEIL)
            val maxValid = roundToTick(bestAsk - tickSize, tickSize, TickRoundMode.FLOOR)
            val rawTarget = max(bestBid + tickSize, min(bestAsk - tickSize, fairPrice))
            val stepped = roundToTick(rawTarget, tickSize, TickRoundMode.NEAREST)
            val clamped = max(minValid, min(maxValid, stepped))
            if (clamped > bestBid + EPS && clamped < bestAsk + EPS) {
                candidate = clamped
            }
        }
        val finalPrice = roundToTick(candidate, tickSize, TickRoundMode.NEAREST)
        return if (finalPrice > bestBid + EPS) finalPrice else roundToTick(bestAsk, tickSize, TickRoundMode.CEIL)
    }

    fun computeProactiveMakerSellPrice(
        bestBid: Double,
        bestAsk: Double,
        tickSize: Double,
        avgEntryPrice: Double,
        breakevenLocked: Boolean = false,
        minLockRatio: Double? = null,
        fairPrice: Double = bestAsk,
        exitUrgency: ExitUrgency? = null,
        exitStageElapsedMs: Long = 0L,
        dwarfRecycle: Boolean = false,
        holdDurationMs: Long = Long.MAX_VALUE,
    ): Double {
        val insideAsk = roundToTick(bestBid + tickSize, tickSize, TickRoundMode.CEIL)
        val safeInside = if (insideAsk > bestBid + EPS) insideAsk else roundToTick(bestAsk, tickSize, TickRoundMode.CEIL)
        val hasEntry = avgEntryPrice > 0.0 && avgEntryPrice.isFinite()
        val earlyHoldActive = hasEntry && holdDurationMs < SpoofProofConstants.MIN_HOLD_BEFORE_EXIT_MS
        val earlyHoldFloor = if (earlyHoldActive) {
            roundToTick(avgEntryPrice * (1.0 + SpoofProofConstants.EXIT_FEE_GUARD_RATIO), tickSize, TickRoundMode.CEIL)
        } else 0.0

        fun clampEarlyHold(price: Double): Double =
            if (earlyHoldActive && earlyHoldFloor > bestBid + EPS) max(price, earlyHoldFloor) else price

        if (dwarfRecycle && hasEntry) {
            val dwarfFloor = roundToTick(avgEntryPrice * (1.0 + SpoofProofConstants.EXIT_FEE_GUARD_RATIO), tickSize, TickRoundMode.CEIL)
            val lower = max(dwarfFloor, safeInside)
            val maxInside = roundToTick(bestAsk - tickSize, tickSize, TickRoundMode.FLOOR)
            if (bestAsk > dwarfFloor + tickSize + EPS && maxInside >= lower) {
                return clampEarlyHold(min(lower, maxInside))
            }
            return clampEarlyHold(lower)
        }

        if (exitUrgency == ExitUrgency.TIME_STOP || exitUrgency == ExitUrgency.NORMAL_STOP) {
            val spread = bestAsk - bestBid
            val rawUrgent = if (spread >= 2.0 * tickSize - EPS) {
                val minValid = roundToTick(bestBid + tickSize, tickSize, TickRoundMode.CEIL)
                val maxValid = roundToTick(bestAsk - tickSize, tickSize, TickRoundMode.FLOOR)
                val stepDown = min(maxValid, minValid)
                val stepDownThresholdMs = if (exitUrgency == ExitUrgency.NORMAL_STOP) 3_000L else 5_000L
                if (exitStageElapsedMs >= stepDownThresholdMs) {
                    if (stepDown > bestBid + EPS) stepDown else roundToTick(bestAsk, tickSize, TickRoundMode.CEIL)
                } else {
                    val midTarget = roundToTick(0.5 * (bestBid + bestAsk), tickSize, TickRoundMode.CEIL)
                    val bisected = max(minValid, min(maxValid, midTarget))
                    if (bisected > bestBid + EPS) bisected else roundToTick(bestAsk, tickSize, TickRoundMode.CEIL)
                }
            } else {
                roundToTick(bestAsk, tickSize, TickRoundMode.CEIL)
            }
            return clampEarlyHold(rawUrgent)
        }

        val lockRatio = if (minLockRatio != null && minLockRatio.isFinite()) max(0.0004, minLockRatio) else 0.0004

        if (breakevenLocked && hasEntry) {
            val lockFloor = roundToTick(avgEntryPrice * (1.0 + lockRatio), tickSize, TickRoundMode.CEIL)
            val lower = max(lockFloor, safeInside)
            val desired = if (bestBid > avgEntryPrice * (1.0 + lockRatio)) {
                max(lower, roundToTick(avgEntryPrice * (1.0 + max(0.0005, lockRatio)), tickSize, TickRoundMode.CEIL))
            } else {
                lower
            }
            val maxInside = roundToTick(bestAsk - tickSize, tickSize, TickRoundMode.FLOOR)
            if (bestAsk > lockFloor + tickSize + EPS && maxInside >= lower) {
                return clampEarlyHold(min(desired, maxInside))
            }
            return clampEarlyHold(lower)
        }

        if (!hasEntry) {
            return computeMakerSellPrice(bestBid, bestAsk, tickSize, fairPrice)
        }

        if (bestBid > avgEntryPrice * 1.0004) {
            val beTarget = roundToTick(avgEntryPrice * 1.0005, tickSize, TickRoundMode.CEIL)
            val desired = max(safeInside, beTarget)
            if (bestAsk > bestBid + tickSize + EPS) {
                val maxInside = roundToTick(bestAsk - tickSize, tickSize, TickRoundMode.FLOOR)
                val upper = max(safeInside, maxInside)
                val clamped = min(desired, upper)
                return clampEarlyHold(if (clamped > bestBid + EPS) clamped else safeInside)
            }
            return clampEarlyHold(safeInside)
        }

        return clampEarlyHold(safeInside)
    }

    fun evaluateAdverseSelectionCancel(
        order: RestingOrder,
        nowMs: Long,
        bestBid: Double,
        bestAsk: Double,
        bookQtyAtOrderPrice: Double,
        mexcMicroPrice: Double,
        binanceAvailable: Boolean,
        binanceMicroPrice: Double?,
        hRatio: Double,
        ofiEma: Double,
        adverseCancelBps: Double,
        quoteTtlMs: Long,
        tickSize: Double = 0.0,
        basisDelta: Double = 0.0,
        sigmaFastBps: Double = 2.0,
        ewmaFeedJitterMs: Double = 0.0,
        hawkesTotalIntensity: Double = 0.0,
        hawkesBaselineTotal: Double = 0.5,
        hBuyOverride: Double? = null,
        hBuyCancelGateOverride: Double? = null,
        liveTtlMsOverride: Long? = null,
        spoofScore: Double = 0.0,
    ): AdverseCancelDecision {
        val prevBreaches = order.leadBreachCount
        if (order.side != OrderSide.BUY) {
            return AdverseCancelDecision(shouldCancel = false, nextLeadBreachCount = 0)
        }

        val sigmaFast = if (sigmaFastBps.isFinite()) max(0.5, sigmaFastBps) else 2.0
        val spread = max(0.0, bestAsk - bestBid)
        val spreadBps = if (bestBid > 0.0) (spread / bestBid) * 1e4 else 0.0
        val jitterMs = if (ewmaFeedJitterMs.isFinite()) max(0.0, ewmaFeedJitterMs) else 0.0
        val bDelta = if (basisDelta.isFinite()) basisDelta else 0.0

        var adjBinancePrice: Double? = null
        var adjLeadDiffBps: Double? = null
        var nextLeadBreachCount = 0

        // 1. Basis-Adjusted & Latency-Compensated Lead Escape (>= 3.5 bps)
        if (binanceAvailable && binanceMicroPrice != null && binanceMicroPrice.isFinite() && binanceMicroPrice > 0.0) {
            val adjPrice = kotlin.math.exp(ln(binanceMicroPrice) - bDelta)
            adjBinancePrice = adjPrice
            val thetaLead = min(25.0, max(3.5, max(0.80 * spreadBps, 1.5 * sigmaFast * sqrt(1.0 + jitterMs / 250.0))))
            val diffBps = (ln(adjPrice) - ln(order.orderPrice)) * 1e4
            adjLeadDiffBps = diffBps

            if (diffBps < -thetaLead) {
                nextLeadBreachCount = prevBreaches + 1
                if (diffBps < -1.5 * thetaLead || nextLeadBreachCount >= 2) {
                    return AdverseCancelDecision(
                        shouldCancel = true,
                        triggerType = CancelTriggerType.LEAD_ESCAPE,
                        nextLeadBreachCount = nextLeadBreachCount,
                        subCode = ExecutionLogRingBuffer.SUB_CANCEL_LEAD,
                        metricVal = diffBps,
                        reason = "Lead Escape: adjBinance breach",
                    )
                }
            }
        }

        val orderAgeMs = max(0L, nowMs - order.createdAtMs)
        val minFlowFlipHoldMs = 1_200L + min(1_000.0, jitterMs).toLong()
        val basisAdjustedLeadDeltaBps = if (adjBinancePrice != null && mexcMicroPrice > 0.0) {
            (ln(adjBinancePrice) - ln(mexcMicroPrice)) * 1e4
        } else 0.0

        val effectiveLeadDeltaForHazard = if (jitterMs > 250.0 && ofiEma >= 0.0 && hRatio >= 0.0 && nextLeadBreachCount < 2) {
            0.0
        } else {
            basisAdjustedLeadDeltaBps
        }
        val effectiveHBuy = if (hBuyOverride != null && hBuyOverride.isFinite()) {
            max(0.0, hBuyOverride)
        } else {
            AdaptiveFunctions.computeBuyHazard(
                ofiEma = ofiEma,
                hawkesHRatio = hRatio,
                leadDeltaBps = effectiveLeadDeltaForHazard,
                hasLeadDelta = adjBinancePrice != null,
                adverseCancelBps = adverseCancelBps,
            )
        }
        val requestedLiveTtl = liveTtlMsOverride ?: quoteTtlMs
        val minShrinkTtl = (quoteTtlMs * 0.65).toLong()
        val effectiveTtlMs = max(250L, if (liveTtlMsOverride != null) max(minShrinkTtl, requestedLiveTtl) else quoteTtlMs)
        val cancelGate = if (hBuyCancelGateOverride != null && hBuyCancelGateOverride.isFinite()) {
            hBuyCancelGateOverride
        } else {
            MakerConstants.HAZARD_PULL_THRESHOLD
        }
        val subGate = 0.75 * cancelGate

        // 2. Hazard-Aware Toxic Flow Flip (require >= 500ms hold and negative flow/lead corroboration unless severe spike >= 0.72)
        val hazardFlowCorroborated = ofiEma < -0.05 ||
            hRatio < -0.05 ||
            effectiveHBuy >= 0.65 ||
            (adjLeadDiffBps != null && adjLeadDiffBps < -1.5)
        val hazardSevereSpike = effectiveHBuy >= 0.72
        val hazardTriggered = (effectiveHBuy >= cancelGate && hazardFlowCorroborated) ||
            (effectiveTtlMs < 500L && effectiveHBuy >= subGate && hazardFlowCorroborated)
        if (hazardTriggered && (orderAgeMs >= 500L || hazardSevereSpike)) {
            return AdverseCancelDecision(
                shouldCancel = true,
                triggerType = CancelTriggerType.FLOW_FLIP,
                bypassMinHold = hazardSevereSpike,
                nextLeadBreachCount = nextLeadBreachCount,
                subCode = ExecutionLogRingBuffer.SUB_CANCEL_HAZARD,
                metricVal = effectiveHBuy,
                reason = if (effectiveHBuy >= cancelGate) {
                    "Hazard Pull: hBuy >= gate"
                } else {
                    "Adaptive Toxic Pull: ttl < 500ms & hBuy >= subGate"
                },
            )
        }

        // Layer 1 Pre-Fill Toxic Flow Eviction or Spoof > 0.45 (0.10 hysteresis above 0.35 entry veto)
        val dynamicLeadEvictBps = min(12.0, max(3.5, max(0.65 * spreadBps, 1.15 * sigmaFast * sqrt(1.0 + jitterMs / 250.0))))
        val healthyLocalFlow = ofiEma >= 0.05 && hRatio >= 0.0 && nextLeadBreachCount < 2
        if ((adjLeadDiffBps != null && (adjLeadDiffBps <= -1.5 * dynamicLeadEvictBps || (!healthyLocalFlow && adjLeadDiffBps <= -dynamicLeadEvictBps))) ||
            spoofScore > 0.45
        ) {
            val isSpoofEvict = spoofScore > 0.45
            return AdverseCancelDecision(
                shouldCancel = true,
                triggerType = CancelTriggerType.FLOW_FLIP,
                bypassMinHold = true,
                nextLeadBreachCount = nextLeadBreachCount,
                subCode = if (isSpoofEvict) ExecutionLogRingBuffer.SUB_CANCEL_SPOOF else ExecutionLogRingBuffer.SUB_CANCEL_LEAD,
                metricVal = if (isSpoofEvict) spoofScore else (adjLeadDiffBps ?: 0.0),
                reason = "Pre-Fill Toxic Flow Eviction",
            )
        }

        // 3. Dual-Confirmed Sustained Flow Collapse after minFlowFlipHoldMs (>= 1.2s)
        //    Prevents routine OFI dips on incoming seller hits (bringing fills!) from pulling resting bids.
        val baselineTotal = max(0.05, hawkesBaselineTotal)
        val flowFlipCorroborated = (hRatio < -0.20 && hawkesTotalIntensity > 1.5 * baselineTotal) ||
            (adjLeadDiffBps != null && adjLeadDiffBps < -2.5) ||
            effectiveHBuy >= 0.62
        val extremeFlowCollapse = ofiEma < -0.80 && hRatio < -0.25
        if (orderAgeMs >= minFlowFlipHoldMs &&
            ((ofiEma < -0.55 && flowFlipCorroborated) || extremeFlowCollapse)
        ) {
            return AdverseCancelDecision(
                shouldCancel = true,
                triggerType = CancelTriggerType.FLOW_FLIP,
                nextLeadBreachCount = nextLeadBreachCount,
                subCode = ExecutionLogRingBuffer.SUB_CANCEL_FLOW_FLIP,
                metricVal = ofiEma,
                reason = "Flow Flip (Dual)",
            )
        }

        // 4. Spread Compression (< 1 tick minus tolerance after 300ms anti-flicker hold).
        //    Front-of-queue depth drainage at bestBid is intentionally preserved to capture imminent fills.

        val spreadTol = max(1e-9, tickSize * 0.05)
        if (orderAgeMs >= 300L && tickSize > 0.0 && spread < tickSize - spreadTol) {
            return AdverseCancelDecision(
                shouldCancel = true,
                triggerType = CancelTriggerType.STALE_OR_RUNAWAY,
                nextLeadBreachCount = nextLeadBreachCount,
                subCode = ExecutionLogRingBuffer.SUB_CANCEL_SPREAD,
                metricVal = spread / tickSize,
                reason = "Spread Compression: < 1 tick",
            )
        }

        // 5. Calm Queue Persistence TTL expiry (Reprice = 0)
        if (orderAgeMs > effectiveTtlMs) {
            return AdverseCancelDecision(
                shouldCancel = true,
                triggerType = CancelTriggerType.STALE_OR_RUNAWAY,
                nextLeadBreachCount = nextLeadBreachCount,
                subCode = ExecutionLogRingBuffer.SUB_CANCEL_TTL,
                metricVal = orderAgeMs.toDouble(),
                reason = "Stale TTL: expired",
            )
        }

        return AdverseCancelDecision(shouldCancel = false, nextLeadBreachCount = nextLeadBreachCount)
    }

    @JvmStatic
    fun evaluateMakerSellRequoteInto(
        order: RestingOrder,
        bestBid: Double,
        bestAsk: Double,
        fairPrice: Double,
        tickSize: Double,
        exitUrgency: ExitUrgency? = null,
        exitStageElapsedMs: Long = 0L,
        avgEntryPrice: Double = 0.0,
        breakevenLocked: Boolean = false,
        minLockRatio: Double? = null,
        dwarfRecycle: Boolean = false,
        holdDurationMs: Long = Long.MAX_VALUE,
        out: MutableSellRequoteDecision,
        lastAskRepriceMs: Long = 0L,
        nowMs: Long = 0L,
    ) {
        val hasEntry = avgEntryPrice.isFinite() && avgEntryPrice > 0.0
        val earlyHoldActive = hasEntry && holdDurationMs < SpoofProofConstants.MIN_HOLD_BEFORE_EXIT_MS
        val isDwarfRecycle = dwarfRecycle || order.reason.contains("DWARF_PARTIAL_FAST_RECYCLE")
        val isOppRotate = order.reason.contains("OPPORTUNITY_COST_ROTATION")
        val hasMinRecycleFloor = isDwarfRecycle || isOppRotate
        val isUrgentExit = exitUrgency == ExitUrgency.TIME_STOP || exitUrgency == ExitUrgency.NORMAL_STOP
        val maxSlUrgency = hasEntry && bestBid <= avgEntryPrice * (1.0 - SpoofProofConstants.MAX_STOP_LOSS_RATIO) + 1e-12
        val lockRatio = when {
            hasMinRecycleFloor -> SpoofProofConstants.EXIT_FEE_GUARD_RATIO
            breakevenLocked && minLockRatio != null && minLockRatio.isFinite() -> max(0.0004, minLockRatio)
            breakevenLocked -> 0.0004
            earlyHoldActive -> SpoofProofConstants.EXIT_FEE_GUARD_RATIO
            minLockRatio != null && minLockRatio.isFinite() -> max(0.0004, minLockRatio)
            else -> 0.0004
        }
        val rawNewSellPrice = computeProactiveMakerSellPrice(
            bestBid = bestBid,
            bestAsk = bestAsk,
            tickSize = tickSize,
            avgEntryPrice = if (hasEntry) avgEntryPrice else 0.0,
            breakevenLocked = if (isUrgentExit) false else breakevenLocked,
            minLockRatio = lockRatio,
            fairPrice = fairPrice,
            exitUrgency = exitUrgency,
            exitStageElapsedMs = exitStageElapsedMs,
            dwarfRecycle = hasMinRecycleFloor,
            holdDurationMs = holdDurationMs,
        )
        val rawStrictDownward = rawNewSellPrice < order.orderPrice - tickSize * 0.5 && rawNewSellPrice > bestBid + EPS
        val newSellPrice = if (rawStrictDownward && !maxSlUrgency && tickSize > 0.0) {
            val oneTickStep = roundToTick(max(bestBid + tickSize, order.orderPrice - tickSize), tickSize, TickRoundMode.CEIL)
            max(rawNewSellPrice, oneTickStep)
        } else {
            rawNewSellPrice
        }
        out.newSellPrice = newSellPrice
        if (order.side != OrderSide.SELL) {
            out.shouldRequote = false
            out.reason = null
            return
        }

        val priceDiff = abs(newSellPrice - order.orderPrice)
        val strictDownward = newSellPrice < order.orderPrice - tickSize * 0.5 && newSellPrice > bestBid + EPS
        val askCooldownBlocked = nowMs > 0L && lastAskRepriceMs > 0L && (nowMs - lastAskRepriceMs) < 1_500L && !maxSlUrgency

        if (hasEntry && (earlyHoldActive || (!isUrgentExit && (breakevenLocked || hasMinRecycleFloor)))) {
            val beFloor = roundToTick(avgEntryPrice * (1.0 + lockRatio), tickSize, TickRoundMode.CEIL)
            val canTightenDown = strictDownward && !askCooldownBlocked && newSellPrice >= beFloor - EPS
            val mustRestoreFloor = order.orderPrice < beFloor - tickSize * 0.5 && newSellPrice > bestBid + EPS
            if (priceDiff >= tickSize * 0.5 && (canTightenDown || mustRestoreFloor)) {
                out.shouldRequote = true
                out.reason = "Inside-Ask BE-Locked Re-Peg"
                return
            }
            out.shouldRequote = false
            out.reason = null
            return
        }

        if (priceDiff >= tickSize * 0.5 && strictDownward && !askCooldownBlocked) {
            out.shouldRequote = true
            out.reason = "Monotonic Exit Ratchet"
            return
        }
        out.shouldRequote = false
        out.reason = null
    }

    @JvmStatic
    fun evaluateMakerSellRequote(
        order: RestingOrder,
        bestBid: Double,
        bestAsk: Double,
        fairPrice: Double,
        tickSize: Double,
        exitUrgency: ExitUrgency? = null,
        exitStageElapsedMs: Long = 0L,
        avgEntryPrice: Double = 0.0,
        breakevenLocked: Boolean = false,
        minLockRatio: Double? = null,
        dwarfRecycle: Boolean = false,
        holdDurationMs: Long = Long.MAX_VALUE,
        lastAskRepriceMs: Long = 0L,
        nowMs: Long = 0L,
    ): SellRequoteDecision {
        val tmp = MutableSellRequoteDecision()
        evaluateMakerSellRequoteInto(
            order, bestBid, bestAsk, fairPrice, tickSize, exitUrgency,
            exitStageElapsedMs, avgEntryPrice, breakevenLocked, minLockRatio, dwarfRecycle, holdDurationMs, tmp,
            lastAskRepriceMs, nowMs,
        )
        return SellRequoteDecision(tmp.shouldRequote, tmp.newSellPrice, tmp.reason)
    }
}

class MakerExecutor(
    initialCapitalUsdt: Double = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
    var paperTrading: Boolean = true,
    var liveClient: LiveOrderClient? = null,
    private val onPersist: ((PersistedPortfolioV2) -> Unit)? = null,
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
) {
    private data class CancelBackoffEntry(val consecutiveCancels: Int, val backoffUntilMs: Long)
    private data class SymbolLossPenalty(val lossCount: Int, val cooldownUntilMs: Long, val lastLossAtMs: Long)
    private data class PendingReplaceIntent(
        val symbol: String,
        val side: OrderSide,
        val bestBid: Double,
        val bestAsk: Double,
        val notionalUsdt: Double,
        val rules: SymbolRules,
        val bookQtyAtOrderPrice: Double,
        val reason: String,
        val quoteTtlMs: Long,
        val squeezePreArmed: Boolean = false,
        val hBuy: Double = 0.0,
        val hBuyCancelGate: Double = MakerConstants.HAZARD_PULL_THRESHOLD,
        val slPct: Double = 0.0024,
        val entryAtrBps: Double = 2.0,
        val maxConcurrentSlots: Int? = null,
        val exposureCapRatio: Double? = null,
        val sigmaFastRatio: Double = 0.0004,
        val isTopUp: Boolean = false,
        val signalScore: Double = 0.0,
        val initialCancelAheadRatePerSec: Double = 0.0,
        val explicitOrderPrice: Double? = null,
        val microPrice: Double = bestAsk,
        val exitUrgency: ExitUrgency? = null,
        val exitStageElapsedMs: Long = 0L,
        val breakevenLocked: Boolean? = null,
        val minLockRatio: Double? = null,
        val latestPricesRef: DoubleArray? = null,
    )

    private val queueTracker = QueueTracker()
    private val ordersByClientId = HashMap<String, RestingOrder>(64)
    private val activeOrderIdsBySymbol = HashMap<String, ArrayList<String>>(16)
    @Volatile var activeOrderSymbolMask: Int = 0
        private set
    private val clientIdByExchangeId = HashMap<String, String>(64)
    private val pendingReplaceByKey = HashMap<String, PendingReplaceIntent>(8)
    private val slotSymbolsScratch = HashSet<String>(8)
    private val cancelBackoffBySymbol = HashMap<String, CancelBackoffEntry>(16)
    private val postExitClosedAtMs = LongArray(SovereignConfig.PAIR_COUNT)
    private val postExitPnlRatio = DoubleArray(SovereignConfig.PAIR_COUNT)
    private val symbolLossPenalties = HashMap<String, SymbolLossPenalty>(16)
    private val rulesBySymbol = HashMap<String, SymbolRules>(16)
    private val lastBestBidBySymbol = HashMap<String, Double>(16)
    private val lastBestAskBySymbol = HashMap<String, Double>(16)
    private val lastAskRepriceMsBySymbol = HashMap<String, Long>(16)
    private val positions = HashMap<String, ExitPositionState>(8)
    private val flatPositions = ArrayList<ExitPositionState>(8)
    private val flatPosSymIdx = IntArray(16)
    private val flatFreeAsset = DoubleArray(16)
    private val flatLockedAsset = DoubleArray(16)
    private var flatPosDirty = true
    private val assetBalances = HashMap<String, Double>(8)
    private val lockedAssetBalances = HashMap<String, Double>(8)
    private val closedTrades = ArrayDeque<ClosedTradeStat>(210)
    @Volatile private var closedTradesSnapshot: List<ClosedTradeStat> = emptyList()

    private var initialCapitalUsdt = if (initialCapitalUsdt.isFinite() && initialCapitalUsdt > 0.0) {
        initialCapitalUsdt
    } else SovereignConfig.DEFAULT_PAPER_BALANCE_USDT

    private var freeUsdt: Double = this.initialCapitalUsdt
    private var lockedOrderUsdt: Double = 0.0
    private var peakEquityUsdt: Double = this.initialCapitalUsdt
    private var lastPeakPersistMs: Long = 0L
    private var lastPersistedPeakEquityUsdt: Double = this.initialCapitalUsdt
    private var realizedPnlUsdt: Double = 0.0
    private var realizedEquityHwmUsdt: Double = this.initialCapitalUsdt
    private var lockedProfitFloorUsdt: Double = (1.0 - KellyConstants.MAX_DRAWDOWN_RATIO) * this.initialCapitalUsdt
    private var consecutiveLossStreak: Int = 0
    private var lastLossAtMs: Long = 0L
    private var lastSymbolPenaltyDecayMs: Long = 0L
    private var tradeCount: Int = 0
    private var circuitBreakerTriggered: Boolean = false
    private var reconciling: Boolean = false
    private var orderSeq: Long = 0L
    private var orderNonceSeq: Long = 0L
    private var stateTickSeq: Long = 0L

    private var totalOrdersPlaced: Int = 0
    private var totalFilledOrders: Int = 0
    private var totalAdverseCancels: Int = 0
    private var totalStaleCancels: Int = 0
    private var totalBenignRequotes: Int = 0
    private var totalSlippageBpsSum: Double = 0.0
    private var legacy100Migrated: Boolean = false

    @Volatile var deferHotPathPersist: Boolean = false
    @Volatile private var portfolioDirtyVersion: Long = 0L
    private var lastFlushedPersistVersion: Long = 0L

    var onOrderLifecycleSynced: (
        (
            symbol: String,
            side: OrderSide,
            nonce: Long,
            state: OrderLifecycleState,
            orderPrice: Double,
            filled: Double,
            amount: Double,
            nowMs: Long,
        ) -> Unit
    )? = null

    private val deferCancelConfirmation: Boolean
        get() = !paperTrading && liveClient != null

    fun configureLiveClient(client: LiveOrderClient?, isPaper: Boolean) {
        liveClient = client
        paperTrading = isPaper
    }

    fun isReconciling(): Boolean = reconciling
    fun setReconciling(value: Boolean) {
        reconciling = value
    }

    fun wasLegacy100Migrated(): Boolean = legacy100Migrated

    fun exportPortfolioState(): PersistedPortfolioV2 = PersistedPortfolioV2(
        version = 2,
        initialCapitalUsdt = initialCapitalUsdt,
        usdtBalance = freeUsdt + lockedOrderUsdt,
        freeUsdt = freeUsdt,
        lockedOrderUsdt = lockedOrderUsdt,
        peakEquityUsdt = peakEquityUsdt,
        realizedPnlUsdt = realizedPnlUsdt,
        realizedEquityHwmUsdt = realizedEquityHwmUsdt,
        lockedProfitFloorUsdt = lockedProfitFloorUsdt,
        consecutiveLossStreak = consecutiveLossStreak,
        lastLossAtMs = lastLossAtMs,
        tradeCount = tradeCount,
        circuitBreakerTriggered = circuitBreakerTriggered,
        positions = positions.values.toList(),
        closedTrades = closedTradesSnapshot,
        totalOrdersPlaced = totalOrdersPlaced,
        totalFilledOrders = totalFilledOrders,
        totalAdverseCancels = totalAdverseCancels,
        totalStaleCancels = totalStaleCancels,
        totalBenignRequotes = totalBenignRequotes,
        totalSlippageBpsSum = totalSlippageBpsSum,
    )

    fun hydrateFromPersisted(parsed: PersistedPortfolioV2, nowMs: Long = System.currentTimeMillis()) {
        // Auto-migrate legacy $100 paper state to $10.00
        if (abs(initialCapitalUsdt - 10.0) < 1e-6 && abs(parsed.initialCapitalUsdt - 100.0) < 1e-6) {
            legacy100Migrated = true
            resetToDefaultCapital(initialCapitalUsdt, nowMs)
            return
        }

        val persistedCash = if (parsed.usdtBalance.isFinite() && parsed.usdtBalance >= 0.0) {
            parsed.usdtBalance
        } else {
            parsed.freeUsdt + parsed.lockedOrderUsdt
        }

        freeUsdt = max(0.0, persistedCash)
        lockedOrderUsdt = 0.0
        if (parsed.peakEquityUsdt.isFinite() && parsed.peakEquityUsdt > 0.0) {
            peakEquityUsdt = parsed.peakEquityUsdt
        }
        if (parsed.realizedPnlUsdt.isFinite()) {
            realizedPnlUsdt = parsed.realizedPnlUsdt
        }
        if (parsed.realizedEquityHwmUsdt.isFinite() && parsed.realizedEquityHwmUsdt > 0.0) {
            realizedEquityHwmUsdt = max(initialCapitalUsdt, parsed.realizedEquityHwmUsdt)
        }
        if (parsed.lockedProfitFloorUsdt.isFinite() && parsed.lockedProfitFloorUsdt > 0.0) {
            lockedProfitFloorUsdt = max((1.0 - KellyConstants.MAX_DRAWDOWN_RATIO) * initialCapitalUsdt, parsed.lockedProfitFloorUsdt)
        }
        consecutiveLossStreak = max(0, parsed.consecutiveLossStreak)
        lastLossAtMs = max(0L, parsed.lastLossAtMs)
        tradeCount = max(0, parsed.tradeCount)
        circuitBreakerTriggered = parsed.circuitBreakerTriggered
        totalOrdersPlaced = max(0, parsed.totalOrdersPlaced)
        totalFilledOrders = max(0, parsed.totalFilledOrders)
        totalAdverseCancels = max(0, parsed.totalAdverseCancels)
        totalStaleCancels = max(0, parsed.totalStaleCancels)
        totalBenignRequotes = max(0, parsed.totalBenignRequotes)
        totalSlippageBpsSum = if (parsed.totalSlippageBpsSum.isFinite()) parsed.totalSlippageBpsSum else 0.0

        positions.clear()
        assetBalances.clear()
        lockedAssetBalances.clear()
        lastAskRepriceMsBySymbol.clear()

        for (pos in parsed.positions) {
            if (isUnexecutableDust(pos.symbol, pos.quantity, pos.avgEntryPrice)) {
                freeUsdt += pos.totalCostUsdt
                continue
            }
            positions[pos.symbol] = pos
            assetBalances[pos.symbol] = pos.quantity
            lockedAssetBalances[pos.symbol] = 0.0
        }
        flatPosDirty = true

        closedTrades.clear()
        for (item in parsed.closedTrades.takeLast(200)) {
            closedTrades.addLast(item)
        }
        closedTradesSnapshot = closedTrades.toList()
        refreshProfitFloor()
        lastPersistedPeakEquityUsdt = peakEquityUsdt
        enqueuePersist(nowMs)
    }

    private fun enqueuePersist(nowMs: Long = nowMsFn()) {
        lastPeakPersistMs = nowMs
        lastPersistedPeakEquityUsdt = peakEquityUsdt
        if (deferHotPathPersist) {
            portfolioDirtyVersion++
        } else {
            onPersist?.invoke(exportPortfolioState())
        }
    }

    fun flushDirtyPersistIfNeeded(force: Boolean = false) {
        val ver = portfolioDirtyVersion
        if (force || ver != lastFlushedPersistVersion) {
            lastFlushedPersistVersion = ver
            onPersist?.invoke(exportPortfolioState())
        }
    }

    private fun notifyOrderLifecycle(order: RestingOrder, nowMs: Long) {
        onOrderLifecycleSynced?.invoke(
            order.symbol,
            order.side,
            order.nonce,
            order.state,
            order.orderPrice,
            order.filled,
            order.amount,
            nowMs,
        )
    }

    fun resetToDefaultCapital(
        capitalUsdt: Double = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        ordersByClientId.clear()
        activeOrderIdsBySymbol.clear()
        activeOrderSymbolMask = 0
        clientIdByExchangeId.clear()
        pendingReplaceByKey.clear()
        cancelBackoffBySymbol.clear()
        postExitClosedAtMs.fill(0L)
        postExitPnlRatio.fill(0.0)
        positions.clear()
        flatPosDirty = true
        assetBalances.clear()
        lockedAssetBalances.clear()
        lastAskRepriceMsBySymbol.clear()
        closedTrades.clear()
        closedTradesSnapshot = emptyList()
        symbolLossPenalties.clear()
        lastSymbolPenaltyDecayMs = nowMs

        initialCapitalUsdt = if (capitalUsdt.isFinite() && capitalUsdt > 0.0) capitalUsdt else SovereignConfig.DEFAULT_PAPER_BALANCE_USDT
        freeUsdt = initialCapitalUsdt
        lockedOrderUsdt = 0.0
        peakEquityUsdt = initialCapitalUsdt
        lastPeakPersistMs = nowMs
        lastPersistedPeakEquityUsdt = initialCapitalUsdt
        realizedPnlUsdt = 0.0
        realizedEquityHwmUsdt = initialCapitalUsdt
        lockedProfitFloorUsdt = (1.0 - KellyConstants.MAX_DRAWDOWN_RATIO) * initialCapitalUsdt
        consecutiveLossStreak = 0
        lastLossAtMs = 0L
        tradeCount = 0
        circuitBreakerTriggered = false
        totalOrdersPlaced = 0
        totalFilledOrders = 0
        totalAdverseCancels = 0
        totalStaleCancels = 0
        totalBenignRequotes = 0
        totalSlippageBpsSum = 0.0

        enqueuePersist(nowMs)
    }

    private fun refreshProfitFloor() {
        realizedEquityHwmUsdt = max(realizedEquityHwmUsdt, max(initialCapitalUsdt, initialCapitalUsdt + realizedPnlUsdt))
        lockedProfitFloorUsdt = KellyMath.computeIrreversibleProfitFloor(
            initialCapitalUsdt = initialCapitalUsdt,
            highWaterMarkEquityUsdt = realizedEquityHwmUsdt,
            previousFloorUsdt = lockedProfitFloorUsdt,
            maxDrawdownRatio = KellyConstants.MAX_DRAWDOWN_RATIO,
        )
    }

    private fun isUnexecutableDust(
        symbol: String,
        qty: Double,
        refPrice: Double,
        rules: SymbolRules? = rulesBySymbol[symbol],
    ): Boolean {
        val idx = SovereignConfig.symbolIndexOf(symbol)
        if (idx < 0) return true
        if (!qty.isFinite() || qty <= 1e-8) return true
        val safePrice = if (refPrice.isFinite() && refPrice > 0.0) refPrice else 0.0
        if (safePrice > 0.0 && qty * safePrice < MakerConstants.DUST_POSITION_NOTIONAL_USDT) return true
        val effectiveRules = rules ?: SymbolRules.defaultForIndex(idx)
        if (effectiveRules.stepSize > 0.0) {
            val stepped = roundToStep(qty, effectiveRules.stepSize)
            if (stepped <= 1e-8 || stepped < effectiveRules.minAmount - EPS) return true
        }
        return false
    }

    fun applyLossStreakDecay(nowMs: Long) {
        if (symbolLossPenalties.isNotEmpty() && nowMs - lastSymbolPenaltyDecayMs >= 5_000L) {
            lastSymbolPenaltyDecayMs = nowMs
            val iter = symbolLossPenalties.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val p = entry.value
                if (nowMs - p.lastLossAtMs >= 300_000L && nowMs >= p.cooldownUntilMs) {
                    iter.remove()
                }
            }
        }
        if (consecutiveLossStreak <= 0 || lastLossAtMs <= 0L) return
        val elapsed = nowMs - lastLossAtMs
        if (elapsed < 600_000L) return
        val steps = (elapsed / 600_000L).toInt()
        if (steps <= 0) return
        consecutiveLossStreak = max(0, consecutiveLossStreak - steps)
        if (consecutiveLossStreak == 0) {
            lastLossAtMs = 0L
        } else {
            lastLossAtMs += steps * 600_000L
        }
        enqueuePersist(nowMs)
    }

    fun purgeStaleStartupState(nowMs: Long, maxAgeMs: Long = 60_000L): Int {
        var purgedCount = 0
        for ((sym, pos) in positions.entries.toList()) {
            val isDust = isUnexecutableDust(sym, pos.quantity, pos.avgEntryPrice)
            if (isDust || nowMs - pos.openedAtMs > maxAgeMs) {
                cancelRestingOrder(sym, "STALE_STARTUP_PURGE", false, nowMs, forceImmediateLocal = true)
                freeUsdt += pos.totalCostUsdt
                positions.remove(sym)
                flatPosDirty = true
                assetBalances.remove(sym)
                lockedAssetBalances.remove(sym)
                purgedCount++
            }
        }
        if (lockedOrderUsdt > 0.0 && !hasActiveBuyOrder()) {
            freeUsdt += lockedOrderUsdt
            lockedOrderUsdt = 0.0
            purgedCount++
        }
        if (purgedCount > 0) enqueuePersist(nowMs)
        return purgedCount
    }

    private fun updateProfitLockOnTradeClose(symbol: String, profitUsdt: Double, profitRatio: Double, nowMs: Long) {
        refreshProfitFloor()
        if (profitRatio.isFinite()) {
            if (profitRatio < -MakerConstants.LOSS_STREAK_DEADBAND_RATIO) {
                consecutiveLossStreak += 1
                lastLossAtMs = nowMs
                val prev = symbolLossPenalties[symbol]
                val nextCount = if (prev != null && nowMs - prev.lastLossAtMs <= 300_000L) prev.lossCount + 1 else 1
                val cooldownMs = when {
                    nextCount >= 3 -> 90_000L
                    nextCount == 2 -> 45_000L
                    else -> 20_000L
                }
                symbolLossPenalties[symbol] = SymbolLossPenalty(
                    lossCount = nextCount,
                    cooldownUntilMs = nowMs + cooldownMs,
                    lastLossAtMs = nowMs,
                )
            } else if (profitUsdt > 0.0 && profitRatio > KellyConstants.BREAKEVEN_DUST_THRESHOLD_RATIO) {
                consecutiveLossStreak = 0
                lastLossAtMs = 0L
                val prev = symbolLossPenalties[symbol]
                if (prev != null) {
                    if (prev.lossCount <= 1) {
                        symbolLossPenalties.remove(symbol)
                    } else {
                        symbolLossPenalties[symbol] = prev.copy(lossCount = prev.lossCount - 1, cooldownUntilMs = 0L)
                    }
                }
            }
        }
    }

    fun isInSymbolLossCooldown(symbol: String, nowMs: Long): Boolean {
        val p = symbolLossPenalties[symbol] ?: return false
        return nowMs < p.cooldownUntilMs
    }

    fun getSymbolSizeThrottle(symbol: String, nowMs: Long): Double {
        val p = symbolLossPenalties[symbol] ?: return 1.0
        if (nowMs - p.lastLossAtMs >= 300_000L && nowMs >= p.cooldownUntilMs) {
            return 1.0
        }
        return when {
            p.lossCount >= 2 -> 0.50
            p.lossCount == 1 -> 0.70
            else -> 1.0
        }
    }

    fun isInGlobalStopShield(nowMs: Long): Boolean = circuitBreakerTriggered
    fun getGlobalStopShieldRemainingMs(nowMs: Long): Long = 0L
    fun isInPostTimeStopCooloff(nowMs: Long, cooloffMs: Long = 30_000L): Boolean = false

    fun getInitialCapitalUsdt(): Double = initialCapitalUsdt
    fun getUsdtBalance(): Double = freeUsdt + lockedOrderUsdt
    fun getFreeUsdt(): Double = freeUsdt
    fun getLockedOrderUsdt(): Double = lockedOrderUsdt
    fun getPeakEquityUsdt(): Double = peakEquityUsdt
    fun getRealizedPnlUsdt(): Double = realizedPnlUsdt
    fun getTradeCount(): Int = tradeCount
    fun isCircuitBreakerTriggered(): Boolean = circuitBreakerTriggered

    fun getProfitLockState(): ProfitLockState = ProfitLockState(
        initialCapitalUsdt = initialCapitalUsdt,
        realizedEquityHwmUsdt = realizedEquityHwmUsdt,
        lockedProfitFloorUsdt = lockedProfitFloorUsdt,
        consecutiveLossStreak = consecutiveLossStreak,
        lastLossAtMs = lastLossAtMs,
    )

    fun getProfitLockStateInto(out: MutableProfitLockStateHolder) {
        out.initialCapitalUsdt = initialCapitalUsdt
        out.realizedEquityHwmUsdt = realizedEquityHwmUsdt
        out.lockedProfitFloorUsdt = lockedProfitFloorUsdt
        out.consecutiveLossStreak = consecutiveLossStreak
        out.lastLossAtMs = lastLossAtMs
    }

    fun getPositions(): List<ExitPositionState> = positions.values.toList()
    fun getPositionsCollection(): Collection<ExitPositionState> = positions.values
    fun getPosition(symbol: String): ExitPositionState? = positions[symbol]
    fun updatePosition(position: ExitPositionState) {
        val current = positions[position.symbol]
        if (current != null && current !== position) {
            positions[position.symbol] = position
            if (!flatPosDirty) {
                var updated = false
                for (k in 0 until flatPositions.size) {
                    if (flatPositions[k].symbol == position.symbol) {
                        flatPositions[k] = position
                        updated = true
                        break
                    }
                }
                if (!updated) flatPosDirty = true
            }
        }
    }

    private fun ensureFlatPositions() {
        if (!flatPosDirty) return
        flatPositions.clear()
        var k = 0
        for (pos in positions.values) {
            flatPositions.add(pos)
            if (k < flatPosSymIdx.size) {
                flatPosSymIdx[k] = SovereignConfig.symbolIndexOf(pos.symbol)
                flatFreeAsset[k] = assetBalances[pos.symbol] ?: 0.0
                flatLockedAsset[k] = lockedAssetBalances[pos.symbol] ?: 0.0
            }
            k++
        }
        flatPosDirty = false
    }

    fun getClosedTrades(): List<ClosedTradeStat> = closedTradesSnapshot

    fun getCancelStats(): CancelStat = CancelStat(
        totalOrdersPlaced = totalOrdersPlaced,
        totalFilledOrders = totalFilledOrders,
        totalAdverseCancels = totalAdverseCancels,
        totalStaleCancels = totalStaleCancels,
        totalBenignRequotes = totalBenignRequotes,
        totalSlippageBpsSum = totalSlippageBpsSum,
    )

    fun getCancelBackoffUntilMs(symbol: String): Long = cancelBackoffBySymbol[symbol]?.backoffUntilMs ?: 0L
    fun isInCancelBackoff(symbol: String, nowMs: Long): Boolean {
        val e = cancelBackoffBySymbol[symbol] ?: return false
        return nowMs < e.backoffUntilMs
    }

    private fun recordCancelBackoff(symbol: String, nowMs: Long) {
        val prev = cancelBackoffBySymbol[symbol]
        val cnt = (prev?.consecutiveCancels ?: 0) + 1
        val delayMs = min(6_000.0, 3_000.0 * 2.0.pow(cnt - 1)).toLong()
        cancelBackoffBySymbol[symbol] = CancelBackoffEntry(cnt, nowMs + delayMs)
    }

    private fun resetCancelBackoff(symbol: String) {
        cancelBackoffBySymbol.remove(symbol)
    }

    private fun recordPostExitCooldown(symbol: String, closedAtMs: Long, pnlRatio: Double) {
        if (closedAtMs <= 0L) return
        val idx = SovereignConfig.symbolIndexOf(symbol)
        if (idx !in postExitClosedAtMs.indices) return
        val clean = if (pnlRatio.isFinite()) pnlRatio else 0.0
        postExitClosedAtMs[idx] = closedAtMs
        postExitPnlRatio[idx] = clean
    }

    fun getPostExitCooldownRemainingMs(symbol: String, nowMs: Long): Long {
        val idx = SovereignConfig.symbolIndexOf(symbol)
        if (idx !in postExitClosedAtMs.indices) return 0L
        val closedAt = postExitClosedAtMs[idx]
        if (closedAt <= 0L) return 0L
        val duration = MakerConstants.getPostExitCooldownDurationMs(postExitPnlRatio[idx])
        val rem = closedAt + duration - nowMs
        if (rem <= 0L) {
            postExitClosedAtMs[idx] = 0L
            postExitPnlRatio[idx] = 0.0
            return 0L
        }
        return rem
    }

    fun isInPostExitCooldown(symbol: String, nowMs: Long): Boolean = getPostExitCooldownRemainingMs(symbol, nowMs) > 0L

    fun getRestingOrder(symbol: String): RestingOrder? {
        val ids = activeOrderIdsBySymbol[symbol] ?: return null
        if (ids.isEmpty()) return null
        var firstActive: RestingOrder? = null
        var buyActive: RestingOrder? = null
        var i = 0
        while (i < ids.size) {
            val id = ids[i]
            val ord = ordersByClientId[id]
            if (ord == null || !ord.state.isActive) {
                ids.removeAt(i)
                continue
            }
            if (firstActive == null) firstActive = ord
            if (ord.side == OrderSide.SELL && ord.state != OrderLifecycleState.PENDING_CANCEL) return ord
            if (ord.side == OrderSide.BUY && ord.state != OrderLifecycleState.PENDING_CANCEL && buyActive == null) {
                buyActive = ord
            }
            i++
        }
        return buyActive ?: firstActive
    }

    fun hasActiveOrdersForSymbol(symbol: String): Boolean {
        val ids = activeOrderIdsBySymbol[symbol] ?: return false
        return ids.isNotEmpty()
    }

    fun getActiveBuyOrders(): List<RestingOrder> {
        val out = ArrayList<RestingOrder>(4)
        for (ids in activeOrderIdsBySymbol.values) {
            var i = 0
            while (i < ids.size) {
                val ord = ordersByClientId[ids[i]]
                if (ord != null && ord.state.isActive) {
                    if (ord.side == OrderSide.BUY) out.add(ord)
                    i++
                } else {
                    ids.removeAt(i)
                }
            }
        }
        return out
    }

    fun getAllRestingOrders(): List<RestingOrder> {
        val out = ArrayList<RestingOrder>(8)
        for (ids in activeOrderIdsBySymbol.values) {
            var i = 0
            while (i < ids.size) {
                val ord = ordersByClientId[ids[i]]
                if (ord != null && ord.state.isActive) {
                    out.add(ord)
                    i++
                } else {
                    ids.removeAt(i)
                }
            }
        }
        return out
    }

    fun getActiveOrderForSymbolSide(symbol: String, side: OrderSide): RestingOrder? {
        val ids = activeOrderIdsBySymbol[symbol] ?: return null
        var i = 0
        while (i < ids.size) {
            val id = ids[i]
            val ord = ordersByClientId[id]
            if (ord == null || !ord.state.isActive) {
                ids.removeAt(i)
                continue
            }
            if (ord.side == side) return ord
            i++
        }
        return null
    }

    private fun getActiveOrdersForSymbol(symbol: String): List<RestingOrder> {
        val ids = activeOrderIdsBySymbol[symbol] ?: return emptyList()
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<RestingOrder>(2)
        var i = 0
        while (i < ids.size) {
            val id = ids[i]
            val ord = ordersByClientId[id]
            if (ord != null && ord.state.isActive) {
                out.add(ord)
                i++
            } else {
                ids.removeAt(i)
            }
        }
        return out
    }

    private fun hasActiveOrder(symbol: String): Boolean {
        val ids = activeOrderIdsBySymbol[symbol] ?: return false
        var i = 0
        while (i < ids.size) {
            val ord = ordersByClientId[ids[i]]
            if (ord != null && ord.state.isActive) return true
            ids.removeAt(i)
        }
        return false
    }

    private fun hasActiveBuyOrder(): Boolean {
        for (ids in activeOrderIdsBySymbol.values) {
            var i = 0
            while (i < ids.size) {
                val ord = ordersByClientId[ids[i]]
                if (ord != null && ord.state.isActive) {
                    if (ord.side == OrderSide.BUY) return true
                    i++
                } else {
                    ids.removeAt(i)
                }
            }
        }
        return false
    }

    private fun recomputeActiveOrderSymbolMask() {
        var mask = 0
        for ((sym, ids) in activeOrderIdsBySymbol) {
            if (ids.isEmpty()) continue
            val idx = SovereignConfig.symbolIndexOf(sym)
            if (idx < 0) continue
            for (k in 0 until ids.size) {
                val ord = ordersByClientId[ids[k]]
                if (ord != null && ord.state.isActive) {
                    mask = mask or (1 shl idx)
                    break
                }
            }
        }
        activeOrderSymbolMask = mask
    }

    private fun putOrder(order: RestingOrder) {
        ordersByClientId[order.clientOrderId] = order
        if (order.exchangeOrderId != null) {
            clientIdByExchangeId[order.exchangeOrderId] = order.clientOrderId
        }
        if (order.state.isTerminal) {
            activeOrderIdsBySymbol[order.symbol]?.remove(order.clientOrderId)
            if (order.exchangeOrderId != null) {
                clientIdByExchangeId.remove(order.exchangeOrderId)
            }
            pruneTerminalOrders()
        } else {
            var list = activeOrderIdsBySymbol[order.symbol]
            if (list == null) {
                list = ArrayList(4)
                activeOrderIdsBySymbol[order.symbol] = list
            }
            if (!list.contains(order.clientOrderId)) {
                list.add(order.clientOrderId)
            }
        }
        recomputeActiveOrderSymbolMask()
    }

    private fun pruneTerminalOrders() {
        if (ordersByClientId.size <= 500) return
        val iter = ordersByClientId.entries.iterator()
        while (iter.hasNext() && ordersByClientId.size > 350) {
            if (iter.next().value.state.isTerminal) iter.remove()
        }
    }

    fun updateOrderLeadBreachCount(symbol: String, nextCount: Int) {
        val buy = getActiveOrderForSymbolSide(symbol, OrderSide.BUY) ?: return
        val clean = max(0, nextCount)
        if (buy.leadBreachCount != clean) {
            putOrder(buy.copy(leadBreachCount = clean))
        }
    }

    fun getActiveSlotSymbolsCount(): Int {
        if (positions.isEmpty() && lockedOrderUsdt <= 0.0 && activeOrderIdsBySymbol.isEmpty()) return 0
        if (lockedOrderUsdt <= 0.0) return positions.size
        slotSymbolsScratch.clear()
        for (sym in positions.keys) slotSymbolsScratch.add(sym)
        for ((sym, ids) in activeOrderIdsBySymbol) {
            if (slotSymbolsScratch.contains(sym) || ids.isEmpty()) continue
            var i = 0
            while (i < ids.size) {
                val ord = ordersByClientId[ids[i]]
                if (ord != null && ord.state.isActive) {
                    if (ord.side == OrderSide.BUY) {
                        slotSymbolsScratch.add(sym)
                        break
                    }
                    i++
                } else {
                    ids.removeAt(i)
                }
            }
        }
        return slotSymbolsScratch.size
    }

    fun getOpenSlRiskUsdt(latestPrices: DoubleArray): Double {
        if (positions.isEmpty() && lockedOrderUsdt <= 0.0) return 0.0
        var risk = 0.0
        for (pos in positions.values) {
            val idx = SovereignConfig.symbolIndexOf(pos.symbol)
            val mark = if (idx >= 0 && latestPrices[idx] > 0.0) latestPrices[idx] else pos.avgEntryPrice
            risk += pos.quantity * mark * max(0.001, pos.slPctAtEntry)
        }
        for (ids in activeOrderIdsBySymbol.values) {
            for (id in ids) {
                val ord = ordersByClientId[id]
                if (ord != null && ord.state.isActive && ord.side == OrderSide.BUY) {
                    val rem = max(0.0, ord.amount - ord.filled)
                    if (rem > 0.0) risk += rem * ord.orderPrice * max(0.001, ord.slPct)
                }
            }
        }
        return risk
    }

    private fun computeQuickOpenExposure(latestPrices: DoubleArray): Double {
        var openExposure = 0.0
        for (pos in positions.values) {
            val idx = SovereignConfig.symbolIndexOf(pos.symbol)
            val mark = if (idx >= 0 && latestPrices[idx] > 0.0) latestPrices[idx] else pos.avgEntryPrice
            val freeQty = assetBalances[pos.symbol] ?: 0.0
            val lockedQty = lockedAssetBalances[pos.symbol] ?: 0.0
            openExposure += (freeQty + lockedQty) * mark
        }
        return openExposure
    }

    fun getHotAccountScalars(
        latestPrices: DoubleArray,
        out: HotAccountScalars,
        minNotionalUsdt: Double = 5.0,
        nowMs: Long = System.currentTimeMillis(),
        maxSlotsOverride: Int? = null,
    ) {
        var openExposure = 0.0
        var costBasis = 0.0
        if (positions.isNotEmpty()) {
            ensureFlatPositions()
            val pCount = flatPositions.size
            for (k in 0 until pCount) {
                val pos = flatPositions[k]
                val idx: Int
                val freeQty: Double
                val lockedQty: Double
                if (k < flatPosSymIdx.size) {
                    idx = flatPosSymIdx[k]
                    freeQty = flatFreeAsset[k]
                    lockedQty = flatLockedAsset[k]
                } else {
                    idx = SovereignConfig.symbolIndexOf(pos.symbol)
                    freeQty = assetBalances[pos.symbol] ?: 0.0
                    lockedQty = lockedAssetBalances[pos.symbol] ?: 0.0
                }
                val mark = if (idx >= 0 && latestPrices[idx] > 0.0) latestPrices[idx] else pos.avgEntryPrice
                openExposure += (freeQty + lockedQty) * mark
                costBasis += pos.totalCostUsdt
            }
        }

        var expectedBuyEscrow = 0.0
        if (lockedOrderUsdt > 0.0) {
            for (ids in activeOrderIdsBySymbol.values) {
                if (ids.isEmpty()) continue
                var i = 0
                while (i < ids.size) {
                    val ord = ordersByClientId[ids[i]]
                    if (ord == null || !ord.state.isActive) {
                        ids.removeAt(i)
                        continue
                    }
                    if (ord.side == OrderSide.BUY) {
                        expectedBuyEscrow += max(0.0, ord.amount - ord.filled) * ord.orderPrice
                    }
                    i++
                }
            }
        }

        val totalCash = freeUsdt + lockedOrderUsdt
        val totalEquityUsdt = totalCash + openExposure
        if (totalEquityUsdt.isFinite() && totalEquityUsdt > peakEquityUsdt) {
            peakEquityUsdt = totalEquityUsdt
            val equityDeltaRatio = if (lastPersistedPeakEquityUsdt > 0.0) {
                (totalEquityUsdt - lastPersistedPeakEquityUsdt) / lastPersistedPeakEquityUsdt
            } else 1.0
            if (nowMs - lastPeakPersistMs >= 5_000L || equityDeltaRatio >= 0.001) {
                enqueuePersist(nowMs)
            }
        }

        val unrealizedPnlUsdt = openExposure - costBasis
        val drawdownPct = if (peakEquityUsdt > 0.0) {
            max(0.0, ((peakEquityUsdt - totalEquityUsdt) / peakEquityUsdt) * 100.0)
        } else 0.0

        val bucketDiff = abs(totalCash + openExposure - totalEquityUsdt)
        val escrowDiff = abs(lockedOrderUsdt - expectedBuyEscrow)
        val ledgerDiff = abs(totalEquityUsdt - (initialCapitalUsdt + realizedPnlUsdt + unrealizedPnlUsdt))
        val conservationErr = max(bucketDiff, max(escrowDiff, ledgerDiff))

        out.freeUsdt = freeUsdt
        out.lockedOrderUsdt = lockedOrderUsdt
        out.openCryptoExposureUsdt = openExposure
        out.totalEquityUsdt = totalEquityUsdt
        out.unrealizedPnlUsdt = unrealizedPnlUsdt
        out.drawdownPct = drawdownPct
        out.peakEquityUsdt = peakEquityUsdt
        out.openPositionsCount = positions.size
        out.balanceConservationErrorUsdt = conservationErr
        out.accountingInvariantOk = conservationErr < 0.01
        out.activeSlotCount = when {
            positions.isEmpty() && lockedOrderUsdt <= 0.0 -> 0
            positions.size == 1 && lockedOrderUsdt <= 0.0 -> 1
            else -> getActiveSlotSymbolsCount()
        }
        out.maxSlots = if (maxSlotsOverride != null && maxSlotsOverride >= 1) {
            min(3, maxSlotsOverride)
        } else {
            KellyMath.computeDynamicSlotCount(totalEquityUsdt, minNotionalUsdt)
        }
    }

    fun getAccountMetrics(latestPrices: DoubleArray, nowMs: Long = System.currentTimeMillis()): AccountMetricsSnapshot {
        var openExposure = 0.0
        var costBasis = 0.0
        val freeAssetsMap = HashMap<String, Double>()
        val lockedAssetsMap = HashMap<String, Double>()

        for (pos in positions.values) {
            val idx = SovereignConfig.symbolIndexOf(pos.symbol)
            val mark = if (idx >= 0 && latestPrices[idx] > 0.0) latestPrices[idx] else pos.avgEntryPrice
            val fQty = assetBalances[pos.symbol] ?: 0.0
            val lQty = lockedAssetBalances[pos.symbol] ?: 0.0
            if (fQty > 0.0) freeAssetsMap[pos.symbol] = fQty
            if (lQty > 0.0) lockedAssetsMap[pos.symbol] = lQty
            openExposure += (fQty + lQty) * mark
            costBasis += pos.totalCostUsdt
        }

        var expectedBuyEscrow = 0.0
        var restingOrdersValue = 0.0
        for (ids in activeOrderIdsBySymbol.values) {
            if (ids.isEmpty()) continue
            var i = 0
            while (i < ids.size) {
                val ord = ordersByClientId[ids[i]]
                if (ord == null || !ord.state.isActive) {
                    ids.removeAt(i)
                    continue
                }
                val rem = max(0.0, ord.amount - ord.filled)
                if (ord.side == OrderSide.BUY) {
                    val escrow = rem * ord.orderPrice
                    expectedBuyEscrow += escrow
                    restingOrdersValue += escrow
                } else {
                    restingOrdersValue += rem * ord.orderPrice
                }
                i++
            }
        }

        val totalCash = freeUsdt + lockedOrderUsdt
        val totalEquity = totalCash + openExposure
        if (totalEquity > peakEquityUsdt) {
            peakEquityUsdt = totalEquity
            if (nowMs - lastPeakPersistMs >= 5_000L) enqueuePersist(nowMs)
        }
        val unrealized = openExposure - costBasis
        val ddPct = if (peakEquityUsdt > 0.0) max(0.0, ((peakEquityUsdt - totalEquity) / peakEquityUsdt) * 100.0) else 0.0
        val bucketDiff = abs(totalCash + openExposure - totalEquity)
        val escrowDiff = abs(lockedOrderUsdt - expectedBuyEscrow)
        val ledgerDiff = abs(totalEquity - (initialCapitalUsdt + realizedPnlUsdt + unrealized))
        val conservationError = max(bucketDiff, max(escrowDiff, ledgerDiff))

        return AccountMetricsSnapshot(
            usdtBalance = totalCash,
            freeUsdt = freeUsdt,
            lockedOrderUsdt = lockedOrderUsdt,
            restingOrdersValueUsdt = restingOrdersValue,
            assetBalances = freeAssetsMap,
            lockedAssetBalances = lockedAssetsMap,
            openCryptoExposureUsdt = openExposure,
            totalEquityUsdt = totalEquity,
            totalRealizedPnlUsdt = realizedPnlUsdt,
            unrealizedPnlUsdt = unrealized,
            peakEquityUsdt = peakEquityUsdt,
            drawdownPct = ddPct,
            openPositionsCount = positions.size,
            balanceConservationErrorUsdt = conservationError,
            accountingInvariantOk = conservationError < 0.01,
        )
    }

    fun placeMakerBuy(
        symbol: String,
        bestBid: Double,
        bestAsk: Double,
        notionalUsdt: Double,
        rules: SymbolRules,
        bookQtyAtOrderPrice: Double,
        nowMs: Long,
        reason: String,
        latestPrices: DoubleArray,
        initialVolRatePerSec: Double? = null,
        initialTradeSize: Double? = null,
        quoteTtlMs: Long = 3_500L,
        squeezePreArmed: Boolean = false,
        hBuy: Double = 0.0,
        hBuyCancelGate: Double = MakerConstants.HAZARD_PULL_THRESHOLD,
        slPct: Double = 0.0024,
        entryAtrBps: Double = 2.0,
        maxConcurrentSlots: Int? = null,
        exposureCapRatio: Double? = null,
        sigmaFastRatio: Double = 0.0004,
        isTopUp: Boolean = false,
        signalScore: Double = 0.0,
        initialCancelAheadRatePerSec: Double = 0.0,
        overrideNonce: Long? = null,
        liveBestBid: Double = bestBid,
        liveBestAsk: Double = bestAsk,
    ): RestingOrder? {
        rulesBySymbol[symbol] = rules
        val effBestBid = if (liveBestBid.isFinite() && liveBestBid > 0.0) liveBestBid else bestBid
        val effBestAsk = if (liveBestAsk.isFinite() && liveBestAsk > 0.0) liveBestAsk else bestAsk
        if (effBestBid.isFinite() && effBestBid > 0.0) lastBestBidBySymbol[symbol] = effBestBid
        if (effBestAsk.isFinite() && effBestAsk > 0.0) lastBestAskBySymbol[symbol] = effBestAsk
        if (hBuy.isFinite() && hBuy >= hBuyCancelGate) return null
        if (reconciling || circuitBreakerTriggered || isInCancelBackoff(symbol, nowMs)) {
            return null
        }
        val activeForSym = getActiveOrdersForSymbol(symbol)
        if (activeForSym.isNotEmpty()) {
            if (deferCancelConfirmation && activeForSym.all { it.state == OrderLifecycleState.PENDING_CANCEL }) {
                pendingReplaceByKey["$symbol:BUY"] = PendingReplaceIntent(
                    symbol = symbol,
                    side = OrderSide.BUY,
                    bestBid = bestBid,
                    bestAsk = bestAsk,
                    notionalUsdt = notionalUsdt,
                    rules = rules,
                    bookQtyAtOrderPrice = bookQtyAtOrderPrice,
                    reason = reason,
                    quoteTtlMs = quoteTtlMs,
                    squeezePreArmed = squeezePreArmed,
                    hBuy = hBuy,
                    hBuyCancelGate = hBuyCancelGate,
                    slPct = slPct,
                    entryAtrBps = entryAtrBps,
                    maxConcurrentSlots = maxConcurrentSlots,
                    exposureCapRatio = exposureCapRatio,
                    sigmaFastRatio = sigmaFastRatio,
                    isTopUp = isTopUp,
                    signalScore = signalScore,
                    initialCancelAheadRatePerSec = initialCancelAheadRatePerSec,
                    latestPricesRef = latestPrices,
                )
            }
            return null
        }

        val openExposure = computeQuickOpenExposure(latestPrices)
        val totalEquityUsdt = freeUsdt + lockedOrderUsdt + openExposure
        val effectiveMinNotional = if (totalEquityUsdt >= 25.0) max(5.0, rules.minNotional) else rules.minNotional
        val maxConcurrentPositions = maxConcurrentSlots?.coerceIn(1, 3)
            ?: KellyMath.computeDynamicSlotCount(totalEquityUsdt, effectiveMinNotional)
        val ergodicCap = KellyMath.computeErgodicExposureCapRatio(totalEquityUsdt)

        val existingPos = positions[symbol]
        if (existingPos != null) {
            val perSlotCap = (ergodicCap * totalEquityUsdt) / maxConcurrentPositions.toDouble()
            val floorNotional = when {
                maxConcurrentPositions >= 2 -> min(perSlotCap, max(effectiveMinNotional, if (totalEquityUsdt >= 50.0) 20.0 * (totalEquityUsdt / 100.0) else 5.50))
                totalEquityUsdt >= 50.0 -> max(effectiveMinNotional, 35.0 * (totalEquityUsdt / 100.0))
                totalEquityUsdt >= 10.0 -> 0.70 * ergodicCap * totalEquityUsdt
                else -> effectiveMinNotional
            }
            if (!isTopUp || existingPos.totalCostUsdt >= floorNotional - 1e-9) return null
        }

        val effCapRatio = if (exposureCapRatio != null && exposureCapRatio.isFinite()) {
            min(ergodicCap, max(0.25, exposureCapRatio))
        } else ergodicCap

        if (existingPos == null && getActiveSlotSymbolsCount() >= maxConcurrentPositions) return null

        val isTier1 = (symbol == SovereignConfig.TRADING_PAIRS[SovereignConfig.BTC_INDEX] ||
            symbol == SovereignConfig.TRADING_PAIRS[SovereignConfig.ETH_INDEX])
        val isLockedTier1 = isTier1 && bestAsk >= bestBid && abs(bestAsk - bestBid) <= 1e-12
        if (!bestBid.isFinite() || !bestAsk.isFinite() || bestBid <= 0.0 ||
            (!isLockedTier1 && bestAsk <= bestBid) || bestAsk < bestBid
        ) return null
        if (!notionalUsdt.isFinite() || notionalUsdt <= 0.0 || !rules.tickSize.isFinite() || rules.tickSize <= 0.0 || !rules.stepSize.isFinite() || rules.stepSize <= 0.0) {
            return null
        }
        // Invariant 3: Strict bestBid discipline (allowTickImprove = false; permits Tier-1 locked 0.00 bps)
        val orderPrice = MakerPricing.computeMakerBuyPrice(bestBid, bestAsk, rules.tickSize)
        if (!orderPrice.isFinite() || orderPrice <= 0.0 || (!isLockedTier1 && orderPrice >= bestAsk) || orderPrice > bestAsk) return null

        var amount = roundToStep(notionalUsdt / orderPrice, rules.stepSize)
        var actualNotional = amount * orderPrice
        if ((amount < rules.minAmount || actualNotional < effectiveMinNotional - 1e-9) &&
            notionalUsdt >= effectiveMinNotional - 1e-9
        ) {
            val step = if (rules.stepSize > 0.0) rules.stepSize else 0.000001
            val minUnits = kotlin.math.ceil((effectiveMinNotional / orderPrice) / step - 1e-9)
            val minStepAmt = max(rules.minAmount, roundToStep(minUnits * step + step * 1e-6, step))
            val minStepNotional = minStepAmt * orderPrice
            if (minStepNotional <= freeUsdt + 1e-9 && minStepNotional >= effectiveMinNotional - 1e-9) {
                amount = minStepAmt
                actualNotional = minStepNotional
            }
        }
        if (!amount.isFinite() || !actualNotional.isFinite() || amount < rules.minAmount || actualNotional < effectiveMinNotional - 1e-9 || actualNotional > freeUsdt + 1e-9) {
            return null
        }
        if (totalEquityUsdt >= 11.40 && openExposure + lockedOrderUsdt + actualNotional > effCapRatio * totalEquityUsdt + 1e-9) {
            return null
        }

        // Strict Balance Conservation: move escrow freeUsdt -> lockedOrderUsdt
        freeUsdt = max(0.0, freeUsdt - actualNotional)
        lockedOrderUsdt += actualNotional

        val clientOrderId = "mk-buy-${++orderSeq}-$nowMs"
        val nonce = if (overrideNonce != null && overrideNonce > 0L) {
            if (overrideNonce > orderNonceSeq) orderNonceSeq = overrideNonce
            overrideNonce
        } else {
            ++orderNonceSeq
        }
        val stateTickId = ++stateTickSeq
        val tracked = queueTracker.createOrder(
            orderId = clientOrderId,
            symbol = symbol,
            side = OrderSide.BUY,
            orderPrice = orderPrice,
            amount = amount,
            createdAtMs = nowMs,
            bookQtyAtPrice = bookQtyAtOrderPrice,
            initialVolRatePerSec = initialVolRatePerSec,
            initialTradeSize = initialTradeSize,
            initialCancelAheadRatePerSec = initialCancelAheadRatePerSec,
            quoteTtlMs = quoteTtlMs,
            reason = reason,
            sigmaFastRatio = sigmaFastRatio,
            currentBestPrice = effBestBid,
            tickSize = rules.tickSize,
        )

        val order = RestingOrder(
            tracked = tracked,
            clientOrderId = clientOrderId,
            state = if (paperTrading) OrderLifecycleState.OPEN else OrderLifecycleState.PENDING_NEW,
            leadBreachCount = 0,
            squeezePreArmed = squeezePreArmed,
            quoteTtlMs = quoteTtlMs,
            entryMode = EntryRegimeMode.CONTINUUM,
            slPct = if (slPct.isFinite() && slPct > 0.0) min(slPct, SovereignTelemetryConfig.MAX_STOP_LOSS_RATIO) else 0.0024,
            entryAtrBps = if (entryAtrBps.isFinite() && entryAtrBps > 0.0) entryAtrBps else 2.0,
            signalScore = if (signalScore.isFinite()) signalScore else 0.0,
            midPriceAtPlacement = 0.5 * (bestBid + bestAsk),
            nonce = nonce,
            stateTickId = stateTickId,
        )
        putOrder(order)
        totalOrdersPlaced++
        notifyOrderLifecycle(order, nowMs)

        val client = liveClient
        if (!paperTrading && client != null) {
            client.createPostOnlyLimitOrderAsync(
                symbol = symbol,
                side = OrderSide.BUY,
                amount = amount,
                price = orderPrice,
                clientOrderId = clientOrderId,
                onAccepted = { exchangeOrderId ->
                    val ts = nowMsFn()
                    val cur = ordersByClientId[clientOrderId] ?: return@createPostOnlyLimitOrderAsync
                    if (cur.nonce != nonce || cur.state.isTerminal) return@createPostOnlyLimitOrderAsync
                    if (cur.state == OrderLifecycleState.PENDING_CANCEL) {
                        val updatedPending = cur.copy(
                            exchangeOrderId = exchangeOrderId,
                            stateTickId = ++stateTickSeq,
                            cancelRequestedAtMs = cur.cancelRequestedAtMs ?: ts,
                        )
                        putOrder(updatedPending)
                        client.cancelOrderAsync(
                            exchangeOrderId,
                            cur.symbol,
                            onSuccess = {
                                val cNow = ordersByClientId[clientOrderId]
                                if (cNow != null && cNow.nonce == nonce) {
                                    confirmOrderCancelled(clientOrderId, nowMsFn(), "DEFERRED_PENDING_NEW_CANCEL", false, applyBackoff = false, isBenignRequote = true)
                                }
                            },
                            onError = {
                                onLiveCancelFailed(clientOrderId, nonce, nowMsFn())
                            },
                        )
                        return@createPostOnlyLimitOrderAsync
                    }
                    val nextState = if (cur.state == OrderLifecycleState.PENDING_NEW) OrderLifecycleState.OPEN else cur.state
                    val opened = cur.copy(exchangeOrderId = exchangeOrderId, state = nextState, stateTickId = ++stateTickSeq)
                    putOrder(opened)
                    notifyOrderLifecycle(opened, ts)
                },
                onRejected = { markOrderRejected(clientOrderId, nowMsFn(), expectedNonce = nonce) },
            )
        }
        return order
    }

    fun placeMakerSell(
        symbol: String,
        bestBid: Double,
        bestAsk: Double,
        rules: SymbolRules,
        bookQtyAtOrderPrice: Double,
        nowMs: Long,
        reason: String,
        explicitOrderPrice: Double? = null,
        microPrice: Double = bestAsk,
        quoteTtlMs: Long = 3_500L,
        exitUrgency: ExitUrgency? = null,
        exitStageElapsedMs: Long = 0L,
        breakevenLocked: Boolean? = null,
        minLockRatio: Double? = null,
        overrideNonce: Long? = null,
    ): RestingOrder? {
        rulesBySymbol[symbol] = rules
        if (bestBid.isFinite() && bestBid > 0.0) lastBestBidBySymbol[symbol] = bestBid
        if (bestAsk.isFinite() && bestAsk > 0.0) lastBestAskBySymbol[symbol] = bestAsk
        if (!bestBid.isFinite() || !bestAsk.isFinite() || bestBid <= 0.0 || bestAsk <= bestBid) return null
        val pos = positions[symbol] ?: return null
        if (!pos.quantity.isFinite() || pos.quantity <= 0.0) return null

        val existingSell = getActiveOrderForSymbolSide(symbol, OrderSide.SELL)
        if (existingSell != null) {
            if (existingSell.state == OrderLifecycleState.PENDING_CANCEL) {
                if (deferCancelConfirmation) {
                    pendingReplaceByKey["$symbol:SELL"] = PendingReplaceIntent(
                        symbol = symbol,
                        side = OrderSide.SELL,
                        bestBid = bestBid,
                        bestAsk = bestAsk,
                        notionalUsdt = 0.0,
                        rules = rules,
                        bookQtyAtOrderPrice = bookQtyAtOrderPrice,
                        reason = reason,
                        quoteTtlMs = quoteTtlMs,
                        explicitOrderPrice = explicitOrderPrice,
                        microPrice = microPrice,
                        exitUrgency = exitUrgency,
                        exitStageElapsedMs = exitStageElapsedMs,
                        breakevenLocked = breakevenLocked,
                        minLockRatio = minLockRatio,
                    )
                    return null
                }
                confirmOrderCancelled(
                    clientOrderId = existingSell.clientOrderId,
                    nowMs = nowMs,
                    reason = "EXIT_REPLACE_SETTLED",
                    isAdverse = false,
                    applyBackoff = false,
                    isBenignRequote = true,
                )
            } else {
                return existingSell
            }
        }

        val existingBuy = getActiveOrderForSymbolSide(symbol, OrderSide.BUY)
        if (existingBuy != null) {
            if (existingBuy.state != OrderLifecycleState.PENDING_CANCEL) {
                val pendingCancel = existingBuy.copy(
                    state = OrderLifecycleState.PENDING_CANCEL,
                    stateTickId = ++stateTickSeq,
                    cancelRequestedAtMs = nowMs,
                )
                putOrder(pendingCancel)
                notifyOrderLifecycle(pendingCancel, nowMs)
                if (!paperTrading) {
                    liveClient?.cancelOrderAsync(
                        existingBuy.exchangeOrderId ?: existingBuy.clientOrderId,
                        symbol,
                        onSuccess = {
                            val cur = ordersByClientId[existingBuy.clientOrderId]
                            if (cur != null && cur.nonce == existingBuy.nonce) {
                                confirmOrderCancelled(existingBuy.clientOrderId, nowMsFn(), "EXIT_REPLACES_BUY", false, applyBackoff = false)
                            }
                        },
                        onError = {
                            onLiveCancelFailed(existingBuy.clientOrderId, existingBuy.nonce, nowMsFn())
                        },
                    )
                }
            }
            if (deferCancelConfirmation) {
                pendingReplaceByKey["$symbol:SELL"] = PendingReplaceIntent(
                    symbol = symbol,
                    side = OrderSide.SELL,
                    bestBid = bestBid,
                    bestAsk = bestAsk,
                    notionalUsdt = 0.0,
                    rules = rules,
                    bookQtyAtOrderPrice = bookQtyAtOrderPrice,
                    reason = reason,
                    quoteTtlMs = quoteTtlMs,
                    explicitOrderPrice = explicitOrderPrice,
                    microPrice = microPrice,
                    exitUrgency = exitUrgency,
                    exitStageElapsedMs = exitStageElapsedMs,
                    breakevenLocked = breakevenLocked,
                    minLockRatio = minLockRatio,
                )
                return null
            }
            confirmOrderCancelled(existingBuy.clientOrderId, nowMs, "EXIT_REPLACES_BUY", false, applyBackoff = false)
        }

        val isDwarfRecycle = reason.contains("DWARF_PARTIAL_FAST_RECYCLE")
        val isOppRotate = reason.contains("OPPORTUNITY_COST_ROTATION")
        val hasMinRecycleFloor = isDwarfRecycle || isOppRotate
        val effectiveMinLockRatio = when {
            reason.contains("POST_BE_STAGNATION_HARVEST") -> max(0.0010, minLockRatio ?: pos.waveHighProfitFloorRatio ?: 0.0)
            hasMinRecycleFloor -> SpoofProofConstants.EXIT_FEE_GUARD_RATIO
            else -> minLockRatio ?: pos.waveHighProfitFloorRatio
        }
        val explicitSafe = if (explicitOrderPrice != null && explicitOrderPrice.isFinite() && explicitOrderPrice > bestBid + EPS) {
            max(
                roundToTick(explicitOrderPrice, rules.tickSize, TickRoundMode.CEIL),
                roundToTick(bestBid + rules.tickSize, rules.tickSize, TickRoundMode.CEIL),
            )
        } else 0.0

        val holdDurationMs = max(0L, nowMs - pos.openedAtMs)
        val orderPrice = if (explicitSafe > bestBid + EPS) {
            explicitSafe
        } else {
            MakerPricing.computeProactiveMakerSellPrice(
                bestBid = bestBid,
                bestAsk = bestAsk,
                tickSize = rules.tickSize,
                avgEntryPrice = pos.avgEntryPrice,
                breakevenLocked = breakevenLocked ?: pos.breakevenLocked,
                minLockRatio = effectiveMinLockRatio,
                fairPrice = microPrice,
                exitUrgency = exitUrgency,
                exitStageElapsedMs = exitStageElapsedMs,
                dwarfRecycle = hasMinRecycleFloor,
                holdDurationMs = holdDurationMs,
            )
        }
        if (!orderPrice.isFinite() || orderPrice <= bestBid) return null

        val freeAsset = assetBalances[symbol] ?: pos.quantity
        val amount = min(freeAsset, roundToStep(pos.quantity, rules.stepSize))
        if (amount <= 0.0 || isUnexecutableDust(symbol, pos.quantity, bestBid.takeIf { it > 0.0 } ?: pos.avgEntryPrice, rules)) {
            if (pos.totalCostUsdt > 0.0) realizedPnlUsdt -= pos.totalCostUsdt
            positions.remove(symbol)
            flatPosDirty = true
            assetBalances.remove(symbol)
            lockedAssetBalances.remove(symbol)
            enqueuePersist(nowMs)
            return null
        }

        // 50% Partial-Fill Live Guard: never submit an illegal < minNotional ($5) live SELL order to MEXC;
        // retain spot inventory for DWARF_TOPUP completion or CB liquidation instead of hitting exchange reject loops.
        val sellNotional = amount * orderPrice
        if (!paperTrading && (!sellNotional.isFinite() || sellNotional < rules.minNotional - 1e-9)) {
            return null
        }

        assetBalances[symbol] = max(0.0, freeAsset - amount)
        lockedAssetBalances[symbol] = (lockedAssetBalances[symbol] ?: 0.0) + amount
        flatPosDirty = true

        val clientOrderId = "mk-sell-${++orderSeq}-$nowMs"
        val nonce = if (overrideNonce != null && overrideNonce > 0L) {
            if (overrideNonce > orderNonceSeq) orderNonceSeq = overrideNonce
            overrideNonce
        } else {
            ++orderNonceSeq
        }
        val stateTickId = ++stateTickSeq
        val tracked = queueTracker.createOrder(
            orderId = clientOrderId,
            symbol = symbol,
            side = OrderSide.SELL,
            orderPrice = orderPrice,
            amount = amount,
            createdAtMs = nowMs,
            bookQtyAtPrice = bookQtyAtOrderPrice,
            quoteTtlMs = quoteTtlMs,
            reason = reason,
            isExitOrder = true,
            currentBestPrice = bestAsk,
            tickSize = rules.tickSize,
        )
        val order = RestingOrder(
            tracked = tracked,
            clientOrderId = clientOrderId,
            state = if (paperTrading) OrderLifecycleState.OPEN else OrderLifecycleState.PENDING_NEW,
            leadBreachCount = 0,
            quoteTtlMs = quoteTtlMs,
            midPriceAtPlacement = 0.5 * (bestBid + bestAsk),
            nonce = nonce,
            stateTickId = stateTickId,
        )
        putOrder(order)
        lastAskRepriceMsBySymbol[symbol] = nowMs
        totalOrdersPlaced++
        notifyOrderLifecycle(order, nowMs)

        val client = liveClient
        if (!paperTrading && client != null) {
            client.createPostOnlyLimitOrderAsync(
                symbol = symbol,
                side = OrderSide.SELL,
                amount = amount,
                price = orderPrice,
                clientOrderId = clientOrderId,
                onAccepted = { exchangeOrderId ->
                    val ts = nowMsFn()
                    val cur = ordersByClientId[clientOrderId] ?: return@createPostOnlyLimitOrderAsync
                    if (cur.nonce != nonce || cur.state.isTerminal) return@createPostOnlyLimitOrderAsync
                    if (cur.state == OrderLifecycleState.PENDING_CANCEL) {
                        val updatedPending = cur.copy(
                            exchangeOrderId = exchangeOrderId,
                            stateTickId = ++stateTickSeq,
                            cancelRequestedAtMs = cur.cancelRequestedAtMs ?: ts,
                        )
                        putOrder(updatedPending)
                        client.cancelOrderAsync(
                            exchangeOrderId,
                            cur.symbol,
                            onSuccess = {
                                val cNow = ordersByClientId[clientOrderId]
                                if (cNow != null && cNow.nonce == nonce) {
                                    confirmOrderCancelled(clientOrderId, nowMsFn(), "DEFERRED_PENDING_NEW_CANCEL", false, applyBackoff = false, isBenignRequote = true)
                                }
                            },
                            onError = {
                                onLiveCancelFailed(clientOrderId, nonce, nowMsFn())
                            },
                        )
                        return@createPostOnlyLimitOrderAsync
                    }
                    val nextState = if (cur.state == OrderLifecycleState.PENDING_NEW) OrderLifecycleState.OPEN else cur.state
                    val opened = cur.copy(exchangeOrderId = exchangeOrderId, state = nextState, stateTickId = ++stateTickSeq)
                    putOrder(opened)
                    notifyOrderLifecycle(opened, ts)
                },
                onRejected = { markOrderRejected(clientOrderId, nowMsFn(), expectedNonce = nonce) },
            )
        }
        return order
    }

    private fun releaseOrderRemainingEscrow(order: RestingOrder) {
        val remaining = max(0.0, order.amount - order.filled)
        if (order.side == OrderSide.BUY) {
            val releaseUsdt = min(lockedOrderUsdt, remaining * order.orderPrice)
            lockedOrderUsdt = max(0.0, lockedOrderUsdt - releaseUsdt)
            freeUsdt += releaseUsdt
        } else {
            val lockedQty = lockedAssetBalances[order.symbol] ?: 0.0
            val releaseQty = min(lockedQty, remaining)
            lockedAssetBalances[order.symbol] = max(0.0, lockedQty - releaseQty)
            assetBalances[order.symbol] = (assetBalances[order.symbol] ?: 0.0) + releaseQty
            flatPosDirty = true
        }
    }

    fun confirmOrderCancelled(
        clientOrderId: String,
        nowMs: Long = System.currentTimeMillis(),
        reason: String = "CANCEL_CONFIRMED",
        isAdverse: Boolean = false,
        applyBackoff: Boolean = true,
        isBenignRequote: Boolean = false,
        expectedNonce: Long? = null,
    ): RestingOrder? {
        val existing = ordersByClientId[clientOrderId] ?: return null
        if (expectedNonce != null && existing.nonce != expectedNonce) return null
        if (existing.state.isTerminal) return null

        releaseOrderRemainingEscrow(existing)
        val cancelled = existing.copy(
            state = OrderLifecycleState.CANCELLED,
            stateTickId = ++stateTickSeq,
            statusQueryInFlight = false,
        )
        putOrder(cancelled)
        notifyOrderLifecycle(cancelled, nowMs)

        if (lockedOrderUsdt > 0.0 && !hasActiveBuyOrder()) {
            freeUsdt += lockedOrderUsdt
            lockedOrderUsdt = 0.0
        }

        when {
            isBenignRequote -> totalBenignRequotes++
            isAdverse -> totalAdverseCancels++
            else -> totalStaleCancels++
        }

        val posAfter = positions[existing.symbol]
        if (posAfter != null) {
            if (isUnexecutableDust(existing.symbol, posAfter.quantity, posAfter.avgEntryPrice)) {
                if (posAfter.totalCostUsdt > 0.0) realizedPnlUsdt -= posAfter.totalCostUsdt
                positions.remove(existing.symbol)
                flatPosDirty = true
                assetBalances.remove(existing.symbol)
                lockedAssetBalances.remove(existing.symbol)
            }
        }

        val posAfterPartial = positions[existing.symbol]
        val isDwarfPartialPos = existing.side == OrderSide.BUY &&
            existing.filled > EPS &&
            posAfterPartial != null &&
            posAfterPartial.totalCostUsdt < 5.0 - 1e-6
        if (existing.side == OrderSide.BUY && applyBackoff && !isBenignRequote && !isDwarfPartialPos) {
            recordCancelBackoff(existing.symbol, nowMs)
        }

        enqueuePersist(nowMs)

        // Dispatch any queued PendingReplaceIntent waiting for this order's cancel confirmation
        val sellIntent = pendingReplaceByKey.remove("${existing.symbol}:SELL")
        if (sellIntent != null && !circuitBreakerTriggered && positions.containsKey(existing.symbol)) {
            placeMakerSell(
                symbol = sellIntent.symbol,
                bestBid = sellIntent.bestBid,
                bestAsk = sellIntent.bestAsk,
                rules = sellIntent.rules,
                bookQtyAtOrderPrice = sellIntent.bookQtyAtOrderPrice,
                nowMs = nowMs,
                reason = sellIntent.reason,
                explicitOrderPrice = sellIntent.explicitOrderPrice,
                microPrice = sellIntent.microPrice,
                quoteTtlMs = sellIntent.quoteTtlMs,
                exitUrgency = sellIntent.exitUrgency,
                exitStageElapsedMs = sellIntent.exitStageElapsedMs,
                breakevenLocked = sellIntent.breakevenLocked,
                minLockRatio = sellIntent.minLockRatio,
            )
        }
        val buyIntent = pendingReplaceByKey.remove("${existing.symbol}:BUY")
        if (buyIntent != null && sellIntent == null && !circuitBreakerTriggered && !hasActiveOrder(existing.symbol)) {
            val lp = buyIntent.latestPricesRef
            if (lp != null) {
                placeMakerBuy(
                    symbol = buyIntent.symbol,
                    bestBid = buyIntent.bestBid,
                    bestAsk = buyIntent.bestAsk,
                    notionalUsdt = buyIntent.notionalUsdt,
                    rules = buyIntent.rules,
                    bookQtyAtOrderPrice = buyIntent.bookQtyAtOrderPrice,
                    nowMs = nowMs,
                    reason = buyIntent.reason,
                    latestPrices = lp,
                    quoteTtlMs = buyIntent.quoteTtlMs,
                    squeezePreArmed = buyIntent.squeezePreArmed,
                    hBuy = buyIntent.hBuy,
                    hBuyCancelGate = buyIntent.hBuyCancelGate,
                    slPct = buyIntent.slPct,
                    entryAtrBps = buyIntent.entryAtrBps,
                    maxConcurrentSlots = buyIntent.maxConcurrentSlots,
                    exposureCapRatio = buyIntent.exposureCapRatio,
                    sigmaFastRatio = buyIntent.sigmaFastRatio,
                    isTopUp = buyIntent.isTopUp,
                    signalScore = buyIntent.signalScore,
                    initialCancelAheadRatePerSec = buyIntent.initialCancelAheadRatePerSec,
                )
            }
        }
        return cancelled
    }

    private fun markOrderRejected(
        clientOrderId: String,
        nowMs: Long = nowMsFn(),
        expectedNonce: Long? = null,
    ) {
        val existing = ordersByClientId[clientOrderId] ?: return
        if (expectedNonce != null && existing.nonce != expectedNonce) return
        if (existing.state.isTerminal) return
        releaseOrderRemainingEscrow(existing)
        val rejected = existing.copy(
            state = OrderLifecycleState.REJECTED,
            stateTickId = ++stateTickSeq,
            statusQueryInFlight = false,
        )
        putOrder(rejected)
        notifyOrderLifecycle(rejected, nowMs)
        enqueuePersist(nowMs)
    }

    fun onLiveCancelFailed(
        clientOrderId: String,
        expectedNonce: Long? = null,
        nowMs: Long = nowMsFn(),
    ) {
        val existing = ordersByClientId[clientOrderId] ?: return
        if (expectedNonce != null && existing.nonce != expectedNonce) return
        if (existing.state.isTerminal || existing.statusQueryInFlight || paperTrading) return
        val client = liveClient ?: return
        val queried = existing.copy(statusQueryInFlight = true, stateTickId = ++stateTickSeq)
        putOrder(queried)
        client.queryOrderStatusAsync(
            exchangeOrderIdOrClientId = existing.exchangeOrderId ?: existing.clientOrderId,
            symbol = existing.symbol,
            onResult = { status, filled, price ->
                onOrderStatusReconciled(existing.clientOrderId, existing.nonce, status, filled, price, nowMsFn())
            },
            onError = {
                val cur = ordersByClientId[clientOrderId]
                if (cur != null && cur.nonce == existing.nonce && !cur.state.isTerminal) {
                    putOrder(cur.copy(statusQueryInFlight = false))
                }
            },
        )
    }

    fun reconcileStalledCancels(nowMs: Long, stallThresholdMs: Long = 3_000L) {
        if (paperTrading) return
        val client = liveClient ?: return
        for (ids in activeOrderIdsBySymbol.values) {
            for (k in 0 until ids.size) {
                val id = ids[k]
                val ord = ordersByClientId[id] ?: continue
                if (ord.state == OrderLifecycleState.PENDING_CANCEL && !ord.statusQueryInFlight) {
                    val reqAt = ord.cancelRequestedAtMs ?: ord.createdAtMs
                    if (nowMs - reqAt >= stallThresholdMs) {
                        putOrder(ord.copy(statusQueryInFlight = true))
                        val exOrClientId = ord.exchangeOrderId ?: ord.clientOrderId
                        client.queryOrderStatusAsync(
                            exchangeOrderIdOrClientId = exOrClientId,
                            symbol = ord.symbol,
                            onResult = { status, filled, price ->
                                onOrderStatusReconciled(ord.clientOrderId, ord.nonce, status, filled, price, nowMsFn())
                            },
                            onError = {
                                val cur = ordersByClientId[ord.clientOrderId]
                                if (cur != null && cur.nonce == ord.nonce && !cur.state.isTerminal) {
                                    putOrder(cur.copy(statusQueryInFlight = false))
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    fun onOrderStatusReconciled(
        clientOrderId: String,
        expectedNonce: Long,
        status: String,
        filled: Double,
        price: Double,
        nowMs: Long = nowMsFn(),
    ): ExecutedTradeEvent? {
        val existing = ordersByClientId[clientOrderId] ?: return null
        if (existing.nonce != expectedNonce || existing.state.isTerminal) return null

        val clearedQuery = existing.copy(statusQueryInFlight = false, stateTickId = ++stateTickSeq)
        putOrder(clearedQuery)

        val upper = status.uppercase()
        var fillEvent: ExecutedTradeEvent? = null
        val safeFilled = if (filled.isFinite() && filled > 0.0) min(existing.amount, filled) else existing.filled
        val fillDelta = max(0.0, safeFilled - existing.filled)
        val execPrice = if (price.isFinite() && price > 0.0) price else existing.orderPrice
        if (fillDelta > EPS) {
            val isFilledNow = upper == "FILLED" || safeFilled >= existing.amount - EPS
            val updated = clearedQuery.copy(
                tracked = clearedQuery.tracked.copy(filled = safeFilled),
                state = if (isFilledNow) OrderLifecycleState.FILLED else OrderLifecycleState.PARTIALLY_FILLED,
            )
            putOrder(updated)
            fillEvent = applyFill(
                order = updated,
                fillQty = fillDelta,
                fillPrice = execPrice,
                feeUsdt = 0.0,
                orderType = ExecutedOrderType.LIMIT_MAKER,
                timestampMs = nowMs,
                atr1m = null,
                midPriceAtFill = execPrice,
            )
        }

        val currentAfterFill = ordersByClientId[clientOrderId] ?: return fillEvent
        if (currentAfterFill.state.isTerminal) return fillEvent

        when (upper) {
            "CANCELED", "CANCELLED", "EXPIRED" -> {
                confirmOrderCancelled(clientOrderId, nowMs, "RECONCILED_$upper", isAdverse = false, applyBackoff = false, expectedNonce = expectedNonce)
            }
            "REJECTED" -> {
                markOrderRejected(clientOrderId, nowMs, expectedNonce = expectedNonce)
            }
            "NEW", "PARTIALLY_FILLED" -> {
                if (currentAfterFill.state == OrderLifecycleState.PENDING_CANCEL && !paperTrading) {
                    val client = liveClient
                    val exOrClientId = currentAfterFill.exchangeOrderId ?: currentAfterFill.clientOrderId
                    val bumped = currentAfterFill.copy(cancelRequestedAtMs = nowMs)
                    putOrder(bumped)
                    client?.cancelOrderAsync(
                        exOrClientId,
                        bumped.symbol,
                        onSuccess = {
                            confirmOrderCancelled(clientOrderId, nowMsFn(), "RETRY_CANCEL_RECONCILED", false, applyBackoff = false, expectedNonce = expectedNonce)
                        },
                        onError = {},
                    )
                }
            }
        }
        return fillEvent
    }

    fun cancelRestingOrder(
        symbol: String,
        reason: String,
        isAdverse: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        forceImmediateLocal: Boolean = false,
        isBenignRequote: Boolean = false,
    ): RestingOrder? {
        val activeOrders = getActiveOrdersForSymbol(symbol)
        if (activeOrders.isEmpty()) return null

        var lastOrder: RestingOrder? = null
        val applyBackoff = !isBenignRequote &&
            reason != "OPERATOR_HALT" &&
            reason != "EXIT_REPLACES_BUY" &&
            reason != "PREEMPT_FOR_STRONGER_LEADER" &&
            reason != "DWARF_TOPUP_20S_EXPIRED" &&
            reason != "BUY_TTL_EXPIRED" &&
            reason != "UPWARD_RUNAWAY" &&
            reason != "WIFI_PROACTIVE_SHIELD" &&
            !reason.startsWith("Stale TTL:") &&
            !reason.startsWith("Runaway Up:")

        for (existing in activeOrders) {
            if (existing.state == OrderLifecycleState.PENDING_CANCEL && !forceImmediateLocal) {
                lastOrder = existing
                continue
            }
            val pendingCancel = existing.copy(
                state = OrderLifecycleState.PENDING_CANCEL,
                stateTickId = ++stateTickSeq,
                cancelRequestedAtMs = nowMs,
            )
            putOrder(pendingCancel)
            notifyOrderLifecycle(pendingCancel, nowMs)

            val client = liveClient
            if (!paperTrading && client != null) {
                val targetId = existing.exchangeOrderId ?: existing.clientOrderId
                client.cancelOrderAsync(
                    targetId,
                    symbol,
                    onSuccess = {
                        confirmOrderCancelled(existing.clientOrderId, nowMsFn(), reason, isAdverse, applyBackoff, isBenignRequote, expectedNonce = existing.nonce)
                    },
                    onError = {
                        onLiveCancelFailed(existing.clientOrderId, existing.nonce, nowMsFn())
                    },
                )
            }

            lastOrder = if (deferCancelConfirmation && !forceImmediateLocal) {
                pendingCancel
            } else {
                confirmOrderCancelled(existing.clientOrderId, nowMs, reason, isAdverse, applyBackoff, isBenignRequote) ?: pendingCancel
            }
        }
        return lastOrder
    }

    /**
     * Cancels strictly an active resting BUY order for [symbol] while leaving any active SELL
     * exit order completely untouched (used by the proactive Wi-Fi link shield).
     */
    fun cancelRestingBuyOrder(
        symbol: String,
        reason: String,
        isAdverse: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        forceImmediateLocal: Boolean = false,
        isBenignRequote: Boolean = false,
    ): RestingOrder? {
        val existing = getActiveOrderForSymbolSide(symbol, OrderSide.BUY) ?: return null
        if (existing.state == OrderLifecycleState.PENDING_CANCEL && !forceImmediateLocal) {
            return existing
        }
        val applyBackoff = !isBenignRequote &&
            reason != "OPERATOR_HALT" &&
            reason != "EXIT_REPLACES_BUY" &&
            reason != "PREEMPT_FOR_STRONGER_LEADER" &&
            reason != "DWARF_TOPUP_20S_EXPIRED" &&
            reason != "BUY_TTL_EXPIRED" &&
            reason != "UPWARD_RUNAWAY" &&
            reason != "WIFI_PROACTIVE_SHIELD" &&
            !reason.startsWith("Stale TTL:") &&
            !reason.startsWith("Runaway Up:")

        val pendingCancel = existing.copy(
            state = OrderLifecycleState.PENDING_CANCEL,
            stateTickId = ++stateTickSeq,
            cancelRequestedAtMs = nowMs,
        )
        putOrder(pendingCancel)
        notifyOrderLifecycle(pendingCancel, nowMs)

        val client = liveClient
        if (!paperTrading && client != null) {
            val targetId = existing.exchangeOrderId ?: existing.clientOrderId
            client.cancelOrderAsync(
                targetId,
                symbol,
                onSuccess = {
                    confirmOrderCancelled(existing.clientOrderId, nowMsFn(), reason, isAdverse, applyBackoff, isBenignRequote, expectedNonce = existing.nonce)
                },
                onError = {
                    onLiveCancelFailed(existing.clientOrderId, existing.nonce, nowMsFn())
                },
            )
        }

        return if (deferCancelConfirmation && !forceImmediateLocal) {
            pendingCancel
        } else {
            confirmOrderCancelled(existing.clientOrderId, nowMs, reason, isAdverse, applyBackoff, isBenignRequote) ?: pendingCancel
        }
    }

    fun cancelAllRestingOrders(reason: String, nowMs: Long = System.currentTimeMillis()): Int {
        pendingReplaceByKey.clear()
        var count = 0
        for (symbol in activeOrderIdsBySymbol.keys.toList()) {
            if (cancelRestingOrder(symbol, reason, false, nowMs, forceImmediateLocal = true) != null) {
                count++
            }
        }
        return count
    }

    fun onBookUpdate(
        symbol: String,
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        askPrices: DoubleArray,
        askQtys: DoubleArray,
        depthCount: Int,
        rules: SymbolRules,
        timestampMs: Long = System.currentTimeMillis(),
        quoteTtlMs: Long = 3_500L,
    ) {
        if (rulesBySymbol[symbol] !== rules) {
            rulesBySymbol[symbol] = rules
        }
        val bestBid = bidPrices[0]
        val bestAsk = askPrices[0]
        if (bestBid.isFinite() && bestBid > 0.0) lastBestBidBySymbol[symbol] = bestBid
        if (bestAsk.isFinite() && bestAsk > 0.0) lastBestAskBySymbol[symbol] = bestAsk
        val ids = activeOrderIdsBySymbol[symbol] ?: return
        if (ids.isEmpty() || depthCount <= 0) return
        val tol = max(1e-9, rules.tickSize * 0.25)
        val bidLimit = min(depthCount, min(bidPrices.size, bidQtys.size))
        val askLimit = min(depthCount, min(askPrices.size, askQtys.size))

        var i = 0
        while (i < ids.size) {
            val id = ids[i]
            val order = ordersByClientId[id]
            if (order == null || !order.state.isActive) {
                ids.removeAt(i)
                continue
            }
            if (order.state == OrderLifecycleState.PENDING_CANCEL) {
                i++
                continue
            }
            var levelFound = false
            var qtyAtPrice = 0.0
            var betterQtyAhead = 0.0
            if (order.side == OrderSide.BUY) {
                for (k in 0 until bidLimit) {
                    val px = bidPrices[k]
                    val q = max(0.0, bidQtys[k])
                    if (abs(px - order.orderPrice) <= tol) {
                        levelFound = true
                        qtyAtPrice = q
                    } else if (px > order.orderPrice + tol) {
                        betterQtyAhead += q
                    }
                }
            } else {
                for (k in 0 until askLimit) {
                    val px = askPrices[k]
                    val q = max(0.0, askQtys[k])
                    if (abs(px - order.orderPrice) <= tol) {
                        levelFound = true
                        qtyAtPrice = q
                    } else if (px < order.orderPrice - tol) {
                        betterQtyAhead += q
                    }
                }
            }
            val isAtBbo = if (order.side == OrderSide.BUY) {
                abs(order.orderPrice - bestBid) <= tol || order.orderPrice > bestBid
            } else {
                abs(order.orderPrice - bestAsk) <= tol || order.orderPrice < bestAsk
            }
            val ticksBehindTouch = if (!isAtBbo && rules.tickSize > 0.0) {
                val dist = if (order.side == OrderSide.BUY) bestBid - order.orderPrice else order.orderPrice - bestAsk
                if (dist > tol) max(1.0, dist / rules.tickSize) else 0.0
            } else {
                0.0
            }
            if (abs(qtyAtPrice - order.tracked.prevBookQtyAtPrice) <= 1e-12 &&
                betterQtyAhead <= 1e-12 &&
                isAtBbo &&
                order.tracked.pendingTradeVol <= 0.0 &&
                timestampMs - order.tracked.lastBookTsMs < 50L
            ) {
                i++
                continue
            }
            val tracked = queueTracker.onBookUpdate(
                order = order.tracked,
                bookQtyAtOrderPrice = qtyAtPrice,
                timestampMs = timestampMs,
                quoteTtlMs = quoteTtlMs,
                isAtBbo = isAtBbo,
                hasExactLevelInBook = levelFound,
                visibleQtyAheadOfOrder = betterQtyAhead,
                ticksBehindTouch = ticksBehindTouch,
            )
            putOrder(order.copy(tracked = tracked))
            i++
        }
    }

    fun onMexcTradePrint(
        symbol: String,
        tradePrice: Double,
        tradeAmount: Double,
        isBuyAggressor: Boolean,
        timestampMs: Long,
        rules: SymbolRules,
        atr1m: Double?,
        midPriceAtFill: Double,
        quoteTtlMs: Long = 3_500L,
    ): ExecutedTradeEvent? {
        rulesBySymbol[symbol] = rules
        if (!paperTrading) return null
        val order = getRestingOrder(symbol) ?: return null
        if (order.state == OrderLifecycleState.PENDING_CANCEL) return null

        val liveTouch = if (order.side == OrderSide.BUY) {
            lastBestBidBySymbol[symbol] ?: order.orderPrice
        } else {
            lastBestAskBySymbol[symbol] ?: order.orderPrice
        }
        val result = queueTracker.onTradeAtSymbol(
            order = order.tracked,
            tradePrice = tradePrice,
            tradeAmount = tradeAmount,
            isBuyAggressor = isBuyAggressor,
            timestampMs = timestampMs,
            tickSize = rules.tickSize,
            quoteTtlMs = quoteTtlMs,
            stepSize = rules.stepSize,
            currentBestPrice = liveTouch,
        )
        val remainingAfter = max(0.0, result.order.amount - result.order.filled)
        val isDustRemainder = result.fillQty > EPS &&
            remainingAfter > 0.0 &&
            (remainingAfter < max(EPS, rules.minAmount * 0.999) || remainingAfter * result.fillPrice < 0.25)

        val nextState = when {
            result.order.filled >= result.order.amount - EPS || isDustRemainder -> OrderLifecycleState.FILLED
            result.order.filled > EPS -> OrderLifecycleState.PARTIALLY_FILLED
            else -> order.state
        }
        val updatedOrder = order.copy(tracked = result.order, state = nextState)
        putOrder(updatedOrder)

        if (result.fillQty <= EPS) return null

        return applyFill(
            order = updatedOrder,
            fillQty = result.fillQty,
            fillPrice = result.fillPrice,
            feeUsdt = 0.0,
            orderType = ExecutedOrderType.LIMIT_MAKER,
            timestampMs = timestampMs,
            atr1m = atr1m,
            midPriceAtFill = midPriceAtFill,
        )
    }

    fun executeCollarLimitSell(
        symbol: String,
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        depthCount: Int,
        collarPrice: Double,
        spoofScore: Double,
        l2WallDwellMs: Long,
        timestampMs: Long,
        reason: String,
    ): ExecutedTradeEvent? {
        cancelRestingOrder(symbol, reason, false, timestampMs, forceImmediateLocal = true)
        val pos = positions[symbol] ?: return null
        if (pos.quantity <= 0.0) return null

        val walk = SpoofProofExit.simulateCollarLimitSell(
            bidPrices = bidPrices,
            bidQtys = bidQtys,
            depthCount = depthCount,
            exitQty = pos.quantity,
            collarPrice = collarPrice,
            spoofScore = spoofScore,
            l2WallDwellMs = l2WallDwellMs,
        )
        if (walk.filledQty <= 1e-8) {
            positions[symbol] = pos.copy(exitCollarCooldownUntilMs = timestampMs + 150L)
            return null
        }

        val actualSellQty = min(walk.filledQty, pos.quantity)
        val grossProceeds = actualSellQty * walk.avgFillPrice
        val feeUsdt = grossProceeds * SpoofProofConstants.EMERGENCY_TAKER_FEE_RATE
        val netProceeds = grossProceeds - feeUsdt
        val costBasis = pos.avgEntryPrice * actualSellQty
        val profitUsdt = netProceeds - costBasis
        val profitRatio = if (costBasis > 0.0) profitUsdt / costBasis else 0.0

        freeUsdt += netProceeds
        realizedPnlUsdt += profitUsdt
        tradeCount++

        val freeQty = assetBalances[symbol] ?: pos.quantity
        assetBalances[symbol] = max(0.0, freeQty - actualSellQty)

        val remainingQty = pos.quantity - actualSellQty
        val refPx = if (walk.avgFillPrice > 0.0) walk.avgFillPrice else pos.avgEntryPrice
        if (isUnexecutableDust(symbol, remainingQty, refPx)) {
            if (remainingQty > 0.0) {
                val dustCost = max(0.0, pos.totalCostUsdt - costBasis)
                if (dustCost > 0.0) realizedPnlUsdt -= dustCost
            }
            positions.remove(symbol)
            lastAskRepriceMsBySymbol.remove(symbol)
            flatPosDirty = true
            assetBalances.remove(symbol)
            lockedAssetBalances.remove(symbol)
            if (lockedOrderUsdt > 0.0 && !hasActiveBuyOrder()) {
                freeUsdt += lockedOrderUsdt
                lockedOrderUsdt = 0.0
            }
            if (SovereignConfig.symbolIndexOf(symbol) >= 0) {
                recordPostExitCooldown(symbol, timestampMs, profitRatio)
            }
        } else {
            positions[symbol] = pos.copy(
                quantity = remainingQty,
                totalCostUsdt = pos.avgEntryPrice * remainingQty,
                exitCollarCooldownUntilMs = timestampMs + 150L,
            )
            flatPosDirty = true
        }

        closedTrades.addLast(ClosedTradeStat(profitRatio, timestampMs))
        if (closedTrades.size > 200) closedTrades.removeFirst()
        closedTradesSnapshot = closedTrades.toList()
        updateProfitLockOnTradeClose(symbol, profitUsdt, profitRatio, timestampMs)
        enqueuePersist(timestampMs)

        if (!paperTrading) {
            liveClient?.createCollarIocSellAsync(symbol, actualSellQty, collarPrice)
        }

        return ExecutedTradeEvent(
            id = "tr-col-${++orderSeq}-$timestampMs",
            symbol = symbol,
            side = OrderSide.SELL,
            orderType = ExecutedOrderType.COLLAR_IOC,
            price = walk.avgFillPrice,
            amount = actualSellQty,
            valueUsdt = grossProceeds,
            feeUsdt = feeUsdt,
            profitUsdt = profitUsdt,
            profitRatio = profitRatio,
            profitPct = profitRatio * 100.0,
            timestampMs = timestampMs,
            reason = reason,
            entryAtrBps = pos.entryAtrBps,
            maxAdverseExcursionBps = pos.maxAdverseExcursionBps,
            slPct = pos.slPctAtEntry,
            orderComplete = true,
        )
    }

    fun executeEmergencyTakerSell(
        symbol: String,
        bidPrice: Double,
        timestampMs: Long,
        reason: String,
    ): ExecutedTradeEvent? {
        cancelRestingOrder(symbol, reason, false, timestampMs, forceImmediateLocal = true)
        val pos = positions[symbol] ?: return null
        if (pos.quantity <= 0.0 || !bidPrice.isFinite() || bidPrice <= 0.0) return null

        val proceeds = pos.quantity * bidPrice
        val feeUsdt = proceeds * SpoofProofConstants.EMERGENCY_TAKER_FEE_RATE
        val netProceeds = proceeds - feeUsdt
        val profitUsdt = netProceeds - pos.totalCostUsdt
        val profitRatio = if (pos.totalCostUsdt > 0.0) profitUsdt / pos.totalCostUsdt else 0.0

        freeUsdt += netProceeds
        realizedPnlUsdt += profitUsdt
        tradeCount++
        positions.remove(symbol)
        lastAskRepriceMsBySymbol.remove(symbol)
        flatPosDirty = true
        assetBalances.remove(symbol)
        lockedAssetBalances.remove(symbol)
        recordPostExitCooldown(symbol, timestampMs, profitRatio)
        closedTrades.addLast(ClosedTradeStat(profitRatio, timestampMs))
        if (closedTrades.size > 200) closedTrades.removeFirst()
        closedTradesSnapshot = closedTrades.toList()
        updateProfitLockOnTradeClose(symbol, profitUsdt, profitRatio, timestampMs)
        enqueuePersist(timestampMs)

        return ExecutedTradeEvent(
            id = "tr-em-${++orderSeq}-$timestampMs",
            symbol = symbol,
            side = OrderSide.SELL,
            orderType = ExecutedOrderType.EMERGENCY_TAKER,
            price = bidPrice,
            amount = pos.quantity,
            valueUsdt = proceeds,
            feeUsdt = feeUsdt,
            profitUsdt = profitUsdt,
            profitRatio = profitRatio,
            profitPct = profitRatio * 100.0,
            timestampMs = timestampMs,
            reason = reason,
            entryAtrBps = pos.entryAtrBps,
            maxAdverseExcursionBps = pos.maxAdverseExcursionBps,
            slPct = pos.slPctAtEntry,
            orderComplete = true,
        )
    }

    fun triggerCircuitBreaker(
        latestPrices: DoubleArray,
        nowMs: Long,
        reason: String,
    ): List<ExecutedTradeEvent> {
        circuitBreakerTriggered = true
        cancelAllRestingOrders(reason, nowMs)
        val events = ArrayList<ExecutedTradeEvent>()
        for ((symbol, pos) in positions.entries.toList()) {
            val idx = SovereignConfig.symbolIndexOf(symbol)
            val price = if (idx >= 0 && latestPrices[idx] > 0.0) latestPrices[idx] else pos.avgEntryPrice
            executeEmergencyTakerSell(symbol, price, nowMs, reason)?.let { events.add(it) }
        }
        enqueuePersist(nowMs)
        return events
    }

    fun resetCircuitBreaker(latestPrices: DoubleArray, nowMs: Long = System.currentTimeMillis()) {
        val metrics = getAccountMetrics(latestPrices, nowMs)
        circuitBreakerTriggered = false
        peakEquityUsdt = if (metrics.totalEquityUsdt > 0.0) metrics.totalEquityUsdt else getUsdtBalance()
        enqueuePersist(nowMs)
    }

    private fun applyFill(
        order: RestingOrder,
        fillQty: Double,
        fillPrice: Double,
        feeUsdt: Double,
        orderType: ExecutedOrderType,
        timestampMs: Long,
        atr1m: Double?,
        midPriceAtFill: Double,
    ): ExecutedTradeEvent? {
        if (!fillQty.isFinite() || fillQty <= EPS || !fillPrice.isFinite() || fillPrice <= 0.0 || !feeUsdt.isFinite() || feeUsdt < 0.0) {
            return null
        }
        val valueUsdt = fillQty * fillPrice
        val baseAsset = order.symbol.substringBefore('/')

        if (order.side == OrderSide.BUY) {
            val usedEscrow = fillQty * order.orderPrice
            lockedOrderUsdt = max(0.0, lockedOrderUsdt - usedEscrow)

            val totalCost = valueUsdt + feeUsdt
            val existing = positions[order.symbol]
            val slPctAtEntry = if (order.slPct.isFinite() && order.slPct > 0.0) {
                order.slPct
            } else {
                val rawAtrSl = if (atr1m != null && atr1m.isFinite() && atr1m > 0.0 && fillPrice > 0.0) {
                    0.85 * (atr1m / fillPrice)
                } else 0.0024
                rawAtrSl.coerceIn(0.0020, 0.0028)
            }
            val entryAtrBps = if (order.entryAtrBps.isFinite() && order.entryAtrBps > 0.0) {
                order.entryAtrBps
            } else if (atr1m != null && atr1m.isFinite() && atr1m > 0.0 && fillPrice > 0.0) {
                (atr1m / fillPrice) * 1e4
            } else {
                (slPctAtEntry * 1e4) / 0.85
            }

            if (existing != null) {
                val newQty = existing.quantity + fillQty
                val newCost = existing.totalCostUsdt + totalCost
                positions[order.symbol] = existing.copy(
                    quantity = newQty,
                    avgEntryPrice = if (newQty > EPS) newCost / newQty else fillPrice,
                    totalCostUsdt = newCost,
                    highestPrice = max(existing.highestPrice, fillPrice),
                    entryAtrBps = existing.entryAtrBps ?: entryAtrBps,
                    lastTrancheEntryPrice = fillPrice,
                    slBreachStartedAtMs = null,
                    exitStageStartedAtMs = null,
                )
                flatPosDirty = true
            } else {
                positions[order.symbol] = ExitPositionState(
                    symbol = order.symbol,
                    baseAsset = baseAsset,
                    quantity = fillQty,
                    avgEntryPrice = totalCost / fillQty,
                    totalCostUsdt = totalCost,
                    openedAtMs = timestampMs,
                    highestPrice = fillPrice,
                    breakevenLocked = false,
                    slPctAtEntry = slPctAtEntry,
                    entryAtrBps = entryAtrBps,
                    maxAdverseExcursionBps = 0.0,
                    entryMode = order.entryMode,
                    pyramidCount = 0,
                    trancheCount = 1,
                    lastTrancheEntryPrice = fillPrice,
                )
                flatPosDirty = true
            }

            assetBalances[order.symbol] = (assetBalances[order.symbol] ?: 0.0) + fillQty
            resetCancelBackoff(order.symbol)

            val isOrderComplete = order.state == OrderLifecycleState.FILLED || order.filled >= order.amount - EPS
            if (isOrderComplete) {
                val leftoverEscrow = max(0.0, (order.amount - order.filled) * order.orderPrice)
                if (leftoverEscrow > 0.0) {
                    lockedOrderUsdt = max(0.0, lockedOrderUsdt - leftoverEscrow)
                    freeUsdt += leftoverEscrow
                }
                val filledOrder = order.copy(state = OrderLifecycleState.FILLED, stateTickId = ++stateTickSeq)
                putOrder(filledOrder)
                notifyOrderLifecycle(filledOrder, timestampMs)
                if (lockedOrderUsdt > 0.0 && lockedOrderUsdt < 1e-10 && !hasActiveBuyOrder()) {
                    freeUsdt += lockedOrderUsdt
                    lockedOrderUsdt = 0.0
                }
                totalFilledOrders++
                tradeCount++
            } else {
                val partialOrder = order.copy(state = OrderLifecycleState.PARTIALLY_FILLED, stateTickId = ++stateTickSeq)
                putOrder(partialOrder)
                notifyOrderLifecycle(partialOrder, timestampMs)
            }

            val refMid = if (order.midPriceAtPlacement > 0.0) order.midPriceAtPlacement else midPriceAtFill
            val slippageBps = if (refMid > 0.0) ((fillPrice - refMid) / refMid) * 1e4 else 0.0
            if (slippageBps.isFinite()) totalSlippageBpsSum += slippageBps
            enqueuePersist(timestampMs)

            return ExecutedTradeEvent(
                id = "tr-${++orderSeq}-$timestampMs",
                symbol = order.symbol,
                side = OrderSide.BUY,
                orderType = orderType,
                price = fillPrice,
                amount = fillQty,
                valueUsdt = valueUsdt,
                feeUsdt = feeUsdt,
                profitUsdt = 0.0,
                profitRatio = 0.0,
                profitPct = 0.0,
                timestampMs = timestampMs,
                reason = order.reason,
                slPct = slPctAtEntry,
                orderComplete = isOrderComplete,
            )
        }

        // SELL fill
        val existing = positions[order.symbol]
        if (existing == null || existing.quantity <= EPS) {
            putOrder(order.copy(state = OrderLifecycleState.FILLED))
            return null
        }

        val actualSellQty = min(fillQty, existing.quantity)
        val grossProceeds = actualSellQty * fillPrice
        val netProceeds = grossProceeds - feeUsdt
        val costBasis = existing.avgEntryPrice * actualSellQty
        val profitUsdt = netProceeds - costBasis
        val profitRatio = if (costBasis > 0.0) profitUsdt / costBasis else 0.0

        val lockedQty = lockedAssetBalances[order.symbol] ?: 0.0
        val deductLocked = min(lockedQty, actualSellQty)
        lockedAssetBalances[order.symbol] = max(0.0, lockedQty - deductLocked)
        val remDeduct = actualSellQty - deductLocked
        if (remDeduct > 0.0) {
            val freeQty = assetBalances[order.symbol] ?: 0.0
            assetBalances[order.symbol] = max(0.0, freeQty - remDeduct)
        }

        freeUsdt += netProceeds
        realizedPnlUsdt += profitUsdt

        val remainingQty = existing.quantity - actualSellQty
        var isSellOrderComplete = order.state == OrderLifecycleState.FILLED || order.filled >= order.amount - EPS
        val refPx = if (fillPrice > 0.0) fillPrice else existing.avgEntryPrice
        val isDustOrUnsupported = isUnexecutableDust(order.symbol, remainingQty, refPx)

        if (isDustOrUnsupported) {
            if (remainingQty > 0.0) {
                val dustCost = max(0.0, existing.totalCostUsdt - costBasis)
                if (dustCost > 0.0) realizedPnlUsdt -= dustCost
            }
            positions.remove(order.symbol)
            lastAskRepriceMsBySymbol.remove(order.symbol)
            flatPosDirty = true
            assetBalances.remove(order.symbol)
            lockedAssetBalances.remove(order.symbol)
            if (lockedOrderUsdt > 0.0 && !hasActiveBuyOrder()) {
                freeUsdt += lockedOrderUsdt
                lockedOrderUsdt = 0.0
            }
            if (SovereignConfig.symbolIndexOf(order.symbol) >= 0) {
                recordPostExitCooldown(order.symbol, timestampMs, profitRatio)
            }
            val filledOrder = order.copy(state = OrderLifecycleState.FILLED, stateTickId = ++stateTickSeq)
            putOrder(filledOrder)
            notifyOrderLifecycle(filledOrder, timestampMs)
            totalFilledOrders++
            isSellOrderComplete = true
        } else {
            positions[order.symbol] = existing.copy(
                quantity = remainingQty,
                totalCostUsdt = existing.avgEntryPrice * remainingQty,
            )
            flatPosDirty = true
            if (isSellOrderComplete) {
                val leftoverLocked = lockedAssetBalances[order.symbol] ?: 0.0
                if (leftoverLocked > 0.0) {
                    lockedAssetBalances[order.symbol] = 0.0
                    assetBalances[order.symbol] = (assetBalances[order.symbol] ?: 0.0) + leftoverLocked
                }
                val filledOrder = order.copy(state = OrderLifecycleState.FILLED, stateTickId = ++stateTickSeq)
                putOrder(filledOrder)
                notifyOrderLifecycle(filledOrder, timestampMs)
                totalFilledOrders++
            } else {
                val partialOrder = order.copy(state = OrderLifecycleState.PARTIALLY_FILLED, stateTickId = ++stateTickSeq)
                putOrder(partialOrder)
                notifyOrderLifecycle(partialOrder, timestampMs)
            }
        }

        val sellRefMid = if (order.midPriceAtPlacement > 0.0) order.midPriceAtPlacement else midPriceAtFill
        if (sellRefMid > 0.0 && fillPrice > 0.0) {
            totalSlippageBpsSum += ((sellRefMid - fillPrice) / sellRefMid) * 1e4
        }
        if (isSellOrderComplete) {
            tradeCount++
            closedTrades.addLast(ClosedTradeStat(profitRatio, timestampMs))
            if (closedTrades.size > 200) closedTrades.removeFirst()
            closedTradesSnapshot = closedTrades.toList()
            updateProfitLockOnTradeClose(order.symbol, profitUsdt, profitRatio, timestampMs)
        }
        enqueuePersist(timestampMs)

        return ExecutedTradeEvent(
            id = "tr-${++orderSeq}-$timestampMs",
            symbol = order.symbol,
            side = OrderSide.SELL,
            orderType = orderType,
            price = fillPrice,
            amount = actualSellQty,
            valueUsdt = grossProceeds,
            feeUsdt = feeUsdt,
            profitUsdt = profitUsdt,
            profitRatio = profitRatio,
            profitPct = profitRatio * 100.0,
            timestampMs = timestampMs,
            reason = order.reason,
            entryAtrBps = existing.entryAtrBps,
            maxAdverseExcursionBps = existing.maxAdverseExcursionBps,
            slPct = existing.slPctAtEntry,
            orderComplete = isSellOrderComplete,
        )
    }

    fun hydrateProfitLockState(lock: ProfitLockState) {
        if (lock.realizedEquityHwmUsdt.isFinite() && lock.realizedEquityHwmUsdt > 0.0) {
            realizedEquityHwmUsdt = max(realizedEquityHwmUsdt, max(initialCapitalUsdt, lock.realizedEquityHwmUsdt))
        }
        if (lock.lockedProfitFloorUsdt.isFinite() && lock.lockedProfitFloorUsdt > 0.0) {
            lockedProfitFloorUsdt = max(lockedProfitFloorUsdt, lock.lockedProfitFloorUsdt)
        }
        if (lock.consecutiveLossStreak >= 0) {
            consecutiveLossStreak = lock.consecutiveLossStreak
        }
        if (lock.lastLossAtMs >= 0L) {
            lastLossAtMs = lock.lastLossAtMs
        }
        refreshProfitFloor()
    }

    fun exportPostExitCooldowns(nowMs: Long = System.currentTimeMillis()): Map<String, PostExitCooldownRecord> {
        val out = LinkedHashMap<String, PostExitCooldownRecord>()
        for (i in 0 until SovereignConfig.PAIR_COUNT) {
            val closedAt = postExitClosedAtMs[i]
            if (closedAt <= 0L) continue
            val ratio = postExitPnlRatio[i]
            val duration = MakerConstants.getPostExitCooldownDurationMs(ratio)
            if (closedAt + duration > nowMs) {
                out[SovereignConfig.TRADING_PAIRS[i]] = PostExitCooldownRecord(closedAt, ratio)
            } else {
                postExitClosedAtMs[i] = 0L
                postExitPnlRatio[i] = 0.0
            }
        }
        return out
    }

    fun hydratePostExitCooldowns(records: Map<String, PostExitCooldownRecord>, nowMs: Long = System.currentTimeMillis()) {
        postExitClosedAtMs.fill(0L)
        postExitPnlRatio.fill(0.0)
        for ((sym, rec) in records) {
            val idx = SovereignConfig.symbolIndexOf(sym)
            if (idx !in postExitClosedAtMs.indices) continue
            val duration = MakerConstants.getPostExitCooldownDurationMs(rec.pnlRatio)
            if (rec.closedAtMs + duration > nowMs) {
                postExitClosedAtMs[idx] = rec.closedAtMs
                postExitPnlRatio[idx] = if (rec.pnlRatio.isFinite()) rec.pnlRatio else 0.0
            }
        }
    }

    fun handlePrivateOrder(
        event: PrivateOrderEvent,
        atr1m: Double?,
        midPriceAtFill: Double,
    ): ExecutedTradeEvent? {
        val clientId = clientIdByExchangeId[event.orderId] ?: event.orderId
        val existing = ordersByClientId[clientId] ?: return null
        if (existing.state.isTerminal) return null

        val statusUpper = event.status.uppercase()
        if (statusUpper == "CANCELED" || statusUpper == "CANCELLED" || statusUpper == "EXPIRED") {
            confirmOrderCancelled(existing.clientOrderId, event.timestampMs, "EXCHANGE_$statusUpper", isAdverse = false, applyBackoff = false, expectedNonce = existing.nonce)
            return null
        }
        if (statusUpper == "REJECTED") {
            markOrderRejected(existing.clientOrderId, event.timestampMs, expectedNonce = existing.nonce)
            return null
        }

        val deltaFilled = max(0.0, event.filled - existing.filled)
        if (deltaFilled <= EPS) {
            if (existing.state == OrderLifecycleState.PENDING_NEW && statusUpper == "NEW") {
                val opened = existing.copy(exchangeOrderId = event.orderId, state = OrderLifecycleState.OPEN, stateTickId = ++stateTickSeq)
                putOrder(opened)
                notifyOrderLifecycle(opened, event.timestampMs)
            }
            return null
        }

        val updatedTracked = existing.tracked.copy(filled = event.filled)
        val isFilled = statusUpper == "FILLED" || event.filled >= existing.amount - EPS
        val updated = existing.copy(
            tracked = updatedTracked,
            exchangeOrderId = event.orderId,
            state = if (isFilled) OrderLifecycleState.FILLED else OrderLifecycleState.PARTIALLY_FILLED,
        )
        putOrder(updated)
        return applyFill(
            order = updated,
            fillQty = deltaFilled,
            fillPrice = if (event.price > 0.0) event.price else existing.orderPrice,
            feeUsdt = 0.0,
            orderType = ExecutedOrderType.LIMIT_MAKER,
            timestampMs = event.timestampMs,
            atr1m = atr1m,
            midPriceAtFill = midPriceAtFill,
        )
    }

    fun handlePrivateTrade(
        event: PrivateMyTradeEvent,
        atr1m: Double?,
        midPriceAtFill: Double,
    ): ExecutedTradeEvent? {
        val clientId = event.orderId?.let { clientIdByExchangeId[it] ?: it }
        val existing = if (clientId != null) ordersByClientId[clientId] else getActiveOrderForSymbolSide(event.symbol, event.side)
        if (existing == null || existing.state.isTerminal || event.amount <= EPS) return null

        val nextFilled = min(existing.amount, existing.filled + event.amount)
        val fillDelta = max(0.0, nextFilled - existing.filled)
        if (fillDelta <= EPS) return null

        val isFilled = nextFilled >= existing.amount - EPS
        val updated = existing.copy(
            tracked = existing.tracked.copy(filled = nextFilled),
            state = if (isFilled) OrderLifecycleState.FILLED else OrderLifecycleState.PARTIALLY_FILLED,
        )
        putOrder(updated)
        return applyFill(
            order = updated,
            fillQty = fillDelta,
            fillPrice = event.price,
            feeUsdt = event.feeCost,
            orderType = ExecutedOrderType.LIMIT_MAKER,
            timestampMs = event.timestampMs,
            atr1m = atr1m,
            midPriceAtFill = midPriceAtFill,
        )
    }

    fun findBookQtyAtPrice(
        prices: DoubleArray,
        qtys: DoubleArray,
        depthCount: Int,
        targetPrice: Double,
        tickSize: Double,
    ): Double {
        val tol = max(1e-9, tickSize * 0.25)
        val limit = min(depthCount, min(prices.size, qtys.size))
        for (i in 0 until limit) {
            if (abs(prices[i] - targetPrice) <= tol) return qtys[i]
        }
        return 0.0
    }
}
