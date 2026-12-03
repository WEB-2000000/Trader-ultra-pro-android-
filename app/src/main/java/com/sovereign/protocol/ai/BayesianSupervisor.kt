package com.sovereign.protocol.ai

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.MathUtils.LN2
import com.sovereign.protocol.core.MathUtils.clip
import com.sovereign.protocol.core.MathUtils.finiteOr
import com.sovereign.protocol.quant.SupervisorParams
import com.sovereign.protocol.quant.SupervisorRegime
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Sovereign Protocol — Zero-Training Online Adaptive Mathematical Brain.
 * 1:1 port of src/ai/bayesian-supervisor.ts & src/ai/slow-supervisor.ts:
 * - Shannon Orderflow Entropy & Liquidity Vacuum ratio
 * - 3-State Bayesian HMM (TRENDING / RANGING / TOXIC_HALT) with Huber Gaussian emissions
 * - KL Bayesian Surprise & Epistemic Uncertainty
 * - Discounted Sherman-Morrison RLS Contextual Bandit (d = 6, P in [0.01, 2.0])
 * - SlowSupervisor 5s background facade converting cleanly to AdaptiveAndContinuum.SupervisorParams.
 */

enum class SupervisorSource {
    BAYESIAN_BRAIN,
    DETERMINISTIC_DEFAULT,
}

data class BrainSupervisorParams(
    val regime: SupervisorRegime,
    val pairBlacklist: List<String>,
    val ofiThreshold: Double,
    val hawkesThreshold: Double,
    val adverseCancelBps: Double,
    val kellyScale: Double,
    val quoteTtlMs: Long,
    val atrTrailMult: Double,
    val updatedAtMs: Long,
    val source: SupervisorSource,
    val rationale: String,
) {
    fun toAdaptiveParams(): SupervisorParams {
        var mask = 0
        for (sym in pairBlacklist) {
            val idx = SovereignConfig.symbolIndexOf(sym)
            if (idx in 0 until SovereignConfig.PAIR_COUNT) {
                mask = mask or (1 shl idx)
            }
        }
        return SupervisorParams(
            regime = regime,
            pairBlacklistMask = mask,
            ofiThreshold = ofiThreshold,
            hawkesThreshold = hawkesThreshold,
            adverseCancelBps = adverseCancelBps,
            kellyScale = kellyScale,
            quoteTtlMs = quoteTtlMs,
            atrTrailMult = atrTrailMult,
            updatedAtMs = updatedAtMs,
            isBayesianBrain = source == SupervisorSource.BAYESIAN_BRAIN,
            rationale = rationale,
        )
    }

    companion object {
        val DEFAULT = BrainSupervisorParams(
            regime = SupervisorRegime.RANGING,
            pairBlacklist = emptyList(),
            ofiThreshold = 0.45,
            hawkesThreshold = 0.25,
            adverseCancelBps = 5.0,
            kellyScale = 0.25,
            quoteTtlMs = 3_500L,
            atrTrailMult = 2.0,
            updatedAtMs = 0L,
            source = SupervisorSource.DETERMINISTIC_DEFAULT,
            rationale = "Deterministic microstructure baseline.",
        )
    }
}

data class SupervisorPairStat(
    val symbol: String,
    val sectorScore: Double,
    val netFlow: Double,
    val markout5sBps: Double,
    val adverseCancelRatePct: Double,
    val fillCount: Int,
    val quarantined: Boolean = false,
    val rhoSigma: Double = Double.NaN,
    val regimeScore: Double = Double.NaN,
    val spreadBps: Double = Double.NaN,
    val spoofScore: Double = Double.NaN,
    val kalmanInnovation: Double = Double.NaN,
    val sigmaBaseBps: Double = 2.0,
    val liquidityVacuumRatio: Double = Double.NaN,
    val orderflowEntropy: Double = Double.NaN,
    val adverseProb: Double = 0.4,
)

data class SupervisorTelemetrySummary(
    val fillRate: Double,
    val adverseCancelRate: Double,
    val avgRealizedSlippageBps: Double,
    val meanHawkesIntensity: Double,
    val btcVelocityZScore: Double,
    val btcFairPrice: Double?,
    val equityUsdt: Double,
    val drawdownPct: Double,
    val closedTradesCount: Int,
    val marketBreadth: Double = 0.5,
    val riskOffActive: Boolean = false,
    val ewmaFeedJitterMs: Double = 0.0,
    val avgMarkout5sBps: Double = Double.NaN,
    val ewmaRealizedEdgeBps: Double = 0.0,
    val totalOrdersPlaced: Int? = null,
    val totalAdverseCancels: Int? = null,
    val perPairStats: List<SupervisorPairStat> = emptyList(),
)

data class BayesianBeliefs(
    val trending: Double = 0.25,
    val ranging: Double = 0.65,
    val toxicHalt: Double = 0.10,
)

data class BayesianBrainDiagnostics(
    val beliefs: BayesianBeliefs = BayesianBeliefs(),
    val regime: SupervisorRegime = SupervisorRegime.RANGING,
    val bayesianSurprise: Double = 0.0,
    val klSurprise: Double = 0.0,
    val innovationSurprise: Double = 0.0,
    val uncertainty: Double = 0.1,
    val orderflowEntropy: Double = 1.0,
    val liquidityVacuum: Double = 0.0,
    val compositeToxicity: Double = 0.0,
    val edgeMean: Double = 0.16,
    val edgeStd: Double = 0.5,
    val edgeScore: Double = 0.06,
    val deltaHawkes: Double = 0.0,
    val lastLambdaT: Double = 0.995,
    val rlsUpdatesCount: Int = 0,
)

data class PersistedBayesianBrainState(
    val version: Int = 1,
    val theta: List<Double>,
    val covP: List<Double>,
    val beliefs: List<Double>,
    val currentRegime: SupervisorRegime,
    val rlsUpdatesCount: Int,
    val lastDiagnostics: BayesianBrainDiagnostics?,
)

object BayesianMath {
    const val DIM: Int = 6
    const val RLS_GAMMA: Double = 0.97
    const val RLS_LAMBDA_BASE: Double = 0.96
    const val RLS_LAMBDA_SCALE: Double = 0.035
    const val HAWKES_BASELINE_FILTER: Double = 0.85
    const val RLS_ETA_P: Double = 0.02
    const val RLS_P_MIN: Double = 0.01
    const val RLS_P_MAX: Double = 2.0
    const val HMM_SIGMA_MIN: Double = 0.12
    const val PROB_FLOOR: Double = 1e-9

    fun computeDeltaHawkes(rawHawkes: Double): Double {
        val h = if (rawHawkes.isFinite()) rawHawkes else HAWKES_BASELINE_FILTER
        return clip(h - HAWKES_BASELINE_FILTER, -HAWKES_BASELINE_FILTER, 2.0)
    }

    fun computeVariableForgetting(klSurprise: Double): Double {
        val kl = if (klSurprise.isFinite() && klSurprise > 0.0) klSurprise else 0.0
        return clip(RLS_LAMBDA_BASE + RLS_LAMBDA_SCALE * exp(-kl), RLS_LAMBDA_BASE, RLS_LAMBDA_BASE + RLS_LAMBDA_SCALE)
    }

    val TRANSITION_MATRIX = arrayOf(
        doubleArrayOf(0.92, 0.06, 0.02),
        doubleArrayOf(0.06, 0.92, 0.02),
        doubleArrayOf(0.04, 0.08, 0.88),
    )

    val EMISSION_MU = arrayOf(
        doubleArrayOf(0.72, 1.05, 0.12, 0.68, 0.08, 0.58), // TRENDING
        doubleArrayOf(0.25, 0.90, 0.18, 0.45, 0.12, 0.92), // RANGING
        doubleArrayOf(0.45, 2.00, 0.78, 0.18, 0.72, 0.50), // TOXIC_HALT
    )

    val EMISSION_SIGMA = arrayOf(
        doubleArrayOf(0.18, 0.25, 0.15, 0.20, 0.15, 0.18), // TRENDING
        doubleArrayOf(0.18, 0.22, 0.16, 0.20, 0.15, 0.12), // RANGING
        doubleArrayOf(0.35, 0.35, 0.18, 0.22, 0.22, 0.30), // TOXIC_HALT
    )

    /**
     * Normalized Shannon Entropy of Hawkes arrival intensities [0, 1] with Laplace floor eps0 = 0.05.
     */
    fun computeOrderflowEntropy(lambdaBuy: Double, lambdaSell: Double): Double {
        val eps0 = 0.05
        val lb = if (lambdaBuy.isFinite() && lambdaBuy > 0.0) lambdaBuy else 0.0
        val ls = if (lambdaSell.isFinite() && lambdaSell > 0.0) lambdaSell else 0.0
        if (abs(lb - ls) <= 1e-12) return 1.0
        val denom = lb + ls + 2.0 * eps0
        val pB = clip((lb + eps0) / denom, 1e-12, 1.0 - 1e-12)
        val pS = 1.0 - pB
        val entropy = -(pB * ln(pB) + pS * ln(pS)) / LN2
        return if (entropy.isFinite()) clip(entropy, 0.0, 1.0) else 1.0
    }

    /**
     * Liquidity Vacuum ratio [0, 1] measuring top-3 depth collapse relative to slow depth baseline.
     */
    fun computeLiquidityVacuum(top3Notional: Double, slowRefNotional: Double): Double {
        val top3 = if (top3Notional.isFinite() && top3Notional > 0.0) top3Notional else 0.0
        val ref = if (slowRefNotional.isFinite()) max(slowRefNotional, 25.0) else 25.0
        return clip(1.0 - top3 / ref, 0.0, 1.0)
    }

    internal fun huberGaussianLogLikelihood(obs: DoubleArray, stateIdx: Int): Double {
        val mu = EMISSION_MU[stateIdx]
        val sig = EMISSION_SIGMA[stateIdx]
        var ll = 0.0
        for (m in 0 until 6) {
            val s = max(HMM_SIGMA_MIN, sig[m])
            val r = abs(obs[m] - mu[m]) / s
            val huber = if (r <= 2.5) 0.5 * r * r else 2.5 * (r - 1.25)
            ll -= huber + ln(s)
        }
        return ll
    }
}

class ContextStatsHolder {
    var meanRegimeScore: Double = 0.0
    var meanRhoSigma: Double = 1.0
    var compositeToxicity: Double = 0.0
    var marketBreadth: Double = 0.5
    var ddNorm: Double = 0.0
    var meanOrderflowEntropy: Double = 1.0
    var meanLiquidityVacuum: Double = 0.0
    var innovSurprise: Double = 0.0
    var ewmaFeedJitterMs: Double = 0.0
    var deltaHawkes: Double = 0.0
    var riskOffActive: Boolean = false
}

class BayesianSupervisor(
    allowedPairs: Array<String> = SovereignConfig.TRADING_PAIRS,
) {
    private val allowedPairsSet: Set<String> = allowedPairs.toHashSet()

    private val beliefs = doubleArrayOf(0.25, 0.65, 0.10)
    private val priorBeliefs = DoubleArray(3)
    private val logPost = DoubleArray(3)
    private val obsVec = DoubleArray(6)

    private val theta = doubleArrayOf(0.16, 0.25, 0.15, -0.05, -0.30, 0.35)
    private val covP = DoubleArray(BayesianMath.DIM * BayesianMath.DIM)
    private val gScratch = DoubleArray(BayesianMath.DIM)
    private val kScratch = DoubleArray(BayesianMath.DIM)
    private val ctxScratch = DoubleArray(BayesianMath.DIM)
    private val statsScratch = ContextStatsHolder()

    private var currentRegime: SupervisorRegime = SupervisorRegime.RANGING
    private var rlsUpdatesCount: Int = 0
    private var lastKlSurprise: Double = 0.0
    private var lastLambdaT: Double = BayesianMath.RLS_LAMBDA_BASE + BayesianMath.RLS_LAMBDA_SCALE
    private var lastEvaluatedAtMs: Long = -1L
    private var lastDiagnostics = BayesianBrainDiagnostics()

    init {
        resetCovarianceToIdentity()
    }

    private fun resetCovarianceToIdentity() {
        covP.fill(0.0)
        for (i in 0 until BayesianMath.DIM) {
            covP[i * BayesianMath.DIM + i] = 0.08
        }
    }

    fun getDiagnostics(): BayesianBrainDiagnostics = lastDiagnostics

    fun getBeliefs(out: DoubleArray = DoubleArray(3)): DoubleArray {
        for (i in 0 until 3) out[i] = beliefs[i]
        return out
    }

    fun getCovarianceDiagonal(out: DoubleArray = DoubleArray(BayesianMath.DIM)): DoubleArray {
        for (i in 0 until BayesianMath.DIM) out[i] = covP[i * BayesianMath.DIM + i]
        return out
    }

    fun getTheta(out: DoubleArray = DoubleArray(BayesianMath.DIM)): DoubleArray {
        for (i in 0 until BayesianMath.DIM) out[i] = theta[i]
        return out
    }

    fun exportState(): PersistedBayesianBrainState = PersistedBayesianBrainState(
        version = 1,
        theta = theta.toList(),
        covP = covP.toList(),
        beliefs = beliefs.toList(),
        currentRegime = currentRegime,
        rlsUpdatesCount = rlsUpdatesCount,
        lastDiagnostics = lastDiagnostics,
    )

    fun hydrateState(state: PersistedBayesianBrainState?): Boolean {
        if (state == null) return false
        if (state.theta.size != BayesianMath.DIM ||
            state.covP.size != BayesianMath.DIM * BayesianMath.DIM ||
            state.beliefs.size != 3 ||
            state.rlsUpdatesCount < 0
        ) {
            return false
        }

        val thetaBuf = DoubleArray(BayesianMath.DIM)
        for (i in 0 until BayesianMath.DIM) {
            val v = state.theta[i]
            if (!v.isFinite()) return false
            thetaBuf[i] = clip(v, -5.0, 5.0)
        }

        val beliefBuf = DoubleArray(3)
        var beliefSum = 0.0
        for (k in 0 until 3) {
            val v = state.beliefs[k]
            if (!v.isFinite() || v < 0.0) return false
            val floored = max(BayesianMath.PROB_FLOOR, v)
            beliefBuf[k] = floored
            beliefSum += floored
        }
        if (beliefSum <= 0.0 || !beliefSum.isFinite()) return false
        for (k in 0 until 3) beliefBuf[k] /= beliefSum

        val covBuf = DoubleArray(BayesianMath.DIM * BayesianMath.DIM)
        for (i in 0 until BayesianMath.DIM * BayesianMath.DIM) {
            val v = state.covP[i]
            if (!v.isFinite()) return false
            covBuf[i] = v
        }

        for (i in 0 until BayesianMath.DIM) {
            val diag = covBuf[i * BayesianMath.DIM + i]
            if (diag < BayesianMath.RLS_P_MIN - 1e-9 || diag > BayesianMath.RLS_P_MAX + 1e-9) {
                return false
            }
            covBuf[i * BayesianMath.DIM + i] = clip(diag, BayesianMath.RLS_P_MIN, BayesianMath.RLS_P_MAX)
            for (j in i + 1 until BayesianMath.DIM) {
                val a = covBuf[i * BayesianMath.DIM + j]
                val b = covBuf[j * BayesianMath.DIM + i]
                if (abs(a - b) > 1e-6) return false
                val sym = 0.5 * (a + b)
                covBuf[i * BayesianMath.DIM + j] = sym
                covBuf[j * BayesianMath.DIM + i] = sym
            }
        }
        for (i in 0 until BayesianMath.DIM) {
            val pii = covBuf[i * BayesianMath.DIM + i]
            for (j in i + 1 until BayesianMath.DIM) {
                val pjj = covBuf[j * BayesianMath.DIM + j]
                val maxOff = 0.95 * sqrt(pii * pjj)
                if (abs(covBuf[i * BayesianMath.DIM + j]) > maxOff + 1e-9) return false
            }
        }

        // Strict 6x6 Cholesky PD check
        val chol = DoubleArray(BayesianMath.DIM * BayesianMath.DIM)
        for (i in 0 until BayesianMath.DIM) {
            for (j in 0..i) {
                var sum = covBuf[i * BayesianMath.DIM + j]
                for (k in 0 until j) {
                    sum -= chol[i * BayesianMath.DIM + k] * chol[j * BayesianMath.DIM + k]
                }
                if (i == j) {
                    if (!sum.isFinite() || sum <= 1e-8) return false
                    chol[i * BayesianMath.DIM + j] = sqrt(sum)
                } else {
                    chol[i * BayesianMath.DIM + j] = sum / chol[j * BayesianMath.DIM + j]
                }
            }
        }

        thetaBuf.copyInto(theta)
        covBuf.copyInto(covP)
        beliefBuf.copyInto(beliefs)
        currentRegime = state.currentRegime
        rlsUpdatesCount = state.rlsUpdatesCount
        lastEvaluatedAtMs = -1L

        val d = state.lastDiagnostics
        lastKlSurprise = max(0.0, finiteOr(d?.klSurprise ?: 0.0, 0.0))
        lastLambdaT = BayesianMath.computeVariableForgetting(lastKlSurprise)
        lastDiagnostics = BayesianBrainDiagnostics(
            beliefs = BayesianBeliefs(beliefs[0], beliefs[1], beliefs[2]),
            regime = currentRegime,
            bayesianSurprise = clip(finiteOr(d?.bayesianSurprise ?: 0.0, 0.0), 0.0, 1.0),
            klSurprise = lastKlSurprise,
            innovationSurprise = max(0.0, finiteOr(d?.innovationSurprise ?: 0.0, 0.0)),
            uncertainty = clip(finiteOr(d?.uncertainty ?: 0.1, 0.1), 0.0, 1.0),
            orderflowEntropy = clip(finiteOr(d?.orderflowEntropy ?: 1.0, 1.0), 0.0, 1.0),
            liquidityVacuum = clip(finiteOr(d?.liquidityVacuum ?: 0.0, 0.0), 0.0, 1.0),
            compositeToxicity = clip(finiteOr(d?.compositeToxicity ?: 0.0, 0.0), 0.0, 1.0),
            edgeMean = finiteOr(d?.edgeMean ?: 0.0, 0.0),
            edgeStd = max(0.0, finiteOr(d?.edgeStd ?: 0.5, 0.5)),
            edgeScore = clip(finiteOr(d?.edgeScore ?: 0.0, 0.0), -1.0, 1.0),
            deltaHawkes = finiteOr(d?.deltaHawkes ?: 0.0, 0.0),
            lastLambdaT = lastLambdaT,
            rlsUpdatesCount = rlsUpdatesCount,
        )
        return true
    }

    fun reset() {
        beliefs[0] = 0.25
        beliefs[1] = 0.65
        beliefs[2] = 0.10
        theta[0] = 0.16
        theta[1] = 0.25
        theta[2] = 0.15
        theta[3] = -0.05
        theta[4] = -0.30
        theta[5] = 0.35
        resetCovarianceToIdentity()
        currentRegime = SupervisorRegime.RANGING
        rlsUpdatesCount = 0
        lastKlSurprise = 0.0
        lastLambdaT = BayesianMath.RLS_LAMBDA_BASE + BayesianMath.RLS_LAMBDA_SCALE
        lastEvaluatedAtMs = -1L
        lastDiagnostics = BayesianBrainDiagnostics()
    }

    fun computeContextInto(
        summary: SupervisorTelemetrySummary,
        out: DoubleArray,
        statsOut: ContextStatsHolder = statsScratch,
    ): ContextStatsHolder {
        val pairs = summary.perPairStats
        var sumRegime = 0.0
        var sumRho = 0.0
        var sumSpoof = 0.0
        var sumVacuum = 0.0
        var sumEntropy = 0.0
        var sumMarkout = 0.0
        var sumInnovRatio = 0.0
        var countRegime = 0
        var countRho = 0
        var countSpoof = 0
        var countVacuum = 0
        var countEntropy = 0
        var countMarkout = 0
        var countInnov = 0
        var totalPairFills = 0

        for (i in pairs.indices) {
            val p = pairs[i]
            if (p.fillCount > 0) totalPairFills += p.fillCount
            if (p.regimeScore.isFinite()) {
                sumRegime += clip(p.regimeScore, 0.0, 1.0)
                countRegime++
            }
            if (p.rhoSigma.isFinite()) {
                sumRho += clip(p.rhoSigma, 0.25, 4.0)
                countRho++
            }
            if (p.spoofScore.isFinite()) {
                sumSpoof += clip(p.spoofScore, 0.0, 1.0)
                countSpoof++
            }
            if (p.liquidityVacuumRatio.isFinite()) {
                sumVacuum += clip(p.liquidityVacuumRatio, 0.0, 1.0)
                countVacuum++
            }
            if (p.orderflowEntropy.isFinite()) {
                sumEntropy += clip(p.orderflowEntropy, 0.0, 1.0)
                countEntropy++
            }
            if (p.markout5sBps.isFinite() && (p.fillCount > 0 || p.markout5sBps != 0.0)) {
                sumMarkout += p.markout5sBps
                countMarkout++
            }
            if (p.kalmanInnovation.isFinite()) {
                val sigmaBase = finiteOr(p.sigmaBaseBps, 2.0)
                val denom = max(sigmaBase * 1e-4, 1.5e-4)
                sumInnovRatio += abs(p.kalmanInnovation) / denom
                countInnov++
            }
        }

        val fallbackRegime = clip(abs(finiteOr(summary.btcVelocityZScore, 0.0)) / 2.5, 0.0, 1.0)
        val meanRegimeScore = if (countRegime > 0) sumRegime / countRegime else fallbackRegime
        val meanRhoSigma = if (countRho > 0) sumRho / countRho else 1.0
        val meanSpoofScore = if (countSpoof > 0) sumSpoof / countSpoof else 0.0
        val meanLiquidityVacuum = if (countVacuum > 0) sumVacuum / countVacuum else 0.0
        val meanOrderflowEntropy = if (countEntropy > 0) sumEntropy / countEntropy else 1.0
        val avgMarkout5sBps = when {
            summary.avgMarkout5sBps.isFinite() -> summary.avgMarkout5sBps
            countMarkout > 0 -> sumMarkout / countMarkout
            else -> 0.0
        }
        val innovSurprise = if (countInnov > 0) sumInnovRatio / countInnov else 0.0

        val marketBreadth = clip(finiteOr(summary.marketBreadth, 0.5), 0.0, 1.0)
        val fillRate = clip(finiteOr(summary.fillRate, 0.0), 0.0, 1.0)
        val adverseCancelRate = clip(finiteOr(summary.adverseCancelRate, 0.0), 0.0, 1.0)
        var effectiveAdverseCancelRate = 0.0
        val ordersPlaced = summary.totalOrdersPlaced
        if (ordersPlaced != null) {
            val placed = max(0, ordersPlaced)
            if (placed >= 5 || totalPairFills >= 3) {
                val advCancels = summary.totalAdverseCancels?.let { max(0, it) }
                    ?: (adverseCancelRate * placed).roundToLong().toInt()
                effectiveAdverseCancelRate = clip((advCancels + 1.0) / (placed + 5.0), 0.0, 1.0)
            }
        } else {
            val hasFillActivity = summary.closedTradesCount > 0 || totalPairFills > 0 || fillRate > 0.05
            effectiveAdverseCancelRate = if (hasFillActivity) adverseCancelRate else 0.0
        }

        val ddNorm = clip(finiteOr(summary.drawdownPct, 0.0) / 3.0, 0.0, 1.0)
        val ewmaFeedJitterMs = max(0.0, finiteOr(summary.ewmaFeedJitterMs, 0.0))
        val riskOffActive = summary.riskOffActive
        val compositeToxicity = clip(max(meanSpoofScore, max(meanLiquidityVacuum, effectiveAdverseCancelRate)), 0.0, 1.0)

        // SPARLS Feature Ablation: drop saturated raw Hawkes (~0.89), replace with filtered Delta_Hawkes = Hawkes - 0.85
        val deltaHawkes = BayesianMath.computeDeltaHawkes(summary.meanHawkesIntensity)

        val ewmaRealizedEdgeBps = finiteOr(summary.ewmaRealizedEdgeBps, 0.0)
        val blendedEdgeBps = if (summary.closedTradesCount > 0) {
            0.80 * ewmaRealizedEdgeBps + 0.20 * clip(avgMarkout5sBps, -10.0, 20.0)
        } else {
            clip(avgMarkout5sBps, -10.0, 20.0)
        }

        out[0] = 1.0
        out[1] = clip(meanRegimeScore + 0.15 * max(0.0, deltaHawkes), 0.0, 1.0)
        out[2] = clip(2.0 * (marketBreadth - 0.5), -1.0, 1.0)
        out[3] = tanh(ln(clip(meanRhoSigma, 0.25, 4.0)))
        out[4] = clip(compositeToxicity + 0.10 * max(0.0, deltaHawkes), 0.0, 1.0)
        out[5] = clip(blendedEdgeBps / 15.0, -1.0, 1.0)

        statsOut.meanRegimeScore = meanRegimeScore
        statsOut.meanRhoSigma = meanRhoSigma
        statsOut.compositeToxicity = compositeToxicity
        statsOut.marketBreadth = marketBreadth
        statsOut.ddNorm = ddNorm
        statsOut.meanOrderflowEntropy = meanOrderflowEntropy
        statsOut.meanLiquidityVacuum = meanLiquidityVacuum
        statsOut.innovSurprise = innovSurprise
        statsOut.ewmaFeedJitterMs = ewmaFeedJitterMs
        statsOut.deltaHawkes = deltaHawkes
        statsOut.riskOffActive = riskOffActive
        return statsOut
    }

    /**
     * Online rank-1 Variable-Forgetting Sherman-Morrison RLS update (O(36) scalar loops):
     *   lambda_t = 0.96 + 0.035 * exp(-KL_Surprise)
     */
    fun recordReward(
        rewardBps: Double,
        entryContext: DoubleArray,
        slRiskBps: Double = 35.0,
        klSurpriseOverride: Double = lastKlSurprise,
    ) {
        if (!rewardBps.isFinite() || entryContext.size < BayesianMath.DIM) return
        val x = ctxScratch
        for (i in 0 until BayesianMath.DIM) {
            val v = entryContext[i]
            if (!v.isFinite()) return
            x[i] = v
        }

        val p = covP
        val g = gScratch
        val k = kScratch
        val dim = BayesianMath.DIM

        for (i in 0 until dim) {
            var sum = 0.0
            val rowOffset = i * dim
            for (j in 0 until dim) {
                sum += p[rowOffset + j] * x[j]
            }
            g[i] = sum
        }

        var xPg = 0.0
        for (i in 0 until dim) xPg += x[i] * g[i]
        val lambdaT = BayesianMath.computeVariableForgetting(klSurpriseOverride)
        lastLambdaT = lambdaT
        val kappa = max(lambdaT, lambdaT + xPg)

        for (i in 0 until dim) k[i] = g[i] / kappa

        var pred = 0.0
        for (i in 0 until dim) pred += theta[i] * x[i]

        val denom = max(35.0, if (slRiskBps.isFinite()) slRiskBps else 35.0)
        val rMult = rewardBps / denom
        val target = if (rMult >= 0.0) 2.0 * tanh(rMult / 2.0) else tanh(rMult)
        val err = target - pred

        for (i in 0 until dim) {
            theta[i] = clip(theta[i] + k[i] * err, -5.0, 5.0)
        }

        val invGamma = 1.0 / lambdaT
        for (i in 0 until dim) {
            for (j in i until dim) {
                val rawIj = (p[i * dim + j] - k[i] * g[j]) * invGamma
                val rawJi = (p[j * dim + i] - k[j] * g[i]) * invGamma
                val sym = 0.5 * (rawIj + rawJi)
                val mixed = if (i == j) {
                    (1.0 - BayesianMath.RLS_ETA_P) * sym + BayesianMath.RLS_ETA_P * 0.08
                } else {
                    (1.0 - BayesianMath.RLS_ETA_P) * sym
                }
                p[i * dim + j] = mixed
                p[j * dim + i] = mixed
            }
        }

        for (i in 0 until dim) {
            p[i * dim + i] = clip(p[i * dim + i], BayesianMath.RLS_P_MIN, BayesianMath.RLS_P_MAX)
        }
        for (i in 0 until dim) {
            val pii = p[i * dim + i]
            for (j in i + 1 until dim) {
                val pjj = p[j * dim + j]
                val maxOff = 0.95 * sqrt(pii * pjj)
                val clamped = clip(p[i * dim + j], -maxOff, maxOff)
                p[i * dim + j] = clamped
                p[j * dim + i] = clamped
            }
        }

        rlsUpdatesCount += 1
        lastDiagnostics = lastDiagnostics.copy(lastLambdaT = lambdaT, rlsUpdatesCount = rlsUpdatesCount)
    }

    fun evaluate(summary: SupervisorTelemetrySummary, nowMs: Long = System.currentTimeMillis()): BrainSupervisorParams {
        val x = ctxScratch
        val stats = computeContextInto(summary, x, statsScratch)

        val dtMs = if (lastEvaluatedAtMs >= 0L && nowMs >= lastEvaluatedAtMs) nowMs - lastEvaluatedAtMs else 0L
        if (nowMs >= 0L) lastEvaluatedAtMs = nowMs

        val crisisTriggered = stats.riskOffActive ||
            stats.ddNorm >= 0.75 ||
            stats.compositeToxicity >= 0.70 ||
            stats.ewmaFeedJitterMs >= 800.0

        val b = beliefs
        val bPrior = priorBeliefs
        for (j in 0 until 3) {
            bPrior[j] = clip(
                b[0] * BayesianMath.TRANSITION_MATRIX[0][j] +
                    b[1] * BayesianMath.TRANSITION_MATRIX[1][j] +
                    b[2] * BayesianMath.TRANSITION_MATRIX[2][j],
                BayesianMath.PROB_FLOOR,
                1.0,
            )
        }

        if (currentRegime == SupervisorRegime.TOXIC_HALT &&
            !crisisTriggered &&
            stats.compositeToxicity < 0.35 &&
            dtMs > 0L
        ) {
            val decayFactor = exp(-dtMs / 10_000.0)
            val nextPriorToxic = max(BayesianMath.PROB_FLOOR, bPrior[2] * decayFactor)
            val freedMass = max(0.0, bPrior[2] - nextPriorToxic)
            bPrior[2] = nextPriorToxic
            bPrior[0] = clip(bPrior[0] + 0.25 * freedMass, BayesianMath.PROB_FLOOR, 1.0)
            bPrior[1] = clip(bPrior[1] + 0.75 * freedMass, BayesianMath.PROB_FLOOR, 1.0)
        }

        val obs = obsVec
        obs[0] = stats.meanRegimeScore
        obs[1] = stats.meanRhoSigma
        obs[2] = stats.compositeToxicity
        obs[3] = stats.marketBreadth
        obs[4] = stats.ddNorm
        obs[5] = stats.meanOrderflowEntropy

        var maxLogPost = Double.NEGATIVE_INFINITY
        for (k in 0 until 3) {
            var lp = ln(bPrior[k] + BayesianMath.PROB_FLOOR) + BayesianMath.huberGaussianLogLikelihood(obs, k)
            if (k == 2 && crisisTriggered) {
                lp += 6.0
            }
            logPost[k] = lp
            if (lp > maxLogPost) maxLogPost = lp
        }

        var sumExp = 0.0
        for (k in 0 until 3) {
            val w = exp(logPost[k] - maxLogPost) + BayesianMath.PROB_FLOOR
            b[k] = w
            sumExp += w
        }
        val invSum = if (sumExp > 0.0) 1.0 / sumExp else 1.0 / 3.0
        for (k in 0 until 3) b[k] = clip(b[k] * invSum, BayesianMath.PROB_FLOOR, 1.0)
        val exactSum = b[0] + b[1] + b[2]
        b[0] /= exactSum
        b[1] /= exactSum
        b[2] /= exactSum

        val bTrend = b[0]
        val bRang = b[1]
        val bToxic = b[2]

        currentRegime = when {
            currentRegime == SupervisorRegime.TOXIC_HALT -> {
                if (bToxic < 0.35) {
                    if (bTrend > bRang + 0.05) SupervisorRegime.TRENDING else SupervisorRegime.RANGING
                } else {
                    SupervisorRegime.TOXIC_HALT
                }
            }
            bToxic > 0.52 -> SupervisorRegime.TOXIC_HALT
            else -> if (bTrend > bRang + 0.05) SupervisorRegime.TRENDING else SupervisorRegime.RANGING
        }

        var klSurprise = 0.0
        for (k in 0 until 3) {
            klSurprise += b[k] * ln((b[k] + BayesianMath.PROB_FLOOR) / (bPrior[k] + BayesianMath.PROB_FLOOR))
        }
        if (!klSurprise.isFinite() || klSurprise < 0.0) klSurprise = 0.0
        lastKlSurprise = klSurprise
        lastLambdaT = BayesianMath.computeVariableForgetting(klSurprise)

        val jitterTerm = tanh(stats.ewmaFeedJitterMs / 400.0)
        val innovTerm = tanh(0.5 * max(0.0, stats.innovSurprise - 1.0))
        val uncertainty = clip(
            0.35 * tanh(klSurprise) +
                0.30 * innovTerm +
                0.20 * stats.compositeToxicity +
                0.15 * jitterTerm,
            0.0,
            1.0,
        )

        var edgeMean = 0.0
        for (i in 0 until BayesianMath.DIM) edgeMean += theta[i] * x[i]

        // Prevent permanent single-trade lockout in calm markets with tiny/non-crisis loss while keeping multi-trade negative alpha vetoes intact
        if (rlsUpdatesCount > 0 && edgeMean < 0.0 && !crisisTriggered && stats.compositeToxicity < 0.35 && stats.ddNorm < 0.35 && dtMs > 0L) {
            val relaxTauMs = if (rlsUpdatesCount < 3) 20_000.0 else 90_000.0
            val relaxFactor = exp(-dtMs / relaxTauMs)
            val targetIntercept = 0.12 - (edgeMean - theta[0])
            theta[0] = clip(targetIntercept + (theta[0] - targetIntercept) * relaxFactor, -5.0, 5.0)
            edgeMean = 0.0
            for (i in 0 until BayesianMath.DIM) edgeMean += theta[i] * x[i]
        }

        var edgeVar = 0.0
        val p = covP
        for (i in 0 until BayesianMath.DIM) {
            var rowDot = 0.0
            val rowOffset = i * BayesianMath.DIM
            for (j in 0 until BayesianMath.DIM) rowDot += p[rowOffset + j] * x[j]
            edgeVar += x[i] * rowDot
        }
        val edgeStd = sqrt(max(0.0, edgeVar))
        val sampleMaturity = min(1.0, rlsUpdatesCount.toDouble() / 3.0)
        val lcbPenaltyWeight = 0.20 * sampleMaturity
        val edgeScore = tanh(edgeMean - lcbPenaltyWeight * edgeStd)

        val kellyScale = clip(
            0.32 *
                (1.0 - 0.65 * uncertainty) *
                (1.0 - 0.50 * bToxic) *
                (1.0 + 0.30 * edgeScore) *
                (1.0 - 0.45 * stats.ddNorm),
            0.15,
            0.45,
        )

        val ofiThreshold = clip(
            0.45 +
                0.90 * uncertainty +
                0.85 * bToxic -
                0.15 * bTrend * (1.0 - uncertainty) -
                0.12 * max(0.0, edgeScore),
            0.25,
            2.50,
        )

        val hawkesThreshold = clip(
            0.25 + 0.25 * uncertainty + 0.20 * bToxic - 0.08 * bTrend * (1.0 - uncertainty),
            0.15,
            0.75,
        )

        val jitterNorm300 = tanh(stats.ewmaFeedJitterMs / 300.0)
        val adverseCancelBps = clip(
            4.5 +
                4.0 * jitterNorm300 +
                3.5 * max(0.0, stats.meanRhoSigma - 1.0) -
                2.0 * bToxic * (1.0 - jitterNorm300),
            2.0,
            20.0,
        )

        val quoteTtlMs = clip(
            3_500.0 *
                (1.0 - 0.45 * uncertainty - 0.30 * bToxic + 0.25 * bRang * (1.0 - uncertainty)) +
                1.5 * min(1_000.0, stats.ewmaFeedJitterMs),
            1_500.0,
            8_000.0,
        ).roundToLong()

        val atrTrailMult = clip(
            1.90 + 0.80 * bTrend * (1.0 - uncertainty) - 0.55 * bToxic - 0.25 * bRang,
            1.2,
            3.0,
        )

        val pairBlacklist = ArrayList<String>()
        for (i in summary.perPairStats.indices) {
            val ps = summary.perPairStats[i]
            if (!allowedPairsSet.contains(ps.symbol)) continue
            val advProb = finiteOr(ps.adverseProb, 0.4)
            val spoof = finiteOr(ps.spoofScore, 0.0)
            val vac = finiteOr(ps.liquidityVacuumRatio, 0.0)
            val toxicByFill = advProb > 0.66 && ps.fillCount >= 3
            val toxicByMarkout = ps.markout5sBps < -3.0 && ps.fillCount >= 3
            val toxicBySpoofVacuum = spoof > 0.80 && vac > 0.75
            if (toxicByFill || toxicByMarkout || toxicBySpoofVacuum) {
                pairBlacklist.add(ps.symbol)
            }
        }

        lastDiagnostics = BayesianBrainDiagnostics(
            beliefs = BayesianBeliefs(bTrend, bRang, bToxic),
            regime = currentRegime,
            bayesianSurprise = tanh(klSurprise),
            klSurprise = klSurprise,
            innovationSurprise = stats.innovSurprise,
            uncertainty = uncertainty,
            orderflowEntropy = stats.meanOrderflowEntropy,
            liquidityVacuum = stats.meanLiquidityVacuum,
            compositeToxicity = stats.compositeToxicity,
            edgeMean = edgeMean,
            edgeStd = edgeStd,
            edgeScore = edgeScore,
            rlsUpdatesCount = rlsUpdatesCount,
        )

        val signStr = if (edgeScore >= 0.0) "+" else ""
        val rationale = String.format(
            java.util.Locale.US,
            "HMM[%.0f/%.0f/%.0f] U=%.2f H=%.2f Edge=%s%.2f",
            bTrend * 100.0,
            bRang * 100.0,
            bToxic * 100.0,
            uncertainty,
            stats.meanOrderflowEntropy,
            signStr,
            edgeScore,
        )

        return BrainSupervisorParams(
            regime = currentRegime,
            pairBlacklist = pairBlacklist,
            ofiThreshold = ofiThreshold,
            hawkesThreshold = hawkesThreshold,
            adverseCancelBps = adverseCancelBps,
            kellyScale = kellyScale,
            quoteTtlMs = quoteTtlMs,
            atrTrailMult = atrTrailMult,
            updatedAtMs = nowMs,
            source = SupervisorSource.BAYESIAN_BRAIN,
            rationale = rationale,
        )
    }
}

class SlowSupervisor(
    intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val allowedPairs: Array<String> = SovereignConfig.TRADING_PAIRS,
) {
    companion object {
        const val MIN_INTERVAL_MS: Long = 1_000L
        const val DEFAULT_INTERVAL_MS: Long = 5_000L
        const val MAX_INTERVAL_MS: Long = 60_000L

        fun clampParams(
            raw: BrainSupervisorParams,
            allowedPairs: Array<String> = SovereignConfig.TRADING_PAIRS,
            nowMs: Long = raw.updatedAtMs,
        ): BrainSupervisorParams {
            val allowedSet = allowedPairs.toHashSet()
            val cleanedBlacklist = raw.pairBlacklist.filter { allowedSet.contains(it) }.distinct()
            return BrainSupervisorParams(
                regime = raw.regime,
                pairBlacklist = cleanedBlacklist,
                ofiThreshold = clip(raw.ofiThreshold, 0.25, 2.50),
                hawkesThreshold = clip(raw.hawkesThreshold, 0.15, 0.75),
                adverseCancelBps = clip(raw.adverseCancelBps, 2.0, 20.0),
                kellyScale = clip(raw.kellyScale, 0.15, 0.45),
                quoteTtlMs = clip(raw.quoteTtlMs.toDouble(), 1_500.0, 8_000.0).roundToLong(),
                atrTrailMult = clip(raw.atrTrailMult, 1.2, 3.0),
                updatedAtMs = nowMs,
                source = raw.source,
                rationale = raw.rationale.trim().take(180).ifEmpty { BrainSupervisorParams.DEFAULT.rationale },
            )
        }
    }

    val effectiveIntervalMs: Long = intervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
    private val brain = BayesianSupervisor(allowedPairs)
    private var currentParams: BrainSupervisorParams = BrainSupervisorParams.DEFAULT
    private var adaptiveParams: SupervisorParams = SupervisorParams.DEFAULT
    private var lastAttemptAtMs: Long = 0L

    fun getParams(): BrainSupervisorParams = currentParams

    fun getAdaptiveParams(): SupervisorParams = adaptiveParams

    fun getDiagnostics(): BayesianBrainDiagnostics = brain.getDiagnostics()

    fun getTheta(out: DoubleArray = DoubleArray(BayesianMath.DIM)): DoubleArray = brain.getTheta(out)

    fun getCovarianceDiagonal(out: DoubleArray = DoubleArray(BayesianMath.DIM)): DoubleArray =
        brain.getCovarianceDiagonal(out)

    fun exportState(): PersistedBayesianBrainState = brain.exportState()

    fun hydrateState(state: PersistedBayesianBrainState?): Boolean {
        val ok = brain.hydrateState(state)
        if (ok) {
            val diag = brain.getDiagnostics()
            currentParams = currentParams.copy(
                regime = diag.regime,
                source = SupervisorSource.BAYESIAN_BRAIN,
            )
            adaptiveParams = currentParams.toAdaptiveParams()
        }
        return ok
    }

    fun reset() {
        brain.reset()
        currentParams = BrainSupervisorParams.DEFAULT
        adaptiveParams = SupervisorParams.DEFAULT
        lastAttemptAtMs = 0L
    }

    fun computeContextInto(summary: SupervisorTelemetrySummary, out: DoubleArray) {
        brain.computeContextInto(summary, out)
    }

    fun recordReward(rewardBps: Double, entryContext: DoubleArray, slRiskBps: Double = 35.0) {
        brain.recordReward(rewardBps, entryContext, slRiskBps)
    }

    fun getNextRunInSeconds(nowMs: Long = System.currentTimeMillis()): Int {
        if (lastAttemptAtMs <= 0L) return 0
        val rem = effectiveIntervalMs - max(0L, nowMs - lastAttemptAtMs)
        return max(0, kotlin.math.ceil(rem / 1_000.0).toInt())
    }

    fun maybeEvaluate(summary: SupervisorTelemetrySummary, nowMs: Long): Boolean {
        if (lastAttemptAtMs > 0L && nowMs - lastAttemptAtMs < effectiveIntervalMs) {
            return false
        }
        evaluateSync(summary, nowMs)
        return true
    }

    fun evaluateSync(summary: SupervisorTelemetrySummary, nowMs: Long = System.currentTimeMillis()): BrainSupervisorParams {
        lastAttemptAtMs = nowMs
        val next = brain.evaluate(summary, nowMs)
        currentParams = clampParams(next, allowedPairs, nowMs)
        adaptiveParams = currentParams.toAdaptiveParams()
        return currentParams
    }
}
