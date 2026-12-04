package com.sovereign.protocol

import com.sovereign.protocol.config.EntryGateRegime
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.config.SovereignTelemetryConfig
import com.sovereign.protocol.core.StageProfiler
import com.sovereign.protocol.engine.FastBrainActor
import com.sovereign.protocol.execution.LiveOrderClient
import com.sovereign.protocol.execution.MakerExecutor
import com.sovereign.protocol.execution.OrderLifecycleState
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.SpoofProofExit
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.feeds.RestBackoffPolicy
import com.sovereign.protocol.feeds.RestPriority
import com.sovereign.protocol.feeds.RestPriorityScheduler
import com.sovereign.protocol.feeds.WsFeedSink
import com.sovereign.protocol.feeds.WsHub
import com.sovereign.protocol.quant.AdaptiveFunctions
import com.sovereign.protocol.quant.AdaptiveParamBank
import com.sovereign.protocol.quant.ContinuumConvictionEngine
import com.sovereign.protocol.quant.MutableContinuumResult
import com.sovereign.protocol.quant.SectorRotationEngine
import com.sovereign.protocol.quant.SupervisorParams
import com.sovereign.protocol.risk.KellyHarness
import com.sovereign.protocol.risk.KellyMath
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EliteAuditRemediationTest {

    @Test
    fun pillar1_kotlinMathEnginesStayFiniteUnderNaNAndZeroDenominators() {
        val sector = SectorRotationEngine()
        sector.onMidPrice(0, Double.NaN, 1_000L, Double.NaN)
        sector.onMidPrice(0, Double.POSITIVE_INFINITY, 1_100L, 0.0)
        sector.onTrade(0, true, Double.NaN, 1.0, 1_150L)
        assertTrue(sector.computeAdverseProb(0).isFinite())
        assertTrue(sector.getPairCorrelation(0, 1).isFinite())
        assertEquals(0.0, sector.getLeaderSpilloverBoost(0), 1e-12)

        val hBuy = AdaptiveFunctions.computeBuyHazard(
            ofiEma = Double.NaN,
            hawkesHRatio = Double.NEGATIVE_INFINITY,
            leadDeltaBps = Double.NaN,
            hasLeadDelta = true,
            adverseCancelBps = 0.0,
        )
        assertTrue(hBuy.isFinite() && hBuy >= 0.0)

        val ttl = AdaptiveFunctions.computeBidTtlMs(
            rhoSigma = Double.NaN,
            hawkesTotalIntensity = 0.0,
            hawkesBaselineTotal = 0.0,
            hBuy = Double.NaN,
            ewmaFeedJitterMs = Double.NaN,
        )
        assertTrue(ttl in AdaptiveFunctions.MIN_BID_TTL_MS..AdaptiveFunctions.MAX_BID_TTL_MS)

        val bank = AdaptiveParamBank()
        bank.update(
            idx = 0,
            midPrice = 65000.0,
            spreadBps = Double.NaN,
            kalmanInnovation = Double.NaN,
            kalmanVelocityZ = Double.NaN,
            normalizedOfi = Double.NaN,
            hawkesTotalIntensity = 0.0,
            hawkesBaselineTotal = 0.0,
            ofiEma = Double.NaN,
            hawkesHRatio = Double.NaN,
            leadDeltaBps = Double.NaN,
            hasLeadDelta = false,
            pAdv = Double.NaN,
            ewmaFeedJitterMs = Double.NaN,
            closedTradesCount = 0,
            supervisor = SupervisorParams.DEFAULT,
        )
        assertTrue(bank.rhoSigma[0].isFinite())
        assertTrue(bank.hBuy[0].isFinite())

        val floor = KellyMath.computeIrreversibleProfitFloor(Double.NaN, Double.NaN, Double.NaN)
        assertTrue(floor.isFinite() && floor > 0.0)
        val sizing = KellyHarness().sizePosition(
            equityUsdt = 10.0,
            freeUsdt = 10.0,
            openCryptoExposureUsdt = 0.0,
            openPositionsCount = 0,
            slPct = 0.0,
            minNotionalUsdt = Double.NaN,
            closedTrades = emptyList(),
            peakEquityUsdt = Double.NaN,
            lockedProfitFloorUsdt = Double.NaN,
        )
        assertFalse(sizing.approved)

        val vwap = SpoofProofExit.computeEffectiveBidVwap(
            bidPrices = doubleArrayOf(100.0, Double.NaN),
            bidQtys = doubleArrayOf(Double.NaN, 1.0),
            depthCount = 2,
            exitQty = 0.5,
            spoofScore = 0.0,
            l2WallDwellMs = 500L,
        )
        assertTrue(vwap.vwapPrice.isFinite())
    }

    @Test
    fun pillar1And2_ghostOrderNonceFsmPendingReplaceAndPartialFillConserved() {
        var now = 1_000_000L
        var capturedCancelSuccess: (() -> Unit)? = null
        var capturedCancelError: (() -> Unit)? = null
        var capturedQueryResult: ((String, Double, Double) -> Unit)? = null
        var acceptCalls = 0
        var placeCalls = 0
        var queryCalls = 0

        val stubLiveClient = object : LiveOrderClient {
            override fun createPostOnlyLimitOrderAsync(
                symbol: String,
                side: OrderSide,
                amount: Double,
                price: Double,
                clientOrderId: String,
                onAccepted: (String) -> Unit,
                onRejected: (String) -> Unit,
            ) {
                placeCalls++
                onAccepted("EX-$placeCalls-$clientOrderId")
            }

            override fun createCollarIocSellAsync(symbol: String, amount: Double, collarPrice: Double) {}

            override fun cancelOrderAsync(
                exchangeOrderIdOrClientId: String,
                symbol: String,
                onSuccess: () -> Unit,
                onError: () -> Unit,
            ) {
                capturedCancelSuccess = onSuccess
                capturedCancelError = onError
            }

            override fun queryOrderStatusAsync(
                exchangeOrderIdOrClientId: String,
                symbol: String,
                onResult: (status: String, filled: Double, price: Double) -> Unit,
                onError: () -> Unit,
            ) {
                queryCalls++
                capturedQueryResult = onResult
            }
        }

        val executor = MakerExecutor(
            initialCapitalUsdt = 10.0,
            paperTrading = false,
            liveClient = stubLiveClient,
            nowMsFn = { now },
        )
        val rules = SymbolRules("SOL/USDT", tickSize = 0.01, stepSize = 0.01, minAmount = 0.01, minNotional = 5.0)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 100.0 }

        val ord1 = executor.placeMakerBuy(
            symbol = "SOL/USDT",
            bestBid = 100.00,
            bestAsk = 100.05,
            notionalUsdt = 8.0,
            rules = rules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = now,
            reason = "GHOST_FSM_TEST",
            latestPrices = prices,
        )
        assertNotNull(ord1)
        assertEquals(OrderLifecycleState.OPEN, executor.getActiveOrderForSymbolSide("SOL/USDT", OrderSide.BUY)!!.state)

        // Request cancel -> transitions to PENDING_CANCEL while async REST cancel is still in flight
        executor.cancelRestingOrder("SOL/USDT", "REQUOTE_TEST", isAdverse = false, nowMs = now + 100L)
        val pendingCancel = executor.getActiveOrderForSymbolSide("SOL/USDT", OrderSide.BUY)
        assertNotNull(pendingCancel)
        assertEquals(OrderLifecycleState.PENDING_CANCEL, pendingCancel!!.state)
        val nonce1 = pendingCancel.nonce

        // Attempt to place replacement order while old cancel is still pending -> MUST queue behind PENDING_CANCEL!
        val placeBeforeCancelAck = executor.placeMakerBuy(
            symbol = "SOL/USDT",
            bestBid = 100.01,
            bestAsk = 100.06,
            notionalUsdt = 8.0,
            rules = rules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = now + 150L,
            reason = "REPLACE_QUEUED",
            latestPrices = prices,
        )
        assertNull("Cannot open second live order before cancel settles", placeBeforeCancelAck)
        assertEquals(1, placeCalls)

        // Simulate cancel failure -> triggers queryOrderStatusAsync; exchange reveals CANCELED -> drains PendingReplaceIntent!
        assertNotNull(capturedCancelError)
        capturedCancelError!!.invoke()
        assertEquals(1, queryCalls)
        assertNotNull(capturedQueryResult)
        capturedQueryResult!!.invoke("CANCELED", 0.0, 100.00)

        val ord2 = executor.getActiveOrderForSymbolSide("SOL/USDT", OrderSide.BUY)
        assertNotNull("PendingReplaceIntent must drain immediately after cancel settles", ord2)
        assertTrue("Nonce must monotonically advance", ord2!!.nonce > nonce1)
        assertEquals(100.01, ord2.orderPrice, 1e-6)
        assertEquals(2, placeCalls)

        // Test 50% partial fill via private trade event + 4-bucket balance conservation
        val partialFill = executor.handlePrivateTrade(
            event = com.sovereign.protocol.execution.PrivateMyTradeEvent(
                orderId = ord2.exchangeOrderId,
                symbol = "SOL/USDT",
                side = OrderSide.BUY,
                price = 100.01,
                amount = 0.04,
                feeCost = 0.0,
                timestampMs = now + 300L,
            ),
            atr1m = 0.25,
            midPriceAtFill = 100.03,
        )
        assertNotNull(partialFill)
        assertFalse(partialFill!!.orderComplete)
        assertEquals(
            OrderLifecycleState.PARTIALLY_FILLED,
            executor.getActiveOrderForSymbolSide("SOL/USDT", OrderSide.BUY)!!.state,
        )
        val metrics = executor.getAccountMetrics(prices, now + 300L)
        assertTrue(metrics.accountingInvariantOk)
        assertTrue("Balance error ${metrics.balanceConservationErrorUsdt}", metrics.balanceConservationErrorUsdt < 0.001)

        // Live < minNotional SELL guard: tiny partial inventory ($4.00 < $5.00 minNotional) must NOT emit live SELL
        val blockedDustSell = executor.placeMakerSell(
            symbol = "SOL/USDT",
            bestBid = 100.05,
            bestAsk = 100.12,
            rules = rules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = now + 400L,
            reason = "DUST_SELL_GUARD",
            explicitOrderPrice = 100.10,
        )
        assertNull("Live SELL below $5 minNotional must be blocked cleanly", blockedDustSell)
        // Acknowledge remaining cancel cleanup callback unused reference warning suppression
        acceptCalls += 0
        if (capturedCancelSuccess != null) acceptCalls++
    }

    @Test
    fun pillar2_fastBrainActorSnapshotBudgetUnder300Us() {
        var fakeNow = 1_700_000_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { fakeNow })
        val frame =
            """{"stream":"btcusdt@bookTicker","data":{"u":101,"s":"BTCUSDT","b":"65001.00","B":"1.25","a":"65018.00","A":"0.95","E":1700000000000}}"""
                .toByteArray(Charsets.US_ASCII)

        for (i in 0 until 2_000) {
            fakeNow += 5L
            actor.processHotFrameSync(frame, frame.size, fakeNow)
        }

        // Populate 500 terminal orders in MakerExecutor to verify O(active) snapshot stays < 300 us
        val benchRules = SymbolRules("SOL/USDT", tickSize = 0.01, stepSize = 0.01, minAmount = 0.01, minNotional = 5.0)
        val benchPrices = DoubleArray(SovereignConfig.PAIR_COUNT) { 100.0 }
        for (k in 0 until 500) {
            fakeNow += 2L
            actor.makerExecutor.placeMakerBuy(
                symbol = "SOL/USDT",
                bestBid = 100.0,
                bestAsk = 100.05,
                notionalUsdt = 6.0,
                rules = benchRules,
                bookQtyAtOrderPrice = 10.0,
                nowMs = fakeNow,
                reason = "BENCH_HIST_$k",
                latestPrices = benchPrices,
            )
            actor.makerExecutor.cancelRestingOrder("SOL/USDT", "BENCH_CXL_$k", isAdverse = false, nowMs = fakeNow + 1L, forceImmediateLocal = true, isBenignRequote = true)
        }

        actor.stageProfiler.reset()
        for (i in 0 until 200) {
            fakeNow += 250L
            actor.publishSnapshotSync(fakeNow)
        }
        val snapMeanUs = actor.stageProfiler.getMeanUs(StageProfiler.STAGE_SNAPSHOT)
        assertTrue("STAGE_SNAPSHOT mean ${snapMeanUs}us exceeded 300us target", snapMeanUs < 300.0)
        actor.shutdown()
    }

    @Test
    fun pillar2_liveSellPendingCancelQueuesAndReplacesWithoutEscrowLeak() {
        var now = 2_000_000L
        var placeCalls = 0
        var cancelCalls = 0
        var capturedSellCancelAck: (() -> Unit)? = null

        val liveClient = object : LiveOrderClient {
            override fun createPostOnlyLimitOrderAsync(
                symbol: String,
                side: OrderSide,
                amount: Double,
                price: Double,
                clientOrderId: String,
                onAccepted: (String) -> Unit,
                onRejected: (String) -> Unit,
            ) {
                placeCalls++
                onAccepted("EX-SELL-$placeCalls")
            }

            override fun createCollarIocSellAsync(symbol: String, amount: Double, collarPrice: Double) {}

            override fun cancelOrderAsync(
                exchangeOrderIdOrClientId: String,
                symbol: String,
                onSuccess: () -> Unit,
                onError: () -> Unit,
            ) {
                cancelCalls++
                capturedSellCancelAck = onSuccess
            }
        }

        val executor = MakerExecutor(
            initialCapitalUsdt = 10.0,
            paperTrading = false,
            liveClient = liveClient,
            nowMsFn = { now },
        )
        val rules = SymbolRules("NEAR/USDT", tickSize = 0.001, stepSize = 0.01, minAmount = 0.01, minNotional = 5.0)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 3.22 }

        // Open position via live BUY fill
        val buy = executor.placeMakerBuy(
            symbol = "NEAR/USDT",
            bestBid = 3.220,
            bestAsk = 3.225,
            notionalUsdt = 6.44,
            rules = rules,
            bookQtyAtOrderPrice = 10.0,
            nowMs = now,
            reason = "LIVE_ENTRY",
            latestPrices = prices,
        )
        assertNotNull(buy)
        executor.handlePrivateTrade(
            event = com.sovereign.protocol.execution.PrivateMyTradeEvent(
                orderId = buy!!.exchangeOrderId,
                symbol = "NEAR/USDT",
                side = OrderSide.BUY,
                price = 3.220,
                amount = buy.amount,
                feeCost = 0.0,
                timestampMs = now + 50L,
            ),
            atr1m = 0.01,
            midPriceAtFill = 3.222,
        )

        // Place initial MAKER_SELL @ $3.224
        val sell1 = executor.placeMakerSell(
            symbol = "NEAR/USDT",
            bestBid = 3.218,
            bestAsk = 3.225,
            rules = rules,
            bookQtyAtOrderPrice = 10.0,
            nowMs = now + 100L,
            reason = "INITIAL_EXIT",
            explicitOrderPrice = 3.224,
        )
        assertNotNull(sell1)
        assertEquals(OrderLifecycleState.OPEN, executor.getActiveOrderForSymbolSide("NEAR/USDT", OrderSide.SELL)!!.state)

        // Initiate cancel -> enters PENDING_CANCEL
        executor.cancelRestingOrder("NEAR/USDT", "EXIT_RATCHET", isAdverse = false, nowMs = now + 4_000L, isBenignRequote = true)
        val pendingSell = executor.getActiveOrderForSymbolSide("NEAR/USDT", OrderSide.SELL)
        assertNotNull(pendingSell)
        assertEquals(OrderLifecycleState.PENDING_CANCEL, pendingSell!!.state)

        // Calling placeMakerSell while PENDING_CANCEL must return null and queue PendingReplaceIntent (NOT return pendingSell)
        val queued = executor.placeMakerSell(
            symbol = "NEAR/USDT",
            bestBid = 3.180,
            bestAsk = 3.182,
            rules = rules,
            bookQtyAtOrderPrice = 10.0,
            nowMs = now + 4_100L,
            reason = "STEP_DOWN_EXIT",
            explicitOrderPrice = 3.181,
        )
        assertNull("placeMakerSell during PENDING_CANCEL must queue PendingReplaceIntent and return null", queued)
        assertEquals(2, placeCalls)

        // Exchange confirms cancel -> queued replacement SELL MUST immediately place @ $3.181 and preserve conservation
        assertNotNull(capturedSellCancelAck)
        capturedSellCancelAck!!.invoke()
        val sell2 = executor.getActiveOrderForSymbolSide("NEAR/USDT", OrderSide.SELL)
        assertNotNull("PendingReplaceIntent SELL must immediately deploy upon cancel ACK", sell2)
        assertEquals(OrderLifecycleState.OPEN, sell2!!.state)
        assertEquals(3.181, sell2.orderPrice, 1e-6)
        assertEquals(3, placeCalls)
        assertEquals(1, cancelCalls)

        val metrics = executor.getAccountMetrics(prices, now + 4_200L)
        assertTrue(metrics.accountingInvariantOk)
        assertTrue("Conservation error ${metrics.balanceConservationErrorUsdt}", metrics.balanceConservationErrorUsdt < 0.001)
    }

    @Test
    fun pillar3_prioritySchedulerBackoffAndPrivateStreamParsing() {
        // 1. 3-tier priority ordering: P0 drains before P1 before P2, and P1 sheds cleanly on saturation
        val scheduler = RestPriorityScheduler(p0Cap = 4, p1Cap = 2, p2Cap = 4)
        val execOrder = mutableListOf<String>()
        var shedCount = 0

        assertTrue(scheduler.enqueue(RestPriority.P2_BACKGROUND, { execOrder.add("P2-1") }))
        assertTrue(scheduler.enqueue(RestPriority.P1_ORDER, { execOrder.add("P1-1") }))
        assertTrue(scheduler.enqueue(RestPriority.P1_ORDER, { execOrder.add("P1-2") }))
        assertFalse(scheduler.enqueue(RestPriority.P1_ORDER, { execOrder.add("P1-SHED") }) { shedCount++ })
        assertTrue(scheduler.enqueue(RestPriority.P0_CRITICAL, { execOrder.add("P0-1") }))

        assertEquals(1, shedCount)
        while (!scheduler.isEmpty()) {
            scheduler.pollNext()!!.invoke()
        }
        assertEquals(listOf("P0-1", "P1-1", "P1-2", "P2-1"), execOrder)

        // 2. HTTP 429 / 418 Retry-After & exponential backoff bounds
        val b429 = RestBackoffPolicy.computeBackoffMs(429, "3", attempt = 1, jitterSeedMs = 50L)
        assertEquals(3_000L, b429)
        val b418 = RestBackoffPolicy.computeBackoffMs(418, null, attempt = 0, jitterSeedMs = 10L)
        assertTrue("HTTP 418 must enforce >= 5000ms ban cooldown, was $b418", b418 >= 5_000L)

        // 3. Live Private User Data Stream JSON parsing & symbol normalization
        val capturedOrders = mutableListOf<String>()
        val capturedTrades = mutableListOf<String>()
        val sink = object : WsFeedSink {
            override fun onRawFeedBytes(bytes: ByteArray, length: Int, receivedAtMs: Long) {}
            override fun onRestBookTickers(
                bidPrices: DoubleArray,
                bidQtys: DoubleArray,
                askPrices: DoubleArray,
                askQtys: DoubleArray,
                validMask: Int,
                isBinance: Boolean,
                receivedAtMs: Long,
            ) {}
            override fun onMexcDepthResync(
                symbolIndex: Int,
                bidPrices: DoubleArray,
                bidQtys: DoubleArray,
                askPrices: DoubleArray,
                askQtys: DoubleArray,
                depthCount: Int,
                receivedAtMs: Long,
            ) {}
            override fun onCandleSeed(symbolIndex: Int, high: Double, low: Double, close: Double, tsMs: Long) {}
            override fun onSymbolRulesUpdated(symbolIndex: Int, rules: SymbolRules) {}
            override fun onFeedConnectionChanged(mexcConnected: Boolean, binanceConnected: Boolean, note: String?) {}
            override fun onLiveOrderAccepted(clientOrderId: String, exchangeOrderId: String, callback: (String) -> Unit) {}
            override fun onLiveOrderRejected(clientOrderId: String, errorMsg: String, callback: (String) -> Unit) {}
            override fun onLivePrivateOrder(
                orderId: String,
                symbol: String,
                side: OrderSide,
                status: String,
                price: Double,
                filled: Double,
                timestampMs: Long,
            ) {
                capturedOrders.add("$orderId|$symbol|$side|$status|$price|$filled")
            }

            override fun onLivePrivateTrade(
                orderId: String?,
                symbol: String,
                side: OrderSide,
                price: Double,
                amount: Double,
                feeCost: Double,
                timestampMs: Long,
            ) {
                capturedTrades.add("$orderId|$symbol|$side|$price|$amount|$feeCost")
            }
        }

        val hub = WsHub(sink, nowMsFn = { 5_000_000L })
        hub.handlePrivateStreamMessage(
            """{"c":"spot@private.orders.v3.api.pb","s":"SOLUSDT","d":{"i":"EX9988","c":"mk-1","S":1,"s":2,"p":"182.50","cv":"0.05","O":5000100}}""",
        )
        hub.handlePrivateStreamMessage(
            """{"c":"spot@private.deals.v3.api.pb","s":"SOLUSDT","d":{"i":"EX9988","S":1,"p":"182.50","v":"0.05","n":"0.0","t":5000110}}""",
        )

        assertEquals(listOf("EX9988|SOL/USDT|BUY|FILLED|182.5|0.05"), capturedOrders)
        assertEquals(listOf("EX9988|SOL/USDT|BUY|182.5|0.05|0.0"), capturedTrades)
        hub.shutdown()
    }

    @Test
    fun phase1_concurrencySafeCooldownAndActiveSymbolBitmask() {
        val now = 2_000_000_000L
        val executor = MakerExecutor(initialCapitalUsdt = 100.0)
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { now })
        val rules = SymbolRules(
            symbol = "SOL/USDT",
            tickSize = 0.01,
            stepSize = 0.01,
            minAmount = 0.01,
            minNotional = 5.0,
        )
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 100.0 }
        executor.placeMakerBuy(
            symbol = "SOL/USDT",
            bestBid = 100.00,
            bestAsk = 100.05,
            notionalUsdt = 10.0,
            rules = rules,
            bookQtyAtOrderPrice = 10.0,
            nowMs = now,
            quoteTtlMs = 5_000L,
            reason = "TEST_ENTRY",
            latestPrices = prices,
        )
        assertTrue((executor.activeOrderSymbolMask and (1 shl SovereignConfig.symbolIndexOf("SOLUSDT"))) != 0)
        assertTrue(actor.getActiveLiveSymbols().isEmpty())

        // Stress concurrent cooldown export + hydrate + active symbol queries across multiple threads
        val failed = AtomicBoolean(false)
        val latch = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        pool.execute {
            try {
                repeat(1_000) { i ->
                    executor.hydratePostExitCooldowns(
                        mapOf(
                            "SOL/USDT" to com.sovereign.protocol.execution.PostExitCooldownRecord(now + i, -0.001),
                            "BTC/USDT" to com.sovereign.protocol.execution.PostExitCooldownRecord(now + i, 0.002),
                        ),
                        nowMs = now + 10L,
                    )
                }
            } catch (_: Throwable) {
                failed.set(true)
            } finally {
                latch.countDown()
            }
        }
        pool.execute {
            try {
                repeat(1_000) {
                    val exported = executor.exportPostExitCooldowns(now + 10L)
                    assertTrue(exported.size <= SovereignConfig.PAIR_COUNT)
                    actor.getActiveLiveSymbols()
                }
            } catch (_: Throwable) {
                failed.set(true)
            } finally {
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertFalse("Concurrent cooldown/active-symbol access must never throw", failed.get())
        actor.shutdown()
    }

    @Test
    fun phase2_waitFreeDirectFramePoolRecyclingAndCleanShutdown() {
        val actor = FastBrainActor(rootDir = null, connectNetwork = true, nowMsFn = { System.currentTimeMillis() })
        val recycledCount = AtomicInteger(0)
        val payload = """{"stream":"btcusdt@bookTicker","data":{"u":1,"s":"BTCUSDT","b":"90000.0","B":"1.0","a":"90001.0","A":"1.0","E":1700000000000}}"""
            .toByteArray(Charsets.US_ASCII)
        val directBuf = ByteBuffer.allocateDirect(payload.size).apply {
            put(payload)
            flip()
        }

        // Send a burst > 128 ring capacity and verify every single frame recycles its pool index
        val totalFrames = 200
        for (i in 0 until totalFrames) {
            directBuf.rewind()
            actor.onRawDirectFrame(
                buf = directBuf,
                length = payload.size,
                poolIndex = i,
                receivedAtMs = 1_700_000_000_000L + i,
            ) { _ ->
                recycledCount.incrementAndGet()
            }
        }
        assertEquals(
            "Wait-free ring enqueue/drop must ALWAYS recycle direct buffer pool slot immediately",
            totalFrames,
            recycledCount.get(),
        )
        actor.shutdown()
    }

    @Test
    fun phase3_continuumFallingKnifeAndToxicityFloorVeto() {
        val out = MutableContinuumResult()
        // Reproduces Screenshot 2 AVAX/USDT adverse fill conditions: OFI=-0.07, Vel-Z=-0.80
        ContinuumConvictionEngine.computeInto(
            symbolIndex = SovereignConfig.symbolIndexOf("AVAXUSDT"),
            ofiEma = -0.07,
            ofiGate = 0.16,
            hawkesHRatio = 0.15,
            hawkesGate = 0.17,
            hawkesTotalIntensity = 0.77,
            hawkesBaselineTotal = 0.50,
            midPrice = 6.4685,
            microPrice = 6.4692,
            spread = 0.0010,
            tickSize = 0.0010,
            leadDeltaBps = 1.10,
            hasLeadDelta = true,
            binanceFresh = true,
            adverseCancelBps = 3.5,
            spoofScore = 0.05,
            liquidityVacuum = 0.20,
            hBuy = 0.12,
            hBuyCancelGate = 0.42,
            hBuyEntryGate = 0.35,
            squeezeIntensity = 0.10,
            sectorScore = 0.5,
            rankScore = 0.7,
            kalmanVelocityZ = -0.80,
            leaderSpillover = 0.2,
            uncertainty = 0.10,
            edgeScore = 0.2,
            compositeToxicity = 0.35,
            paperTrading = true,
            forceTradeMode = false,
            harvestModeActive = false,
            fairValueEdgeBps = 1.2,
            hasFairValueEdge = true,
            btcKalmanVelocityZ = 0.0,
            btcLeadDriftBps = 0.0,
            hasBtcLeadDrift = true,
            absorptionReboundOk = false,
            out = out,
        )
        assertFalse("Falling-knife AVAX setup (OFI=-0.07, Vel-Z=-0.80) must NOT pass nonContradicting", out.nonContradicting)
        assertFalse("Falling-knife AVAX setup must NOT be approved", out.approved)

        // Elevated toxicity >= 0.62 must fail toxicityGuardOk even when below legacy 0.70 threshold
        ContinuumConvictionEngine.computeInto(
            symbolIndex = SovereignConfig.symbolIndexOf("BNBUSDT"),
            ofiEma = 0.15,
            ofiGate = 0.16,
            hawkesHRatio = 0.20,
            hawkesGate = 0.17,
            hawkesTotalIntensity = 0.80,
            hawkesBaselineTotal = 0.50,
            midPrice = 564.565,
            microPrice = 564.569,
            spread = 0.02,
            tickSize = 0.01,
            leadDeltaBps = 1.0,
            hasLeadDelta = true,
            binanceFresh = true,
            adverseCancelBps = 3.5,
            spoofScore = 0.05,
            liquidityVacuum = 0.20,
            hBuy = 0.10,
            hBuyCancelGate = 0.42,
            hBuyEntryGate = 0.35,
            squeezeIntensity = 0.30,
            sectorScore = 0.8,
            rankScore = 0.8,
            kalmanVelocityZ = 0.40,
            leaderSpillover = 0.3,
            uncertainty = 0.10,
            edgeScore = 0.2,
            compositeToxicity = 0.65,
            paperTrading = true,
            forceTradeMode = false,
            harvestModeActive = false,
            fairValueEdgeBps = 1.5,
            hasFairValueEdge = true,
            btcKalmanVelocityZ = 0.1,
            btcLeadDriftBps = 0.5,
            hasBtcLeadDrift = true,
            absorptionReboundOk = false,
            out = out,
        )
        assertFalse("compositeToxicity=0.65 must trigger toxicityGuardOk=false", out.toxicityGuardOk)
        assertFalse("compositeToxicity=0.65 must NOT be approved", out.approved)
    }

    @Test
    fun pillar11_staleTickFilterAndCalibratedEntryGates() {
        // 1. ETH (sym=1) with 0.06 bps spread must pass asset-specific Tier-1 floor
        val dynOut = DoubleArray(SovereignConfig.PAIR_COUNT)
        val ethOk = SovereignTelemetryConfig.evaluateSpreadEntryGateForSymbol(
            symIdx = SovereignConfig.symbolIndexOf("ETHUSDT"),
            bestBid = 2000.00,
            bestAsk = 2000.012, // 0.06 bps
            tickSize = 0.01,
            vpin = 0.25f,
            flowEntropy = 0.95f,
            phiOu = 0.85f,
            dynamicMinSpreadBpsOut = dynOut,
        )
        assertTrue("ETH 0.06 bps spread must pass Tier-1 spread floor", ethOk)
        assertTrue(dynOut[SovereignConfig.symbolIndexOf("ETHUSDT")] < 0.06)

        // 2. NEAR/USDT calm RANGING lead drift -3.49 bps passes widened -4.00 bps floor
        val leadOut = DoubleArray(SovereignConfig.PAIR_COUNT)
        val nearOk = SovereignTelemetryConfig.isRangingLeadDriftPermitted(
            regime = EntryGateRegime.RANGING,
            leadDriftBps = -3.49f,
            vpin = 0.25f,
            ofiNorm = 0.02f,
            effectiveLeadFloorBpsOut = leadOut,
            symIdx = SovereignConfig.symbolIndexOf("NEARUSDT"),
        )
        assertTrue("Calm RANGING -3.49 bps must pass widened -4.00 bps floor", nearOk)
        assertEquals(-4.00, leadOut[SovereignConfig.symbolIndexOf("NEARUSDT")], 1e-3)

        // 3. Split Stale-Tick Gate (QUEUE=250ms, AGGRE=2500ms, RAW=1000ms) + RTT/2 clock-skew hardening + Tier-1 locked JSON REST
        assertEquals(0.0015f, SovereignTelemetryConfig.TIER1_SPREAD_FLOOR_BPS, 1e-6f)
        var fakeNowMs = 1_700_000_000_500L
        val dispatched = AtomicInteger(0)
        var lastRestMask = 0
        val hub = WsHub(
            sink = object : WsFeedSink {
                override fun onRawFeedBytes(bytes: ByteArray, length: Int, receivedAtMs: Long) {}
                override fun onRestBookTickers(
                    bidPrices: DoubleArray,
                    bidQtys: DoubleArray,
                    askPrices: DoubleArray,
                    askQtys: DoubleArray,
                    validMask: Int,
                    isBinance: Boolean,
                    receivedAtMs: Long,
                ) {
                    lastRestMask = validMask
                }
                override fun onMexcDepthResync(
                    symbolIndex: Int,
                    bidPrices: DoubleArray,
                    bidQtys: DoubleArray,
                    askPrices: DoubleArray,
                    askQtys: DoubleArray,
                    depthCount: Int,
                    receivedAtMs: Long,
                ) {}
                override fun onCandleSeed(symbolIndex: Int, high: Double, low: Double, close: Double, tsMs: Long) {}
                override fun onSymbolRulesUpdated(symbolIndex: Int, rules: SymbolRules) {}
                override fun onFeedConnectionChanged(mexcConnected: Boolean, binanceConnected: Boolean, note: String?) {}
                override fun onLiveOrderAccepted(clientOrderId: String, exchangeOrderId: String, callback: (String) -> Unit) {}
                override fun onLiveOrderRejected(clientOrderId: String, errorMsg: String, callback: (String) -> Unit) {}
                override fun onRawDirectFrame(
                    buf: ByteBuffer,
                    length: Int,
                    poolIndex: Int,
                    receivedAtMs: Long,
                    releaseFn: (Int) -> Unit,
                ) {
                    dispatched.incrementAndGet()
                    releaseFn(poolIndex)
                }
            },
            nowMsFn = { fakeNowMs },
        )

        // Calibrate MEXC server clock with RTT = 20ms -> baseline min-RTT floor = 10ms
        hub.applyTimeSyncSample(srvTime = 1_700_000_000_510L, t0 = 1_700_000_000_490L, t1 = 1_700_000_000_510L, isBinance = false)
        assertEquals(10L, hub.getBaselineMinRttFloorMs(isBinance = false))
        assertEquals(10L, hub.serverTimeOffsetMs)

        // (a) MEXC aggregated deals frame 250ms old passes FEED_AGE_MAX_MS_AGGRE (2500ms)
        val mexcDealFresh = """{"channel":"spot@public.deals.v3.api.pb@ETHUSDT","s":"ETHUSDT","t":1700000000260,"d":{"deals":[{"p":"2000.0","v":"0.1","S":1,"t":1700000000260}]}}""".toByteArray()
        val mexcDealFreshBuf = ByteBuffer.allocateDirect(mexcDealFresh.size).apply { put(mexcDealFresh); flip() }
        assertTrue(hub.evaluateAndDispatchFrame(mexcDealFreshBuf, mexcDealFresh.size, fakeNowMs, isBinance = false))
        assertEquals(1, dispatched.get())

        // (b) Binance @aggTrade 350ms old passes FEED_AGE_MAX_MS_AGGRE (2500ms)
        val bnAggFresh = """{"stream":"ethusdt@aggTrade","data":{"e":"aggTrade","E":1700000000150,"s":"ETHUSDT","p":"2000.0","q":"0.5","T":1700000000150,"m":false}}""".toByteArray()
        val bnAggFreshBuf = ByteBuffer.allocateDirect(bnAggFresh.size).apply { put(bnAggFresh); flip() }
        assertTrue(hub.evaluateAndDispatchFrame(bnAggFreshBuf, bnAggFresh.size, fakeNowMs, isBinance = true))
        assertEquals(2, dispatched.get())

        // (c) Negative/clock-skewed eventTs (-500ms ahead of device clock) clamps to min-RTT floor and MUST NOT drop
        val skewedPbDeal = """{"channel":"spot@public.deals.v3.api.pb@ETHUSDT","s":"ETHUSDT","t":1700000001000,"d":{"deals":[{"p":"2000.0","v":"0.2","S":2,"t":1700000001000}]}}""".toByteArray()
        val skewedBuf = ByteBuffer.allocateDirect(skewedPbDeal.size).apply { put(skewedPbDeal); flip() }
        assertTrue(hub.evaluateAndDispatchFrame(skewedBuf, skewedPbDeal.size, fakeNowMs, isBinance = false))
        assertEquals(3, dispatched.get())

        // (d) Genuine stale aggregated frame (> 2500ms) is dropped
        val staleMexcDeal = """{"channel":"spot@public.deals.v3.api.pb@ETHUSDT","s":"ETHUSDT","t":1699999997800,"d":{"deals":[{"p":"2000.0","v":"0.1","S":1,"t":1699999997800}]}}""".toByteArray()
        val staleMexcBuf = ByteBuffer.allocateDirect(staleMexcDeal.size).apply { put(staleMexcDeal); flip() }
        assertFalse(hub.evaluateAndDispatchFrame(staleMexcBuf, staleMexcDeal.size, fakeNowMs, isBinance = false))
        assertEquals(1L, hub.staleFeedTicksDropped.get())

        // (e) Raw bookTicker > 1000ms (FEED_AGE_MAX_MS_RAW) is dropped; 200ms passes
        val bnBook200Ms = """{"stream":"btcusdt@bookTicker","data":{"u":1,"s":"BTCUSDT","b":"65000.0","B":"1.0","a":"65000.1","A":"1.0","E":1700000000300}}""".toByteArray()
        val bnBook200Buf = ByteBuffer.allocateDirect(bnBook200Ms.size).apply { put(bnBook200Ms); flip() }
        assertTrue(hub.evaluateAndDispatchFrame(bnBook200Buf, bnBook200Ms.size, fakeNowMs, isBinance = true))
        assertEquals(4, dispatched.get())

        val bnBookStale = """{"stream":"btcusdt@bookTicker","data":{"u":2,"s":"BTCUSDT","b":"65000.0","B":"1.0","a":"65000.1","A":"1.0","E":1699999999300}}""".toByteArray()
        val bnBookStaleBuf = ByteBuffer.allocateDirect(bnBookStale.size).apply { put(bnBookStale); flip() }
        assertFalse(hub.evaluateAndDispatchFrame(bnBookStaleBuf, bnBookStale.size, fakeNowMs, isBinance = true))
        assertEquals(2L, hub.staleFeedTicksDropped.get())

        // (f) Internal Android thread queue delay > 250ms (QUEUE_AGE_MAX_MS) is dropped
        fakeNowMs += 280L
        assertFalse(hub.evaluateAndDispatchFrame(bnBook200Buf, bnBook200Ms.size, fakeNowMs - 280L, isBinance = true))
        assertEquals(3L, hub.staleFeedTicksDropped.get())

        // (g) emitBookTickerJsonArray allows Tier-1 (BTC/ETH) locked b == a, blocks Tier-2 b == a and crossed b > a
        lastRestMask = 0
        hub.emitBookTickerJsonArray(
            """[
                {"symbol":"BTCUSDT","bidPrice":"65000.00","bidQty":"1.0","askPrice":"65000.00","askQty":"1.0"},
                {"symbol":"ETHUSDT","bidPrice":"2000.00","bidQty":"1.0","askPrice":"2000.00","askQty":"1.0"},
                {"symbol":"AVAXUSDT","bidPrice":"20.00","bidQty":"1.0","askPrice":"20.00","askQty":"1.0"}
            ]""",
            isBinance = false,
        )
        assertTrue("BTC locked must pass", (lastRestMask and (1 shl SovereignConfig.BTC_INDEX)) != 0)
        assertTrue("ETH locked must pass", (lastRestMask and (1 shl SovereignConfig.ETH_INDEX)) != 0)
        assertEquals(0, lastRestMask and (1 shl SovereignConfig.symbolIndexOf("AVAXUSDT")))
    }

    @Test
    fun eliteInfrastructurePatch_cancelAllowlistAvalancheThresholdAndFormatters() {
        // 1. BUY_TTL_EXPIRED and UPWARD_RUNAWAY must NOT trigger cancel backoff in MakerExecutor
        var now = 3_000_000L
        val executor = MakerExecutor(initialCapitalUsdt = 50.0, paperTrading = true, nowMsFn = { now })
        val rules = SymbolRules("SOL/USDT", tickSize = 0.01, stepSize = 0.01, minAmount = 0.01, minNotional = 5.0)
        val prices = DoubleArray(SovereignConfig.PAIR_COUNT) { 100.0 }

        assertNotNull(executor.placeMakerBuy("SOL/USDT", 100.0, 100.05, 8.0, rules, 5.0, now, reason = "INIT", latestPrices = prices))
        executor.cancelRestingOrder("SOL/USDT", "BUY_TTL_EXPIRED", isAdverse = false, nowMs = now + 50L)
        assertNotNull(
            "BUY_TTL_EXPIRED must allow immediate re-quote without 3-6s backoff",
            executor.placeMakerBuy("SOL/USDT", 100.01, 100.06, 8.0, rules, 5.0, now + 60L, reason = "REQUOTE_1", latestPrices = prices),
        )

        executor.cancelRestingOrder("SOL/USDT", "UPWARD_RUNAWAY", isAdverse = false, nowMs = now + 100L)
        assertNotNull(
            "UPWARD_RUNAWAY must allow immediate re-quote without 3-6s backoff",
            executor.placeMakerBuy("SOL/USDT", 100.02, 100.07, 8.0, rules, 5.0, now + 110L, reason = "REQUOTE_2", latestPrices = prices),
        )

        // 2. NativeKernelBridge global AVALANCHE requires >= 50% of actively ticked pairs
        val bridge = com.sovereign.protocol.engine.NativeKernelBridge(initialCapitalUsdt = 50.0)
        val n = SovereignConfig.PAIR_COUNT
        val scalarOut = DoubleArray(16)
        val longOut = LongArray(12)
        val symD = DoubleArray(n * 30)
        val symI = IntArray(n * 10)
        // Mark 8 pairs actively ticked (book_valid=1, best_bid>0), with only 3 in AVALANCHE (< 50%)
        // plus 2 unticked/stale pairs also in AVALANCHE (must be ignored!)
        for (i in 0 until 8) {
            symI[i * 10 + 4] = 1
            symD[i * 30 + 10] = 100.0
            symI[i * 10 + 0] = if (i < 3) {
                com.sovereign.protocol.engine.NativeKernelBridge.REGIME_TOXIC_AVALANCHE
            } else {
                com.sovereign.protocol.engine.NativeKernelBridge.REGIME_BENIGN
            }
        }
        for (i in 8 until n) {
            symI[i * 10 + 4] = 0
            symD[i * 30 + 10] = 0.0
            symI[i * 10 + 0] = com.sovereign.protocol.engine.NativeKernelBridge.REGIME_TOXIC_AVALANCHE
        }
        val minoritySnap = bridge.buildShadowSnapshotFromFullBuffers(scalarOut, longOut, symD, symI)
        assertEquals(
            "3/8 active AVALANCHE must NOT escalate global header to AVALANCHE",
            com.sovereign.protocol.engine.NativeKernelBridge.REGIME_TRANSIENT_EXPLOIT,
            minoritySnap.regimeCode,
        )
        // Flip 4th active pair -> 4/8 = 50% -> triggers AVALANCHE
        symI[3 * 10 + 0] = com.sovereign.protocol.engine.NativeKernelBridge.REGIME_TOXIC_AVALANCHE
        val majoritySnap = bridge.buildShadowSnapshotFromFullBuffers(scalarOut, longOut, symD, symI)
        assertEquals(
            "4/8 (50%) active AVALANCHE must escalate to AVALANCHE",
            com.sovereign.protocol.engine.NativeKernelBridge.REGIME_TOXIC_AVALANCHE,
            majoritySnap.regimeCode,
        )
        bridge.close()

        // 3. Fixed-point formatters parity check
        assertEquals("$12.35", com.sovereign.protocol.ui.components.fmtUsdt(12.346, 2))
        assertEquals("+0.125 USDT", com.sovereign.protocol.ui.components.fmtSignedUsdt(0.125, 3))
        assertEquals("-0.125 USDT", com.sovereign.protocol.ui.components.fmtSignedUsdt(-0.125, 3))
        assertEquals("$0.1364", com.sovereign.protocol.ui.components.fmtPrice(0.13644))
        assertEquals("$67.270", com.sovereign.protocol.ui.components.fmtPrice(67.27))
        assertEquals("65.54", com.sovereign.protocol.ui.components.fmtNum(65.54, 2))
        assertEquals("+0.37", com.sovereign.protocol.ui.components.fmtNum(0.37, 2, signed = true))
        assertEquals("0.11%", com.sovereign.protocol.ui.components.fmtPct(0.11, 2))
        assertEquals("(+0.58%)", com.sovereign.protocol.ui.components.fmtParenPct(0.58, 2, signed = true))
        assertEquals("0.042", com.sovereign.protocol.ui.components.fmtSpreadBps(0.042))
        assertEquals("--:--:--", com.sovereign.protocol.ui.components.fmtTimeHms(0L))
    }
}
