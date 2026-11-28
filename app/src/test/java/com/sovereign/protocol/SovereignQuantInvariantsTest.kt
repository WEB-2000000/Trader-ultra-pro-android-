package com.sovereign.protocol

import com.sovereign.protocol.ai.BayesianSupervisor
import com.sovereign.protocol.ai.PersistedBayesianBrainState
import com.sovereign.protocol.ai.SupervisorPairStat
import com.sovereign.protocol.ai.SupervisorTelemetrySummary
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.AsciiByteScanner
import com.sovereign.protocol.core.ExecutionLogRingBuffer
import com.sovereign.protocol.core.StageProfiler
import com.sovereign.protocol.engine.FastBrainActor
import com.sovereign.protocol.execution.ExecutedOrderType
import com.sovereign.protocol.execution.ExitAction
import com.sovereign.protocol.execution.ExitPositionState
import com.sovereign.protocol.execution.MakerExecutor
import com.sovereign.protocol.execution.MakerPricing
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.QueueEstimatorMath
import com.sovereign.protocol.execution.SpoofProofExit
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.quant.BivariateHawkesBank
import com.sovereign.protocol.quant.KalmanBasisBank
import com.sovereign.protocol.quant.SupervisorRegime
import com.sovereign.protocol.quant.SectorRotationEngine
import com.sovereign.protocol.risk.ClosedTradeMetric
import com.sovereign.protocol.risk.ClosedTradeStat
import com.sovereign.protocol.risk.KellyConstants
import com.sovereign.protocol.risk.KellyHarness
import com.sovereign.protocol.risk.KellyMath
import com.sovereign.protocol.risk.LiveReadinessMonitor
import com.sovereign.protocol.risk.MutableDualHorizonControlResult
import com.sovereign.protocol.storage.ActiveWaveMetaBundle
import com.sovereign.protocol.storage.PersistedEngineBrainBundle
import com.sovereign.protocol.storage.SessionRatchetBundle
import com.sovereign.protocol.storage.SovereignStateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.math.abs

class SovereignQuantInvariantsTest {

    // ==================== Invariant 1: 100% Halal Spot-Only (1x) ====================

    @Test
    fun invariant1_halalSpotOnlyConstitution() {
        assertTrue("SPOT_ONLY must be true", SovereignConfig.SPOT_ONLY)
        assertEquals("LEVERAGE must be 1", 1, SovereignConfig.LEVERAGE)
        assertFalse("ALLOW_SHORT must be false", SovereignConfig.ALLOW_SHORT)
        assertEquals("Maker fee rate must be 0.0", 0.0, SovereignConfig.FEE_RATE, 1e-12)
        assertEquals("Default paper capital must be $10.00", 10.0, SovereignConfig.DEFAULT_PAPER_BALANCE_USDT, 1e-9)
        assertEquals("Universe must contain 10 curated pairs", 10, SovereignConfig.PAIR_COUNT)
    }

    // ==================== Invariant 2 & 3: Zero-Fee LIMIT_MAKER & bestBid Discipline ====================

    @Test
    fun invariant2And3_zeroFeeMakerAndStrictBestBidQueueDiscipline() {
        val rules = SymbolRules(
            symbol = "BTC/USDT",
            tickSize = 0.01,
            stepSize = 0.00001,
            minAmount = 0.00001,
            minNotional = 5.0,
        )
        val bestBid = 65000.12
        val bestAsk = 65015.40 // wide spread > 2 ticks & > 1.8 bps

        // Invariant 3: allowTickImprove = false -> strictly floor-aligned bestBid
        val buyPx = MakerPricing.computeMakerBuyPrice(bestBid, bestAsk, rules.tickSize)
        assertEquals(65000.12, buyPx, 1e-9)

        val gate = QueueEstimatorMath.evaluatePreEntryQueueGate(
            bestBid = bestBid,
            bestAsk = bestAsk,
            microPrice = 65010.0,
            tickSize = rules.tickSize,
            bookQtyAtBestBid = 0.05,
            ewmaAggressorRate = 0.5,
            ewmaCancelAheadRate = 0.0,
            ewmaTradeSize = 0.02,
            quoteTtlMs = 3_000L,
            minFillProb = 0.35,
            forceTickImprovement = false,
        )
        assertTrue(gate.approved)
        assertFalse("Must never tick-improve on entry", gate.tickImproved)
        assertEquals(bestBid, gate.orderPrice, 1e-9)

        // Invariant 2: Maker BUY & Maker SELL charge exactly 0.0 fee
        val executor = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val latest = DoubleArray(SovereignConfig.PAIR_COUNT) { 65007.0 }
        val order = executor.placeMakerBuy(
            symbol = "BTC/USDT",
            bestBid = bestBid,
            bestAsk = bestAsk,
            notionalUsdt = 9.0,
            rules = rules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = 1_000_000L,
            reason = "INVARIANT_TEST",
            latestPrices = latest,
        )
        assertNotNull(order)
        assertEquals(bestBid, order!!.orderPrice, 1e-9)

        val buyFill = executor.onMexcTradePrint(
            symbol = "BTC/USDT",
            tradePrice = bestBid - 0.01,
            tradeAmount = 0.001,
            isBuyAggressor = false,
            timestampMs = 1_000_200L,
            rules = rules,
            atr1m = 10.0,
            midPriceAtFill = 65007.0,
        )
        assertNotNull(buyFill)
        assertEquals(ExecutedOrderType.LIMIT_MAKER, buyFill!!.orderType)
        assertEquals(0.0, buyFill.feeUsdt, 1e-12)

        val sellOrder = executor.placeMakerSell(
            symbol = "BTC/USDT",
            bestBid = 65020.0,
            bestAsk = 65035.0,
            rules = rules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = 1_001_000L,
            reason = "PRE_POSITIONED_TP0_TRAP",
            explicitOrderPrice = 65030.0,
        )
        assertNotNull(sellOrder)
        val sellFill = executor.onMexcTradePrint(
            symbol = "BTC/USDT",
            tradePrice = 65031.0,
            tradeAmount = 0.001,
            isBuyAggressor = true,
            timestampMs = 1_001_500L,
            rules = rules,
            atr1m = 10.0,
            midPriceAtFill = 65028.0,
        )
        assertNotNull(sellFill)
        assertEquals(ExecutedOrderType.LIMIT_MAKER, sellFill!!.orderType)
        assertEquals(0.0, sellFill.feeUsdt, 1e-12)
        assertTrue(sellFill.profitUsdt > 0.0)
    }

    // ==================== Invariant 4: 4-Bucket Balance Conservation ====================

    @Test
    fun invariant4_fourBucketBalanceConservationAcrossFullLifecycle() {
        val executor = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val rules = SymbolRules("SOL/USDT", tickSize = 0.01, stepSize = 0.01, minAmount = 0.01, minNotional = 5.0)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 100.0 }
        val solIdx = SovereignConfig.symbolIndexOf("SOL/USDT")

        // 1. Place Maker Buy -> Escrow moves Free -> Locked
        val buyOrder = executor.placeMakerBuy(
            symbol = "SOL/USDT",
            bestBid = 100.00,
            bestAsk = 100.04,
            notionalUsdt = 9.0,
            rules = rules,
            bookQtyAtOrderPrice = 0.02, // small queue ahead
            nowMs = 10_000L,
            reason = "CONTINUUM",
            latestPrices = prices,
        )
        assertNotNull(buyOrder)
        var m = executor.getAccountMetrics(prices, 10_000L)
        assertTrue(m.accountingInvariantOk)
        assertTrue(m.balanceConservationErrorUsdt < 0.001)
        assertTrue(m.lockedOrderUsdt > 8.0)

        // 2. Partial fill on SOL/USDT
        val partial = executor.onMexcTradePrint(
            symbol = "SOL/USDT",
            tradePrice = 100.00,
            tradeAmount = 0.05, // 0.02 ahead + 0.03 partial fill of our 0.09 order
            isBuyAggressor = false,
            timestampMs = 10_200L,
            rules = rules,
            atr1m = 0.25,
            midPriceAtFill = 100.02,
        )
        assertNotNull(partial)
        assertFalse(partial!!.orderComplete)
        prices[solIdx] = 100.50 // unrealized profit move
        m = executor.getAccountMetrics(prices, 10_200L)
        assertTrue("Partial fill conservation failed: ${m.balanceConservationErrorUsdt}", m.balanceConservationErrorUsdt < 0.001)

        // 3. Cancel remaining resting BUY -> frees remaining escrow cleanly
        executor.cancelRestingOrder("SOL/USDT", "Stale TTL: 3500ms", isAdverse = false, nowMs = 10_500L)
        m = executor.getAccountMetrics(prices, 10_500L)
        assertEquals(0.0, m.lockedOrderUsdt, 1e-9)
        assertTrue("Post-cancel conservation failed: ${m.balanceConservationErrorUsdt}", m.balanceConservationErrorUsdt < 0.001)

        // 4. Sell partial fill position via Maker Sell -> frees asset lock & books realized PnL
        val sell = executor.placeMakerSell(
            symbol = "SOL/USDT",
            bestBid = 100.40,
            bestAsk = 100.60,
            rules = rules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = 11_000L,
            reason = "TP0_EXIT",
            explicitOrderPrice = 100.50,
        )
        assertNotNull(sell)
        m = executor.getAccountMetrics(prices, 11_000L)
        assertTrue(m.balanceConservationErrorUsdt < 0.001)

        val sellFill = executor.onMexcTradePrint(
            symbol = "SOL/USDT",
            tradePrice = 100.55,
            tradeAmount = 0.10,
            isBuyAggressor = true,
            timestampMs = 11_300L,
            rules = rules,
            atr1m = 0.25,
            midPriceAtFill = 100.50,
        )
        assertNotNull(sellFill)
        m = executor.getAccountMetrics(prices, 11_300L)
        assertTrue(m.balanceConservationErrorUsdt < 0.001)

        // 5. Re-enter and trigger 3% circuit breaker
        prices[solIdx] = 100.00
        executor.placeMakerBuy(
            symbol = "SOL/USDT",
            bestBid = 100.00,
            bestAsk = 100.04,
            notionalUsdt = 9.0,
            rules = rules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = 200_000L,
            reason = "CB_TEST",
            latestPrices = prices,
        )
        executor.onMexcTradePrint("SOL/USDT", 99.99, 0.20, false, 200_200L, rules, 0.2, 100.0)
        prices[solIdx] = 95.0 // drops > 3%
        val cbEvents = executor.triggerCircuitBreaker(prices, 201_000L, "DD_CIRCUIT_BREAKER_3.5%")
        assertEquals(1, cbEvents.size)
        assertEquals(ExecutedOrderType.EMERGENCY_TAKER, cbEvents[0].orderType)
        m = executor.getAccountMetrics(prices, 201_000L)
        assertTrue(executor.isCircuitBreakerTriggered())
        assertTrue("Post-CB conservation error ${m.balanceConservationErrorUsdt}", m.balanceConservationErrorUsdt < 0.001)
    }

    // ==================== Invariant 5: Sub-8us 10,000-Tick Hot-Path Benchmark & Ring Buffer ====================

    @Test
    fun invariant5_sub8MicrosecondHotPathBenchmarkAndRingWrap() {
        var fakeNow = 1_700_000_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })

        val binanceFrame =
            """{"stream":"btcusdt@bookTicker","data":{"u":101,"s":"BTCUSDT","b":"65001.00","B":"1.25","a":"65018.00","A":"0.95","E":1700000000000}}"""
                .toByteArray(Charsets.US_ASCII)
        val mexcBookFrame =
            """{"channel":"spot@public.bookTicker.v3.api@BTCUSDT","s":"BTCUSDT","d":{"b":"65000.00","B":"0.85","a":"65015.00","A":"0.75"},"t":1700000000000}"""
                .toByteArray(Charsets.US_ASCII)
        val mexcDealFrame =
            """{"channel":"spot@public.deals.v3.api@BTCUSDT","s":"BTCUSDT","d":{"deals":[{"p":"65005.00","v":"0.015","S":1,"t":1700000000000}]},"t":1700000000000}"""
                .toByteArray(Charsets.US_ASCII)

        // Warmup JVM JIT before profiling
        for (i in 0 until 2_000) {
            fakeNow += 5L
            actor.processHotFrameSync(binanceFrame, binanceFrame.size, fakeNow)
            actor.processHotFrameSync(mexcBookFrame, mexcBookFrame.size, fakeNow + 1L)
            actor.processHotFrameSync(mexcDealFrame, mexcDealFrame.size, fakeNow + 2L)
        }

        actor.stageProfiler.reset()
        val benchmarkTicks = 10_000
        for (i in 0 until benchmarkTicks) {
            fakeNow += 5L
            when (i % 3) {
                0 -> actor.processHotFrameSync(binanceFrame, binanceFrame.size, fakeNow)
                1 -> actor.processHotFrameSync(mexcBookFrame, mexcBookFrame.size, fakeNow)
                else -> actor.processHotFrameSync(mexcDealFrame, mexcDealFrame.size, fakeNow)
            }
        }

        val meanUs = actor.stageProfiler.getMeanUs(StageProfiler.STAGE_TICK_TOTAL)
        assertTrue(
            "Mean hot tick latency ${meanUs}us exceeded 8.0us target!",
            meanUs < 8.0,
        )
        assertEquals(benchmarkTicks.toLong(), actor.stageProfiler.getCount(StageProfiler.STAGE_TICK_TOTAL))

        // Verify AsciiByteScanner parsing accuracy
        val scanner = AsciiByteScanner()
        assertEquals(AsciiByteScanner.MSG_BINANCE_BOOK_TICKER, scanner.scanFrame(binanceFrame))
        assertEquals(0, scanner.symbolIndex)
        assertEquals(65001.00, scanner.bidPrice, 1e-6)
        assertEquals(65018.00, scanner.askPrice, 1e-6)

        assertEquals(AsciiByteScanner.MSG_MEXC_DEAL, scanner.scanFrame(mexcDealFrame))
        assertEquals(65005.00, scanner.tradePrice, 1e-6)
        assertEquals(0.015, scanner.tradeQty, 1e-9)
        assertTrue(scanner.tradeIsBuyAggressor)

        // Verify 256-slot ExecutionLogRingBuffer zero-alloc overwrite wraparound
        val ring = ExecutionLogRingBuffer()
        for (k in 1..300) {
            ring.recordHot(
                timestampMs = 1_000L + k,
                symbolIndex = k % SovereignConfig.PAIR_COUNT,
                side = ExecutionLogRingBuffer.SIDE_BUY,
                orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                actionCode = ExecutionLogRingBuffer.ACTION_QUOTE_PLACED,
                price = 100.0 + k,
                quantity = 0.1,
            )
        }
        assertEquals(300L, ring.getTotalWritten())
        val latest5 = ring.readRecentSnapshots(5)
        assertEquals(5, latest5.size)
        assertEquals(300L, latest5[0].seq)
        assertEquals(296L, latest5[4].seq)

        val all256 = ring.readRecentSnapshots(300)
        assertEquals(256, all256.size)
        assertEquals(45L, all256.last().seq)

        actor.shutdown()
    }

    // ==================== Android Translation Guards #1 & #2 ====================

    @Test
    fun translationGuards_crossedBookShieldAndSpreadPrecisionGuard() {
        var fakeNow = 1_700_000_010_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })

        // Bug #1 regression: MEXC JSON subscription ACK without "b"/"a" must return MSG_UNKNOWN and NEVER trigger CROSSED_BOOK_SHIELD
        val scanner = AsciiByteScanner()
        val mexcSubAck =
            """{"id":0,"code":0,"msg":"spot@public.bookTicker.v3.api@BTCUSDT"}"""
                .toByteArray(Charsets.US_ASCII)
        assertEquals(AsciiByteScanner.MSG_UNKNOWN, scanner.scanFrame(mexcSubAck, mexcSubAck.size, fakeNow))
        actor.processHotFrameSync(mexcSubAck, mexcSubAck.size, fakeNow)
        actor.publishSnapshotSync(fakeNow)
        assertEquals(0, actor.snapshotFlow.value.feedHealth.crossedShieldCount)

        // Tight spread (< 2 ticks & < 1.8 bps) must block entry even in forceTradeMode
        actor.setForceTradeMode(true)
        val tightMexcBook =
            """{"channel":"spot@public.bookTicker.v3.api@BTCUSDT","s":"BTCUSDT","d":{"b":"65000.00","B":"1.0","a":"65000.01","A":"1.0"},"t":1700000010000}"""
                .toByteArray(Charsets.US_ASCII)
        actor.processHotFrameSync(tightMexcBook, tightMexcBook.size, fakeNow)
        assertNullOrNoRestingOrder(actor)

        // Crossed book (bid >= ask) must trigger CROSSED_BOOK_SHIELD
        val crossedMexcBook =
            """{"channel":"spot@public.bookTicker.v3.api@BTCUSDT","s":"BTCUSDT","d":{"b":"65005.00","B":"1.0","a":"65001.00","A":"1.0"},"t":1700000011000}"""
                .toByteArray(Charsets.US_ASCII)
        actor.processHotFrameSync(crossedMexcBook, crossedMexcBook.size, fakeNow + 100L)
        actor.publishSnapshotSync(fakeNow + 100L)
        val snap = actor.snapshotFlow.value
        assertTrue(snap.feedHealth.crossedShieldCount >= 1)
        assertEquals("CROSSED_BOOK_SHIELD", snap.symbols[0].staleReason)

        // Bug #3 regression: applyDepthResyncSync must also hydrate Stoikov spread, mid, and Kalman fair price
        actor.applyDepthResyncSync(
            idx = 1, // ETH/USDT
            bidPrices = doubleArrayOf(3100.10, 3100.00),
            bidQtys = doubleArrayOf(1.5, 2.0),
            askPrices = doubleArrayOf(3100.40, 3100.60),
            askQtys = doubleArrayOf(1.2, 2.5),
            depthCount = 2,
            receivedAtMs = fakeNow + 200L,
        )
        actor.publishSnapshotSync(fakeNow + 200L)
        val ethSnap = actor.snapshotFlow.value.symbols[1]
        assertEquals(3100.10, ethSnap.bestBid!!, 1e-6)
        assertEquals(3100.40, ethSnap.bestAsk!!, 1e-6)
        assertNotNull("Spread must be populated immediately after depth resync", ethSnap.spreadBps)
        assertTrue(ethSnap.spreadBps!! > 0.0)
        assertNotNull(ethSnap.kalmanFairPrice)

        actor.shutdown()
    }

    @Test
    fun mexcProtobuf_pushDataV3ApiWrapperBookAndDealsZeroAllocSub8Us() {
        var fakeNow = 1_700_000_050_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })

        val protoBook = buildProtoAggreBookTickerWrapper(
            channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@SOLUSDT",
            symbol = "SOLUSDT",
            bidPrice = "182.45",
            bidQty = "14.20",
            askPrice = "182.55",
            askQty = "9.80",
            sendTime = fakeNow,
        )
        val protoDeals = buildProtoAggreDealsWrapper(
            channel = "spot@public.aggre.deals.v3.api.pb@100ms@SOLUSDT",
            symbol = "SOLUSDT",
            price1 = "182.50",
            qty1 = "2.50",
            tradeType1 = 1,
            price2 = "182.55",
            qty2 = "1.75",
            tradeType2 = 2,
            sendTime = fakeNow + 10L,
        )

        val scanner = AsciiByteScanner()
        assertEquals(AsciiByteScanner.MSG_MEXC_BOOK_TICKER, scanner.scanFrame(protoBook, protoBook.size, fakeNow))
        val solIdx = SovereignConfig.symbolIndexOf("SOLUSDT")
        assertEquals(solIdx, scanner.symbolIndex)
        assertEquals(182.45, scanner.bidPrice, 1e-6)
        assertEquals(14.20, scanner.bidQty, 1e-6)
        assertEquals(182.55, scanner.askPrice, 1e-6)
        assertEquals(9.80, scanner.askQty, 1e-6)

        assertEquals(AsciiByteScanner.MSG_MEXC_DEAL, scanner.scanFrame(protoDeals, protoDeals.size, fakeNow + 10L))
        assertEquals(solIdx, scanner.symbolIndex)
        assertEquals(2, scanner.dealCount)
        assertEquals(182.50, scanner.dealPrices[0], 1e-6)
        assertTrue(scanner.dealIsBuy[0])
        assertEquals(182.55, scanner.dealPrices[1], 1e-6)
        assertFalse(scanner.dealIsBuy[1])

        // Warmup + 10,000-tick benchmark on binary .pb frames
        for (i in 0 until 2_000) {
            fakeNow += 5L
            actor.processHotFrameSync(protoBook, protoBook.size, fakeNow)
            actor.processHotFrameSync(protoDeals, protoDeals.size, fakeNow + 1L)
        }
        actor.stageProfiler.reset()
        for (i in 0 until 10_000) {
            fakeNow += 5L
            if (i % 2 == 0) {
                actor.processHotFrameSync(protoBook, protoBook.size, fakeNow)
            } else {
                actor.processHotFrameSync(protoDeals, protoDeals.size, fakeNow)
            }
        }
        val meanUs = actor.stageProfiler.getMeanUs(StageProfiler.STAGE_TICK_TOTAL)
        assertTrue("Mean .pb hot tick latency ${meanUs}us exceeded 8.0us target!", meanUs < 8.0)

        actor.publishSnapshotSync(fakeNow)
        val solSnap = actor.snapshotFlow.value.symbols[solIdx]
        assertEquals(182.45, solSnap.bestBid!!, 1e-6)
        assertEquals(182.55, solSnap.bestAsk!!, 1e-6)
        assertNotNull(solSnap.spreadBps)
        assertEquals(com.sovereign.protocol.engine.SymbolEngineStatus.ACTIVE, solSnap.status)

        actor.shutdown()
    }

    private fun pbWriteVarint(out: java.io.ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write((v and 0x7FL).toInt())
    }

    private fun pbWriteTag(out: java.io.ByteArrayOutputStream, field: Int, wireType: Int) {
        pbWriteVarint(out, ((field shl 3) or wireType).toLong())
    }

    private fun pbWriteString(out: java.io.ByteArrayOutputStream, field: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        pbWriteTag(out, field, 2)
        pbWriteVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun pbWriteBytes(out: java.io.ByteArrayOutputStream, field: Int, payload: ByteArray) {
        pbWriteTag(out, field, 2)
        pbWriteVarint(out, payload.size.toLong())
        out.write(payload)
    }

    private fun buildProtoAggreBookTickerWrapper(
        channel: String,
        symbol: String,
        bidPrice: String,
        bidQty: String,
        askPrice: String,
        askQty: String,
        sendTime: Long,
    ): ByteArray {
        val book = java.io.ByteArrayOutputStream().apply {
            pbWriteString(this, 1, bidPrice)
            pbWriteString(this, 2, bidQty)
            pbWriteString(this, 3, askPrice)
            pbWriteString(this, 4, askQty)
        }.toByteArray()

        return java.io.ByteArrayOutputStream().apply {
            pbWriteString(this, 1, channel)
            pbWriteString(this, 3, symbol)
            pbWriteTag(this, 6, 0)
            pbWriteVarint(this, sendTime)
            pbWriteBytes(this, 315, book)
        }.toByteArray()
    }

    private fun buildProtoAggreDealsWrapper(
        channel: String,
        symbol: String,
        price1: String,
        qty1: String,
        tradeType1: Int,
        price2: String,
        qty2: String,
        tradeType2: Int,
        sendTime: Long,
    ): ByteArray {
        val item1 = java.io.ByteArrayOutputStream().apply {
            pbWriteString(this, 1, price1)
            pbWriteString(this, 2, qty1)
            pbWriteTag(this, 3, 0); pbWriteVarint(this, tradeType1.toLong())
            pbWriteTag(this, 4, 0); pbWriteVarint(this, sendTime)
        }.toByteArray()
        val item2 = java.io.ByteArrayOutputStream().apply {
            pbWriteString(this, 1, price2)
            pbWriteString(this, 2, qty2)
            pbWriteTag(this, 3, 0); pbWriteVarint(this, tradeType2.toLong())
            pbWriteTag(this, 4, 0); pbWriteVarint(this, sendTime)
        }.toByteArray()
        val deals = java.io.ByteArrayOutputStream().apply {
            pbWriteBytes(this, 1, item1)
            pbWriteBytes(this, 1, item2)
        }.toByteArray()

        return java.io.ByteArrayOutputStream().apply {
            pbWriteString(this, 1, channel)
            pbWriteString(this, 3, symbol)
            pbWriteTag(this, 6, 0)
            pbWriteVarint(this, sendTime)
            pbWriteBytes(this, 314, deals)
        }.toByteArray()
    }

    private fun assertNullOrNoRestingOrder(actor: FastBrainActor) {
        assertEquals(0, actor.makerExecutor.getAllRestingOrders().size)
    }

    // ==================== 1:1 Quant Parity Checks ====================

    @Test
    fun quantParity_bayesianHmmRlsAndCholeskyPdHydration() {
        val sup = BayesianSupervisor()
        val ctx = DoubleArray(6) { idx -> if (idx == 0) 1.0 else 0.3 }
        sup.recordReward(rewardBps = 22.0, entryContext = ctx, slRiskBps = 35.0)
        sup.recordReward(rewardBps = -12.0, entryContext = ctx, slRiskBps = 35.0)
        val diag = sup.getCovarianceDiagonal()
        for (d in diag) {
            assertTrue("RLS covariance P diagonal must remain in [0.01, 2.0]", d in 0.01..2.0)
        }

        val summary = SupervisorTelemetrySummary(
            fillRate = 0.75,
            adverseCancelRate = 0.15,
            avgRealizedSlippageBps = -0.8,
            meanHawkesIntensity = 0.9,
            btcVelocityZScore = 1.6,
            btcFairPrice = 65000.0,
            equityUsdt = 10.4,
            drawdownPct = 0.2,
            closedTradesCount = 12,
            marketBreadth = 0.80,
            riskOffActive = false,
            ewmaFeedJitterMs = 45.0,
            avgMarkout5sBps = 1.8,
            ewmaRealizedEdgeBps = 11.0,
            totalOrdersPlaced = 16,
            totalAdverseCancels = 2,
            perPairStats = listOf(
                SupervisorPairStat(
                    symbol = "BTC/USDT",
                    sectorScore = 0.9,
                    netFlow = 0.5,
                    markout5sBps = 1.8,
                    adverseCancelRatePct = 10.0,
                    fillCount = 5,
                    rhoSigma = 1.0,
                    regimeScore = 0.8,
                    spreadBps = 2.4,
                    spoofScore = 0.05,
                    kalmanInnovation = 0.0001,
                    liquidityVacuumRatio = 0.10,
                    orderflowEntropy = 0.75,
                    adverseProb = 0.30,
                )
            ),
        )
        val params = sup.evaluate(summary, nowMs = 5_000L)
        assertTrue(params.ofiThreshold in 0.25..2.50)
        assertTrue(params.hawkesThreshold in 0.15..0.75)
        assertTrue(params.quoteTtlMs in 1_500L..8_000L)

        // Round-trip hydration passes strict 6x6 Cholesky PD check
        val exported = sup.exportState()
        val rehydrated = BayesianSupervisor()
        assertTrue(rehydrated.hydrateState(exported))

        // Corrupt covariance off-diagonal must be rejected by Cholesky PD check
        val corruptCov = exported.covP.toMutableList()
        corruptCov[1] = 10.0
        corruptCov[6] = 10.0
        val corrupt = PersistedBayesianBrainState(
            theta = exported.theta,
            covP = corruptCov,
            beliefs = exported.beliefs,
            currentRegime = exported.currentRegime,
            rlsUpdatesCount = exported.rlsUpdatesCount,
            lastDiagnostics = exported.lastDiagnostics,
        )
        assertFalse("Corrupted non-PD covariance must fail hydration", rehydrated.hydrateState(corrupt))
    }

    @Test
    fun quantParity_kellyStaircaseFloorDualHorizonAndMicroSizing() {
        // $10.00 micro-account starts with 1 slot, 98% exposure cap, floor = $9.70
        val baseFloor = KellyMath.computeIrreversibleProfitFloor(10.0, 10.0, 9.70)
        assertEquals(9.70, baseFloor, 1e-9)

        // +$1.00 HWM locks incremental staircase profit and never moves down
        val higherFloor = KellyMath.computeIrreversibleProfitFloor(10.0, 11.0, baseFloor)
        assertTrue("Profit floor must ratchet upward above $9.70", higherFloor > 9.70)
        val retraceFloor = KellyMath.computeIrreversibleProfitFloor(10.0, 10.5, higherFloor)
        assertEquals("Profit floor is irreversible", higherFloor, retraceFloor, 1e-9)

        assertEquals(1, KellyMath.computeDynamicSlotCount(10.0, 5.0))
        assertEquals(2, KellyMath.computeDynamicSlotCount(12.0, 5.0))
        assertEquals(3, KellyMath.computeDynamicSlotCount(20.0, 5.0))

        val dual = MutableDualHorizonControlResult()
        KellyMath.computeDualHorizonControlInto(
            equityUsdt = 10.0,
            peakEquityUsdt = 10.0,
            lockedProfitFloorUsdt = 9.70,
            consecutiveLossStreak = 0,
            uncertainty = 0.1,
            edgeScore = 0.3,
            closedTrades = List(6) { ClosedTradeStat(0.0025, 1_000L + it) },
            out = dual,
        )
        assertEquals(0.30, dual.activeCushionUsdt, 1e-6)
        assertTrue(dual.velocityMultiplier >= 1.0)

        val harness = KellyHarness()
        val sizing = harness.sizePosition(
            equityUsdt = 10.0,
            freeUsdt = 10.0,
            openCryptoExposureUsdt = 0.0,
            openPositionsCount = 0,
            slPct = 0.0024,
            minNotionalUsdt = 5.0,
            closedTrades = emptyList(),
            peakEquityUsdt = 10.0,
            lockedProfitFloorUsdt = 9.70,
        )
        assertTrue("Valid $10 micro-account sizing must approve >= $5 notional", sizing.approved)
        assertTrue(sizing.isMicroAccount)
        assertTrue(sizing.notionalUsdt in 5.0..9.80)
    }

    @Test
    fun quantParity_spoofProofExitTp0FourStageAndCollarVwapWalk() {
        // Pre-positioned TP0 trap strictly above bestBid & entry
        val tp0 = SpoofProofExit.computePrePositionedTp0Price(
            avgEntryPrice = 100.00,
            bestBid = 99.98,
            bestAsk = 100.05,
            tickSize = 0.01,
            squeezeIntensity = 0.60,
            atrBps = 20.0,
            bTrend = 0.70,
            regime = SupervisorRegime.TRENDING,
        )
        assertTrue("TP0 $tp0 must exceed entry + 3 ticks", tp0 >= 100.03)

        // Convex profit floor latch + Peak pullback + 10s Time-Stop + CB Stage 2 Collar
        val pos = ExitPositionState(
            symbol = "SOL/USDT",
            baseAsset = "SOL",
            quantity = 0.10,
            avgEntryPrice = 100.0,
            totalCostUsdt = 10.0,
            openedAtMs = 1_000L,
            highestPrice = 100.0,
            breakevenLocked = false,
            slPctAtEntry = 0.0024,
        )

        // Rally +0.90% latches breakeven + Lock 80%
        val rallied = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 100.90,
            atr1m = 0.25,
            atrTrailMult = 2.0,
            hRatio = 0.2,
            nowMs = 3_000L,
            circuitBreakerTriggered = false,
        )
        assertEquals(ExitAction.HOLD, rallied.action)
        assertTrue(rallied.updatedPosition.breakevenLocked)
        assertEquals("Lock 80%", rallied.exitStageLabel)
        assertTrue((rallied.updatedPosition.waveHighProfitFloorRatio ?: 0.0) > 0.004)

        // 10s Max Hold Time-Stop triggers STAGE_1_MAKER_ESCAPE (0% Maker)
        val timeStopped = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 100.01,
            atr1m = 0.25,
            atrTrailMult = 2.0,
            hRatio = 0.0,
            nowMs = 11_500L,
            circuitBreakerTriggered = false,
        )
        assertEquals(ExitAction.STAGE_1_MAKER_ESCAPE, timeStopped.action)

        // Circuit breaker triggers STAGE_2_COLLAR_IOC
        val cbExit = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 96.50,
            atr1m = 0.25,
            atrTrailMult = 2.0,
            hRatio = -0.3,
            nowMs = 4_000L,
            circuitBreakerTriggered = true,
        )
        assertEquals(ExitAction.STAGE_2_COLLAR_IOC, cbExit.action)
        assertTrue(cbExit.catastropheTriggered)

        // Liquidity-walk collar skips transient spoof L2 bid wall (index 1)
        val bidPrices = doubleArrayOf(99.90, 99.89, 99.85, 99.80)
        val bidQtys = doubleArrayOf(0.03, 5.00, 0.20, 0.50)
        val vwap = SpoofProofExit.computeEffectiveBidVwap(
            bidPrices = bidPrices,
            bidQtys = bidQtys,
            depthCount = 4,
            exitQty = 0.10,
            spoofScore = 0.85,
            l2WallDwellMs = 100L,
        )
        assertEquals(0.10, vwap.fillableQty, 1e-9)
        assertTrue("Transient spoofed L2 level must be skipped", abs(vwap.vwapPrice - 99.865) < 0.005)
    }

    @Test
    fun quantParity_sectorRotationHawkesBasisReadinessAndAtomicStorage() {
        // Hawkes spectral radius & Kalman Basis [-30, +30] bps clamp & outlier filter
        val hawkes = BivariateHawkesBank()
        assertTrue(hawkes.spectralRadius < 0.85)

        val basis = KalmanBasisBank()
        val initB = basis.update(0, kotlin.math.ln(65010.0), kotlin.math.ln(65000.0))
        assertTrue(abs(initB) <= KalmanBasisBank.MAX_STRUCTURAL_BASIS_RATIO)
        // Outlier jump > 12 bps must be rejected
        val afterOutlier = basis.update(0, kotlin.math.ln(65200.0), kotlin.math.ln(65000.0))
        assertEquals(initB, afterOutlier, 1e-12)

        // Sector rotation Bayesian toxicity quarantine & calm recovery
        val sector = SectorRotationEngine()
        sector.onMidPrice(0, 65000.0, 1_000L, 0.2)
        sector.onMidPrice(1, 3200.0, 1_000L, 0.4)
        for (k in 0 until 4) {
            sector.recordFillMarkout(1, -4.5, 2_000L + k * 100L)
        }
        assertTrue("Pair 1 should be quarantined after toxic adverse markouts", sector.isQuarantined(1, 2_500L))
        sector.onTrade(1, isBuy = true, price = 3200.0, amount = 1.0, nowMs = 2_600L)
        // Repeated calm ticks decay toxicity back below threshold
        var recovered = false
        for (step in 1..6) {
            if (sector.checkCalmMarketRecovery(1, rhoSigma = 0.9, spoofScore = 0.05, ofiEma = 0.30, nowMs = 2_700L + step * 100L)) {
                recovered = true
                break
            }
        }
        assertTrue("Calm market recovery should lift quarantine once benign", recovered)

        // ReadinessGate 10-criteria validation
        val readiness = LiveReadinessMonitor()
        for (i in 0 until 200) {
            readiness.recordBuyFill("b$i", "BTC/USDT", 65000.0, 1_000L + i * 10L)
            readiness.recordClosedTrade(ClosedTradeMetric(0.05, 0.0020, 0.0, 10.0, 7_000L + i * 10L))
        }
        readiness.resolveMarkouts(10_000L, getFairPrice = { 65015.0 }, onResolved = { _, _, _ -> })
        val gate = readiness.getStatus(
            totalOrdersPlaced = 220,
            totalFilledOrders = 200,
            totalAdverseCancels = 10,
            totalStaleCancels = 10,
            avgSlippageBps = -0.9,
        )
        assertTrue("All 10 Readiness criteria should pass", gate.readyForLiveCapital)

        // SovereignStateStore round-trip off hot path
        val tmpDir = Files.createTempDirectory("sovereign-test").toFile()
        try {
            val store = SovereignStateStore(tmpDir)
            val exec = MakerExecutor(10.0, true)
            store.savePortfolio(exec.exportPortfolioState(), immediate = true)
            val sup = BayesianSupervisor()
            store.saveBrainBundle(
                PersistedEngineBrainBundle(
                    savedAtMs = 1_000L,
                    ewmaRealizedEdgeBps = 4.2,
                    bayesianBrain = sup.exportState(),
                    readiness = readiness.exportState(),
                    profitLock = exec.getProfitLockState(),
                    sessionRatchet = SessionRatchetBundle(10.0, 0.25, "2026-11-28", false, 5),
                    activeWaveMeta = ActiveWaveMetaBundle(3, 1, 0, "BTC/USDT", 1_000L, "TP0"),
                    postExitCooldowns = emptyMap(),
                ),
                immediate = true,
            )
            store.flushAll()
            Thread.sleep(100)
            val loadedPortfolio = store.loadPortfolio()
            val loadedBundle = store.loadBrainBundle()
            assertNotNull(loadedPortfolio)
            assertNotNull(loadedBundle)
            assertEquals(10.0, loadedPortfolio!!.initialCapitalUsdt, 1e-6)
            assertEquals(4.2, loadedBundle!!.ewmaRealizedEdgeBps, 1e-6)
            store.close()
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
