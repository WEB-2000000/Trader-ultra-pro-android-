package com.sovereign.protocol

import com.sovereign.protocol.ai.BayesianSupervisor
import com.sovereign.protocol.ai.SupervisorPairStat
import com.sovereign.protocol.ai.SupervisorTelemetrySummary
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.config.SovereignTelemetryConfig
import com.sovereign.protocol.core.StageProfiler
import com.sovereign.protocol.engine.FastBrainActor
import com.sovereign.protocol.execution.ExitAction
import com.sovereign.protocol.execution.ExitPositionState
import com.sovereign.protocol.execution.ExitUrgency
import com.sovereign.protocol.execution.MakerPricing
import com.sovereign.protocol.execution.OrderLifecycleState
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.QueueTrackedOrder
import com.sovereign.protocol.execution.RestingOrder
import com.sovereign.protocol.execution.SpoofProofConstants
import com.sovereign.protocol.execution.SpoofProofExit
import com.sovereign.protocol.quant.ContinuumConvictionEngine
import com.sovereign.protocol.quant.MutableContinuumResult
import com.sovereign.protocol.quant.OfiAndSpoofBank
import com.sovereign.protocol.quant.SupervisorRegime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SovereignStabilizationTest {

    @Test
    fun patch1_splitBrainFillConservationAndThreeSampleCbDwell() {
        var fakeNow = 1_700_050_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.setForceTradeModeSync(false)
        fakeNow += 20_000L

        val xrpIdx = SovereignConfig.symbolIndexOf("XRPUSDT")
        val binBook = """{"stream":"xrpusdt@bookTicker","data":{"u":1,"s":"XRPUSDT","b":"0.5503","B":"5000","a":"0.5505","A":"1200","E":$fakeNow}}"""
            .toByteArray(Charsets.US_ASCII)
        actor.processHotFrameSync(binBook, binBook.size, fakeNow)

        val mexcBookBytes = buildBookTicker("spot@public.bookTicker.v3.api@XRPUSDT", "XRPUSDT", "0.5500", "50.0", "0.5502", "20.0")
        actor.processHotFrameSync(mexcBookBytes, mexcBookBytes.size, fakeNow + 5L)

        actor.publishSnapshotSync(fakeNow + 10L)
        val snap = actor.snapshotFlow.value
        assertEquals(10.0, snap.kpis.totalEquityUsdt, 0.05)
        assertFalse("Benign book must not trip circuitBreaker", snap.kpis.circuitBreakerTriggered)
        assertEquals("4-bucket conservation delta must be < 0.001", 0.0, snap.kpis.balanceConservationErrorUsdt, 0.001)
        assertTrue(xrpIdx >= 0)
        actor.shutdown()
    }

    @Test
    fun patch2_continuumNegativeEdgeVetoAndAsymmetricPenalty() {
        val out = MutableContinuumResult()
        ContinuumConvictionEngine.computeInto(
            symbolIndex = SovereignConfig.symbolIndexOf("SOLUSDT"),
            ofiEma = 0.45,
            ofiGate = 0.16,
            hawkesHRatio = 0.35,
            hawkesGate = 0.17,
            hawkesTotalIntensity = 1.2,
            hawkesBaselineTotal = 0.5,
            midPrice = 180.01,
            microPrice = 180.02,
            spread = 0.02,
            tickSize = 0.01,
            leadDeltaBps = 1.2,
            hasLeadDelta = true,
            binanceFresh = true,
            adverseCancelBps = 1.0,
            spoofScore = 0.05,
            liquidityVacuum = 0.05,
            hBuy = 0.35,
            hBuyCancelGate = 0.40,
            hBuyEntryGate = 0.35,
            squeezeIntensity = 0.25,
            sectorScore = 0.8,
            rankScore = 0.9,
            kalmanVelocityZ = 0.65,
            leaderSpillover = 0.25,
            uncertainty = 0.08,
            edgeScore = -0.44,
            compositeToxicity = 0.10,
            paperTrading = false,
            forceTradeMode = false,
            harvestModeActive = false,
            fairValueEdgeBps = 2.0,
            hasFairValueEdge = true,
            btcKalmanVelocityZ = 0.2,
            btcLeadDriftBps = 0.5,
            hasBtcLeadDrift = true,
            absorptionReboundOk = true,
            out = out,
        )
        assertFalse("Negative RLS edge (-0.44) must hard-veto approval", out.approved)
        assertTrue("Asymmetric negative-edge penalty must raise threshold above 0.26", out.threshold > 0.26)

        assertEquals(0.0, SovereignTelemetryConfig.computeClampedKellyNotional(20.0, 0.40f, 0.70f, 0.95f, 20.0, 5.00, 0.01, 100.0, rlsEdge = -0.44f), 1e-12)
        assertEquals(0.0, SovereignTelemetryConfig.computeClampedKellyNotional(20.0, 0.40f, 0.50f, 0.95f, 20.0, 5.00, 0.01, 100.0, rlsEdge = 0.20f), 1e-12)
        assertTrue(SovereignTelemetryConfig.computeClampedKellyNotional(20.0, 0.40f, 0.60f, 0.95f, 20.0, 5.00, 0.01, 100.0, rlsEdge = 0.20f) >= 5.00)
    }

    @Test
    fun patch3_ofiDtEmaImmunityToMicroBurstFlooding() {
        val bankBurst = OfiAndSpoofBank(count = 2)

        bankBurst.update(
            idx = 0,
            bid1Price = 100.00, bid1Qty = 50.0,
            bid2Price = 99.99, bid2Qty = 50.0,
            ask1Price = 100.02, ask1Qty = 50.0,
            ask2Price = 100.03, ask2Qty = 50.0,
            nowMs = 1_000_000L,
            w2Bid = 0.4, w2Ask = 0.4,
        )

        // Flood 40 identical-millisecond burst ticks (dtMs = 0 -> clamped dt = 1ms each vs tau=400ms)
        var lastBurstTs = 1_000_000L
        for (i in 1..40) {
            if (i % 10 == 0) lastBurstTs += 1L
            bankBurst.update(
                idx = 0,
                bid1Price = 100.00, bid1Qty = (50 - i).toDouble().coerceAtLeast(5.0),
                bid2Price = 99.99, bid2Qty = 50.0,
                ask1Price = 100.02, ask1Qty = (50 + i).toDouble(),
                ask2Price = 100.03, ask2Qty = 50.0,
                nowMs = lastBurstTs,
                w2Bid = 0.4, w2Ask = 0.4,
            )
        }
        assertTrue(
            "Continuous dt-EMA OFI under 0-1ms burst must stay finite & non-saturated (was ${bankBurst.ofiEma[0]})",
            abs(bankBurst.ofiEma[0]) < 0.85,
        )
    }

    @Test
    fun patch4_suiAntiWhipsaw12sHoldAnd1500msAskCooldownAndOneTickCap() {
        val pos = ExitPositionState(
            symbol = "SUI/USDT",
            baseAsset = "SUI",
            quantity = 6.0,
            avgEntryPrice = 1.0000,
            totalCostUsdt = 6.0,
            openedAtMs = 10_000L,
            highestPrice = 1.0005,
            breakevenLocked = false,
            slPctAtEntry = 0.0045,
        )

        val earlySui = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 0.9979,
            atr1m = 0.0020,
            atrTrailMult = 2.0,
            hRatio = -0.35,
            nowMs = 13_600L,
            circuitBreakerTriggered = false,
        )
        assertEquals("SUI -0.21% at 3.6s must HOLD (not dump at bottom)", ExitAction.HOLD, earlySui.action)
        assertEquals(12_000L, SpoofProofConstants.MIN_HOLD_BEFORE_EXIT_MS)
        assertEquals(20_000L, SpoofProofConstants.MAX_HOLD_HORIZON_MS)
        assertEquals(750L, SpoofProofConstants.SL_PERSISTENCE_MS)

        val tracked = QueueTrackedOrder(
            orderId = "S1",
            symbol = "SUI/USDT",
            side = OrderSide.SELL,
            orderPrice = 1.0010,
            amount = 6.0,
            filled = 0.0,
            createdAtMs = 10_000L,
            qAhead = 0.0,
            qBehind = 0.0,
            pendingTradeVol = 0.0,
            prevBookQtyAtPrice = 0.0,
            initialBookQtyAtPrice = 0.0,
            ewmaAggressorRate = 0.0,
            ewmaTradeSize = 0.0,
            ewmaCancelAheadRate = 0.0,
            lastTradeTsMs = 10_000L,
            lastBookTsMs = 10_000L,
            expectedFillTimeMs = 1_000.0,
            fillProbability = 0.5,
            reason = "EXIT_RATCHET",
            isExitOrder = true,
        )
        val restingAsk = RestingOrder(
            tracked = tracked,
            clientOrderId = "C1",
            state = OrderLifecycleState.OPEN,
        )

        val blockedCooldown = MakerPricing.evaluateMakerSellRequote(
            order = restingAsk,
            bestBid = 0.9990,
            bestAsk = 0.9994,
            fairPrice = 0.9992,
            tickSize = 0.0001,
            exitUrgency = ExitUrgency.NORMAL_STOP,
            avgEntryPrice = 1.0000,
            holdDurationMs = 13_000L,
            lastAskRepriceMs = 23_000L,
            nowMs = 23_500L,
        )
        assertFalse("Ask ratchet within 1.5s cooldown must be blocked", blockedCooldown.shouldRequote)

        val oneTickDown = MakerPricing.evaluateMakerSellRequote(
            order = restingAsk,
            bestBid = 0.9990,
            bestAsk = 0.9994,
            fairPrice = 0.9992,
            tickSize = 0.0001,
            exitUrgency = ExitUrgency.NORMAL_STOP,
            avgEntryPrice = 1.0000,
            holdDurationMs = 14_600L,
            lastAskRepriceMs = 23_000L,
            nowMs = 24_600L,
        )
        assertTrue("Ask ratchet after 1.5s cooldown should advance", oneTickDown.shouldRequote)
        assertEquals(1.0009, oneTickDown.newSellPrice, 1e-6)
    }

    @Test
    fun liveFixes_bayesianSingleLossResilienceCalmRecoveryAndProfilerInterpolation() {
        val sup = BayesianSupervisor()
        val ctx = DoubleArray(6) { 0.0 }
        ctx[0] = 1.0
        ctx[1] = 0.25
        ctx[2] = 0.20

        // Single small -9 bps trade must NOT crash edgeScore negative into permanent lockout
        sup.recordReward(rewardBps = -9.0, entryContext = ctx)
        val calmSummary = SupervisorTelemetrySummary(
            fillRate = 1.0,
            adverseCancelRate = 0.0,
            avgRealizedSlippageBps = 0.0,
            meanHawkesIntensity = 0.70,
            btcVelocityZScore = 0.05,
            btcFairPrice = 95000.0,
            equityUsdt = 9.99,
            drawdownPct = 0.10,
            closedTradesCount = 1,
            marketBreadth = 0.85,
            riskOffActive = false,
            ewmaFeedJitterMs = 12.0,
            ewmaRealizedEdgeBps = 0.0,
            totalOrdersPlaced = 2,
            totalAdverseCancels = 0,
            perPairStats = listOf(
                SupervisorPairStat(
                    symbol = "BTC/USDT",
                    sectorScore = 0.30,
                    netFlow = 0.10,
                    markout5sBps = 0.5,
                    adverseCancelRatePct = 0.0,
                    fillCount = 1,
                    rhoSigma = 1.0,
                    regimeScore = 0.20,
                    spoofScore = 0.0,
                    liquidityVacuumRatio = 0.0,
                    orderflowEntropy = 0.90,
                )
            ),
        )
        sup.evaluate(calmSummary, nowMs = 1_000_000L)
        val diagAfterSingleLoss = sup.getDiagnostics()
        assertTrue(
            "Single -9 bps loss in calm market must not collapse edgeScore negative (was ${diagAfterSingleLoss.edgeScore})",
            diagAfterSingleLoss.edgeScore > 0.0,
        )
        assertTrue(diagAfterSingleLoss.regime != SupervisorRegime.TOXIC_HALT)

        // StageProfiler linear intra-bucket interpolation must stay tightly bounded by maxObserved
        val profiler = StageProfiler()
        repeat(100) {
            profiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, 16_500L) // 16.5 us -> bucket 14 ([16384, 32768])
        }
        val p99 = profiler.getPercentileUs(StageProfiler.STAGE_TICK_TOTAL, 0.99)
        assertTrue("Interpolated P99 ($p99 us) must stay <= max observed (16.5 us)", p99 <= 16.501)
        assertTrue("Interpolated P99 ($p99 us) must exceed lower bound (16.384 us)", p99 >= 16.384)
    }

    private fun buildBookTicker(channel: String, sym: String, b: String, bq: String, a: String, aq: String): ByteArray =
        """{"channel":"$channel","s":"$sym","d":{"b":"$b","B":"$bq","a":"$a","A":"$aq"}}""".toByteArray(Charsets.US_ASCII)
}
