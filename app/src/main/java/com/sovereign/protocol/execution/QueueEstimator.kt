package com.sovereign.protocol.execution

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.MathUtils.EPS
import com.sovereign.protocol.core.MathUtils.SQRT2
import com.sovereign.protocol.core.MathUtils.computeTickSizeBps
import com.sovereign.protocol.core.MathUtils.erfcApprox
import com.sovereign.protocol.core.MathUtils.roundToStep
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Sovereign Protocol — O(1) Queue Position & Fill Probability Estimator.
 * 1:1 port of src/execution/queue-estimator.ts:
 * - Zero-allocation SymbolAggressorFlowBank across N = 10 pairs
 * - 0.65 front-queue conservation partition
 * - Compound-Poisson / Drifted-Brownian First-Passage Fill Probability P_fill
 * - Pre-Entry Queue Gate (enforcing bestBid resting discipline, tickSizeBps <= 9.0)
 * - Resting Re-Quote Guard
 */
object QueueEstimatorConstants {
    const val FRONT_QUEUE_CONSERVATION: Double = 0.65
    const val MAX_TICK_SIZE_BPS: Double = 9.0
    const val AGGRESSOR_DECAY_TAU_SEC: Double = 6.0
}

enum class OrderSide { BUY, SELL }

data class QueueTrackedOrder(
    val orderId: String,
    val symbol: String,
    val side: OrderSide,
    val orderPrice: Double,
    val amount: Double,
    val filled: Double,
    val createdAtMs: Long,
    val qAhead: Double,
    val qBehind: Double,
    val pendingTradeVol: Double,
    val prevBookQtyAtPrice: Double,
    val initialBookQtyAtPrice: Double,
    val ewmaAggressorRate: Double,
    val ewmaTradeSize: Double,
    val ewmaCancelAheadRate: Double,
    val lastTradeTsMs: Long,
    val lastBookTsMs: Long,
    val expectedFillTimeMs: Double,
    val fillProbability: Double,
    val reason: String,
    val isExitOrder: Boolean = false,
    val isDeepLadderRung: Boolean = false,
    val sigmaFastRatio: Double = 0.0004,
)

data class PreEntryQueueGateResult(
    val approved: Boolean,
    val orderPrice: Double,
    val initialQAhead: Double,
    val fillProbability: Double,
    val expectedTimeToFillSec: Double,
    val tickImproved: Boolean,
    val reason: String? = null,
)

data class RequoteDecision(
    val shouldRequote: Boolean,
    val fillProbability: Double,
    val reason: String? = null,
)

data class QueueTradeUpdate(
    val order: QueueTrackedOrder,
    val fillQty: Double,
    val fillPrice: Double,
)

object QueueEstimatorMath {
    fun computeBarrierTouchProb(
        midPrice: Double,
        orderPrice: Double,
        sigmaFastRatio: Double,
        tauRemSec: Double,
    ): Double {
        if (!midPrice.isFinite() || midPrice <= 0.0 || !orderPrice.isFinite() || orderPrice <= 0.0) {
            return 0.0
        }
        val d = max(0.0, (midPrice - orderPrice) / midPrice)
        if (d <= EPS) return 1.0
        val sigmaSafe = max(1e-4, if (sigmaFastRatio.isFinite()) sigmaFastRatio else 0.0004)
        val tauSafe = max(0.05, if (tauRemSec.isFinite()) tauRemSec else 0.05)
        val arg = d / (SQRT2 * sigmaSafe * sqrt(tauSafe))
        return erfcApprox(arg).coerceIn(0.0, 1.0)
    }

    fun computeFillProbability(
        qAhead: Double,
        ewmaAggressorRate: Double,
        ewmaCancelAheadRate: Double,
        ewmaTradeSize: Double,
        tauRemSec: Double,
        isAtBbo: Boolean,
        leadMomentumRate: Double = 0.0,
        ticksBehindTouch: Double = 0.0,
    ): Double {
        if (!isAtBbo) {
            if (!ticksBehindTouch.isFinite() || ticksBehindTouch <= 0.0) return 0.0
            val qAOff = max(0.0, qAhead)
            val qTradeSafe = max(1e-9, ewmaTradeSize)
            return (exp(-0.85 * ticksBehindTouch) * exp(-qAOff / qTradeSafe)).coerceIn(0.0, 0.35)
        }
        val qA = max(0.0, qAhead)
        if (qA <= EPS) return 1.0
        val tauRem = max(0.05, tauRemSec)
        val muDrain = max(0.0, ewmaAggressorRate) +
            0.65 * max(0.0, ewmaCancelAheadRate) +
            max(0.0, leadMomentumRate)
        if (muDrain <= EPS) return 0.0
        val meanDrain = muDrain * tauRem
        val qTrade = max(1e-8, ewmaTradeSize)
        val sigma = sqrt(qTrade * muDrain * tauRem + EPS)
        val zFill = (meanDrain - qA) / sigma
        val exponent = (-1.702 * zFill).coerceIn(-40.0, 40.0)
        return 1.0 / (1.0 + exp(exponent))
    }

    fun evaluatePreEntryQueueGate(
        bestBid: Double,
        bestAsk: Double,
        microPrice: Double,
        tickSize: Double,
        bookQtyAtBestBid: Double,
        ewmaAggressorRate: Double,
        ewmaCancelAheadRate: Double,
        ewmaTradeSize: Double,
        quoteTtlMs: Long,
        entryHorizonMs: Long = quoteTtlMs,
        minFillProb: Double = 0.35,
        forceTickImprovement: Boolean = false,
        leadMomentumRate: Double = 0.0,
    ): PreEntryQueueGateResult {
        val tickBps = computeTickSizeBps(tickSize, bestBid)
        if (!tickBps.isFinite() || tickBps > QueueEstimatorConstants.MAX_TICK_SIZE_BPS) {
            return PreEntryQueueGateResult(
                approved = false,
                orderPrice = bestBid,
                initialQAhead = max(0.0, bookQtyAtBestBid),
                fillProbability = 0.0,
                expectedTimeToFillSec = 0.0,
                tickImproved = false,
                reason = "TICK_TOO_COARSE",
            )
        }

        val tauSec = max(0.05, entryHorizonMs / 1000.0)
        val minProb = if (minFillProb.isFinite()) minFillProb.coerceIn(0.01, 0.99) else 0.35
        val improvedPrice = round((bestBid + tickSize) * 1e10) / 1e10
        val canStepTick = bestAsk - bestBid >= 2.0 * tickSize - 1e-12 && improvedPrice < bestAsk - 1e-12

        if (forceTickImprovement && canStepTick) {
            return PreEntryQueueGateResult(
                approved = true,
                orderPrice = improvedPrice,
                initialQAhead = 0.0,
                fillProbability = 1.0,
                expectedTimeToFillSec = 0.5,
                tickImproved = true,
            )
        }

        val qAhead = max(0.0, bookQtyAtBestBid)
        val volRate = max(0.0, ewmaAggressorRate) + max(0.0, ewmaCancelAheadRate) + max(0.0, leadMomentumRate)
        val expectedTimeToFillSec = max(0.5, qAhead / max(0.05, volRate))

        val pFillB1 = computeFillProbability(
            qAhead = bookQtyAtBestBid,
            ewmaAggressorRate = ewmaAggressorRate,
            ewmaCancelAheadRate = ewmaCancelAheadRate,
            ewmaTradeSize = ewmaTradeSize,
            tauRemSec = tauSec,
            isAtBbo = true,
            leadMomentumRate = leadMomentumRate,
        )

        if (pFillB1 >= minProb) {
            return PreEntryQueueGateResult(
                approved = true,
                orderPrice = bestBid,
                initialQAhead = qAhead,
                fillProbability = pFillB1,
                expectedTimeToFillSec = expectedTimeToFillSec,
                tickImproved = false,
            )
        }

        // Quiet-market patience at bestBid (never tick-jump)
        if ((expectedTimeToFillSec <= tauSec * 2.5 && microPrice > bestBid) ||
            (leadMomentumRate > 0.0 && pFillB1 >= minProb * 0.70 && microPrice >= bestBid)
        ) {
            return PreEntryQueueGateResult(
                approved = true,
                orderPrice = bestBid,
                initialQAhead = qAhead,
                fillProbability = pFillB1,
                expectedTimeToFillSec = expectedTimeToFillSec,
                tickImproved = false,
            )
        }

        return PreEntryQueueGateResult(
            approved = false,
            orderPrice = bestBid,
            initialQAhead = qAhead,
            fillProbability = pFillB1,
            expectedTimeToFillSec = expectedTimeToFillSec,
            tickImproved = false,
            reason = "LOW_QUEUE_FILL_PROB",
        )
    }

    fun shouldRequoteRestingOrder(
        order: QueueTrackedOrder,
        nowMs: Long,
        quoteTtlMs: Long,
        bestBid: Double,
        bestAsk: Double,
        tickSize: Double,
        midPrice: Double = (bestBid + bestAsk) * 0.5,
        sigmaFastRatio: Double = order.sigmaFastRatio,
    ): RequoteDecision {
        val orderAgeMs = max(0L, nowMs - order.createdAtMs)
        val tauRemSec = max(0.05, (quoteTtlMs - orderAgeMs) / 1000.0)

        if (order.isDeepLadderRung) {
            val pTouch = computeBarrierTouchProb(midPrice, order.orderPrice, sigmaFastRatio, tauRemSec)
            if (orderAgeMs > 0.75 * quoteTtlMs && pTouch < 0.12) {
                return RequoteDecision(
                    shouldRequote = true,
                    fillProbability = pTouch,
                    reason = String.format(
                        java.util.Locale.US,
                        "DEEP_RUNG_LOW_P_TOUCH (P_touch=%.2f < 0.12, age=%dms)",
                        pTouch,
                        orderAgeMs,
                    ),
                )
            }
            return RequoteDecision(shouldRequote = false, fillProbability = pTouch)
        }

        val tol = max(1e-9, tickSize * 0.25)
        val isAtBbo = if (order.side == OrderSide.BUY) {
            abs(order.orderPrice - bestBid) <= tol || order.orderPrice > bestBid
        } else {
            abs(order.orderPrice - bestAsk) <= tol || order.orderPrice < bestAsk
        }

        val pFill = computeFillProbability(
            qAhead = order.qAhead,
            ewmaAggressorRate = order.ewmaAggressorRate,
            ewmaCancelAheadRate = order.ewmaCancelAheadRate,
            ewmaTradeSize = order.ewmaTradeSize,
            tauRemSec = tauRemSec,
            isAtBbo = isAtBbo,
        )

        val movedTwoTicksUp = order.side == OrderSide.BUY &&
            tickSize > 0.0 &&
            (bestBid - order.orderPrice) >= (tickSize * 2.0 - tol)

        if (movedTwoTicksUp && orderAgeMs >= 750L) {
            return RequoteDecision(
                shouldRequote = true,
                fillProbability = pFill,
                reason = "REQUOTE_RUNAWAY_2TICKS (age=${orderAgeMs}ms)",
            )
        }

        if (orderAgeMs > 0.5 * quoteTtlMs && !isAtBbo) {
            return RequoteDecision(
                shouldRequote = true,
                fillProbability = pFill,
                reason = "REQUOTE_OFF_BBO (age=${orderAgeMs}ms)",
            )
        }
        return RequoteDecision(shouldRequote = false, fillProbability = pFill)
    }
}

/**
 * Zero-Allocation N=10 Symbol Aggressor Flow Bank.
 */
class SymbolAggressorFlowBank(private val count: Int = SovereignConfig.PAIR_COUNT) {
    private val ewmaSellHitRate = DoubleArray(count) { 0.05 }
    private val ewmaBuyHitRate = DoubleArray(count) { 0.05 }
    private val ewmaTradeSize = DoubleArray(count) { 0.1 }
    private val lastSellTsMs = LongArray(count)
    private val lastBuyTsMs = LongArray(count)
    private val initializedSize = BooleanArray(count)

    fun onTrade(idx: Int, isBuy: Boolean, amount: Double, timestampMs: Long) {
        if (idx !in 0 until count || !amount.isFinite() || amount <= 0.0 || timestampMs <= 0L) return
        if (!initializedSize[idx]) {
            ewmaTradeSize[idx] = amount
            initializedSize[idx] = true
        } else {
            ewmaTradeSize[idx] = 0.2 * amount + 0.8 * ewmaTradeSize[idx]
        }

        val tau = QueueEstimatorConstants.AGGRESSOR_DECAY_TAU_SEC
        if (!isBuy) {
            val dtSec = if (lastSellTsMs[idx] > 0L) max(0.001, (timestampMs - lastSellTsMs[idx]) / 1000.0) else 1.0
            ewmaSellHitRate[idx] = ewmaSellHitRate[idx] * exp(-dtSec / tau) + amount / tau
            lastSellTsMs[idx] = timestampMs
        } else {
            val dtSec = if (lastBuyTsMs[idx] > 0L) max(0.001, (timestampMs - lastBuyTsMs[idx]) / 1000.0) else 1.0
            ewmaBuyHitRate[idx] = ewmaBuyHitRate[idx] * exp(-dtSec / tau) + amount / tau
            lastBuyTsMs[idx] = timestampMs
        }
    }

    fun getBuyAggressorRate(idx: Int, nowMs: Long): Double {
        if (idx !in 0 until count) return 0.05
        val dtSec = if (lastSellTsMs[idx] > 0L) max(0.0, (nowMs - lastSellTsMs[idx]) / 1000.0) else 0.0
        return ewmaSellHitRate[idx] * exp(-dtSec / QueueEstimatorConstants.AGGRESSOR_DECAY_TAU_SEC)
    }

    fun getEwmaTradeSize(idx: Int): Double = if (idx in 0 until count) ewmaTradeSize[idx] else 0.1

    fun reset(idx: Int) {
        if (idx !in 0 until count) return
        ewmaSellHitRate[idx] = 0.05
        ewmaBuyHitRate[idx] = 0.05
        ewmaTradeSize[idx] = 0.1
        lastSellTsMs[idx] = 0L
        lastBuyTsMs[idx] = 0L
        initializedSize[idx] = false
    }
}

class QueueTracker {
    fun createOrder(
        orderId: String,
        symbol: String,
        side: OrderSide,
        orderPrice: Double,
        amount: Double,
        createdAtMs: Long,
        bookQtyAtPrice: Double,
        initialVolRatePerSec: Double? = null,
        initialTradeSize: Double? = null,
        quoteTtlMs: Long = 3_500L,
        reason: String,
        isExitOrder: Boolean = false,
        isDeepLadderRung: Boolean = false,
        sigmaFastRatio: Double = 0.0004,
        initialCancelAheadRatePerSec: Double = 0.0,
        currentBestPrice: Double = orderPrice,
        tickSize: Double = 0.0,
        visibleQtyAheadOfOrder: Double = 0.0,
    ): QueueTrackedOrder {
        val tol = if (tickSize > 0.0) max(1e-9, tickSize * 0.25) else 1e-9
        val hasValidTouch = currentBestPrice.isFinite() && currentBestPrice > 0.0 &&
            orderPrice.isFinite() && orderPrice > 0.0
        val isAtBbo = if (!hasValidTouch) {
            true
        } else if (side == OrderSide.BUY) {
            orderPrice >= currentBestPrice - tol
        } else {
            orderPrice <= currentBestPrice + tol
        }
        val ticksBehindTouch = if (!isAtBbo && tickSize > 0.0) {
            max(1.0, abs(currentBestPrice - orderPrice) / tickSize)
        } else {
            0.0
        }
        val rawLevelQty = max(0.0, bookQtyAtPrice)
        val safeBetterAhead = max(0.0, visibleQtyAheadOfOrder)
        val effQAhead = rawLevelQty + safeBetterAhead
        val qAhead = if (!isAtBbo && effQAhead <= EPS) max(0.0, amount * 2.0) else effQAhead
        val rate = max(1e-4, initialVolRatePerSec ?: max(qAhead, amount))
        val cancelRate = if (initialCancelAheadRatePerSec.isFinite()) max(0.0, initialCancelAheadRatePerSec) else 0.0
        val tradeSize = max(1e-8, initialTradeSize ?: max(amount * 0.25, 1e-4))
        val ttlSec = max(0.1, quoteTtlMs / 1000.0)
        val fillProbability = QueueEstimatorMath.computeFillProbability(
            qAhead = qAhead,
            ewmaAggressorRate = rate,
            ewmaCancelAheadRate = cancelRate,
            ewmaTradeSize = tradeSize,
            tauRemSec = ttlSec,
            isAtBbo = isAtBbo,
            ticksBehindTouch = ticksBehindTouch,
        )
        return QueueTrackedOrder(
            orderId = orderId,
            symbol = symbol,
            side = side,
            orderPrice = orderPrice,
            amount = amount,
            filled = 0.0,
            createdAtMs = createdAtMs,
            qAhead = qAhead,
            qBehind = 0.0,
            pendingTradeVol = 0.0,
            prevBookQtyAtPrice = rawLevelQty,
            initialBookQtyAtPrice = rawLevelQty,
            ewmaAggressorRate = rate,
            ewmaTradeSize = tradeSize,
            ewmaCancelAheadRate = cancelRate,
            lastTradeTsMs = createdAtMs,
            lastBookTsMs = createdAtMs,
            expectedFillTimeMs = (qAhead / (rate + 0.5 * cancelRate + EPS)) * 1000.0,
            fillProbability = fillProbability,
            reason = reason,
            isExitOrder = isExitOrder,
            isDeepLadderRung = isDeepLadderRung,
            sigmaFastRatio = sigmaFastRatio,
        )
    }

    fun onTradeAtSymbol(
        order: QueueTrackedOrder,
        tradePrice: Double,
        tradeAmount: Double,
        isBuyAggressor: Boolean,
        timestampMs: Long,
        tickSize: Double,
        quoteTtlMs: Long = 3_500L,
        stepSize: Double = 0.0,
        currentBestPrice: Double = order.orderPrice,
    ): QueueTradeUpdate {
        if (!tradeAmount.isFinite() || tradeAmount <= 0.0 || !tradePrice.isFinite()) {
            return QueueTradeUpdate(order, 0.0, order.orderPrice)
        }
        val dtSec = max(0.001, (timestampMs - order.lastTradeTsMs) / 1000.0)
        val opposingTrade = (order.side == OrderSide.BUY && !isBuyAggressor) ||
            (order.side == OrderSide.SELL && isBuyAggressor)
        val ewmaAggressorRate = if (opposingTrade) {
            order.ewmaAggressorRate * exp(-dtSec / 2.0) + tradeAmount / 2.0
        } else {
            order.ewmaAggressorRate * exp(-dtSec / 2.0)
        }
        val ewmaTradeSize = 0.2 * tradeAmount + 0.8 * order.ewmaTradeSize
        val remaining = max(0.0, order.amount - order.filled)
        if (remaining <= EPS) {
            return QueueTradeUpdate(order, 0.0, order.orderPrice)
        }

        val priceEps = max(1e-9, tickSize * 0.25)
        var qAhead = order.qAhead
        var pendingTradeVol = order.pendingTradeVol
        var fillQty = 0.0

        val tradesThrough = if (order.side == OrderSide.BUY) {
            tradePrice < order.orderPrice - priceEps
        } else {
            tradePrice > order.orderPrice + priceEps
        }
        val tradesAtLevel = abs(tradePrice - order.orderPrice) <= priceEps

        if (tradesThrough) {
            pendingTradeVol += tradeAmount
            qAhead = 0.0
            fillQty = remaining
        } else if (tradesAtLevel) {
            pendingTradeVol += tradeAmount
            if (qAhead >= tradeAmount) {
                qAhead -= tradeAmount
            } else {
                val overflow = tradeAmount - qAhead
                qAhead = 0.0
                val rawFill = min(remaining, overflow)
                fillQty = if (stepSize > 0.0) {
                    val stepped = roundToStep(rawFill, stepSize)
                    if (stepped > 0.0 && remaining - stepped < stepSize * 0.999) remaining else stepped
                } else {
                    rawFill
                }
            }
        }

        val hasValidTouch = currentBestPrice.isFinite() && currentBestPrice > 0.0
        val isAtBbo = tradesThrough || if (!hasValidTouch) {
            true
        } else if (order.side == OrderSide.BUY) {
            order.orderPrice >= currentBestPrice - priceEps
        } else {
            order.orderPrice <= currentBestPrice + priceEps
        }
        val ticksBehindTouch = if (!isAtBbo && tickSize > 0.0) {
            max(1.0, abs(currentBestPrice - order.orderPrice) / tickSize)
        } else {
            0.0
        }

        val tauRemSec = max(0.05, (quoteTtlMs - max(0L, timestampMs - order.createdAtMs)) / 1000.0)
        val fillProb = QueueEstimatorMath.computeFillProbability(
            qAhead = qAhead,
            ewmaAggressorRate = ewmaAggressorRate,
            ewmaCancelAheadRate = order.ewmaCancelAheadRate,
            ewmaTradeSize = ewmaTradeSize,
            tauRemSec = tauRemSec,
            isAtBbo = isAtBbo,
            ticksBehindTouch = ticksBehindTouch,
        )

        val updated = order.copy(
            filled = order.filled + fillQty,
            qAhead = qAhead,
            pendingTradeVol = pendingTradeVol,
            ewmaAggressorRate = ewmaAggressorRate,
            ewmaTradeSize = ewmaTradeSize,
            lastTradeTsMs = timestampMs,
            expectedFillTimeMs = (qAhead / (ewmaAggressorRate + EPS)) * 1000.0,
            fillProbability = fillProb,
        )
        return QueueTradeUpdate(updated, fillQty, order.orderPrice)
    }

    fun onBookUpdate(
        order: QueueTrackedOrder,
        bookQtyAtOrderPrice: Double,
        timestampMs: Long = order.lastBookTsMs,
        quoteTtlMs: Long = 3_500L,
        isAtBbo: Boolean = true,
        hasExactLevelInBook: Boolean = true,
        visibleQtyAheadOfOrder: Double = 0.0,
        ticksBehindTouch: Double = 0.0,
    ): QueueTrackedOrder {
        val qNow = max(0.0, bookQtyAtOrderPrice)
        val qPrev = order.prevBookQtyAtPrice
        val deltaQNet = qNow - qPrev + order.pendingTradeVol

        var qAhead = order.qAhead
        var qBehind = order.qBehind
        var ewmaCancelAheadRate = order.ewmaCancelAheadRate
        val dtSec = max(0.01, (timestampMs - order.lastBookTsMs) / 1000.0)

        if (deltaQNet > 0.0) {
            qBehind += deltaQNet
            ewmaCancelAheadRate *= exp(-dtSec / 2.0)
        } else if (deltaQNet < 0.0) {
            val vCancel = -deltaQNet
            val phi = qAhead / (qAhead + qBehind + EPS)
            val deltaAhead = min(qAhead, vCancel * QueueEstimatorConstants.FRONT_QUEUE_CONSERVATION * phi)
            qAhead = max(0.0, qAhead - deltaAhead)
            qBehind = max(0.0, qBehind - (vCancel - deltaAhead))
            ewmaCancelAheadRate = ewmaCancelAheadRate * exp(-dtSec / 2.0) + deltaAhead / 2.0
        }

        val safeBetterAhead = max(0.0, visibleQtyAheadOfOrder)
        qAhead = if (hasExactLevelInBook) {
            val cap = qNow + safeBetterAhead
            if (isAtBbo) min(qNow, qAhead) else min(cap, max(qAhead, safeBetterAhead))
        } else {
            val minOff = if (!isAtBbo && safeBetterAhead <= EPS) max(0.0, order.amount * 2.0) else safeBetterAhead
            max(qAhead, minOff)
        }

        val tauRemSec = max(0.05, (quoteTtlMs - max(0L, timestampMs - order.createdAtMs)) / 1000.0)
        val fillProb = QueueEstimatorMath.computeFillProbability(
            qAhead = qAhead,
            ewmaAggressorRate = order.ewmaAggressorRate,
            ewmaCancelAheadRate = ewmaCancelAheadRate,
            ewmaTradeSize = order.ewmaTradeSize,
            tauRemSec = tauRemSec,
            isAtBbo = isAtBbo,
            ticksBehindTouch = ticksBehindTouch,
        )

        return order.copy(
            qAhead = qAhead,
            qBehind = qBehind,
            pendingTradeVol = 0.0,
            prevBookQtyAtPrice = qNow,
            ewmaCancelAheadRate = ewmaCancelAheadRate,
            lastBookTsMs = timestampMs,
            expectedFillTimeMs = (qAhead / (order.ewmaAggressorRate + EPS)) * 1000.0,
            fillProbability = fillProb,
        )
    }
}
