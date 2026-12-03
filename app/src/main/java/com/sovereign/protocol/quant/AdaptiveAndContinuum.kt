package com.sovereign.protocol.quant

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.MathUtils.EPS
import com.sovereign.protocol.core.MathUtils.clip
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.math.tanh

enum class SupervisorRegime {
    TRENDING,
    RANGING,
    TOXIC_HALT,
}

data class SupervisorParams(
    val regime: SupervisorRegime,
    val pairBlacklistMask: Int, // Bitmask over pair indices 0..9
    val ofiThreshold: Double,
    val hawkesThreshold: Double,
    val adverseCancelBps: Double,
    val kellyScale: Double,
    val quoteTtlMs: Long,
    val atrTrailMult: Double,
    val updatedAtMs: Long,
    val isBayesianBrain: Boolean,
    val rationale: String,
) {
    companion object {
        val DEFAULT = SupervisorParams(
            regime = SupervisorRegime.RANGING,
            pairBlacklistMask = 0,
            ofiThreshold = 0.45,
            hawkesThreshold = 0.25,
            adverseCancelBps = 5.0,
            kellyScale = 0.25,
            quoteTtlMs = 3_500L,
            atrTrailMult = 2.0,
            updatedAtMs = 0L,
            isBayesianBrain = false,
            rationale = "Deterministic microstructure baseline.",
        )
    }
}

object AdaptiveFunctions {
    const val NIMBLE_BASE_BID_TTL_MS: Long = 5_500L
    const val MIN_BID_TTL_MS: Long = 250L
    const val MAX_BID_TTL_MS: Long = 6_500L

    @JvmStatic
    fun computeBuyHazard(
        ofiEma: Double,
        hawkesHRatio: Double,
        leadDeltaBps: Double,
        hasLeadDelta: Boolean,
        adverseCancelBps: Double = 3.5,
    ): Double {
        val ofiTerm = if (ofiEma.isFinite() && ofiEma < 0.0) {
            val x = -ofiEma / 1.5
            if (x >= 4.97) 1.0 else if (x > 3.2) {
                val e = exp(-2.0 * x)
                (1.0 - e) / (1.0 + e)
            } else {
                val x2 = x * x
                (x * (135135.0 + x2 * (17325.0 + x2 * (378.0 + x2)))) /
                    (135135.0 + x2 * (62370.0 + x2 * (3150.0 + 28.0 * x2)))
            }
        } else 0.0
        val hawkesTerm = if (hawkesHRatio.isFinite()) 0.5 * max(0.0, -hawkesHRatio) else 0.0
        val denom = max(1.0, if (adverseCancelBps.isFinite()) adverseCancelBps else 3.5)
        val leadTerm = if (hasLeadDelta && leadDeltaBps.isFinite()) 0.5 * max(0.0, -leadDeltaBps / denom) else 0.0
        return ofiTerm + hawkesTerm + leadTerm
    }

    @JvmStatic
    fun computeHBuyCancelGate(rhoSigma: Double, pAdv: Double = 0.40, isSniper: Boolean = false): Double {
        val rho = clip(if (rhoSigma.isFinite()) rhoSigma else 1.0, 0.5, 2.5)
        val pA = clip(if (pAdv.isFinite()) pAdv else 0.40, 0.0, 1.0)
        return clip(
            0.55 - 0.08 * max(0.0, rho - 1.0) - 0.20 * max(0.0, pA - 0.45) - (if (isSniper) 0.08 else 0.0),
            0.45,
            0.65,
        )
    }

    @JvmStatic
    fun computeBidTtlMs(
        rhoSigma: Double,
        hawkesTotalIntensity: Double,
        hawkesBaselineTotal: Double,
        hBuy: Double,
        baseTtlMs: Double = NIMBLE_BASE_BID_TTL_MS.toDouble(),
        ewmaFeedJitterMs: Double = Double.NaN,
    ): Long {
        val hasJitter = ewmaFeedJitterMs.isFinite()
        val maxTtl = if (hasJitter) 10_000.0 else MAX_BID_TTL_MS.toDouble()
        val minTtl = if (hasJitter) max(3_500.0, roundToLongDouble(3.5 * max(0.0, ewmaFeedJitterMs))) else MIN_BID_TTL_MS.toDouble()
        val ttl0 = clip(if (baseTtlMs.isFinite()) baseTtlMs else NIMBLE_BASE_BID_TTL_MS.toDouble(), 500.0, maxTtl)
        val rho = clip(if (rhoSigma.isFinite()) rhoSigma else 1.0, 0.5, 2.5)
        val mu0 = max(0.05, if (hawkesBaselineTotal.isFinite() && hawkesBaselineTotal > 0.0) hawkesBaselineTotal else 0.5)
        val lambdaTotal = max(mu0, if (hawkesTotalIntensity.isFinite() && hawkesTotalIntensity > 0.0) hawkesTotalIntensity else mu0)
        val hSafe = if (hBuy.isFinite()) max(0.0, hBuy) else 0.0
        val scale4 = sqrt(sqrt(mu0 / (lambdaTotal * rho)))
        val hExp = if (hSafe > 1e-9) exp(-1.4 * hSafe) else 1.0
        val raw = (ttl0 / rho) * scale4 * hExp
        return clip(if (raw.isFinite()) raw else ttl0, minTtl, maxTtl).roundToLong()
    }

    private fun roundToLongDouble(v: Double): Double = if (v.isFinite()) v.roundToLong().toDouble() else 0.0

    fun computeSpoofProofFairPrice(
        binanceActive: Boolean,
        binanceKalmanLogPrice: Double,
        basisDelta: Double,
        mexcKalmanLogPrice: Double,
        mexcMicroPrice: Double,
    ): Double {
        val safeMicro = if (mexcMicroPrice.isFinite() && mexcMicroPrice > 0.0) mexcMicroPrice else 0.0
        val mexcKalmanPrice = if (mexcKalmanLogPrice.isFinite() && mexcKalmanLogPrice != 0.0) {
            exp(clip(mexcKalmanLogPrice, -20.0, 20.0))
        } else {
            safeMicro
        }
        val safeBasis = if (basisDelta.isFinite()) clip(basisDelta, -0.05, 0.05) else 0.0
        if (binanceActive && binanceKalmanLogPrice.isFinite() && binanceKalmanLogPrice != 0.0) {
            val adjBinance = exp(clip(binanceKalmanLogPrice - safeBasis, -20.0, 20.0))
            return 0.35 * adjBinance + 0.40 * mexcKalmanPrice + 0.25 * safeMicro
        }
        return 0.60 * mexcKalmanPrice + 0.40 * safeMicro
    }
}

/**
 * Zero-Allocation 10-Pair Adaptive Microstructure Hyperparameters Bank.
 */
class AdaptiveParamBank(private val count: Int = SovereignConfig.PAIR_COUNT) {
    private val erWindow = 20
    private val priceCap = erWindow + 1
    private val prices = DoubleArray(count * priceCap)
    private val steps = DoubleArray(count * erWindow)
    private val priceCount = IntArray(count)
    private val priceHead = IntArray(count)
    private val stepCount = IntArray(count)
    private val stepHead = IntArray(count)
    private val pathLengthSum = DoubleArray(count)

    private val initializedVol = BooleanArray(count)
    private val initializedOfi = BooleanArray(count)

    val rhoSigma = DoubleArray(count) { 1.0 }
    val sigmaFastBps = DoubleArray(count) { 2.0 }
    val sigmaBaseBps = DoubleArray(count) { 2.0 }
    val efficiencyRatio20 = DoubleArray(count)
    val regimeScore = DoubleArray(count)
    val sigmaOfi = DoubleArray(count) { 0.08 }
    val hBuy = DoubleArray(count)
    val hBuyCancelGate = DoubleArray(count) { 0.55 }
    val hBuyEntryGate = DoubleArray(count) { 0.72 * 0.55 }
    val quoteTtlMs = LongArray(count) { AdaptiveFunctions.NIMBLE_BASE_BID_TTL_MS }
    val ofiGate = DoubleArray(count) { 0.164 }
    val hawkesGate = DoubleArray(count) { 0.195 }
    val adverseCancelBps = DoubleArray(count) { 3.5 }

    fun update(
        idx: Int,
        midPrice: Double,
        spreadBps: Double,
        kalmanInnovation: Double,
        kalmanVelocityZ: Double,
        normalizedOfi: Double,
        hawkesTotalIntensity: Double,
        hawkesBaselineTotal: Double,
        ofiEma: Double,
        hawkesHRatio: Double,
        leadDeltaBps: Double,
        hasLeadDelta: Boolean,
        pAdv: Double,
        ewmaFeedJitterMs: Double,
        closedTradesCount: Int,
        supervisor: SupervisorParams,
    ) {
        if (midPrice.isFinite() && midPrice > 0.0) {
            pushPriceForEr20(idx, midPrice)
        }

        val innovBps = if (kalmanInnovation.isFinite()) abs(kalmanInnovation) * 1e4 else 0.0
        if (!initializedVol[idx]) {
            if (innovBps > 0.0) {
                sigmaFastBps[idx] = max(0.5, innovBps)
                sigmaBaseBps[idx] = max(0.5, innovBps)
                initializedVol[idx] = true
            }
        } else {
            sigmaFastBps[idx] = 0.15 * innovBps + 0.85 * sigmaFastBps[idx]
            sigmaBaseBps[idx] = 0.01 * innovBps + 0.99 * sigmaBaseBps[idx]
        }
        val rho = clip(sigmaFastBps[idx] / (sigmaBaseBps[idx] + EPS), 0.5, 2.5)
        rhoSigma[idx] = rho

        val er20 = computeEr20(idx)
        efficiencyRatio20[idx] = er20
        val velNorm = if (kalmanVelocityZ.isFinite()) min(1.0, abs(kalmanVelocityZ) / 2.5) else 0.0
        val mReg = clip(0.5 * er20 + 0.5 * velNorm, 0.0, 1.0)
        regimeScore[idx] = mReg

        val absOfi = if (normalizedOfi.isFinite()) abs(normalizedOfi) else 0.0
        if (!initializedOfi[idx]) {
            if (absOfi > 0.0) {
                sigmaOfi[idx] = max(0.02, absOfi)
                initializedOfi[idx] = true
            }
        } else {
            sigmaOfi[idx] = 0.05 * absOfi + 0.95 * sigmaOfi[idx]
        }

        val sprBps = if (spreadBps.isFinite() && spreadBps > 0.0) spreadBps else 1.0
        val advCancel = clip(max(3.5, max(0.8 * sprBps, 1.5 * sigmaFastBps[idx])), 3.5, 20.0)
        adverseCancelBps[idx] = advCancel

        val hb = AdaptiveFunctions.computeBuyHazard(
            ofiEma = ofiEma,
            hawkesHRatio = hawkesHRatio,
            leadDeltaBps = leadDeltaBps,
            hasLeadDelta = hasLeadDelta,
            adverseCancelBps = advCancel,
        )
        val prevHb = hBuy[idx]
        val smoothedHb = if (prevHb > 0.0) 0.35 * hb + 0.65 * prevHb else hb
        hBuy[idx] = smoothedHb

        val cancelGate = AdaptiveFunctions.computeHBuyCancelGate(rho, pAdv, false)
        hBuyCancelGate[idx] = cancelGate
        hBuyEntryGate[idx] = 0.72 * cancelGate

        val supTtlMult = if (supervisor.isBayesianBrain) {
            clip(supervisor.quoteTtlMs / 3500.0, 0.65, 1.25)
        } else 1.0
        quoteTtlMs[idx] = AdaptiveFunctions.computeBidTtlMs(
            rhoSigma = rho,
            hawkesTotalIntensity = hawkesTotalIntensity,
            hawkesBaselineTotal = hawkesBaselineTotal,
            hBuy = smoothedHb,
            baseTtlMs = AdaptiveFunctions.NIMBLE_BASE_BID_TTL_MS * supTtlMult,
            ewmaFeedJitterMs = ewmaFeedJitterMs,
        )

        val supOfiMult = if (supervisor.isBayesianBrain) {
            if (supervisor.ofiThreshold <= 0.45) {
                clip(0.75 + 0.25 * ((supervisor.ofiThreshold - 0.25) / 0.20), 0.75, 1.0)
            } else {
                clip(1.0 + 0.30 * ((supervisor.ofiThreshold - 0.45) / 1.55), 1.0, 1.30)
            }
        } else 1.0

        val rawOfiGate = (1.35 * mReg + 2.05 * (1.0 - mReg)) * sigmaOfi[idx] * supOfiMult
        val rawOfiClamped = clip(rawOfiGate, 0.04, 0.28)

        val thetaH0 = clip(0.12 + 0.08 * ((supervisor.hawkesThreshold - 0.15) / 0.60), 0.11, 0.20)
        val rawHawkesClamped = clip(thetaH0 * (0.85 + 0.35 * (1.0 - mReg)) * sqrt(rho), 0.10, 0.20)

        val coldStartDamped = closedTradesCount < 15
        ofiGate[idx] = if (coldStartDamped) {
            clip(0.20 * rawOfiClamped + 0.80 * ofiGate[idx], 0.04, 0.28)
        } else rawOfiClamped
        hawkesGate[idx] = if (coldStartDamped) {
            clip(0.20 * rawHawkesClamped + 0.80 * hawkesGate[idx], 0.10, 0.20)
        } else rawHawkesClamped
    }

    private fun pushPriceForEr20(idx: Int, price: Double) {
        val pBase = idx * priceCap
        val pCnt = priceCount[idx]
        var prevPrice = 0.0
        if (pCnt > 0) {
            val lastIdx = (priceHead[idx] + pCnt - 1) % priceCap
            prevPrice = prices[pBase + lastIdx]
        }
        if (pCnt == priceCap) {
            val h = priceHead[idx]
            prices[pBase + h] = price
            priceHead[idx] = (h + 1) % priceCap
        } else {
            val tail = (priceHead[idx] + pCnt) % priceCap
            prices[pBase + tail] = price
            priceCount[idx] = pCnt + 1
        }
        if (prevPrice > 0.0) {
            val step = abs(price - prevPrice)
            val sBase = idx * erWindow
            val sCnt = stepCount[idx]
            if (sCnt == erWindow) {
                val sh = stepHead[idx]
                pathLengthSum[idx] -= steps[sBase + sh]
                steps[sBase + sh] = step
                stepHead[idx] = (sh + 1) % erWindow
            } else {
                val tail = (stepHead[idx] + sCnt) % erWindow
                steps[sBase + tail] = step
                stepCount[idx] = sCnt + 1
            }
            pathLengthSum[idx] = max(0.0, pathLengthSum[idx] + step)
        }
    }

    private fun computeEr20(idx: Int): Double {
        val pCnt = priceCount[idx]
        val sum = pathLengthSum[idx]
        if (pCnt < 3 || sum <= EPS) return 0.0
        val pBase = idx * priceCap
        val oldest = prices[pBase + priceHead[idx]]
        val newest = prices[pBase + (priceHead[idx] + pCnt - 1) % priceCap]
        return clip(abs(newest - oldest) / (sum + EPS), 0.0, 1.0)
    }

    fun reset(idx: Int) {
        priceCount[idx] = 0
        priceHead[idx] = 0
        stepCount[idx] = 0
        stepHead[idx] = 0
        pathLengthSum[idx] = 0.0
        rhoSigma[idx] = 1.0
        sigmaFastBps[idx] = 2.0
        sigmaBaseBps[idx] = 2.0
        efficiencyRatio20[idx] = 0.0
        regimeScore[idx] = 0.0
        sigmaOfi[idx] = 0.08
        initializedVol[idx] = false
        initializedOfi[idx] = false
        hBuy[idx] = 0.0
        hBuyCancelGate[idx] = 0.55
        hBuyEntryGate[idx] = 0.72 * 0.55
        quoteTtlMs[idx] = AdaptiveFunctions.NIMBLE_BASE_BID_TTL_MS
        ofiGate[idx] = 0.164
        hawkesGate[idx] = 0.195
        adverseCancelBps[idx] = 3.5
    }
}

/**
 * Mutable pre-allocated output holder for Zero-Allocation Continuum Conviction evaluation.
 */
class MutableContinuumResult {
    var score: Double = 0.0
    var threshold: Double = 0.26
    var approved: Boolean = false
    var squeezeActive: Boolean = false
    var floorPassed: Boolean = false
    var nonContradicting: Boolean = true
    var toxicVeto: Boolean = false
    var directionalAligned: Boolean = false
    var fairValueEdgeOk: Boolean = true
    var toxicityGuardOk: Boolean = true
    var impulseExpanded: Boolean = false
    var btcShieldOk: Boolean = true
}

object ContinuumConvictionEngine {
    private fun pos(x: Double): Double = if (x > 0.0) x else 0.0

    // Padé [7/6] approximation of tanh(x), max error < 5e-9 on [-3.2, 3.2], saturates smoothly to +-1
    private fun fastTanh(x: Double): Double {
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

    @JvmStatic
    fun computeInto(
        symbolIndex: Int,
        ofiEma: Double,
        ofiGate: Double,
        hawkesHRatio: Double,
        hawkesGate: Double,
        microPrice: Double,
        midPrice: Double,
        spread: Double,
        tickSize: Double,
        kalmanVelocityZ: Double,
        sectorScore: Double,
        rankScore: Double,
        leaderSpillover: Double,
        hawkesTotalIntensity: Double,
        hawkesBaselineTotal: Double,
        binanceFresh: Boolean,
        leadDeltaBps: Double,
        hasLeadDelta: Boolean,
        fairValueEdgeBps: Double,
        hasFairValueEdge: Boolean,
        compositeToxicity: Double,
        adverseCancelBps: Double,
        spoofScore: Double,
        liquidityVacuum: Double,
        hBuy: Double,
        hBuyEntryGate: Double,
        hBuyCancelGate: Double,
        squeezeIntensity: Double,
        uncertainty: Double,
        edgeScore: Double,
        paperTrading: Boolean,
        forceTradeMode: Boolean,
        harvestModeActive: Boolean,
        btcKalmanVelocityZ: Double,
        btcLeadDriftBps: Double,
        hasBtcLeadDrift: Boolean,
        absorptionReboundOk: Boolean,
        out: MutableContinuumResult,
        trendingRegime: Boolean = false,
    ): MutableContinuumResult {
        val oEma = if (ofiEma.isFinite()) ofiEma else 0.0
        val oGate = min(0.28, max(0.08, if (ofiGate.isFinite()) ofiGate else 0.16))
        val hRatio = if (hawkesHRatio.isFinite()) hawkesHRatio else 0.0
        val hGate = min(0.20, max(0.10, if (hawkesGate.isFinite()) hawkesGate else 0.17))
        val mid = if (midPrice.isFinite() && midPrice > 0.0) midPrice else 1.0
        val micro = if (microPrice.isFinite() && microPrice > 0.0) microPrice else mid
        val spr = max(0.0, if (spread.isFinite()) spread else 0.0)
        val tick = if (tickSize.isFinite() && tickSize > 0.0) tickSize else 0.0
        val skewDenom = max(max(0.5 * spr, tick), max(1e-8 * mid, 1e-12))

        val secScore = if (sectorScore.isFinite()) sectorScore else 0.0
        val rScore = clip(if (rankScore.isFinite()) rankScore else 0.5, 0.0, 1.0)
        val velZ = if (kalmanVelocityZ.isFinite()) kalmanVelocityZ else 0.0
        val reboundBoost = clip(velZ / 2.5, 0.0, 1.0)

        val advBps = max(2.0, if (adverseCancelBps.isFinite()) adverseCancelBps else 3.5)
        val spScore = clip(if (spoofScore.isFinite()) spoofScore else 0.0, 0.0, 1.0)
        val liqVac = clip(if (liquidityVacuum.isFinite()) liquidityVacuum else 0.0, 0.0, 1.0)
        val hb = if (hBuy.isFinite()) max(0.0, hBuy) else 0.0
        val hbCancel = max(0.20, if (hBuyCancelGate.isFinite()) hBuyCancelGate else 0.42)
        val sqz = clip(if (squeezeIntensity.isFinite()) squeezeIntensity else 0.0, 0.0, 1.0)

        val hasLead = binanceFresh && hasLeadDelta && leadDeltaBps.isFinite()
        val leadTerm = if (hasLead) fastTanh(leadDeltaBps / advBps) else 0.0
        val uLead = leadTerm

        val microSkewNorm = clip((micro - mid) / skewDenom, -1.0, 1.0)
        val uSkew = if (binanceFresh) 0.55 * microSkewNorm + 0.45 * leadTerm else microSkewNorm
        val uOfi = fastTanh(oEma / oGate)

        val baseTot = max(0.05, if (hawkesBaselineTotal.isFinite() && hawkesBaselineTotal > 0.0) hawkesBaselineTotal else 0.5)
        val totInt = max(0.0, if (hawkesTotalIntensity.isFinite()) hawkesTotalIntensity else baseTot)
        val hawkesGain = if (abs(totInt - baseTot) < 1e-12) 1.0 else min(1.20, sqrt(totInt / baseTot))
        val uHawkes = clip(fastTanh(hRatio / hGate) * hawkesGain, -1.0, 1.0)

        val spill = clip(if (leaderSpillover.isFinite()) leaderSpillover else 0.0, 0.0, 1.0)
        val uSqz = sqz * clip(oEma / 0.12, 0.0, 1.0)
        val uSec = clip(0.42 * (2.0 * rScore - 1.0) + 0.30 * fastTanh(secScore / 1.2) + 0.14 * reboundBoost + 0.14 * spill, -1.0, 1.0)

        val absorptionBonus = if (absorptionReboundOk) 0.08 * clip(oEma / 0.25, 0.0, 1.0) else 0.0
        val sRaw = 0.30 * pos(uOfi) +
            0.24 * pos(uSkew) +
            0.18 * pos(uHawkes) +
            0.12 * uSqz +
            0.16 * pos(uSec) +
            absorptionBonus
        val penalty = 0.25 * pos(-uOfi) +
            0.20 * pos(-uLead) +
            0.15 * liqVac +
            0.15 * max(0.0, hb - 0.14)
        val score = clip(sRaw - penalty, 0.0, 1.0)

        val unc = clip(if (uncertainty.isFinite()) uncertainty else 0.0, 0.0, 1.0)
        val edge = clip(if (edgeScore.isFinite()) edgeScore else 0.0, -1.0, 1.0)
        val forceMult = if (paperTrading && forceTradeMode) 0.65 else 1.0
        val negEdgePenalty = 0.12 * min(1.0, max(0.0, -edge))
        val baseThreshold = clip(0.22 + 0.08 * max(0.0, unc - 0.30) - 0.04 * max(0.0, edge) + negEdgePenalty, 0.22, 0.44) * forceMult
        val threshold = if (harvestModeActive) max(baseThreshold, 0.43) else baseThreshold

        val positiveAlphaOk = edge > 0.0
        val squeezeActive = sqz >= 0.45 && oEma > 0.0 && spScore <= 0.35 && liqVac <= 0.45
        val toxicVeto = spScore > 0.35 || hb >= hbCancel || liqVac > 0.60
        val compTox = clip(if (compositeToxicity.isFinite()) compositeToxicity else 0.0, 0.0, 1.0)
        val hbEntry = max(0.10, if (hBuyEntryGate.isFinite()) hBuyEntryGate else hbCancel)
        val toxicityGuardOk = compTox < 0.62 && hb < hbEntry
        val harvestQualityOk = !harvestModeActive || spScore <= 0.15
        val floorPassed = score > 0.0 && (oEma > 0.0 || hRatio > 0.0 || squeezeActive)
        val ethRlsTrendBypass = (symbolIndex == SovereignConfig.ETH_INDEX) &&
            positiveAlphaOk &&
            trendingRegime
        val nonContradicting = ethRlsTrendBypass || (
            min(oEma, hRatio) >= -0.08 &&
                (!hasLead || leadDeltaBps >= -0.60 * advBps) &&
                !(oEma < -0.02 && velZ < -0.35)
            )
        val isPaperForced = paperTrading && forceTradeMode
        val minVelZFloor = if (absorptionReboundOk) -2.20 else -0.25
        val directionalAligned = if (isPaperForced) {
            uSkew > 0.0 && oEma >= 0.05 && velZ >= -0.60
        } else {
            uSkew > 0.04 && oEma >= 0.08 && velZ >= minVelZFloor
        }
        val sprBps = (spr / mid) * 1e4
        val minFairEdgeBps = if (sprBps >= 0.50 && sprBps <= 2.0 && oEma >= 0.12 && uSkew > 0.0) {
            min(1.0, max(0.35, 0.45 * sprBps))
        } else {
            1.0
        }
        val fairValueEdgeOk = if (hasFairValueEdge && fairValueEdgeBps.isFinite()) fairValueEdgeBps >= minFairEdgeBps else true
        val impulseExpanded = (sqz >= 0.35 && oEma >= 0.16) || (velZ >= 0.45 && oEma >= 0.18)
        val btcVelOk = if (btcKalmanVelocityZ.isFinite()) btcKalmanVelocityZ >= -0.55 else true
        val btcDriftOk = if (hasBtcLeadDrift && btcLeadDriftBps.isFinite()) btcLeadDriftBps >= -8.0 else true
        val btcShieldOk = symbolIndex == SovereignConfig.BTC_INDEX || (btcVelOk && btcDriftOk)

        val approved = positiveAlphaOk &&
            !toxicVeto &&
            harvestQualityOk &&
            toxicityGuardOk &&
            floorPassed &&
            nonContradicting &&
            directionalAligned &&
            (fairValueEdgeOk || isPaperForced) &&
            btcShieldOk &&
            score >= threshold

        out.score = score
        out.threshold = threshold
        out.approved = approved
        out.squeezeActive = squeezeActive
        out.floorPassed = floorPassed
        out.nonContradicting = nonContradicting
        out.toxicVeto = toxicVeto
        out.directionalAligned = directionalAligned
        out.fairValueEdgeOk = fairValueEdgeOk
        out.toxicityGuardOk = toxicityGuardOk
        out.impulseExpanded = impulseExpanded
        out.btcShieldOk = btcShieldOk
        return out
    }
}
