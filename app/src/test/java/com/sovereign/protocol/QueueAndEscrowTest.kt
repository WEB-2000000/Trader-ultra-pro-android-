package com.sovereign.protocol

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.execution.MakerExecutor
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.QueueEstimatorMath
import com.sovereign.protocol.execution.QueueTracker
import com.sovereign.protocol.execution.SymbolRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueAndEscrowTest {

    @Test
    fun offBboRestingOrderNeverReportsPhantom100FillProbabilityAndPreservesQueueAhead() {
        val tracker = QueueTracker()
        val executor = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val ethRules = SymbolRules("ETH/USDT", tickSize = 0.01, stepSize = 0.0001, minAmount = 0.0001, minNotional = 5.0)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 1668.70 }

        // Direct QueueEstimatorMath check: off-BBO decays exponentially <= 0.35 even if qAhead is modest
        val pOffBbo = QueueEstimatorMath.computeFillProbability(
            qAhead = 0.0,
            ewmaAggressorRate = 1.0,
            ewmaCancelAheadRate = 0.0,
            ewmaTradeSize = 0.25,
            tauRemSec = 3.5,
            isAtBbo = false,
            ticksBehindTouch = 4.0,
        )
        assertTrue("Off-BBO P(Fill) must decay <= 0.35, was $pOffBbo", pOffBbo in 0.0..0.35)
        assertTrue("Off-BBO P(Fill) must be strictly < 1.0", pOffBbo < 0.1)

        // Direct tracker check: creating off-BBO order behind live touch preserves non-zero qAhead
        val createdOff = tracker.createOrder(
            orderId = "q-off-1",
            symbol = "ETH/USDT",
            side = OrderSide.BUY,
            orderPrice = 1668.66,
            amount = 0.0030,
            createdAtMs = 1_000L,
            bookQtyAtPrice = 0.0,
            quoteTtlMs = 3_500L,
            reason = "OFF_BBO_TEST",
            currentBestPrice = 1668.70,
            tickSize = ethRules.tickSize,
            visibleQtyAheadOfOrder = 1.25,
        )
        assertTrue("Off-BBO qAhead must stay > 0", createdOff.qAhead > 0.0)
        assertTrue("Off-BBO fillProbability must be in [0.0, 0.35]", createdOff.fillProbability in 0.0..0.35)

        // Place BUY on MakerExecutor at 1668.66 while live best bid is 1668.70 (4 ticks behind)
        val order = executor.placeMakerBuy(
            symbol = "ETH/USDT",
            bestBid = 1668.66,
            bestAsk = 1668.72,
            notionalUsdt = 5.05,
            rules = ethRules,
            bookQtyAtOrderPrice = 0.50,
            nowMs = 10_000L,
            reason = "MAKER_BID",
            latestPrices = prices,
            liveBestBid = 1668.70,
            liveBestAsk = 1668.72,
        )
        assertNotNull(order)
        assertTrue(
            "Resting order behind live BBO must not report 100% P(Fill): ${order!!.fillProbability}",
            order.fillProbability in 0.0..0.35,
        )

        // 5-level L2 book where 1668.66 is 4 ticks behind touch (1668.70 .. 1668.66)
        val bids5 = doubleArrayOf(1668.70, 1668.69, 1668.68, 1668.67, 1668.66)
        val bidQs5 = doubleArrayOf(0.80, 0.90, 0.70, 0.60, 0.50)
        val asks5 = doubleArrayOf(1668.72, 1668.73, 1668.74, 1668.75, 1668.76)
        val askQs5 = doubleArrayOf(0.50, 0.50, 0.50, 0.50, 0.50)
        executor.onBookUpdate(
            symbol = "ETH/USDT",
            bidPrices = bids5,
            bidQtys = bidQs5,
            askPrices = asks5,
            askQtys = askQs5,
            depthCount = 5,
            rules = ethRules,
            timestampMs = 10_100L,
        )
        val afterL2 = executor.getRestingOrder("ETH/USDT")!!
        assertTrue("Off-BBO qAhead must include better levels ahead: ${afterL2.qAhead}", afterL2.qAhead > 0.50)
        assertTrue("Off-BBO fillProb must remain <= 0.35, was ${afterL2.fillProbability}", afterL2.fillProbability in 0.0..0.35)

        // Single-level slice where 1668.66 is deeper than slice must NOT wipe qAhead to 0 or P(Fill) to 1.0
        val bids1 = doubleArrayOf(1668.71)
        val bidQs1 = doubleArrayOf(1.20)
        val asks1 = doubleArrayOf(1668.73)
        val askQs1 = doubleArrayOf(1.10)
        executor.onBookUpdate(
            symbol = "ETH/USDT",
            bidPrices = bids1,
            bidQtys = bidQs1,
            askPrices = asks1,
            askQtys = askQs1,
            depthCount = 1,
            rules = ethRules,
            timestampMs = 10_200L,
        )
        val afterDeepSlice = executor.getRestingOrder("ETH/USDT")!!
        assertTrue("Deep off-BBO qAhead must not wipe to 0: ${afterDeepSlice.qAhead}", afterDeepSlice.qAhead > 0.0)
        assertTrue("Deep off-BBO P(Fill) must remain <= 0.35: ${afterDeepSlice.fillProbability}", afterDeepSlice.fillProbability <= 0.35)

        // When touch retreats back to 1668.66 and ahead queue clears, fill probability recovers cleanly
        val bidsAtOrder = doubleArrayOf(1668.66)
        val bidQsAtOrder = doubleArrayOf(0.01)
        executor.onBookUpdate(
            symbol = "ETH/USDT",
            bidPrices = bidsAtOrder,
            bidQtys = bidQsAtOrder,
            askPrices = asks1,
            askQtys = askQs1,
            depthCount = 1,
            rules = ethRules,
            timestampMs = 10_300L,
        )
        val backAtBbo = executor.getRestingOrder("ETH/USDT")!!
        assertTrue("Returning to BBO with tiny queue should lift fillProbability above off-BBO", backAtBbo.fillProbability > afterDeepSlice.fillProbability)
    }

    @Test
    fun fourBucketEscrowConservationAcrossBuyPartialCancelAndSell() {
        val executor = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val ethRules = SymbolRules("ETH/USDT", tickSize = 0.01, stepSize = 0.0001, minAmount = 0.0001, minNotional = 5.0)
        val ethIdx = SovereignConfig.symbolIndexOf("ETH/USDT")
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 1668.66 }

        // 1. Place BUY at $1668.66 with $5.05 slot notional while live touch is $1668.70
        val buy = executor.placeMakerBuy(
            symbol = "ETH/USDT",
            bestBid = 1668.66,
            bestAsk = 1668.72,
            notionalUsdt = 5.05,
            rules = ethRules,
            bookQtyAtOrderPrice = 0.001,
            nowMs = 20_000L,
            reason = "MAKER_BID",
            latestPrices = prices,
            liveBestBid = 1668.70,
            liveBestAsk = 1668.72,
        )
        assertNotNull(buy)
        var metrics = executor.getAccountMetrics(prices, 20_000L)
        assertTrue(metrics.accountingInvariantOk)
        assertTrue(metrics.balanceConservationErrorUsdt < 0.001)
        assertEquals(10.0, metrics.freeUsdt + metrics.lockedOrderUsdt, 1e-6)
        assertTrue(metrics.lockedOrderUsdt >= 5.0)

        // 2. Partial fill on aggressive sell trade at 1668.66
        val partialFill = executor.onMexcTradePrint(
            symbol = "ETH/USDT",
            tradePrice = 1668.66,
            tradeAmount = 0.0025, // clears 0.001 ahead + 0.0015 fill (~$2.50 of $5.00+)
            isBuyAggressor = false,
            timestampMs = 20_200L,
            rules = ethRules,
            atr1m = 0.8,
            midPriceAtFill = 1668.69,
        )
        assertNotNull(partialFill)
        prices[ethIdx] = 1669.10
        metrics = executor.getAccountMetrics(prices, 20_200L)
        assertTrue("Partial fill conservation failed: ${metrics.balanceConservationErrorUsdt}", metrics.balanceConservationErrorUsdt < 0.001)

        // 3. Cancel remaining resting BUY -> frees remaining locked escrow back to freeUsdt
        executor.cancelRestingOrder("ETH/USDT", "BENIGN_CANCEL_CHECK", isAdverse = false, nowMs = 20_500L)
        metrics = executor.getAccountMetrics(prices, 20_500L)
        assertEquals(0.0, metrics.lockedOrderUsdt, 1e-9)
        assertTrue(metrics.balanceConservationErrorUsdt < 0.001)

        // 4. Exit filled ETH via Maker SELL & verify realized PnL + zero conservation error
        val sell = executor.placeMakerSell(
            symbol = "ETH/USDT",
            bestBid = 1669.00,
            bestAsk = 1669.20,
            rules = ethRules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = 21_000L,
            reason = "TP0_EXIT",
            explicitOrderPrice = 1669.10,
        )
        assertNotNull(sell)
        val sellFill = executor.onMexcTradePrint(
            symbol = "ETH/USDT",
            tradePrice = 1669.15,
            tradeAmount = 0.05,
            isBuyAggressor = true,
            timestampMs = 21_500L,
            rules = ethRules,
            atr1m = 0.8,
            midPriceAtFill = 1669.10,
        )
        assertNotNull(sellFill)
        metrics = executor.getAccountMetrics(prices, 21_500L)
        assertTrue("Exit PnL must be positive", metrics.totalRealizedPnlUsdt > 0.0)
        assertEquals(0.0, metrics.lockedOrderUsdt, 1e-9)
        assertTrue("Final conservation error ${metrics.balanceConservationErrorUsdt}", metrics.balanceConservationErrorUsdt < 0.001)
    }

    @Test
    fun restFallbackHydratesMakerQueueAndPreservesProfilerIsolation() {
        var fakeNowMs = 1_700_000_000_000L
        val actor = com.sovereign.protocol.engine.FastBrainActor(
            connectNetwork = false,
            nowMsFn = { fakeNowMs },
        )
        actor.setShadowModeEnabledSync(false)

        val ethIdx = SovereignConfig.symbolIndexOf("ETH/USDT")
        val ethRules = SymbolRules("ETH/USDT", tickSize = 0.01, stepSize = 0.0001, minAmount = 0.0001, minNotional = 5.0)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 1668.66 }
        val ord = actor.makerExecutor.placeMakerBuy(
            symbol = "ETH/USDT",
            bestBid = 1668.66,
            bestAsk = 1668.68,
            notionalUsdt = 5.05,
            rules = ethRules,
            bookQtyAtOrderPrice = 0.01,
            nowMs = fakeNowMs,
            reason = "MAKER_BID",
            latestPrices = prices,
            liveBestBid = 1668.66,
            liveBestAsk = 1668.68,
        )
        assertNotNull(ord)

        // Advance >= 1000ms and inject REST bookTicker moving best_bid above our resting 1668.66
        fakeNowMs += 1_200L
        val bids = DoubleArray(SovereignConfig.PAIR_COUNT)
        val bidQs = DoubleArray(SovereignConfig.PAIR_COUNT)
        val asks = DoubleArray(SovereignConfig.PAIR_COUNT)
        val askQs = DoubleArray(SovereignConfig.PAIR_COUNT)
        bids[ethIdx] = 1668.72
        bidQs[ethIdx] = 1.50
        asks[ethIdx] = 1668.74
        askQs[ethIdx] = 1.20
        actor.onRestBookTickers(
            bidPrices = bids,
            bidQtys = bidQs,
            askPrices = asks,
            askQtys = askQs,
            validMask = 1 shl ethIdx,
            isBinance = false,
            receivedAtMs = fakeNowMs,
        )

        val updated = actor.makerExecutor.getRestingOrder("ETH/USDT")
        assertNotNull(updated)
        assertTrue("REST fallback must refresh off-BBO qAhead (${updated!!.qAhead})", updated.qAhead >= 1.50)
        assertTrue("REST fallback must prevent phantom 100% P(Fill): ${updated.fillProbability}", updated.fillProbability <= 0.35)
        assertEquals(0L, actor.stageProfiler.getCount(com.sovereign.protocol.core.StageProfiler.STAGE_TICK_TOTAL))
        assertTrue(actor.restFallbackCount.get() >= 1L)
        assertEquals(8.0, SovereignConfig.HOT_PATH_P99_TARGET_US, 1e-9)

        actor.staleFeedTicksDropped.set(4L)
        actor.publishSnapshotSync(fakeNowMs)
        val snap = actor.snapshotFlow.value
        assertTrue(snap.feedHealth.isRestFallbackActive)
        assertTrue(snap.feedHealth.restFallbackCount >= 1L)
        assertEquals(4L, snap.feedHealth.staleFeedTicksDropped)
    }
}
