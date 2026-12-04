package com.sovereign.protocol.config

import androidx.compose.runtime.Immutable
import com.sovereign.protocol.engine.PositionUiSnapshot
import com.sovereign.protocol.quant.MacroRegimeState
import com.sovereign.protocol.quant.SupervisorRegime
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

enum class EntryGateRegime(val code: Int, val label: String) {
    RANGING(0, "RANGING"),
    TRENDING_UP(1, "TRENDING_UP"),
    AVALANCHE(2, "AVALANCHE"),
    ;

    companion object {
        fun fromCode(code: Int): EntryGateRegime = when (code) {
            TRENDING_UP.code -> TRENDING_UP
            AVALANCHE.code -> AVALANCHE
            else -> RANGING
        }
    }
}

enum class TelemetryHealthLevel {
    OPTIMAL,
    WARNING,
    CRITICAL,
}

@Immutable
data class RestingQuoteUiSnapshot(
    val symbol: String,
    val baseAsset: String,
    val side: String,
    val price: Double,
    val amount: Double,
    val notionalUsdt: Double,
    val qAhead: Double = 0.0,
    val fillProbability: Double = 0.0,
    val state: String = "OPEN",
    val reason: String = "MAKER_BID",
    val source: String = "MAKER_EXECUTOR",
)

/**
 * Immutable Single-Source-of-Truth (SSOT) telemetry state for the 3-tier Cockpit UI and top header.
 * Execution ratios (fillRatePct, cancelToFillRatio, adverseCancelRatePct) come directly from C++
 * KernelState when the native kernel is active, and are computed once here otherwise.
 */
@Immutable
data class DataState(
    // Top Header Minimal Readiness Progress Indicator
    val connected: Boolean = false,
    val liveTrading: Boolean = false,
    val readinessMetCount: Int = 0,
    val readinessTotalCount: Int = 10,
    val readyForLiveCapital: Boolean = false,

    // Tier 1 (Top): Total Equity, Net PnL, Drawdown, Kernel Status (EXPLOIT vs BENIGN vs AVALANCHE)
    val totalEquityUsdt: Double = 10.0,
    val freeUsdt: Double = 10.0,
    val lockedUsdt: Double = 0.0,
    val spotAssetsUsdt: Double = 0.0,
    val netPnlUsdt: Double = 0.0,
    val netPnlPct: Double = 0.0,
    val drawdownPct: Double = 0.0,
    val kernelStatus: String = "BENIGN",
    val kernelStatusCode: Int = 0,
    val circuitBreakerTriggered: Boolean = false,
    val halted: Boolean = false,
    val conservationDeltaUsd: Double = 0.0,
    val accountingInvariantOk: Boolean = true,

    // Tier 2 (Middle): Brain Metrics (HMM State, Beliefs, RLS Edge, Entropy, Surprise)
    val hmmRegime: SupervisorRegime = SupervisorRegime.RANGING,
    val hmmTrendingBelief: Float = 0.30f,
    val hmmRangingBelief: Float = 0.55f,
    val hmmToxicBelief: Float = 0.15f,
    val rlsEdgeLcb: Double = 0.0,
    val flowEntropy: Double = 1.0,
    val klSurprise: Double = 0.0,
    val nextSupervisorRunInSec: Int = 5,

    // Tier 3 (Bottom): Unified Execution Telemetry (SSOT) + Dynamic Entry Gate Config
    val totalOrdersPlaced: Int = 0,
    val totalFilledOrders: Int = 0,
    val fillRatePct: Double = 0.0,
    val cancelToFillRatio: Double = 0.0,
    val adverseCancels: Int = 0,
    val adverseCancelRatePct: Double = 0.0,
    val activeSlotCount: Int = 0,
    val maxSlots: Int = 1,
    val gateTelemetry: SovereignGateTelemetry = SovereignGateTelemetry(),

    // Hardware Link, Affinity & Root Optimization Telemetry (Off-Hot-Path)
    val hardwareTelemetry: HardwareTelemetryState = HardwareTelemetryState(),

    // Zero-Lag Direct FastBrainActor + C++ Matrix Positions & Resting Quotes
    val positions: List<PositionUiSnapshot> = emptyList(),
    val restingQuotes: List<RestingQuoteUiSnapshot> = emptyList(),
)

@Immutable
data class HardwareTelemetryState(
    val hasWifiTelemetry: Boolean = false,
    val wifiConnected: Boolean = false,
    val is5Ghz: Boolean = false,
    val rssiDbm: Int = 0,
    val linkSpeedMbps: Int = 0,
    val rxDropDelta: Long = 0L,
    val maxTempC: Double = 0.0,
    val rootAvailable: Boolean = false,
    val rootOptimized: Boolean = false,
    val a76Pinned: Boolean = false,
    val powerSaveOff: Boolean = false,
    val proactiveShieldActive: Boolean = false,
    val shieldReason: String? = null,
    val congestionControl: String = "cubic",
    val wifiLockHeld: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val lastRootError: String? = null,
)

/**
 * Immutable UI/JNI snapshot of the Sovereign dynamic quoting entry gates for a pair or active portfolio.
 */
@Immutable
data class SovereignGateTelemetry(
    val dynamicMinSpreadBps: Double = 1.50,
    val effectiveLeadFloorBps: Double = -3.50,
    val clampedKellyNotional: Double = 0.0,
    val cappedKellyFraction: Double = 0.25,
    val flowEntropy: Double = 1.0,
    val vpin: Double = 0.0,
    val phiOu: Double = 0.72,
    val entryRegime: EntryGateRegime = EntryGateRegime.RANGING,
    val maxSlots: Int = 1,
)

/**
 * Zero-allocation Float32/Double entry gate math matching C++20 `cpp/include/entry_gates.hpp` 1:1.
 * Strict invariants:
 * - 100% Spot-Only (1x, zero shorting)
 * - 0% postOnly LIMIT_MAKER entries with allowTickImprove = false
 * - Dynamic tickSize from MEXC exchangeInfo & $5.00 minNotional enforcement
 */
object SovereignTelemetryConfig {
    const val BASE_AS_BPS: Float = 0.75f
    const val VPIN_SLOPE_BPS: Float = 2.00f
    const val VPIN_HINGE: Float = 0.35f
    const val ENTROPY_HINGE: Float = 0.50f
    const val RELAX_ALPHA: Float = 0.45f
    const val MIN_ENTROPY_RELAX: Float = 0.55f
    const val RANGING_PHI_OU_MAX: Float = 0.992f

    const val TIER1_SPREAD_FLOOR_BPS: Float = 0.0015f
    const val TIER2_SPREAD_FLOOR_MAX_BPS: Float = 3.00f
    const val QUARTER_KELLY_SHRINKAGE: Float = 0.25f
    const val KELLY_P_BAYES_CAP: Float = 0.50f
    const val MIN_ORDER_NOTIONAL_USDT: Double = 5.00
    const val MIN_ELIGIBLE_EQUITY_USDT: Double = 5.00
    const val HARDCODED_SLOT_NOTIONAL_USDT: Double = 5.05
    const val TWO_SLOT_EQUITY_USDT: Double = 11.40
    const val MAX_STOP_LOSS_RATIO: Double = 0.0045
    const val VPIN_BACKOFF_BASE_MS: Double = 80.0
    const val VPIN_BACKOFF_SLOPE: Double = 5.5
    const val VPIN_BACKOFF_HINGE: Double = 0.45

    fun computeVpinBackoffMs(vpin: Float): Long {
        val v = clampUnit(vpin).toDouble()
        val excess = max(0.0, v - VPIN_BACKOFF_HINGE)
        return kotlin.math.round(VPIN_BACKOFF_BASE_MS * kotlin.math.exp(VPIN_BACKOFF_SLOPE * excess)).toLong()
    }

    fun clampUnit(v: Float): Float {
        if (!v.isFinite()) return 0.0f
        return min(1.0f, max(0.0f, v))
    }

    fun classifyEntryRegime(
        kernelRegimeCode: Int,
        phiOu: Float,
    ): EntryGateRegime = when {
        kernelRegimeCode == 2 -> EntryGateRegime.AVALANCHE
        phiOu.isFinite() && phiOu < RANGING_PHI_OU_MAX -> EntryGateRegime.RANGING
        else -> EntryGateRegime.TRENDING_UP
    }

    /**
     * Derives OU-equivalent persistence proxy phi_ou from Kotlin supervisor/bar regime
     * when running on the JVM fallback path (native C++20 provides exact EW-RLS phi_ou directly).
     */
    fun derivePhiOuProxy(
        supervisorRegime: SupervisorRegime,
        macroRegime: MacroRegimeState,
        trendElasticity: Double,
    ): Float = when {
        supervisorRegime == SupervisorRegime.TOXIC_HALT -> 0.996f
        supervisorRegime == SupervisorRegime.TRENDING ||
            (macroRegime == MacroRegimeState.BULLISH_TREND && trendElasticity >= 0.90) ||
            trendElasticity >= 0.98 -> 0.994f
        else -> {
            val e = if (trendElasticity.isFinite()) trendElasticity.toFloat() else 0.65f
            min(0.985f, max(0.55f, 0.70f + 0.25f * e))
        }
    }

    fun classifyKotlinEntryRegime(
        supervisorRegime: SupervisorRegime,
        macroRegime: MacroRegimeState,
        toxicVeto: Boolean,
        phiOu: Float,
    ): EntryGateRegime = when {
        supervisorRegime == SupervisorRegime.TOXIC_HALT || toxicVeto -> EntryGateRegime.AVALANCHE
        phiOu < RANGING_PHI_OU_MAX && supervisorRegime != SupervisorRegime.TRENDING -> EntryGateRegime.RANGING
        macroRegime == MacroRegimeState.BEARISH_MR && phiOu < RANGING_PHI_OU_MAX -> EntryGateRegime.RANGING
        else -> EntryGateRegime.TRENDING_UP
    }

    fun computeSpreadBps(bestBid: Float, bestAsk: Float, midPrice: Float): Float {
        if (!bestBid.isFinite() || !bestAsk.isFinite() || !midPrice.isFinite() ||
            bestBid <= 0.0f || bestAsk < bestBid || midPrice <= 0.0f
        ) {
            return 0.0f
        }
        if (bestAsk == bestBid) return 0.0f
        return ((bestAsk - bestBid) / midPrice) * 10000.0f
    }

    /**
     * Dynamic Flow-Entropy-Coupled Breakeven Spread Gate (Float32):
     * - Tier-1 (BTC=0, ETH=1): floor lowered to 0.01 bps for 0.00 bps locked markets when OFI & Lead clean.
     * - Tier-2: clamped to max SprFloor = 3.00 bps (prevents AVAX tick/multiplier explosion).
     */
    fun computeDynamicMinSpreadBps(
        tickSize: Float,
        midPrice: Float,
        vpin: Float,
        flowEntropy: Float,
        phiOu: Float,
        baseAsBps: Float = BASE_AS_BPS,
        vpinSlopeBps: Float = VPIN_SLOPE_BPS,
        symIdx: Int = -1,
    ): Float {
        if (symIdx == 0 || symIdx == 1) {
            return TIER1_SPREAD_FLOOR_BPS
        }
        val vpinC = clampUnit(vpin)
        val entropyC = clampUnit(flowEntropy)
        val tickBps = if (tickSize > 0.0f && midPrice > 0.0f) (tickSize / midPrice) * 10000.0f else 0.0f
        val cAsBps = baseAsBps + vpinSlopeBps * max(0.0f, vpinC - VPIN_HINGE)
        val entropyRelax = if (phiOu.isFinite() && phiOu < RANGING_PHI_OU_MAX) {
            max(MIN_ENTROPY_RELAX, 1.0f - RELAX_ALPHA * max(0.0f, entropyC - ENTROPY_HINGE))
        } else {
            1.0f
        }
        val rawFloor = max(tickBps, 2.0f * cAsBps * entropyRelax)
        return min(rawFloor, TIER2_SPREAD_FLOOR_MAX_BPS)
    }

    fun assetBaseAsBps(symIdx: Int): Float = when (symIdx) {
        0, 1 -> 0.0015f // Tier-1 ultra-liquid majors (BTC, ETH): 0.0015 bps floor
        4 -> 0.080f     // Tier-1.5 major (BNB): tightened calm floor, capped <= 3.00 bps
        else -> BASE_AS_BPS
    }

    fun assetVpinSlopeBps(symIdx: Int): Float = when (symIdx) {
        0, 1 -> 0.0f
        4 -> 0.50f
        else -> VPIN_SLOPE_BPS
    }

    fun evaluateSpreadEntryGate(
        bestBid: Double,
        bestAsk: Double,
        tickSize: Double,
        vpin: Float,
        flowEntropy: Float,
        phiOu: Float,
        dynamicMinSpreadBpsOut: DoubleArray? = null,
        symIdx: Int = -1,
        ofiLeadClean: Boolean = true,
    ): Boolean {
        if (symIdx >= 0) {
            return evaluateSpreadEntryGateForSymbol(
                symIdx = symIdx,
                bestBid = bestBid,
                bestAsk = bestAsk,
                tickSize = tickSize,
                vpin = vpin,
                flowEntropy = flowEntropy,
                phiOu = phiOu,
                dynamicMinSpreadBpsOut = dynamicMinSpreadBpsOut,
                ofiLeadClean = ofiLeadClean,
            )
        }
        if (!bestBid.isFinite() || !bestAsk.isFinite() || !tickSize.isFinite() ||
            bestBid <= 0.0 || bestAsk <= bestBid || tickSize <= 0.0
        ) {
            return false
        }
        val bF = bestBid.toFloat()
        val aF = bestAsk.toFloat()
        val tF = tickSize.toFloat()
        val midF = 0.5f * (bF + aF)
        val spreadBpsF = computeSpreadBps(bF, aF, midF)
        val dynMinBpsF = computeDynamicMinSpreadBps(tF, midF, vpin, flowEntropy, phiOu, BASE_AS_BPS, VPIN_SLOPE_BPS, -1)
        val physicalOneTick = (bestAsk - bestBid) >= (tickSize * 0.99)
        return physicalOneTick && !(spreadBpsF < (dynMinBpsF - 0.0001f))
    }

    fun evaluateSpreadEntryGateForSymbol(
        symIdx: Int,
        bestBid: Double,
        bestAsk: Double,
        tickSize: Double,
        vpin: Float,
        flowEntropy: Float,
        phiOu: Float,
        dynamicMinSpreadBpsOut: DoubleArray? = null,
        ofiLeadClean: Boolean = true,
    ): Boolean {
        if (!bestBid.isFinite() || !bestAsk.isFinite() || !tickSize.isFinite() ||
            bestBid <= 0.0 || bestAsk < bestBid || tickSize <= 0.0
        ) {
            if (dynamicMinSpreadBpsOut != null && symIdx in dynamicMinSpreadBpsOut.indices) {
                dynamicMinSpreadBpsOut[symIdx] = 0.0
            }
            return false
        }
        val isTier1 = (symIdx == 0 || symIdx == 1)
        val isLocked = (bestAsk == bestBid)
        val bF = bestBid.toFloat()
        val aF = bestAsk.toFloat()
        val tF = tickSize.toFloat()
        val midF = 0.5f * (bF + aF)
        val spreadBpsF = computeSpreadBps(bF, aF, midF)
        val dynMinBpsF = computeDynamicMinSpreadBps(
            tickSize = tF,
            midPrice = midF,
            vpin = vpin,
            flowEntropy = flowEntropy,
            phiOu = phiOu,
            baseAsBps = assetBaseAsBps(symIdx),
            vpinSlopeBps = assetVpinSlopeBps(symIdx),
            symIdx = symIdx,
        )
        if (dynamicMinSpreadBpsOut != null && symIdx in dynamicMinSpreadBpsOut.indices) {
            dynamicMinSpreadBpsOut[symIdx] = dynMinBpsF.toDouble()
        }
        if (isLocked) {
            return isTier1 && ofiLeadClean
        }
        val physicalOneTick = (bestAsk - bestBid) >= (tickSize * 0.99)
        if (!(physicalOneTick || isTier1)) return false
        return !(spreadBpsF < (dynMinBpsF - 0.0001f))
    }

    /**
     * toxic_lead_floor_bps = 1.5 + 2.0 * (1.0 - vpin)
     */
    fun computeToxicLeadFloorBps(vpin: Float): Float {
        val vpinC = clampUnit(vpin)
        return 1.5f + 2.0f * (1.0f - vpinC)
    }

    /**
     * Signed effective lead drift threshold (bps):
     * - RANGING: -toxic_lead_floor_bps
     * - TRENDING_UP / AVALANCHE: 0.0f (strict lead_drift_bps > 0.0f)
     */
    fun computeEffectiveLeadFloorBps(regime: EntryGateRegime, vpin: Float): Float =
        if (regime == EntryGateRegime.RANGING) -computeToxicLeadFloorBps(vpin) else 0.0f

    fun isLeadDriftPermitted(
        regime: EntryGateRegime,
        leadDriftBps: Float,
        vpin: Float,
        effectiveLeadFloorBpsOut: DoubleArray? = null,
        symIdx: Int = 0,
    ): Boolean {
        val effFloor = computeEffectiveLeadFloorBps(regime, vpin)
        if (effectiveLeadFloorBpsOut != null && symIdx in effectiveLeadFloorBpsOut.indices) {
            effectiveLeadFloorBpsOut[symIdx] = effFloor.toDouble()
        }
        if (!leadDriftBps.isFinite()) return false
        return if (regime == EntryGateRegime.RANGING) {
            leadDriftBps >= effFloor
        } else {
            leadDriftBps > 0.0f
        }
    }

    fun isRangingLeadDriftPermitted(
        regime: EntryGateRegime,
        leadDriftBps: Float,
        vpin: Float,
        ofiNorm: Float,
        effectiveLeadFloorBpsOut: DoubleArray? = null,
        symIdx: Int = 0,
    ): Boolean {
        var effFloor = computeEffectiveLeadFloorBps(regime, vpin)
        if (regime == EntryGateRegime.RANGING && vpin < 0.65f && ofiNorm >= -0.05f) {
            effFloor = min(effFloor, -4.00f)
        }
        if (effectiveLeadFloorBpsOut != null && symIdx in effectiveLeadFloorBpsOut.indices) {
            effectiveLeadFloorBpsOut[symIdx] = effFloor.toDouble()
        }
        if (!leadDriftBps.isFinite()) return false
        return if (regime == EntryGateRegime.RANGING) {
            leadDriftBps >= effFloor
        } else {
            leadDriftBps > 0.0f
        }
    }

    fun computeCappedKellyFraction(rawKelly: Float, pBayes: Float): Float {
        val pC = clampUnit(pBayes)
        val rawNonNeg = if (rawKelly.isFinite()) max(0.0f, rawKelly) else 0.0f
        val quarterKelly = QUARTER_KELLY_SHRINKAGE * rawNonNeg
        return min(quarterKelly, KELLY_P_BAYES_CAP * pC)
    }

    fun computeMaxSlotsForEquity(equityUsdt: Double): Int =
        if (equityUsdt.isFinite() && equityUsdt >= TWO_SLOT_EQUITY_USDT) 2 else 1

    /**
     * Quarter-Kelly Shrinkage + Hardcoded $5.05 slot notional + $5.00 min-equity ($0.05 cushion reduction for ADA $5.01).
     */
    fun computeClampedKellyNotional(
        equityUsdt: Double,
        rawKelly: Float,
        pBayes: Float,
        slotFractionHint: Float,
        freeUsdt: Double,
        minNotionalUsdt: Double = MIN_ORDER_NOTIONAL_USDT,
        stepSize: Double = 0.0,
        execBidPx: Double = 0.0,
        rlsEdge: Float = 0.0f,
    ): Double {
        val effMin = max(MIN_ORDER_NOTIONAL_USDT, if (minNotionalUsdt.isFinite()) minNotionalUsdt else MIN_ORDER_NOTIONAL_USDT)
        if (!equityUsdt.isFinite() || !freeUsdt.isFinite() ||
            !rlsEdge.isFinite() || rlsEdge <= 0.0f ||
            !pBayes.isFinite() || pBayes <= 0.50f ||
            equityUsdt < MIN_ELIGIBLE_EQUITY_USDT - 1e-9 || freeUsdt < effMin - 1e-9
        ) {
            return 0.0
        }
        computeMaxSlotsForEquity(equityUsdt)
        val capped = computeCappedKellyFraction(rawKelly, pBayes)
        if (capped <= 0.0f) return 0.0

        val targetNotional = max(effMin, HARDCODED_SLOT_NOTIONAL_USDT)
        var bounded = min(freeUsdt, targetNotional)
        if (bounded < effMin - 1e-9) return 0.0

        if (stepSize > 0.0 && execBidPx > 0.0) {
            val qty = floor((bounded / execBidPx) / stepSize + 1e-9) * stepSize
            bounded = qty * execBidPx
            if (bounded < effMin - 1e-9) {
                val minQty = ceil((effMin / execBidPx) / stepSize - 1e-9) * stepSize
                val minStepNotional = minQty * execBidPx
                if (minStepNotional <= freeUsdt + 1e-9 && minStepNotional >= effMin - 1e-9) {
                    bounded = minStepNotional
                } else {
                    return 0.0
                }
            }
        }
        return max(effMin, bounded)
    }

    fun buildSnapshotTelemetry(
        dynamicMinSpreadBps: Double,
        effectiveLeadFloorBps: Double,
        clampedKellyNotional: Double,
        cappedKellyFraction: Double,
        flowEntropy: Double,
        vpin: Double,
        phiOu: Double,
        entryRegime: EntryGateRegime,
        equityUsdt: Double,
    ): SovereignGateTelemetry = SovereignGateTelemetry(
        dynamicMinSpreadBps = dynamicMinSpreadBps,
        effectiveLeadFloorBps = effectiveLeadFloorBps,
        clampedKellyNotional = clampedKellyNotional,
        cappedKellyFraction = cappedKellyFraction,
        flowEntropy = flowEntropy,
        vpin = vpin,
        phiOu = phiOu,
        entryRegime = entryRegime,
        maxSlots = computeMaxSlotsForEquity(equityUsdt),
    )

    @Immutable
    data class UnifiedExecutionMetrics(
        val totalOrdersPlaced: Int,
        val totalFilledOrders: Int,
        val totalAdverseCancels: Int,
        val totalStaleCancels: Int,
        val fillRatePct: Double,
        val cancelToFillRatio: Double,
        val adverseCancelRatePct: Double,
    )

    fun initialDataState(): DataState = DataState()

    /**
     * Single Source of Truth (SSOT) for execution ratios:
     * Uses C++ Kernel's pre-computed Float64 ratios whenever the native primary kernel is active;
     * computes them in one place on the JVM fallback path otherwise.
     */
    fun resolveUnifiedExecutionMetrics(
        useNativePrimary: Boolean,
        nativePlaced: Long,
        nativeFilled: Long,
        nativeAdverseCancels: Long,
        nativeStaleCancels: Long,
        nativeFillRatePct: Double,
        nativeCancelToFillRatio: Double,
        nativeAdverseCancelRatePct: Double,
        kotlinPlaced: Int,
        kotlinFilled: Int,
        kotlinAdverseCancels: Int,
        kotlinStaleCancels: Int,
    ): UnifiedExecutionMetrics = if (useNativePrimary) {
        UnifiedExecutionMetrics(
            totalOrdersPlaced = nativePlaced.coerceAtLeast(0L).toInt(),
            totalFilledOrders = nativeFilled.coerceAtLeast(0L).toInt(),
            totalAdverseCancels = nativeAdverseCancels.coerceAtLeast(0L).toInt(),
            totalStaleCancels = nativeStaleCancels.coerceAtLeast(0L).toInt(),
            fillRatePct = if (nativeFillRatePct.isFinite()) nativeFillRatePct else 0.0,
            cancelToFillRatio = if (nativeCancelToFillRatio.isFinite()) nativeCancelToFillRatio else 0.0,
            adverseCancelRatePct = if (nativeAdverseCancelRatePct.isFinite()) nativeAdverseCancelRatePct else 0.0,
        )
    } else {
        val fillRate = if (kotlinPlaced > 0) (kotlinFilled.toDouble() / kotlinPlaced.toDouble()) * 100.0 else 0.0
        val totalCancels = kotlinAdverseCancels + kotlinStaleCancels
        val cancelToFill = if (kotlinFilled > 0) totalCancels.toDouble() / kotlinFilled.toDouble() else totalCancels.toDouble()
        val advRate = if (kotlinPlaced > 0) (kotlinAdverseCancels.toDouble() / kotlinPlaced.toDouble()) * 100.0 else 0.0
        UnifiedExecutionMetrics(
            totalOrdersPlaced = kotlinPlaced,
            totalFilledOrders = kotlinFilled,
            totalAdverseCancels = kotlinAdverseCancels,
            totalStaleCancels = kotlinStaleCancels,
            fillRatePct = fillRate,
            cancelToFillRatio = cancelToFill,
            adverseCancelRatePct = advRate,
        )
    }

    fun buildUnifiedDataState(
        connected: Boolean,
        liveTrading: Boolean,
        readinessMetCount: Int,
        readinessTotalCount: Int,
        readyForLiveCapital: Boolean,
        totalEquityUsdt: Double,
        freeUsdt: Double,
        lockedUsdt: Double,
        spotAssetsUsdt: Double,
        netPnlUsdt: Double,
        netPnlPct: Double,
        drawdownPct: Double,
        kernelStatusCode: Int,
        kernelStatusLabel: String,
        circuitBreakerTriggered: Boolean,
        halted: Boolean,
        conservationDeltaUsd: Double,
        accountingInvariantOk: Boolean,
        hmmRegime: SupervisorRegime,
        hmmTrendingBelief: Float,
        hmmRangingBelief: Float,
        hmmToxicBelief: Float,
        rlsEdgeLcb: Double,
        flowEntropy: Double,
        klSurprise: Double,
        nextSupervisorRunInSec: Int,
        execMetrics: UnifiedExecutionMetrics,
        activeSlotCount: Int,
        maxSlots: Int,
        gateTelemetry: SovereignGateTelemetry,
        positions: List<PositionUiSnapshot>,
        restingQuotes: List<RestingQuoteUiSnapshot>,
        hardwareTelemetry: HardwareTelemetryState = HardwareTelemetryState(),
    ): DataState = DataState(
        connected = connected,
        liveTrading = liveTrading,
        readinessMetCount = readinessMetCount.coerceIn(0, readinessTotalCount),
        readinessTotalCount = readinessTotalCount,
        readyForLiveCapital = readyForLiveCapital,
        totalEquityUsdt = totalEquityUsdt,
        freeUsdt = freeUsdt,
        lockedUsdt = lockedUsdt,
        spotAssetsUsdt = spotAssetsUsdt,
        netPnlUsdt = netPnlUsdt,
        netPnlPct = netPnlPct,
        drawdownPct = drawdownPct,
        kernelStatus = kernelStatusLabel,
        kernelStatusCode = kernelStatusCode,
        circuitBreakerTriggered = circuitBreakerTriggered,
        halted = halted,
        conservationDeltaUsd = conservationDeltaUsd,
        accountingInvariantOk = accountingInvariantOk,
        hmmRegime = hmmRegime,
        hmmTrendingBelief = hmmTrendingBelief.coerceIn(0f, 1f),
        hmmRangingBelief = hmmRangingBelief.coerceIn(0f, 1f),
        hmmToxicBelief = hmmToxicBelief.coerceIn(0f, 1f),
        rlsEdgeLcb = rlsEdgeLcb,
        flowEntropy = flowEntropy,
        klSurprise = klSurprise,
        nextSupervisorRunInSec = nextSupervisorRunInSec,
        totalOrdersPlaced = execMetrics.totalOrdersPlaced,
        totalFilledOrders = execMetrics.totalFilledOrders,
        fillRatePct = execMetrics.fillRatePct,
        cancelToFillRatio = execMetrics.cancelToFillRatio,
        adverseCancels = execMetrics.totalAdverseCancels,
        adverseCancelRatePct = execMetrics.adverseCancelRatePct,
        activeSlotCount = activeSlotCount,
        maxSlots = maxSlots,
        gateTelemetry = gateTelemetry,
        hardwareTelemetry = hardwareTelemetry,
        positions = positions,
        restingQuotes = restingQuotes,
    )

    // ==================== Strict 3-State Cockpit Color Rules (Green / Yellow / Red) ====================

    fun kernelStatusHealth(kernelStatusCode: Int, halted: Boolean, circuitBreakerTriggered: Boolean): TelemetryHealthLevel = when {
        halted || circuitBreakerTriggered || kernelStatusCode >= 2 -> TelemetryHealthLevel.CRITICAL
        kernelStatusCode == 1 -> TelemetryHealthLevel.WARNING // EXPLOIT transient alert
        else -> TelemetryHealthLevel.OPTIMAL // BENIGN
    }

    fun netPnlHealth(netPnlUsdt: Double): TelemetryHealthLevel = when {
        netPnlUsdt > 1e-9 -> TelemetryHealthLevel.OPTIMAL
        netPnlUsdt < -1e-9 -> TelemetryHealthLevel.CRITICAL
        else -> TelemetryHealthLevel.WARNING
    }

    fun drawdownHealth(drawdownPct: Double, circuitBreakerTriggered: Boolean): TelemetryHealthLevel = when {
        circuitBreakerTriggered || drawdownPct >= 2.0 -> TelemetryHealthLevel.CRITICAL
        drawdownPct >= 0.5 -> TelemetryHealthLevel.WARNING
        else -> TelemetryHealthLevel.OPTIMAL
    }

    fun edgeHealth(rlsEdgeLcb: Double): TelemetryHealthLevel = when {
        rlsEdgeLcb > 1e-6 -> TelemetryHealthLevel.OPTIMAL
        rlsEdgeLcb < -1e-6 -> TelemetryHealthLevel.CRITICAL
        else -> TelemetryHealthLevel.WARNING
    }

    fun entropyHealth(flowEntropy: Double): TelemetryHealthLevel = when {
        flowEntropy >= 0.70 -> TelemetryHealthLevel.OPTIMAL
        flowEntropy >= 0.45 -> TelemetryHealthLevel.WARNING
        else -> TelemetryHealthLevel.CRITICAL
    }

    fun surpriseHealth(klSurprise: Double): TelemetryHealthLevel {
        val mag = abs(klSurprise)
        return when {
            mag < 0.10 -> TelemetryHealthLevel.OPTIMAL
            mag < 0.35 -> TelemetryHealthLevel.WARNING
            else -> TelemetryHealthLevel.CRITICAL
        }
    }

    fun fillRateHealth(fillRatePct: Double, totalOrdersPlaced: Int): TelemetryHealthLevel = when {
        totalOrdersPlaced == 0 -> TelemetryHealthLevel.WARNING
        fillRatePct >= 60.0 -> TelemetryHealthLevel.OPTIMAL
        fillRatePct >= 25.0 -> TelemetryHealthLevel.WARNING
        else -> TelemetryHealthLevel.CRITICAL
    }

    fun cancelToFillHealth(cancelToFillRatio: Double, totalOrdersPlaced: Int): TelemetryHealthLevel = when {
        totalOrdersPlaced == 0 -> TelemetryHealthLevel.OPTIMAL
        cancelToFillRatio <= 12.0 -> TelemetryHealthLevel.OPTIMAL
        cancelToFillRatio <= 20.0 -> TelemetryHealthLevel.WARNING
        else -> TelemetryHealthLevel.CRITICAL
    }

    fun adverseCancelHealth(adverseCancelRatePct: Double, adverseCancels: Int): TelemetryHealthLevel = when {
        adverseCancels == 0 || adverseCancelRatePct <= 25.0 -> TelemetryHealthLevel.OPTIMAL
        adverseCancelRatePct <= 38.0 -> TelemetryHealthLevel.WARNING
        else -> TelemetryHealthLevel.CRITICAL
    }

    fun readinessHealth(metCount: Int, totalCount: Int, readyForLiveCapital: Boolean): TelemetryHealthLevel = when {
        readyForLiveCapital || (totalCount > 0 && metCount >= totalCount) -> TelemetryHealthLevel.OPTIMAL
        metCount >= (totalCount / 2) -> TelemetryHealthLevel.WARNING
        else -> TelemetryHealthLevel.CRITICAL
    }
}
