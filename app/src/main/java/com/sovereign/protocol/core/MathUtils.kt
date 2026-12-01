package com.sovereign.protocol.core

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.round

/**
 * Pure zero-allocation scalar math utilities matching TypeScript / IEEE-754 behavior 1:1.
 */
object MathUtils {
    const val EPS: Double = 1e-12
    val LN2: Double = kotlin.math.ln(2.0)
    val SQRT2: Double = kotlin.math.sqrt(2.0)

    enum class TickRoundMode { FLOOR, CEIL, NEAREST }

    @JvmStatic
    fun clip(value: Double, min: Double, max: Double): Double {
        if (!value.isFinite()) return min
        return when {
            value < min -> min
            value > max -> max
            else -> value
        }
    }

    @JvmStatic
    fun finiteOr(value: Double, fallback: Double): Double =
        if (value.isFinite()) value else fallback

    @JvmStatic
    fun sigmoid(x: Double): Double {
        val clamped = clip(x, -40.0, 40.0)
        return 1.0 / (1.0 + exp(-clamped))
    }

    @JvmStatic
    fun roundToTick(price: Double, tickSize: Double, mode: TickRoundMode = TickRoundMode.NEAREST): Double {
        if (!price.isFinite() || price <= 0.0) return 0.0
        val step = if (tickSize.isFinite() && tickSize > 0.0) tickSize else 0.0001
        val scaled = price / step
        val units = when (mode) {
            TickRoundMode.FLOOR -> floor(scaled + 1e-9)
            TickRoundMode.CEIL -> ceil(scaled - 1e-9)
            TickRoundMode.NEAREST -> round(scaled)
        }
        val raw = units * step
        return round(raw * 1e10) / 1e10
    }

    @JvmStatic
    fun roundToStep(amount: Double, stepSize: Double): Double {
        if (!amount.isFinite() || amount <= 0.0) return 0.0
        val step = if (stepSize.isFinite() && stepSize > 0.0) stepSize else 0.000001
        val units = floor(amount / step + 1e-9)
        val raw = units * step
        return round(raw * 1e10) / 1e10
    }

    /**
     * Abramowitz & Stegun 7.1.26 rational erfc(x) approximation (max error < 1.5e-7), zero allocation.
     */
    fun erfcApprox(x: Double): Double {
        if (!x.isFinite()) return if (x > 0.0) 0.0 else 2.0
        if (x < 0.0) return 2.0 - erfcApprox(-x)
        if (x == 0.0) return 1.0
        val p = 0.3275911
        val a1 = 0.254829592
        val a2 = -0.284496736
        val a3 = 1.421413741
        val a4 = -1.453152027
        val a5 = 1.061405429
        val t = 1.0 / (1.0 + p * x)
        val poly = (((((a5 * t + a4) * t + a3) * t + a2) * t + a1) * t)
        val valRes = poly * exp(-x * x)
        return valRes.coerceIn(0.0, 2.0)
    }

    fun computeTickSizeBps(tickSize: Double, referencePrice: Double): Double {
        if (!tickSize.isFinite() || tickSize <= 0.0 || !referencePrice.isFinite() || referencePrice <= 0.0) {
            return Double.POSITIVE_INFINITY
        }
        return (tickSize / referencePrice) * 1e4
    }
}
