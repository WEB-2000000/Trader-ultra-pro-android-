package com.sovereign.protocol.engine

import com.sovereign.protocol.ai.SlowSupervisor
import com.sovereign.protocol.ai.SupervisorPairStat
import com.sovereign.protocol.ai.SupervisorTelemetrySummary
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.AsciiByteScanner
import com.sovereign.protocol.core.ExecutionLogRingBuffer
import com.sovereign.protocol.core.ExecutionLogUiEntry
import com.sovereign.protocol.core.MathUtils.EPS
import com.sovereign.protocol.core.MathUtils.clip
import com.sovereign.protocol.core.StageProfiler
import com.sovereign.protocol.core.StageStatsSnapshot
import com.sovereign.protocol.execution.CancelTriggerType
import com.sovereign.protocol.execution.ExecutedOrderType
import com.sovereign.protocol.execution.ExecutedTradeEvent
import com.sovereign.protocol.execution.ExitAction
import com.sovereign.protocol.execution.ExitPositionState
import com.sovereign.protocol.execution.HotAccountScalars
import com.sovereign.protocol.execution.MakerConstants
import com.sovereign.protocol.execution.MakerExecutor
import com.sovereign.protocol.execution.OrderLifecycleState
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.SpoofProofConstants
import com.sovereign.protocol.execution.SpoofProofExit
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.feeds.WsFeedSink
import com.sovereign.protocol.feeds.WsHub
import com.sovereign.protocol.quant.AdaptiveParamBank
import com.sovereign.protocol.quant.Bar1mIndicatorBank
import com.sovereign.protocol.quant.BivariateHawkesBank
import com.sovereign.protocol.quant.ContinuumConvictionEngine
import com.sovereign.protocol.quant.KalmanBasisBank
import com.sovereign.protocol.quant.KalmanVelocityBank
import com.sovereign.protocol.quant.MacroRegimeState
import com.sovereign.protocol.quant.MutableContinuumResult
import com.sovereign.protocol.quant.OfiAndSpoofBank
import com.sovereign.protocol.quant.SectorRotationEngine
import com.sovereign.protocol.quant.StoikovMicroPriceBank
import com.sovereign.protocol.quant.SupervisorRegime
import com.sovereign.protocol.ai.BayesianMath
import com.sovereign.protocol.execution.QueueEstimatorMath
import com.sovereign.protocol.execution.SymbolAggressorFlowBank
import com.sovereign.protocol.risk.ClosedTradeMetric
import com.sovereign.protocol.risk.KellyConstants
import com.sovereign.protocol.risk.KellyHarness
import com.sovereign.protocol.risk.KellyMath
import com.sovereign.protocol.risk.LiveReadinessMonitor
import com.sovereign.protocol.risk.MutableDualHorizonControlResult
import com.sovereign.protocol.risk.MutableDynamicSlotPlan
import com.sovereign.protocol.risk.MutableFoldedSlotsResult
import com.sovereign.protocol.risk.MutableProfitLockStateHolder
import com.sovereign.protocol.storage.ActiveWaveMetaBundle
import com.sovereign.protocol.storage.PersistedEngineBrainBundle
import com.sovereign.protocol.storage.SessionRatchetBundle
import com.sovereign.protocol.storage.SovereignStateStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Sovereign Protocol — Single-Writer Sub-8µs Zero-Allocation Quant Hot-Path Actor.
 *
 * 1:1 port of src/engine/fast-brain.ts uniting:
 * - Zero-allocation AsciiByteScanner + Flat Primitive Arrays (N=10 pairs)
 * - Invariants 1..5 (Halal 1x Spot, 0% LIMIT_MAKER / CB-only COLLAR_IOC, Reprice=0 bestBid,
 *   4-Bucket Balance Conservation, < 8us/tick StageProfiler & 256-slot ExecutionLogRingBuffer)
 * - Android Translation Guards #1..#6 (Dynamic precision, Dual-socket lead + CROSSED_BOOK_SHIELD,
 *   Calm Queue Persistence, Rate-Limited REST, 250ms Coalesced UI projection, Atomic off-thread IO).
 */
class FastBrainActor(
    rootDir: File? = null,
    private val connectNetwork: Boolean = true,
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
) : WsFeedSink {

    companion object {
        private const val N = SovereignConfig.PAIR_COUNT
        private const val MAX_DEPTH = 20
        private const val RLS_DIM = 6
    }

    private val stateStore = SovereignStateStore(rootDir)
    private val actorExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SovereignHotActor").apply { priority = Thread.MAX_PRIORITY; isDaemon = true }
    }

    // Core Quant & Microstructure Banks (Flat primitive arrays)
    private val scanner = AsciiByteScanner()
    val stageProfiler = StageProfiler()
    val executionRing = ExecutionLogRingBuffer()

    val stoikovBank = StoikovMicroPriceBank(N)
    val ofiBank = OfiAndSpoofBank(N)
    val hawkesBank = BivariateHawkesBank(N)
    val kalmanBank = KalmanVelocityBank(N * 2) // 0..9 MEXC, 10..19 Binance Lead
    val basisBank = KalmanBasisBank(N)
    val barBank = Bar1mIndicatorBank(N)
    val adaptiveBank = AdaptiveParamBank(N)
    val sectorEngine = SectorRotationEngine(N, SovereignConfig.BTC_INDEX)
    val aggressorBank = SymbolAggressorFlowBank(N)
    val slowSupervisor = SlowSupervisor()
    val kellyHarness = KellyHarness()
    val readinessMonitor = LiveReadinessMonitor()

    // Per-pair flat primitive state
    private val symbolRules = Array(N) { idx -> SymbolRules.defaultForIndex(idx) }
    private val bestBidPrice = DoubleArray(N)
    private val bestBidQty = DoubleArray(N)
    private val bestAskPrice = DoubleArray(N)
    private val bestAskQty = DoubleArray(N)
    private val bid2Price = DoubleArray(N)
    private val bid2Qty = DoubleArray(N)
    private val ask2Price = DoubleArray(N)
    private val ask2Qty = DoubleArray(N)

    private val depthBidPrices = DoubleArray(N * MAX_DEPTH)
    private val depthBidQtys = DoubleArray(N * MAX_DEPTH)
    private val depthAskPrices = DoubleArray(N * MAX_DEPTH)
    private val depthAskQtys = DoubleArray(N * MAX_DEPTH)
    private val depthCounts = IntArray(N)

    private val sliceBidPrices = DoubleArray(MAX_DEPTH)
    private val sliceBidQtys = DoubleArray(MAX_DEPTH)
    private val sliceAskPrices = DoubleArray(MAX_DEPTH)
    private val sliceAskQtys = DoubleArray(MAX_DEPTH)

    val latestMidPrices = DoubleArray(N)
    private val mexcBookValid = BooleanArray(N)
    private val mexcBookTsMs = LongArray(N)
    private val binanceBookValid = BooleanArray(N)
    private val binanceBookTsMs = LongArray(N)
    private val binanceBestBid = DoubleArray(N)
    private val binanceBestAsk = DoubleArray(N)
    private val binanceMicroPrice = DoubleArray(N)
    private val fairExitPrice = DoubleArray(N)

    private val slowRefDepthNotional = DoubleArray(N)
    private val lastLiquidityVacuum = DoubleArray(N)
    private val lastOrderflowEntropy = DoubleArray(N) { 1.0 }
    private val prevLiquidityVacuum = DoubleArray(N)
    private val prevRiskOffActive = BooleanArray(N)
    private val lastSellFlushMs = LongArray(N)
    private val lastOfiDelta = DoubleArray(N)
    private val prevOfiEma = DoubleArray(N)

    private val lastContinuumScore = DoubleArray(N)
    private val lastContinuumThreshold = DoubleArray(N) { 0.26 }
    private val lastVelocityScore = DoubleArray(N)
    private val lastSqueezeActive = BooleanArray(N)
    private val lastSqueezeIntensity = DoubleArray(N)
    private val benignRequoteCountOnSignal = IntArray(N)
    private val lastBenignRequoteMs = LongArray(N)
    private val pairOrderCount = IntArray(N)
    private val pairAdverseCancelCount = IntArray(N)

    private val staleReason = Array<String?>(N) { "WARMUP" }
    private val lastRejectReason = Array<String?>(N) { null }
    private val lastRejectCode = IntArray(N)
    private val lastRejectVal1 = DoubleArray(N)
    private val lastRejectVal2 = DoubleArray(N)

    private val REJECT_NONE = 0
    private val REJECT_OPERATOR_HALT = 1
    private val REJECT_CIRCUIT_BREAKER = 2
    private val REJECT_GENESIS_WARMUP = 3
    private val REJECT_GLOBAL_STOP_SHIELD = 4
    private val REJECT_SUPERVISOR_TOXIC = 5
    private val REJECT_COOLDOWN = 6
    private val REJECT_SPREAD_TIGHT = 7
    private val REJECT_PAIR_QUARANTINED = 8
    private val REJECT_SECTOR_FILTER = 9
    private val REJECT_TOXIC_VETO = 10
    private val REJECT_BTC_SHIELD = 11
    private val REJECT_FLOW_CONTRADICTION = 12
    private val REJECT_DIRECTION_ALIGN = 13
    private val REJECT_SCORE_LOW = 14
    private val REJECT_CORR_BLOCK = 15
    private val REJECT_QUEUE_GATE = 16
    private val REJECT_TOPUP_NOT_NEEDED = 17
    private val REJECT_KELLY_SIZING = 18
    private val REJECT_ESCROW_GUARD = 19

    // Pre-allocated scratch buffers (zero allocation on hot ticks)
    private val continuumScratch = MutableContinuumResult()
    private val dualControlScratch = MutableDualHorizonControlResult()
    private val foldedSlotsScratch = MutableFoldedSlotsResult()
    private val dynamicSlotPlanScratch = MutableDynamicSlotPlan()
    private val accountScalarsScratch = HotAccountScalars()
    private val profitLockScratch = MutableProfitLockStateHolder()
    private val hasOpenPosScratch = BooleanArray(N)
    private val entryContexts = DoubleArray(N * RLS_DIM)
    private val entryCtxSlice = DoubleArray(RLS_DIM)
    private val hasEntryContext = BooleanArray(N)
    private val lastResolvedMarkout5sBps = DoubleArray(N)
    private val stageStatsScratch = Array(StageProfiler.STAGE_COUNT) { s ->
        StageStatsSnapshot(
            stageName = StageProfiler.STAGE_NAMES[s],
            count = 0L,
            meanUs = 0.0,
            p50Us = 0.0,
            p99Us = 0.0,
            maxUs = 0.0,
            budgetUs = if (s == StageProfiler.STAGE_SNAPSHOT) {
                SovereignConfig.SNAPSHOT_BUDGET_US.toDouble()
            } else {
                SovereignConfig.HOT_PATH_TARGET_US
            },
        )
    }

    // Engine lifecycle & control scalars
    private var apiCredentials: ApiCredentialsConfig = stateStore.loadApiConfig()
    val makerExecutor: MakerExecutor = MakerExecutor(
        initialCapitalUsdt = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
        paperTrading = apiCredentials.paperTrading,
        onPersist = { portfolio -> stateStore.savePortfolio(portfolio) },
    )

    private var wsHub: WsHub? = if (connectNetwork) WsHub(this, nowMsFn) else null
    @Volatile private var running: Boolean = false
    private var startedAtMs: Long = nowMsFn()
    private var hotTickCount: Long = 0L
    private var halted: Boolean = false
    private var forceTradeMode: Boolean = false
    private var mexcConnected: Boolean = false
    private var binanceConnected: Boolean = false
    private var ewmaFeedJitterMs: Double = 0.0
    private var crossedShieldCount: Int = 0
    private var brainPersisted: Boolean = false

    // Session & Wave Telemetry
    private var ewmaRealizedEdgeBps: Double = 0.0
    private var sessionStartEquityUsdt: Double = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT
    private var sessionRealizedPeakPnlUsdt: Double = 0.0
    private var sessionHwmEpochDay: Long = nowMsFn() / 86_400_000L
    private var sessionHwmDayUtc: String = currentUtcDayString(nowMsFn())
    private var harvestModeActive: Boolean = false
    private var sessionTradesCount: Int = 0
    private var waveWins: Int = 0
    private var waveLosses: Int = 0
    private var pyramidsCount: Int = 0
    private var maxWaveCapturePct: Double = 0.0
    private var lastClosedSymbol: String? = null
    private var lastClosedAtMs: Long = 0L
    private var lastRotationTag: String? = null
    private var lastReadinessCheckMs: Long = 0L
    private var lastSupervisorEvalMs: Long = 0L

    // UI projection state & coalescing flags
    private var snapshotDirty: Boolean = true
    private var lastSnapshotPublishMs: Long = 0L
    private val recentEvents = ArrayDeque<String>(24)
    private val cachedRecentExecutions = ArrayList<ExecutionLogUiEntry>(40)
    private var executionCacheDirty: Boolean = true

    private val _snapshotFlow = MutableStateFlow(EngineSnapshot.initial())
    val snapshotFlow: StateFlow<EngineSnapshot> = _snapshotFlow.asStateFlow()

    init {
        wsHub?.let { hub ->
            hub.updateCredentials(apiCredentials)
            makerExecutor.configureLiveClient(hub.liveOrderClient, apiCredentials.paperTrading)
        }
        hydratePersistedStateSync()
        publishSnapshot(nowMsFn())
    }

    private fun hydratePersistedStateSync() {
        val now = nowMsFn()
        stateStore.loadPortfolio()?.let { p ->
            makerExecutor.hydrateFromPersisted(p, now)
            if (makerExecutor.wasLegacy100Migrated()) {
                addEvent("Migrated legacy $100 paper account to $10.00 Halal Spot capital")
            }
        }
        val bundle = stateStore.loadBrainBundle()
        if (bundle != null) {
            if (bundle.ewmaRealizedEdgeBps.isFinite()) {
                ewmaRealizedEdgeBps = bundle.ewmaRealizedEdgeBps
            }
            val brainOk = slowSupervisor.hydrateState(bundle.bayesianBrain)
            val readyOk = readinessMonitor.hydrateState(bundle.readiness)
            makerExecutor.hydrateProfitLockState(bundle.profitLock)
            makerExecutor.hydratePostExitCooldowns(bundle.postExitCooldowns, now)
            val today = currentUtcDayString(now)
            if (bundle.sessionRatchet.sessionHwmDayUtc == today) {
                sessionStartEquityUsdt = bundle.sessionRatchet.sessionStartEquityUsdt
                sessionRealizedPeakPnlUsdt = bundle.sessionRatchet.sessionRealizedPeakPnlUsdt
                sessionHwmDayUtc = today
                sessionHwmEpochDay = now / 86_400_000L
                harvestModeActive = bundle.sessionRatchet.harvestModeActive
                sessionTradesCount = bundle.sessionRatchet.sessionTradesCount
            }
            waveWins = bundle.activeWaveMeta.waveWins
            waveLosses = bundle.activeWaveMeta.waveLosses
            pyramidsCount = bundle.activeWaveMeta.pyramidsCount
            lastClosedSymbol = bundle.activeWaveMeta.lastClosedSymbol
            lastClosedAtMs = bundle.activeWaveMeta.lastClosedAtMs
            lastRotationTag = bundle.activeWaveMeta.lastRotationTag
            brainPersisted = brainOk || readyOk
            if (brainOk) {
                addEvent("Hydrated Bayesian HMM+RLS Brain (${slowSupervisor.getDiagnostics().rlsUpdatesCount} updates)")
            }
        }
        stateStore.ndjsonLog?.loadRecentSync(30)?.let { loaded ->
            cachedRecentExecutions.clear()
            cachedRecentExecutions.addAll(loaded)
        }
    }

    fun start() {
        if (running) return
        running = true
        startedAtMs = nowMsFn()
        wsHub?.start()
        // Coalesced 250ms UI projection & periodic SlowSupervisor / Markout loop
        actorExecutor.scheduleAtFixedRate({
            if (!running) return@scheduleAtFixedRate
            val now = nowMsFn()
            try {
                maybeRunPeriodicBackgroundChecks(now)
                if (snapshotDirty && now - lastSnapshotPublishMs >= SovereignConfig.SNAPSHOT_PUBLISH_INTERVAL_MS ||
                    now - lastSnapshotPublishMs >= SovereignConfig.SNAPSHOT_IDLE_REFRESH_MS
                ) {
                    publishSnapshot(now)
                }
            } catch (_: Exception) {
            }
        }, 250L, 250L, TimeUnit.MILLISECONDS)
        addEvent("Sovereign Hot Actor started (${if (apiCredentials.paperTrading) "PAPER" else "LIVE"} 1x Spot)")
        snapshotDirty = true
    }

    fun stop() {
        running = false
        wsHub?.stop()
        actorExecutor.execute {
            val now = nowMsFn()
            saveBrainBundleSync(now, immediate = true)
            stateStore.flushAll()
            publishSnapshot(now)
        }
    }

    fun shutdown() {
        running = false
        wsHub?.shutdown()
        try {
            saveBrainBundleSync(nowMsFn(), immediate = true)
            stateStore.close()
        } catch (_: Exception) {
        }
        actorExecutor.shutdown()
    }

    // ==================== Operator Actions (Thread-Safe Actor Dispatch) ====================

    fun setHalted(halt: Boolean) {
        actorExecutor.execute {
            val now = nowMsFn()
            halted = halt
            if (halt) {
                makerExecutor.cancelAllRestingOrders("OPERATOR_HALT", now)
                addEvent("Operator HALT activated — resting bids cancelled")
            } else {
                addEvent("Operator RESUME activated")
            }
            snapshotDirty = true
            publishSnapshot(now)
        }
    }

    fun setForceTradeMode(enabled: Boolean) {
        actorExecutor.execute {
            if (!apiCredentials.paperTrading && enabled) {
                addEvent("Force Trade Mode locked in LIVE mode")
                snapshotDirty = true
                publishSnapshot(nowMsFn())
                return@execute
            }
            forceTradeMode = enabled
            addEvent("Paper Force Trade Mode: ${if (enabled) "ON" else "OFF"}")
            snapshotDirty = true
            publishSnapshot(nowMsFn())
        }
    }

    fun recalibrateBrain() {
        actorExecutor.execute {
            val now = nowMsFn()
            slowSupervisor.reset()
            brainPersisted = false
            saveBrainBundleSync(now, immediate = true)
            addEvent("Bayesian HMM + 6D RLS Brain recalibrated to baseline prior")
            snapshotDirty = true
            publishSnapshot(now)
        }
    }

    fun clearAllQuarantines() {
        actorExecutor.execute {
            sectorEngine.clearAllQuarantines()
            addEvent("All pair toxicity quarantines cleared")
            snapshotDirty = true
            publishSnapshot(nowMsFn())
        }
    }

    fun resetCapital(capitalUsdt: Double = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT) {
        actorExecutor.execute {
            val now = nowMsFn()
            makerExecutor.resetToDefaultCapital(capitalUsdt, now)
            readinessMonitor.reset()
            executionRing.clear()
            cachedRecentExecutions.clear()
            stateStore.ndjsonLog?.clearSync()
            sessionStartEquityUsdt = capitalUsdt
            sessionRealizedPeakPnlUsdt = 0.0
            sessionHwmEpochDay = now / 86_400_000L
            sessionHwmDayUtc = currentUtcDayString(now)
            harvestModeActive = false
            sessionTradesCount = 0
            waveWins = 0
            waveLosses = 0
            pyramidsCount = 0
            maxWaveCapturePct = 0.0
            ewmaRealizedEdgeBps = 0.0
            hasEntryContext.fill(false)
            saveBrainBundleSync(now, immediate = true)
            addEvent(String.format(Locale.US, "Account reset to $%.2f Spot USDT", capitalUsdt))
            snapshotDirty = true
            publishSnapshot(now)
        }
    }

    fun resetCircuitBreaker() {
        actorExecutor.execute {
            val now = nowMsFn()
            makerExecutor.resetCircuitBreaker(latestMidPrices, now)
            addEvent("3.00% Circuit Breaker reset by operator")
            snapshotDirty = true
            publishSnapshot(now)
        }
    }

    fun emergencyFlatten() {
        actorExecutor.execute {
            val now = nowMsFn()
            makerExecutor.cancelAllRestingOrders("EMERGENCY_FLATTEN", now)
            val positions = makerExecutor.getPositions()
            for (pos in positions) {
                val idx = SovereignConfig.symbolIndexOf(pos.symbol)
                val bid = if (idx >= 0 && bestBidPrice[idx] > 0.0) bestBidPrice[idx] else pos.avgEntryPrice
                val ev = if (idx >= 0 && depthCounts[idx] > 0) {
                    copyDepthSlice(idx)
                    makerExecutor.executeCollarLimitSell(
                        symbol = pos.symbol,
                        bidPrices = sliceBidPrices,
                        bidQtys = sliceBidQtys,
                        depthCount = depthCounts[idx],
                        collarPrice = bid * 0.995,
                        spoofScore = ofiBank.spoofScore[idx],
                        l2WallDwellMs = ofiBank.l2WallDwellMs[idx],
                        timestampMs = now,
                        reason = "OPERATOR_EMERGENCY_FLATTEN",
                    )
                } else {
                    makerExecutor.executeEmergencyTakerSell(pos.symbol, bid, now, "OPERATOR_EMERGENCY_FLATTEN")
                }
                if (ev != null && idx >= 0) handleExecutedTradeEvent(ev, idx, now)
            }
            addEvent("Emergency Flatten executed across ${positions.size} open spot position(s)")
            snapshotDirty = true
            publishSnapshot(now)
        }
    }

    fun applyApiCredentials(config: ApiCredentialsConfig) {
        actorExecutor.execute {
            val now = nowMsFn()
            val cleaned = config.copy(
                apiKey = config.apiKey.trim(),
                apiSecret = config.apiSecret.trim(),
            )
            val effectivePaper = if (!cleaned.hasCredentials) true else cleaned.paperTrading
            val finalCfg = cleaned.copy(paperTrading = effectivePaper)
            apiCredentials = finalCfg
            stateStore.saveApiConfig(finalCfg)
            if (!finalCfg.paperTrading) {
                forceTradeMode = false
            }
            makerExecutor.cancelAllRestingOrders("MODE_SWITCH", now)
            wsHub?.updateCredentials(finalCfg)
            makerExecutor.configureLiveClient(wsHub?.liveOrderClient, finalCfg.paperTrading)
            addEvent(
                if (finalCfg.paperTrading) "Switched to PAPER mode ($10.00 simulation)"
                else "Activated LIVE MEXC Spot v3 mode (1x Spot Only)"
            )
            snapshotDirty = true
            publishSnapshot(now)
        }
    }

    // ==================== WsFeedSink Implementation ====================

    override fun onRawFeedBytes(bytes: ByteArray, length: Int, receivedAtMs: Long) {
        if (connectNetwork) {
            actorExecutor.execute {
                processHotFrameSync(bytes, length, receivedAtMs)
            }
        } else {
            processHotFrameSync(bytes, length, receivedAtMs)
        }
    }

    override fun onRestBookTickers(
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        askPrices: DoubleArray,
        askQtys: DoubleArray,
        validMask: Int,
        isBinance: Boolean,
        receivedAtMs: Long,
    ) {
        val exec = {
            val tStartNs = System.nanoTime()
            for (i in 0 until N) {
                if ((validMask and (1 shl i)) == 0) continue
                val bp = bidPrices[i]
                val bq = bidQtys[i]
                val ap = askPrices[i]
                val aq = askQtys[i]
                if (bp <= 0.0 || ap <= 0.0 || bp >= ap) continue
                if (isBinance) {
                    // Only hydrate Binance REST lead if WS hasn't pushed in the last 900ms
                    if (!binanceBookValid[i] || receivedAtMs - binanceBookTsMs[i] >= 900L) {
                        handleBinanceBookTickerHot(i, bp, bq, ap, aq, receivedAtMs, tStartNs, tStartNs)
                    }
                } else {
                    // Only hydrate MEXC REST book if WS hasn't pushed in the last 1,000ms
                    if (!mexcBookValid[i] || receivedAtMs - mexcBookTsMs[i] >= 1_000L) {
                        hotTickCount++
                        handleMexcBookTickerHot(i, bp, bq, ap, aq, receivedAtMs, tStartNs, tStartNs)
                    }
                }
            }
            snapshotDirty = true
        }
        if (connectNetwork) {
            actorExecutor.execute(exec)
        } else {
            exec()
        }
    }

    override fun onMexcDepthResync(
        symbolIndex: Int,
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        askPrices: DoubleArray,
        askQtys: DoubleArray,
        depthCount: Int,
        receivedAtMs: Long,
    ) {
        actorExecutor.execute {
            applyDepthResyncSync(symbolIndex, bidPrices, bidQtys, askPrices, askQtys, depthCount, receivedAtMs)
        }
    }

    override fun onCandleSeed(symbolIndex: Int, high: Double, low: Double, close: Double, tsMs: Long) {
        actorExecutor.execute {
            barBank.seedCandle(symbolIndex, high, low, close, tsMs)
        }
    }

    override fun onSymbolRulesUpdated(symbolIndex: Int, rules: SymbolRules) {
        actorExecutor.execute {
            if (symbolIndex in 0 until N) {
                symbolRules[symbolIndex] = rules
                snapshotDirty = true
            }
        }
    }

    override fun onFeedConnectionChanged(mexcConnected: Boolean, binanceConnected: Boolean, note: String?) {
        actorExecutor.execute {
            this.mexcConnected = mexcConnected
            this.binanceConnected = binanceConnected
            if (!note.isNullOrBlank()) addEvent(note)
            snapshotDirty = true
        }
    }

    override fun onLiveOrderAccepted(clientOrderId: String, exchangeOrderId: String, callback: (String) -> Unit) {
        actorExecutor.execute {
            callback(exchangeOrderId)
            snapshotDirty = true
        }
    }

    override fun onLiveOrderRejected(clientOrderId: String, errorMsg: String, callback: (String) -> Unit) {
        actorExecutor.execute {
            callback(errorMsg)
            addEvent("Live Order Rejected ($clientOrderId): $errorMsg")
            snapshotDirty = true
        }
    }

    // ==================== Zero-Allocation Hot Frame Entry Point ====================

    /**
     * Pure single-writer hot tick handler callable directly in JVM deterministic microbenchmarks
     * to verify sub-8 us (< 0.008 ms/tick) zero-allocation execution.
     */
    fun processHotFrameSync(bytes: ByteArray, length: Int = bytes.size, receivedAtMs: Long = nowMsFn()) {
        val tStartNs = System.nanoTime()
        val msgType = scanner.scanFrame(bytes, length, receivedAtMs)
        val tParseNs = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_FEED_PARSE, tParseNs - tStartNs)

        val idx = scanner.symbolIndex
        if (msgType == AsciiByteScanner.MSG_UNKNOWN || idx !in 0 until N) {
            stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tParseNs - tStartNs)
            return
        }

        hotTickCount++
        val eventTs = scanner.eventTimestampMs
        if (eventTs > 0L && receivedAtMs >= eventTs) {
            val jitter = (receivedAtMs - eventTs).toDouble().coerceAtMost(3_000.0)
            ewmaFeedJitterMs = if (ewmaFeedJitterMs <= 0.0) jitter else 0.05 * jitter + 0.95 * ewmaFeedJitterMs
        }

        when (msgType) {
            AsciiByteScanner.MSG_BINANCE_BOOK_TICKER -> {
                handleBinanceBookTickerHot(idx, scanner.bidPrice, scanner.bidQty, scanner.askPrice, scanner.askQty, receivedAtMs, tStartNs, tParseNs)
            }
            AsciiByteScanner.MSG_BINANCE_AGG_TRADE -> {
                binanceBookTsMs[idx] = receivedAtMs
                stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, System.nanoTime() - tStartNs)
            }
            AsciiByteScanner.MSG_MEXC_BOOK_TICKER -> {
                handleMexcBookTickerHot(idx, scanner.bidPrice, scanner.bidQty, scanner.askPrice, scanner.askQty, receivedAtMs, tStartNs, tParseNs)
            }
            AsciiByteScanner.MSG_MEXC_DEAL -> {
                val count = scanner.dealCount
                if (count <= 1) {
                    handleMexcDealHot(idx, scanner.tradePrice, scanner.tradeQty, scanner.tradeIsBuyAggressor, receivedAtMs, tStartNs, tParseNs)
                } else {
                    for (k in 0 until count) {
                        handleMexcDealHot(idx, scanner.dealPrices[k], scanner.dealQtys[k], scanner.dealIsBuy[k], receivedAtMs, tStartNs, tParseNs)
                    }
                }
            }
        }
        snapshotDirty = true
    }

    fun applyDepthResyncSync(
        idx: Int,
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        askPrices: DoubleArray,
        askQtys: DoubleArray,
        depthCount: Int,
        receivedAtMs: Long,
    ) {
        if (idx !in 0 until N || depthCount <= 0) return
        if (!bidPrices[0].isFinite() || !askPrices[0].isFinite() || bidPrices[0] <= 0.0 || askPrices[0] <= 0.0 || bidPrices[0] >= askPrices[0]) return
        val base = idx * MAX_DEPTH
        val n = min(MAX_DEPTH, depthCount)
        for (i in 0 until n) {
            depthBidPrices[base + i] = bidPrices[i]
            depthBidQtys[base + i] = bidQtys[i]
            depthAskPrices[base + i] = askPrices[i]
            depthAskQtys[base + i] = askQtys[i]
        }
        depthCounts[idx] = n
        val b1P = bidPrices[0]
        val b1Q = bidQtys[0]
        val a1P = askPrices[0]
        val a1Q = askQtys[0]
        val b2P = if (n > 1) bidPrices[1] else 0.0
        val b2Q = if (n > 1) bidQtys[1] else 0.0
        val a2P = if (n > 1) askPrices[1] else 0.0
        val a2Q = if (n > 1) askQtys[1] else 0.0
        bestBidPrice[idx] = b1P
        bestBidQty[idx] = b1Q
        bestAskPrice[idx] = a1P
        bestAskQty[idx] = a1Q
        bid2Price[idx] = b2P
        bid2Qty[idx] = b2Q
        ask2Price[idx] = a2P
        ask2Qty[idx] = a2Q
        mexcBookValid[idx] = true
        mexcBookTsMs[idx] = receivedAtMs
        staleReason[idx] = null

        stoikovBank.update(idx, b1P, b1Q, b2P, b2Q, a1P, a1Q, a2P, a2Q)
        val mid = stoikovBank.midPrice[idx]
        val micro = stoikovBank.microPrice[idx]
        latestMidPrices[idx] = mid
        kalmanBank.update(idx, micro, receivedAtMs)
        barBank.onTick(idx, mid, receivedAtMs)
        val top3Notional = (b1Q + b2Q) * b1P + (a1Q + a2Q) * a1P
        if (slowRefDepthNotional[idx] <= 0.0) slowRefDepthNotional[idx] = top3Notional
        val curSpreadBps = if (mid > 0.0) (stoikovBank.spread[idx] / mid) * 1e4 else 0.0
        adaptiveBank.update(
            idx = idx,
            midPrice = mid,
            spreadBps = curSpreadBps,
            kalmanInnovation = kalmanBank.lastInnovation[idx],
            kalmanVelocityZ = kalmanBank.getVelocityZScore(idx),
            normalizedOfi = ofiBank.normalizedOfi[idx],
            hawkesTotalIntensity = hawkesBank.getTotalIntensity(idx, receivedAtMs),
            hawkesBaselineTotal = hawkesBank.baselineTotal,
            ofiEma = ofiBank.ofiEma[idx],
            hawkesHRatio = hawkesBank.getHRatio(idx, receivedAtMs),
            leadDeltaBps = 0.0,
            hasLeadDelta = false,
            pAdv = sectorEngine.computeAdverseProb(idx),
            ewmaFeedJitterMs = ewmaFeedJitterMs,
            closedTradesCount = makerExecutor.getTradeCount(),
            supervisor = slowSupervisor.getAdaptiveParams(),
        )
        snapshotDirty = true
    }

    private fun handleBinanceBookTickerHot(
        idx: Int,
        bPrice: Double,
        bQty: Double,
        aPrice: Double,
        aQty: Double,
        nowMs: Long,
        tStartNs: Long,
        tParseNs: Long,
    ) {
        if (bPrice <= 0.0 || aPrice <= 0.0 || bPrice >= aPrice) {
            binanceBookValid[idx] = false
            stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, System.nanoTime() - tStartNs)
            return
        }
        binanceBestBid[idx] = bPrice
        binanceBestAsk[idx] = aPrice
        val totalQ = bQty + aQty
        val micro = if (totalQ > EPS) (aPrice * bQty + bPrice * aQty) / totalQ else 0.5 * (bPrice + aPrice)
        binanceMicroPrice[idx] = micro
        binanceBookValid[idx] = true
        binanceBookTsMs[idx] = nowMs

        val leadSlot = N + idx
        kalmanBank.update(leadSlot, micro, nowMs)
        if (mexcBookValid[idx] && kalmanBank.updatesCount[idx] > 0) {
            basisBank.update(idx, kalmanBank.logPrice[leadSlot], kalmanBank.logPrice[idx])
        }

        val tMicroEnd = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_MICROSTRUCTURE, tMicroEnd - tParseNs)
        stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tMicroEnd - tStartNs)
    }

    private fun handleMexcBookTickerHot(
        idx: Int,
        bPrice: Double,
        bQty: Double,
        aPrice: Double,
        aQty: Double,
        nowMs: Long,
        tStartNs: Long,
        tParseNs: Long,
    ) {
        val sym = SovereignConfig.TRADING_PAIRS[idx]
        // Android Translation Guard #2: CROSSED_BOOK_SHIELD
        if (!bPrice.isFinite() || !aPrice.isFinite() || bPrice <= 0.0 || aPrice <= 0.0 || bPrice >= aPrice) {
            mexcBookValid[idx] = false
            staleReason[idx] = "CROSSED_BOOK_SHIELD"
            crossedShieldCount++
            makerExecutor.cancelRestingOrder(sym, "CROSSED_BOOK_SHIELD", isAdverse = false, nowMs = nowMs)
            wsHub?.triggerDepthResync(idx)
            stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, System.nanoTime() - tStartNs)
            return
        }

        bestBidPrice[idx] = bPrice
        bestBidQty[idx] = bQty
        bestAskPrice[idx] = aPrice
        bestAskQty[idx] = aQty

        val base = idx * MAX_DEPTH
        depthBidPrices[base] = bPrice
        depthBidQtys[base] = bQty
        depthAskPrices[base] = aPrice
        depthAskQtys[base] = aQty
        if (depthCounts[idx] <= 0) depthCounts[idx] = 1
        mexcBookValid[idx] = true
        mexcBookTsMs[idx] = nowMs
        staleReason[idx] = null

        val rules = symbolRules[idx]
        val dCount = depthCounts[idx]
        val b2P = if (dCount > 1 && depthBidPrices[base + 1] < bPrice) depthBidPrices[base + 1] else 0.0
        val b2Q = if (b2P > 0.0) depthBidQtys[base + 1] else 0.0
        val a2P = if (dCount > 1 && depthAskPrices[base + 1] > aPrice) depthAskPrices[base + 1] else 0.0
        val a2Q = if (a2P > 0.0) depthAskQtys[base + 1] else 0.0
        bid2Price[idx] = b2P
        bid2Qty[idx] = b2Q
        ask2Price[idx] = a2P
        ask2Qty[idx] = a2Q

        // STAGE 1: Microstructure
        stoikovBank.update(idx, bPrice, bQty, b2P, b2Q, aPrice, aQty, a2P, a2Q)
        val mid = stoikovBank.midPrice[idx]
        val micro = stoikovBank.microPrice[idx]
        latestMidPrices[idx] = mid

        ofiBank.update(
            idx = idx,
            bid1Price = bPrice,
            bid1Qty = bQty,
            bid2Price = b2P,
            bid2Qty = b2Q,
            ask1Price = aPrice,
            ask1Qty = aQty,
            ask2Price = a2P,
            ask2Qty = a2Q,
            nowMs = nowMs,
            w2Bid = stoikovBank.w2Bid[idx],
            w2Ask = stoikovBank.w2Ask[idx],
        )

        kalmanBank.update(idx, micro, nowMs)
        barBank.onTick(idx, mid, nowMs)

        val binanceFresh = isBinanceFresh(idx, nowMs)
        val leadSlot = N + idx
        if (binanceFresh && kalmanBank.updatesCount[leadSlot] > 0) {
            basisBank.update(idx, kalmanBank.logPrice[leadSlot], kalmanBank.logPrice[idx])
        } else {
            basisBank.decayTowardZero(idx)
        }

        val fairPx = SpoofProofExit.computeSpoofProofFairPrice(
            binanceActive = binanceFresh,
            binanceKalmanLogPrice = kalmanBank.logPrice[leadSlot],
            basisDelta = basisBank.getBasisDelta(idx),
            mexcKalmanLogPrice = kalmanBank.logPrice[idx],
            mexcMicroPrice = micro,
        )
        fairExitPrice[idx] = fairPx

        val lamB = hawkesBank.getLambdaBuy(idx, nowMs)
        val lamS = hawkesBank.getLambdaSell(idx, nowMs)
        lastOrderflowEntropy[idx] = BayesianMath.computeOrderflowEntropy(lamB, lamS)
        val top3Notional = (bQty + b2Q) * bPrice + (aQty + a2Q) * aPrice
        val prevRef = slowRefDepthNotional[idx]
        val nextRef = if (prevRef <= 0.0) top3Notional else 0.02 * top3Notional + 0.98 * prevRef
        slowRefDepthNotional[idx] = nextRef
        prevLiquidityVacuum[idx] = lastLiquidityVacuum[idx]
        lastLiquidityVacuum[idx] = BayesianMath.computeLiquidityVacuum(top3Notional, nextRef)

        val curOfiEma = ofiBank.ofiEma[idx]
        lastOfiDelta[idx] = curOfiEma - prevOfiEma[idx]
        prevOfiEma[idx] = curOfiEma

        val spreadBps = if (mid > 0.0) (stoikovBank.spread[idx] / mid) * 1e4 else 0.0
        val hasLead = binanceFresh && binanceMicroPrice[idx] > 0.0
        val leadDeltaBps = if (hasLead) {
            (ln(binanceMicroPrice[idx]) - basisBank.getBasisDelta(idx) - ln(micro)) * 1e4
        } else 0.0
        val hRatio = hawkesBank.getHRatio(idx, nowMs)
        val hawkesTotal = lamB + lamS

        adaptiveBank.update(
            idx = idx,
            midPrice = mid,
            spreadBps = spreadBps,
            kalmanInnovation = kalmanBank.lastInnovation[idx],
            kalmanVelocityZ = kalmanBank.getVelocityZScore(idx),
            normalizedOfi = ofiBank.normalizedOfi[idx],
            hawkesTotalIntensity = hawkesTotal,
            hawkesBaselineTotal = hawkesBank.baselineTotal,
            ofiEma = curOfiEma,
            hawkesHRatio = hRatio,
            leadDeltaBps = leadDeltaBps,
            hasLeadDelta = hasLead,
            pAdv = sectorEngine.computeAdverseProb(idx),
            ewmaFeedJitterMs = ewmaFeedJitterMs,
            closedTradesCount = makerExecutor.getTradeCount(),
            supervisor = slowSupervisor.getAdaptiveParams(),
        )
        barBank.evaluateInto(idx, mid, adaptiveBank.rhoSigma[idx])
        lastSqueezeIntensity[idx] = barBank.squeezeIntensity[idx]

        // Notify MakerExecutor queue tracker with L1/depth slice (zero allocation)
        copyDepthSlice(idx)
        makerExecutor.onBookUpdate(
            symbol = sym,
            bidPrices = sliceBidPrices,
            bidQtys = sliceBidQtys,
            askPrices = sliceAskPrices,
            askQtys = sliceAskQtys,
            depthCount = dCount,
            rules = rules,
            timestampMs = nowMs,
            quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
        )

        val tMicroNs = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_MICROSTRUCTURE, tMicroNs - tParseNs)

        // STAGE 2: Sector Rotation
        sectorEngine.onMidPrice(idx, mid, nowMs, curOfiEma)
        sectorEngine.maybeRecompute(nowMs)
        sectorEngine.checkCalmMarketRecovery(idx, adaptiveBank.rhoSigma[idx], ofiBank.spoofScore[idx], curOfiEma, nowMs)
        val riskOffNow = sectorEngine.riskOffActive
        if (riskOffNow && !prevRiskOffActive[idx]) {
            lastSellFlushMs[idx] = nowMs
        }
        prevRiskOffActive[idx] = riskOffNow

        val tSectorNs = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_SECTOR_ROTATION, tSectorNs - tMicroNs)

        runDecisionAndExecutionHot(idx, nowMs, tStartNs, tSectorNs, isBookTick = true)
    }

    private fun handleMexcDealHot(
        idx: Int,
        price: Double,
        qty: Double,
        isBuyAggressor: Boolean,
        nowMs: Long,
        tStartNs: Long,
        tParseNs: Long,
    ) {
        val sym = SovereignConfig.TRADING_PAIRS[idx]
        val rules = symbolRules[idx]
        barBank.onTick(idx, price, nowMs)
        ofiBank.onTrade(idx, isBuyAggressor, price, qty, nowMs)
        hawkesBank.onTrade(idx, isBuyAggressor, price * qty, nowMs)
        aggressorBank.onTrade(idx, isBuyAggressor, qty, nowMs)
        sectorEngine.onTrade(idx, isBuyAggressor, price, qty, nowMs)
        if (!isBuyAggressor && qty * price >= 50.0) {
            lastSellFlushMs[idx] = nowMs
        }

        val mid = if (latestMidPrices[idx] > 0.0) latestMidPrices[idx] else price
        val fill = makerExecutor.onMexcTradePrint(
            symbol = sym,
            tradePrice = price,
            tradeAmount = qty,
            isBuyAggressor = isBuyAggressor,
            timestampMs = nowMs,
            rules = rules,
            atr1m = barBank.getAtr1m(idx),
            midPriceAtFill = mid,
            quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
        )
        if (fill != null) {
            handleExecutedTradeEvent(fill, idx, nowMs)
        }

        val tMicroNs = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_MICROSTRUCTURE, tMicroNs - tParseNs)
        if (mexcBookValid[idx]) {
            runDecisionAndExecutionHot(idx, nowMs, tStartNs, tMicroNs, isBookTick = false)
        } else {
            stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tMicroNs - tStartNs)
        }
    }

    private fun runDecisionAndExecutionHot(
        idx: Int,
        nowMs: Long,
        tStartNs: Long,
        tPrevNs: Long,
        isBookTick: Boolean,
    ) {
        val sym = SovereignConfig.TRADING_PAIRS[idx]
        val rules = symbolRules[idx]
        val mid = latestMidPrices[idx]
        val bPrice = bestBidPrice[idx]
        val aPrice = bestAskPrice[idx]

        // STAGE 6 (Pre-check): Risk, Kelly & 3.00% Circuit Breaker
        val tRiskStart = System.nanoTime()
        makerExecutor.applyLossStreakDecay(nowMs)
        val diag = slowSupervisor.getDiagnostics()
        val supParams = slowSupervisor.getAdaptiveParams()
        val pl = profitLockScratch
        makerExecutor.getProfitLockStateInto(pl)
        makerExecutor.getHotAccountScalars(
            latestPrices = latestMidPrices,
            out = accountScalarsScratch,
            minNotionalUsdt = rules.minNotional,
            nowMs = nowMs,
        )

        val closedTrades = makerExecutor.getClosedTrades()
        val dual = KellyMath.computeDualHorizonControlInto(
            equityUsdt = accountScalarsScratch.totalEquityUsdt,
            peakEquityUsdt = accountScalarsScratch.peakEquityUsdt,
            lockedProfitFloorUsdt = pl.lockedProfitFloorUsdt,
            consecutiveLossStreak = pl.consecutiveLossStreak,
            uncertainty = diag.uncertainty,
            edgeScore = diag.edgeScore,
            maxDrawdownRatio = KellyConstants.MAX_DRAWDOWN_RATIO,
            closedTrades = closedTrades,
            out = dualControlScratch,
        )

        val slotPlan = KellyMath.computeDynamicSlotPlanInto(
            equityUsdt = accountScalarsScratch.totalEquityUsdt,
            minNotionalUsdt = rules.minNotional,
            bTrend = diag.beliefs.trending,
            bToxic = diag.beliefs.toxicHalt,
            uncertainty = diag.uncertainty,
            edgeScore = diag.edgeScore,
            marketBreadth = sectorEngine.marketBreadth,
            out = dynamicSlotPlanScratch,
        )

        val atrVal = barBank.getAtr1m(idx)
        val rawAtrSl = if (atrVal != null && atrVal > 0.0 && mid > 0.0) 0.85 * (atrVal / mid) else 0.0024
        val slPct = clip(rawAtrSl, 0.0020, 0.0028)
        val openSlRisk = makerExecutor.getOpenSlRiskUsdt(latestMidPrices)
        val foldedSlots = KellyMath.foldMaxSlotsByRiskBudgetInto(
            equityUsdt = accountScalarsScratch.totalEquityUsdt,
            minNotionalUsdt = rules.minNotional,
            slPct = slPct,
            baseMaxSlots = if (harvestModeActive) 1 else slotPlan.maxSlots,
            openPositionsCount = accountScalarsScratch.openPositionsCount,
            activeCushionUsdt = dual.activeCushionUsdt,
            openSlRiskUsdt = openSlRisk,
            out = foldedSlotsScratch,
        )
        val effectiveMaxSlots = if (harvestModeActive) 1 else foldedSlots.maxSlots
        accountScalarsScratch.maxSlots = min(3, max(1, effectiveMaxSlots))

        // Update daily session harvest ratchet
        updateSessionHarvestRatchet(accountScalarsScratch.totalEquityUsdt, nowMs)

        // Check 3.00% Circuit Breaker (COLLAR_IOC strictly allowed only here!)
        if (!makerExecutor.isCircuitBreakerTriggered() &&
            kellyHarness.isDrawdownBreached(accountScalarsScratch.totalEquityUsdt, accountScalarsScratch.peakEquityUsdt)
        ) {
            val cbEvents = makerExecutor.triggerCircuitBreaker(
                latestPrices = latestMidPrices,
                nowMs = nowMs,
                reason = String.format(Locale.US, "DD_CIRCUIT_BREAKER_%.2f%%", accountScalarsScratch.drawdownPct),
            )
            for (ev in cbEvents) {
                val eIdx = SovereignConfig.symbolIndexOf(ev.symbol)
                if (eIdx >= 0) handleExecutedTradeEvent(ev, eIdx, nowMs)
            }
            addEvent(String.format(Locale.US, "CIRCUIT BREAKER TRIGGERED: DD=%.2f%%", accountScalarsScratch.drawdownPct))
        }
        val tRiskEnd = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_RISK_KELLY, tRiskEnd - tRiskStart)

        // STAGE 5: Exit Control (Active Spot Inventory)
        val pos = makerExecutor.getPosition(sym)
        if (pos != null) {
            evaluatePositionExitHot(idx, sym, pos, rules, bPrice, aPrice, mid, nowMs)
        }
        val tExitEnd = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_EXIT_CONTROL, tExitEnd - tRiskEnd)

        // STAGE 3: Continuum Conviction Signal
        val binanceFresh = isBinanceFresh(idx, nowMs)
        val micro = stoikovBank.microPrice[idx]
        val hasLead = binanceFresh && binanceMicroPrice[idx] > 0.0
        val leadDeltaBps = if (hasLead) {
            (ln(binanceMicroPrice[idx]) - basisBank.getBasisDelta(idx) - ln(micro)) * 1e4
        } else 0.0
        val fairPx = fairExitPrice[idx]
        val fairValueEdgeBps = if (fairPx > 0.0 && bPrice > 0.0) ((fairPx - bPrice) / bPrice) * 1e4 else 0.0
        val rankInt = sectorEngine.sectorRank[idx]
        val activeCnt = max(1, sectorEngine.activePairsCount)
        val rankScore = if (rankInt > 0) 1.0 - (rankInt - 1).toDouble() / activeCnt.toDouble() else 0.0
        val btcVelZ = kalmanBank.getVelocityZScore(SovereignConfig.BTC_INDEX)
        val hasBtcDrift = isBinanceFresh(SovereignConfig.BTC_INDEX, nowMs) &&
            binanceMicroPrice[SovereignConfig.BTC_INDEX] > 0.0 &&
            stoikovBank.microPrice[SovereignConfig.BTC_INDEX] > 0.0
        val btcDriftBps = if (hasBtcDrift) {
            (ln(binanceMicroPrice[SovereignConfig.BTC_INDEX]) -
                basisBank.getBasisDelta(SovereignConfig.BTC_INDEX) -
                ln(stoikovBank.microPrice[SovereignConfig.BTC_INDEX])) * 1e4
        } else 0.0
        val absorptionRebound = (nowMs - lastSellFlushMs[idx] <= 12_000L) &&
            ofiBank.ofiEma[idx] >= 0.14 &&
            lastOfiDelta[idx] > 0.0

        val sig = ContinuumConvictionEngine.computeInto(
            symbolIndex = idx,
            ofiEma = ofiBank.ofiEma[idx],
            ofiGate = adaptiveBank.ofiGate[idx],
            hawkesHRatio = hawkesBank.getHRatio(idx, nowMs),
            hawkesGate = adaptiveBank.hawkesGate[idx],
            microPrice = micro,
            midPrice = mid,
            spread = stoikovBank.spread[idx],
            tickSize = rules.tickSize,
            kalmanVelocityZ = kalmanBank.getVelocityZScore(idx),
            sectorScore = sectorEngine.sectorScore[idx],
            rankScore = rankScore,
            leaderSpillover = sectorEngine.getLeaderSpilloverBoost(idx),
            hawkesTotalIntensity = hawkesBank.getTotalIntensity(idx, nowMs),
            hawkesBaselineTotal = hawkesBank.baselineTotal,
            binanceFresh = binanceFresh,
            leadDeltaBps = leadDeltaBps,
            hasLeadDelta = hasLead,
            fairValueEdgeBps = fairValueEdgeBps,
            hasFairValueEdge = fairPx > 0.0,
            compositeToxicity = diag.compositeToxicity,
            adverseCancelBps = adaptiveBank.adverseCancelBps[idx],
            spoofScore = ofiBank.spoofScore[idx],
            liquidityVacuum = lastLiquidityVacuum[idx],
            hBuy = adaptiveBank.hBuy[idx],
            hBuyEntryGate = adaptiveBank.hBuyEntryGate[idx],
            hBuyCancelGate = adaptiveBank.hBuyCancelGate[idx],
            squeezeIntensity = lastSqueezeIntensity[idx],
            uncertainty = diag.uncertainty,
            edgeScore = diag.edgeScore,
            paperTrading = apiCredentials.paperTrading,
            forceTradeMode = forceTradeMode,
            harvestModeActive = harvestModeActive,
            btcKalmanVelocityZ = btcVelZ,
            btcLeadDriftBps = btcDriftBps,
            hasBtcLeadDrift = hasBtcDrift,
            absorptionReboundOk = absorptionRebound,
            out = continuumScratch,
        )
        lastContinuumScore[idx] = sig.score
        lastContinuumThreshold[idx] = sig.threshold
        lastSqueezeActive[idx] = sig.squeezeActive
        lastVelocityScore[idx] = clip(
            sig.score + 0.12 * clip(kalmanBank.getVelocityZScore(idx) / 2.5, 0.0, 1.0) +
                0.08 * sectorEngine.getLeaderSpilloverBoost(idx),
            0.0,
            1.5,
        )

        val tSigEnd = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_CONTINUUM_SIGNAL, tSigEnd - tExitEnd)

        // STAGE 4: Maker Execution (Cancel/Manage Resting BUY or Enter New Spot Position)
        if (isBookTick) {
            manageMakerExecutionHot(
                idx = idx,
                sym = sym,
                rules = rules,
                bPrice = bPrice,
                bQty = bestBidQty[idx],
                aPrice = aPrice,
                mid = mid,
                micro = micro,
                sig = sig,
                slPct = slPct,
                effectiveMaxSlots = effectiveMaxSlots,
                exposureCapRatio = slotPlan.exposureCapRatio,
                convictionFactor = slotPlan.convictionFactor,
                supParams = supParams,
                hasLead = hasLead,
                leadDeltaBps = leadDeltaBps,
                nowMs = nowMs,
            )
        }

        val tExecEnd = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_MAKER_EXECUTION, tExecEnd - tSigEnd)
        stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tExecEnd - tStartNs)
    }

    private fun evaluatePositionExitHot(
        idx: Int,
        sym: String,
        pos: ExitPositionState,
        rules: SymbolRules,
        bPrice: Double,
        aPrice: Double,
        mid: Double,
        nowMs: Long,
    ) {
        val diag = slowSupervisor.getDiagnostics()
        val supParams = slowSupervisor.getAdaptiveParams()
        val myVelScore = lastVelocityScore[idx]
        var bestCompScore = 0.0
        for (j in 0 until N) {
            if (j != idx && mexcBookValid[j] && lastVelocityScore[j] > bestCompScore) {
                bestCompScore = lastVelocityScore[j]
            }
        }
        val competingDominant = bestCompScore > myVelScore + 0.25 && bestCompScore >= 1.0
        val scoreGap = max(0.0, bestCompScore - myVelScore)

        val eval = SpoofProofExit.evaluateSpoofProofStop(
            position = pos,
            fairPrice = fairExitPrice[idx],
            atr1m = barBank.getAtr1m(idx),
            atrTrailMult = supParams.atrTrailMult,
            hRatio = hawkesBank.getHRatio(idx, nowMs),
            nowMs = nowMs,
            circuitBreakerTriggered = makerExecutor.isCircuitBreakerTriggered(),
            ofiEma = ofiBank.ofiEma[idx],
            microPrice = stoikovBank.microPrice[idx],
            midPrice = mid,
            spreadRatio = stoikovBank.spreadRatio[idx],
            trendElasticity = barBank.trendElasticity[idx],
            tickSize = rules.tickSize,
            regime = supParams.regime,
            bTrend = diag.beliefs.trending,
            competingLeaderDominant = competingDominant,
            bestCompetingVelocityScore = bestCompScore,
            scoreGapToLeader = scoreGap,
            minNotionalUsdt = rules.minNotional,
        )
        makerExecutor.updatePosition(eval.updatedPosition)

        if (eval.action == ExitAction.STAGE_2_COLLAR_IOC) {
            copyDepthSlice(idx)
            val dCount = depthCounts[idx]
            val vwap = SpoofProofExit.computeEffectiveBidVwap(
                bidPrices = sliceBidPrices,
                bidQtys = sliceBidQtys,
                depthCount = dCount,
                exitQty = eval.updatedPosition.quantity,
                spoofScore = ofiBank.spoofScore[idx],
                l2WallDwellMs = ofiBank.l2WallDwellMs[idx],
            )
            val collarPrice = SpoofProofExit.computeExitCollarPrice(vwap.vwapPrice, fairExitPrice[idx], barBank.getAtr1m(idx))
            val ev = makerExecutor.executeCollarLimitSell(
                symbol = sym,
                bidPrices = sliceBidPrices,
                bidQtys = sliceBidQtys,
                depthCount = dCount,
                collarPrice = collarPrice,
                spoofScore = ofiBank.spoofScore[idx],
                l2WallDwellMs = ofiBank.l2WallDwellMs[idx],
                timestampMs = nowMs,
                reason = eval.reason ?: "CIRCUIT_BREAKER_COLLAR_EXIT",
            )
            if (ev != null) handleExecutedTradeEvent(ev, idx, nowMs)
            return
        }

        val activeSell = makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.SELL)
        if (eval.action == ExitAction.STAGE_1_MAKER_ESCAPE) {
            val elapsedMs = eval.updatedPosition.exitStageStartedAtMs?.let { max(0L, nowMs - it) } ?: 0L
            if (activeSell == null) {
                val sold = makerExecutor.placeMakerSell(
                    symbol = sym,
                    bestBid = bPrice,
                    bestAsk = aPrice,
                    rules = rules,
                    bookQtyAtOrderPrice = bestAskQty[idx],
                    nowMs = nowMs,
                    reason = eval.reason ?: "STAGE_1_MAKER_ESCAPE",
                    microPrice = stoikovBank.microPrice[idx],
                    quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
                    exitUrgency = eval.exitUrgency,
                    exitStageElapsedMs = elapsedMs,
                    breakevenLocked = eval.updatedPosition.breakevenLocked,
                    minLockRatio = eval.updatedPosition.waveHighProfitFloorRatio,
                )
                if (sold != null) {
                    val actCode = if ((eval.reason ?: "").contains("DWARF_PARTIAL_FAST_RECYCLE")) {
                        ExecutionLogRingBuffer.ACTION_DWARF_RECYCLE
                    } else {
                        ExecutionLogRingBuffer.ACTION_EXIT_REQUOTE
                    }
                    recordHotAndNdjson(nowMs, idx, ExecutionLogRingBuffer.SIDE_SELL, ExecutionLogRingBuffer.ORDER_LIMIT_MAKER, actCode, sold.orderPrice, sold.amount)
                }
            } else {
                val req = com.sovereign.protocol.execution.MakerPricing.evaluateMakerSellRequote(
                    order = activeSell,
                    bestBid = bPrice,
                    bestAsk = aPrice,
                    fairPrice = fairExitPrice[idx],
                    tickSize = rules.tickSize,
                    exitUrgency = eval.exitUrgency,
                    exitStageElapsedMs = elapsedMs,
                    avgEntryPrice = eval.updatedPosition.avgEntryPrice,
                    breakevenLocked = eval.updatedPosition.breakevenLocked,
                    minLockRatio = eval.updatedPosition.waveHighProfitFloorRatio,
                )
                if (req.shouldRequote) {
                    makerExecutor.cancelRestingOrder(sym, req.reason ?: "EXIT_REQUOTE", false, nowMs, isBenignRequote = true)
                    val replaced = makerExecutor.placeMakerSell(
                        symbol = sym,
                        bestBid = bPrice,
                        bestAsk = aPrice,
                        rules = rules,
                        bookQtyAtOrderPrice = bestAskQty[idx],
                        nowMs = nowMs,
                        reason = eval.reason ?: "STAGE_1_MAKER_ESCAPE",
                        explicitOrderPrice = req.newSellPrice,
                        microPrice = stoikovBank.microPrice[idx],
                        quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
                        exitUrgency = eval.exitUrgency,
                        exitStageElapsedMs = elapsedMs,
                        breakevenLocked = eval.updatedPosition.breakevenLocked,
                        minLockRatio = eval.updatedPosition.waveHighProfitFloorRatio,
                    )
                    if (replaced != null) {
                        recordHotAndNdjson(nowMs, idx, ExecutionLogRingBuffer.SIDE_SELL, ExecutionLogRingBuffer.ORDER_LIMIT_MAKER, ExecutionLogRingBuffer.ACTION_EXIT_REQUOTE, replaced.orderPrice, replaced.amount)
                    }
                }
            }
        }
    }

    private fun manageMakerExecutionHot(
        idx: Int,
        sym: String,
        rules: SymbolRules,
        bPrice: Double,
        bQty: Double,
        aPrice: Double,
        mid: Double,
        micro: Double,
        sig: MutableContinuumResult,
        slPct: Double,
        effectiveMaxSlots: Int,
        exposureCapRatio: Double,
        convictionFactor: Double,
        supParams: com.sovereign.protocol.quant.SupervisorParams,
        hasLead: Boolean,
        leadDeltaBps: Double,
        nowMs: Long,
    ) {
        val activeBuy = makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY)
        if (activeBuy != null && activeBuy.state != OrderLifecycleState.PENDING_CANCEL) {
            val bookQtyAtOrder = if (abs(activeBuy.orderPrice - bPrice) <= rules.tickSize * 0.25) bQty else 0.0
            val cancelDec = com.sovereign.protocol.execution.MakerPricing.evaluateAdverseSelectionCancel(
                order = activeBuy,
                nowMs = nowMs,
                bestBid = bPrice,
                bestAsk = aPrice,
                bookQtyAtOrderPrice = bookQtyAtOrder,
                mexcMicroPrice = micro,
                binanceAvailable = hasLead,
                binanceMicroPrice = if (hasLead) binanceMicroPrice[idx] else null,
                hRatio = hawkesBank.getHRatio(idx, nowMs),
                ofiEma = ofiBank.ofiEma[idx],
                adverseCancelBps = adaptiveBank.adverseCancelBps[idx],
                quoteTtlMs = activeBuy.quoteTtlMs,
                tickSize = rules.tickSize,
                basisDelta = basisBank.getBasisDelta(idx),
                sigmaFastBps = adaptiveBank.sigmaFastBps[idx],
                ewmaFeedJitterMs = ewmaFeedJitterMs,
                hawkesTotalIntensity = hawkesBank.getTotalIntensity(idx, nowMs),
                hawkesBaselineTotal = hawkesBank.baselineTotal,
                hBuyOverride = adaptiveBank.hBuy[idx],
                hBuyCancelGateOverride = adaptiveBank.hBuyCancelGate[idx],
                liveTtlMsOverride = adaptiveBank.quoteTtlMs[idx],
                spoofScore = ofiBank.spoofScore[idx],
            )
            makerExecutor.updateOrderLeadBreachCount(sym, cancelDec.nextLeadBreachCount)

            if (cancelDec.shouldCancel) {
                val isAdv = cancelDec.triggerType == CancelTriggerType.LEAD_ESCAPE ||
                    cancelDec.triggerType == CancelTriggerType.FLOW_FLIP
                makerExecutor.cancelRestingOrder(
                    symbol = sym,
                    reason = cancelDec.reason ?: "ADVERSE_CANCEL",
                    isAdverse = isAdv,
                    nowMs = nowMs,
                )
                if (isAdv) pairAdverseCancelCount[idx]++
                recordHotAndNdjson(
                    nowMs = nowMs,
                    idx = idx,
                    side = ExecutionLogRingBuffer.SIDE_BUY,
                    orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                    actionCode = if (isAdv) ExecutionLogRingBuffer.ACTION_ADVERSE_CANCEL else ExecutionLogRingBuffer.ACTION_STALE_CANCEL,
                    price = activeBuy.orderPrice,
                    qty = activeBuy.amount - activeBuy.filled,
                    metricBps = if (hasLead) leadDeltaBps else adaptiveBank.adverseCancelBps[idx],
                )
                return
            }

            // QueueEstimator benign requote check (Reprice = 0 upward chasing on active order unless off-BBO & stale)
            val req = QueueEstimatorMath.shouldRequoteRestingOrder(
                order = activeBuy.tracked,
                nowMs = nowMs,
                quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
                bestBid = bPrice,
                bestAsk = aPrice,
                tickSize = rules.tickSize,
                midPrice = mid,
                sigmaFastRatio = adaptiveBank.sigmaFastBps[idx] * 1e-4,
            )
            if (req.shouldRequote && nowMs - lastBenignRequoteMs[idx] >= 600L && sig.approved) {
                makerExecutor.cancelRestingOrder(sym, req.reason ?: "BENIGN_REQUOTE", false, nowMs, isBenignRequote = true)
                lastBenignRequoteMs[idx] = nowMs
                benignRequoteCountOnSignal[idx]++
                recordHotAndNdjson(nowMs, idx, ExecutionLogRingBuffer.SIDE_BUY, ExecutionLogRingBuffer.ORDER_LIMIT_MAKER, ExecutionLogRingBuffer.ACTION_BENIGN_REQUOTE, activeBuy.orderPrice, activeBuy.amount)
            }
            return
        }

        // Evaluate New Spot Entry
        if (halted || makerExecutor.isCircuitBreakerTriggered() || makerExecutor.isReconciling()) {
            lastRejectCode[idx] = if (halted) REJECT_OPERATOR_HALT else REJECT_CIRCUIT_BREAKER
            return
        }
        val warmupRemSec = getGenesisWarmupRemainingSec(nowMs)
        if (warmupRemSec > 0 && !forceTradeMode) {
            lastRejectCode[idx] = REJECT_GENESIS_WARMUP
            lastRejectVal1[idx] = warmupRemSec.toDouble()
            return
        }
        if (makerExecutor.isInGlobalStopShield(nowMs) || makerExecutor.isInPostTimeStopCooloff(nowMs)) {
            lastRejectCode[idx] = REJECT_GLOBAL_STOP_SHIELD
            return
        }
        if ((supParams.pairBlacklistMask and (1 shl idx)) != 0 || supParams.regime == SupervisorRegime.TOXIC_HALT) {
            lastRejectCode[idx] = REJECT_SUPERVISOR_TOXIC
            return
        }
        if (makerExecutor.isInPostExitCooldown(sym, nowMs) || makerExecutor.isInCancelBackoff(sym, nowMs)) {
            lastRejectCode[idx] = REJECT_COOLDOWN
            return
        }

        // Guard #1: Exact dynamic spread >= 2 ticks && >= 1.8 bps
        val spread = aPrice - bPrice
        val spreadTicks = if (rules.tickSize > 0.0) (spread + 1e-9) / rules.tickSize else 0.0
        val spreadBps = if (bPrice > 0.0) (spread / bPrice) * 1e4 else 0.0
        if (spreadTicks < SovereignConfig.MIN_SPREAD_TICKS - 0.05 || spreadBps < SovereignConfig.MIN_SPREAD_BPS) {
            lastRejectCode[idx] = REJECT_SPREAD_TIGHT
            lastRejectVal1[idx] = spreadTicks
            lastRejectVal2[idx] = spreadBps
            return
        }

        if (!sectorEngine.isEntryPermitted(idx, nowMs, forceTradeMode, makerExecutor.isCircuitBreakerTriggered())) {
            lastRejectCode[idx] = if (sectorEngine.isQuarantined(idx, nowMs)) REJECT_PAIR_QUARANTINED else REJECT_SECTOR_FILTER
            return
        }

        if (!sig.approved) {
            when {
                sig.toxicVeto -> lastRejectCode[idx] = REJECT_TOXIC_VETO
                !sig.btcShieldOk -> lastRejectCode[idx] = REJECT_BTC_SHIELD
                !sig.nonContradicting -> lastRejectCode[idx] = REJECT_FLOW_CONTRADICTION
                !sig.directionalAligned -> lastRejectCode[idx] = REJECT_DIRECTION_ALIGN
                else -> {
                    lastRejectCode[idx] = REJECT_SCORE_LOW
                    lastRejectVal1[idx] = sig.score
                    lastRejectVal2[idx] = sig.threshold
                }
            }
            return
        }

        // Cross-correlation guard vs already-open spot inventory
        for (i in 0 until N) {
            hasOpenPosScratch[i] = makerExecutor.getPosition(SovereignConfig.TRADING_PAIRS[i]) != null
        }
        val maxCorr = sectorEngine.getMaxCorrelationWithOpen(idx, hasOpenPosScratch)
        if (maxCorr > 0.88 && !forceTradeMode) {
            lastRejectCode[idx] = REJECT_CORR_BLOCK
            lastRejectVal1[idx] = maxCorr
            return
        }

        // Queue Estimator Pre-Entry Gate (Invariant 3: forceTickImprovement = false -> strictly at bestBid)
        val queueGate = QueueEstimatorMath.evaluatePreEntryQueueGate(
            bestBid = bPrice,
            bestAsk = aPrice,
            microPrice = micro,
            tickSize = rules.tickSize,
            bookQtyAtBestBid = bQty,
            ewmaAggressorRate = aggressorBank.getBuyAggressorRate(idx, nowMs),
            ewmaCancelAheadRate = 0.0,
            ewmaTradeSize = aggressorBank.getEwmaTradeSize(idx),
            quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
            entryHorizonMs = adaptiveBank.quoteTtlMs[idx],
            minFillProb = if (forceTradeMode && apiCredentials.paperTrading) 0.12 else 0.35,
            forceTickImprovement = false,
        )
        if (!queueGate.approved) {
            lastRejectCode[idx] = REJECT_QUEUE_GATE
            lastRejectReason[idx] = queueGate.reason
            return
        }

        val diag = slowSupervisor.getDiagnostics()
        val pl = profitLockScratch
        makerExecutor.getProfitLockStateInto(pl)
        val existingPos = makerExecutor.getPosition(sym)
        var isTopUp = false
        val notionalUsdt: Double

        if (existingPos != null) {
            val topUp = KellyMath.computeTopUpCompletionNotional(
                equityUsdt = accountScalarsScratch.totalEquityUsdt,
                freeUsdt = accountScalarsScratch.freeUsdt,
                openCryptoExposureUsdt = accountScalarsScratch.openCryptoExposureUsdt,
                currentPositionValueUsdt = existingPos.quantity * mid,
                slPct = slPct,
                minNotionalUsdt = rules.minNotional,
                continuumScore = sig.score,
                compositeToxicity = diag.compositeToxicity,
                spoofScore = ofiBank.spoofScore[idx],
                liquidityVacuum = lastLiquidityVacuum[idx],
                lockedProfitFloorUsdt = pl.lockedProfitFloorUsdt,
                peakEquityUsdt = accountScalarsScratch.peakEquityUsdt,
                dynamicMaxSlots = effectiveMaxSlots,
            )
            if (!topUp.approved) {
                lastRejectCode[idx] = REJECT_TOPUP_NOT_NEEDED
                return
            }
            isTopUp = true
            notionalUsdt = topUp.topUpNotionalUsdt
        } else {
            val sizing = kellyHarness.sizePosition(
                equityUsdt = accountScalarsScratch.totalEquityUsdt,
                freeUsdt = accountScalarsScratch.freeUsdt,
                openCryptoExposureUsdt = accountScalarsScratch.openCryptoExposureUsdt,
                openPositionsCount = accountScalarsScratch.openPositionsCount,
                slPct = slPct,
                minNotionalUsdt = rules.minNotional,
                closedTrades = makerExecutor.getClosedTrades(),
                peakEquityUsdt = accountScalarsScratch.peakEquityUsdt,
                circuitBreakerTriggered = makerExecutor.isCircuitBreakerTriggered(),
                openSlRiskUsdt = makerExecutor.getOpenSlRiskUsdt(latestMidPrices),
                dynamicMaxSlots = effectiveMaxSlots,
                exposureCapRatio = exposureCapRatio,
                convictionFactor = convictionFactor,
                lockedProfitFloorUsdt = pl.lockedProfitFloorUsdt,
                consecutiveLossStreak = pl.consecutiveLossStreak,
                uncertainty = diag.uncertainty,
                edgeScore = diag.edgeScore,
                continuumScore = sig.score,
                compositeToxicity = diag.compositeToxicity,
                spoofScore = ofiBank.spoofScore[idx],
                liquidityVacuum = lastLiquidityVacuum[idx],
                harvestModeActive = harvestModeActive,
            )
            if (!sizing.approved) {
                lastRejectCode[idx] = REJECT_KELLY_SIZING
                lastRejectReason[idx] = sizing.rejectReason?.name
                return
            }
            notionalUsdt = sizing.notionalUsdt
        }

        val atrVal = barBank.getAtr1m(idx)
        val entryAtrBps = if (atrVal != null && atrVal > 0.0 && mid > 0.0) (atrVal / mid) * 1e4 else 2.5
        val placed = makerExecutor.placeMakerBuy(
            symbol = sym,
            bestBid = bPrice,
            bestAsk = aPrice,
            notionalUsdt = notionalUsdt,
            rules = rules,
            bookQtyAtOrderPrice = bQty,
            nowMs = nowMs,
            reason = if (isTopUp) "DWARF_TOPUP" else if (sig.squeezeActive) "SQUEEZE_CONTINUUM" else "CONTINUUM_MAKER",
            latestPrices = latestMidPrices,
            initialVolRatePerSec = aggressorBank.getBuyAggressorRate(idx, nowMs),
            initialTradeSize = aggressorBank.getEwmaTradeSize(idx),
            quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
            squeezePreArmed = sig.squeezeActive,
            hBuy = adaptiveBank.hBuy[idx],
            hBuyCancelGate = adaptiveBank.hBuyCancelGate[idx],
            slPct = slPct,
            entryAtrBps = entryAtrBps,
            maxConcurrentSlots = effectiveMaxSlots,
            exposureCapRatio = exposureCapRatio,
            sigmaFastRatio = adaptiveBank.sigmaFastBps[idx] * 1e-4,
            isTopUp = isTopUp,
            signalScore = sig.score,
        )
        if (placed != null) {
            pairOrderCount[idx]++
            lastRejectCode[idx] = REJECT_NONE
            lastRejectReason[idx] = null
            captureEntryContextForSymbol(idx)
            recordHotAndNdjson(
                nowMs = nowMs,
                idx = idx,
                side = ExecutionLogRingBuffer.SIDE_BUY,
                orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                actionCode = if (isTopUp) ExecutionLogRingBuffer.ACTION_TOPUP_PLACED else ExecutionLogRingBuffer.ACTION_QUOTE_PLACED,
                price = placed.orderPrice,
                qty = placed.amount,
                metricBps = sig.score * 100.0,
            )
        } else {
            lastRejectCode[idx] = REJECT_ESCROW_GUARD
        }
    }

    private fun handleExecutedTradeEvent(ev: ExecutedTradeEvent, idx: Int, nowMs: Long) {
        val rules = symbolRules[idx]
        if (ev.side == OrderSide.BUY) {
            readinessMonitor.recordBuyFill(ev.id, ev.symbol, ev.price, nowMs)
            recordHotAndNdjson(
                nowMs = nowMs,
                idx = idx,
                side = ExecutionLogRingBuffer.SIDE_BUY,
                orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                actionCode = ExecutionLogRingBuffer.ACTION_BUY_FILLED,
                price = ev.price,
                qty = ev.amount,
                feeUsdt = ev.feeUsdt,
            )
            // Pre-position TP0 0% LIMIT_MAKER trap immediately on fill
            val pos = makerExecutor.getPosition(ev.symbol)
            val bPrice = bestBidPrice[idx]
            val aPrice = bestAskPrice[idx]
            if (pos != null && bPrice > 0.0 && aPrice > bPrice &&
                makerExecutor.getActiveOrderForSymbolSide(ev.symbol, OrderSide.SELL) == null
            ) {
                val diag = slowSupervisor.getDiagnostics()
                val tp0Price = SpoofProofExit.computePrePositionedTp0Price(
                    avgEntryPrice = pos.avgEntryPrice,
                    bestBid = bPrice,
                    bestAsk = aPrice,
                    tickSize = rules.tickSize,
                    squeezeIntensity = lastSqueezeIntensity[idx],
                    atrBps = pos.entryAtrBps,
                    bTrend = diag.beliefs.trending,
                    regime = diag.regime,
                )
                val tpOrder = makerExecutor.placeMakerSell(
                    symbol = ev.symbol,
                    bestBid = bPrice,
                    bestAsk = aPrice,
                    rules = rules,
                    bookQtyAtOrderPrice = bestAskQty[idx],
                    nowMs = nowMs,
                    reason = "PRE_POSITIONED_TP0_TRAP",
                    explicitOrderPrice = tp0Price,
                    microPrice = stoikovBank.microPrice[idx],
                    quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
                )
                if (tpOrder != null) {
                    val tpBps = ((tpOrder.orderPrice - pos.avgEntryPrice) / pos.avgEntryPrice) * 1e4
                    recordHotAndNdjson(
                        nowMs = nowMs,
                        idx = idx,
                        side = ExecutionLogRingBuffer.SIDE_SELL,
                        orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                        actionCode = ExecutionLogRingBuffer.ACTION_TP0_PLACED,
                        price = tpOrder.orderPrice,
                        qty = tpOrder.amount,
                        metricBps = tpBps,
                    )
                }
            }
            return
        }

        // SELL fill
        val rewardBps = ev.profitRatio * 1e4
        ewmaRealizedEdgeBps = 0.20 * rewardBps + 0.80 * ewmaRealizedEdgeBps
        readinessMonitor.recordClosedTrade(
            ClosedTradeMetric(
                profitUsdt = ev.profitUsdt,
                profitRatio = ev.profitRatio,
                feeUsdt = ev.feeUsdt,
                notionalUsdt = ev.valueUsdt,
                timestampMs = nowMs,
            )
        )
        if (ev.orderComplete) {
            sessionTradesCount++
            if (ev.profitUsdt >= 0.0) waveWins++ else waveLosses++
            maxWaveCapturePct = max(maxWaveCapturePct, ev.profitPct)
            lastClosedSymbol = ev.symbol
            lastClosedAtMs = nowMs
            lastRotationTag = ev.reason.take(36)
            if (hasEntryContext[idx]) {
                val base = idx * RLS_DIM
                for (d in 0 until RLS_DIM) entryCtxSlice[d] = entryContexts[base + d]
                val slBps = (ev.slPct ?: 0.0024) * 1e4
                slowSupervisor.recordReward(rewardBps, entryCtxSlice, max(20.0, slBps))
                hasEntryContext[idx] = false
            }
        }
        val orderCode = if (ev.orderType == ExecutedOrderType.COLLAR_IOC || ev.orderType == ExecutedOrderType.EMERGENCY_TAKER) {
            ExecutionLogRingBuffer.ORDER_COLLAR_IOC
        } else {
            ExecutionLogRingBuffer.ORDER_LIMIT_MAKER
        }
        val actionCode = if (orderCode == ExecutionLogRingBuffer.ORDER_COLLAR_IOC) {
            ExecutionLogRingBuffer.ACTION_CIRCUIT_BREAKER
        } else {
            ExecutionLogRingBuffer.ACTION_EXIT_FILLED
        }
        recordHotAndNdjson(
            nowMs = nowMs,
            idx = idx,
            side = ExecutionLogRingBuffer.SIDE_SELL,
            orderType = orderCode,
            actionCode = actionCode,
            price = ev.price,
            qty = ev.amount,
            profitUsdt = ev.profitUsdt,
            profitPct = ev.profitPct,
            feeUsdt = ev.feeUsdt,
        )
        saveBrainBundleSync(nowMs, immediate = false)
    }

    private fun recordHotAndNdjson(
        nowMs: Long,
        idx: Int,
        side: Int,
        orderType: Int,
        actionCode: Int,
        price: Double,
        qty: Double,
        profitUsdt: Double = 0.0,
        profitPct: Double = 0.0,
        feeUsdt: Double = 0.0,
        metricBps: Double = 0.0,
    ) {
        executionRing.recordHot(
            timestampMs = nowMs,
            symbolIndex = idx,
            side = side,
            orderType = orderType,
            actionCode = actionCode,
            price = price,
            quantity = qty,
            profitUsdt = profitUsdt,
            profitPct = profitPct,
            feeUsdt = feeUsdt,
            metricBps = metricBps,
        )
        executionCacheDirty = true
        val log = stateStore.ndjsonLog ?: return
        val recent = executionRing.readRecentSnapshots(1)
        if (recent.isNotEmpty()) {
            log.appendAsync(recent[0])
        }
    }

    private fun captureEntryContextForSymbol(idx: Int) {
        val diag = slowSupervisor.getDiagnostics()
        val base = idx * RLS_DIM
        entryContexts[base] = 1.0
        entryContexts[base + 1] = clip(adaptiveBank.regimeScore[idx], 0.0, 1.0)
        entryContexts[base + 2] = clip(2.0 * (sectorEngine.marketBreadth - 0.5), -1.0, 1.0)
        entryContexts[base + 3] = kotlin.math.tanh(ln(clip(adaptiveBank.rhoSigma[idx], 0.25, 4.0)))
        entryContexts[base + 4] = clip(diag.compositeToxicity, 0.0, 1.0)
        entryContexts[base + 5] = clip(ewmaRealizedEdgeBps / 15.0, -1.0, 1.0)
        hasEntryContext[idx] = true
    }

    private fun maybeRunPeriodicBackgroundChecks(nowMs: Long) {
        if (nowMs - lastReadinessCheckMs >= 1_000L) {
            lastReadinessCheckMs = nowMs
            readinessMonitor.resolveMarkouts(
                nowMs = nowMs,
                getFairPrice = { sym ->
                    val i = SovereignConfig.symbolIndexOf(sym)
                    if (i >= 0 && fairExitPrice[i] > 0.0) fairExitPrice[i]
                    else if (i >= 0 && latestMidPrices[i] > 0.0) latestMidPrices[i]
                    else null
                },
                onResolved = { sym, markoutBps, ts ->
                    val i = SovereignConfig.symbolIndexOf(sym)
                    if (i >= 0) {
                        lastResolvedMarkout5sBps[i] = markoutBps
                        sectorEngine.recordFillMarkout(i, markoutBps, ts)
                    }
                },
            )
            makerExecutor.getHotAccountScalars(latestMidPrices, accountScalarsScratch, nowMs = nowMs)
            readinessMonitor.observeAccountHealth(accountScalarsScratch.drawdownPct, accountScalarsScratch.balanceConservationErrorUsdt)

            // Fallback refresh if any MEXC pair hasn't ticked in >= 1.5s (idle pairs or carrier WS stall) or Binance lead WS is offline
            var anyMexcNeedsRefresh = false
            for (i in 0 until N) {
                if (!mexcBookValid[i] || nowMs - mexcBookTsMs[i] >= 1_500L) {
                    anyMexcNeedsRefresh = true
                    break
                }
            }
            val binanceNeedsRefresh = !binanceConnected
            if (anyMexcNeedsRefresh || binanceNeedsRefresh) {
                wsHub?.triggerRestTickerRefresh(fetchMexc = anyMexcNeedsRefresh, fetchBinance = binanceNeedsRefresh)
            }
        }

        if (nowMs - lastSupervisorEvalMs >= 5_000L) {
            lastSupervisorEvalMs = nowMs
            val summary = buildSupervisorSummary(nowMs)
            slowSupervisor.maybeEvaluate(summary, nowMs)
            brainPersisted = true
            saveBrainBundleSync(nowMs, immediate = false)
            snapshotDirty = true
        }
    }

    private fun buildSupervisorSummary(nowMs: Long): SupervisorTelemetrySummary {
        val cs = makerExecutor.getCancelStats()
        val fillRate = if (cs.totalOrdersPlaced > 0) cs.totalFilledOrders.toDouble() / cs.totalOrdersPlaced else 0.0
        val advRate = if (cs.totalOrdersPlaced > 0) cs.totalAdverseCancels.toDouble() / cs.totalOrdersPlaced else 0.0
        val avgSlip = if (cs.totalFilledOrders > 0) cs.totalSlippageBpsSum / cs.totalFilledOrders else 0.0

        var totalHawkes = 0.0
        val pairStats = ArrayList<SupervisorPairStat>(N)
        for (i in 0 until N) {
            val hTot = hawkesBank.getTotalIntensity(i, nowMs)
            totalHawkes += hTot
            val placed = pairOrderCount[i]
            val advPct = if (placed > 0) (pairAdverseCancelCount[i].toDouble() / placed) * 100.0 else 0.0
            val sprBps = if (latestMidPrices[i] > 0.0) (stoikovBank.spread[i] / latestMidPrices[i]) * 1e4 else 0.0
            pairStats.add(
                SupervisorPairStat(
                    symbol = SovereignConfig.TRADING_PAIRS[i],
                    sectorScore = sectorEngine.sectorScore[i],
                    netFlow = sectorEngine.netFlow[i],
                    markout5sBps = sectorEngine.ewmaMarkout5sBps[i],
                    adverseCancelRatePct = advPct,
                    fillCount = sectorEngine.fillCount[i],
                    quarantined = sectorEngine.isQuarantined(i, nowMs),
                    rhoSigma = adaptiveBank.rhoSigma[i],
                    regimeScore = adaptiveBank.regimeScore[i],
                    spreadBps = sprBps,
                    spoofScore = ofiBank.spoofScore[i],
                    kalmanInnovation = kalmanBank.lastInnovation[i],
                    sigmaBaseBps = adaptiveBank.sigmaBaseBps[i],
                    liquidityVacuumRatio = lastLiquidityVacuum[i],
                    orderflowEntropy = lastOrderflowEntropy[i],
                    adverseProb = sectorEngine.computeAdverseProb(i),
                )
            )
        }

        val btcFair = kalmanBank.getFairPrice(SovereignConfig.BTC_INDEX).takeIf { it > 0.0 }
        return SupervisorTelemetrySummary(
            fillRate = fillRate,
            adverseCancelRate = advRate,
            avgRealizedSlippageBps = avgSlip,
            meanHawkesIntensity = totalHawkes / N.toDouble(),
            btcVelocityZScore = kalmanBank.getVelocityZScore(SovereignConfig.BTC_INDEX),
            btcFairPrice = btcFair,
            equityUsdt = accountScalarsScratch.totalEquityUsdt,
            drawdownPct = accountScalarsScratch.drawdownPct,
            closedTradesCount = makerExecutor.getTradeCount(),
            marketBreadth = sectorEngine.marketBreadth,
            riskOffActive = sectorEngine.riskOffActive,
            ewmaFeedJitterMs = ewmaFeedJitterMs,
            ewmaRealizedEdgeBps = ewmaRealizedEdgeBps,
            totalOrdersPlaced = cs.totalOrdersPlaced,
            totalAdverseCancels = cs.totalAdverseCancels,
            perPairStats = pairStats,
        )
    }

    private fun updateSessionHarvestRatchet(totalEquityUsdt: Double, nowMs: Long) {
        val epochDay = nowMs / 86_400_000L
        if (epochDay != sessionHwmEpochDay) {
            sessionHwmEpochDay = epochDay
            val today = currentUtcDayString(nowMs)
            if (today != sessionHwmDayUtc) {
                sessionHwmDayUtc = today
                sessionStartEquityUsdt = totalEquityUsdt
                sessionRealizedPeakPnlUsdt = 0.0
                harvestModeActive = false
                sessionTradesCount = 0
            }
        }
        val sessionPnl = totalEquityUsdt - sessionStartEquityUsdt
        if (sessionPnl > sessionRealizedPeakPnlUsdt) {
            sessionRealizedPeakPnlUsdt = sessionPnl
        }
        val triggerRatio = 0.012 * sessionStartEquityUsdt
        if (!harvestModeActive && sessionRealizedPeakPnlUsdt >= triggerRatio && sessionPnl >= 0.008 * sessionStartEquityUsdt) {
            harvestModeActive = true
            recordHotAndNdjson(nowMs, 0, ExecutionLogRingBuffer.SIDE_SELL, ExecutionLogRingBuffer.ORDER_LIMIT_MAKER, ExecutionLogRingBuffer.ACTION_HARVEST_LOCK, latestMidPrices[0], 0.0)
            addEvent("Daily Harvest 1-Slot Ratchet locked (+1.2% session peak)")
        }
    }

    private fun isBinanceFresh(idx: Int, nowMs: Long): Boolean =
        binanceBookValid[idx] && binanceBookTsMs[idx] > 0L && nowMs - binanceBookTsMs[idx] <= SovereignConfig.MAX_LEAD_AGE_MS

    private fun copyDepthSlice(idx: Int) {
        val base = idx * MAX_DEPTH
        val n = min(MAX_DEPTH, max(1, depthCounts[idx]))
        for (i in 0 until n) {
            sliceBidPrices[i] = depthBidPrices[base + i]
            sliceBidQtys[i] = depthBidQtys[base + i]
            sliceAskPrices[i] = depthAskPrices[base + i]
            sliceAskQtys[i] = depthAskQtys[base + i]
        }
    }

    private fun saveBrainBundleSync(nowMs: Long, immediate: Boolean) {
        val bundle = PersistedEngineBrainBundle(
            version = 1,
            savedAtMs = nowMs,
            ewmaRealizedEdgeBps = ewmaRealizedEdgeBps,
            bayesianBrain = slowSupervisor.exportState(),
            readiness = readinessMonitor.exportState(),
            profitLock = makerExecutor.getProfitLockState(),
            sessionRatchet = SessionRatchetBundle(
                sessionStartEquityUsdt = sessionStartEquityUsdt,
                sessionRealizedPeakPnlUsdt = sessionRealizedPeakPnlUsdt,
                sessionHwmDayUtc = sessionHwmDayUtc,
                harvestModeActive = harvestModeActive,
                sessionTradesCount = sessionTradesCount,
            ),
            activeWaveMeta = ActiveWaveMetaBundle(
                waveWins = waveWins,
                waveLosses = waveLosses,
                pyramidsCount = pyramidsCount,
                lastClosedSymbol = lastClosedSymbol,
                lastClosedAtMs = lastClosedAtMs,
                lastRotationTag = lastRotationTag,
            ),
            postExitCooldowns = makerExecutor.exportPostExitCooldowns(nowMs),
        )
        stateStore.saveBrainBundle(bundle, immediate = immediate)
    }

    private fun addEvent(msg: String) {
        if (recentEvents.size >= 24) recentEvents.removeLast()
        recentEvents.addFirst(msg)
    }

    private fun currentUtcDayString(tsMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(tsMs))
    }

    // ==================== Coalesced 250ms Snapshot Publisher (1,000 us Isolated Budget) ====================

    fun publishSnapshotNow() {
        actorExecutor.execute { publishSnapshot(nowMsFn()) }
    }

    internal fun publishSnapshotSync(nowMs: Long = nowMsFn()) {
        publishSnapshot(nowMs)
    }

    private fun publishSnapshot(nowMs: Long) {
        val tSnapStart = System.nanoTime()
        snapshotDirty = false
        lastSnapshotPublishMs = nowMs

        val metrics = makerExecutor.getAccountMetrics(latestMidPrices, nowMs)
        val diag = slowSupervisor.getDiagnostics()
        val supParams = slowSupervisor.getParams()
        val pl = makerExecutor.getProfitLockState()
        val dual = KellyMath.computeDualHorizonControlInto(
            equityUsdt = metrics.totalEquityUsdt,
            peakEquityUsdt = metrics.peakEquityUsdt,
            lockedProfitFloorUsdt = pl.lockedProfitFloorUsdt,
            consecutiveLossStreak = pl.consecutiveLossStreak,
            uncertainty = diag.uncertainty,
            edgeScore = diag.edgeScore,
            closedTrades = makerExecutor.getClosedTrades(),
            out = dualControlScratch,
        )
        val nextStepTarget = ((((pl.realizedEquityHwmUsdt - pl.initialCapitalUsdt) / 0.50).toInt() + 1) * 0.50) + pl.initialCapitalUsdt
        val nextLockVal = KellyMath.computeIrreversibleProfitFloor(
            initialCapitalUsdt = pl.initialCapitalUsdt,
            highWaterMarkEquityUsdt = nextStepTarget,
            previousFloorUsdt = pl.lockedProfitFloorUsdt,
        )

        val cs = makerExecutor.getCancelStats()
        val avgSlip = if (cs.totalFilledOrders > 0) cs.totalSlippageBpsSum / cs.totalFilledOrders else 0.0
        val readinessSnap = readinessMonitor.getStatus(
            totalOrdersPlaced = cs.totalOrdersPlaced,
            totalFilledOrders = cs.totalFilledOrders,
            totalAdverseCancels = cs.totalAdverseCancels,
            totalStaleCancels = cs.totalStaleCancels,
            avgSlippageBps = avgSlip,
        )

        val genesisRemSec = getGenesisWarmupRemainingSec(nowMs)
        var staleCount = 0
        var freshBinancePairs = 0
        val symSnaps = ArrayList<SymbolMicrostructureSnapshot>(N)

        for (i in 0 until N) {
            val sym = SovereignConfig.TRADING_PAIRS[i]
            val bookAge = if (mexcBookTsMs[i] > 0L) max(0L, nowMs - mexcBookTsMs[i]) else 0L
            val isStale = !mexcBookValid[i] || bookAge > SovereignConfig.maxBookAgeMs(i)
            if (isStale) staleCount++
            val binFresh = isBinanceFresh(i, nowMs)
            if (binFresh) freshBinancePairs++

            val activeOrder = makerExecutor.getRestingOrder(sym)
            val pos = makerExecutor.getPosition(sym)

            val status = when {
                halted -> SymbolEngineStatus.HALTED
                (supParams.pairBlacklist.contains(sym)) -> SymbolEngineStatus.BLACKLISTED
                !mexcBookValid[i] && staleReason[i] == "WARMUP" -> SymbolEngineStatus.WARMUP
                isStale -> SymbolEngineStatus.STALE_HALT
                else -> SymbolEngineStatus.ACTIVE
            }

            val strategy = when {
                halted -> SymbolStrategyLabel.HALTED
                pos != null -> SymbolStrategyLabel.IN_POSITION
                activeOrder != null && activeOrder.side == OrderSide.BUY -> SymbolStrategyLabel.MAKER_BID
                status == SymbolEngineStatus.WARMUP || genesisRemSec > 0 -> SymbolStrategyLabel.WARMUP
                status == SymbolEngineStatus.STALE_HALT -> SymbolStrategyLabel.STALE_HALT
                else -> SymbolStrategyLabel.HOLD
            }

            val bPrice = bestBidPrice[i].takeIf { it > 0.0 }
            val aPrice = bestAskPrice[i].takeIf { it > 0.0 }
            val mid = latestMidPrices[i].takeIf { it > 0.0 }
            val micro = stoikovBank.microPrice[i].takeIf { it > 0.0 }
            val sprBps = if (mid != null && stoikovBank.spread[i] > 0.0) (stoikovBank.spread[i] / mid) * 1e4 else null
            val hasLead = binFresh && binanceMicroPrice[i] > 0.0 && micro != null
            val leadDeltaBps = if (hasLead) {
                (ln(binanceMicroPrice[i]) - basisBank.getBasisDelta(i) - ln(micro)) * 1e4
            } else null

            val restUi = activeOrder?.let {
                RestingOrderUiSnapshot(
                    side = it.side.name,
                    price = it.orderPrice,
                    amount = it.amount,
                    filled = it.filled,
                    qAhead = it.qAhead,
                    expectedFillTimeMs = it.expectedFillTimeMs,
                    fillProbability = it.fillProbability,
                    reason = it.reason,
                    state = it.state.name,
                )
            }

            val wavePct = if (pos != null && mid != null && pos.avgEntryPrice > 0.0) {
                ((mid - pos.avgEntryPrice) / pos.avgEntryPrice) * 100.0
            } else 0.0

            symSnaps.add(
                SymbolMicrostructureSnapshot(
                    index = i,
                    symbol = sym,
                    assetName = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                    status = status,
                    staleReason = if (isStale) (staleReason[i] ?: "STALE_BOOK") else null,
                    midPrice = mid,
                    microPrice = micro,
                    fairExitPrice = fairExitPrice[i].takeIf { it > 0.0 },
                    bestBid = bPrice,
                    bestAsk = aPrice,
                    spreadBps = sprBps,
                    bookAgeMs = bookAge,
                    ofiEma = ofiBank.ofiEma[i],
                    spoofScore = ofiBank.spoofScore[i],
                    spoofBlocked = ofiBank.spoofBlocked[i],
                    hawkesBuyIntensity = hawkesBank.getLambdaBuy(i, nowMs),
                    hawkesSellIntensity = hawkesBank.getLambdaSell(i, nowMs),
                    hawkesHRatio = hawkesBank.getHRatio(i, nowMs),
                    hawkesTotalIntensity = hawkesBank.getTotalIntensity(i, nowMs),
                    kalmanFairPrice = kalmanBank.getFairPrice(i).takeIf { it > 0.0 },
                    kalmanVelocity = kalmanBank.velocity[i],
                    kalmanVelocityZ = kalmanBank.getVelocityZScore(i),
                    binanceMicroPrice = if (binFresh) binanceMicroPrice[i].takeIf { it > 0.0 } else null,
                    leadDeltaBps = leadDeltaBps,
                    basisBps = basisBank.getBasisDelta(i) * 1e4,
                    atr1m = barBank.getAtr1m(i),
                    rhoSigma = adaptiveBank.rhoSigma[i],
                    regimeScore = adaptiveBank.regimeScore[i],
                    ofiGate = adaptiveBank.ofiGate[i],
                    hawkesGate = adaptiveBank.hawkesGate[i],
                    adverseCancelBps = adaptiveBank.adverseCancelBps[i],
                    quoteTtlMs = adaptiveBank.quoteTtlMs[i],
                    hBuy = adaptiveBank.hBuy[i],
                    hBuyCancelGate = adaptiveBank.hBuyCancelGate[i],
                    macroRegime = barBank.regime[i],
                    trendElasticity = barBank.trendElasticity[i],
                    bbWidth = barBank.bbWidth[i].takeIf { it > 0.0 },
                    squeezeIntensity = lastSqueezeIntensity[i],
                    squeezeActive = lastSqueezeActive[i],
                    sectorScore = sectorEngine.sectorScore[i],
                    netFlow = sectorEngine.netFlow[i],
                    sectorRank = sectorEngine.sectorRank[i].takeIf { it > 0 },
                    quarantined = sectorEngine.isQuarantined(i, nowMs),
                    quarantineRemainingSec = sectorEngine.getQuarantineRemainingSec(i, nowMs),
                    decayedAdversePct = sectorEngine.computeAdverseProb(i) * 100.0,
                    continuumScore = lastContinuumScore[i],
                    continuumThreshold = lastContinuumThreshold[i],
                    strategy = strategy,
                    rules = symbolRules[i],
                    hasPosition = pos != null,
                    exitStageLabel = pos?.exitStageLabel,
                    waveCapturePct = wavePct,
                    escalatorLockPct = pos?.waveHighProfitFloorRatio?.times(100.0),
                    lastRejectReason = formatRejectReason(i),
                    restingOrder = restUi,
                )
            )
        }

        val posUiList = makerExecutor.getPositions().map { p ->
            val i = SovereignConfig.symbolIndexOf(p.symbol)
            val mark = if (i >= 0 && latestMidPrices[i] > 0.0) latestMidPrices[i] else p.avgEntryPrice
            val valUsdt = p.quantity * mark
            val upnl = valUsdt - p.totalCostUsdt
            val upnlPct = if (p.totalCostUsdt > 0.0) (upnl / p.totalCostUsdt) * 100.0 else 0.0
            PositionUiSnapshot(
                symbol = p.symbol,
                baseAsset = p.baseAsset,
                quantity = p.quantity,
                avgEntryPrice = p.avgEntryPrice,
                currentPrice = mark,
                marketValueUsdt = valUsdt,
                unrealizedPnlUsdt = upnl,
                unrealizedPnlPct = upnlPct,
                exitStageLabel = p.exitStageLabel ?: "Time-Decay",
                breakevenLocked = p.breakevenLocked,
                waveHighProfitFloorPct = p.waveHighProfitFloorRatio?.times(100.0),
                holdDurationSec = max(0L, (nowMs - p.openedAtMs) / 1_000L),
            )
        }

        if (executionCacheDirty) {
            executionCacheDirty = false
            val hotRecent = executionRing.readRecentSnapshots(40)
            if (hotRecent.isNotEmpty()) {
                cachedRecentExecutions.clear()
                cachedRecentExecutions.addAll(hotRecent)
            }
        }

        val totalTrades = cs.totalOrdersPlaced
        val fillRatePct = if (totalTrades > 0) (cs.totalFilledOrders.toDouble() / totalTrades) * 100.0 else 0.0
        val advRatePct = if (totalTrades > 0) (cs.totalAdverseCancels.toDouble() / totalTrades) * 100.0 else 0.0
        val totalCancels = cs.totalAdverseCancels + cs.totalStaleCancels
        val cancelToFill = if (cs.totalFilledOrders > 0) totalCancels.toDouble() / cs.totalFilledOrders else totalCancels.toDouble()
        val initCap = makerExecutor.getInitialCapitalUsdt()
        val netPnl = metrics.totalEquityUsdt - initCap
        val netPnlPct = if (initCap > 0.0) (netPnl / initCap) * 100.0 else 0.0

        val hasBtcDrift = isBinanceFresh(SovereignConfig.BTC_INDEX, nowMs) &&
            binanceMicroPrice[SovereignConfig.BTC_INDEX] > 0.0 &&
            stoikovBank.microPrice[SovereignConfig.BTC_INDEX] > 0.0
        val btcDriftBps = if (hasBtcDrift) {
            (ln(binanceMicroPrice[SovereignConfig.BTC_INDEX]) -
                basisBank.getBasisDelta(SovereignConfig.BTC_INDEX) -
                ln(stoikovBank.microPrice[SovereignConfig.BTC_INDEX])) * 1e4
        } else null
        val btcVelZ = kalmanBank.getVelocityZScore(SovereignConfig.BTC_INDEX)
        val btcShieldBlocked = btcVelZ < -0.55 || (btcDriftBps != null && btcDriftBps < -8.0)

        stageProfiler.recordStageNs(StageProfiler.STAGE_SNAPSHOT, System.nanoTime() - tSnapStart)
        stageProfiler.snapshotStats(stageStatsScratch)

        val snap = EngineSnapshot(
            version = 2,
            connected = mexcConnected || hotTickCount > 0L,
            halted = halted,
            forceTradeMode = forceTradeMode && apiCredentials.paperTrading,
            paperTrading = apiCredentials.paperTrading,
            hasApiCredentials = apiCredentials.hasCredentials,
            executionMode = if (apiCredentials.paperTrading) "PAPER_MODE" else "LIVE_SPOT_V3",
            feedMode = if (freshBinancePairs > 0 || binanceConnected) "DUAL_LEAD" else "MEXC_STANDALONE",
            genesisWarmup = genesisRemSec > 0,
            genesisWarmupRemainingSec = genesisRemSec,
            harvestModeActive = harvestModeActive,
            sessionRealizedPeakPnlUsdt = sessionRealizedPeakPnlUsdt,
            sessionHwmDayUtc = sessionHwmDayUtc,
            sessionTradesCount = sessionTradesCount,
            btcShieldBlocked = btcShieldBlocked,
            globalStopShieldActive = makerExecutor.isInGlobalStopShield(nowMs),
            btcKalmanVelocityZ = btcVelZ,
            btcLeadDriftBps = btcDriftBps,
            marketBreadth = sectorEngine.marketBreadth,
            riskOffActive = sectorEngine.riskOffActive,
            supervisorRegime = supParams.regime,
            supervisorSource = supParams.source,
            supervisorKellyScale = supParams.kellyScale,
            supervisorAtrTrailMult = supParams.atrTrailMult,
            supervisorRationale = supParams.rationale,
            nextSupervisorRunInSec = slowSupervisor.getNextRunInSeconds(nowMs),
            brainPersisted = brainPersisted,
            brainDiagnostics = diag,
            profitLock = ProfitLockUiSnapshot(
                initialCapitalUsdt = pl.initialCapitalUsdt,
                realizedEquityHwmUsdt = pl.realizedEquityHwmUsdt,
                lockedProfitFloorUsdt = pl.lockedProfitFloorUsdt,
                consecutiveLossStreak = pl.consecutiveLossStreak,
                lockCushionUsdt = dual.lockCushionUsdt,
                cbCushionUsdt = dual.cbCushionUsdt,
                activeCushionUsdt = dual.activeCushionUsdt,
                normalizedLockRatio = dual.normalizedLockRatio,
                tauLock = dual.tauLock,
                streakDamping = dual.streakDamping,
                velocityMultiplier = dual.velocityMultiplier,
                riskThrottleFactor = dual.riskThrottleFactor,
                nextProfitLockTargetUsdt = nextStepTarget,
                nextProfitLockValueUsdt = nextLockVal,
            ),
            feedHealth = FeedHealthUiSnapshot(
                mexcConnected = mexcConnected,
                binanceConnected = binanceConnected,
                binanceAvailable = freshBinancePairs > 0 || binanceConnected,
                mexcMessages = wsHub?.getMexcMessageCount() ?: hotTickCount,
                binanceMessages = wsHub?.getBinanceMessageCount() ?: 0L,
                staleSymbolsCount = staleCount,
                crossedShieldCount = crossedShieldCount,
                ewmaFeedJitterMs = ewmaFeedJitterMs,
                serverTimeOffsetMs = wsHub?.serverTimeOffsetMs ?: 0L,
                liveRateQueueDepth = wsHub?.getRateQueueDepth() ?: 0,
            ),
            kpis = EngineKpiSnapshot(
                totalEquityUsdt = metrics.totalEquityUsdt,
                freeUsdt = metrics.freeUsdt,
                lockedOrderUsdt = metrics.lockedOrderUsdt,
                openCryptoExposureUsdt = metrics.openCryptoExposureUsdt,
                restingOrdersValueUsdt = metrics.restingOrdersValueUsdt,
                peakEquityUsdt = metrics.peakEquityUsdt,
                netPnlUsdt = netPnl,
                netPnlPct = netPnlPct,
                realizedPnlUsdt = metrics.totalRealizedPnlUsdt,
                unrealizedPnlUsdt = metrics.unrealizedPnlUsdt,
                drawdownPct = metrics.drawdownPct,
                circuitBreakerTriggered = makerExecutor.isCircuitBreakerTriggered(),
                openPositionsCount = metrics.openPositionsCount,
                balanceConservationErrorUsdt = metrics.balanceConservationErrorUsdt,
                accountingInvariantOk = metrics.accountingInvariantOk,
            ),
            execStats = ExecutionStatsSnapshot(
                totalOrdersPlaced = cs.totalOrdersPlaced,
                totalFilledOrders = cs.totalFilledOrders,
                totalAdverseCancels = cs.totalAdverseCancels,
                totalStaleCancels = cs.totalStaleCancels,
                totalBenignRequotes = cs.totalBenignRequotes,
                fillRatePct = fillRatePct,
                adverseCancelRatePct = advRatePct,
                cancelToFillRatio = cancelToFill,
                avgSlippageBps = avgSlip,
                activeSlotCount = makerExecutor.getActiveSlotSymbolsCount(),
                maxSlots = accountScalarsScratch.maxSlots,
            ),
            readiness = readinessSnap,
            waveWins = waveWins,
            waveLosses = waveLosses,
            maxWaveCapturePct = maxWaveCapturePct,
            lastRotationTag = lastRotationTag,
            positions = posUiList,
            symbols = symSnaps,
            recentExecutions = cachedRecentExecutions.toList(),
            recentEvents = recentEvents.toList(),
            stageStats = stageStatsScratch.toList(),
            meanTickUs = stageProfiler.getMeanUs(StageProfiler.STAGE_TICK_TOTAL),
            p99TickUs = stageProfiler.getPercentileUs(StageProfiler.STAGE_TICK_TOTAL, 0.99),
            snapshotUs = stageProfiler.getMeanUs(StageProfiler.STAGE_SNAPSHOT),
            totalHotTicks = hotTickCount,
            snapshotPublishedAtMs = nowMs,
        )
        _snapshotFlow.value = snap
    }

    private fun formatRejectReason(idx: Int): String? = when (lastRejectCode[idx]) {
        REJECT_NONE -> null
        REJECT_OPERATOR_HALT -> "OPERATOR_HALT"
        REJECT_CIRCUIT_BREAKER -> "CIRCUIT_BREAKER"
        REJECT_GENESIS_WARMUP -> "GENESIS_WARMUP (${lastRejectVal1[idx].toInt()}s)"
        REJECT_GLOBAL_STOP_SHIELD -> "GLOBAL_STOP_SHIELD"
        REJECT_SUPERVISOR_TOXIC -> "SUPERVISOR_TOXIC_GATE"
        REJECT_COOLDOWN -> "POST_EXIT_OR_CANCEL_COOLDOWN"
        REJECT_SPREAD_TIGHT -> String.format(Locale.US, "SPREAD_TOO_TIGHT (%.1ft/%.2fbps)", lastRejectVal1[idx], lastRejectVal2[idx])
        REJECT_PAIR_QUARANTINED -> "PAIR_QUARANTINED"
        REJECT_SECTOR_FILTER -> "SECTOR_RANK_FILTER"
        REJECT_TOXIC_VETO -> "TOXIC_VETO"
        REJECT_BTC_SHIELD -> "BTC_SHIELD"
        REJECT_FLOW_CONTRADICTION -> "FLOW_CONTRADICTION"
        REJECT_DIRECTION_ALIGN -> "DIRECTION_NOT_ALIGNED"
        REJECT_SCORE_LOW -> String.format(Locale.US, "SCORE %.2f < %.2f", lastRejectVal1[idx], lastRejectVal2[idx])
        REJECT_CORR_BLOCK -> String.format(Locale.US, "CORR_BLOCK %.2f > 0.88", lastRejectVal1[idx])
        REJECT_QUEUE_GATE -> lastRejectReason[idx] ?: "QUEUE_GATE_REJECTED"
        REJECT_TOPUP_NOT_NEEDED -> "TOPUP_NOT_NEEDED"
        REJECT_KELLY_SIZING -> lastRejectReason[idx] ?: "KELLY_REJECT"
        REJECT_ESCROW_GUARD -> "MIN_NOTIONAL_OR_ESCROW_GUARD"
        else -> lastRejectReason[idx]
    }

    private fun getGenesisWarmupRemainingSec(nowMs: Long): Int {
        if (hotTickCount >= SovereignConfig.GENESIS_WARMUP_TICKS) return 0
        val elapsed = max(0L, nowMs - startedAtMs)
        val remMs = SovereignConfig.GENESIS_WARMUP_MS - elapsed
        return if (remMs > 0L) ((remMs + 999L) / 1_000L).toInt() else 0
    }
}
