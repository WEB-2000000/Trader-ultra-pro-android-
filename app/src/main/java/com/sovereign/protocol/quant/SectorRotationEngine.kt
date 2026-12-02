package com.sovereign.protocol.quant

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.MathUtils.LN2
import com.sovereign.protocol.core.MathUtils.clip
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Zero-Allocation Cross-Sectional Sector Rotation, Bayesian Toxicity Filter & Pairwise Covariance Engine.
 */
class SectorRotationEngine(
    private val count: Int = SovereignConfig.PAIR_COUNT,
    private val btcIndex: Int = SovereignConfig.BTC_INDEX,
    initialTopK: Int = 5,
    private val recomputeCadenceMs: Long = 500L,
) {
    companion object {
        const val TAU_FAST_MS: Double = 60_000.0
        const val TAU_MEDIUM_MS: Double = 900_000.0
        const val TAU_NET_FLOW_MS: Double = 180_000.0
        const val TOX_HALF_LIFE_MS: Double = 300_000.0
        const val TOXICITY_QUARANTINE_MS: Long = 300_000L
        const val BETA_TOX_PRIOR_ALPHA: Double = 2.0
        const val BETA_TOX_PRIOR_BETA: Double = 3.0
        const val SIGMA_RS_MIN: Double = 1e-4
        const val SIGMA_NF_MIN: Double = 0.05
        const val SIGMA_OFI_MIN: Double = 0.05

        // Fast zero-libm exp(-x) for x >= 0: 3rd-order Taylor for x <= 0.02 (<1e-9 err), Padé (2,2) otherwise
        @JvmStatic
        fun fastExpNeg(x: Double): Double {
            if (x.isNaN()) return 1.0
            if (x <= 0.0) return 1.0
            if (x >= 28.0) return 0.0
            if (x <= 0.02) {
                return 1.0 - x * (1.0 - 0.5 * x * (1.0 - x / 3.0))
            }
            var r = x
            var sq = 0
            while (r > 1.25 && sq < 5) {
                r *= 0.5
                sq++
            }
            val r2 = r * r
            val c12 = (1.0 / 12.0) * r2
            val num = 1.0 - 0.5 * r + c12
            val den = 1.0 + 0.5 * r + c12
            var res = if (num > 0.0) num / den else 0.0
            for (i in 0 until sq) res *= res
            return res
        }
    }

    var topK: Int = max(1, initialTopK)
        private set

    // Flat per-pair primitive arrays
    val initializedMid = BooleanArray(count)
    private val lastMidTsMs = LongArray(count)
    private val lastMidPrice = DoubleArray(count)
    private val lastLogMid = DoubleArray(count)
    private val muFast = DoubleArray(count)
    private val muMedium = DoubleArray(count)
    val fastReturn = DoubleArray(count)
    val mediumReturn = DoubleArray(count)

    private val lastTradeTsMs = LongArray(count)
    private val fBuy = DoubleArray(count)
    private val fSell = DoubleArray(count)
    val netFlow = DoubleArray(count)
    val leadOfi = DoubleArray(count)

    val fillCount = IntArray(count)
    val adverseFillCount = IntArray(count)
    val decayedFillCount = DoubleArray(count)
    val decayedAdverseCount = DoubleArray(count)
    private val lastToxDecayTsMs = LongArray(count)
    private val lastCalmRecoveryStepMs = LongArray(count)
    val ewmaMarkout5sBps = DoubleArray(count)
    val quarantineUntilMs = LongArray(count)

    // Cross-sectional cached outputs
    val relativeStrength = DoubleArray(count)
    val toxPenalty = DoubleArray(count)
    val sectorScore = DoubleArray(count)
    val sectorRank = IntArray(count) { -1 } // -1 == null
    val sectorScale = DoubleArray(count) { 1.0 }
    val entryPermitted = BooleanArray(count)
    val pairTradeable = BooleanArray(count) { true }
    val pairBuyReady = BooleanArray(count) { false }

    // Pairwise EWMA return covariance matrix
    private val ewmaRetMean = DoubleArray(count)
    private val ewmaRetVar = DoubleArray(count)
    private val ewmaRetCov = DoubleArray(count * count)
    private val corrSampleCount = IntArray(count)

    // Pre-allocated index scratches for sorting without ArrayList allocation
    private val activeIdxScratch = IntArray(count)
    private val nonQuarantinedIdxScratch = IntArray(count)

    private var dirty = true
    private var buyReadyPromotedDirty = false
    private var lastRecomputeMs = 0L
    private var lastCorrUpdateMs = 0L
    var marketBreadth: Double = 0.0
        private set
    var riskOffActive: Boolean = false
        private set
    var btcFastReturn: Double = 0.0
        private set
    var activePairsCount: Int = 0
        private set
    private var initializedPairsCount: Int = 0
    private var lastComputedInitCount: Int = 0

    fun setDynamicTopK(k: Int) {
        val next = max(5, min(count, k))
        if (next != topK) {
            topK = next
            dirty = true
        }
    }

    fun setPairTradeable(idx: Int, tradeable: Boolean) {
        if (idx in 0 until count && pairTradeable[idx] != tradeable) {
            pairTradeable[idx] = tradeable
            dirty = true
        }
    }

    fun setPairReadiness(idx: Int, tradeable: Boolean, buyReady: Boolean) {
        if (idx !in 0 until count) return
        if (pairTradeable[idx] != tradeable || pairBuyReady[idx] != buyReady) {
            val promoted = !pairBuyReady[idx] && buyReady
            pairTradeable[idx] = tradeable
            pairBuyReady[idx] = buyReady
            dirty = true
            if (promoted) {
                buyReadyPromotedDirty = true
            }
        }
    }

    fun getPairCorrelation(idxA: Int, idxB: Int): Double {
        if (idxA !in 0 until count || idxB !in 0 until count) return 0.0
        if (idxA == idxB) return 1.0
        if (corrSampleCount[idxA] < 3 || corrSampleCount[idxB] < 3) return 0.0
        val varA = ewmaRetVar[idxA]
        val varB = ewmaRetVar[idxB]
        if (varA <= 1e-12 || varB <= 1e-12) return 0.0
        val cov = ewmaRetCov[idxA * count + idxB]
        return clip(cov / sqrt(varA * varB), -1.0, 1.0)
    }

    fun getMaxCorrelationWithOpen(idx: Int, hasOpenPosition: BooleanArray): Double {
        var maxCorr = 0.0
        for (i in 0 until count) {
            if (i == idx || !hasOpenPosition[i]) continue
            val c = getPairCorrelation(idx, i)
            if (c > maxCorr) maxCorr = c
        }
        return maxCorr
    }

    fun getLeaderSpilloverBoost(idx: Int): Double {
        if (idx !in 0 until count || !initializedMid[idx] || corrSampleCount[idx] < 3) return 0.0
        var bestSpill = 0.0
        for (i in 0 until count) {
            if (i == idx || !initializedMid[i]) continue
            val otherFast = fastReturn[i]
            if (otherFast <= 0.00025) continue
            val leadGap = otherFast - fastReturn[idx]
            if (leadGap <= 0.0) continue
            val corr = getPairCorrelation(idx, i)
            if (corr < 0.55) continue
            val spill = clip((corr * leadGap * 1e4) / 8.0, 0.0, 1.0)
            if (spill > bestSpill) bestSpill = spill
        }
        return bestSpill
    }

    private fun applyToxDecay(idx: Int, nowMs: Long) {
        val last = lastToxDecayTsMs[idx]
        if (decayedAdverseCount[idx] == 0.0 && decayedFillCount[idx] == 0.0 && ewmaMarkout5sBps[idx] == 0.0) {
            if (nowMs > last) lastToxDecayTsMs[idx] = nowMs
            return
        }
        if (last > 0L && nowMs > last) {
            val dtMs = (nowMs - last).toDouble()
            val decay = fastExpNeg((dtMs * LN2) / TOX_HALF_LIFE_MS)
            decayedAdverseCount[idx] *= decay
            decayedFillCount[idx] *= decay
            ewmaMarkout5sBps[idx] *= decay
        }
        lastToxDecayTsMs[idx] = max(last, nowMs)
    }

    fun computeAdverseProb(idx: Int): Double =
        (decayedAdverseCount[idx] + BETA_TOX_PRIOR_ALPHA) /
            (decayedFillCount[idx] + BETA_TOX_PRIOR_ALPHA + BETA_TOX_PRIOR_BETA)

    fun onMidPrice(idx: Int, midPrice: Double, nowMs: Long, leadOfiVal: Double = Double.NaN) {
        if (idx !in 0 until count || !midPrice.isFinite() || midPrice <= 0.0 || nowMs <= 0L) return
        val logMid = if (midPrice == lastMidPrice[idx]) {
            lastLogMid[idx]
        } else {
            val l = ln(midPrice)
            lastMidPrice[idx] = midPrice
            lastLogMid[idx] = l
            l
        }
        if (!initializedMid[idx]) {
            initializedMid[idx] = true
            initializedPairsCount++
            lastMidTsMs[idx] = nowMs
            muFast[idx] = logMid
            muMedium[idx] = logMid
            fastReturn[idx] = 0.0
            mediumReturn[idx] = 0.0
        } else {
            val dtMs = max(0L, nowMs - lastMidTsMs[idx]).toDouble()
            if (dtMs > 0.0) {
                val alpha1 = 1.0 - fastExpNeg(dtMs / TAU_FAST_MS)
                val alpha2 = 1.0 - fastExpNeg(dtMs / TAU_MEDIUM_MS)
                muFast[idx] += alpha1 * (logMid - muFast[idx])
                muMedium[idx] += alpha2 * (logMid - muMedium[idx])
                lastMidTsMs[idx] = nowMs
            }
            lastLogMid[idx] = logMid
            fastReturn[idx] = logMid - muFast[idx]
            mediumReturn[idx] = logMid - muMedium[idx]
        }
        if (leadOfiVal.isFinite()) {
            leadOfi[idx] = leadOfiVal
        }
        dirty = true
    }

    fun onTrade(idx: Int, isBuy: Boolean, price: Double, amount: Double, nowMs: Long) {
        if (idx !in 0 until count || !price.isFinite() || price <= 0.0 || !amount.isFinite() || amount <= 0.0 || nowMs <= 0L) return
        val dtMs = if (lastTradeTsMs[idx] > 0L) max(0L, nowMs - lastTradeTsMs[idx]).toDouble() else 0.0
        val decay = if (dtMs > 0.0) fastExpNeg(dtMs / TAU_NET_FLOW_MS) else 1.0
        val notional = price * amount
        fBuy[idx] = decay * fBuy[idx] + (if (isBuy) notional else 0.0)
        fSell[idx] = decay * fSell[idx] + (if (!isBuy) notional else 0.0)
        lastTradeTsMs[idx] = nowMs
        netFlow[idx] = clip((fBuy[idx] - fSell[idx]) / (fBuy[idx] + fSell[idx] + 1e-12), -1.0, 1.0)
        dirty = true
    }

    fun recordFillMarkout(idx: Int, markout5sBps: Double, nowMs: Long) {
        if (idx !in 0 until count || !markout5sBps.isFinite() || nowMs <= 0L) return
        applyToxDecay(idx, nowMs)
        val prevDecayed = decayedFillCount[idx]
        fillCount[idx] += 1
        decayedFillCount[idx] += 1.0
        if (markout5sBps < 0.0) {
            adverseFillCount[idx] += 1
            decayedAdverseCount[idx] += 1.0
        }
        ewmaMarkout5sBps[idx] = if (prevDecayed < 0.25) markout5sBps else 0.80 * ewmaMarkout5sBps[idx] + 0.20 * markout5sBps
        val pAdv = computeAdverseProb(idx)
        if (decayedFillCount[idx] >= 2.5 && (pAdv > 0.68 || ewmaMarkout5sBps[idx] < -2.5)) {
            quarantineUntilMs[idx] = max(quarantineUntilMs[idx], nowMs + TOXICITY_QUARANTINE_MS)
        }
        dirty = true
    }

    fun checkCalmMarketRecovery(
        idx: Int,
        rhoSigma: Double,
        spoofScore: Double,
        ofiEma: Double,
        nowMs: Long,
    ): Boolean {
        if (idx !in 0 until count) return false
        val qUntil = quarantineUntilMs[idx]
        if (qUntil <= 0L) return false
        applyToxDecay(idx, nowMs)
        if (nowMs >= qUntil) {
            quarantineUntilMs[idx] = 0L
            return false
        }
        if (rhoSigma < 1.20 && spoofScore < 0.35 && ofiEma > 0.15 && netFlow[idx] > 0.0 &&
            nowMs - lastCalmRecoveryStepMs[idx] >= 50L
        ) {
            decayedAdverseCount[idx] *= 0.5
            decayedFillCount[idx] *= 0.5
            ewmaMarkout5sBps[idx] *= 0.5
            lastCalmRecoveryStepMs[idx] = nowMs
            if (computeAdverseProb(idx) < 0.56 && ewmaMarkout5sBps[idx] > -1.0) {
                quarantineUntilMs[idx] = 0L
                dirty = true
                return true
            }
            dirty = true
        }
        return false
    }

    fun isQuarantined(idx: Int, nowMs: Long): Boolean {
        if (idx !in 0 until count) return false
        if (quarantineUntilMs[idx] <= 0L) return false
        applyToxDecay(idx, nowMs)
        if (nowMs >= quarantineUntilMs[idx]) {
            quarantineUntilMs[idx] = 0L
            return false
        }
        return true
    }

    fun clearAllQuarantines() {
        for (i in 0 until count) {
            quarantineUntilMs[i] = 0L
            decayedAdverseCount[i] = 0.0
            decayedFillCount[i] = 0.0
            ewmaMarkout5sBps[i] = 0.0
            toxPenalty[i] = 0.0
        }
        dirty = true
    }

    fun maybeRecompute(nowMs: Long, force: Boolean = false) {
        if (!force && !buyReadyPromotedDirty) {
            if (!dirty && nowMs - lastRecomputeMs < recomputeCadenceMs) return
            if (lastRecomputeMs > 0L && nowMs - lastRecomputeMs < recomputeCadenceMs && initializedPairsCount == lastComputedInitCount) return
        }
        recomputeNow(nowMs)
    }

    fun recomputeNow(nowMs: Long) {
        lastRecomputeMs = nowMs
        dirty = false
        buyReadyPromotedDirty = false
        lastComputedInitCount = initializedPairsCount

        var n = 0
        for (i in 0 until count) {
            applyToxDecay(i, nowMs)
            if (quarantineUntilMs[i] > 0L && nowMs >= quarantineUntilMs[i]) {
                quarantineUntilMs[i] = 0L
            }
            if (initializedMid[i]) {
                activeIdxScratch[n++] = i
            } else {
                relativeStrength[i] = 0.0
                sectorScore[i] = 0.0
                sectorRank[i] = -1
                sectorScale[i] = 1.0
                entryPermitted[i] = false
            }
        }
        activePairsCount = n
        if (n == 0) {
            marketBreadth = 0.0
            riskOffActive = false
            btcFastReturn = 0.0
            return
        }

        var sumR1 = 0.0
        var sumR2 = 0.0
        var posFlow = 0
        for (k in 0 until n) {
            val i = activeIdxScratch[k]
            val r1 = if (fastReturn[i].isFinite()) fastReturn[i] else 0.0
            val r2 = if (mediumReturn[i].isFinite()) mediumReturn[i] else 0.0
            val nf = if (netFlow[i].isFinite()) netFlow[i] else 0.0
            fastReturn[i] = r1
            mediumReturn[i] = r2
            netFlow[i] = nf
            if (!leadOfi[i].isFinite()) leadOfi[i] = 0.0
            sumR1 += r1
            sumR2 += r2
            if (nf > 0.0) posFlow++
        }
        val meanR1 = sumR1 / n.toDouble()
        val meanR2 = sumR2 / n.toDouble()
        marketBreadth = posFlow.toDouble() / n.toDouble()
        btcFastReturn = if (initializedMid[btcIndex] && fastReturn[btcIndex].isFinite()) fastReturn[btcIndex] else 0.0
        riskOffActive = initializedMid[btcIndex] && btcFastReturn < -0.004 && marketBreadth < 0.25

        var sumRs = 0.0
        var sumNf = 0.0
        var sumOfi = 0.0
        for (k in 0 until n) {
            val i = activeIdxScratch[k]
            val rs = 0.60 * (fastReturn[i] - meanR1) + 0.40 * (mediumReturn[i] - meanR2)
            relativeStrength[i] = if (rs.isFinite()) rs else 0.0
            val pAdv = computeAdverseProb(i)
            val qed = quarantineUntilMs[i] > 0L && nowMs < quarantineUntilMs[i]
            val ewmaMk = if (ewmaMarkout5sBps[i].isFinite()) ewmaMarkout5sBps[i] else 0.0
            val baseTox = if (decayedFillCount[i] > 0.05) {
                max(0.0, (pAdv - 0.42) * 2.5) + max(0.0, -ewmaMk / 3.5)
            } else 0.0
            toxPenalty[i] = clip(if (qed) max(1.25, baseTox) else baseTox, 0.0, 2.5)
            sumRs += relativeStrength[i]
            sumNf += netFlow[i]
            sumOfi += leadOfi[i]
        }

        val meanRs = sumRs / n.toDouble()
        val meanNf = sumNf / n.toDouble()
        val meanOfi = sumOfi / n.toDouble()

        var varRs = 0.0
        var varNf = 0.0
        var varOfi = 0.0
        for (k in 0 until n) {
            val i = activeIdxScratch[k]
            val dRs = relativeStrength[i] - meanRs
            val dNf = netFlow[i] - meanNf
            val dOfi = leadOfi[i] - meanOfi
            varRs += dRs * dRs
            varNf += dNf * dNf
            varOfi += dOfi * dOfi
        }

        val sigmaRs = max(SIGMA_RS_MIN, sqrt(max(0.0, varRs / n.toDouble())))
        val sigmaNf = max(SIGMA_NF_MIN, sqrt(max(0.0, varNf / n.toDouble())))
        val sigmaOfi = max(SIGMA_OFI_MIN, sqrt(max(0.0, varOfi / n.toDouble())))

        var nqCount = 0
        for (k in 0 until n) {
            val i = activeIdxScratch[k]
            val zRs = (relativeStrength[i] - meanRs) / sigmaRs
            val zNf = (netFlow[i] - meanNf) / sigmaNf
            val zOfi = (leadOfi[i] - meanOfi) / sigmaOfi
            val rawSc = 0.45 * zRs + 0.40 * zNf + 0.15 * zOfi - toxPenalty[i]
            val sc = if (rawSc.isFinite()) clip(rawSc, -3.0, 3.0) else 0.0
            sectorScore[i] = sc
            sectorScale[i] = clip(0.90 + 0.15 * sc, 0.60, 1.20)
            sectorRank[i] = -1
            entryPermitted[i] = false
            if (quarantineUntilMs[i] <= 0L || nowMs >= quarantineUntilMs[i]) {
                nonQuarantinedIdxScratch[nqCount++] = i
            }
        }

        // In-place insertion sort over primitive indices: Tier 2 (buy-ready) > Tier 1 (tradeable) > Tier 0 (blocked)
        for (p in 1 until nqCount) {
            val keyIdx = nonQuarantinedIdxScratch[p]
            var j = p - 1
            while (j >= 0) {
                val candIdx = nonQuarantinedIdxScratch[j]
                val keyTier = if (pairBuyReady[keyIdx]) 2 else if (pairTradeable[keyIdx]) 1 else 0
                val candTier = if (pairBuyReady[candIdx]) 2 else if (pairTradeable[candIdx]) 1 else 0
                val keyBeats = when {
                    keyTier != candTier -> keyTier > candTier
                    sectorScore[keyIdx] != sectorScore[candIdx] -> sectorScore[keyIdx] > sectorScore[candIdx]
                    netFlow[keyIdx] != netFlow[candIdx] -> netFlow[keyIdx] > netFlow[candIdx]
                    else -> keyIdx < candIdx
                }
                if (!keyBeats) break
                nonQuarantinedIdxScratch[j + 1] = candIdx
                j--
            }
            nonQuarantinedIdxScratch[j + 1] = keyIdx
        }

        val narrowBreadth = marketBreadth < 0.45 && !riskOffActive
        val minScore = if (narrowBreadth) -0.25 else if (marketBreadth >= 0.25) -0.25 else 0.10
        for (posIdx in 0 until nqCount) {
            val i = nonQuarantinedIdxScratch[posIdx]
            val rank = posIdx + 1
            sectorRank[i] = rank
            val effectiveMinScore = when {
                pairBuyReady[i] -> min(minScore, -1.50)
                pairTradeable[i] -> min(minScore, -0.75)
                else -> minScore
            }
            val minNetFlow = if (pairBuyReady[i]) -0.85 else -0.20
            entryPermitted[i] = when {
                n == 1 -> !riskOffActive && netFlow[i] >= minNetFlow
                narrowBreadth -> !riskOffActive && sectorScore[i] >= effectiveMinScore
                else -> !riskOffActive && rank <= topK && sectorScore[i] > effectiveMinScore && netFlow[i] > minNetFlow
            }
        }

        // Pairwise EWMA covariance (throttled to >= 250ms cadence off hot-tick bursts)
        val dtCorr = if (lastCorrUpdateMs > 0L) max(0L, nowMs - lastCorrUpdateMs) else 0L
        if (lastCorrUpdateMs == 0L || dtCorr >= 250L) {
            val alphaCorr = if (lastCorrUpdateMs == 0L) 0.50 else clip(1.0 - fastExpNeg(dtCorr / 60_000.0), 0.05, 0.25)
            val decayCorr = 1.0 - alphaCorr
            lastCorrUpdateMs = nowMs
            for (i in 0 until count) {
                if (!initializedMid[i]) continue
                val dxI = fastReturn[i] - ewmaRetMean[i]
                ewmaRetVar[i] = decayCorr * ewmaRetVar[i] + alphaCorr * dxI * dxI
                corrSampleCount[i] += 1
                for (j in i + 1 until count) {
                    if (!initializedMid[j]) continue
                    val dxJ = fastReturn[j] - ewmaRetMean[j]
                    val covIJ = decayCorr * ewmaRetCov[i * count + j] + alphaCorr * dxI * dxJ
                    ewmaRetCov[i * count + j] = covIJ
                    ewmaRetCov[j * count + i] = covIJ
                }
            }
            for (i in 0 until count) {
                if (!initializedMid[i]) continue
                ewmaRetMean[i] += alphaCorr * (fastReturn[i] - ewmaRetMean[i])
            }
        }
    }

    fun isEntryPermitted(
        idx: Int,
        nowMs: Long,
        forceTradeMode: Boolean,
        circuitBreakerTriggered: Boolean,
    ): Boolean {
        if (idx !in 0 until count) return false
        maybeRecompute(nowMs)
        applyToxDecay(idx, nowMs)
        val quarantined = quarantineUntilMs[idx] > 0L && nowMs < quarantineUntilMs[idx]
        if (circuitBreakerTriggered || quarantined) return false
        if (forceTradeMode) return true
        if (riskOffActive || !initializedMid[idx]) return false
        return entryPermitted[idx]
    }

    fun getQuarantineRemainingSec(idx: Int, nowMs: Long): Int {
        if (idx !in 0 until count) return 0
        val q = quarantineUntilMs[idx]
        if (q <= 0L || nowMs >= q) return 0
        return max(0, ceil((q - nowMs) / 1000.0).toInt())
    }

    fun resetAll() {
        initializedMid.fill(false)
        lastMidTsMs.fill(0L)
        lastMidPrice.fill(0.0)
        lastLogMid.fill(0.0)
        muFast.fill(0.0)
        muMedium.fill(0.0)
        fastReturn.fill(0.0)
        mediumReturn.fill(0.0)
        lastTradeTsMs.fill(0L)
        fBuy.fill(0.0)
        fSell.fill(0.0)
        netFlow.fill(0.0)
        leadOfi.fill(0.0)
        fillCount.fill(0)
        adverseFillCount.fill(0)
        decayedFillCount.fill(0.0)
        decayedAdverseCount.fill(0.0)
        lastToxDecayTsMs.fill(0L)
        lastCalmRecoveryStepMs.fill(0L)
        ewmaMarkout5sBps.fill(0.0)
        quarantineUntilMs.fill(0L)
        relativeStrength.fill(0.0)
        toxPenalty.fill(0.0)
        sectorScore.fill(0.0)
        sectorRank.fill(-1)
        sectorScale.fill(1.0)
        entryPermitted.fill(false)
        pairTradeable.fill(true)
        ewmaRetMean.fill(0.0)
        ewmaRetVar.fill(0.0)
        ewmaRetCov.fill(0.0)
        corrSampleCount.fill(0)
        marketBreadth = 0.0
        riskOffActive = false
        btcFastReturn = 0.0
        activePairsCount = 0
        initializedPairsCount = 0
        lastComputedInitCount = 0
        lastRecomputeMs = 0L
        lastCorrUpdateMs = 0L
        dirty = true
    }
}
