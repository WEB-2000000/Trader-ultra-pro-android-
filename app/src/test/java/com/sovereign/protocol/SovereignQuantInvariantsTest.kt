package com.sovereign.protocol

import com.sovereign.protocol.ai.BayesianSupervisor
import com.sovereign.protocol.ai.PersistedBayesianBrainState
import com.sovereign.protocol.ai.SupervisorPairStat
import com.sovereign.protocol.ai.SupervisorTelemetrySummary
import com.sovereign.protocol.config.EntryGateRegime
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.config.SovereignTelemetryConfig
import com.sovereign.protocol.core.AsciiByteScanner
import com.sovereign.protocol.core.ExecutionLogRingBuffer
import com.sovereign.protocol.core.StageProfiler
import com.sovereign.protocol.engine.FastBrainActor
import com.sovereign.protocol.execution.ExecutedOrderType
import com.sovereign.protocol.execution.ExitAction
import com.sovereign.protocol.execution.ExitPositionState
import com.sovereign.protocol.execution.ExitUrgency
import com.sovereign.protocol.execution.MakerExecutor
import com.sovereign.protocol.execution.MakerPricing
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.QueueEstimatorMath
import com.sovereign.protocol.execution.SpoofProofExit
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.quant.AdaptiveFunctions
import com.sovereign.protocol.quant.BivariateHawkesBank
import com.sovereign.protocol.quant.KalmanBasisBank
import com.sovereign.protocol.quant.OfiAndSpoofBank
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
import org.junit.Assert.assertNull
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

        // Warmup JVM C2 JIT (Tier-4 >= 5,000 calls) before profiling
        for (i in 0 until 5_000) {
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

        // 20s Max Hold Time-Stop triggers STAGE_1_MAKER_ESCAPE (0% Maker)
        val stillHeldAt10s = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 100.01,
            atr1m = 0.25,
            atrTrailMult = 2.0,
            hRatio = 0.0,
            nowMs = 11_500L,
            circuitBreakerTriggered = false,
        )
        assertEquals(ExitAction.HOLD, stillHeldAt10s.action)
        val timeStopped = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 100.01,
            atr1m = 0.25,
            atrTrailMult = 2.0,
            hRatio = 0.0,
            nowMs = 21_500L,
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

    @Test
    fun regression_quoteSurvivalTelemetryLifecycleAndCancelStatPersistence() {
        val rules = SymbolRules("BNB/USDT", tickSize = 0.01, stepSize = 0.001, minAmount = 0.001, minNotional = 5.0)
        val executor = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 552.0 }
        val restingBuy = executor.placeMakerBuy(
            symbol = "BNB/USDT",
            bestBid = 552.00,
            bestAsk = 552.12,
            notionalUsdt = 9.0,
            rules = rules,
            bookQtyAtOrderPrice = 2.0,
            nowMs = 100_000L,
            reason = "SURVIVAL_TEST",
            latestPrices = prices,
            quoteTtlMs = 3_500L,
        )
        assertNotNull(restingBuy)

        // (a) 1-tick downward bestBid step with bookQtyAtOrder = 0.0 must NOT false-trigger Queue Collapse
        val downBidDecision = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy!!,
            nowMs = 100_050L,
            bestBid = 551.99,
            bestAsk = 552.12,
            bookQtyAtOrderPrice = 0.0,
            mexcMicroPrice = 552.02,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.15,
            ofiEma = 0.25,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_500L,
            tickSize = rules.tickSize,
        )
        assertFalse("1-tick downward bid move must NOT false-evict resting bid", downBidDecision.shouldCancel)

        // (a2) Sub-200ms L1 depth flicker AT bestBid must NOT false-trigger Queue Collapse
        val sub200MsDecision = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 100_100L,
            bestBid = 552.00,
            bestAsk = 552.12,
            bookQtyAtOrderPrice = 0.10,
            mexcMicroPrice = 552.02,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.15,
            ofiEma = 0.25,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_500L,
            tickSize = rules.tickSize,
        )
        assertFalse("<200ms L1 flicker must NOT trigger Queue Collapse", sub200MsDecision.shouldCancel)

        // (a3) Depth drop AT bestBid under constructive flow must NOT false-trigger Queue Collapse
        val constructiveDepthDrop = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 100_250L,
            bestBid = 552.00,
            bestAsk = 552.12,
            bookQtyAtOrderPrice = 0.10,
            mexcMicroPrice = 552.02,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.15,
            ofiEma = 0.25,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_500L,
            tickSize = rules.tickSize,
        )
        assertFalse("Constructive flow (OFI=+0.25, H=+0.15) must keep front-of-queue priority", constructiveDepthDrop.shouldCancel)

        // (a4) Depth collapse at bestBid (e.g., 16% remaining) must NOT self-evict — queue is nearly front-of-line to fill!
        val frontOfQueueDepletion = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 100_250L,
            bestBid = 552.00,
            bestAsk = 552.12,
            bookQtyAtOrderPrice = 0.10,
            mexcMicroPrice = 552.02,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = -0.10,
            ofiEma = -0.12,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_500L,
            tickSize = rules.tickSize,
        )
        assertFalse("Queue depletion at bestBid must preserve resting bid to capture fill", frontOfQueueDepletion.shouldCancel)

        // (a5) Solo OFI=-0.60 dip under 1200ms or without Hawkes/lead corroboration must NOT prematurely pull bid
        val uncorroboratedOfiDip = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 101_300L,
            bestBid = 552.00,
            bestAsk = 552.12,
            bookQtyAtOrderPrice = 0.50,
            mexcMicroPrice = 552.02,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.05,
            ofiEma = -0.60,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_500L,
            tickSize = rules.tickSize,
        )
        assertFalse("Uncorroborated solo OFI dip must NOT cancel resting bid", uncorroboratedOfiDip.shouldCancel)

        // (a6) Dual-confirmed Flow Flip (>= 1200ms hold, OFI < -0.55 AND Hawkes sell surge) triggers SUB_CANCEL_FLOW_FLIP
        val dualFlowFlip = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 101_300L,
            bestBid = 552.00,
            bestAsk = 552.12,
            bookQtyAtOrderPrice = 0.50,
            mexcMicroPrice = 552.00,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = -0.30,
            ofiEma = -0.62,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_500L,
            tickSize = rules.tickSize,
            hawkesTotalIntensity = 2.0,
            hawkesBaselineTotal = 0.5,
        )
        assertTrue(dualFlowFlip.shouldCancel)
        assertEquals(ExecutionLogRingBuffer.SUB_CANCEL_FLOW_FLIP, dualFlowFlip.subCode)

        // (b) True Stale TTL cancel logs accurate positive ms (never -1ms)
        val ttlDecision = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 103_800L,
            bestBid = 552.00,
            bestAsk = 552.12,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 552.05,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.15,
            ofiEma = 0.25,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_500L,
            tickSize = rules.tickSize,
        )
        assertTrue(ttlDecision.shouldCancel)
        assertEquals(ExecutionLogRingBuffer.SUB_CANCEL_TTL, ttlDecision.subCode)
        assertEquals(3_800.0, ttlDecision.metricVal, 1e-6)

        val ring = ExecutionLogRingBuffer()
        ring.recordHot(
            timestampMs = 103_800L,
            symbolIndex = SovereignConfig.symbolIndexOf("BNB/USDT"),
            side = ExecutionLogRingBuffer.SIDE_BUY,
            orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
            actionCode = ExecutionLogRingBuffer.ACTION_STALE_CANCEL,
            price = 552.00,
            quantity = restingBuy.amount,
            metricBps = ttlDecision.metricVal,
            subCode = ttlDecision.subCode,
        )
        val latest = ring.readLatestSnapshot()!!
        assertTrue("TTL log must display positive ms, was: ${latest.detail}", latest.detail.contains("3800ms"))
        assertFalse("TTL log must never display -1ms", latest.detail.contains("-1ms"))

        // (c) Full Maker lifecycle: BUY_FILLED -> TP0 SELL_FILLED at 0% fee
        val buyFill = executor.onMexcTradePrint(
            symbol = "BNB/USDT",
            tradePrice = 551.99,
            tradeAmount = 2.5,
            isBuyAggressor = false,
            timestampMs = 100_300L,
            rules = rules,
            atr1m = 0.20,
            midPriceAtFill = 552.06,
        )
        assertNotNull(buyFill)
        assertEquals(OrderSide.BUY, buyFill!!.side)
        assertNotNull(executor.getPosition("BNB/USDT"))

        val tp0Sell = executor.placeMakerSell(
            symbol = "BNB/USDT",
            bestBid = 552.10,
            bestAsk = 552.24,
            rules = rules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = 100_310L,
            reason = "PRE_POSITIONED_TP0_TRAP",
            explicitOrderPrice = 552.20,
        )
        assertNotNull(tp0Sell)
        val sellFill = executor.onMexcTradePrint(
            symbol = "BNB/USDT",
            tradePrice = 552.21,
            tradeAmount = 1.0,
            isBuyAggressor = true,
            timestampMs = 100_600L,
            rules = rules,
            atr1m = 0.20,
            midPriceAtFill = 552.17,
        )
        assertNotNull(sellFill)
        assertEquals(OrderSide.SELL, sellFill!!.side)
        assertTrue(sellFill.profitUsdt > 0.0)
        assertEquals(0.0, sellFill.feeUsdt, 1e-12)

        // Cancel a separate quote to exercise CancelStat persistence
        executor.placeMakerBuy(
            symbol = "BNB/USDT",
            bestBid = 552.00,
            bestAsk = 552.12,
            notionalUsdt = 6.0,
            rules = rules,
            bookQtyAtOrderPrice = 1.0,
            nowMs = 200_000L,
            reason = "STAT_PERSIST_TEST",
            latestPrices = prices,
        )
        executor.cancelRestingOrder("BNB/USDT", "Stale TTL: 3500ms", isAdverse = false, nowMs = 203_600L)
        val prePersistStats = executor.getCancelStats()
        assertEquals(3, prePersistStats.totalOrdersPlaced)
        assertEquals(2, prePersistStats.totalFilledOrders)
        assertEquals(1, prePersistStats.totalStaleCancels)

        // (d) SovereignStateStore CancelStat round-trip
        val tmpDir = Files.createTempDirectory("sovereign-cancelstat-test").toFile()
        try {
            val store = SovereignStateStore(tmpDir)
            store.savePortfolio(executor.exportPortfolioState(), immediate = true)
            store.flushAll()
            Thread.sleep(100)
            val loaded = store.loadPortfolio()!!
            val restored = MakerExecutor(10.0, true)
            restored.hydrateFromPersisted(loaded, 204_000L)
            val restoredStats = restored.getCancelStats()
            assertEquals(prePersistStats.totalOrdersPlaced, restoredStats.totalOrdersPlaced)
            assertEquals(prePersistStats.totalFilledOrders, restoredStats.totalFilledOrders)
            assertEquals(prePersistStats.totalStaleCancels, restoredStats.totalStaleCancels)
            assertEquals(prePersistStats.totalAdverseCancels, restoredStats.totalAdverseCancels)
            assertEquals(prePersistStats.totalSlippageBpsSum, restoredStats.totalSlippageBpsSum, 1e-9)
            store.close()
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun regression_restingQuoteSelfCancellationAndQueueChurnPrevention() {
        val rules = SymbolRules("ETH/USDT", tickSize = 0.01, stepSize = 0.0001, minAmount = 0.0005, minNotional = 5.0)
        val executor = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 1625.70 }
        val restingBuy = executor.placeMakerBuy(
            symbol = "ETH/USDT",
            bestBid = 1625.70,
            bestAsk = 1625.73,
            notionalUsdt = 7.0,
            rules = rules,
            bookQtyAtOrderPrice = 2.0,
            nowMs = 100_000L,
            reason = "QUEUE_SURVIVAL_TEST",
            latestPrices = prices,
            quoteTtlMs = 3_000L,
        )
        assertNotNull(restingBuy)

        // 1. Borderline spoofScore=0.32 (allowed by 0.35 entry veto) must NOT self-evict immediately
        val mildSpoof = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy!!,
            nowMs = 100_050L,
            bestBid = 1625.70,
            bestAsk = 1625.73,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 1625.715,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.15,
            ofiEma = 0.25,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_000L,
            tickSize = rules.tickSize,
            spoofScore = 0.32,
        )
        assertFalse("spoofScore=0.32 must NOT immediately evict an approved bid", mildSpoof.shouldCancel)

        val severeSpoof = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 100_050L,
            bestBid = 1625.70,
            bestAsk = 1625.73,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 1625.715,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.15,
            ofiEma = 0.25,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_000L,
            tickSize = rules.tickSize,
            spoofScore = 0.48,
        )
        assertTrue(severeSpoof.shouldCancel)
        assertEquals(ExecutionLogRingBuffer.SUB_CANCEL_SPOOF, severeSpoof.subCode)

        // 2. Valid 1-tick spread must preserve resting order even past 300ms; only sub-1-tick compression cancels
        val validOneTickHold = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 100_350L,
            bestBid = 1625.70,
            bestAsk = 1625.71,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 1625.705,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.15,
            ofiEma = 0.25,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_000L,
            tickSize = rules.tickSize,
            spoofScore = 0.05,
        )
        assertFalse("Valid 1-tick spread must NOT self-cancel resting directional bid", validOneTickHold.shouldCancel)

        val sustainedSubTickSpread = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 100_350L,
            bestBid = 1625.70,
            bestAsk = 1625.705,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 1625.702,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.15,
            ofiEma = 0.25,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_000L,
            tickSize = rules.tickSize,
            spoofScore = 0.05,
        )
        assertTrue(sustainedSubTickSpread.shouldCancel)
        assertEquals(ExecutionLogRingBuffer.SUB_CANCEL_SPREAD, sustainedSubTickSpread.subCode)

        // 3. Live TTL shrink cannot prematurely kill a 3000ms order at 1600ms
        val liveTtlGuard = MakerPricing.evaluateAdverseSelectionCancel(
            order = restingBuy,
            nowMs = 101_600L,
            bestBid = 1625.70,
            bestAsk = 1625.73,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 1625.715,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.10,
            ofiEma = 0.20,
            adverseCancelBps = 5.0,
            quoteTtlMs = 3_000L,
            tickSize = rules.tickSize,
            liveTtlMsOverride = 1_410L,
            spoofScore = 0.05,
        )
        assertFalse("Live TTL shrink must preserve >=65% of entry TTL on calm orders", liveTtlGuard.shouldCancel)

        // 4. Calm AdaptiveFunctions TTL stays >= 1800ms (and 3000ms nominal) under healthy flow
        val calmTtl = AdaptiveFunctions.computeBidTtlMs(
            rhoSigma = 1.0,
            hawkesTotalIntensity = 0.5,
            hawkesBaselineTotal = 0.5,
            hBuy = 0.0,
            ewmaFeedJitterMs = 2.0,
        )
        assertTrue("Calm TTL should be >= 2800ms, was $calmTtl", calmTtl >= 2_800L)

        // 5. Resting bid still AT bestBid must NOT be benign-requoted despite low pFill
        val atBboHold = QueueEstimatorMath.shouldRequoteRestingOrder(
            order = restingBuy.tracked,
            nowMs = 102_000L,
            quoteTtlMs = 3_000L,
            bestBid = 1625.70,
            bestAsk = 1625.73,
            tickSize = rules.tickSize,
        )
        assertFalse("Order still sitting at bestBid must keep its queue priority", atBboHold.shouldRequote)

        val offBboRequote = QueueEstimatorMath.shouldRequoteRestingOrder(
            order = restingBuy.tracked,
            nowMs = 102_000L,
            quoteTtlMs = 3_000L,
            bestBid = 1625.72,
            bestAsk = 1625.75,
            tickSize = rules.tickSize,
        )
        assertTrue("Order left behind bestBid after 0.5*TTL should requote", offBboRequote.shouldRequote)
    }

    @Test
    fun regression_tradeableFirstTop5SectorAndCalibratedSpoofAnd1TickEntry() {
        // 1. SectorRotationEngine tradeable-first ranking over top-5 window
        val sector = SectorRotationEngine(count = 8, btcIndex = 0, initialTopK = 5, recomputeCadenceMs = 0L)
        val t0 = 1_700_000_000_000L
        for (i in 0 until 8) {
            sector.onMidPrice(i, 100.0, t0, leadOfiVal = 0.2)
            sector.onTrade(i, isBuy = true, price = 100.0, amount = 5.0, nowMs = t0 + 10L)
        }
        // Pairs 0..2 lead slightly (+15..17 bps) while blocked, pairs 3..7 rally solidly (+10..14 bps) and are tradeable
        for (i in 0 until 8) {
            val bump = 100.0 * (1.0 + 0.0010 + (8 - i) * 0.00008)
            sector.onMidPrice(i, bump, t0 + 1_000L, leadOfiVal = 0.3)
            sector.setPairTradeable(i, i >= 3)
        }
        sector.recomputeNow(t0 + 1_000L)
        for (i in 3..7) {
            assertTrue("Ready tradeable pair #$i (score=${sector.sectorScore[i]}, rank=${sector.sectorRank[i]}) must receive permission", sector.entryPermitted[i])
        }
        for (i in 0..2) {
            assertFalse("Blocked pair #$i should be ranked behind the 5 ready pairs", sector.entryPermitted[i])
        }

        // 2. Calibrated SpoofDetector: ordinary 2x L1/L2 depth refresh stays calm (< 0.35), while >5x fast-cancel layering triggers
        val ofi = OfiAndSpoofBank(count = 2)
        // Establish baseline L12 depth = 20 qty @ $100 ($2000 notional)
        ofi.update(0, 100.0, 10.0, 99.9, 10.0, 100.1, 10.0, 100.2, 10.0, nowMs = 1_000L, w2Bid = 0.5, w2Ask = 0.5)
        // Normal 2x L1/L2 depth refresh (+40 qty added & removed quickly) must NOT raise spoof veto
        ofi.update(0, 100.0, 50.0, 99.9, 10.0, 100.1, 10.0, 100.2, 10.0, nowMs = 1_050L, w2Bid = 0.5, w2Ask = 0.5)
        ofi.update(0, 100.0, 10.0, 99.9, 10.0, 100.1, 10.0, 100.2, 10.0, nowMs = 1_100L, w2Bid = 0.5, w2Ask = 0.5)
        assertTrue("Normal 2x L12 depth refresh should NOT elevate spoofScore=${ofi.spoofScore[0]}", ofi.spoofScore[0] < 0.35)

        // Heavy >5x L12 fast-cancel layering on idx=1 with zero trades must trigger elevated spoofScore
        ofi.update(1, 100.0, 10.0, 99.9, 10.0, 100.1, 10.0, 100.2, 10.0, nowMs = 2_000L, w2Bid = 0.5, w2Ask = 0.5)
        ofi.update(1, 100.0, 130.0, 99.9, 10.0, 100.1, 10.0, 100.2, 10.0, nowMs = 2_050L, w2Bid = 0.5, w2Ask = 0.5)
        ofi.update(1, 100.0, 10.0, 99.9, 10.0, 100.1, 10.0, 100.2, 10.0, nowMs = 2_100L, w2Bid = 0.5, w2Ask = 0.5)
        assertTrue("Extreme >5x L12 fast-cancel layering should raise spoofScore=${ofi.spoofScore[1]}", ofi.spoofScore[1] > 0.35)

        // 3. 1-tick directional micro-alpha entry (e.g. SUI/USDT 1 tick @ ~1.50 bps with strong buy flow & Binance lead)
        var fakeNow = 1_700_000_200_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.setForceTradeModeSync(true)
        val suiIdx = SovereignConfig.symbolIndexOf("SUIUSDT")
        val tickSize = SovereignConfig.DEFAULT_TICK_SIZES[suiIdx]

        // Feed warm-up + bullish directional momentum on Binance lead + MEXC book (strictly 1 tick ~1.51 bps at $0.66)
        for (step in 0 until 12) {
            fakeNow += 50L
            val bidPx = 0.6600 + step * tickSize
            val askPx = bidPx + tickSize
            val binBid = bidPx + 0.0003
            val binAsk = askPx + 0.0003
            val binBook =
                """{"stream":"suiusdt@bookTicker","data":{"u":${100 + step},"s":"SUIUSDT","b":"${"%.4f".format(java.util.Locale.US, binBid)}","B":"1500","a":"${"%.4f".format(java.util.Locale.US, binAsk)}","A":"400","E":$fakeNow}}"""
                    .toByteArray(Charsets.US_ASCII)
            actor.processHotFrameSync(binBook, binBook.size, fakeNow)

            val mexcBook = buildProtoAggreBookTickerWrapper(
                channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@SUIUSDT",
                symbol = "SUIUSDT",
                bidPrice = "%.4f".format(java.util.Locale.US, bidPx),
                bidQty = "20.0",
                askPrice = "%.4f".format(java.util.Locale.US, askPx),
                askQty = "10.0",
                sendTime = fakeNow,
            )
            actor.processHotFrameSync(mexcBook, mexcBook.size, fakeNow + 5L)

            val mexcDeals = buildProtoAggreDealsWrapper(
                channel = "spot@public.aggre.deals.v3.api.pb@100ms@SUIUSDT",
                symbol = "SUIUSDT",
                price1 = "%.4f".format(java.util.Locale.US, askPx),
                qty1 = "50.0",
                tradeType1 = 1,
                price2 = "%.4f".format(java.util.Locale.US, bidPx),
                qty2 = "12.0",
                tradeType2 = 2,
                sendTime = fakeNow + 10L,
            )
            actor.processHotFrameSync(mexcDeals, mexcDeals.size, fakeNow + 10L)
        }
        actor.publishSnapshotSync(fakeNow + 15L)
        val snapSui = actor.snapshotFlow.value.symbols[suiIdx]
        val stats = actor.makerExecutor.getCancelStats()
        val restingSui = actor.makerExecutor.getRestingOrder("SUI/USDT")
        assertNotNull(
            "Strong directional 1-tick alpha on SUI/USDT must allow 0% LIMIT_MAKER entry (reject=${snapSui.lastRejectReason}, score=${snapSui.continuumScore}, thr=${snapSui.continuumThreshold}, ofi=${snapSui.ofiEma}, hBuy=${snapSui.hBuy}, orders=${stats.totalOrdersPlaced})",
            restingSui,
        )
        assertTrue(suiIdx >= 0)
        actor.shutdown()
    }

    @Test
    fun regression_calmQueueSurvivalAndPreEntryFillProbAnd1TickApproval() {
        // 1. OfiAndSpoofBank tracks rolling L1/L2 bid cancel rate in base quantity/sec
        val ofi = OfiAndSpoofBank(count = 2)
        ofi.update(0, 140.0, 25.0, 139.9, 10.0, 140.1, 10.0, 140.2, 10.0, nowMs = 1_000L, w2Bid = 0.5, w2Ask = 0.5)
        ofi.update(0, 140.0, 15.0, 139.9, 10.0, 140.1, 10.0, 140.2, 10.0, nowMs = 1_100L, w2Bid = 0.5, w2Ask = 0.5)
        assertTrue("10 qty bid cancel over 2s window must yield 5.0 qty/s, was ${ofi.bidCancelRateQty[0]}", ofi.bidCancelRateQty[0] >= 4.9)
        ofi.reset(0)
        assertEquals(0.0, ofi.bidCancelRateQty[0], 1e-12)

        // 2. Hazard Pull requires calibrated gate [0.45..0.65], >= 500ms hold, and flow/lead corroboration (severe spike >= 0.72 still bypasses hold)
        val rulesBnb = SymbolRules("BNB/USDT", tickSize = 0.01, stepSize = 0.001, minAmount = 0.001, minNotional = 5.0)
        val executor = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val bnbPrices = DoubleArray(SovereignConfig.PAIR_COUNT) { 552.00 }
        val bnbOrder = executor.placeMakerBuy(
            symbol = "BNB/USDT",
            bestBid = 552.00,
            bestAsk = 552.10,
            notionalUsdt = 7.0,
            rules = rulesBnb,
            bookQtyAtOrderPrice = 2.0,
            nowMs = 100_000L,
            reason = "HAZARD_CALIBRATION_TEST",
            latestPrices = bnbPrices,
            quoteTtlMs = 5_500L,
        )!!

        val sameSecondMildHazard = MakerPricing.evaluateAdverseSelectionCancel(
            order = bnbOrder,
            nowMs = 100_100L,
            bestBid = 552.00,
            bestAsk = 552.10,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 552.04,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = -0.10,
            ofiEma = -0.12,
            adverseCancelBps = 5.0,
            quoteTtlMs = 5_500L,
            tickSize = rulesBnb.tickSize,
            hBuyOverride = 0.50,
            hBuyCancelGateOverride = 0.52,
        )
        assertFalse("Sub-500ms mild hazard hBuy=0.50 must NOT cause 0s same-second self-cancel", sameSecondMildHazard.shouldCancel)

        val constructiveFlowHazard = MakerPricing.evaluateAdverseSelectionCancel(
            order = bnbOrder,
            nowMs = 100_800L,
            bestBid = 552.00,
            bestAsk = 552.10,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 552.06,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = 0.12,
            ofiEma = 0.18,
            adverseCancelBps = 5.0,
            quoteTtlMs = 5_500L,
            tickSize = rulesBnb.tickSize,
            hBuyOverride = 0.56,
            hBuyCancelGateOverride = 0.55,
        )
        assertFalse("Constructive flow (OFI=+0.18, H=+0.12) with hBuy=0.56 must preserve resting queue priority", constructiveFlowHazard.shouldCancel)

        val severeSpikeHazard = MakerPricing.evaluateAdverseSelectionCancel(
            order = bnbOrder,
            nowMs = 100_100L,
            bestBid = 552.00,
            bestAsk = 552.10,
            bookQtyAtOrderPrice = 2.0,
            mexcMicroPrice = 551.90,
            binanceAvailable = false,
            binanceMicroPrice = null,
            hRatio = -0.45,
            ofiEma = -0.50,
            adverseCancelBps = 5.0,
            quoteTtlMs = 5_500L,
            tickSize = rulesBnb.tickSize,
            hBuyOverride = 0.75,
            hBuyCancelGateOverride = 0.55,
        )
        assertTrue("Severe hazard spike hBuy=0.75 must cancel immediately", severeSpikeHazard.shouldCancel)
        assertTrue("Severe hazard spike must bypass min-hold", severeSpikeHazard.bypassMinHold)

        // 3. Calm TTL & finite-jitter floor prevent premature 1.8s churn
        val calmTtl = AdaptiveFunctions.computeBidTtlMs(
            rhoSigma = 1.0,
            hawkesTotalIntensity = 0.5,
            hawkesBaselineTotal = 0.5,
            hBuy = 0.0,
            ewmaFeedJitterMs = 2.0,
        )
        assertTrue("Calm baseline TTL should be >= 5000ms, was $calmTtl", calmTtl >= 5_000L)

        val jitteredFloorTtl = AdaptiveFunctions.computeBidTtlMs(
            rhoSigma = 1.8,
            hawkesTotalIntensity = 2.5,
            hawkesBaselineTotal = 0.5,
            hBuy = 0.45,
            ewmaFeedJitterMs = 12.0,
        )
        assertTrue("Finite-jitter TTL floor must be >= 3500ms, was $jitteredFloorTtl", jitteredFloorTtl >= 3_500L)

        // 4. Pre-entry queue gate with L1 bid-cancel churn (bullish rally, scarce sell prints) passes when cancel-ahead drains queue
        val bullishGate = QueueEstimatorMath.evaluatePreEntryQueueGate(
            bestBid = 140.00,
            bestAsk = 140.02,
            microPrice = 140.015,
            tickSize = 0.01,
            bookQtyAtBestBid = 8.0,
            ewmaAggressorRate = 0.05,
            ewmaCancelAheadRate = 5.0,
            ewmaTradeSize = 0.5,
            quoteTtlMs = 5_500L,
            minFillProb = 0.15,
            forceTickImprovement = false,
        )
        assertTrue("L1 bid-cancel drain on bullish rally should allow maker bid, got ${bullishGate.reason}", bullishGate.approved)

        // 5. FastBrainActor 1-tick XRP directional entry without 1.05x penalty + no 1-tick benign requote churn
        var fakeNow = 1_700_000_500_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.setForceTradeModeSync(false)
        val xrpIdx = SovereignConfig.symbolIndexOf("XRPUSDT")
        val xrpTick = SovereignConfig.DEFAULT_TICK_SIZES[xrpIdx]
        for (step in 0 until 45) {
            fakeNow += 60L
            val bPx = 0.5500 + (step / 6) * xrpTick
            val aPx = bPx + xrpTick // strictly 1 tick (~1.82 bps > dynamic_min_spread_bps)
            val binBook =
                """{"stream":"xrpusdt@bookTicker","data":{"u":${200 + step},"s":"XRPUSDT","b":"${"%.4f".format(java.util.Locale.US, bPx + 0.0002)}","B":"5000","a":"${"%.4f".format(java.util.Locale.US, aPx + 0.0002)}","A":"1200","E":$fakeNow}}"""
                    .toByteArray(Charsets.US_ASCII)
            actor.processHotFrameSync(binBook, binBook.size, fakeNow)

            val bidQ = if (step % 2 == 0) "180.0" else "120.0"
            val mexcBook = buildProtoAggreBookTickerWrapper(
                channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@XRPUSDT",
                symbol = "XRPUSDT",
                bidPrice = "%.4f".format(java.util.Locale.US, bPx),
                bidQty = bidQ,
                askPrice = "%.4f".format(java.util.Locale.US, aPx),
                askQty = "60.0",
                sendTime = fakeNow,
            )
            actor.processHotFrameSync(mexcBook, mexcBook.size, fakeNow + 5L)

            val mexcDeals = buildProtoAggreDealsWrapper(
                channel = "spot@public.aggre.deals.v3.api.pb@100ms@XRPUSDT",
                symbol = "XRPUSDT",
                price1 = "%.4f".format(java.util.Locale.US, aPx),
                qty1 = "120.0",
                tradeType1 = 1,
                price2 = "%.4f".format(java.util.Locale.US, bPx),
                qty2 = "25.0",
                tradeType2 = 2,
                sendTime = fakeNow + 10L,
            )
            actor.processHotFrameSync(mexcDeals, mexcDeals.size, fakeNow + 10L)
        }
        actor.publishSnapshotSync(fakeNow + 15L)
        val snapXrp = actor.snapshotFlow.value.symbols[xrpIdx]
        val restingXrp = actor.makerExecutor.getRestingOrder("XRP/USDT")
        assertNotNull(
            "Approved 1-tick XRP directional signal must place LIMIT_MAKER bid without forceTradeMode (reject=${snapXrp.lastRejectReason}, score=${snapXrp.continuumScore}, thr=${snapXrp.continuumThreshold}, ofi=${snapXrp.ofiEma})",
            restingXrp,
        )

        // Sub-1.5 tick upward step past 0.5*TTL (65% of TTL) must NOT churn via BENIGN_REQUOTE
        val placedPrice = restingXrp!!.orderPrice
        val orderIdBefore = restingXrp.clientOrderId
        assertTrue("Finite-jitter XRP order TTL must be >= 3500ms, was ${restingXrp.quoteTtlMs}", restingXrp.quoteTtlMs >= 3_500L)
        fakeNow = restingXrp.tracked.createdAtMs + (restingXrp.quoteTtlMs * 65L) / 100L
        val step1Up = placedPrice + xrpTick
        val mexcStepBook = buildProtoAggreBookTickerWrapper(
            channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@XRPUSDT",
            symbol = "XRPUSDT",
            bidPrice = "%.4f".format(java.util.Locale.US, step1Up),
            bidQty = "100.0",
            askPrice = "%.4f".format(java.util.Locale.US, step1Up + xrpTick),
            askQty = "60.0",
            sendTime = fakeNow,
        )
        actor.processHotFrameSync(mexcStepBook, mexcStepBook.size, fakeNow)
        val orderAfter1Tick = actor.makerExecutor.getRestingOrder("XRP/USDT")
        assertNotNull(
            "1-tick upward step must NOT immediately churn-cancel resting bid (lastLog=${actor.executionRing.readLatestSnapshot()?.detail})",
            orderAfter1Tick,
        )
        assertEquals(orderIdBefore, orderAfter1Tick!!.clientOrderId)
        actor.shutdown()
    }

    @Test
    fun regression_twoTickRequoteBuyReadySectorPriorityAndTrueGateTelemetry() {
        // 1. Calm +2-tick runaway requote after 750ms (even inside long 8s TTL), while +1 tick holds firm
        val rulesSol = SymbolRules("SOL/USDT", tickSize = 0.01, stepSize = 0.01, minAmount = 0.01, minNotional = 5.0)
        val executor = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 71.72 }
        val solBid = executor.placeMakerBuy(
            symbol = "SOL/USDT",
            bestBid = 71.72,
            bestAsk = 71.73,
            notionalUsdt = 8.0,
            rules = rulesSol,
            bookQtyAtOrderPrice = 5.0,
            nowMs = 100_000L,
            reason = "RUNAWAY_TEST",
            latestPrices = prices,
            quoteTtlMs = 8_000L,
        )!!

        val oneTickAt800Ms = QueueEstimatorMath.shouldRequoteRestingOrder(
            order = solBid.tracked,
            nowMs = 100_800L,
            quoteTtlMs = 8_000L,
            bestBid = 71.73,
            bestAsk = 71.74,
            tickSize = rulesSol.tickSize,
        )
        assertFalse("1-tick step at 800ms inside 8s TTL must keep queue priority", oneTickAt800Ms.shouldRequote)

        val twoTicksAt800Ms = QueueEstimatorMath.shouldRequoteRestingOrder(
            order = solBid.tracked,
            nowMs = 100_800L,
            quoteTtlMs = 8_000L,
            bestBid = 71.74,
            bestAsk = 71.75,
            tickSize = rulesSol.tickSize,
        )
        assertTrue("2-tick upward rally after 750ms must trigger calm REQUOTE_RUNAWAY_2TICKS", twoTicksAt800Ms.shouldRequote)
        assertTrue(twoTicksAt800Ms.reason?.startsWith("REQUOTE_RUNAWAY_2TICKS") == true)

        // 2. SectorRotationEngine promotes buyReady pair #7 into Top-5 immediately ahead of neutral/negative pairs #0..#5
        val sector = SectorRotationEngine(count = 8, btcIndex = 0, initialTopK = 5, recomputeCadenceMs = 500L)
        val t0 = 1_700_000_000_000L
        for (i in 0 until 8) {
            sector.onMidPrice(i, 100.0, t0, leadOfiVal = if (i == 7) 0.31 else -0.10)
            val initBuy = i < 6 || i == 7
            val initAmt = if (i == 7) 1.0 else 5.0
            sector.onTrade(i, isBuy = initBuy, price = 100.0, amount = initAmt, nowMs = t0 + 10L)
            sector.setPairReadiness(i, tradeable = true, buyReady = false)
        }
        sector.recomputeNow(t0 + 20L)
        // Now 20ms later (< 500ms cadence), pair 7 turns buyReady while pairs 0..5 are tradeable-only with higher lagged scores
        for (i in 0..5) {
            sector.onMidPrice(i, 100.15, t0 + 40L, leadOfiVal = -0.15)
        }
        sector.onMidPrice(7, 100.02, t0 + 40L, leadOfiVal = 0.31)
        sector.onTrade(7, isBuy = false, price = 100.02, amount = 2.0, nowMs = t0 + 45L) // slight negative lagged netFlow (-0.33) shouldn't block buy-ready reversal
        sector.setPairReadiness(7, tradeable = true, buyReady = true)
        sector.maybeRecompute(t0 + 50L)
        assertEquals("Buy-ready pair #7 must jump to rank #1 ahead of non-ready pairs", 1, sector.sectorRank[7])
        assertTrue("Buy-ready pair #7 must receive sector entry permission", sector.entryPermitted[7])

        // 3. ADA wide 1-tick spread (~6.88 bps) with neutral score/flow reports SCORE/ALIGN reason, NOT false SPREAD_TOO_TIGHT
        var fakeNow = 1_700_000_800_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.setForceTradeModeSync(false)
        fakeNow += 20_000L // advance past 15s GENESIS_WARMUP_MS
        val adaIdx = SovereignConfig.symbolIndexOf("ADAUSDT")
        val adaTick = SovereignConfig.DEFAULT_TICK_SIZES[adaIdx] // 0.0001 -> ~6.88 bps @ 0.1453
        val adaBook = buildProtoAggreBookTickerWrapper(
            channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@ADAUSDT",
            symbol = "ADAUSDT",
            bidPrice = "0.1453",
            bidQty = "500.0",
            askPrice = "%.4f".format(java.util.Locale.US, 0.1453 + adaTick),
            askQty = "500.0",
            sendTime = fakeNow,
        )
        for (step in 0 until 15) {
            fakeNow += 100L
            actor.processHotFrameSync(adaBook, adaBook.size, fakeNow)
        }
        actor.publishSnapshotSync(fakeNow + 10L)
        val adaReject = actor.snapshotFlow.value.symbols[adaIdx].lastRejectReason ?: ""
        assertFalse("ADA test must be past warmup, got $adaReject", adaReject.contains("GENESIS_WARMUP"))
        assertFalse(
            "ADA 1t/6.88bps must NOT misreport SPREAD_TOO_TIGHT (actual=$adaReject)",
            adaReject.contains("SPREAD_TOO_TIGHT"),
        )
        actor.shutdown()
    }

    @Test
    fun regression_adaptiveSpreadTp0PerSymbolShieldDustAndHotLatencyWhileHolding() {
        // 1. Step-aligned dust cleanup: fractional SOL dust ($0.395 > $0.25, < stepSize 0.01) cleans up on placeMakerSell & keeps conservation == 0.0
        val fineSolRules = SymbolRules("SOL/USDT", tickSize = 0.01, stepSize = 0.001, minAmount = 0.001, minNotional = 5.0)
        val solRules = SymbolRules("SOL/USDT", tickSize = 0.01, stepSize = 0.01, minAmount = 0.01, minNotional = 5.0)
        val exec = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 79.0 }
        exec.placeMakerBuy(
            symbol = "SOL/USDT",
            bestBid = 79.00,
            bestAsk = 79.02,
            notionalUsdt = 8.295, // 0.105 SOL @ 79.00
            rules = fineSolRules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = 1_000L,
            reason = "DUST_TEST",
            latestPrices = prices,
        )!!
        val fullFill = exec.onMexcTradePrint(
            symbol = "SOL/USDT",
            tradePrice = 78.99,
            tradeAmount = 1.0,
            isBuyAggressor = false,
            timestampMs = 1_100L,
            rules = fineSolRules,
            atr1m = 0.15,
            midPriceAtFill = 79.01,
        )!!
        assertEquals(OrderSide.BUY, fullFill.side)
        // Partially sell 0.100 SOL leaving 0.005 SOL ($0.395 > $0.25 dust threshold)
        exec.placeMakerSell(
            symbol = "SOL/USDT",
            bestBid = 79.00,
            bestAsk = 79.04,
            rules = fineSolRules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = 1_150L,
            reason = "PARTIAL_TP0",
            explicitOrderPrice = 79.03,
        )!!
        exec.onMexcTradePrint(
            symbol = "SOL/USDT",
            tradePrice = 79.03,
            tradeAmount = 0.100,
            isBuyAggressor = true,
            timestampMs = 1_180L,
            rules = fineSolRules,
            atr1m = 0.15,
            midPriceAtFill = 79.02,
        )!!
        exec.cancelRestingOrder("SOL/USDT", "REQUOTE_DUST", false, 1_190L)
        assertNotNull("0.005 SOL ($0.395 > $0.25) remains before coarse stepSize check", exec.getPosition("SOL/USDT"))
        val nullSell = exec.placeMakerSell(
            symbol = "SOL/USDT",
            bestBid = 79.00,
            bestAsk = 79.02,
            rules = solRules,
            bookQtyAtOrderPrice = 1.0,
            nowMs = 1_200L,
            reason = "CLEAN_DUST",
        )
        assertNull("Unexecutable sub-step SOL dust must NOT create a stuck order", nullSell)
        assertNull("Unexecutable SOL dust position must be cleared immediately", exec.getPosition("SOL/USDT"))
        assertEquals(0, exec.getActiveSlotSymbolsCount())
        val dustMetrics = exec.getAccountMetrics(prices, 1_250L)
        assertTrue("4-bucket conservation must hold after dust cleanup: ${dustMetrics.balanceConservationErrorUsdt}", dustMetrics.balanceConservationErrorUsdt < 0.001)

        // 2. Per-symbol loss cooldown & size throttle: 2 consecutive losses on SOL cool down SOL & shrink throttle WITHOUT blocking ETH
        val ethRules = SymbolRules("ETH/USDT", tickSize = 0.01, stepSize = 0.0001, minAmount = 0.0005, minNotional = 5.0)
        val shieldExec = MakerExecutor(initialCapitalUsdt = 10.0, paperTrading = true)
        val shieldPrices = DoubleArray(SovereignConfig.PAIR_COUNT) { 79.0 }
        val ethIdx = SovereignConfig.symbolIndexOf("ETH/USDT")
        shieldPrices[ethIdx] = 2000.0
        for (attempt in 1..2) {
            val t = 100_000L * attempt
            shieldExec.placeMakerBuy("SOL/USDT", 79.00, 79.02, 8.0, solRules, 0.0, t, "LOSS_$attempt", shieldPrices)!!
            shieldExec.onMexcTradePrint("SOL/USDT", 78.99, 1.0, false, t + 50L, solRules, 0.1, 79.01)
            shieldExec.placeMakerSell("SOL/USDT", 78.80, 78.85, solRules, 0.0, t + 100L, "TIME_STOP", explicitOrderPrice = 78.82)
            shieldExec.onMexcTradePrint("SOL/USDT", 78.85, 1.0, true, t + 150L, solRules, 0.1, 78.825)
        }
        val tAfter2Losses = 200_200L
        assertFalse("Per-symbol shield must NEVER freeze whole market globally", shieldExec.isInGlobalStopShield(tAfter2Losses))
        assertFalse("TIME_STOP on SOL must NOT block unrelated ETH", shieldExec.isInPostTimeStopCooloff(tAfter2Losses))
        assertTrue("SOL must be in per-symbol loss cooldown", shieldExec.isInSymbolLossCooldown("SOL/USDT", tAfter2Losses))
        assertFalse("ETH must NOT be cooled down by SOL losses", shieldExec.isInSymbolLossCooldown("ETH/USDT", tAfter2Losses))
        assertEquals(0.50, shieldExec.getSymbolSizeThrottle("SOL/USDT", tAfter2Losses), 1e-9)
        assertEquals(1.0, shieldExec.getSymbolSizeThrottle("ETH/USDT", tAfter2Losses), 1e-9)

        // Check slippage accuracy: BUY at bestBid (mid - 0.5*spread) -> negative favorable slippage
        val stats = shieldExec.getCancelStats()
        val avgSlip = stats.totalSlippageBpsSum / stats.totalFilledOrders
        assertTrue("Placement-mid maker slippage should reflect real execution, was $avgSlip", avgSlip.isFinite())

        // 3. Realistic spread-capture TP0 (<= +24 bps), extended 25s hold above BE, and suppressed 1.5s Micro Flip
        val tp0Realistic = SpoofProofExit.computePrePositionedTp0Price(
            avgEntryPrice = 100.00,
            bestBid = 100.00,
            bestAsk = 100.02,
            tickSize = 0.01,
            squeezeIntensity = 0.50,
            atrBps = 12.0,
            bTrend = 0.70,
            regime = SupervisorRegime.TRENDING,
        )
        assertTrue("Spread-capture TP0 ($tp0Realistic) must be realistic <= 100.24 (+24 bps)", tp0Realistic in 100.03..100.24)

        val heldPos = ExitPositionState(
            symbol = "SOL/USDT",
            baseAsset = "SOL",
            quantity = 0.10,
            avgEntryPrice = 100.0,
            totalCostUsdt = 10.0,
            openedAtMs = 1_000L,
            highestPrice = 100.05,
            breakevenLocked = false,
            slPctAtEntry = 0.0024,
        )
        // Mild negative OFI at 1.5s (< 4.0s) must NOT panic-flip out of position
        val noEarlyFlip = SpoofProofExit.evaluateSpoofProofStop(
            position = heldPos,
            fairPrice = 99.98,
            atr1m = 0.20,
            atrTrailMult = 2.0,
            hRatio = -0.05,
            nowMs = 2_500L,
            circuitBreakerTriggered = false,
            ofiEma = -0.18,
            microPrice = 99.97,
            midPrice = 99.99,
        )
        assertEquals("1.5s mild OFI noise must NOT trigger Micro Flip", ExitAction.HOLD, noEarlyFlip.action)

        // Above breakeven (+5 bps) past 10s (at 12s) must HOLD until 25s extended horizon
        val extendedAboveBe = SpoofProofExit.evaluateSpoofProofStop(
            position = heldPos,
            fairPrice = 100.05,
            atr1m = 0.20,
            atrTrailMult = 2.0,
            hRatio = 0.05,
            nowMs = 13_000L,
            circuitBreakerTriggered = false,
        )
        assertEquals("Position +5 bps above BE at 12s must extend hold up to 25s", ExitAction.HOLD, extendedAboveBe.action)

        // Same +5 bps position past 25s exits cleanly via Time-Stop
        val exitAfter25s = SpoofProofExit.evaluateSpoofProofStop(
            position = extendedAboveBe.updatedPosition,
            fairPrice = 100.05,
            atr1m = 0.20,
            atrTrailMult = 2.0,
            hRatio = 0.0,
            nowMs = 26_500L,
            circuitBreakerTriggered = false,
        )
        assertEquals(ExitAction.STAGE_1_MAKER_ESCAPE, exitAfter25s.action)
        assertEquals("Time-Stop 25s", exitAfter25s.exitStageLabel)

        // 4. Quiet-local LINK queue gate combines bid-cancel drainage + Binance lead momentum
        val linkGate = QueueEstimatorMath.evaluatePreEntryQueueGate(
            bestBid = 9.000,
            bestAsk = 9.002,
            microPrice = 9.001,
            tickSize = 0.001,
            bookQtyAtBestBid = 10.0,
            ewmaAggressorRate = 0.05,
            ewmaCancelAheadRate = 1.5,
            ewmaTradeSize = 0.5,
            quoteTtlMs = 5_500L,
            minFillProb = 0.15,
            forceTickImprovement = false,
            leadMomentumRate = 1.10,
        )
        assertTrue("Quiet-local LINK with cancel ahead + Binance momentum should approve queue gate (got ${linkGate.reason})", linkGate.approved)

        // 5. FastBrainActor: >=1.0 bps spread + Binance positive lead gate + non-zero Feed Jitter + sub-8us while holding a position
        var fakeNow = 1_700_001_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.setForceTradeModeSync(false)
        fakeNow += 20_000L

        // ETH at $2000 with 1-tick ($0.01 = 0.05 bps >= 0.01 bps Tier-1 floor) must NOT reject as SPREAD_TOO_TIGHT
        val ethBook = buildProtoAggreBookTickerWrapper(
            channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@ETHUSDT",
            symbol = "ETHUSDT",
            bidPrice = "2000.00",
            bidQty = "10.0",
            askPrice = "2000.01",
            askQty = "10.0",
            sendTime = fakeNow,
        )
        val binEthBook = """{"stream":"ethusdt@bookTicker","data":{"u":2,"s":"ETHUSDT","b":"2000.40","B":"10","a":"2000.41","A":"10","E":$fakeNow}}"""
            .toByteArray(Charsets.US_ASCII)
        actor.processHotFrameSync(binEthBook, binEthBook.size, fakeNow)
        actor.processHotFrameSync(ethBook, ethBook.size, fakeNow + 5L)
        actor.publishSnapshotSync(fakeNow + 10L)
        val ethReject = actor.snapshotFlow.value.symbols[ethIdx].lastRejectReason ?: ""
        assertFalse("ETH 0.05 bps spread must pass 0.01 bps Tier-1 floor (actual=$ethReject)", ethReject.contains("SPREAD_TOO_TIGHT"))
        assertTrue("Feed Jitter must be non-zero (> 0ms), was ${actor.snapshotFlow.value.feedHealth.ewmaFeedJitterMs}", actor.snapshotFlow.value.feedHealth.ewmaFeedJitterMs > 0.0)

        // Open a position via fill and verify hot-path tick latency stays < 8.0us while holding pos != null
        val xrpIdx = SovereignConfig.symbolIndexOf("XRPUSDT")
        val xrpTick = SovereignConfig.DEFAULT_TICK_SIZES[xrpIdx]
        for (step in 0 until 25) {
            fakeNow += 60L
            val bPx = 0.5500 + (step / 5) * xrpTick
            val aPx = bPx + xrpTick
            val binBook =
                """{"stream":"xrpusdt@bookTicker","data":{"u":${50 + step},"s":"XRPUSDT","b":"${"%.4f".format(java.util.Locale.US, bPx + 0.0002)}","B":"5000","a":"${"%.4f".format(java.util.Locale.US, aPx + 0.0002)}","A":"1200","E":$fakeNow}}"""
                    .toByteArray(Charsets.US_ASCII)
            actor.processHotFrameSync(binBook, binBook.size, fakeNow)
            val mexcBook = buildProtoAggreBookTickerWrapper(
                channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@XRPUSDT",
                symbol = "XRPUSDT",
                bidPrice = "%.4f".format(java.util.Locale.US, bPx),
                bidQty = "50.0",
                askPrice = "%.4f".format(java.util.Locale.US, aPx),
                askQty = "20.0",
                sendTime = fakeNow,
            )
            actor.processHotFrameSync(mexcBook, mexcBook.size, fakeNow + 4L)
            val mexcDeals = buildProtoAggreDealsWrapper(
                channel = "spot@public.aggre.deals.v3.api.pb@100ms@XRPUSDT",
                symbol = "XRPUSDT",
                price1 = "%.4f".format(java.util.Locale.US, aPx),
                qty1 = "80.0",
                tradeType1 = 1,
                price2 = "%.4f".format(java.util.Locale.US, bPx),
                qty2 = "80.0",
                tradeType2 = 2,
                sendTime = fakeNow + 8L,
            )
            actor.processHotFrameSync(mexcDeals, mexcDeals.size, fakeNow + 8L)
        }
        val restingXrp = actor.makerExecutor.getRestingOrder("XRP/USDT")
        assertNotNull("XRP must place maker order or fill", restingXrp ?: actor.makerExecutor.getPosition("XRP/USDT"))
        if (actor.makerExecutor.getPosition("XRP/USDT") == null) {
            // Trigger fill on XRP resting bid
            val xrpFillDeal = buildProtoAggreDealsWrapper(
                channel = "spot@public.aggre.deals.v3.api.pb@100ms@XRPUSDT",
                symbol = "XRPUSDT",
                price1 = "%.4f".format(java.util.Locale.US, restingXrp!!.orderPrice),
                qty1 = "200.0",
                tradeType1 = 2,
                price2 = "%.4f".format(java.util.Locale.US, restingXrp.orderPrice),
                qty2 = "10.0",
                tradeType2 = 2,
                sendTime = fakeNow + 20L,
            )
            fakeNow += 20L
            actor.processHotFrameSync(xrpFillDeal, xrpFillDeal.size, fakeNow)
        }
        assertNotNull("XRP position must be open for holding latency test", actor.makerExecutor.getPosition("XRP/USDT"))
        actor.publishSnapshotSync(fakeNow + 25L)
        assertNull("Active position must clear stale GATE label", actor.snapshotFlow.value.symbols[xrpIdx].lastRejectReason)

        // Benchmark 5,000 ticks WHILE holding an open position (verifies cached Kelly + zero-alloc SpoofProofExit < 8us)
        val holdTick = buildProtoAggreBookTickerWrapper(
            channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@XRPUSDT",
            symbol = "XRPUSDT",
            bidPrice = "0.5505",
            bidQty = "50.0",
            askPrice = "0.5506",
            askQty = "20.0",
            sendTime = fakeNow,
        )
        for (w in 0 until 12_000) {
            fakeNow += 5L
            actor.processHotFrameSync(holdTick, holdTick.size, fakeNow)
        }
        actor.stageProfiler.reset()
        for (k in 0 until 5_000) {
            fakeNow += 5L
            actor.processHotFrameSync(holdTick, holdTick.size, fakeNow)
        }
        val holdingMeanUs = actor.stageProfiler.getMeanUs(StageProfiler.STAGE_TICK_TOTAL)
        val breakdown = "parse=${actor.stageProfiler.getMeanUs(StageProfiler.STAGE_FEED_PARSE)} " +
            "micro=${actor.stageProfiler.getMeanUs(StageProfiler.STAGE_MICROSTRUCTURE)} " +
            "sector=${actor.stageProfiler.getMeanUs(StageProfiler.STAGE_SECTOR_ROTATION)} " +
            "risk=${actor.stageProfiler.getMeanUs(StageProfiler.STAGE_RISK_KELLY)} " +
            "exit=${actor.stageProfiler.getMeanUs(StageProfiler.STAGE_EXIT_CONTROL)} " +
            "sig=${actor.stageProfiler.getMeanUs(StageProfiler.STAGE_CONTINUUM_SIGNAL)} " +
            "exec=${actor.stageProfiler.getMeanUs(StageProfiler.STAGE_MAKER_EXECUTION)}"
        assertTrue("Mean tick latency while holding position (${holdingMeanUs}us) must stay < 8.0us [$breakdown]", holdingMeanUs < 8.0)

        actor.shutdown()
    }

    @Test
    fun shadowAndServiceIntegration_contractsAndGracefulJvmFallback() {
        // 1. SovereignEngineService slot threshold ($11.40) & 4-bucket conservation delta
        assertEquals(1, com.sovereign.protocol.engine.SovereignEngineService.computeMaxSlots(10.0))
        assertEquals(1, com.sovereign.protocol.engine.SovereignEngineService.computeMaxSlots(11.399))
        assertEquals(2, com.sovereign.protocol.engine.SovereignEngineService.computeMaxSlots(11.40))
        val delta = com.sovereign.protocol.engine.SovereignEngineService.computeFourBucketDelta(
            freeUsdt = 4.50,
            lockedUsdt = 2.00,
            assetValueUsdt = 3.75,
            initialCapitalUsdt = 10.00,
            realizedPnlUsdt = 0.20,
            unrealizedPnlUsdt = 0.05,
        )
        assertTrue("4-bucket conservation delta must be < 0.001, was $delta", delta < 0.001)

        // 2. NativeKernelBridge degrades gracefully on host JVM without throwing UnsatisfiedLinkError
        val bridge = com.sovereign.protocol.engine.NativeKernelBridge(10.0)
        assertFalse(bridge.isAvailable)
        val dummyBytes = """{"channel":"spot@public.bookTicker.v3.api@BTCUSDT"}""".toByteArray(Charsets.US_ASCII)
        assertEquals(
            com.sovereign.protocol.engine.NativeKernelBridge.ACTION_NONE,
            bridge.processRawFrame(dummyBytes, dummyBytes.size, 1_000_000L),
        )
        val shadowSnap = bridge.captureShadowSnapshot(
            kotlinBestBids = DoubleArray(SovereignConfig.PAIR_COUNT),
            kotlinFairPrices = DoubleArray(SovereignConfig.PAIR_COUNT),
            kotlinActiveSymbolsMask = 0,
        )
        assertFalse(shadowSnap.nativeLoaded)
        assertFalse(shadowSnap.shadowEnabled)
        assertTrue(shadowSnap.conservationDeltaUsd < 0.001)
        bridge.close()

        // 3. FastBrainActor initializes shadowKernel cleanly and handles shadow toggle
        var fakeNow = 1_700_002_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.publishSnapshotSync(fakeNow)
        assertTrue(actor.snapshotFlow.value.paperTrading)
        assertEquals(10.0, actor.snapshotFlow.value.kpis.totalEquityUsdt, 1e-6)
        actor.setShadowModeEnabledSync(false)
        actor.publishSnapshotSync(fakeNow + 100L)
        assertFalse(actor.snapshotFlow.value.shadowKernel.shadowEnabled)
        actor.setShadowModeEnabledSync(true)
        actor.publishSnapshotSync(fakeNow + 200L)
        actor.shutdown()
    }

    @Test
    fun dynamicEntryGates_entropySpreadRegimeLeadAndKellyMinNotionalInvariants() {
        // 1. High-entropy RANGING 1.25 bps spread passes dynamic gate (~1.1625 bps), whereas TRENDING or high VPIN blocks
        val rangingPass = SovereignTelemetryConfig.evaluateSpreadEntryGate(
            bestBid = 160.00,
            bestAsk = 160.02,
            tickSize = 0.01,
            vpin = 0.20f,
            flowEntropy = 1.00f,
            phiOu = 0.85f,
        )
        assertTrue("High-entropy RANGING 1.25bps spread must pass dynamic gate", rangingPass)
        val trendingBlock = SovereignTelemetryConfig.evaluateSpreadEntryGate(
            bestBid = 160.00,
            bestAsk = 160.02,
            tickSize = 0.01,
            vpin = 0.20f,
            flowEntropy = 1.00f,
            phiOu = 0.995f,
        )
        assertFalse("TRENDING 1.25bps spread (< 1.50bps floor) must be blocked", trendingBlock)
        val toxicVpinBlock = SovereignTelemetryConfig.evaluateSpreadEntryGate(
            bestBid = 160.00,
            bestAsk = 160.02,
            tickSize = 0.01,
            vpin = 0.85f,
            flowEntropy = 1.00f,
            phiOu = 0.85f,
        )
        assertFalse("Elevated VPIN 0.85 must tighten dynamic spread gate above 1.25bps", toxicVpinBlock)

        // 2. Regime-aware lead floor: -0.5 bps passes in RANGING, -4.0 bps blocked in RANGING, -0.5 bps blocked in TRENDING_UP & AVALANCHE
        assertTrue(SovereignTelemetryConfig.isLeadDriftPermitted(EntryGateRegime.RANGING, -0.50f, 0.20f))
        assertFalse(SovereignTelemetryConfig.isLeadDriftPermitted(EntryGateRegime.RANGING, -4.00f, 0.00f))
        assertFalse(SovereignTelemetryConfig.isLeadDriftPermitted(EntryGateRegime.TRENDING_UP, -0.50f, 0.00f))
        assertTrue(SovereignTelemetryConfig.isLeadDriftPermitted(EntryGateRegime.TRENDING_UP, 0.10f, 0.00f))
        assertFalse(SovereignTelemetryConfig.isLeadDriftPermitted(EntryGateRegime.AVALANCHE, -0.50f, 0.00f))

        // 3. Quarter-Kelly cap <= 0.25 * raw && <= 0.50 * p_bayes, maxSlots=1 < $11.40, $4.99->0.0, ADA $5.01 passes, $5.05 slot cap
        assertEquals(1, SovereignTelemetryConfig.computeMaxSlotsForEquity(11.39))
        assertEquals(2, SovereignTelemetryConfig.computeMaxSlotsForEquity(11.40))
        assertEquals(0.0, SovereignTelemetryConfig.computeClampedKellyNotional(4.99, 0.25f, 0.60f, 0.95f, 4.99, 5.00, 0.01, 0.40, rlsEdge = 0.15f), 1e-12)
        val ada501Notional = SovereignTelemetryConfig.computeClampedKellyNotional(5.01, 0.25f, 0.60f, 0.95f, 5.01, 5.00, 0.01, 0.501, rlsEdge = 0.15f)
        assertTrue("ADA $5.01 free cash must pass after $0.05 cushion reduction, got $ada501Notional", ada501Notional >= 5.00 - 1e-9 && ada501Notional <= 5.01 + 1e-9)
        assertEquals(0.0, SovereignTelemetryConfig.computeClampedKellyNotional(25.0, 0.40f, 0.60f, 0.95f, 25.0, 5.00, 0.0001, 100.0, rlsEdge = -0.44f), 1e-12)
        assertEquals(0.0, SovereignTelemetryConfig.computeClampedKellyNotional(25.0, 0.40f, 0.50f, 0.95f, 25.0, 5.00, 0.0001, 100.0, rlsEdge = 0.15f), 1e-12)
        assertEquals(5.05, SovereignTelemetryConfig.computeClampedKellyNotional(25.0, 0.40f, 0.60f, 0.95f, 25.0, 5.00, 0.0001, 100.0, rlsEdge = 0.15f), 1e-6)

        val eqSweep = doubleArrayOf(0.0, 4.99, 5.01, 5.05, 8.0, 10.0, 11.39, 11.40, 25.0, 100.0)
        val pxSweep = doubleArrayOf(0.1453, 0.9430, 79.0, 182.45, 2000.0)
        val stepSweep = doubleArrayOf(0.1, 0.01, 0.01, 0.01, 0.0001)
        val harness = KellyHarness()
        for (eq in eqSweep) {
            for (idx in pxSweep.indices) {
                val clamped = SovereignTelemetryConfig.computeClampedKellyNotional(
                    equityUsdt = eq,
                    rawKelly = 0.40f,
                    pBayes = 0.55f,
                    slotFractionHint = if (eq < 11.40) 0.95f else 0.48f,
                    freeUsdt = eq,
                    minNotionalUsdt = 5.00,
                    stepSize = stepSweep[idx],
                    execBidPx = pxSweep[idx],
                    rlsEdge = 0.15f,
                )
                assertTrue("Clamped notional $clamped must NEVER fall in (0.0, 5.00)", clamped == 0.0 || clamped >= 5.00 - 1e-9)
                assertTrue("Slot notional $clamped must respect $5.05 slot target + 1 step", clamped <= 5.05 + stepSweep[idx] * pxSweep[idx] + 1e-6)
            }
            val res = harness.sizePosition(
                equityUsdt = eq,
                freeUsdt = eq,
                openCryptoExposureUsdt = 0.0,
                openPositionsCount = 0,
                slPct = 0.0024,
                minNotionalUsdt = 5.00,
                closedTrades = emptyList(),
                peakEquityUsdt = maxOf(eq, 5.00),
            )
            assertTrue("Quarter-Kelly cap <= 0.25 * raw", res.cappedKellyFraction <= 0.25 * res.rawKellyStar + 1e-9)
            assertTrue("Kelly cap <= 0.50*p_bayes", res.cappedKellyFraction <= 0.50 * res.smoothedWinProb + 1e-9)
            assertTrue("KellyHarness notional ${res.notionalUsdt} must NEVER fall in (0.0, 5.00)", res.notionalUsdt == 0.0 || res.notionalUsdt >= 5.00 - 1e-9)
            assertTrue("KellyHarness notional ${res.notionalUsdt} must respect $5.05 cap", res.notionalUsdt <= 5.05 + 1e-6)
            if (eq == 5.01) {
                assertTrue("ADA $5.01 KellyHarness must approve >= $5.00", res.approved && res.notionalUsdt >= 5.00 - 1e-9)
            }
            if (eq < 11.40) assertEquals(1, res.maxConcurrentPositions)
        }

        // 3b. Verify Tier-1 locked 0.00 bps, Tier-2 3.00 bps max cap, VPIN Padé backoff, SPARLS Delta_Hawkes & lambda_t, ETH bypass, <=45bps SL
        assertTrue(SovereignTelemetryConfig.evaluateSpreadEntryGateForSymbol(0, 65000.0, 65000.0, 0.01, 0.2f, 0.9f, 0.8f, ofiLeadClean = true))
        assertFalse(SovereignTelemetryConfig.evaluateSpreadEntryGateForSymbol(0, 65000.0, 65000.0, 0.01, 0.2f, 0.9f, 0.8f, ofiLeadClean = false))
        assertTrue(SovereignTelemetryConfig.computeDynamicMinSpreadBps(0.01f, 20.0f, 0.95f, 0.1f, 0.995f, symIdx = 5) <= 3.00f + 1e-5f)
        val backoff060 = SovereignTelemetryConfig.computeVpinBackoffMs(0.60f)
        val backoff085 = SovereignTelemetryConfig.computeVpinBackoffMs(0.85f)
        assertTrue("VPIN 0.60 backoff ~$backoff060 ms expected ~183ms", backoff060 in 175L..192L)
        assertTrue("VPIN 0.85 backoff ~$backoff085 ms expected ~722ms", backoff085 in 690L..750L)
        assertEquals(0.04, com.sovereign.protocol.ai.BayesianMath.computeDeltaHawkes(0.89), 1e-9)
        assertEquals(0.995, com.sovereign.protocol.ai.BayesianMath.computeVariableForgetting(0.0), 1e-9)
        assertEquals(0.96 + 0.035 * kotlin.math.exp(-2.0), com.sovereign.protocol.ai.BayesianMath.computeVariableForgetting(2.0), 1e-9)
        assertEquals(0.0045, SovereignTelemetryConfig.MAX_STOP_LOSS_RATIO, 1e-9)

        val ethContOut = com.sovereign.protocol.quant.MutableContinuumResult()
        com.sovereign.protocol.quant.ContinuumConvictionEngine.computeInto(
            symbolIndex = SovereignConfig.ETH_INDEX,
            ofiEma = -0.10, ofiGate = 0.16, hawkesHRatio = -0.10, hawkesGate = 0.17,
            microPrice = 2000.02, midPrice = 2000.00, spread = 0.02, tickSize = 0.01,
            kalmanVelocityZ = -0.60, sectorScore = 0.5, rankScore = 0.8, leaderSpillover = 0.2,
            hawkesTotalIntensity = 0.9, hawkesBaselineTotal = 0.5, binanceFresh = true,
            leadDeltaBps = 0.5, hasLeadDelta = true, fairValueEdgeBps = 1.5, hasFairValueEdge = true,
            compositeToxicity = 0.2, adverseCancelBps = 3.0, spoofScore = 0.1, liquidityVacuum = 0.1,
            hBuy = 0.1, hBuyEntryGate = 0.4, hBuyCancelGate = 0.4, squeezeIntensity = 0.0,
            uncertainty = 0.1, edgeScore = 0.15, paperTrading = false, forceTradeMode = false,
            harvestModeActive = false, btcKalmanVelocityZ = 0.5, btcLeadDriftBps = 0.2,
            hasBtcLeadDrift = true, absorptionReboundOk = false, out = ethContOut, trendingRegime = true,
        )
        assertTrue("ETH with RLS Edge > 0 and TRENDING must bypass FLOW_CONTRADICTION", ethContOut.nonContradicting)

        // 4. End-to-end FastBrainActor in RANGING: 1.25 bps spread + -0.50 bps lead noise must NOT reject with SPREAD_TOO_TIGHT or LEAD_NOT_POSITIVE
        var fakeNow = 1_700_003_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.setForceTradeModeSync(false)
        fakeNow += 20_000L
        val solIdx = SovereignConfig.symbolIndexOf("SOLUSDT")
        for (step in 0 until 15) {
            fakeNow += 100L
            // Binance micro ~160.002 vs MEXC ~160.010 -> ~-0.50 bps mild negative basis noise
            val binSol = """{"stream":"solusdt@bookTicker","data":{"u":${100 + step},"s":"SOLUSDT","b":"159.992","B":"25.0","a":"160.012","A":"25.0","E":$fakeNow}}"""
                .toByteArray(Charsets.US_ASCII)
            actor.processHotFrameSync(binSol, binSol.size, fakeNow)
            val mexcSol = buildProtoAggreBookTickerWrapper(
                channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@SOLUSDT",
                symbol = "SOLUSDT",
                bidPrice = "160.00",
                bidQty = "25.0",
                askPrice = "160.02",
                askQty = "25.0",
                sendTime = fakeNow + 4L,
            )
            actor.processHotFrameSync(mexcSol, mexcSol.size, fakeNow + 4L)
        }
        actor.publishSnapshotSync(fakeNow + 10L)
        val solSnap = actor.snapshotFlow.value.symbols[solIdx]
        val solReject = solSnap.lastRejectReason ?: ""
        assertFalse("1.25bps high-entropy ranging SOL must NOT reject SPREAD_TOO_TIGHT (actual=$solReject)", solReject.contains("SPREAD_TOO_TIGHT"))
        assertFalse("-0.50bps mild noise in RANGING must NOT reject LEAD_NOT_POSITIVE (actual=$solReject)", solReject.contains("LEAD_NOT_POSITIVE"))
        assertTrue("Gate telemetry dynamicMinSpreadBps must be exposed (< 1.50bps)", solSnap.dynamicMinSpreadBps in 0.80..1.50)
        assertTrue("Gate telemetry effectiveLeadFloorBps must be negative in RANGING", solSnap.effectiveLeadFloorBps < 0.0)
        assertTrue("Portfolio gateTelemetry must expose clampedKellyNotional >= 5.0", actor.snapshotFlow.value.gateTelemetry.clampedKellyNotional >= 5.0)
        actor.shutdown()
    }

    @Test
    fun dataState_ssotParityAndZeroLagRestingQuotes() {
        // 1. SSOT resolution trusts native C++ ratios verbatim when native primary is active
        val nativeSsot = SovereignTelemetryConfig.resolveUnifiedExecutionMetrics(
            useNativePrimary = true,
            nativePlaced = 40L,
            nativeFilled = 10L,
            nativeAdverseCancels = 6L,
            nativeStaleCancels = 24L,
            nativeFillRatePct = 25.0,
            nativeCancelToFillRatio = 3.0,
            nativeAdverseCancelRatePct = 15.0,
            kotlinPlaced = 999,
            kotlinFilled = 1,
            kotlinAdverseCancels = 888,
            kotlinStaleCancels = 111,
        )
        assertEquals(25.0, nativeSsot.fillRatePct, 1e-9)
        assertEquals(3.0, nativeSsot.cancelToFillRatio, 1e-9)
        assertEquals(15.0, nativeSsot.adverseCancelRatePct, 1e-9)
        assertEquals(40, nativeSsot.totalOrdersPlaced)

        // 2. Fallback SSOT computes consistent ratios once and flows identically into ReadinessGate
        val fallbackSsot = SovereignTelemetryConfig.resolveUnifiedExecutionMetrics(
            useNativePrimary = false,
            nativePlaced = 0L,
            nativeFilled = 0L,
            nativeAdverseCancels = 0L,
            nativeStaleCancels = 0L,
            nativeFillRatePct = 0.0,
            nativeCancelToFillRatio = 0.0,
            nativeAdverseCancelRatePct = 0.0,
            kotlinPlaced = 20,
            kotlinFilled = 5,
            kotlinAdverseCancels = 2,
            kotlinStaleCancels = 13,
        )
        assertEquals(25.0, fallbackSsot.fillRatePct, 1e-9)
        assertEquals(3.0, fallbackSsot.cancelToFillRatio, 1e-9)
        assertEquals(10.0, fallbackSsot.adverseCancelRatePct, 1e-9)

        val readiness = LiveReadinessMonitor()
        val readinessSnap = readiness.getStatus(
            totalOrdersPlaced = nativeSsot.totalOrdersPlaced,
            totalFilledOrders = nativeSsot.totalFilledOrders,
            totalAdverseCancels = nativeSsot.totalAdverseCancels,
            totalStaleCancels = nativeSsot.totalStaleCancels,
            avgSlippageBps = 0.0,
            ssotFillRatePct = nativeSsot.fillRatePct,
            ssotCancelToFillRatio = nativeSsot.cancelToFillRatio,
        )
        assertEquals(nativeSsot.fillRatePct, readinessSnap.fillRatePct, 1e-9)
        assertEquals(nativeSsot.cancelToFillRatio, readinessSnap.cancelToFillRatio, 1e-9)

        // 3. Zero-lag resting quote visibility: placing a MAKER_BID immediately updates dataStateFlow
        //    BEFORE any publishSnapshotSync call, and publishSnapshotSync keeps SSOT parity.
        var fakeNow = 1_700_004_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.setForceTradeModeSync(true)
        val suiIdx = SovereignConfig.symbolIndexOf("SUIUSDT")
        val tickSize = SovereignConfig.DEFAULT_TICK_SIZES[suiIdx]

        for (step in 0 until 12) {
            fakeNow += 50L
            val bidPx = 0.6600 + step * tickSize
            val askPx = bidPx + tickSize
            val binBid = bidPx + 0.0003
            val binAsk = askPx + 0.0003
            val binBook =
                """{"stream":"suiusdt@bookTicker","data":{"u":${100 + step},"s":"SUIUSDT","b":"${"%.4f".format(java.util.Locale.US, binBid)}","B":"1500","a":"${"%.4f".format(java.util.Locale.US, binAsk)}","A":"400","E":$fakeNow}}"""
                    .toByteArray(Charsets.US_ASCII)
            actor.processHotFrameSync(binBook, binBook.size, fakeNow)

            val mexcBook = buildProtoAggreBookTickerWrapper(
                channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@SUIUSDT",
                symbol = "SUIUSDT",
                bidPrice = "%.4f".format(java.util.Locale.US, bidPx),
                bidQty = "20.0",
                askPrice = "%.4f".format(java.util.Locale.US, askPx),
                askQty = "10.0",
                sendTime = fakeNow,
            )
            actor.processHotFrameSync(mexcBook, mexcBook.size, fakeNow + 5L)

            val mexcDeals = buildProtoAggreDealsWrapper(
                channel = "spot@public.aggre.deals.v3.api.pb@100ms@SUIUSDT",
                symbol = "SUIUSDT",
                price1 = "%.4f".format(java.util.Locale.US, askPx),
                qty1 = "50.0",
                tradeType1 = 1,
                price2 = "%.4f".format(java.util.Locale.US, bidPx),
                qty2 = "12.0",
                tradeType2 = 2,
                sendTime = fakeNow + 10L,
            )
            actor.processHotFrameSync(mexcDeals, mexcDeals.size, fakeNow + 10L)
        }

        // Verify immediate emission WITHOUT calling publishSnapshotSync
        val immediateQuotes = actor.dataStateFlow.value.restingQuotes
        assertTrue(
            "MAKER_BID must appear in dataStateFlow.restingQuotes immediately without snapshot lag (resting=${immediateQuotes})",
            immediateQuotes.any { it.symbol == "SUI/USDT" && it.side == "BUY" },
        )

        // Verify SSOT parity after full snapshot publish
        actor.publishSnapshotSync(fakeNow + 15L)
        val ds = actor.dataStateFlow.value
        val snap = actor.snapshotFlow.value
        assertEquals(snap.execStats.fillRatePct, ds.fillRatePct, 1e-9)
        assertEquals(snap.readiness.fillRatePct, ds.fillRatePct, 1e-9)
        assertEquals(snap.execStats.cancelToFillRatio, ds.cancelToFillRatio, 1e-9)
        assertEquals(snap.readiness.cancelToFillRatio, ds.cancelToFillRatio, 1e-9)
        assertEquals(snap.execStats.adverseCancelRatePct, ds.adverseCancelRatePct, 1e-9)
        assertEquals(snap.positions.size, ds.positions.size)
        actor.shutdown()
    }

    @Test
    fun antiWhipsawExitGuardAndSub300UsP99Latency() {
        val pos = ExitPositionState(
            symbol = "SOL/USDT",
            baseAsset = "SOL",
            quantity = 0.10,
            avgEntryPrice = 100.0,
            totalCostUsdt = 10.0,
            openedAtMs = 10_000L,
            highestPrice = 100.05,
            breakevenLocked = false,
            slPctAtEntry = 0.0024,
        )

        // 1. < 12.0s normal stop must HOLD (no whipsaw loss dump)
        val earlyStopBlocked = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 99.60,
            atr1m = 0.20,
            atrTrailMult = 2.0,
            hRatio = -0.35,
            nowMs = 12_000L,
            circuitBreakerTriggered = false,
        )
        assertEquals("Normal stop at 2.0s (< 12.0s min hold) must HOLD", ExitAction.HOLD, earlyStopBlocked.action)
        assertNull("SL breach timer must stay null before 12.0s hold elapses", earlyStopBlocked.updatedPosition.slBreachStartedAtMs)

        // 2. < 12.0s peak pullback below +2.5 bps floor must HOLD
        val earlyPullbackBlocked = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 100.01,
            atr1m = 0.20,
            atrTrailMult = 2.0,
            hRatio = 0.0,
            nowMs = 13_600L,
            circuitBreakerTriggered = false,
        )
        assertEquals("Peak pullback below +2.5 bps before 12.0s must HOLD", ExitAction.HOLD, earlyPullbackBlocked.action)

        // 3. >= 12.0s normal stop arms 750ms persistence timer then escapes
        val slArm = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 99.60,
            atr1m = 0.20,
            atrTrailMult = 2.0,
            hRatio = -0.35,
            nowMs = 22_200L,
            circuitBreakerTriggered = false,
        )
        assertEquals("Initial SL breach after 12.0s must arm 750ms persistence timer", ExitAction.HOLD, slArm.action)
        val afterMinHoldStop = SpoofProofExit.evaluateSpoofProofStop(
            position = slArm.updatedPosition,
            fairPrice = 99.60,
            atr1m = 0.20,
            atrTrailMult = 2.0,
            hRatio = -0.35,
            nowMs = 23_000L,
            circuitBreakerTriggered = false,
        )
        assertEquals("Sustained stop >= 750ms after 12.0s min hold must allow STAGE_1_MAKER_ESCAPE", ExitAction.STAGE_1_MAKER_ESCAPE, afterMinHoldStop.action)

        // 4. 3% CB bypasses < 12.0s min hold immediately
        val cbBypass = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = 96.50,
            atr1m = 0.20,
            atrTrailMult = 2.0,
            hRatio = -0.35,
            nowMs = 11_000L,
            circuitBreakerTriggered = true,
        )
        assertEquals("3% CB must bypass 12.0s min hold immediately", ExitAction.STAGE_2_COLLAR_IOC, cbBypass.action)

        // 5. MakerPricing +2.5 bps floor during < 12.0s hold window
        val makerSellEarly = MakerPricing.computeProactiveMakerSellPrice(
            bestBid = 99.95,
            bestAsk = 99.98,
            tickSize = 0.01,
            avgEntryPrice = 100.00,
            exitUrgency = ExitUrgency.NORMAL_STOP,
            exitStageElapsedMs = 3_500L,
            holdDurationMs = 5_500L,
        )
        assertTrue("Early hold (<12.0s) Maker Sell $makerSellEarly must respect +2.5 bps floor (>= 100.03)", makerSellEarly >= 100.03 - 1e-9)

        // 6. Hot-path P99 latency across SECTOR_ROTATION, RISK_KELLY, and TICK_TOTAL must stay < 300 us
        var fakeNow = 1_700_005_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        actor.setForceTradeModeSync(true)
        val xrpTick = buildProtoAggreBookTickerWrapper(
            channel = "spot@public.aggre.bookTicker.v3.api.pb@100ms@XRPUSDT",
            symbol = "XRPUSDT",
            bidPrice = "0.5500",
            bidQty = "50.0",
            askPrice = "0.5502",
            askQty = "30.0",
            sendTime = fakeNow,
        )
        for (w in 0 until 8_000) {
            fakeNow += 10L
            actor.processHotFrameSync(xrpTick, xrpTick.size, fakeNow)
        }
        actor.stageProfiler.reset()
        for (i in 0 until 4_000) {
            fakeNow += 10L
            actor.processHotFrameSync(xrpTick, xrpTick.size, fakeNow)
        }
        val sectorP99 = actor.stageProfiler.getPercentileUs(StageProfiler.STAGE_SECTOR_ROTATION, 0.99)
        val riskP99 = actor.stageProfiler.getPercentileUs(StageProfiler.STAGE_RISK_KELLY, 0.99)
        val tickP99 = actor.stageProfiler.getPercentileUs(StageProfiler.STAGE_TICK_TOTAL, 0.99)
        assertTrue("SECTOR_ROTATION P99 (${sectorP99}us) must stay < 300 us", sectorP99 < 300.0)
        assertTrue("RISK_KELLY P99 (${riskP99}us) must stay < 300 us", riskP99 < 300.0)
        assertTrue("TICK_TOTAL P99 (${tickP99}us) must stay < 300 us", tickP99 < 300.0)
        actor.shutdown()
    }
}
