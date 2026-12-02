package com.sovereign.protocol.quant

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.MathUtils.clip
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class MacroRegimeState {
    BULLISH_TREND,
    BEARISH_MR,
    NEUTRAL_HOLD,
}

/**
 * Pure Kotlin O(1) Bar1m Indicator Suite & Hysteresis Macro Regime FSM matching Wickra ATR / EMA 1:1.
 * Flat primitive arrays across N = 10 pairs — zero allocations on intra-minute ticks.
 */
class Bar1mIndicatorBank(
    private val count: Int = SovereignConfig.PAIR_COUNT,
    private val atrPeriod: Int = 14,
    private val emaPeriod: Int = 200,
) {
    // Wilder ATR(14) & ATR(5) state
    private val atrCount = IntArray(count)
    private val atrTrSum = DoubleArray(count)
    private val atrPrevClose = DoubleArray(count)
    private val atrValue = DoubleArray(count)
    private val atrReady = BooleanArray(count)

    private val atrFastPeriod = 5
    private val atrFastCount = IntArray(count)
    private val atrFastTrSum = DoubleArray(count)
    private val atrFastPrevClose = DoubleArray(count)
    private val atrFastValue = DoubleArray(count)
    private val atrFastReady = BooleanArray(count)

    val atrSlow1m = DoubleArray(count)
    val atrSlowReady = BooleanArray(count)

    // Standard EMA(200)
    private val emaCount = IntArray(count)
    private val emaSum = DoubleArray(count)
    private val emaValue = DoubleArray(count)
    val emaReady = BooleanArray(count)
    private val emaAlpha: Double = 2.0 / (emaPeriod + 1.0)

    // 6-bar EMA slope history
    private val emaHistory = DoubleArray(count * 6)
    private val emaHistoryHead = IntArray(count)
    private val emaHistoryCount = IntArray(count)
    val ema200Slope = DoubleArray(count)
    val emaSlopeReady = BooleanArray(count)

    // 30-bar log returns ring
    private val returnsCap = 30
    private val returnsRing = DoubleArray(count * returnsCap)
    private val returnsHead = IntArray(count)
    private val returnsCount = IntArray(count)
    val realizedSigma = DoubleArray(count)

    // BB(20, 2.0) ring
    private val bbCap = 20
    private val bbRing = DoubleArray(count * bbCap)
    private val bbHead = IntArray(count)
    private val bbCount = IntArray(count)
    val bbReady = BooleanArray(count)
    val sma20 = DoubleArray(count)
    val std20 = DoubleArray(count)
    val bbLower = DoubleArray(count)
    val bbUpper = DoubleArray(count)
    val bbWidth = DoubleArray(count)
    val bbWidthSlow = DoubleArray(count)

    // Current bar builder
    private val lastClose = DoubleArray(count)
    private val currentBucketMs = LongArray(count)
    private val lastFinalizedBucketMs = LongArray(count)
    private val barHigh = DoubleArray(count)
    private val barLow = DoubleArray(count)
    private val barClose = DoubleArray(count)

    // Outputs written during evaluate()
    val regime = Array(count) { MacroRegimeState.NEUTRAL_HOLD }
    val macroTrendBullish = BooleanArray(count)
    val bandRatio = DoubleArray(count) { 0.00025 }
    val trendElasticity = DoubleArray(count) { 0.65 }
    val squeezeIntensity = DoubleArray(count)

    fun seedCandle(idx: Int, high: Double, low: Double, close: Double, candleTsMs: Long): Double? {
        if (idx !in 0 until count || !close.isFinite() || close <= 0.0 || candleTsMs <= 0L) {
            return getAtr1m(idx)
        }
        val bucket = (candleTsMs / 60_000L) * 60_000L
        if (lastFinalizedBucketMs[idx] > 0L && bucket <= lastFinalizedBucketMs[idx]) {
            return getAtr1m(idx)
        }
        val safeHigh = if (high.isFinite() && high > 0.0) high else close
        val safeLow = if (low.isFinite() && low > 0.0) low else close
        val h = max(safeHigh, max(safeLow, close))
        val l = min(safeHigh, min(safeLow, close))
        finalizeBar(idx, h, l, close, bucket)
        currentBucketMs[idx] = bucket
        barHigh[idx] = h
        barLow[idx] = l
        barClose[idx] = close
        return getAtr1m(idx)
    }

    fun onTick(idx: Int, price: Double, timestampMs: Long) {
        if (idx !in 0 until count || !price.isFinite() || price <= 0.0 || timestampMs <= 0L) return
        val bucket = (timestampMs / 60_000L) * 60_000L
        val curBucket = currentBucketMs[idx]
        if (curBucket == 0L) {
            currentBucketMs[idx] = bucket
            barHigh[idx] = price
            barLow[idx] = price
            barClose[idx] = price
            return
        }
        if (bucket > curBucket) {
            if (barClose[idx] > 0.0) {
                finalizeBar(idx, barHigh[idx], barLow[idx], barClose[idx], curBucket)
            }
            currentBucketMs[idx] = bucket
            barHigh[idx] = price
            barLow[idx] = price
            barClose[idx] = price
        } else if (bucket == curBucket) {
            if (price > barHigh[idx]) barHigh[idx] = price
            if (price < barLow[idx]) barLow[idx] = price
            barClose[idx] = price
        }
    }

    private fun finalizeBar(idx: Int, high: Double, low: Double, close: Double, bucketMs: Long) {
        if (bucketMs <= lastFinalizedBucketMs[idx]) return
        val h = max(high, max(low, close))
        val l = min(high, min(low, close))

        if (lastClose[idx] > 0.0 && close > 0.0) {
            pushReturn(idx, ln(close / lastClose[idx]))
            realizedSigma[idx] = computeReturnsStdDev(idx)
        }
        lastClose[idx] = close

        updateAtr14(idx, h, l, close)
        updateAtrFast(idx, h, l, close)
        if (atrReady[idx] && atrValue[idx] > 0.0) {
            atrSlow1m[idx] = if (!atrSlowReady[idx]) {
                atrSlowReady[idx] = true
                atrValue[idx]
            } else {
                0.04 * atrValue[idx] + 0.96 * atrSlow1m[idx]
            }
        }

        val nextEma = updateEma(idx, close)
        if (nextEma != null && nextEma.isFinite()) {
            recordEma(idx, nextEma)
        }
        recomputeSlopeCache(idx)
        recordBollingerClose(idx, close)
        if (bbCount[idx] == bbCap && bbWidth[idx] > 0.0) {
            bbWidthSlow[idx] = if (bbWidthSlow[idx] == 0.0) {
                bbWidth[idx]
            } else {
                0.04 * bbWidth[idx] + 0.96 * bbWidthSlow[idx]
            }
        }
        lastFinalizedBucketMs[idx] = bucketMs
    }

    private fun updateAtr14(idx: Int, h: Double, l: Double, c: Double) {
        val cnt = atrCount[idx]
        val tr = if (cnt == 0) {
            h - l
        } else {
            val prevC = atrPrevClose[idx]
            max(h - l, max(kotlin.math.abs(h - prevC), kotlin.math.abs(l - prevC)))
        }
        atrPrevClose[idx] = c
        val nextCnt = cnt + 1
        atrCount[idx] = nextCnt
        if (nextCnt < atrPeriod) {
            atrTrSum[idx] += tr
        } else if (nextCnt == atrPeriod) {
            atrTrSum[idx] += tr
            atrValue[idx] = atrTrSum[idx] / atrPeriod.toDouble()
            atrReady[idx] = true
        } else {
            atrValue[idx] = (atrValue[idx] * (atrPeriod - 1) + tr) / atrPeriod.toDouble()
        }
    }

    private fun updateAtrFast(idx: Int, h: Double, l: Double, c: Double) {
        val cnt = atrFastCount[idx]
        val tr = if (cnt == 0) {
            h - l
        } else {
            val prevC = atrFastPrevClose[idx]
            max(h - l, max(kotlin.math.abs(h - prevC), kotlin.math.abs(l - prevC)))
        }
        atrFastPrevClose[idx] = c
        val nextCnt = cnt + 1
        atrFastCount[idx] = nextCnt
        if (nextCnt < atrFastPeriod) {
            atrFastTrSum[idx] += tr
        } else if (nextCnt == atrFastPeriod) {
            atrFastTrSum[idx] += tr
            atrFastValue[idx] = atrFastTrSum[idx] / atrFastPeriod.toDouble()
            atrFastReady[idx] = true
        } else {
            atrFastValue[idx] = (atrFastValue[idx] * (atrFastPeriod - 1) + tr) / atrFastPeriod.toDouble()
        }
    }

    private fun updateEma(idx: Int, close: Double): Double? {
        val nextCnt = emaCount[idx] + 1
        emaCount[idx] = nextCnt
        return if (nextCnt < emaPeriod) {
            emaSum[idx] += close
            null
        } else if (nextCnt == emaPeriod) {
            emaSum[idx] += close
            val v = emaSum[idx] / emaPeriod.toDouble()
            emaValue[idx] = v
            emaReady[idx] = true
            v
        } else {
            val v = emaAlpha * close + (1.0 - emaAlpha) * emaValue[idx]
            emaValue[idx] = v
            v
        }
    }

    private fun recordEma(idx: Int, valEma: Double) {
        val base = idx * 6
        val cnt = emaHistoryCount[idx]
        if (cnt == 6) {
            val h = emaHistoryHead[idx]
            emaHistory[base + h] = valEma
            emaHistoryHead[idx] = (h + 1) % 6
        } else {
            val tail = (emaHistoryHead[idx] + cnt) % 6
            emaHistory[base + tail] = valEma
            emaHistoryCount[idx] = cnt + 1
        }
    }

    private fun recomputeSlopeCache(idx: Int) {
        val cnt = emaHistoryCount[idx]
        if (!emaReady[idx] || cnt == 0) {
            emaSlopeReady[idx] = false
            ema200Slope[idx] = 0.0
            return
        }
        if (cnt < 2) {
            emaSlopeReady[idx] = true
            ema200Slope[idx] = 0.0
            return
        }
        val oldest = emaHistory[idx * 6 + emaHistoryHead[idx]]
        ema200Slope[idx] = emaValue[idx] - oldest
        emaSlopeReady[idx] = true
    }

    private fun pushReturn(idx: Int, r: Double) {
        if (!r.isFinite()) return
        val base = idx * returnsCap
        val cnt = returnsCount[idx]
        if (cnt == returnsCap) {
            val h = returnsHead[idx]
            returnsRing[base + h] = r
            returnsHead[idx] = (h + 1) % returnsCap
        } else {
            val tail = (returnsHead[idx] + cnt) % returnsCap
            returnsRing[base + tail] = r
            returnsCount[idx] = cnt + 1
        }
    }

    private fun computeReturnsStdDev(idx: Int): Double {
        val cnt = returnsCount[idx]
        if (cnt < 2) return 0.0
        val base = idx * returnsCap
        val h = returnsHead[idx]
        var sum = 0.0
        for (i in 0 until cnt) {
            sum += returnsRing[base + (h + i) % returnsCap]
        }
        val mean = sum / cnt.toDouble()
        var sqDiff = 0.0
        for (i in 0 until cnt) {
            val d = returnsRing[base + (h + i) % returnsCap] - mean
            sqDiff += d * d
        }
        return sqrt(sqDiff / (cnt - 1).toDouble())
    }

    private fun recordBollingerClose(idx: Int, close: Double) {
        if (!close.isFinite() || close <= 0.0) return
        val base = idx * bbCap
        val cnt = bbCount[idx]
        if (cnt == bbCap) {
            val h = bbHead[idx]
            bbRing[base + h] = close
            bbHead[idx] = (h + 1) % bbCap
        } else {
            val tail = (bbHead[idx] + cnt) % bbCap
            bbRing[base + tail] = close
            bbCount[idx] = cnt + 1
        }
        if (bbCount[idx] < bbCap) {
            bbReady[idx] = false
            sma20[idx] = 0.0
            std20[idx] = 0.0
            bbLower[idx] = 0.0
            bbUpper[idx] = 0.0
            bbWidth[idx] = 0.0
            return
        }
        var sum = 0.0
        for (i in 0 until bbCap) sum += bbRing[base + i]
        val s20 = sum / bbCap.toDouble()
        var sq = 0.0
        for (i in 0 until bbCap) {
            val d = bbRing[base + i] - s20
            sq += d * d
        }
        val sd = sqrt(sq / bbCap.toDouble())
        val up = s20 + 2.0 * sd
        val lo = s20 - 2.0 * sd
        sma20[idx] = s20
        std20[idx] = sd
        bbUpper[idx] = up
        bbLower[idx] = lo
        bbWidth[idx] = if (s20 > 0.0) (up - lo) / s20 else 0.0
        bbReady[idx] = true
    }

    fun getAtr1m(idx: Int): Double? = if (idx in 0 until count && atrReady[idx]) atrValue[idx] else null
    fun getAtr1mPrimitive(idx: Int): Double = if (idx in 0 until count && atrReady[idx]) atrValue[idx] else Double.NaN
    fun getAtrFast1m(idx: Int): Double? = if (idx in 0 until count && atrFastReady[idx]) atrFastValue[idx] else null
    fun getAtrSlow1m(idx: Int): Double? = if (idx in 0 until count && atrSlowReady[idx]) atrSlow1m[idx] else null
    fun getEma200(idx: Int): Double? = if (idx in 0 until count && emaReady[idx]) emaValue[idx] else null

    fun getMacroZScore(idx: Int, livePrice: Double): Double {
        if (!emaReady[idx] || emaValue[idx] <= 0.0 || !livePrice.isFinite() || livePrice <= 0.0) return 0.0
        val ema200 = emaValue[idx]
        val slope = if (emaSlopeReady[idx]) ema200Slope[idx] else 0.0
        val atrVal = if (atrReady[idx] && atrValue[idx] > 0.0) atrValue[idx] / max(livePrice, 1e-12) else 0.004
        val sigmaAtr = max(0.0015, atrVal)
        val d = clip(ln(livePrice / ema200) / (2.5 * sigmaAtr), -2.0, 2.0)
        val s = clip((slope / ema200) / (0.25 * sigmaAtr), -2.0, 2.0)
        return 0.70 * d + 0.30 * s
    }

    fun getSqueezeIntensity(idx: Int, livePrice: Double, rhoSigma: Double = 1.0): Double {
        if (bbCount[idx] != bbCap || !atrReady[idx] || !atrFastReady[idx] || !atrSlowReady[idx] ||
            bbWidthSlow[idx] <= 0.0 || !livePrice.isFinite() || livePrice <= 0.0
        ) {
            return 0.0
        }
        val rBb = bbWidth[idx] / max(bbWidthSlow[idx], 0.0004)
        val rAtr = atrFastValue[idx] / max(atrSlow1m[idx], 0.0002 * livePrice)
        val compBb = clip((1.0 - rBb) / 0.55, 0.0, 1.0)
        val compAtr = clip((1.0 - rAtr) / 0.50, 0.0, 1.0)
        val rhoSafe = if (rhoSigma.isFinite()) rhoSigma else 1.0
        val gCalm = clip((1.40 - rhoSafe) / 0.40, 0.0, 1.0)
        return clip(sqrt(compBb * compAtr) * gCalm, 0.0, 1.0)
    }

    /**
     * Evaluates 3-State Hysteresis Macro Regime FSM & Squeeze Intensity cleanly into primitive arrays.
     */
    fun evaluateInto(idx: Int, livePrice: Double, rhoSigma: Double = 1.0) {
        squeezeIntensity[idx] = getSqueezeIntensity(idx, livePrice, rhoSigma)
        if (!emaReady[idx] || !livePrice.isFinite() || livePrice <= 0.0) {
            regime[idx] = MacroRegimeState.NEUTRAL_HOLD
            macroTrendBullish[idx] = false
            bandRatio[idx] = 0.00025
            trendElasticity[idx] = 0.65
            return
        }
        val ema200 = emaValue[idx]
        val slope = if (emaSlopeReady[idx]) ema200Slope[idx] else 0.0
        val atrRatio = if (atrReady[idx] && atrValue[idx] > 0.0) atrValue[idx] / max(ema200, 1e-8) else 0.0
        val bRatio = max(0.00025, 0.25 * atrRatio)
        val slopeDeadband = ema200 * 0.00005

        when {
            livePrice >= ema200 * (1.0 + bRatio) && slope >= 0.0 -> regime[idx] = MacroRegimeState.BULLISH_TREND
            livePrice <= ema200 * (1.0 - bRatio) || slope < -slopeDeadband -> regime[idx] = MacroRegimeState.BEARISH_MR
            regime[idx] == MacroRegimeState.NEUTRAL_HOLD -> regime[idx] = MacroRegimeState.BEARISH_MR
        }

        val zMacro = getMacroZScore(idx, livePrice)
        macroTrendBullish[idx] = regime[idx] == MacroRegimeState.BULLISH_TREND
        bandRatio[idx] = bRatio
        trendElasticity[idx] = 0.30 + 0.70 / (1.0 + exp(-2.2 * zMacro))
    }

    fun reset(idx: Int) {
        atrCount[idx] = 0
        atrTrSum[idx] = 0.0
        atrPrevClose[idx] = 0.0
        atrValue[idx] = 0.0
        atrReady[idx] = false
        atrFastCount[idx] = 0
        atrFastTrSum[idx] = 0.0
        atrFastPrevClose[idx] = 0.0
        atrFastValue[idx] = 0.0
        atrFastReady[idx] = false
        atrSlow1m[idx] = 0.0
        atrSlowReady[idx] = false
        emaCount[idx] = 0
        emaSum[idx] = 0.0
        emaValue[idx] = 0.0
        emaReady[idx] = false
        emaHistoryHead[idx] = 0
        emaHistoryCount[idx] = 0
        ema200Slope[idx] = 0.0
        emaSlopeReady[idx] = false
        returnsHead[idx] = 0
        returnsCount[idx] = 0
        realizedSigma[idx] = 0.0
        bbHead[idx] = 0
        bbCount[idx] = 0
        bbReady[idx] = false
        sma20[idx] = 0.0
        std20[idx] = 0.0
        bbLower[idx] = 0.0
        bbUpper[idx] = 0.0
        bbWidth[idx] = 0.0
        bbWidthSlow[idx] = 0.0
        lastClose[idx] = 0.0
        currentBucketMs[idx] = 0L
        lastFinalizedBucketMs[idx] = 0L
        barHigh[idx] = 0.0
        barLow[idx] = 0.0
        barClose[idx] = 0.0
        regime[idx] = MacroRegimeState.NEUTRAL_HOLD
        macroTrendBullish[idx] = false
        bandRatio[idx] = 0.00025
        trendElasticity[idx] = 0.65
        squeezeIntensity[idx] = 0.0
    }
}
