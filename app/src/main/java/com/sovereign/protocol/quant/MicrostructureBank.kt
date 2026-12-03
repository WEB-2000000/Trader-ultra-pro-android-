package com.sovereign.protocol.quant

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.MathUtils.EPS
import com.sovereign.protocol.core.MathUtils.clip
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Flat primitive-array sliding time-window ring buffer shared across symbols (zero allocation).
 */
class TimedWindowRingBank(
    private val slotCount: Int,
    private val capPerSlot: Int = 512,
) {
    private val timestamps = LongArray(slotCount * capPerSlot)
    private val values = DoubleArray(slotCount * capPerSlot)
    private val heads = IntArray(slotCount)
    private val counts = IntArray(slotCount)
    private val runningSums = DoubleArray(slotCount)

    fun push(slot: Int, timestampMs: Long, value: Double) {
        if (slot < 0 || slot >= slotCount || !value.isFinite() || value <= 0.0) return
        val base = slot * capPerSlot
        var c = counts[slot]
        var h = heads[slot]
        if (c == capPerSlot) {
            h = (h + 1) % capPerSlot
            heads[slot] = h
            c -= 1
            counts[slot] = c
            val tail = (h + c) % capPerSlot
            timestamps[base + tail] = timestampMs
            values[base + tail] = value
            counts[slot] = c + 1
            // Exact resync on full wrap eliminates floating-point accumulation drift
            var exactSum = 0.0
            for (k in 0..c) {
                exactSum += values[base + ((h + k) % capPerSlot)]
            }
            runningSums[slot] = exactSum
            return
        }
        val tail = (h + c) % capPerSlot
        timestamps[base + tail] = timestampMs
        values[base + tail] = value
        runningSums[slot] += value
        counts[slot] = c + 1
    }

    fun sumWithinWindow(slot: Int, nowMs: Long, windowMs: Long): Double {
        if (slot < 0 || slot >= slotCount) return 0.0
        var c = counts[slot]
        if (c == 0) return 0.0
        val base = slot * capPerSlot
        var h = heads[slot]
        var sum = runningSums[slot]
        while (c > 0) {
            val age = nowMs - timestamps[base + h]
            if (age <= windowMs) break
            sum -= values[base + h]
            h = (h + 1) % capPerSlot
            c -= 1
        }
        heads[slot] = h
        counts[slot] = c
        if (c == 0 || !sum.isFinite() || sum <= 0.0) {
            runningSums[slot] = 0.0
            return 0.0
        }
        runningSums[slot] = sum
        return sum
    }

    fun clearSlot(slot: Int) {
        if (slot < 0 || slot >= slotCount) return
        heads[slot] = 0
        counts[slot] = 0
        runningSums[slot] = 0.0
    }
}

/**
 * A. Zero-Allocation Stoikov Queue-Depletion-Adjusted Micro-Price Bank (N = 10 pairs).
 */
class StoikovMicroPriceBank(
    private val count: Int = SovereignConfig.PAIR_COUNT,
    private val alphaDepletion: Double = 0.25,
    private val kappaDepletion: Double = 0.35,
) {
    private val prevBid1Price = DoubleArray(count)
    private val prevBid1Qty = DoubleArray(count)
    private val prevAsk1Price = DoubleArray(count)
    private val prevAsk1Qty = DoubleArray(count)
    private val bidDepletionEwma = DoubleArray(count)
    private val askDepletionEwma = DoubleArray(count)

    val midPrice = DoubleArray(count)
    val spread = DoubleArray(count)
    val spreadRatio = DoubleArray(count)
    val microPrice = DoubleArray(count)
    val imbalance12 = DoubleArray(count)
    val dynamicImbalance = DoubleArray(count)
    val w2Bid = DoubleArray(count)
    val w2Ask = DoubleArray(count)
    val hasState = BooleanArray(count)

    fun update(
        idx: Int,
        bid1Price: Double,
        bid1Qty: Double,
        bid2Price: Double,
        bid2Qty: Double,
        ask1Price: Double,
        ask1Qty: Double,
        ask2Price: Double,
        ask2Qty: Double,
    ) {
        if (idx !in 0 until count ||
            !bid1Price.isFinite() || bid1Price <= 0.0 ||
            !ask1Price.isFinite() || ask1Price < bid1Price ||
            !bid1Qty.isFinite() || bid1Qty < 0.0 ||
            !ask1Qty.isFinite() || ask1Qty < 0.0
        ) {
            return
        }
        val b2P = if (bid2Price.isFinite() && bid2Price > 0.0) bid2Price else 0.0
        val b2Q = if (bid2Qty.isFinite() && bid2Qty > 0.0) bid2Qty else 0.0
        val a2P = if (ask2Price.isFinite() && ask2Price > 0.0) ask2Price else 0.0
        val a2Q = if (ask2Qty.isFinite() && ask2Qty > 0.0) ask2Qty else 0.0

        val mid = 0.5 * (bid1Price + ask1Price)
        val spr = ask1Price - bid1Price
        val sprRatio = if (mid > 0.0) spr / mid else 0.0

        val maxDist = 3.0 * spr
        var w2B = 0.0
        if (b2P > 0.0 && b2Q > 0.0 && bid1Price - b2P <= maxDist + EPS) {
            val distRatio = if (maxDist > 0.0) clip((bid1Price - bid2Price) / maxDist, 0.0, 1.0) else 0.0
            w2B = 0.45 - 0.15 * distRatio
        }
        var w2A = 0.0
        if (a2P > 0.0 && a2Q > 0.0 && a2P - ask1Price <= maxDist + EPS) {
            val distRatio = if (maxDist > 0.0) clip((a2P - ask1Price) / maxDist, 0.0, 1.0) else 0.0
            w2A = 0.45 - 0.15 * distRatio
        }

        val qBidEff = bid1Qty + w2B * b2Q
        val qAskEff = ask1Qty + w2A * a2Q
        val imb12 = qBidEff / (qBidEff + qAskEff + EPS)

        var instDb = 0.0
        var instDa = 0.0
        val pb1P = prevBid1Price[idx]
        val pa1P = prevAsk1Price[idx]
        if (pb1P > 0.0 && pa1P > 0.0) {
            if (bid1Price == pb1P) {
                val pb1Q = prevBid1Qty[idx]
                instDb = max(0.0, pb1Q - bid1Qty) / (pb1Q + EPS)
            }
            if (ask1Price == pa1P) {
                val pa1Q = prevAsk1Qty[idx]
                instDa = max(0.0, pa1Q - ask1Qty) / (pa1Q + EPS)
            }
        }

        val nextBidDep = alphaDepletion * instDb + (1.0 - alphaDepletion) * bidDepletionEwma[idx]
        val nextAskDep = alphaDepletion * instDa + (1.0 - alphaDepletion) * askDepletionEwma[idx]
        bidDepletionEwma[idx] = nextBidDep
        askDepletionEwma[idx] = nextAskDep

        val dynImb = clip(imb12 + kappaDepletion * (nextAskDep - nextBidDep), 0.01, 0.99)
        val micro = mid + spr * (dynImb - 0.5)

        prevBid1Price[idx] = bid1Price
        prevBid1Qty[idx] = bid1Qty
        prevAsk1Price[idx] = ask1Price
        prevAsk1Qty[idx] = ask1Qty

        midPrice[idx] = mid
        spread[idx] = spr
        spreadRatio[idx] = sprRatio
        microPrice[idx] = micro
        imbalance12[idx] = imb12
        dynamicImbalance[idx] = dynImb
        w2Bid[idx] = w2B
        w2Ask[idx] = w2A
        hasState[idx] = true
    }

    fun reset(idx: Int) {
        prevBid1Price[idx] = 0.0
        prevBid1Qty[idx] = 0.0
        prevAsk1Price[idx] = 0.0
        prevAsk1Qty[idx] = 0.0
        bidDepletionEwma[idx] = 0.0
        askDepletionEwma[idx] = 0.0
        hasState[idx] = false
    }
}

/**
 * B. Zero-Allocation Cont-Kukanov-Stoikov OFI + Anti-Spoofing & Wall-Dwell Defense Bank.
 */
class OfiAndSpoofBank(
    private val count: Int = SovereignConfig.PAIR_COUNT,
    private val lambdaOfi: Double = 0.30,
    private val lambdaDepth: Double = 0.15,
    private val spoofWindowMs: Long = 2_000L,
    private val minWallDwellMs: Long = 300L,
) {
    private val hasPrevBook = BooleanArray(count)
    private val prevBid1Price = DoubleArray(count)
    private val prevBid1Qty = DoubleArray(count)
    private val prevBid2Price = DoubleArray(count)
    private val prevBid2Qty = DoubleArray(count)
    private val prevAsk1Price = DoubleArray(count)
    private val prevAsk1Qty = DoubleArray(count)
    private val prevAsk2Price = DoubleArray(count)
    private val prevAsk2Qty = DoubleArray(count)

    private val addedBidRing = TimedWindowRingBank(count, 512)
    private val canceledBidRing = TimedWindowRingBank(count, 512)
    private val canceledBidQtyRing = TimedWindowRingBank(count, 512)
    private val executedBuyRing = TimedWindowRingBank(count, 512)

    private val recentSellMatchPrice = DoubleArray(count)
    private val recentSellMatchQty = DoubleArray(count)
    private val recentSellMatchTs = LongArray(count)

    private val slowAvgDepthQty = DoubleArray(count)
    private val slowAvgL12DepthQty = DoubleArray(count)
    private val lastBidAddTsMs = LongArray(count)
    private val lastFastCancelAtMs = LongArray(count)
    private val hadTradeSinceLastAdd = BooleanArray(count)

    private val l2WallPrice = DoubleArray(count)
    private val l2WallQty = DoubleArray(count)
    private val l2WallAppearedAtMs = LongArray(count)
    private val shortDwellSpoofUntilMs = LongArray(count)
    private val lastUpdateMs = LongArray(count)

    // Outputs
    val rawOfi = DoubleArray(count)
    val normalizedOfi = DoubleArray(count)
    val ofiEmaRaw = DoubleArray(count)
    val ofiEma = DoubleArray(count)
    val spoofScore = DoubleArray(count)
    val spoofBlocked = BooleanArray(count)
    val l2WallDwellMs = LongArray(count)
    val avgDepth = DoubleArray(count)
    val bidCancelRateQty = DoubleArray(count)

    fun onTrade(idx: Int, isBuy: Boolean, price: Double, qty: Double, timestampMs: Long) {
        if (idx < 0 || idx >= count || !price.isFinite() || price <= 0.0 || !qty.isFinite() || qty <= 0.0) return
        hadTradeSinceLastAdd[idx] = true
        if (isBuy) {
            executedBuyRing.push(idx, timestampMs, price * qty)
        } else {
            if (timestampMs - recentSellMatchTs[idx] <= 250L &&
                abs(price - recentSellMatchPrice[idx]) <= price * 1e-4
            ) {
                recentSellMatchQty[idx] += qty
            } else {
                recentSellMatchPrice[idx] = price
                recentSellMatchQty[idx] = qty
            }
            recentSellMatchTs[idx] = timestampMs
        }
    }

    fun update(
        idx: Int,
        bid1Price: Double,
        bid1Qty: Double,
        bid2Price: Double,
        bid2Qty: Double,
        ask1Price: Double,
        ask1Qty: Double,
        ask2Price: Double,
        ask2Qty: Double,
        nowMs: Long,
        w2Bid: Double,
        w2Ask: Double,
    ) {
        if (idx !in 0 until count ||
            !bid1Price.isFinite() || bid1Price <= 0.0 ||
            !ask1Price.isFinite() || ask1Price < bid1Price ||
            !bid1Qty.isFinite() || bid1Qty < 0.0 ||
            !ask1Qty.isFinite() || ask1Qty < 0.0
        ) {
            return
        }
        val b2Q = if (bid2Qty.isFinite() && bid2Qty > 0.0) bid2Qty else 0.0
        val a2Q = if (ask2Qty.isFinite() && ask2Qty > 0.0) ask2Qty else 0.0
        val instantDepth = 0.5 * (bid1Qty + ask1Qty)
        val prevAvgDepth = avgDepth[idx]
        val nextAvgDepth = if (prevAvgDepth <= 0.0) {
            instantDepth
        } else {
            lambdaDepth * instantDepth + (1.0 - lambdaDepth) * prevAvgDepth
        }
        avgDepth[idx] = nextAvgDepth

        val instantL12Depth = 0.5 * (bid1Qty + b2Q + ask1Qty + a2Q)
        slowAvgDepthQty[idx] = if (slowAvgDepthQty[idx] <= 0.0) instantDepth else 0.05 * instantDepth + 0.95 * slowAvgDepthQty[idx]
        slowAvgL12DepthQty[idx] = if (slowAvgL12DepthQty[idx] <= 0.0) instantL12Depth else 0.05 * instantL12Depth + 0.95 * slowAvgL12DepthQty[idx]

        val midPrice = 0.5 * (bid1Price + ask1Price)
        val rollingL12DepthNotional = max(slowAvgL12DepthQty[idx], slowAvgDepthQty[idx]) * midPrice

        var rOfi = 0.0
        var tickAddedNotional = 0.0
        var tickCanceledNotional = 0.0

        if (hasPrevBook[idx]) {
            val pb1P = prevBid1Price[idx]
            val pb1Q = prevBid1Qty[idx]
            val pb2P = prevBid2Price[idx]
            val pb2Q = prevBid2Qty[idx]
            val pa1P = prevAsk1Price[idx]
            val pa1Q = prevAsk1Qty[idx]
            val pa2P = prevAsk2Price[idx]
            val pa2Q = prevAsk2Qty[idx]

            val dwB1 = when {
                bid1Price > pb1P -> bid1Qty
                bid1Price == pb1P -> bid1Qty - pb1Q
                else -> -pb1Q
            }
            val dwA1 = when {
                ask1Price < pa1P -> -ask1Qty
                ask1Price == pa1P -> -(ask1Qty - pa1Q)
                else -> pa1Q
            }
            val dwB2 = if (bid2Price > 0.0 && pb2P > 0.0) {
                when {
                    bid2Price > pb2P -> bid2Qty
                    bid2Price == pb2P -> bid2Qty - pb2Q
                    else -> -pb2Q
                }
            } else 0.0
            val dwA2 = if (ask2Price > 0.0 && pa2P > 0.0) {
                when {
                    ask2Price < pa2P -> -ask2Qty
                    ask2Price == pa2P -> -(ask2Qty - pa2Q)
                    else -> pa2Q
                }
            } else 0.0

            rOfi = dwB1 + dwA1 + (w2Bid * dwB2 + w2Ask * dwA2)

            val bid1BecameBid2 = bid2Price > 0.0 && abs(bid2Price - pb1P) <= EPS
            val bid2BecameBid1 = pb2P > 0.0 && abs(bid1Price - pb2P) <= EPS

            if (dwB1 > 0.0 && !bid2BecameBid1) {
                val addNotional = dwB1 * bid1Price
                tickAddedNotional += addNotional
                addedBidRing.push(idx, nowMs, addNotional)
            } else if (dwB1 < 0.0 && !bid1BecameBid2) {
                val reducedQty = -dwB1
                val matchedQty = if (nowMs - recentSellMatchTs[idx] <= 250L && recentSellMatchPrice[idx] <= pb1P + EPS) {
                    min(reducedQty, recentSellMatchQty[idx])
                } else 0.0
                if (matchedQty > 0.0) {
                    recentSellMatchQty[idx] = max(0.0, recentSellMatchQty[idx] - matchedQty)
                }
                val cancelQty = max(0.0, reducedQty - matchedQty)
                if (cancelQty > 0.0) {
                    val cancelNotional = cancelQty * pb1P
                    tickCanceledNotional += cancelNotional
                    canceledBidRing.push(idx, nowMs, cancelNotional)
                    canceledBidQtyRing.push(idx, nowMs, cancelQty)
                }
            }

            if (dwB2 > 0.0 && bid2Price > 0.0 && !bid1BecameBid2) {
                val addNotional2 = dwB2 * bid2Price
                tickAddedNotional += addNotional2
                addedBidRing.push(idx, nowMs, addNotional2)
            } else if (dwB2 < 0.0 && pb2P > 0.0 && !bid2BecameBid1) {
                val cancelQty2 = -dwB2
                val cancelNotional2 = cancelQty2 * pb2P
                tickCanceledNotional += cancelNotional2
                canceledBidRing.push(idx, nowMs, cancelNotional2)
                canceledBidQtyRing.push(idx, nowMs, cancelQty2)
            }

            if (tickAddedNotional > 3.0 * rollingL12DepthNotional) {
                lastBidAddTsMs[idx] = nowMs
                hadTradeSinceLastAdd[idx] = false
            }
            if (tickCanceledNotional > 3.0 * rollingL12DepthNotional &&
                lastBidAddTsMs[idx] > 0L &&
                nowMs - lastBidAddTsMs[idx] < 350L &&
                !hadTradeSinceLastAdd[idx]
            ) {
                lastFastCancelAtMs[idx] = nowMs
            }
        }

        val addedBid = addedBidRing.sumWithinWindow(idx, nowMs, spoofWindowMs)
        val canceledBid = canceledBidRing.sumWithinWindow(idx, nowMs, spoofWindowMs)
        val canceledBidQty = canceledBidQtyRing.sumWithinWindow(idx, nowMs, spoofWindowMs)
        val executedBuy = executedBuyRing.sumWithinWindow(idx, nowMs, spoofWindowMs)
        bidCancelRateQty[idx] = canceledBidQty / max(0.1, spoofWindowMs / 1000.0)

        val highChurnVsDepth = rollingL12DepthNotional > EPS && canceledBid > 4.5 * rollingL12DepthNotional
        val fastCancelWindowActive = lastFastCancelAtMs[idx] > 0L && nowMs - lastFastCancelAtMs[idx] <= spoofWindowMs

        if (bid2Price > 0.0 && bid2Qty > 0.0) {
            if (l2WallPrice[idx] == 0.0) {
                l2WallPrice[idx] = bid2Price
                l2WallQty[idx] = bid2Qty
                l2WallAppearedAtMs[idx] = nowMs
            } else if (bid2Price == l2WallPrice[idx]) {
                if (bid2Qty < l2WallQty[idx] * 0.45) {
                    val dwell = nowMs - l2WallAppearedAtMs[idx]
                    val hadSellTrade = nowMs - recentSellMatchTs[idx] <= 250L && recentSellMatchQty[idx] > 0.0
                    val wallNotional = (l2WallQty[idx] - bid2Qty) * bid2Price
                    if (dwell < minWallDwellMs && !hadSellTrade && wallNotional > 3.0 * rollingL12DepthNotional) {
                        shortDwellSpoofUntilMs[idx] = nowMs + spoofWindowMs
                    }
                    l2WallAppearedAtMs[idx] = nowMs
                }
                l2WallQty[idx] = bid2Qty
            } else {
                val dwell = nowMs - l2WallAppearedAtMs[idx]
                val hadSellTrade = nowMs - recentSellMatchTs[idx] <= 250L && recentSellMatchQty[idx] > 0.0
                val wallNotional = l2WallQty[idx] * l2WallPrice[idx]
                if (l2WallQty[idx] > bid1Qty * 1.5 && dwell < minWallDwellMs && !hadSellTrade && wallNotional > 3.0 * rollingL12DepthNotional) {
                    shortDwellSpoofUntilMs[idx] = nowMs + spoofWindowMs
                }
                l2WallPrice[idx] = bid2Price
                l2WallQty[idx] = bid2Qty
                l2WallAppearedAtMs[idx] = nowMs
            }
        }

        val dwellMs = if (l2WallAppearedAtMs[idx] > 0L) max(0L, nowMs - l2WallAppearedAtMs[idx]) else 0L
        l2WallDwellMs[idx] = dwellMs

        val rawNorm = rOfi / (nextAvgDepth + EPS)
        val rx = rawNorm / 3.0
        val normOfi = 3.0 * fastTanhMicro(rx)
        val dtSec = if (lastUpdateMs[idx] > 0L && nowMs > lastUpdateMs[idx]) {
            ((nowMs - lastUpdateMs[idx]).toDouble() * 1e-3).coerceIn(1e-4, 5.0)
        } else {
            0.05
        }
        lastUpdateMs[idx] = nowMs
        val alphaDt = (1.0 - exp(-dtSec / 0.40)).coerceIn(1e-5, 1.0)
        val nextEmaRaw = alphaDt * normOfi + (1.0 - alphaDt) * ofiEmaRaw[idx]

        var spScore = 0.0
        if (highChurnVsDepth && fastCancelWindowActive && addedBid > EPS) {
            val cancelRatio = canceledBid / (addedBid + EPS)
            val execRatio = if (canceledBid > EPS) min(1.0, executedBuy / (canceledBid + EPS)) else 0.0
            val churnIntensity = clip(canceledBid / (6.0 * rollingL12DepthNotional + EPS), 0.35, 1.0)
            spScore = clip(max(0.0, cancelRatio - 0.10) * (1.0 - execRatio) * churnIntensity, 0.0, 1.0)
        }

        val shortL2Active = nowMs < shortDwellSpoofUntilMs[idx] && highChurnVsDepth
        val spBlocked = spScore > 0.75 || (shortL2Active && spScore > 0.45)
        val nextOfiEma = if (spBlocked) nextEmaRaw * (1.0 - spScore) else nextEmaRaw

        rawOfi[idx] = rOfi
        normalizedOfi[idx] = normOfi
        ofiEmaRaw[idx] = nextEmaRaw
        ofiEma[idx] = nextOfiEma
        spoofScore[idx] = spScore
        spoofBlocked[idx] = spBlocked

        hasPrevBook[idx] = true
        prevBid1Price[idx] = bid1Price
        prevBid1Qty[idx] = bid1Qty
        prevBid2Price[idx] = bid2Price
        prevBid2Qty[idx] = bid2Qty
        prevAsk1Price[idx] = ask1Price
        prevAsk1Qty[idx] = ask1Qty
        prevAsk2Price[idx] = ask2Price
        prevAsk2Qty[idx] = ask2Qty
    }

    fun reset(idx: Int) {
        hasPrevBook[idx] = false
        avgDepth[idx] = 0.0
        slowAvgDepthQty[idx] = 0.0
        slowAvgL12DepthQty[idx] = 0.0
        ofiEmaRaw[idx] = 0.0
        ofiEma[idx] = 0.0
        spoofScore[idx] = 0.0
        spoofBlocked[idx] = false
        bidCancelRateQty[idx] = 0.0
        lastBidAddTsMs[idx] = 0L
        lastFastCancelAtMs[idx] = 0L
        hadTradeSinceLastAdd[idx] = false
        addedBidRing.clearSlot(idx)
        canceledBidRing.clearSlot(idx)
        canceledBidQtyRing.clearSlot(idx)
        executedBuyRing.clearSlot(idx)
        l2WallPrice[idx] = 0.0
        l2WallQty[idx] = 0.0
        l2WallAppearedAtMs[idx] = 0L
        shortDwellSpoofUntilMs[idx] = 0L
        lastUpdateMs[idx] = 0L
    }

    private fun fastTanhMicro(x: Double): Double {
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
        return (x * (135135.0 + x2 * (17325.0 + x2 * (378.0 + x2)))) /
            (135135.0 + x2 * (62370.0 + x2 * (3150.0 + 28.0 * x2)))
    }
}

/**
 * C. Zero-Allocation O(1) Bivariate Exponential-Kernel Hawkes Process Bank.
 */
class BivariateHawkesBank(
    private val count: Int = SovereignConfig.PAIR_COUNT,
    val beta: Double = 1.5,
    val muB: Double = 0.25,
    val muS: Double = 0.25,
    val alphaBb: Double = 0.55,
    val alphaSs: Double = 0.55,
    val alphaSb: Double = 0.15,
    val alphaBs: Double = 0.15,
) {
    val spectralRadius: Double
    val baselineTotal: Double = muB + muS

    private val rBb = DoubleArray(count)
    private val rSb = DoubleArray(count)
    private val rSs = DoubleArray(count)
    private val rBs = DoubleArray(count)
    private val lastEventTsMs = LongArray(count)
    private val ewmaTradeNotional = DoubleArray(count)
    private val tradeCount = IntArray(count)

    init {
        require(beta > 0.0) { "Hawkes beta must be > 0" }
        val trace = alphaBb + alphaSs
        val disc = sqrt((alphaBb - alphaSs) * (alphaBb - alphaSs) + 4.0 * alphaSb * alphaBs)
        spectralRadius = (trace + disc) / (2.0 * beta)
        require(spectralRadius < 0.85) { "Hawkes spectral radius $spectralRadius >= 0.85" }
    }

    fun onTrade(idx: Int, isBuy: Boolean, notionalUsdt: Double, timestampMs: Long) {
        if (idx < 0 || idx >= count || !notionalUsdt.isFinite() || notionalUsdt <= 0.0 || timestampMs <= 0L) return
        val prevTs = lastEventTsMs[idx]
        if (prevTs > 0L) {
            val dtSec = max(0.0, (timestampMs - prevTs) / 1000.0)
            val decay = exp(-beta * dtSec)
            rBb[idx] *= decay
            rSb[idx] *= decay
            rSs[idx] *= decay
            rBs[idx] *= decay
        }
        val prevEwma = ewmaTradeNotional[idx]
        val refNotional = if (prevEwma > 0.0) prevEwma else notionalUsdt
        val mark = kotlin.math.ln(1.0 + notionalUsdt / (refNotional + EPS))
        ewmaTradeNotional[idx] = if (prevEwma <= 0.0) notionalUsdt else 0.05 * notionalUsdt + 0.95 * prevEwma

        if (isBuy) {
            rBb[idx] += alphaBb * mark
            rBs[idx] += alphaBs * mark
        } else {
            rSs[idx] += alphaSs * mark
            rSb[idx] += alphaSb * mark
        }
        lastEventTsMs[idx] = max(prevTs, timestampMs)
        tradeCount[idx] += 1
    }

    fun getLambdaBuyFromDecay(idx: Int, decay: Double): Double =
        muB + rBb[idx] * decay + rSb[idx] * decay

    fun getLambdaSellFromDecay(idx: Int, decay: Double): Double =
        muS + rSs[idx] * decay + rBs[idx] * decay

    fun getLambdaBuy(idx: Int, nowMs: Long): Double =
        getLambdaBuyFromDecay(idx, decayAt(idx, nowMs))

    fun getLambdaSell(idx: Int, nowMs: Long): Double =
        getLambdaSellFromDecay(idx, decayAt(idx, nowMs))

    fun getTotalIntensity(idx: Int, nowMs: Long): Double {
        val d = decayAt(idx, nowMs)
        return getLambdaBuyFromDecay(idx, d) + getLambdaSellFromDecay(idx, d)
    }

    fun getHRatio(idx: Int, nowMs: Long): Double {
        val d = decayAt(idx, nowMs)
        val lb = getLambdaBuyFromDecay(idx, d)
        val ls = getLambdaSellFromDecay(idx, d)
        val tot = lb + ls
        return if (tot > EPS) clip((lb - ls) / tot, -1.0, 1.0) else 0.0
    }

    fun getTradeCount(idx: Int): Int = tradeCount[idx]

    fun decayAt(idx: Int, nowMs: Long): Double {
        val prevTs = lastEventTsMs[idx]
        if (prevTs <= 0L || nowMs <= prevTs) return 1.0
        val dtSec = (nowMs - prevTs) / 1000.0
        return exp(-beta * dtSec)
    }

    fun reset(idx: Int) {
        rBb[idx] = 0.0
        rSb[idx] = 0.0
        rSs[idx] = 0.0
        rBs[idx] = 0.0
        lastEventTsMs[idx] = 0L
        ewmaTradeNotional[idx] = 0.0
        tradeCount[idx] = 0
    }
}

/**
 * D. Zero-Allocation 2-State Constant-Velocity Kalman Filter Bank.
 * Default capacity 20 holds slots 0..9 (MEXC Spot) and 10..19 (Binance Lead).
 */
class KalmanVelocityBank(
    private val count: Int = SovereignConfig.PAIR_COUNT * 2,
    private val gammaV: Double = 0.35,
    private val rObs: Double = 2e-8,
    private val qPosPerSec: Double = 2e-8,
    private val qVelPerSec: Double = 4e-6,
) {
    val logPrice = DoubleArray(count)
    val lastObsLogPrice = DoubleArray(count)
    private val lastObsMicroPrice = DoubleArray(count)
    val velocity = DoubleArray(count)
    val velocityDelta = DoubleArray(count)
    val velocityZ = DoubleArray(count)
    private val p00 = DoubleArray(count) { 1e-4 }
    private val p01 = DoubleArray(count)
    private val p10 = DoubleArray(count)
    private val p11 = DoubleArray(count) { 1e-4 }
    private val lastTsMs = LongArray(count)
    val updatesCount = IntArray(count)
    val lastInnovation = DoubleArray(count)

    fun update(slot: Int, microPrice: Double, timestampMs: Long) {
        if (slot < 0 || slot >= count || !microPrice.isFinite() || microPrice <= 0.0 || timestampMs <= 0L) return
        val y = if (microPrice == lastObsMicroPrice[slot]) {
            lastObsLogPrice[slot]
        } else {
            val l = ln(microPrice)
            lastObsMicroPrice[slot] = microPrice
            lastObsLogPrice[slot] = l
            l
        }
        if (updatesCount[slot] == 0) {
            logPrice[slot] = y
            velocity[slot] = 0.0
            velocityDelta[slot] = 0.0
            velocityZ[slot] = 0.0
            lastTsMs[slot] = timestampMs
            updatesCount[slot] = 1
            return
        }

        val dt = clip((timestampMs - lastTsMs[slot]) / 1000.0, 0.001, 5.0)
        val damp = exp(-gammaV * dt)

        val curP = logPrice[slot]
        val curV = velocity[slot]
        val pPred = curP + dt * curV
        val vPred = damp * curV

        val fp00 = p00[slot] + dt * p10[slot]
        val fp01 = p01[slot] + dt * p11[slot]
        val fp10 = damp * p10[slot]
        val fp11 = damp * p11[slot]

        val dt2 = dt * dt
        val q00 = qPosPerSec * dt + 0.25 * qVelPerSec * dt2 * dt
        val q01 = 0.5 * qVelPerSec * dt2
        val q11 = qVelPerSec * dt

        val pp00 = fp00 + dt * fp01 + q00
        val pp01 = damp * fp01 + q01
        val pp10 = fp10 + dt * fp11 + q01
        val pp11 = damp * fp11 + q11

        val r = y - pPred
        val s = pp00 + rObs
        val k0 = pp00 / (s + EPS)
        val k1 = pp10 / (s + EPS)

        val nextLogP = pPred + k0 * r
        val nextV = vPred + k1 * r
        val nextP00 = max(1e-12, (1.0 - k0) * pp00)
        val nextP01 = (1.0 - k0) * pp01
        val nextP10 = pp10 - k1 * pp00
        val nextP11 = max(1e-12, pp11 - k1 * pp01)
        if (!nextLogP.isFinite() || !nextV.isFinite() || !nextP00.isFinite() || !nextP11.isFinite()) {
            return
        }

        logPrice[slot] = nextLogP
        velocityDelta[slot] = nextV - curV
        velocity[slot] = nextV

        p00[slot] = nextP00
        p01[slot] = nextP01
        p10[slot] = nextP10
        p11[slot] = nextP11
        velocityZ[slot] = nextV / (sqrt(nextP11) + EPS)

        lastTsMs[slot] = max(lastTsMs[slot], timestampMs)
        lastInnovation[slot] = r
        updatesCount[slot] += 1
    }

    fun getFairPrice(slot: Int): Double {
        val lp = logPrice[slot]
        return if (lp != 0.0) exp(lp) else 0.0
    }

    fun getVelocityStd(slot: Int): Double = sqrt(max(1e-12, p11[slot]))

    fun getVelocityZScore(slot: Int): Double = if (updatesCount[slot] < 2) 0.0 else velocityZ[slot]

    fun reset(slot: Int) {
        logPrice[slot] = 0.0
        lastObsLogPrice[slot] = 0.0
        lastObsMicroPrice[slot] = 0.0
        velocity[slot] = 0.0
        velocityDelta[slot] = 0.0
        velocityZ[slot] = 0.0
        p00[slot] = 1e-4
        p01[slot] = 0.0
        p10[slot] = 0.0
        p11[slot] = 1e-4
        lastTsMs[slot] = 0L
        updatesCount[slot] = 0
        lastInnovation[slot] = 0.0
    }
}

/**
 * E2. Zero-Allocation Structural Cross-Exchange Kalman Basis Bank (clamped [-30, +30] bps, > 12 bps outlier guard).
 */
class KalmanBasisBank(private val count: Int = SovereignConfig.PAIR_COUNT) {
    companion object {
        const val MAX_STRUCTURAL_BASIS_RATIO: Double = 0.0030
        const val STALE_BASIS_OUTLIER_RATIO: Double = 0.0012
    }

    private val basisDelta = DoubleArray(count)
    private val initialized = BooleanArray(count)

    fun update(idx: Int, binanceLogPrice: Double, mexcLogPrice: Double): Double {
        if (idx < 0 || idx >= count || !binanceLogPrice.isFinite() || !mexcLogPrice.isFinite() ||
            binanceLogPrice == 0.0 || mexcLogPrice == 0.0
        ) {
            return if (idx in 0 until count) basisDelta[idx] else 0.0
        }
        val rawDiff = binanceLogPrice - mexcLogPrice
        if (!initialized[idx]) {
            if (abs(rawDiff) > MAX_STRUCTURAL_BASIS_RATIO) {
                return basisDelta[idx]
            }
            basisDelta[idx] = clip(rawDiff, -MAX_STRUCTURAL_BASIS_RATIO, MAX_STRUCTURAL_BASIS_RATIO)
            initialized[idx] = true
        } else {
            if (abs(rawDiff - basisDelta[idx]) > STALE_BASIS_OUTLIER_RATIO) {
                return basisDelta[idx]
            }
            basisDelta[idx] = clip(
                0.02 * rawDiff + 0.98 * basisDelta[idx],
                -MAX_STRUCTURAL_BASIS_RATIO,
                MAX_STRUCTURAL_BASIS_RATIO,
            )
        }
        return basisDelta[idx]
    }

    fun decayTowardZero(idx: Int, factor: Double = 0.995): Double {
        if (idx < 0 || idx >= count || !initialized[idx]) return 0.0
        val f = if (factor in 0.0..1.0) factor else 0.995
        basisDelta[idx] *= f
        return basisDelta[idx]
    }

    fun getBasisDelta(idx: Int): Double = if (idx in 0 until count) basisDelta[idx] else 0.0

    fun reset(idx: Int) {
        if (idx in 0 until count) {
            basisDelta[idx] = 0.0
            initialized[idx] = false
        }
    }
}
