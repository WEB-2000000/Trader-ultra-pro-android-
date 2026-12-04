package com.sovereign.protocol.engine

import android.content.Context
import com.sovereign.protocol.ai.SlowSupervisor
import com.sovereign.protocol.ai.SupervisorPairStat
import com.sovereign.protocol.ai.SupervisorTelemetrySummary
import com.sovereign.protocol.config.DataState
import com.sovereign.protocol.config.EntryGateRegime
import com.sovereign.protocol.config.HardwareTelemetryState
import com.sovereign.protocol.config.RestingQuoteUiSnapshot
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.config.SovereignGateTelemetry
import com.sovereign.protocol.config.SovereignTelemetryConfig
import com.sovereign.protocol.system.NetworkLinkMonitor
import com.sovereign.protocol.system.RootSystemOptimizer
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
import com.sovereign.protocol.execution.MutableSpoofProofStopResult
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
import com.sovereign.protocol.execution.AccountMetricsSnapshot
import com.sovereign.protocol.execution.PrivateMyTradeEvent
import com.sovereign.protocol.execution.PrivateOrderEvent
import com.sovereign.protocol.execution.QueueEstimatorMath
import com.sovereign.protocol.execution.RestingOrder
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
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
    private val appContext: Context? = null,
) : WsFeedSink {

    companion object {
        private const val N = SovereignConfig.PAIR_COUNT
        private const val MAX_DEPTH = 20
        private const val RLS_DIM = 6
        private const val RING_SLOTS = 128
        private const val RING_MASK = RING_SLOTS - 1
        private const val FRAME_SLOT_BYTES = 8192
        private const val QUEUE_AGE_MAX_MS = WsHub.QUEUE_AGE_MAX_MS
        private const val FEED_AGE_MAX_MS_AGGRE = WsHub.FEED_AGE_MAX_MS_AGGRE
        private const val FEED_AGE_MAX_MS_RAW = WsHub.FEED_AGE_MAX_MS_RAW
    }

    private val stateStore = SovereignStateStore(rootDir)

    // Bounded Wait-Free/Lock-Free MPSC Frame Ring (128 x 8KB pre-allocated direct buffers)
    private val ringBufs: Array<ByteBuffer> = if (connectNetwork) {
        Array(RING_SLOTS) { ByteBuffer.allocateDirect(FRAME_SLOT_BYTES).order(ByteOrder.nativeOrder()) }
    } else {
        emptyArray()
    }
    private val ringLen = IntArray(RING_SLOTS)
    private val ringTsMs = LongArray(RING_SLOTS)
    private val ringSeq = Array(RING_SLOTS) { idx -> AtomicLong(idx.toLong()) }
    private val ringWriteSeq = AtomicLong(0L)
    private var ringReadIdx: Long = 0L
    private val hotFrameDropped = AtomicLong(0L)
    val staleFeedTicksDropped = AtomicLong(0L)
    val restFallbackCount = AtomicLong(0L)
    @Volatile private var lastRestFallbackMexcMs: Long = 0L
    private val controlQueue = ConcurrentLinkedQueue<Runnable>()
    @Volatile private var hotActorAlive: Boolean = false
    @Volatile private var hotThread: Thread? = null
    @Volatile var hotThreadTid: Int = 0
        private set

    val rootOptimizer: RootSystemOptimizer? = if (appContext != null) {
        RootSystemOptimizer(appContext = appContext)
    } else null

    val networkLinkMonitor: NetworkLinkMonitor? = if (appContext != null) {
        NetworkLinkMonitor(
            appContext = appContext,
            onWifiReconnect = { rootOptimizer?.reapplyWifiPowerSaveOff() },
            onHealthUpdated = { health ->
                if (testProactiveShieldOverride == null) {
                    proactiveShieldActive = health.proactiveShieldActive
                }
            },
            fallbackThermalReader = {
                val opt = rootOptimizer
                opt?.requestThermalSampleIfRootOpen()
                opt?.status?.socTempC ?: 0.0
            },
        )
    } else null

    @Volatile private var testProactiveShieldOverride: Boolean? = null

    @Volatile var proactiveShieldActive: Boolean = false
        private set

    internal fun setTestProactiveShield(active: Boolean?) {
        testProactiveShieldOverride = active
        proactiveShieldActive = active ?: (networkLinkMonitor?.linkHealthState?.proactiveShieldActive == true)
    }

    fun registerHotThreadTid(tid: Int) {
        if (tid <= 0) return
        hotThreadTid = tid
        rootOptimizer?.onHotThreadRegistered(tid)
    }

    private val uiProjectionExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SovereignUiProj").apply { priority = Thread.NORM_PRIORITY - 1; isDaemon = true }
    }
    private class ImmediateUiSlot(n: Int) {
        @JvmField val positionsBuf = arrayOfNulls<ExitPositionState>(n)
        @JvmField var positionsCount: Int = 0
        @JvmField val ordersBuf = arrayOfNulls<RestingOrder>(n * 2)
        @JvmField var ordersCount: Int = 0
        @JvmField val midBuf = DoubleArray(n)
        @JvmField val shadowBid = DoubleArray(n)
        @JvmField val shadowAsk = DoubleArray(n)
        @JvmField val shadowQty = DoubleArray(n)
        @JvmField val shadowInv = DoubleArray(n)
        @JvmField var nowMs: Long = 0L
        @JvmField var activeSlotsCount: Int = 0
        @JvmField var useNative: Boolean = false
        @JvmField var connected: Boolean = false
    }

    private val immediateUiInFlight = AtomicBoolean(false)
    private val immSlots = Array(3) { ImmediateUiSlot(N) }
    private val pendingImmSlot = AtomicReference<ImmediateUiSlot?>(null)
    private val activeImmSlot = AtomicReference<ImmediateUiSlot?>(null)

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
    private val lastContinuumThreshold = DoubleArray(N) { 0.22 }
    private val lastContinuumApproved = BooleanArray(N)
    private val lastContinuumEvaluated = BooleanArray(N)
    private val lastVelocityScore = DoubleArray(N)
    private val lastSqueezeActive = BooleanArray(N)
    private val lastSqueezeIntensity = DoubleArray(N)
    private val benignRequoteCountOnSignal = IntArray(N)
    private val lastBenignRequoteMs = LongArray(N)
    private val pairOrderCount = IntArray(N)
    private val pairAdverseCancelCount = IntArray(N)

    // Pre-allocated dynamic entry-gate telemetry arrays (zero hot-path allocations)
    private val lastDynamicMinSpreadBps = DoubleArray(N) { 1.50 }
    private val lastEffectiveLeadFloorBps = DoubleArray(N) { -3.50 }
    private val lastClampedKellyNotional = DoubleArray(N)
    private val lastVpinProxy = FloatArray(N)
    private val lastPhiOu = FloatArray(N) { 0.72f }
    private val lastEntryRegimeCode = IntArray(N)
    private val toxicDelayStartMs = LongArray(N)
    private val toxicVetoUntilMs = LongArray(N)
    private var lastCappedKellyFraction: Double = 0.25
    @Volatile private var lastKnownActiveKellyNotional: Double = 0.0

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
    private val REJECT_FAIR_VALUE_EDGE = 20
    private val REJECT_LEAD_NOT_POSITIVE = 21
    private val REJECT_MAX_SLOTS_REACHED = 22
    private val REJECT_MIN_NOTIONAL = 23
    private val REJECT_BUY_TTL_EXPIRED = 24
    private val REJECT_UPWARD_RUNAWAY = 25
    private val REJECT_WIFI_SHIELD = 26
    private val REJECT_NEGATIVE_ALPHA_OR_TOXIC = NativeKernelBridge.REJECT_NEGATIVE_ALPHA_OR_TOXIC

    private val lastAskRepriceMs = LongArray(N)
    private var lastFeedEventNote: String? = null
    private var lastFeedEventMs: Long = 0L
    private var kotlinCbBreachCount: Int = 0
    private var kotlinCbFirstBreachMs: Long = 0L
    private var lastKellySmoothedWinProb: Double = 0.50
    private var lastKellySampleSize: Int = 0

    // Pre-allocated scratch buffers (zero allocation on hot ticks)
    private val continuumScratch = MutableContinuumResult()
    private val dualControlScratch = MutableDualHorizonControlResult()
    private val foldedSlotsScratch = MutableFoldedSlotsResult()
    private val dynamicSlotPlanScratch = MutableDynamicSlotPlan()
    private val accountScalarsScratch = HotAccountScalars()
    private val profitLockScratch = MutableProfitLockStateHolder()
    private val exitEvalScratch = MutableSpoofProofStopResult()
    private val sellRequoteScratch = com.sovereign.protocol.execution.MutableSellRequoteDecision()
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
    @Volatile
    private var apiCredentials: ApiCredentialsConfig = stateStore.loadApiConfig()
    val makerExecutor: MakerExecutor = MakerExecutor(
        initialCapitalUsdt = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
        paperTrading = apiCredentials.paperTrading,
        onPersist = { portfolio -> stateStore.savePortfolio(portfolio) },
    )

    fun getCurrentApiConfig(): ApiCredentialsConfig = apiCredentials

    val shadowBridge = NativeKernelBridge(SovereignConfig.DEFAULT_PAPER_BALANCE_USDT)
    @Volatile private var shadowModeEnabled: Boolean = true
    private val useNativeVerticalPrimary: Boolean
        get() = shadowModeEnabled && shadowBridge.isAvailable
    private val nativeFrameLong = LongArray(8)
    private val nativeFrameDouble = DoubleArray(8)
    private val nativeDealPx = DoubleArray(16)
    private val nativeDealQty = DoubleArray(16)
    private val nativeDealBuy = IntArray(16)
    private val fullScalarOut = DoubleArray(16)
    private val fullLongOut = LongArray(12)
    private val fullSymDoubleOut = DoubleArray(N * 30)
    private val fullSymIntOut = IntArray(N * 10)
    private val fullSymLongOut = LongArray(N * 4)
    private val directFrameStagingBytes = ByteArray(8192)
    private var lastSyncedHalted: Boolean? = null
    private var lastSyncedPaper: Boolean? = null
    private var lastSyncedForce: Boolean? = null
    private var lastSyncedWarmup: Boolean? = null
    private var lastCtrlPushMs: Long = 0L
    private val shadowLastAction = IntArray(N)
    private val shadowLastBidPx = DoubleArray(N)
    private val shadowLastQty = DoubleArray(N)
    private val shadowLastAskPx = DoubleArray(N)
    private val shadowLastInvQty = DoubleArray(N)
    @Volatile private var restCooldownUntilMs: Long = 0L

    // Lock-free triple-buffered UI DTO projection slots (isolated from hot-path STAGE_SNAPSHOT budget)
    private class SnapshotStageSlot(n: Int) {
        @JvmField var seq: Long = 0L
        @JvmField var nowMs: Long = 0L
        @JvmField var freeUsdt: Double = 0.0
        @JvmField var lockedOrderUsdt: Double = 0.0
        @JvmField var openExposure: Double = 0.0
        @JvmField var totalEquity: Double = 0.0
        @JvmField var unrealizedPnl: Double = 0.0
        @JvmField var peakEquity: Double = 0.0
        @JvmField var drawdownPct: Double = 0.0
        @JvmField var openPositionsCount: Int = 0
        @JvmField var conservationErr: Double = 0.0
        @JvmField var accountingOk: Boolean = true
        @JvmField var realizedPnl: Double = 0.0
        @JvmField var activeSlotSymbols: Int = 0
        @JvmField var maxSlots: Int = 1

        @JvmField val scalarOut = DoubleArray(16)
        @JvmField val longOut = LongArray(12)
        @JvmField val symDoubleOut = DoubleArray(n * 30)
        @JvmField val symIntOut = IntArray(n * 10)
        @JvmField val symLongOut = LongArray(n * 4)
        @JvmField val bestBid = DoubleArray(n)
        @JvmField val bestAsk = DoubleArray(n)
        @JvmField val latestMid = DoubleArray(n)
        @JvmField val mexcValid = BooleanArray(n)
        @JvmField val mexcTs = LongArray(n)
        @JvmField val binFresh = BooleanArray(n)
        @JvmField val binMicro = DoubleArray(n)
        @JvmField val fairExit = DoubleArray(n)
        @JvmField val shadowBid = DoubleArray(n)
        @JvmField val shadowAsk = DoubleArray(n)
        @JvmField val shadowQty = DoubleArray(n)
        @JvmField val shadowInv = DoubleArray(n)
        @JvmField val dynMinSpread = DoubleArray(n)
        @JvmField val effLeadFloor = DoubleArray(n)
        @JvmField val clampedKelly = DoubleArray(n)
        @JvmField val vpinProxy = FloatArray(n)
        @JvmField val phiOu = FloatArray(n)
        @JvmField val entryRegime = IntArray(n)
        @JvmField val flowEntropy = DoubleArray(n)
        @JvmField val staleReason = Array<String?>(n) { null }
        @JvmField val rejectCode = IntArray(n)
        @JvmField val rejectVal1 = DoubleArray(n)
        @JvmField val rejectVal2 = DoubleArray(n)
        @JvmField val rejectReason = Array<String?>(n) { null }
        @JvmField val stoikovMicro = DoubleArray(n)
        @JvmField val stoikovSpread = DoubleArray(n)
        @JvmField val ofiEma = DoubleArray(n)
        @JvmField val spoofScore = DoubleArray(n)
        @JvmField val spoofBlocked = BooleanArray(n)
        @JvmField val hawkesBuy = DoubleArray(n)
        @JvmField val hawkesSell = DoubleArray(n)
        @JvmField val hawkesH = DoubleArray(n)
        @JvmField val hawkesTot = DoubleArray(n)
        @JvmField val kalmanFair = DoubleArray(n)
        @JvmField val kalmanVel = DoubleArray(n)
        @JvmField val kalmanVelZ = DoubleArray(n)
        @JvmField val basisDelta = DoubleArray(n)
        @JvmField val atr1m = arrayOfNulls<Double>(n)
        @JvmField val rhoSigma = DoubleArray(n)
        @JvmField val regimeScore = DoubleArray(n)
        @JvmField val ofiGate = DoubleArray(n)
        @JvmField val hawkesGate = DoubleArray(n)
        @JvmField val advCancelBps = DoubleArray(n)
        @JvmField val quoteTtlMs = LongArray(n)
        @JvmField val hBuy = DoubleArray(n)
        @JvmField val hBuyCancel = DoubleArray(n)
        @JvmField val macroRegime = Array(n) { MacroRegimeState.NEUTRAL_HOLD }
        @JvmField val trendElast = DoubleArray(n)
        @JvmField val bbWidth = arrayOfNulls<Double>(n)
        @JvmField val squeezeInt = DoubleArray(n)
        @JvmField val squeezeAct = BooleanArray(n)
        @JvmField val sectorScore = DoubleArray(n)
        @JvmField val netFlow = DoubleArray(n)
        @JvmField val sectorRank = IntArray(n)
        @JvmField val quarantined = BooleanArray(n)
        @JvmField val quarRem = IntArray(n)
        @JvmField val decayedAdvPct = DoubleArray(n)
        @JvmField val contScore = DoubleArray(n)
        @JvmField val contThresh = DoubleArray(n)
        @JvmField val cachedFormattedReject = Array<String?>(n) { null }
        @JvmField val cachedFmtCode = IntArray(n) { -1 }
        @JvmField val cachedFmtV1 = LongArray(n)
        @JvmField val cachedFmtV2 = LongArray(n)

        // Heavy / object handoff fields populated OUTSIDE STAGE_SNAPSHOT timing window
        @JvmField var diag: com.sovereign.protocol.ai.BayesianBrainDiagnostics? = null
        @JvmField var supParams: com.sovereign.protocol.ai.BrainSupervisorParams? = null
        @JvmField var pl: com.sovereign.protocol.risk.ProfitLockState? = null
        @JvmField val dual = MutableDualHorizonControlResult()
        @JvmField var nextStepTarget: Double = 0.0
        @JvmField var nextLockVal: Double = 0.0
        @JvmField var genesisRemSec: Int = 0
        @JvmField var hasFullNative: Boolean = false
        @JvmField var nonFullShadowSnap: ShadowKernelUiSnapshot? = null
        @JvmField var verticalPrimary: Boolean = false
        @JvmField var shadowEnabledNow: Boolean = false
        @JvmField var shadowAvailableNow: Boolean = false
        @JvmField var activeOrdersCopy: List<RestingOrder> = emptyList()
        @JvmField var positionsCopy: List<ExitPositionState> = emptyList()
        @JvmField var cs = com.sovereign.protocol.execution.CancelStat(0, 0, 0, 0, 0, 0.0)
        @JvmField var eventsCopy: List<String> = emptyList()
        @JvmField var execsCopy: List<ExecutionLogUiEntry> = emptyList()
        @JvmField var initCap: Double = 10.0
        @JvmField var cbTriggered: Boolean = false
        @JvmField var globalStopShield: Boolean = false
        @JvmField var haltedNow: Boolean = false
        @JvmField var forceTradeNow: Boolean = false
        @JvmField var paperTradingNow: Boolean = true
        @JvmField var hasCredsNow: Boolean = false
        @JvmField var harvestNow: Boolean = false
        @JvmField var sessionPeakNow: Double = 0.0
        @JvmField var sessionDayNow: String = ""
        @JvmField var sessionTradesNow: Int = 0
        @JvmField var marketBreadthNow: Double = 0.0
        @JvmField var riskOffNow: Boolean = false
        @JvmField var nextSupInSec: Int = 0
        @JvmField var brainPersistedNow: Boolean = false
        @JvmField var mexcConnNow: Boolean = false
        @JvmField var binConnNow: Boolean = false
        @JvmField var hotTicksNow: Long = 0L
        @JvmField var mexcMsgsNow: Long = 0L
        @JvmField var binMsgsNow: Long = 0L
        @JvmField var crossedNow: Int = 0
        @JvmField var jitterNow: Double = 0.0
        @JvmField var srvOffsetNow: Long = 0L
        @JvmField var rateDepthNow: Int = 0
        @JvmField var staleDropsNow: Long = 0L
        @JvmField var restFallbackCountNow: Long = 0L
        @JvmField var restFallbackActiveNow: Boolean = false
        @JvmField var waveWinsNow: Int = 0
        @JvmField var waveLossesNow: Int = 0
        @JvmField var maxWaveCapNow: Double = 0.0
        @JvmField var lastRotTagNow: String? = null
        @JvmField var cappedKellyFracNow: Double = 0.25
        @JvmField var meanTickUsNow: Double = 0.0
        @JvmField var p99TickUsNow: Double = 0.0
        @JvmField var snapshotUsNow: Double = 0.0
        @JvmField var stageStatsCopy: List<StageStatsSnapshot> = emptyList()
        @JvmField var hardwareTelemetryNow: HardwareTelemetryState = HardwareTelemetryState()
        @JvmField var binBtcBinLog: Double = 0.0
        @JvmField var binBtcMexcLog: Double = 0.0
    }

    private val uiProjInFlight = AtomicBoolean(false)
    private val snapshotSlots = Array(3) { SnapshotStageSlot(N) }
    private val pendingSnapshotSlot = AtomicReference<SnapshotStageSlot?>(null)
    private val activeSnapshotSlot = AtomicReference<SnapshotStageSlot?>(null)
    private val snapSeqGen = AtomicLong(0L)
    private val lastEmittedSnapSeq = AtomicLong(0L)
    private val uiStageStatsScratch = Array(StageProfiler.STAGE_COUNT) { s ->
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

    fun setShadowModeEnabled(enabled: Boolean) {
        postControl(Runnable {
            setShadowModeEnabledSync(enabled)
        })
    }

    internal fun setShadowModeEnabledSync(enabled: Boolean) {
        shadowModeEnabled = enabled
        syncNativeFlags(nowMsFn())
        addEvent("C++20 NEON Primary Kernel: ${if (enabled) "ACTIVE (VERTICAL)" else "KOTLIN FALLBACK"}")
        snapshotDirty = true
        publishSnapshot(nowMsFn())
    }

    // Per-tick hot-path scalar cache to avoid redundant ln/exp/Kalman/Hawkes calls across stages
    private var tickCacheIdx: Int = -1
    private var tickCacheNowMs: Long = -1L
    private var tickBinanceFresh: Boolean = false
    private var tickHasLead: Boolean = false
    private var tickLeadDeltaBps: Double = 0.0
    private var tickHRatio: Double = 0.0
    private var tickHawkesTotal: Double = 0.0
    private var tickVelZ: Double = 0.0
    private var tickBtcVelZ: Double = 0.0
    private var tickHasBtcDrift: Boolean = false
    private var tickBtcDriftBps: Double = 0.0

    private var wsHub: WsHub? = if (connectNetwork) WsHub(this, nowMsFn) else null
    @Volatile private var running: Boolean = false
    private var startedAtMs: Long = nowMsFn()
    private var hotTickCount: Long = 0L
    private var halted: Boolean = false
    private var forceTradeMode: Boolean = false
    private var mexcConnected: Boolean = false
    private var binanceConnected: Boolean = false
    private var ewmaFeedJitterMs: Double = 0.0
    private var ewmaClockLagMs: Double = 0.0
    private var hasClockLagSample: Boolean = false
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
    private var lastKellyEvalMs: Long = -1L
    private var lastKellyTradeCount: Int = -1
    private var lastKellyEquityUsdt: Double = -1.0
    private var lastNativeSnapshotMs: Long = 0L
    private var lastDualControlTradeCount: Int = -1
    private var cachedRollEdgeBoost: Double = 0.0
    private var cachedEffectiveMaxSlots: Int = 1
    private var cachedExposureCapRatio: Double = 0.98
    private var cachedConvictionFactor: Double = 1.0
    private var cachedSlPct: Double = 0.0024

    // UI projection state & coalescing flags
    private var snapshotDirty: Boolean = true
    private var lastSnapshotPublishMs: Long = 0L
    private val recentEvents = ArrayDeque<String>(24)
    private var cachedRecentEventsList: List<String> = emptyList()
    private val cachedRecentExecutions = ArrayList<ExecutionLogUiEntry>(40)
    private var cachedRecentExecutionsList: List<ExecutionLogUiEntry> = emptyList()
    private var executionCacheDirty: Boolean = true
    private var snapLastDualTradeCount: Int = -1
    private var snapLastDualEquity: Double = -1.0

    private val _snapshotFlow = MutableStateFlow(EngineSnapshot.initial())
    val snapshotFlow: StateFlow<EngineSnapshot> = _snapshotFlow.asStateFlow()

    private val _dataStateFlow = MutableStateFlow(SovereignTelemetryConfig.initialDataState())
    val dataStateFlow: StateFlow<DataState> = _dataStateFlow.asStateFlow()

    init {
        makerExecutor.deferHotPathPersist = true
        makerExecutor.onOrderLifecycleSynced = { sym, side, nonce, state, orderPrice, filled, amount, nowMs ->
            if (shadowBridge.isAvailable) {
                val idx = SovereignConfig.symbolIndexOf(sym)
                if (idx >= 0) {
                    val stateCode = when (state) {
                        OrderLifecycleState.IDLE -> NativeKernelBridge.ORDER_NONE
                        OrderLifecycleState.PENDING_NEW -> NativeKernelBridge.ORDER_PENDING_NEW
                        OrderLifecycleState.OPEN -> NativeKernelBridge.ORDER_OPEN
                        OrderLifecycleState.PARTIALLY_FILLED -> NativeKernelBridge.ORDER_PARTIALLY_FILLED
                        OrderLifecycleState.PENDING_CANCEL -> NativeKernelBridge.ORDER_PENDING_CANCEL
                        OrderLifecycleState.FILLED -> NativeKernelBridge.ORDER_FILLED
                        OrderLifecycleState.CANCELLED,
                        OrderLifecycleState.REJECTED -> NativeKernelBridge.ORDER_EVICTED
                    }
                    shadowBridge.reconcileOrderState(
                        symIdx = idx,
                        isBuy = side == OrderSide.BUY,
                        nonce = nonce,
                        newState = stateCode,
                        orderPx = orderPrice,
                        filledQty = filled,
                        totalQty = amount,
                        nowNs = nowMs * 1_000_000L,
                    )
                    if (side == OrderSide.BUY &&
                        (state == OrderLifecycleState.CANCELLED || state == OrderLifecycleState.REJECTED)
                    ) {
                        shadowBridge.onExternalOrderCancel(idx)
                    }
                    // Patch 1: NEVER syncAccountBalances on FILLED / PARTIALLY_FILLED inside notifyOrderLifecycle
                    // BEFORE simulateFill() executes, otherwise C++ sees free_usdt drop while inv_qty == 0 (phantom -50.5% DD).
                    if (state != OrderLifecycleState.FILLED && state != OrderLifecycleState.PARTIALLY_FILLED) {
                        shadowBridge.syncAccountBalances(
                            makerExecutor.getFreeUsdt(),
                            makerExecutor.getLockedOrderUsdt(),
                        )
                    }
                    if (state.isTerminal) {
                        if (side == OrderSide.BUY) {
                            shadowLastBidPx[idx] = 0.0
                            shadowLastQty[idx] = 0.0
                        } else {
                            shadowLastAskPx[idx] = 0.0
                        }
                    }
                }
            }
        }
        wsHub?.let { hub ->
            hub.updateCredentials(apiCredentials)
            makerExecutor.configureLiveClient(hub.liveOrderClient, apiCredentials.paperTrading)
        }
        hydratePersistedStateSync()
        if (shadowBridge.isAvailable) {
            for (i in 0 until N) {
                shadowBridge.setSymbolRules(i, symbolRules[i].tickSize, symbolRules[i].stepSize, symbolRules[i].minNotional)
            }
            syncNativeFlags(nowMsFn())
        }
        publishSnapshot(nowMsFn(), asyncUiProjection = false)
        if (connectNetwork) {
            ensureHotThreadStarted()
        }
    }

    private fun ensureHotThreadStarted() {
        if (hotActorAlive && hotThread != null) return
        synchronized(this) {
            if (hotActorAlive && hotThread != null) return
            hotActorAlive = true
            val t = Thread({ runHotActorLoop() }, "SovereignHotActor").apply {
                priority = Thread.MAX_PRIORITY
                isDaemon = true
            }
            hotThread = t
            t.start()
        }
    }

    private fun postControl(task: Runnable) {
        if (!connectNetwork) {
            task.run()
            return
        }
        ensureHotThreadStarted()
        controlQueue.offer(task)
        LockSupport.unpark(hotThread)
    }

    private fun tryClaimRingSlot(): Long {
        var spins = 0
        while (true) {
            val pos = ringWriteSeq.get()
            val slotIdx = (pos and RING_MASK.toLong()).toInt()
            val seq = ringSeq[slotIdx].get()
            val diff = seq - pos
            if (diff == 0L) {
                if (ringWriteSeq.compareAndSet(pos, pos + 1L)) {
                    return pos
                }
            } else if (diff < 0L) {
                return -1L
            }
            if (++spins > 16) Thread.yield()
        }
    }

    private fun drainNextRingSlot(): Boolean {
        val readIdx = ringReadIdx
        val slotIdx = (readIdx and RING_MASK.toLong()).toInt()
        val expectedSeq = readIdx + 1L
        var seq = ringSeq[slotIdx].get()
        if (seq != expectedSeq) {
            // If another thread claimed a ticket but hasn't finished memcpy yet, briefly wait for commit
            if (ringWriteSeq.get() <= readIdx) return false
            var spins = 0
            while (seq != expectedSeq) {
                if (!hotActorAlive || spins >= 2000) return false
                if (++spins > 64) Thread.yield()
                seq = ringSeq[slotIdx].get()
            }
        }
        val buf = ringBufs[slotIdx]
        val len = ringLen[slotIdx]
        val tsMs = ringTsMs[slotIdx]
        try {
            if (connectNetwork && nowMsFn() - tsMs > QUEUE_AGE_MAX_MS) {
                staleFeedTicksDropped.incrementAndGet()
            } else {
                processDirectFrameSync(buf, len, tsMs)
            }
        } catch (e: Exception) {
            addEvent("Actor loop error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            ringSeq[slotIdx].set(readIdx + RING_SLOTS.toLong())
            ringReadIdx = readIdx + 1L
        }
        return true
    }

    private fun runHotActorLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val tid = android.os.Process.myTid()
            if (tid > 0) registerHotThreadTid(tid)
        } catch (_: Throwable) {
        }
        var nextPeriodicAtMs = nowMsFn() + 250L
        while (hotActorAlive) {
            var didWork = false
            while (hotActorAlive && drainNextRingSlot()) {
                didWork = true
            }
            while (hotActorAlive) {
                val task = controlQueue.poll() ?: break
                didWork = true
                try {
                    task.run()
                } catch (e: Exception) {
                    addEvent("Actor loop error: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            if (running) {
                val now = nowMsFn()
                if (now >= nextPeriodicAtMs) {
                    nextPeriodicAtMs = now + 250L
                    didWork = true
                    try {
                        maybeRunPeriodicBackgroundChecks(now)
                        if ((snapshotDirty && now - lastSnapshotPublishMs >= SovereignConfig.SNAPSHOT_PUBLISH_INTERVAL_MS) ||
                            now - lastSnapshotPublishMs >= SovereignConfig.SNAPSHOT_IDLE_REFRESH_MS
                        ) {
                            publishSnapshot(now, asyncUiProjection = true)
                        }
                    } catch (e: Exception) {
                        addEvent("Actor loop error: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            } else {
                nextPeriodicAtMs = nowMsFn() + 250L
            }
            if (!didWork && hotActorAlive) {
                val remMs = if (running) (nextPeriodicAtMs - nowMsFn()).coerceIn(1L, 250L) else 250L
                val expectedRead = ringReadIdx + 1L
                val slotIdx = (ringReadIdx and RING_MASK.toLong()).toInt()
                if (ringSeq[slotIdx].get() != expectedRead && controlQueue.isEmpty()) {
                    LockSupport.parkNanos(remMs * 1_000_000L)
                }
            }
        }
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
            cachedRecentExecutionsList = cachedRecentExecutions.toList()
        }
        if (shadowBridge.isAvailable) {
            val initMetrics = makerExecutor.getAccountMetrics(latestMidPrices, now)
            val openPositions = makerExecutor.getPositionsCollection()
            var totalCost = 0.0
            for (p in openPositions) totalCost += p.totalCostUsdt
            shadowBridge.resetPaper(initMetrics.freeUsdt + totalCost)
            for (p in openPositions) {
                val pIdx = SovereignConfig.symbolIndexOf(p.symbol)
                if (pIdx >= 0 && p.quantity > 0.0 && p.avgEntryPrice > 0.0) {
                    shadowBridge.simulateFill(pIdx, true, p.avgEntryPrice, p.quantity, p.openedAtMs * 1_000_000L)
                }
            }
            for (ord in makerExecutor.getAllRestingOrders()) {
                val oIdx = SovereignConfig.symbolIndexOf(ord.symbol)
                if (oIdx >= 0) {
                    val stateCode = when (ord.state) {
                        OrderLifecycleState.IDLE -> NativeKernelBridge.ORDER_NONE
                        OrderLifecycleState.PENDING_NEW -> NativeKernelBridge.ORDER_PENDING_NEW
                        OrderLifecycleState.OPEN -> NativeKernelBridge.ORDER_OPEN
                        OrderLifecycleState.PARTIALLY_FILLED -> NativeKernelBridge.ORDER_PARTIALLY_FILLED
                        OrderLifecycleState.PENDING_CANCEL -> NativeKernelBridge.ORDER_PENDING_CANCEL
                        OrderLifecycleState.FILLED -> NativeKernelBridge.ORDER_FILLED
                        OrderLifecycleState.CANCELLED,
                        OrderLifecycleState.REJECTED -> NativeKernelBridge.ORDER_EVICTED
                    }
                    shadowBridge.reconcileOrderState(
                        symIdx = oIdx,
                        isBuy = ord.side == OrderSide.BUY,
                        nonce = ord.nonce,
                        newState = stateCode,
                        orderPx = ord.orderPrice,
                        filledQty = ord.filled,
                        totalQty = ord.amount,
                        nowNs = ord.createdAtMs * 1_000_000L,
                    )
                }
            }
            shadowBridge.syncAccountBalances(
                makerExecutor.getFreeUsdt(),
                makerExecutor.getLockedOrderUsdt(),
            )
        }
    }

    fun start() {
        if (running) return
        running = true
        startedAtMs = nowMsFn()
        if (connectNetwork) {
            ensureHotThreadStarted()
            LockSupport.unpark(hotThread)
        }
        wsHub?.start()
        rootOptimizer?.startOptimization(hotThreadTid)
        networkLinkMonitor?.start()
        addEvent("Sovereign Hot Actor started (${if (apiCredentials.paperTrading) "PAPER" else "LIVE"} 1x Spot)")
        snapshotDirty = true
    }

    fun stop() {
        running = false
        wsHub?.stop()
        networkLinkMonitor?.stop()
        rootOptimizer?.stopAndRestore()
        postControl(Runnable {
            val now = nowMsFn()
            makerExecutor.flushDirtyPersistIfNeeded(force = true)
            saveBrainBundleSync(now, immediate = true)
            stateStore.flushAll()
            publishSnapshot(now, asyncUiProjection = false)
        })
    }

    fun shutdown() {
        running = false
        wsHub?.shutdown()
        networkLinkMonitor?.shutdown()
        rootOptimizer?.shutdown()
        if (connectNetwork && hotActorAlive && Thread.currentThread() !== hotThread) {
            val latch = CountDownLatch(1)
            postControl(Runnable {
                try {
                    makerExecutor.flushDirtyPersistIfNeeded(force = true)
                    saveBrainBundleSync(nowMsFn(), immediate = true)
                    stateStore.flushAll()
                } catch (e: Exception) {
                    System.err.println("FastBrainActor shutdown error: ${e.message}")
                } finally {
                    latch.countDown()
                }
            })
            try {
                latch.await(1_500L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        } else {
            try {
                makerExecutor.flushDirtyPersistIfNeeded(force = true)
                saveBrainBundleSync(nowMsFn(), immediate = true)
                stateStore.flushAll()
            } catch (e: Exception) {
                System.err.println("FastBrainActor shutdown error: ${e.message}")
            }
        }
        hotActorAlive = false
        hotThread?.let { LockSupport.unpark(it) }
        try {
            hotThread?.join(1_000L)
        } catch (_: InterruptedException) {
        }
        hotThread = null
        try {
            stateStore.close()
        } catch (e: Exception) {
            System.err.println("FastBrainActor close error: ${e.message}")
        }
        shadowBridge.close()
        uiProjectionExecutor.shutdown()
    }

    // ==================== Operator Actions (Thread-Safe Actor Dispatch) ====================

    fun setHalted(halt: Boolean) {
        postControl(Runnable {
            val now = nowMsFn()
            halted = halt
            if (halt) {
                makerExecutor.cancelAllRestingOrders("OPERATOR_HALT", now)
                addEvent("Operator HALT activated — resting bids cancelled")
            } else {
                addEvent("Operator RESUME activated")
            }
            syncNativeFlags(now)
            snapshotDirty = true
            publishSnapshot(now)
        })
    }

    fun setForceTradeMode(enabled: Boolean) {
        postControl(Runnable {
            setForceTradeModeSync(enabled)
        })
    }

    internal fun setForceTradeModeSync(enabled: Boolean) {
        if (!apiCredentials.paperTrading && enabled) {
            addEvent("Force Trade Mode locked in LIVE mode")
            snapshotDirty = true
            publishSnapshot(nowMsFn())
            return
        }
        forceTradeMode = enabled
        syncNativeFlags(nowMsFn())
        addEvent("Paper Force Trade Mode: ${if (enabled) "ON" else "OFF"}")
        snapshotDirty = true
        publishSnapshot(nowMsFn())
    }

    fun recalibrateBrain() {
        postControl(Runnable {
            val now = nowMsFn()
            slowSupervisor.reset()
            brainPersisted = false
            saveBrainBundleSync(now, immediate = true)
            addEvent("Bayesian HMM + 6D RLS Brain recalibrated to baseline prior")
            snapshotDirty = true
            publishSnapshot(now)
        })
    }

    fun clearAllQuarantines() {
        postControl(Runnable {
            sectorEngine.clearAllQuarantines()
            addEvent("All pair toxicity quarantines cleared")
            snapshotDirty = true
            publishSnapshot(nowMsFn())
        })
    }

    fun resetCapital(capitalUsdt: Double = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT) {
        postControl(Runnable {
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
            lastAskRepriceMs.fill(0L)
            kotlinCbBreachCount = 0
            kotlinCbFirstBreachMs = 0L
            lastKellySmoothedWinProb = 0.50
            lastKellySampleSize = 0
            hasEntryContext.fill(false)
            toxicDelayStartMs.fill(0L)
            toxicVetoUntilMs.fill(0L)
            shadowBridge.resetPaper(capitalUsdt)
            syncNativeFlags(now)
            shadowLastAction.fill(0)
            shadowLastBidPx.fill(0.0)
            shadowLastQty.fill(0.0)
            shadowLastAskPx.fill(0.0)
            shadowLastInvQty.fill(0.0)
            saveBrainBundleSync(now, immediate = true)
            addEvent(String.format(Locale.US, "Account reset to $%.2f Spot USDT", capitalUsdt))
            snapshotDirty = true
            publishSnapshot(now)
        })
    }

    fun resetCircuitBreaker() {
        postControl(Runnable {
            val now = nowMsFn()
            makerExecutor.resetCircuitBreaker(latestMidPrices, now)
            shadowBridge.resetCircuitBreaker()
            addEvent("3.00% Circuit Breaker reset by operator")
            snapshotDirty = true
            publishSnapshot(now)
        })
    }

    fun emergencyFlatten() {
        postControl(Runnable {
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
                if (ev != null && idx >= 0) {
                    shadowBridge.simulateFill(idx, false, ev.price, ev.amount, now * 1_000_000L)
                    handleExecutedTradeEvent(ev, idx, now)
                }
            }
            addEvent("Emergency Flatten executed across ${positions.size} open spot position(s)")
            snapshotDirty = true
            publishSnapshot(now)
        })
    }

    fun applyApiCredentials(config: ApiCredentialsConfig) {
        postControl(Runnable {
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
            syncNativeFlags(now)
            addEvent(
                if (finalCfg.paperTrading) "Switched to PAPER mode ($10.00 simulation)"
                else "Activated LIVE MEXC Spot v3 mode (1x Spot Only)"
            )
            snapshotDirty = true
            publishSnapshot(now)
        })
    }

    // ==================== WsFeedSink Implementation ====================

    override fun onRawFeedBytes(bytes: ByteArray, length: Int, receivedAtMs: Long) {
        if (!connectNetwork) {
            processHotFrameSync(bytes, length, receivedAtMs)
            return
        }
        val safeLen = length.coerceIn(0, min(bytes.size, FRAME_SLOT_BYTES))
        if (safeLen <= 0) return
        val ticket = tryClaimRingSlot()
        if (ticket < 0L) {
            hotFrameDropped.incrementAndGet()
            return
        }
        val slotIdx = (ticket and RING_MASK.toLong()).toInt()
        val dst = ringBufs[slotIdx]
        dst.clear()
        dst.put(bytes, 0, safeLen)
        dst.flip()
        ringLen[slotIdx] = safeLen
        ringTsMs[slotIdx] = receivedAtMs
        ringSeq[slotIdx].set(ticket + 1L)
        LockSupport.unpark(hotThread)
    }

    override fun onRawDirectFrame(
        buf: ByteBuffer,
        length: Int,
        poolIndex: Int,
        receivedAtMs: Long,
        releaseFn: (Int) -> Unit,
    ) {
        if (!connectNetwork) {
            try {
                processDirectFrameSync(buf, length, receivedAtMs)
            } finally {
                releaseFn(poolIndex)
            }
            return
        }
        val safeLen = length.coerceIn(0, FRAME_SLOT_BYTES)
        try {
            if (safeLen > 0) {
                val ticket = tryClaimRingSlot()
                if (ticket >= 0L) {
                    val slotIdx = (ticket and RING_MASK.toLong()).toInt()
                    val dst = ringBufs[slotIdx]
                    dst.clear()
                    val src = buf.duplicate()
                    src.position(0)
                    src.limit(safeLen)
                    dst.put(src)
                    dst.flip()
                    ringLen[slotIdx] = safeLen
                    ringTsMs[slotIdx] = receivedAtMs
                    ringSeq[slotIdx].set(ticket + 1L)
                    LockSupport.unpark(hotThread)
                } else {
                    hotFrameDropped.incrementAndGet()
                }
            }
        } finally {
            releaseFn(poolIndex)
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
        val exec = Runnable {
            val tStartNs = System.nanoTime()
            val vertical = useNativeVerticalPrimary
            if (vertical) syncNativeFlags(receivedAtMs)
            val nowNs = receivedAtMs * 1_000_000L
            for (i in 0 until N) {
                if ((validMask and (1 shl i)) == 0) continue
                val bp = bidPrices[i]
                val bq = bidQtys[i]
                val ap = askPrices[i]
                val aq = askQtys[i]
                val isTier1 = (i == SovereignConfig.BTC_INDEX || i == SovereignConfig.ETH_INDEX)
                if (!bp.isFinite() || !ap.isFinite() || bp <= 0.0 || ap <= 0.0 || bp > ap || (!isTier1 && bp == ap)) continue
                if (isBinance) {
                    // Only hydrate Binance REST lead if WS hasn't pushed in the last 900ms
                    if (!binanceBookValid[i] || receivedAtMs - binanceBookTsMs[i] >= 900L) {
                        if (vertical) {
                            shadowBridge.onBinanceBook(i, bp, bq, ap, aq, nowNs)
                            binanceBestBid[i] = bp
                            binanceBestAsk[i] = ap
                            val tq = bq + aq
                            binanceMicroPrice[i] = if (tq > EPS) (ap * bq + bp * aq) / tq else 0.5 * (bp + ap)
                            binanceBookValid[i] = true
                            binanceBookTsMs[i] = receivedAtMs
                        } else {
                            handleBinanceBookTickerHot(i, bp, bq, ap, aq, receivedAtMs, tStartNs, tStartNs, recordProfiler = false)
                        }
                    }
                } else {
                    // Only hydrate MEXC REST book if WS hasn't pushed in the last 1,000ms
                    if (!mexcBookValid[i] || receivedAtMs - mexcBookTsMs[i] >= 1_000L) {
                        hotTickCount++
                        restFallbackCount.incrementAndGet()
                        lastRestFallbackMexcMs = receivedAtMs
                        if (vertical) {
                            val zc = shadowBridge.isZeroCopyBound
                            val act = if (zc) {
                                shadowBridge.onMexcBookZeroCopy(i, bp, bq, ap, aq, nowNs)
                            } else {
                                shadowBridge.onMexcBook(i, bp, bq, ap, aq, nowNs)
                            }
                            val execPx = if (zc) shadowBridge.hotExecPx() else bp
                            val execQty = if (zc) shadowBridge.hotExecQty() else 0.0
                            bestBidPrice[i] = bp
                            bestBidQty[i] = bq
                            bestAskPrice[i] = ap
                            bestAskQty[i] = aq
                            latestMidPrices[i] = 0.5 * (bp + ap)
                            mexcBookValid[i] = true
                            mexcBookTsMs[i] = receivedAtMs
                            staleReason[i] = null
                            if (zc) {
                                lastRejectCode[i] = shadowBridge.hotRejectCode()
                            }
                            val sym = SovereignConfig.TRADING_PAIRS[i]
                            if (makerExecutor.hasActiveOrdersForSymbol(sym)) {
                                val sliceDepth = populateSliceWithLiveBbo(i, bp, bq, ap, aq)
                                makerExecutor.onBookUpdate(
                                    symbol = sym,
                                    bidPrices = sliceBidPrices,
                                    bidQtys = sliceBidQtys,
                                    askPrices = sliceAskPrices,
                                    askQtys = sliceAskQtys,
                                    depthCount = sliceDepth,
                                    rules = symbolRules[i],
                                    timestampMs = receivedAtMs,
                                    quoteTtlMs = 3_500L,
                                )
                            }
                            if (act != NativeKernelBridge.ACTION_NONE) {
                                dispatchNativeActionHot(
                                    idx = i,
                                    sym = sym,
                                    rules = symbolRules[i],
                                    action = act,
                                    execPx = execPx,
                                    execQty = execQty,
                                    bPrice = bp,
                                    bQty = bq,
                                    aPrice = ap,
                                    aQty = aq,
                                    nowMs = receivedAtMs,
                                )
                            }
                        } else {
                            handleMexcBookTickerHot(i, bp, bq, ap, aq, receivedAtMs, tStartNs, tStartNs, recordProfiler = false)
                        }
                    }
                }
            }
            snapshotDirty = true
        }
        postControl(exec)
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
        postControl(Runnable {
            applyDepthResyncSync(symbolIndex, bidPrices, bidQtys, askPrices, askQtys, depthCount, receivedAtMs)
        })
    }

    override fun onCandleSeed(symbolIndex: Int, high: Double, low: Double, close: Double, tsMs: Long) {
        postControl(Runnable {
            barBank.seedCandle(symbolIndex, high, low, close, tsMs)
        })
    }

    override fun onSymbolRulesUpdated(symbolIndex: Int, rules: SymbolRules) {
        postControl(Runnable {
            if (symbolIndex in 0 until N) {
                symbolRules[symbolIndex] = rules
                if (shadowBridge.isAvailable) {
                    shadowBridge.setSymbolRules(symbolIndex, rules.tickSize, rules.stepSize, rules.minNotional)
                }
                snapshotDirty = true
            }
        })
    }

    override fun onFeedConnectionChanged(mexcConnected: Boolean, binanceConnected: Boolean, note: String?) {
        postControl(Runnable {
            val changed = this.mexcConnected != mexcConnected || this.binanceConnected != binanceConnected
            this.mexcConnected = mexcConnected
            this.binanceConnected = binanceConnected
            if (!note.isNullOrBlank()) {
                val nowMs = nowMsFn()
                if (changed || note != lastFeedEventNote || (nowMs - lastFeedEventMs) >= 15_000L) {
                    addEvent(note)
                    lastFeedEventNote = note
                    lastFeedEventMs = nowMs
                }
            }
            snapshotDirty = true
        })
    }

    override fun onLiveOrderAccepted(clientOrderId: String, exchangeOrderId: String, callback: (String) -> Unit) {
        postControl(Runnable {
            callback(exchangeOrderId)
            snapshotDirty = true
        })
    }

    override fun onLiveOrderRejected(clientOrderId: String, errorMsg: String, callback: (String) -> Unit) {
        postControl(Runnable {
            callback(errorMsg)
            addEvent("Live Order Rejected ($clientOrderId): $errorMsg")
            snapshotDirty = true
        })
    }

    override fun onLiveCancelResult(
        clientOrderId: String,
        success: Boolean,
        errorMsg: String?,
        onSuccess: () -> Unit,
        onError: () -> Unit,
    ) {
        postControl(Runnable {
            if (success) {
                onSuccess()
            } else {
                if (!errorMsg.isNullOrBlank()) {
                    addEvent("Cancel failed ($clientOrderId): $errorMsg — querying status")
                }
                onError()
            }
            snapshotDirty = true
        })
    }

    override fun onLiveOrderStatus(
        exchangeOrderIdOrClientId: String,
        status: String,
        filled: Double,
        price: Double,
        onResult: (String, Double, Double) -> Unit,
    ) {
        postControl(Runnable {
            onResult(status, filled, price)
            snapshotDirty = true
        })
    }

    override fun onLiveOrderStatusError(onError: () -> Unit) {
        postControl(Runnable {
            onError()
            snapshotDirty = true
        })
    }

    override fun onLivePrivateOrder(
        orderId: String,
        symbol: String,
        side: OrderSide,
        status: String,
        price: Double,
        filled: Double,
        timestampMs: Long,
    ) {
        postControl(Runnable {
            val idx = SovereignConfig.symbolIndexOf(symbol)
            val mid = if (idx >= 0 && latestMidPrices[idx] > 0.0) latestMidPrices[idx] else price
            val atr1m = if (idx >= 0) barBank.getAtr1m(idx) else null
            val ev = makerExecutor.handlePrivateOrder(
                event = PrivateOrderEvent(
                    orderId = orderId,
                    symbol = symbol,
                    side = side,
                    status = status,
                    price = price,
                    filled = filled,
                    timestampMs = timestampMs,
                ),
                atr1m = atr1m,
                midPriceAtFill = mid,
            )
            if (ev != null && idx >= 0) {
                if (useNativeVerticalPrimary) handleNativeExecutedTradeEvent(ev, idx, timestampMs)
                else handleExecutedTradeEvent(ev, idx, timestampMs)
            }
            snapshotDirty = true
        })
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
        postControl(Runnable {
            val idx = SovereignConfig.symbolIndexOf(symbol)
            val mid = if (idx >= 0 && latestMidPrices[idx] > 0.0) latestMidPrices[idx] else price
            val atr1m = if (idx >= 0) barBank.getAtr1m(idx) else null
            val ev = makerExecutor.handlePrivateTrade(
                event = PrivateMyTradeEvent(
                    orderId = orderId,
                    symbol = symbol,
                    side = side,
                    price = price,
                    amount = amount,
                    feeCost = feeCost,
                    timestampMs = timestampMs,
                ),
                atr1m = atr1m,
                midPriceAtFill = mid,
            )
            if (ev != null && idx >= 0) {
                if (useNativeVerticalPrimary) handleNativeExecutedTradeEvent(ev, idx, timestampMs)
                else handleExecutedTradeEvent(ev, idx, timestampMs)
            }
            snapshotDirty = true
        })
    }

    override fun onRestRateLimitState(cooldownUntilMs: Long, rateLimitHits: Long, note: String?) {
        postControl(Runnable {
            if (cooldownUntilMs > restCooldownUntilMs) {
                restCooldownUntilMs = cooldownUntilMs
            }
            if (!note.isNullOrBlank()) {
                addEvent(note)
            }
            snapshotDirty = true
        })
    }

    override fun getActiveLiveSymbols(): List<String> {
        val mask = makerExecutor.activeOrderSymbolMask
        if (mask == 0) return emptyList()
        val out = ArrayList<String>(Integer.bitCount(mask))
        for (i in 0 until N) {
            if ((mask and (1 shl i)) != 0) {
                out.add(SovereignConfig.TRADING_PAIRS[i])
            }
        }
        return out
    }

    // ==================== Zero-Allocation Hot Frame Entry Point ====================

    /**
     * Pure single-writer hot tick handler callable directly in JVM deterministic microbenchmarks
     * to verify sub-8 us (< 0.008 ms/tick) zero-allocation execution.
     */
    fun processHotFrameSync(bytes: ByteArray, length: Int = bytes.size, receivedAtMs: Long = nowMsFn()) {
        if (useNativeVerticalPrimary) {
            processNativeVerticalHotFrame(bytes, length, receivedAtMs)
            return
        }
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
        if (eventTs > 0L) {
            val isMexcFrame = msgType == AsciiByteScanner.MSG_MEXC_BOOK_TICKER || msgType == AsciiByteScanner.MSG_MEXC_DEAL
            val isBinanceFrame = msgType == AsciiByteScanner.MSG_BINANCE_BOOK_TICKER || msgType == AsciiByteScanner.MSG_BINANCE_AGG_TRADE
            val serverOffset = when {
                isMexcFrame -> wsHub?.serverTimeOffsetMs ?: 0L
                isBinanceFrame -> wsHub?.binanceTimeOffsetMs ?: 0L
                else -> 0L
            }
            val minRttFloorMs = wsHub?.getBaselineMinRttFloorMs(isBinanceFrame) ?: WsHub.DEFAULT_MIN_RTT_FLOOR_MS
            val rawLagMs = (receivedAtMs + serverOffset) - eventTs
            val effectiveLagMs = if (rawLagMs < minRttFloorMs) minRttFloorMs else rawLagMs
            val maxFeedAgeMs = if (msgType == AsciiByteScanner.MSG_BINANCE_BOOK_TICKER) {
                FEED_AGE_MAX_MS_RAW
            } else {
                FEED_AGE_MAX_MS_AGGRE
            }
            if (connectNetwork && effectiveLagMs in (maxFeedAgeMs + 1L)..60_000L) {
                staleFeedTicksDropped.incrementAndGet()
                stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, System.nanoTime() - tStartNs)
                return
            }
            val rawLag = effectiveLagMs.toDouble()
            if (rawLagMs in -2_000L..3_000L) {
                if (!hasClockLagSample) {
                    ewmaClockLagMs = rawLag
                    hasClockLagSample = true
                    ewmaFeedJitterMs = max(1.0, rawLag)
                } else {
                    val deviation = abs(rawLag - ewmaClockLagMs)
                    ewmaClockLagMs = 0.05 * rawLag + 0.95 * ewmaClockLagMs
                    val sampleJitter = max(deviation, rawLag * 0.5).coerceAtMost(3_000.0)
                    ewmaFeedJitterMs = 0.05 * sampleJitter + 0.95 * ewmaFeedJitterMs
                }
            }
        }

        when (msgType) {
            AsciiByteScanner.MSG_BINANCE_BOOK_TICKER -> {
                handleBinanceBookTickerHot(idx, scanner.bidPrice, scanner.bidQty, scanner.askPrice, scanner.askQty, receivedAtMs, tStartNs, tParseNs)
            }
            AsciiByteScanner.MSG_BINANCE_AGG_TRADE -> {
                binanceBookTsMs[idx] = receivedAtMs
                if (shadowModeEnabled && shadowBridge.isAvailable && scanner.tradePrice > 0.0 && scanner.tradeQty > 0.0) {
                    shadowBridge.onTrade(idx, scanner.tradePrice, scanner.tradeQty, scanner.tradeIsBuyAggressor, isBinance = true, nowNs = receivedAtMs * 1_000_000L)
                }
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

    private fun syncNativeFlags(nowMs: Long) {
        if (!shadowBridge.isAvailable) return
        val warmupNow = getGenesisWarmupRemainingSec(nowMs) > 0
        val paperNow = apiCredentials.paperTrading
        val flagsChanged = lastSyncedHalted != halted ||
            lastSyncedPaper != paperNow ||
            lastSyncedForce != forceTradeMode ||
            lastSyncedWarmup != warmupNow
        if (flagsChanged) {
            shadowBridge.setEngineFlags(halted, paperNow, forceTradeMode, warmupNow)
            lastSyncedHalted = halted
            lastSyncedPaper = paperNow
            lastSyncedForce = forceTradeMode
            lastSyncedWarmup = warmupNow
        }
        if (shadowBridge.isZeroCopyBound && (flagsChanged || nowMs - lastCtrlPushMs >= 250L)) {
            val hotP99 = stageProfiler.getPercentileUs(StageProfiler.STAGE_TICK_TOTAL, 0.99).toFloat()
            val diagNow = slowSupervisor.getDiagnostics()
            shadowBridge.writeHotControlIn(
                halted = halted,
                paperTrading = paperNow,
                forceTrade = forceTradeMode,
                warmupActive = warmupNow,
                ewmaJitterMs = ewmaFeedJitterMs.toFloat(),
                hotP99Us = hotP99,
                rlsEdge = diagNow.edgeScore.toFloat(),
                brainTrending = (diagNow.regime == SupervisorRegime.TRENDING),
                brainToxicHalt = (diagNow.regime == SupervisorRegime.TOXIC_HALT),
            )
            lastCtrlPushMs = nowMs
        }
    }

    fun processDirectFrameSync(buf: ByteBuffer, length: Int, receivedAtMs: Long = nowMsFn()) {
        val safeLen = length.coerceIn(0, directFrameStagingBytes.size)
        if (safeLen <= 0) return
        if (useNativeVerticalPrimary && shadowBridge.isZeroCopyBound) {
            val tStartNs = System.nanoTime()
            syncNativeFlags(receivedAtMs)
            val act = shadowBridge.processDirectFrameZeroCopy(buf, safeLen, receivedAtMs * 1_000_000L)
            processNativeVerticalSharedResult(act, receivedAtMs, tStartNs, System.nanoTime())
            return
        }
        buf.position(0)
        buf.get(directFrameStagingBytes, 0, safeLen)
        processHotFrameSync(directFrameStagingBytes, safeLen, receivedAtMs)
    }

    private fun processNativeVerticalHotFrame(bytes: ByteArray, length: Int, receivedAtMs: Long) {
        val tStartNs = System.nanoTime()
        syncNativeFlags(receivedAtMs)
        val nowNs = receivedAtMs * 1_000_000L
        if (shadowBridge.isZeroCopyBound) {
            val act = shadowBridge.processBytesZeroCopy(bytes, length, nowNs)
            processNativeVerticalSharedResult(act, receivedAtMs, tStartNs, System.nanoTime())
            return
        }
        val act = shadowBridge.processDirectFrame(
            bytes = bytes,
            length = length,
            nowNs = nowNs,
            outLong = nativeFrameLong,
            outDouble = nativeFrameDouble,
            outDealPx = nativeDealPx,
            outDealQty = nativeDealQty,
            outDealBuy = nativeDealBuy,
        )
        val tKernelNs = System.nanoTime()
        val msgType = nativeFrameLong[0].toInt()
        val idx = nativeFrameLong[1].toInt()
        if (msgType == AsciiByteScanner.MSG_UNKNOWN || idx !in 0 until N) {
            stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tKernelNs - tStartNs)
            return
        }

        hotTickCount++
        val eventTs = nativeFrameLong[5]
        if (eventTs > 0L) {
            val isMexcFrame = msgType == AsciiByteScanner.MSG_MEXC_BOOK_TICKER || msgType == AsciiByteScanner.MSG_MEXC_DEAL
            val isBinanceFrame = msgType == AsciiByteScanner.MSG_BINANCE_BOOK_TICKER || msgType == AsciiByteScanner.MSG_BINANCE_AGG_TRADE
            val serverOffset = when {
                isMexcFrame -> wsHub?.serverTimeOffsetMs ?: 0L
                isBinanceFrame -> wsHub?.binanceTimeOffsetMs ?: 0L
                else -> 0L
            }
            val minRttFloorMs = wsHub?.getBaselineMinRttFloorMs(isBinanceFrame) ?: WsHub.DEFAULT_MIN_RTT_FLOOR_MS
            val rawLagMs = (receivedAtMs + serverOffset) - eventTs
            val effectiveLagMs = if (rawLagMs < minRttFloorMs) minRttFloorMs else rawLagMs
            val maxFeedAgeMs = if (msgType == AsciiByteScanner.MSG_BINANCE_BOOK_TICKER) {
                FEED_AGE_MAX_MS_RAW
            } else {
                FEED_AGE_MAX_MS_AGGRE
            }
            if (connectNetwork && effectiveLagMs in (maxFeedAgeMs + 1L)..60_000L) {
                staleFeedTicksDropped.incrementAndGet()
                stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tKernelNs - tStartNs)
                return
            }
            val rawLag = effectiveLagMs.toDouble()
            if (rawLagMs in -2_000L..3_000L) {
                if (!hasClockLagSample) {
                    ewmaClockLagMs = rawLag
                    hasClockLagSample = true
                    ewmaFeedJitterMs = max(1.0, rawLag)
                } else {
                    val deviation = abs(rawLag - ewmaClockLagMs)
                    ewmaClockLagMs = 0.05 * rawLag + 0.95 * ewmaClockLagMs
                    val sampleJitter = max(deviation, rawLag * 0.5).coerceAtMost(3_000.0)
                    ewmaFeedJitterMs = 0.05 * sampleJitter + 0.95 * ewmaFeedJitterMs
                }
            }
        }

        val sym = SovereignConfig.TRADING_PAIRS[idx]
        val rules = symbolRules[idx]
        when (msgType) {
            AsciiByteScanner.MSG_BINANCE_BOOK_TICKER -> {
                val bp = nativeFrameDouble[2]
                val ap = nativeFrameDouble[3]
                val bq = nativeFrameDouble[4]
                val aq = nativeFrameDouble[5]
                if (bp > 0.0 && ap > bp) {
                    binanceBestBid[idx] = bp
                    binanceBestAsk[idx] = ap
                    val tq = bq + aq
                    binanceMicroPrice[idx] = if (tq > EPS) (ap * bq + bp * aq) / tq else 0.5 * (bp + ap)
                    binanceBookValid[idx] = true
                    binanceBookTsMs[idx] = receivedAtMs
                }
            }
            AsciiByteScanner.MSG_BINANCE_AGG_TRADE -> {
                binanceBookTsMs[idx] = receivedAtMs
            }
            AsciiByteScanner.MSG_MEXC_BOOK_TICKER -> {
                if (nativeFrameLong[4] != 0L) {
                    mexcBookValid[idx] = false
                    staleReason[idx] = "CROSSED_BOOK_SHIELD"
                    crossedShieldCount++
                    makerExecutor.cancelRestingOrder(sym, "CROSSED_BOOK_SHIELD", isAdverse = false, nowMs = receivedAtMs)
                    shadowLastBidPx[idx] = 0.0
                    shadowLastQty[idx] = 0.0
                    emitImmediateQuotesAndPositions(receivedAtMs)
                    wsHub?.triggerDepthResync(idx)
                } else {
                    val bp = nativeFrameDouble[2]
                    val ap = nativeFrameDouble[3]
                    val bq = nativeFrameDouble[4]
                    val aq = nativeFrameDouble[5]
                    bestBidPrice[idx] = bp
                    bestBidQty[idx] = bq
                    bestAskPrice[idx] = ap
                    bestAskQty[idx] = aq
                    latestMidPrices[idx] = 0.5 * (bp + ap)
                    mexcBookValid[idx] = true
                    mexcBookTsMs[idx] = receivedAtMs
                    staleReason[idx] = null
                    lastRejectCode[idx] = nativeFrameLong[3].toInt()
                    if (makerExecutor.hasActiveOrdersForSymbol(sym)) {
                        val sliceDepth = populateSliceWithLiveBbo(idx, bp, bq, ap, aq)
                        makerExecutor.onBookUpdate(
                            symbol = sym,
                            bidPrices = sliceBidPrices,
                            bidQtys = sliceBidQtys,
                            askPrices = sliceAskPrices,
                            askQtys = sliceAskQtys,
                            depthCount = sliceDepth,
                            rules = rules,
                            timestampMs = receivedAtMs,
                            quoteTtlMs = 3_500L,
                        )
                    }
                    if (proactiveShieldActive && (makerExecutor.activeOrderSymbolMask and (1 shl idx)) != 0) {
                        pullExposedMakerBuyIfShielded(idx, sym, receivedAtMs)
                    }
                    if (act != NativeKernelBridge.ACTION_NONE) {
                        dispatchNativeActionHot(
                            idx = idx,
                            sym = sym,
                            rules = rules,
                            action = act,
                            execPx = nativeFrameDouble[0],
                            execQty = nativeFrameDouble[1],
                            bPrice = bp,
                            bQty = bq,
                            aPrice = ap,
                            aQty = aq,
                            nowMs = receivedAtMs,
                        )
                    }
                }
            }
            AsciiByteScanner.MSG_MEXC_DEAL -> {
                val count = nativeFrameLong[7].toInt().coerceIn(0, 16)
                if (makerExecutor.hasActiveOrdersForSymbol(sym)) {
                    val mid = if (latestMidPrices[idx] > 0.0) latestMidPrices[idx] else nativeFrameDouble[6]
                    if (count <= 1) {
                        val fill = makerExecutor.onMexcTradePrint(
                            symbol = sym,
                            tradePrice = nativeFrameDouble[6],
                            tradeAmount = nativeFrameDouble[7],
                            isBuyAggressor = nativeFrameLong[6] != 0L,
                            timestampMs = receivedAtMs,
                            rules = rules,
                            atr1m = null,
                            midPriceAtFill = mid,
                            quoteTtlMs = 3_500L,
                        )
                        if (fill != null) handleNativeExecutedTradeEvent(fill, idx, receivedAtMs)
                    } else {
                        for (d in 0 until count) {
                            val fill = makerExecutor.onMexcTradePrint(
                                symbol = sym,
                                tradePrice = nativeDealPx[d],
                                tradeAmount = nativeDealQty[d],
                                isBuyAggressor = nativeDealBuy[d] != 0,
                                timestampMs = receivedAtMs,
                                rules = rules,
                                atr1m = null,
                                midPriceAtFill = mid,
                                quoteTtlMs = 3_500L,
                            )
                            if (fill != null) handleNativeExecutedTradeEvent(fill, idx, receivedAtMs)
                        }
                    }
                }
            }
        }
        val tEndNs = System.nanoTime()
        stageProfiler.recordStageNs(StageProfiler.STAGE_FEED_PARSE, tKernelNs - tStartNs)
        stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tEndNs - tStartNs)
        snapshotDirty = true
    }

    private fun processNativeVerticalSharedResult(act: Int, receivedAtMs: Long, tStartNs: Long, tKernelNs: Long) {
        val msgType = shadowBridge.hotMsgType()
        val idx = shadowBridge.hotSymIdx()
        if (msgType == AsciiByteScanner.MSG_UNKNOWN || idx !in 0 until N) {
            val parseNs = shadowBridge.hotStageParseNs().coerceAtLeast(0L)
            if (parseNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_FEED_PARSE, parseNs)
            stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tKernelNs - tStartNs)
            return
        }

        hotTickCount++
        val eventTs = shadowBridge.hotEventTsMs()
        if (eventTs > 0L) {
            val isMexcFrame = msgType == AsciiByteScanner.MSG_MEXC_BOOK_TICKER || msgType == AsciiByteScanner.MSG_MEXC_DEAL
            val isBinanceFrame = msgType == AsciiByteScanner.MSG_BINANCE_BOOK_TICKER || msgType == AsciiByteScanner.MSG_BINANCE_AGG_TRADE
            val serverOffset = when {
                isMexcFrame -> wsHub?.serverTimeOffsetMs ?: 0L
                isBinanceFrame -> wsHub?.binanceTimeOffsetMs ?: 0L
                else -> 0L
            }
            val minRttFloorMs = wsHub?.getBaselineMinRttFloorMs(isBinanceFrame) ?: WsHub.DEFAULT_MIN_RTT_FLOOR_MS
            val rawLagMs = (receivedAtMs + serverOffset) - eventTs
            val effectiveLagMs = if (rawLagMs < minRttFloorMs) minRttFloorMs else rawLagMs
            val rawLag = effectiveLagMs.toDouble()
            if (rawLagMs in -2_000L..3_000L) {
                if (!hasClockLagSample) {
                    ewmaClockLagMs = rawLag
                    hasClockLagSample = true
                    ewmaFeedJitterMs = max(1.0, rawLag)
                } else {
                    val deviation = abs(rawLag - ewmaClockLagMs)
                    ewmaClockLagMs = 0.05 * rawLag + 0.95 * ewmaClockLagMs
                    val sampleJitter = max(deviation, rawLag * 0.5).coerceAtMost(3_000.0)
                    ewmaFeedJitterMs = 0.05 * sampleJitter + 0.95 * ewmaFeedJitterMs
                }
            }
        }

        val sym = SovereignConfig.TRADING_PAIRS[idx]
        val rules = symbolRules[idx]
        when (msgType) {
            AsciiByteScanner.MSG_BINANCE_BOOK_TICKER -> {
                val bp = shadowBridge.hotBidPx()
                val ap = shadowBridge.hotAskPx()
                val bq = shadowBridge.hotBidQty()
                val aq = shadowBridge.hotAskQty()
                if (bp > 0.0 && ap > bp) {
                    binanceBestBid[idx] = bp
                    binanceBestAsk[idx] = ap
                    val tq = bq + aq
                    binanceMicroPrice[idx] = if (tq > EPS) (ap * bq + bp * aq) / tq else 0.5 * (bp + ap)
                    binanceBookValid[idx] = true
                    binanceBookTsMs[idx] = receivedAtMs
                }
            }
            AsciiByteScanner.MSG_BINANCE_AGG_TRADE -> {
                binanceBookTsMs[idx] = receivedAtMs
            }
            AsciiByteScanner.MSG_MEXC_BOOK_TICKER -> {
                if (shadowBridge.hotCrossedBook() != 0) {
                    mexcBookValid[idx] = false
                    staleReason[idx] = "CROSSED_BOOK_SHIELD"
                    crossedShieldCount++
                    makerExecutor.cancelRestingOrder(sym, "CROSSED_BOOK_SHIELD", isAdverse = false, nowMs = receivedAtMs)
                    shadowLastBidPx[idx] = 0.0
                    shadowLastQty[idx] = 0.0
                    emitImmediateQuotesAndPositions(receivedAtMs)
                    wsHub?.triggerDepthResync(idx)
                } else {
                    val bp = shadowBridge.hotBidPx()
                    val ap = shadowBridge.hotAskPx()
                    val bq = shadowBridge.hotBidQty()
                    val aq = shadowBridge.hotAskQty()
                    bestBidPrice[idx] = bp
                    bestBidQty[idx] = bq
                    bestAskPrice[idx] = ap
                    bestAskQty[idx] = aq
                    latestMidPrices[idx] = 0.5 * (bp + ap)
                    mexcBookValid[idx] = true
                    mexcBookTsMs[idx] = receivedAtMs
                    staleReason[idx] = null
                    lastRejectCode[idx] = shadowBridge.hotRejectCode()
                    if (makerExecutor.hasActiveOrdersForSymbol(sym)) {
                        val sliceDepth = populateSliceWithLiveBbo(idx, bp, bq, ap, aq)
                        makerExecutor.onBookUpdate(
                            symbol = sym,
                            bidPrices = sliceBidPrices,
                            bidQtys = sliceBidQtys,
                            askPrices = sliceAskPrices,
                            askQtys = sliceAskQtys,
                            depthCount = sliceDepth,
                            rules = rules,
                            timestampMs = receivedAtMs,
                            quoteTtlMs = 3_500L,
                        )
                    }
                    if (proactiveShieldActive && (makerExecutor.activeOrderSymbolMask and (1 shl idx)) != 0) {
                        pullExposedMakerBuyIfShielded(idx, sym, receivedAtMs)
                    }
                    if (act != NativeKernelBridge.ACTION_NONE) {
                        dispatchNativeActionHot(
                            idx = idx,
                            sym = sym,
                            rules = rules,
                            action = act,
                            execPx = shadowBridge.hotExecPx(),
                            execQty = shadowBridge.hotExecQty(),
                            bPrice = bp,
                            bQty = bq,
                            aPrice = ap,
                            aQty = aq,
                            nowMs = receivedAtMs,
                        )
                    }
                }
            }
            AsciiByteScanner.MSG_MEXC_DEAL -> {
                val count = shadowBridge.hotDealCount().coerceIn(0, 16)
                if (makerExecutor.hasActiveOrdersForSymbol(sym)) {
                    val tradePx0 = shadowBridge.hotTradePx()
                    val mid = if (latestMidPrices[idx] > 0.0) latestMidPrices[idx] else tradePx0
                    if (count <= 1) {
                        val fill = makerExecutor.onMexcTradePrint(
                            symbol = sym,
                            tradePrice = tradePx0,
                            tradeAmount = shadowBridge.hotTradeQty(),
                            isBuyAggressor = shadowBridge.hotIsBuyAggressor(),
                            timestampMs = receivedAtMs,
                            rules = rules,
                            atr1m = null,
                            midPriceAtFill = mid,
                            quoteTtlMs = 3_500L,
                        )
                        if (fill != null) handleNativeExecutedTradeEvent(fill, idx, receivedAtMs)
                    } else {
                        for (d in 0 until count) {
                            val fill = makerExecutor.onMexcTradePrint(
                                symbol = sym,
                                tradePrice = shadowBridge.hotDealPx(d),
                                tradeAmount = shadowBridge.hotDealQty(d),
                                isBuyAggressor = shadowBridge.hotDealIsBuy(d),
                                timestampMs = receivedAtMs,
                                rules = rules,
                                atr1m = null,
                                midPriceAtFill = mid,
                                quoteTtlMs = 3_500L,
                            )
                            if (fill != null) handleNativeExecutedTradeEvent(fill, idx, receivedAtMs)
                        }
                    }
                }
            }
        }
        val parseNs = shadowBridge.hotStageParseNs().coerceAtLeast(0L)
        val microNs = shadowBridge.hotStageMicroNs().coerceAtLeast(0L)
        val graphNs = shadowBridge.hotStageGraphNs().coerceAtLeast(0L)
        val contNs = shadowBridge.hotStageContinuumNs().coerceAtLeast(0L)
        val riskNs = shadowBridge.hotStageRiskNs().coerceAtLeast(0L)
        val kellyNs = shadowBridge.hotStageKellyNs().coerceAtLeast(0L)
        val exitNs = shadowBridge.hotStageExitNs().coerceAtLeast(0L)
        val execNs = shadowBridge.hotStageExecNs().coerceAtLeast(0L)
        val hotTotalNs = shadowBridge.hotHotTotalNs().coerceAtLeast(0L)
        stageProfiler.recordStageNs(StageProfiler.STAGE_FEED_PARSE, parseNs)
        when (msgType) {
            AsciiByteScanner.MSG_MEXC_BOOK_TICKER -> {
                if (microNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_MICROSTRUCTURE, microNs)
                if (graphNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_SECTOR_ROTATION, graphNs)
                val effContNs = if (contNs > 0L) contNs else graphNs
                if (effContNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_CONTINUUM_SIGNAL, effContNs)
                val effRiskNs = if (kellyNs > 0L) kellyNs else riskNs
                if (effRiskNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_RISK_KELLY, effRiskNs)
                if (exitNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_EXIT_CONTROL, exitNs)
                if (execNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_MAKER_EXECUTION, execNs)
            }
            AsciiByteScanner.MSG_BINANCE_BOOK_TICKER -> {
                if (microNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_MICROSTRUCTURE, microNs)
            }
            AsciiByteScanner.MSG_BINANCE_AGG_TRADE,
            AsciiByteScanner.MSG_MEXC_DEAL -> {
                if (riskNs > 0L) stageProfiler.recordStageNs(StageProfiler.STAGE_RISK_KELLY, riskNs)
            }
        }
        val fallbackKernelNs = (tKernelNs - tStartNs).coerceAtLeast(0L)
        stageProfiler.recordStageNs(
            StageProfiler.STAGE_TICK_TOTAL,
            if (hotTotalNs > 0L) hotTotalNs else fallbackKernelNs,
        )
        snapshotDirty = true
    }

    private fun pullExposedMakerBuyIfShielded(idx: Int, sym: String, nowMs: Long): Boolean {
        if (!proactiveShieldActive) return false
        val activeBuy = makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY) ?: return false
        if (activeBuy.state == OrderLifecycleState.PENDING_CANCEL) return false
        makerExecutor.cancelRestingBuyOrder(sym, "WIFI_PROACTIVE_SHIELD", isAdverse = false, nowMs = nowMs)
        shadowLastBidPx[idx] = 0.0
        shadowLastQty[idx] = 0.0
        if (useNativeVerticalPrimary) {
            shadowBridge.onExternalOrderCancel(idx)
            shadowBridge.syncAccountBalances(makerExecutor.getFreeUsdt(), makerExecutor.getLockedOrderUsdt())
        }
        lastRejectCode[idx] = REJECT_WIFI_SHIELD
        recordHotAndNdjson(
            nowMs = nowMs,
            idx = idx,
            side = ExecutionLogRingBuffer.SIDE_BUY,
            orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
            actionCode = ExecutionLogRingBuffer.ACTION_STALE_CANCEL,
            price = activeBuy.orderPrice,
            qty = activeBuy.amount - activeBuy.filled,
            subCode = ExecutionLogRingBuffer.SUB_NONE,
        )
        emitImmediateQuotesAndPositions(nowMs)
        return true
    }

    private fun pullAllExposedMakerBuysOnShield(nowMs: Long) {
        if (!proactiveShieldActive) return
        val mask = makerExecutor.activeOrderSymbolMask
        if (mask == 0) return
        for (i in 0 until N) {
            if ((mask and (1 shl i)) != 0) {
                pullExposedMakerBuyIfShielded(i, SovereignConfig.TRADING_PAIRS[i], nowMs)
            }
        }
    }

    fun retryRootOptimization() {
        rootOptimizer?.retryRootOptimization()
    }

    private fun buildHardwareTelemetrySnapshot(): HardwareTelemetryState {
        val link = networkLinkMonitor?.linkHealthState
        val root = rootOptimizer?.status
        val shield = proactiveShieldActive
        return HardwareTelemetryState(
            hasWifiTelemetry = link?.hasTelemetrySample == true,
            wifiConnected = link?.wifiConnected == true,
            is5Ghz = link?.is5Ghz == true,
            rssiDbm = link?.rssiDbm ?: 0,
            linkSpeedMbps = link?.linkSpeedMbps ?: 0,
            rxDropDelta = link?.rxDropDelta ?: 0L,
            maxTempC = link?.maxTempC ?: 0.0,
            rootAvailable = root?.rootAvailable == true,
            rootOptimized = root?.rootOptimized == true,
            a76Pinned = root?.a76Pinned == true,
            powerSaveOff = root?.powerSaveOff == true,
            proactiveShieldActive = shield,
            shieldReason = if (shield && link?.shieldReason == null) "WIFI_PROACTIVE_SHIELD" else link?.shieldReason,
            congestionControl = root?.congestionControl ?: "cubic",
            wifiLockHeld = root?.wifiLockHeld == true,
            wakeLockHeld = root?.wakeLockHeld == true,
            lastRootError = root?.lastError,
        )
    }

    private fun dispatchNativeActionHot(
        idx: Int,
        sym: String,
        rules: SymbolRules,
        action: Int,
        execPx: Double,
        execQty: Double,
        bPrice: Double,
        bQty: Double,
        aPrice: Double,
        aQty: Double,
        nowMs: Long,
    ) {
        when (action) {
            NativeKernelBridge.ACTION_CANCEL_BUY -> {
                val activeBuy = makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY)
                val rejCodeNow = if (shadowBridge.isZeroCopyBound) shadowBridge.hotRejectCode() else lastRejectCode[idx]
                lastRejectCode[idx] = rejCodeNow
                if (activeBuy != null && activeBuy.state != OrderLifecycleState.PENDING_CANCEL) {
                    val leadBps = shadowBridge.hotLeadDeltaBps()
                    val ofiVal = shadowBridge.hotOfiNorm()
                    val pToxVal = shadowBridge.hotPHatTox()
                    val isTtlCancel = rejCodeNow == REJECT_BUY_TTL_EXPIRED
                    val isRunawayCancel = rejCodeNow == REJECT_UPWARD_RUNAWAY
                    val isAdverse = !isTtlCancel && !isRunawayCancel
                    val reasonStr = when {
                        isTtlCancel -> "BUY_TTL_EXPIRED"
                        isRunawayCancel -> "UPWARD_RUNAWAY"
                        else -> "NEON_TOXIC_CANCEL"
                    }
                    val (subCode, metricBps) = when {
                        isTtlCancel ->
                            ExecutionLogRingBuffer.SUB_CANCEL_TTL to max(0L, nowMs - activeBuy.createdAtMs).toDouble()
                        isRunawayCancel ->
                            ExecutionLogRingBuffer.SUB_CANCEL_QUEUE to (
                                if (activeBuy.orderPrice > 0.0 && bPrice > activeBuy.orderPrice) {
                                    ((bPrice - activeBuy.orderPrice) / activeBuy.orderPrice) * 1e4
                                } else {
                                    0.0
                                }
                            )
                        rejCodeNow == REJECT_LEAD_NOT_POSITIVE ->
                            ExecutionLogRingBuffer.SUB_CANCEL_LEAD to leadBps
                        ofiVal < -0.35 ->
                            ExecutionLogRingBuffer.SUB_CANCEL_FLOW_FLIP to ofiVal
                        pToxVal > 0.40 ->
                            ExecutionLogRingBuffer.SUB_CANCEL_HAZARD to pToxVal
                        else ->
                            ExecutionLogRingBuffer.SUB_NONE to leadBps
                    }
                    makerExecutor.cancelRestingOrder(sym, reasonStr, isAdverse = isAdverse, nowMs = nowMs)
                    shadowLastBidPx[idx] = 0.0
                    shadowLastQty[idx] = 0.0
                    if (isAdverse) pairAdverseCancelCount[idx]++
                    recordHotAndNdjson(
                        nowMs = nowMs,
                        idx = idx,
                        side = ExecutionLogRingBuffer.SIDE_BUY,
                        orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                        actionCode = if (isAdverse) {
                            ExecutionLogRingBuffer.ACTION_ADVERSE_CANCEL
                        } else {
                            ExecutionLogRingBuffer.ACTION_STALE_CANCEL
                        },
                        price = activeBuy.orderPrice,
                        qty = activeBuy.amount - activeBuy.filled,
                        metricBps = metricBps,
                        subCode = subCode,
                    )
                    emitImmediateQuotesAndPositions(nowMs)
                } else if (activeBuy == null) {
                    shadowBridge.onExternalOrderCancel(idx)
                }
                shadowBridge.syncAccountBalances(makerExecutor.getFreeUsdt(), makerExecutor.getLockedOrderUsdt())
            }
            NativeKernelBridge.ACTION_PLACE_MAKER_BUY,
            NativeKernelBridge.ACTION_MODIFY_MAKER_BUY -> {
                if (proactiveShieldActive) {
                    pullExposedMakerBuyIfShielded(idx, sym, nowMs)
                    lastRejectCode[idx] = REJECT_WIFI_SHIELD
                    return
                }
                if (!apiCredentials.paperTrading && nowMs < restCooldownUntilMs) {
                    lastRejectCode[idx] = REJECT_ESCROW_GUARD
                    return
                }
                val activeBuy = makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY)
                if (action == NativeKernelBridge.ACTION_MODIFY_MAKER_BUY && activeBuy != null &&
                    execPx > 0.0 && execPx <= activeBuy.orderPrice - rules.tickSize * 0.5
                ) {
                    makerExecutor.cancelRestingOrder(sym, "NEON_REPRICE_DOWN", isAdverse = false, nowMs = nowMs, isBenignRequote = true)
                    recordHotAndNdjson(
                        nowMs = nowMs,
                        idx = idx,
                        side = ExecutionLogRingBuffer.SIDE_BUY,
                        orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                        actionCode = ExecutionLogRingBuffer.ACTION_BENIGN_REQUOTE,
                        price = activeBuy.orderPrice,
                        qty = activeBuy.amount,
                    )
                }
                val activeBuyAfterCancel = makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY)
                if ((activeBuyAfterCancel == null || activeBuyAfterCancel.state == OrderLifecycleState.PENDING_CANCEL) &&
                    makerExecutor.getPosition(sym) == null
                ) {
                    val targetBid = if (execPx > 0.0 && execPx <= bPrice) execPx else bPrice
                    val notional = max(rules.minNotional, targetBid * max(0.0, execQty))
                    val nativeNonce = shadowBridge.hotBidNonce().takeIf { it > 0L }
                    val placed = makerExecutor.placeMakerBuy(
                        symbol = sym,
                        bestBid = targetBid,
                        bestAsk = aPrice,
                        notionalUsdt = notional,
                        rules = rules,
                        bookQtyAtOrderPrice = bQty,
                        nowMs = nowMs,
                        reason = "NEON_AS_MAKER",
                        latestPrices = latestMidPrices,
                        quoteTtlMs = 3_500L,
                        overrideNonce = nativeNonce,
                        liveBestBid = bPrice,
                        liveBestAsk = aPrice,
                    )
                    if (placed != null) {
                        pairOrderCount[idx]++
                        lastRejectCode[idx] = REJECT_NONE
                        lastRejectReason[idx] = null
                        shadowLastBidPx[idx] = placed.orderPrice
                        shadowLastQty[idx] = placed.amount
                        shadowBridge.setOwnOrder(idx, placed.orderPrice, placed.amount, 0.0, 0.0)
                        shadowBridge.syncAccountBalances(makerExecutor.getFreeUsdt(), makerExecutor.getLockedOrderUsdt())
                        recordHotAndNdjson(
                            nowMs = nowMs,
                            idx = idx,
                            side = ExecutionLogRingBuffer.SIDE_BUY,
                            orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                            actionCode = ExecutionLogRingBuffer.ACTION_QUOTE_PLACED,
                            price = placed.orderPrice,
                            qty = placed.amount,
                        )
                        emitImmediateQuotesAndPositions(nowMs)
                    } else if (makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY)?.state != OrderLifecycleState.PENDING_CANCEL) {
                        shadowLastBidPx[idx] = 0.0
                        shadowLastQty[idx] = 0.0
                        shadowBridge.setOwnOrder(idx, 0.0, 0.0, 0.0, 0.0)
                        shadowBridge.syncAccountBalances(makerExecutor.getFreeUsdt(), makerExecutor.getLockedOrderUsdt())
                        val nativeRej = shadowBridge.hotRejectCode()
                        lastRejectCode[idx] = if (nativeRej != REJECT_NONE) {
                            nativeRej
                        } else {
                            makerExecutor.getHotAccountScalars(latestMidPrices, accountScalarsScratch, nowMs = nowMs)
                            when {
                                makerExecutor.getActiveSlotSymbolsCount() >= accountScalarsScratch.maxSlots -> REJECT_MAX_SLOTS_REACHED
                                makerExecutor.getFreeUsdt() < rules.minNotional - 1e-9 -> REJECT_ESCROW_GUARD
                                else -> REJECT_MIN_NOTIONAL
                            }
                        }
                    }
                }
            }
            NativeKernelBridge.ACTION_PLACE_MAKER_SELL,
            NativeKernelBridge.ACTION_MODIFY_MAKER_SELL -> {
                val pos = makerExecutor.getPosition(sym)
                if (pos == null) {
                    shadowBridge.setOwnOrder(idx, 0.0, 0.0, 0.0, 0.0)
                    return
                }
                val heldMs = max(0L, nowMs - pos.openedAtMs)
                val feeGuardAsk = if (pos.avgEntryPrice > 0.0) {
                    com.sovereign.protocol.core.MathUtils.roundToTick(
                        pos.avgEntryPrice * (1.0 + SpoofProofConstants.EXIT_FEE_GUARD_RATIO),
                        rules.tickSize,
                        com.sovereign.protocol.core.MathUtils.TickRoundMode.CEIL,
                    )
                } else 0.0
                val guardedExecPx = if (heldMs < SpoofProofConstants.MIN_HOLD_BEFORE_EXIT_MS && feeGuardAsk > 0.0) {
                    max(execPx, feeGuardAsk)
                } else {
                    execPx
                }
                val activeSell = makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.SELL)
                val nativeAskNonce = shadowBridge.hotAskNonce().takeIf { it > 0L }
                val maxSlBreached = pos.avgEntryPrice > 0.0 &&
                    bPrice <= pos.avgEntryPrice * (1.0 - SpoofProofConstants.MAX_STOP_LOSS_RATIO) + 1e-12
                val askCooldownElapsed = maxSlBreached ||
                    lastAskRepriceMs[idx] <= 0L ||
                    (nowMs - lastAskRepriceMs[idx]) >= 1_500L
                val steppedExecPx = if (activeSell != null && !maxSlBreached && rules.tickSize > 0.0) {
                    max(
                        guardedExecPx,
                        com.sovereign.protocol.core.MathUtils.roundToTick(
                            max(bPrice + rules.tickSize, activeSell.orderPrice - rules.tickSize),
                            rules.tickSize,
                            com.sovereign.protocol.core.MathUtils.TickRoundMode.CEIL,
                        ),
                    )
                } else {
                    guardedExecPx
                }
                if (action == NativeKernelBridge.ACTION_MODIFY_MAKER_SELL && activeSell != null &&
                    askCooldownElapsed &&
                    steppedExecPx > bPrice + rules.tickSize * 0.5 &&
                    activeSell.orderPrice > steppedExecPx + rules.tickSize * 0.5
                ) {
                    makerExecutor.cancelRestingOrder(sym, "NEON_EXIT_RATCHET", isAdverse = false, nowMs = nowMs, isBenignRequote = true)
                    val replaced = makerExecutor.placeMakerSell(
                        symbol = sym,
                        bestBid = bPrice,
                        bestAsk = aPrice,
                        rules = rules,
                        bookQtyAtOrderPrice = aQty,
                        nowMs = nowMs,
                        reason = "NEON_OU_PULSE_RATCHET",
                        explicitOrderPrice = steppedExecPx,
                        microPrice = aPrice,
                        quoteTtlMs = 3_500L,
                        overrideNonce = nativeAskNonce,
                    )
                    if (replaced != null) {
                        lastAskRepriceMs[idx] = nowMs
                        shadowLastAskPx[idx] = replaced.orderPrice
                        shadowBridge.setOwnOrder(idx, 0.0, 0.0, replaced.orderPrice, replaced.amount)
                        recordHotAndNdjson(
                            nowMs = nowMs,
                            idx = idx,
                            side = ExecutionLogRingBuffer.SIDE_SELL,
                            orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                            actionCode = ExecutionLogRingBuffer.ACTION_EXIT_REQUOTE,
                            price = replaced.orderPrice,
                            qty = replaced.amount,
                        )
                        emitImmediateQuotesAndPositions(nowMs)
                    }
                } else if (activeSell == null || activeSell.state == OrderLifecycleState.PENDING_CANCEL) {
                    val sold = makerExecutor.placeMakerSell(
                        symbol = sym,
                        bestBid = bPrice,
                        bestAsk = aPrice,
                        rules = rules,
                        bookQtyAtOrderPrice = aQty,
                        nowMs = nowMs,
                        reason = "NEON_OU_PULSE_EXIT",
                        explicitOrderPrice = guardedExecPx.takeIf { it > bPrice },
                        microPrice = aPrice,
                        quoteTtlMs = 3_500L,
                        overrideNonce = nativeAskNonce,
                    )
                    if (sold != null) {
                        lastAskRepriceMs[idx] = nowMs
                        shadowLastAskPx[idx] = sold.orderPrice
                        shadowBridge.setOwnOrder(idx, 0.0, 0.0, sold.orderPrice, sold.amount)
                        recordHotAndNdjson(
                            nowMs = nowMs,
                            idx = idx,
                            side = ExecutionLogRingBuffer.SIDE_SELL,
                            orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                            actionCode = ExecutionLogRingBuffer.ACTION_EXIT_REQUOTE,
                            price = sold.orderPrice,
                            qty = sold.amount,
                        )
                        emitImmediateQuotesAndPositions(nowMs)
                    }
                }
            }
            NativeKernelBridge.ACTION_COLLAR_IOC_EXIT -> {
                if (!makerExecutor.isCircuitBreakerTriggered()) {
                    val cbEvents = makerExecutor.triggerCircuitBreaker(
                        latestPrices = latestMidPrices,
                        nowMs = nowMs,
                        reason = "NEON_3PCT_CIRCUIT_BREAKER",
                    )
                    for (ev in cbEvents) {
                        val eIdx = SovereignConfig.symbolIndexOf(ev.symbol)
                        if (eIdx >= 0) handleExecutedTradeEvent(ev, eIdx, nowMs)
                    }
                    addEvent("NEON Kernel 3.00% Circuit Breaker triggered")
                }
            }
        }
    }

    private fun handleNativeExecutedTradeEvent(ev: ExecutedTradeEvent, idx: Int, nowMs: Long) {
        val nowNs = nowMs * 1_000_000L
        shadowBridge.simulateFill(idx, ev.side == OrderSide.BUY, ev.price, ev.amount, nowNs)
        handleExecutedTradeEvent(ev, idx, nowMs)
        val postPos = makerExecutor.getPosition(ev.symbol)
        if (ev.side == OrderSide.SELL && postPos == null &&
            makerExecutor.getActiveOrderForSymbolSide(ev.symbol, OrderSide.SELL) == null
        ) {
            lastAskRepriceMs[idx] = 0L
            shadowBridge.setOwnOrder(idx, 0.0, 0.0, 0.0, 0.0)
        }
        shadowBridge.reconcilePositionSsot(
            freeUsdt = makerExecutor.getFreeUsdt(),
            lockedUsdt = makerExecutor.getLockedOrderUsdt(),
            symIdx = idx,
            invQty = postPos?.quantity ?: 0.0,
            invCostUsdt = postPos?.totalCostUsdt ?: 0.0,
            nowNs = nowNs,
        )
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
        val isTier1 = (idx == SovereignConfig.BTC_INDEX || idx == SovereignConfig.ETH_INDEX)
        if (!bidPrices[0].isFinite() || !askPrices[0].isFinite() || bidPrices[0] <= 0.0 || askPrices[0] <= 0.0 ||
            bidPrices[0] > askPrices[0] || (!isTier1 && bidPrices[0] == askPrices[0])
        ) return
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
        latestMidPrices[idx] = 0.5 * (b1P + a1P)

        if (proactiveShieldActive && (makerExecutor.activeOrderSymbolMask and (1 shl idx)) != 0) {
            pullExposedMakerBuyIfShielded(idx, SovereignConfig.TRADING_PAIRS[idx], receivedAtMs)
        }

        if (useNativeVerticalPrimary) {
            syncNativeFlags(receivedAtMs)
            val zc = shadowBridge.isZeroCopyBound
            val act = if (zc) {
                shadowBridge.onMexcBookZeroCopy(idx, b1P, b1Q, a1P, a1Q, receivedAtMs * 1_000_000L)
            } else {
                shadowBridge.onMexcBook(idx, b1P, b1Q, a1P, a1Q, receivedAtMs * 1_000_000L)
            }
            val execPx = if (zc) shadowBridge.hotExecPx() else b1P
            val execQty = if (zc) shadowBridge.hotExecQty() else 0.0
            if (act != NativeKernelBridge.ACTION_NONE) {
                dispatchNativeActionHot(
                    idx = idx,
                    sym = SovereignConfig.TRADING_PAIRS[idx],
                    rules = symbolRules[idx],
                    action = act,
                    execPx = execPx,
                    execQty = execQty,
                    bPrice = b1P,
                    bQty = b1Q,
                    aPrice = a1P,
                    aQty = a1Q,
                    nowMs = receivedAtMs,
                )
            }
            snapshotDirty = true
            return
        }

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
        recordProfiler: Boolean = true,
    ) {
        val isTier1 = (idx == SovereignConfig.BTC_INDEX || idx == SovereignConfig.ETH_INDEX)
        if (bPrice <= 0.0 || aPrice <= 0.0 || bPrice > aPrice || (!isTier1 && bPrice == aPrice)) {
            binanceBookValid[idx] = false
            if (recordProfiler) {
                stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, System.nanoTime() - tStartNs)
            }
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

        if (shadowModeEnabled && shadowBridge.isAvailable) {
            shadowBridge.onBinanceBook(idx, bPrice, bQty, aPrice, aQty, nowMs * 1_000_000L)
        }

        if (recordProfiler) {
            val tMicroEnd = System.nanoTime()
            stageProfiler.recordStageNs(StageProfiler.STAGE_MICROSTRUCTURE, tMicroEnd - tParseNs)
            stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tMicroEnd - tStartNs)
        }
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
        recordProfiler: Boolean = true,
    ) {
        val sym = SovereignConfig.TRADING_PAIRS[idx]
        // Android Translation Guard #2: CROSSED_BOOK_SHIELD (Tier-1 permits locked bPrice == aPrice)
        val isTier1 = (idx == SovereignConfig.BTC_INDEX || idx == SovereignConfig.ETH_INDEX)
        if (!bPrice.isFinite() || !aPrice.isFinite() || bPrice <= 0.0 || aPrice <= 0.0 || bPrice > aPrice || (!isTier1 && bPrice == aPrice)) {
            mexcBookValid[idx] = false
            staleReason[idx] = "CROSSED_BOOK_SHIELD"
            crossedShieldCount++
            makerExecutor.cancelRestingOrder(sym, "CROSSED_BOOK_SHIELD", isAdverse = false, nowMs = nowMs)
            shadowLastBidPx[idx] = 0.0
            shadowLastQty[idx] = 0.0
            emitImmediateQuotesAndPositions(nowMs)
            wsHub?.triggerDepthResync(idx)
            if (recordProfiler) {
                stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, System.nanoTime() - tStartNs)
            }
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

        val hDecay = hawkesBank.decayAt(idx, nowMs)
        val lamB = hawkesBank.getLambdaBuyFromDecay(idx, hDecay)
        val lamS = hawkesBank.getLambdaSellFromDecay(idx, hDecay)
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
        val mexcLogMicro = kalmanBank.lastObsLogPrice[idx]
        val hasLead = binanceFresh && binanceMicroPrice[idx] > 0.0
        val binLogMicro = if (hasLead) {
            val cachedBinLog = kalmanBank.lastObsLogPrice[leadSlot]
            if (cachedBinLog != 0.0) cachedBinLog else ln(binanceMicroPrice[idx])
        } else 0.0
        val leadDeltaBps = if (hasLead) {
            (binLogMicro - basisBank.getBasisDelta(idx) - mexcLogMicro) * 1e4
        } else 0.0
        val hawkesTotal = lamB + lamS
        val hRatio = if (hawkesTotal > EPS) clip((lamB - lamS) / hawkesTotal, -1.0, 1.0) else 0.0
        val velZNow = kalmanBank.getVelocityZScore(idx)

        val supParamsNow = slowSupervisor.getAdaptiveParams()
        adaptiveBank.update(
            idx = idx,
            midPrice = mid,
            spreadBps = spreadBps,
            kalmanInnovation = kalmanBank.lastInnovation[idx],
            kalmanVelocityZ = velZNow,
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
            supervisor = supParamsNow,
        )
        barBank.evaluateInto(idx, mid, adaptiveBank.rhoSigma[idx])
        lastSqueezeIntensity[idx] = barBank.squeezeIntensity[idx]

        // Notify MakerExecutor queue tracker with L1/depth slice (zero allocation) only when active orders exist
        if (makerExecutor.hasActiveOrdersForSymbol(sym)) {
            if (dCount <= 1) {
                sliceBidPrices[0] = bPrice
                sliceBidQtys[0] = bQty
                sliceAskPrices[0] = aPrice
                sliceAskQtys[0] = aQty
            } else {
                copyDepthSlice(idx)
            }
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
        }

        val tMicroNs = System.nanoTime()
        if (recordProfiler) {
            stageProfiler.recordStageNs(StageProfiler.STAGE_MICROSTRUCTURE, tMicroNs - tParseNs)
        }

        // STAGE 2: Sector Rotation (Tiered: genuinely buy-ready > tradeable > spread/cooldown blocked)
        val spreadNow = stoikovBank.spread[idx]
        val supEntropy = lastOrderflowEntropy[idx].toFloat()
        val sellImb = if (hawkesTotal > EPS) max(0.0, (lamS - lamB) / hawkesTotal) else max(0.0, -ofiBank.normalizedOfi[idx])
        val vpinProxyF = SovereignTelemetryConfig.clampUnit(
            max(sellImb, max(ofiBank.spoofScore[idx], lastLiquidityVacuum[idx])).toFloat(),
        )
        lastVpinProxy[idx] = vpinProxyF
        val phiOuF = SovereignTelemetryConfig.derivePhiOuProxy(
            supervisorRegime = supParamsNow.regime,
            macroRegime = barBank.regime[idx],
            trendElasticity = barBank.trendElasticity[idx],
        )
        lastPhiOu[idx] = phiOuF
        val entryRegimeNow = SovereignTelemetryConfig.classifyKotlinEntryRegime(
            supervisorRegime = supParamsNow.regime,
            macroRegime = barBank.regime[idx],
            toxicVeto = ofiBank.spoofBlocked[idx],
            phiOu = phiOuF,
        )
        lastEntryRegimeCode[idx] = entryRegimeNow.code
        val leadGateNow = SovereignTelemetryConfig.isRangingLeadDriftPermitted(
            regime = entryRegimeNow,
            leadDriftBps = leadDeltaBps.toFloat(),
            vpin = vpinProxyF,
            ofiNorm = curOfiEma.toFloat(),
            effectiveLeadFloorBpsOut = lastEffectiveLeadFloorBps,
            symIdx = idx,
        )
        val ofiLeadCleanNow = (curOfiEma >= -0.04) && (!hasLead || forceTradeMode || leadGateNow)

        val spreadTradeableNow = SovereignTelemetryConfig.evaluateSpreadEntryGateForSymbol(
            symIdx = idx,
            bestBid = bPrice,
            bestAsk = aPrice,
            tickSize = rules.tickSize,
            vpin = vpinProxyF,
            flowEntropy = supEntropy,
            phiOu = phiOuF,
            dynamicMinSpreadBpsOut = lastDynamicMinSpreadBps,
            ofiLeadClean = ofiLeadCleanNow,
        )
        val cooldownFreeNow = !makerExecutor.isInPostExitCooldown(sym, nowMs) &&
            !makerExecutor.isInCancelBackoff(sym, nowMs) &&
            !makerExecutor.isInSymbolLossCooldown(sym, nowMs)
        val tradeableNow = spreadTradeableNow && cooldownFreeNow
        val notBlacklistedNow = (supParamsNow.pairBlacklistMask and (1 shl idx)) == 0 && supParamsNow.regime != SupervisorRegime.TOXIC_HALT
        val btcVelZNow = if (idx == SovereignConfig.BTC_INDEX) velZNow else kalmanBank.getVelocityZScore(SovereignConfig.BTC_INDEX)
        val hasBtcDriftNow = isBinanceFresh(SovereignConfig.BTC_INDEX, nowMs) &&
            binanceMicroPrice[SovereignConfig.BTC_INDEX] > 0.0 &&
            stoikovBank.microPrice[SovereignConfig.BTC_INDEX] > 0.0
        val btcDriftBpsNow = if (hasBtcDriftNow) {
            if (idx == SovereignConfig.BTC_INDEX && hasLead) leadDeltaBps
            else {
                val btcBinLog = kalmanBank.lastObsLogPrice[N + SovereignConfig.BTC_INDEX]
                val btcMexcLog = kalmanBank.lastObsLogPrice[SovereignConfig.BTC_INDEX]
                ((if (btcBinLog != 0.0) btcBinLog else ln(binanceMicroPrice[SovereignConfig.BTC_INDEX])) -
                    basisBank.getBasisDelta(SovereignConfig.BTC_INDEX) -
                    (if (btcMexcLog != 0.0) btcMexcLog else ln(stoikovBank.microPrice[SovereignConfig.BTC_INDEX]))) * 1e4
            }
        } else 0.0

        tickCacheIdx = idx
        tickCacheNowMs = nowMs
        tickBinanceFresh = binanceFresh
        tickHasLead = hasLead
        tickLeadDeltaBps = leadDeltaBps
        tickHRatio = hRatio
        tickHawkesTotal = hawkesTotal
        tickVelZ = velZNow
        tickBtcVelZ = btcVelZNow
        tickHasBtcDrift = hasBtcDriftNow
        tickBtcDriftBps = btcDriftBpsNow

        val btcOkNow = btcVelZNow >= -0.55 && (!hasBtcDriftNow || btcDriftBpsNow >= -8.0)
        val nonToxicNow = notBlacklistedNow &&
            !ofiBank.spoofBlocked[idx] &&
            ofiBank.spoofScore[idx] <= 0.35 &&
            adaptiveBank.hBuy[idx] < adaptiveBank.hBuyEntryGate[idx]
        val binVelZNow = if (hasLead) kalmanBank.getVelocityZScore(N + idx) else 0.0
        val leadAlignedNow = !hasLead || forceTradeMode ||
            (entryRegimeNow == EntryGateRegime.RANGING && leadDeltaBps >= lastEffectiveLeadFloorBps[idx]) ||
            leadDeltaBps >= 0.20 ||
            (leadDeltaBps >= -0.35 && binVelZNow >= 0.15)
        val flowAlignedNow = curOfiEma >= adaptiveBank.ofiGate[idx] * 0.4 &&
            curOfiEma >= 0.05 &&
            hRatio >= -0.10 &&
            velZNow >= -0.20
        val scoreReadyNow = !lastContinuumEvaluated[idx] ||
            lastContinuumApproved[idx] ||
            (curOfiEma >= adaptiveBank.ofiGate[idx] && lastContinuumScore[idx] >= lastContinuumThreshold[idx])
        val buyReadyNow = tradeableNow && btcOkNow && nonToxicNow && leadAlignedNow && (lastContinuumApproved[idx] || (flowAlignedNow && scoreReadyNow))
        sectorEngine.setPairReadiness(idx, tradeableNow, buyReadyNow)
        sectorEngine.onMidPrice(idx, mid, nowMs, curOfiEma)
        sectorEngine.maybeRecompute(nowMs)
        sectorEngine.checkCalmMarketRecovery(idx, adaptiveBank.rhoSigma[idx], ofiBank.spoofScore[idx], curOfiEma, nowMs)
        val riskOffNow = sectorEngine.riskOffActive
        if (riskOffNow && !prevRiskOffActive[idx]) {
            lastSellFlushMs[idx] = nowMs
        }
        prevRiskOffActive[idx] = riskOffNow

        val tSectorNs = System.nanoTime()
        if (recordProfiler) {
            stageProfiler.recordStageNs(StageProfiler.STAGE_SECTOR_ROTATION, tSectorNs - tMicroNs)
        }

        runDecisionAndExecutionHot(idx, nowMs, tStartNs, tSectorNs, isBookTick = true, recordProfiler = recordProfiler)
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

        if (shadowModeEnabled && shadowBridge.isAvailable) {
            val nowNs = nowMs * 1_000_000L
            shadowBridge.onTrade(idx, price, qty, isBuyAggressor, isBinance = false, nowNs = nowNs)
            val sBid = shadowLastBidPx[idx]
            val sQty = shadowLastQty[idx]
            if (sBid > 0.0 && sQty > 0.0 && !isBuyAggressor && price <= sBid + 1e-12 && shadowLastInvQty[idx] <= 0.0) {
                if (shadowBridge.simulateFill(idx, true, sBid, sQty, nowNs)) {
                    shadowLastInvQty[idx] = sQty
                    shadowLastBidPx[idx] = 0.0
                    shadowLastQty[idx] = 0.0
                }
            } else {
                val sAsk = shadowLastAskPx[idx]
                val sInv = shadowLastInvQty[idx]
                if (sAsk > 0.0 && sInv > 0.0 && isBuyAggressor && price >= sAsk - 1e-12) {
                    if (shadowBridge.simulateFill(idx, false, sAsk, sInv, nowNs)) {
                        shadowLastInvQty[idx] = 0.0
                        shadowLastAskPx[idx] = 0.0
                    }
                }
            }
            if (fill != null) {
                val symStr = SovereignConfig.TRADING_PAIRS[idx]
                val postPos = makerExecutor.getPosition(symStr)
                shadowBridge.reconcilePositionSsot(
                    freeUsdt = makerExecutor.getFreeUsdt(),
                    lockedUsdt = makerExecutor.getLockedOrderUsdt(),
                    symIdx = idx,
                    invQty = postPos?.quantity ?: 0.0,
                    invCostUsdt = postPos?.totalCostUsdt ?: 0.0,
                    nowNs = nowNs,
                )
            }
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
        recordProfiler: Boolean = true,
    ) {
        val sym = SovereignConfig.TRADING_PAIRS[idx]
        val rules = symbolRules[idx]
        val mid = latestMidPrices[idx]
        val bPrice = bestBidPrice[idx]
        val aPrice = bestAskPrice[idx]

        val pos = makerExecutor.getPosition(sym)
        if (!isBookTick && pos == null) {
            if (makerExecutor.getPositionsCollection().isEmpty()) {
                if (recordProfiler) {
                    stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, System.nanoTime() - tStartNs)
                }
                return
            }
        }

        // STAGE 6 (Pre-check): Risk, Kelly & 3.00% Circuit Breaker
        val tRiskStart = System.nanoTime()
        val supParams = evaluateRiskAndCircuitBreakerHot(idx, rules, mid, nowMs)
        val tRiskEnd = System.nanoTime()
        if (recordProfiler) {
            stageProfiler.recordStageNs(StageProfiler.STAGE_RISK_KELLY, tRiskEnd - tRiskStart)
        }

        // STAGE 5: Exit Control (Active Spot Inventory)
        if (pos != null) {
            evaluatePositionExitHot(idx, sym, pos, rules, bPrice, aPrice, mid, nowMs, slowSupervisor.getDiagnostics(), supParams)
        }
        val tExitEnd = System.nanoTime()
        if (recordProfiler) {
            stageProfiler.recordStageNs(StageProfiler.STAGE_EXIT_CONTROL, tExitEnd - tRiskEnd)
        }

        if (!isBookTick) {
            if (recordProfiler) {
                stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tExitEnd - tStartNs)
            }
            return
        }

        // STAGE 3: Continuum Conviction Signal
        val sig = evaluateContinuumSignalHot(idx, rules, bPrice, mid, nowMs)
        val tSigEnd = System.nanoTime()
        if (recordProfiler) {
            stageProfiler.recordStageNs(StageProfiler.STAGE_CONTINUUM_SIGNAL, tSigEnd - tExitEnd)
        }

        // STAGE 4: Maker Execution (Cancel/Manage Resting BUY or Enter New Spot Position)
        manageMakerExecutionHot(
            idx = idx,
            sym = sym,
            rules = rules,
            bPrice = bPrice,
            bQty = bestBidQty[idx],
            aPrice = aPrice,
            mid = mid,
            micro = stoikovBank.microPrice[idx],
            sig = sig,
            slPct = cachedSlPct,
            effectiveMaxSlots = cachedEffectiveMaxSlots,
            exposureCapRatio = cachedExposureCapRatio,
            convictionFactor = cachedConvictionFactor,
            supParams = supParams,
            existingPos = pos,
            hasLead = tickHasLead,
            leadDeltaBps = tickLeadDeltaBps,
            nowMs = nowMs,
        )

        if (shadowModeEnabled && shadowBridge.isAvailable) {
            syncShadowOnMexcBook(idx, bPrice, bestBidQty[idx], aPrice, bestAskQty[idx], rules, nowMs)
        }

        if (recordProfiler) {
            val tExecEnd = System.nanoTime()
            stageProfiler.recordStageNs(StageProfiler.STAGE_MAKER_EXECUTION, tExecEnd - tSigEnd)
            stageProfiler.recordStageNs(StageProfiler.STAGE_TICK_TOTAL, tExecEnd - tStartNs)
        }
    }

    private fun evaluateRiskAndCircuitBreakerHot(
        idx: Int,
        rules: SymbolRules,
        mid: Double,
        nowMs: Long,
    ): com.sovereign.protocol.quant.SupervisorParams {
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
            maxSlotsOverride = cachedEffectiveMaxSlots,
        )

        val closedTradesCountNow = makerExecutor.getTradeCount()
        val equityNow = accountScalarsScratch.totalEquityUsdt
        val needKellyRecompute = lastKellyEvalMs < 0L ||
            nowMs - lastKellyEvalMs >= 250L ||
            closedTradesCountNow != lastKellyTradeCount ||
            abs(equityNow - lastKellyEquityUsdt) >= 0.05 ||
            accountScalarsScratch.drawdownPct >= 2.5

        if (needKellyRecompute) {
            recomputeKellyBudgetHot(idx, rules, mid, nowMs, diag, pl, equityNow, closedTradesCountNow)
        }

        accountScalarsScratch.maxSlots = min(3, max(1, cachedEffectiveMaxSlots))
        updateSessionHarvestRatchet(equityNow, nowMs)

        if (!makerExecutor.isCircuitBreakerTriggered()) {
            val ddBreachedNow = equityNow > 0.0 &&
                kellyHarness.isDrawdownBreached(equityNow, accountScalarsScratch.peakEquityUsdt)
            if (ddBreachedNow) {
                if (kotlinCbBreachCount == 0) kotlinCbFirstBreachMs = nowMs
                kotlinCbBreachCount++
                val spanMs = max(0L, nowMs - kotlinCbFirstBreachMs)
                if (kotlinCbBreachCount >= 3 && spanMs >= 250L) {
                    kotlinCbBreachCount = 0
                    kotlinCbFirstBreachMs = 0L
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
            } else {
                kotlinCbBreachCount = 0
                kotlinCbFirstBreachMs = 0L
            }
        }
        return supParams
    }

    private fun recomputeKellyBudgetHot(
        idx: Int,
        rules: SymbolRules,
        mid: Double,
        nowMs: Long,
        diag: com.sovereign.protocol.ai.BayesianBrainDiagnostics,
        pl: MutableProfitLockStateHolder,
        equityNow: Double,
        closedTradesCountNow: Int,
    ) {
        val closedTradesList = makerExecutor.getClosedTrades()
        if (closedTradesCountNow != lastDualControlTradeCount) {
            cachedRollEdgeBoost = KellyMath.computeRollingEdgeBoost(closedTradesList)
            lastDualControlTradeCount = closedTradesCountNow
        }
        val dual = KellyMath.computeDualHorizonControlInto(
            equityUsdt = equityNow,
            peakEquityUsdt = accountScalarsScratch.peakEquityUsdt,
            lockedProfitFloorUsdt = pl.lockedProfitFloorUsdt,
            consecutiveLossStreak = pl.consecutiveLossStreak,
            uncertainty = diag.uncertainty,
            edgeScore = diag.edgeScore,
            maxDrawdownRatio = KellyConstants.MAX_DRAWDOWN_RATIO,
            closedTrades = closedTradesList,
            out = dualControlScratch,
            rollEdgeBoostOverride = cachedRollEdgeBoost,
        )
        val slotPlan = KellyMath.computeDynamicSlotPlanInto(
            equityUsdt = equityNow,
            minNotionalUsdt = rules.minNotional,
            bTrend = diag.beliefs.trending,
            bToxic = diag.beliefs.toxicHalt,
            uncertainty = diag.uncertainty,
            edgeScore = diag.edgeScore,
            marketBreadth = sectorEngine.marketBreadth,
            out = dynamicSlotPlanScratch,
        )
        val atrVal = barBank.getAtr1mPrimitive(idx)
        val rawAtrSl = if (atrVal.isFinite() && atrVal > 0.0 && mid > 0.0) 0.85 * (atrVal / mid) else 0.0024
        cachedSlPct = min(SovereignTelemetryConfig.MAX_STOP_LOSS_RATIO, clip(rawAtrSl, 0.0020, 0.0028))
        val openSlRisk = makerExecutor.getOpenSlRiskUsdt(latestMidPrices)
        val foldedSlots = KellyMath.foldMaxSlotsByRiskBudgetInto(
            equityUsdt = equityNow,
            minNotionalUsdt = rules.minNotional,
            slPct = cachedSlPct,
            baseMaxSlots = if (harvestModeActive) 1 else slotPlan.maxSlots,
            openPositionsCount = accountScalarsScratch.openPositionsCount,
            activeCushionUsdt = dual.activeCushionUsdt,
            openSlRiskUsdt = openSlRisk,
            out = foldedSlotsScratch,
        )
        cachedEffectiveMaxSlots = if (harvestModeActive) 1 else foldedSlots.maxSlots
        cachedExposureCapRatio = slotPlan.exposureCapRatio
        cachedConvictionFactor = slotPlan.convictionFactor
        lastKellyEvalMs = nowMs
        lastKellyTradeCount = closedTradesCountNow
        lastKellyEquityUsdt = equityNow
    }

    private fun evaluateContinuumSignalHot(
        idx: Int,
        rules: SymbolRules,
        bPrice: Double,
        mid: Double,
        nowMs: Long,
    ): MutableContinuumResult {
        val diag = slowSupervisor.getDiagnostics()
        val micro = stoikovBank.microPrice[idx]
        val fairPx = fairExitPrice[idx]
        val fairValueEdgeBps = if (fairPx > 0.0 && bPrice > 0.0) ((fairPx - bPrice) / bPrice) * 1e4 else 0.0
        val rankInt = sectorEngine.sectorRank[idx]
        val activeCnt = max(1, sectorEngine.activePairsCount)
        val rankScore = if (rankInt > 0) 1.0 - (rankInt - 1).toDouble() / activeCnt.toDouble() else 0.0
        val absorptionRebound = (nowMs - lastSellFlushMs[idx] <= 12_000L) &&
            ofiBank.ofiEma[idx] >= 0.14 &&
            lastOfiDelta[idx] > 0.0
        val spilloverBoost = sectorEngine.getLeaderSpilloverBoost(idx)

        val sig = ContinuumConvictionEngine.computeInto(
            symbolIndex = idx,
            ofiEma = ofiBank.ofiEma[idx],
            ofiGate = adaptiveBank.ofiGate[idx],
            hawkesHRatio = tickHRatio,
            hawkesGate = adaptiveBank.hawkesGate[idx],
            microPrice = micro,
            midPrice = mid,
            spread = stoikovBank.spread[idx],
            tickSize = rules.tickSize,
            kalmanVelocityZ = tickVelZ,
            sectorScore = sectorEngine.sectorScore[idx],
            rankScore = rankScore,
            leaderSpillover = spilloverBoost,
            hawkesTotalIntensity = tickHawkesTotal,
            hawkesBaselineTotal = hawkesBank.baselineTotal,
            binanceFresh = tickBinanceFresh,
            leadDeltaBps = tickLeadDeltaBps,
            hasLeadDelta = tickHasLead,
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
            btcKalmanVelocityZ = tickBtcVelZ,
            btcLeadDriftBps = tickBtcDriftBps,
            hasBtcLeadDrift = tickHasBtcDrift,
            absorptionReboundOk = absorptionRebound,
            out = continuumScratch,
            trendingRegime = (diag.regime == SupervisorRegime.TRENDING),
        )
        lastContinuumScore[idx] = sig.score
        lastContinuumThreshold[idx] = sig.threshold
        lastContinuumApproved[idx] = sig.approved
        lastContinuumEvaluated[idx] = true
        lastSqueezeActive[idx] = sig.squeezeActive
        lastVelocityScore[idx] = clip(
            sig.score + 0.12 * clip(tickVelZ / 2.5, 0.0, 1.0) + 0.08 * spilloverBoost,
            0.0,
            1.5,
        )
        return sig
    }

    private fun syncShadowOnMexcBook(
        idx: Int,
        bPrice: Double,
        bQty: Double,
        aPrice: Double,
        aQty: Double,
        rules: SymbolRules,
        nowMs: Long,
    ) {
        val act = shadowBridge.onMexcBook(idx, bPrice, bQty, aPrice, aQty, nowMs * 1_000_000L)
        shadowLastAction[idx] = act
        if (act == NativeKernelBridge.ACTION_PLACE_MAKER_BUY || act == NativeKernelBridge.ACTION_MODIFY_MAKER_BUY) {
            shadowLastBidPx[idx] = bPrice
            if (shadowLastQty[idx] <= 0.0 && bPrice > 0.0) {
                val step = rules.stepSize.coerceAtLeast(1e-8)
                val rawQty = max(rules.minNotional, 6.0) / bPrice
                shadowLastQty[idx] = kotlin.math.floor(rawQty / step) * step
            }
        } else if (act == NativeKernelBridge.ACTION_CANCEL_BUY) {
            shadowLastBidPx[idx] = 0.0
            shadowLastQty[idx] = 0.0
        } else if (act == NativeKernelBridge.ACTION_PLACE_MAKER_SELL || act == NativeKernelBridge.ACTION_MODIFY_MAKER_SELL) {
            shadowLastAskPx[idx] = aPrice
        } else if (act == NativeKernelBridge.ACTION_COLLAR_IOC_EXIT) {
            shadowLastInvQty[idx] = 0.0
            shadowLastAskPx[idx] = 0.0
        }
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
        diag: com.sovereign.protocol.ai.BayesianBrainDiagnostics,
        supParams: com.sovereign.protocol.quant.SupervisorParams,
    ) {
        lastRejectCode[idx] = REJECT_NONE
        lastRejectReason[idx] = null
        var bestCompScore = 0.0
        var competingDominant = false
        var scoreGap = 0.0
        if (!pos.breakevenLocked && nowMs - pos.openedAtMs >= 4_500L) {
            val myVelScore = lastVelocityScore[idx]
            for (j in 0 until N) {
                if (j != idx && mexcBookValid[j] && lastVelocityScore[j] > bestCompScore) {
                    bestCompScore = lastVelocityScore[j]
                }
            }
            competingDominant = bestCompScore > myVelScore + 0.25 && bestCompScore >= 1.0
            scoreGap = max(0.0, bestCompScore - myVelScore)
        }

        val hRatioExit = if (tickCacheIdx == idx && tickCacheNowMs == nowMs) tickHRatio else hawkesBank.getHRatio(idx, nowMs)
        val eval = exitEvalScratch
        SpoofProofExit.evaluateSpoofProofStopInto(
            position = pos,
            fairPrice = fairExitPrice[idx],
            atr1m = barBank.getAtr1mPrimitive(idx),
            atrTrailMult = supParams.atrTrailMult,
            hRatio = hRatioExit,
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
            out = eval,
        )
        val updatedPos = eval.updatedPosition ?: pos
        if (updatedPos !== pos) {
            makerExecutor.updatePosition(updatedPos)
        }

        if (eval.action == ExitAction.STAGE_2_COLLAR_IOC) {
            copyDepthSlice(idx)
            val dCount = depthCounts[idx]
            val vwap = SpoofProofExit.computeEffectiveBidVwap(
                bidPrices = sliceBidPrices,
                bidQtys = sliceBidQtys,
                depthCount = dCount,
                exitQty = updatedPos.quantity,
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
            val elapsedMs = updatedPos.exitStageStartedAtMs?.let { max(0L, nowMs - it) } ?: 0L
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
                    breakevenLocked = updatedPos.breakevenLocked,
                    minLockRatio = updatedPos.waveHighProfitFloorRatio,
                )
                if (sold != null) {
                    lastAskRepriceMs[idx] = nowMs
                    val actCode = if ((eval.reason ?: "").contains("DWARF_PARTIAL_FAST_RECYCLE")) {
                        ExecutionLogRingBuffer.ACTION_DWARF_RECYCLE
                    } else {
                        ExecutionLogRingBuffer.ACTION_EXIT_REQUOTE
                    }
                    recordHotAndNdjson(nowMs, idx, ExecutionLogRingBuffer.SIDE_SELL, ExecutionLogRingBuffer.ORDER_LIMIT_MAKER, actCode, sold.orderPrice, sold.amount)
                    emitImmediateQuotesAndPositions(nowMs)
                }
            } else if (activeSell.orderPrice > bPrice + rules.tickSize * 1.25) {
                val req = sellRequoteScratch
                com.sovereign.protocol.execution.MakerPricing.evaluateMakerSellRequoteInto(
                    order = activeSell,
                    bestBid = bPrice,
                    bestAsk = aPrice,
                    fairPrice = fairExitPrice[idx],
                    tickSize = rules.tickSize,
                    exitUrgency = eval.exitUrgency,
                    exitStageElapsedMs = elapsedMs,
                    avgEntryPrice = updatedPos.avgEntryPrice,
                    breakevenLocked = updatedPos.breakevenLocked,
                    minLockRatio = updatedPos.waveHighProfitFloorRatio,
                    holdDurationMs = max(0L, nowMs - updatedPos.openedAtMs),
                    out = req,
                    lastAskRepriceMs = lastAskRepriceMs[idx],
                    nowMs = nowMs,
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
                        breakevenLocked = updatedPos.breakevenLocked,
                        minLockRatio = updatedPos.waveHighProfitFloorRatio,
                    )
                    if (replaced != null) {
                        lastAskRepriceMs[idx] = nowMs
                        recordHotAndNdjson(nowMs, idx, ExecutionLogRingBuffer.SIDE_SELL, ExecutionLogRingBuffer.ORDER_LIMIT_MAKER, ExecutionLogRingBuffer.ACTION_EXIT_REQUOTE, replaced.orderPrice, replaced.amount)
                        emitImmediateQuotesAndPositions(nowMs)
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
        existingPos: ExitPositionState?,
        hasLead: Boolean,
        leadDeltaBps: Double,
        nowMs: Long,
    ) {
        val activeBuy = makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY)
        if (proactiveShieldActive && activeBuy != null && activeBuy.state != OrderLifecycleState.PENDING_CANCEL) {
            pullExposedMakerBuyIfShielded(idx, sym, nowMs)
            lastRejectCode[idx] = REJECT_WIFI_SHIELD
            return
        }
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
                hRatio = if (tickCacheIdx == idx && tickCacheNowMs == nowMs) tickHRatio else hawkesBank.getHRatio(idx, nowMs),
                ofiEma = ofiBank.ofiEma[idx],
                adverseCancelBps = adaptiveBank.adverseCancelBps[idx],
                quoteTtlMs = activeBuy.quoteTtlMs,
                tickSize = rules.tickSize,
                basisDelta = basisBank.getBasisDelta(idx),
                sigmaFastBps = adaptiveBank.sigmaFastBps[idx],
                ewmaFeedJitterMs = ewmaFeedJitterMs,
                hawkesTotalIntensity = if (tickCacheIdx == idx && tickCacheNowMs == nowMs) tickHawkesTotal else hawkesBank.getTotalIntensity(idx, nowMs),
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
                val cancelMetric = if (cancelDec.subCode == ExecutionLogRingBuffer.SUB_CANCEL_TTL && cancelDec.metricVal <= 0.0) {
                    max(0L, nowMs - activeBuy.createdAtMs).toDouble()
                } else {
                    cancelDec.metricVal
                }
                recordHotAndNdjson(
                    nowMs = nowMs,
                    idx = idx,
                    side = ExecutionLogRingBuffer.SIDE_BUY,
                    orderType = ExecutionLogRingBuffer.ORDER_LIMIT_MAKER,
                    actionCode = if (isAdv) ExecutionLogRingBuffer.ACTION_ADVERSE_CANCEL else ExecutionLogRingBuffer.ACTION_STALE_CANCEL,
                    price = activeBuy.orderPrice,
                    qty = activeBuy.amount - activeBuy.filled,
                    metricBps = cancelMetric,
                    subCode = cancelDec.subCode,
                )
                emitImmediateQuotesAndPositions(nowMs)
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
            val movedOffBestBid = abs(activeBuy.orderPrice - bPrice) >= rules.tickSize * 1.5 - 1e-9
            if (req.shouldRequote &&
                movedOffBestBid &&
                nowMs - lastBenignRequoteMs[idx] >= 1_500L &&
                benignRequoteCountOnSignal[idx] < 3 &&
                sig.approved
            ) {
                makerExecutor.cancelRestingOrder(sym, req.reason ?: "BENIGN_REQUOTE", false, nowMs, isBenignRequote = true)
                lastBenignRequoteMs[idx] = nowMs
                benignRequoteCountOnSignal[idx]++
                recordHotAndNdjson(nowMs, idx, ExecutionLogRingBuffer.SIDE_BUY, ExecutionLogRingBuffer.ORDER_LIMIT_MAKER, ExecutionLogRingBuffer.ACTION_BENIGN_REQUOTE, activeBuy.orderPrice, activeBuy.amount)
                emitImmediateQuotesAndPositions(nowMs)
                if (makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY) != null) {
                    return
                }
            } else {
                return
            }
        }
        if (!sig.approved) {
            benignRequoteCountOnSignal[idx] = 0
        }

        // Fast-path: when already holding a full non-dwarf spot position with no resting BUY, skip entry/queue checks
        if (existingPos != null) {
            val maxPossibleFloor = max(rules.minNotional, 0.70 * exposureCapRatio * accountScalarsScratch.totalEquityUsdt)
            val posVal = existingPos.quantity * mid
            if (posVal >= maxPossibleFloor - 1e-6 ||
                accountScalarsScratch.freeUsdt < 0.05 ||
                (posVal >= rules.minNotional - 1e-6 && accountScalarsScratch.freeUsdt < rules.minNotional - 1e-6)
            ) {
                return
            }
        }

        // Evaluate New Spot Entry
        if (proactiveShieldActive) {
            lastRejectCode[idx] = REJECT_WIFI_SHIELD
            return
        }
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
        val diagRoot = slowSupervisor.getDiagnostics()
        if ((supParams.pairBlacklistMask and (1 shl idx)) != 0 ||
            supParams.regime == SupervisorRegime.TOXIC_HALT ||
            diagRoot.edgeScore <= 0.0
        ) {
            lastRejectCode[idx] = if (diagRoot.edgeScore <= 0.0 && supParams.regime != SupervisorRegime.TOXIC_HALT) {
                REJECT_NEGATIVE_ALPHA_OR_TOXIC
            } else {
                REJECT_SUPERVISOR_TOXIC
            }
            return
        }
        if (makerExecutor.isInPostExitCooldown(sym, nowMs) ||
            makerExecutor.isInCancelBackoff(sym, nowMs) ||
            makerExecutor.isInSymbolLossCooldown(sym, nowMs)
        ) {
            lastRejectCode[idx] = REJECT_COOLDOWN
            return
        }

        val vpinF = lastVpinProxy[idx]
        val phiOuF = lastPhiOu[idx]
        val entryRegime = SovereignTelemetryConfig.classifyKotlinEntryRegime(
            supervisorRegime = supParams.regime,
            macroRegime = barBank.regime[idx],
            toxicVeto = sig.toxicVeto,
            phiOu = phiOuF,
        )
        lastEntryRegimeCode[idx] = entryRegime.code
        val leadGateOk = SovereignTelemetryConfig.isRangingLeadDriftPermitted(
            regime = entryRegime,
            leadDriftBps = leadDeltaBps.toFloat(),
            vpin = vpinF,
            ofiNorm = ofiBank.ofiEma[idx].toFloat(),
            effectiveLeadFloorBpsOut = lastEffectiveLeadFloorBps,
            symIdx = idx,
        )
        val ofiLeadClean = (ofiBank.ofiEma[idx] >= -0.04) && (!hasLead || forceTradeMode || leadGateOk)

        // Guard #1: Dynamic Flow-Entropy-coupled breakeven spread gate (Float32 hot path)
        val spreadBps = if (bPrice > 0.0 && aPrice >= bPrice) {
            SovereignTelemetryConfig.computeSpreadBps(
                bPrice.toFloat(),
                aPrice.toFloat(),
                (0.5 * (bPrice + aPrice)).toFloat(),
            ).toDouble()
        } else 0.0
        val spreadGateOk = SovereignTelemetryConfig.evaluateSpreadEntryGateForSymbol(
            symIdx = idx,
            bestBid = bPrice,
            bestAsk = aPrice,
            tickSize = rules.tickSize,
            vpin = vpinF,
            flowEntropy = lastOrderflowEntropy[idx].toFloat(),
            phiOu = phiOuF,
            dynamicMinSpreadBpsOut = lastDynamicMinSpreadBps,
            ofiLeadClean = ofiLeadClean,
        )
        if (!spreadGateOk) {
            lastRejectCode[idx] = REJECT_SPREAD_TIGHT
            lastRejectVal1[idx] = spreadBps
            lastRejectVal2[idx] = lastDynamicMinSpreadBps[idx]
            return
        }

        // Guard #2: Regime-aware toxic momentum floor for Binance lead drift (widened to -4.00 bps in calm RANGING)
        val binanceConfirmOk = !hasLead || forceTradeMode || leadGateOk
        if (!binanceConfirmOk) {
            lastRejectCode[idx] = REJECT_LEAD_NOT_POSITIVE
            lastRejectVal1[idx] = leadDeltaBps
            lastRejectVal2[idx] = lastEffectiveLeadFloorBps[idx]
            return
        }

        if (!sectorEngine.isEntryPermitted(idx, nowMs, forceTradeMode, makerExecutor.isCircuitBreakerTriggered())) {
            lastRejectCode[idx] = if (sectorEngine.isQuarantined(idx, nowMs)) REJECT_PAIR_QUARANTINED else REJECT_SECTOR_FILTER
            return
        }

        val onlyToxicReject = !sig.approved &&
            (sig.toxicVeto || !sig.toxicityGuardOk) &&
            sig.btcShieldOk &&
            sig.nonContradicting &&
            sig.directionalAligned &&
            (sig.fairValueEdgeOk || (apiCredentials.paperTrading && forceTradeMode)) &&
            sig.score >= sig.threshold
        if (sig.toxicVeto || !sig.toxicityGuardOk) {
            val vpinBackoffMs = SovereignTelemetryConfig.computeVpinBackoffMs(vpinF)
            val severeDump = ofiBank.spoofBlocked[idx] ||
                ofiBank.spoofScore[idx] > 0.35 ||
                (ofiBank.ofiEma[idx] < -0.25 && tickVelZ < -1.50)
            if (severeDump) {
                toxicDelayStartMs[idx] = nowMs
                toxicVetoUntilMs[idx] = nowMs + vpinBackoffMs
                lastRejectCode[idx] = REJECT_TOXIC_VETO
                return
            } else if (onlyToxicReject) {
                val delayUnarmed = toxicDelayStartMs[idx] == 0L
                if (delayUnarmed || nowMs < toxicVetoUntilMs[idx]) {
                    if (delayUnarmed) {
                        toxicDelayStartMs[idx] = nowMs
                        toxicVetoUntilMs[idx] = nowMs + vpinBackoffMs
                    }
                    lastRejectCode[idx] = REJECT_TOXIC_VETO
                    return
                }
                val jitterCalm = !ewmaFeedJitterMs.isFinite() || ewmaFeedJitterMs < 50.0
                val entropyStable = lastOrderflowEntropy[idx] >= 0.45
                val flowSafe = ofiBank.ofiEma[idx] >= -0.04 && tickVelZ >= -0.45
                if (jitterCalm && entropyStable && flowSafe) {
                    toxicDelayStartMs[idx] = 0L
                    toxicVetoUntilMs[idx] = 0L
                } else {
                    toxicVetoUntilMs[idx] = nowMs + vpinBackoffMs
                    lastRejectCode[idx] = REJECT_TOXIC_VETO
                    return
                }
            }
        } else {
            toxicDelayStartMs[idx] = 0L
            toxicVetoUntilMs[idx] = 0L
        }

        if (!sig.approved && !onlyToxicReject) {
            when {
                sig.toxicVeto || !sig.toxicityGuardOk -> lastRejectCode[idx] = REJECT_TOXIC_VETO
                !sig.btcShieldOk -> lastRejectCode[idx] = REJECT_BTC_SHIELD
                !sig.nonContradicting -> lastRejectCode[idx] = REJECT_FLOW_CONTRADICTION
                !sig.directionalAligned -> lastRejectCode[idx] = REJECT_DIRECTION_ALIGN
                !sig.fairValueEdgeOk -> lastRejectCode[idx] = REJECT_FAIR_VALUE_EDGE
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
        val queueMinProb = when {
            forceTradeMode && apiCredentials.paperTrading -> 0.10
            sig.approved && ofiBank.ofiEma[idx] >= 0.12 -> 0.15
            else -> 0.25
        }
        val binVelZ = if (hasLead) kalmanBank.getVelocityZScore(N + idx) else 0.0
        val unitScale = max(bQty * 0.18, aggressorBank.getEwmaTradeSize(idx))
        val leadMomentumRate = if (hasLead && (leadDeltaBps >= 0.20 || binVelZ > 0.15)) {
            val leadFactor = if (leadDeltaBps > 0.0) clip(leadDeltaBps / 2.0, 0.10, 1.50) else 0.0
            val velBoost = if (binVelZ > 0.0) clip(binVelZ / 1.5, 0.0, 1.0) else 0.0
            unitScale * (0.35 * leadFactor + 0.45 * velBoost)
        } else 0.0

        val queueGate = QueueEstimatorMath.evaluatePreEntryQueueGate(
            bestBid = bPrice,
            bestAsk = aPrice,
            microPrice = micro,
            tickSize = rules.tickSize,
            bookQtyAtBestBid = bQty,
            ewmaAggressorRate = aggressorBank.getBuyAggressorRate(idx, nowMs),
            ewmaCancelAheadRate = ofiBank.bidCancelRateQty[idx],
            ewmaTradeSize = aggressorBank.getEwmaTradeSize(idx),
            quoteTtlMs = adaptiveBank.quoteTtlMs[idx],
            entryHorizonMs = adaptiveBank.quoteTtlMs[idx],
            minFillProb = queueMinProb,
            forceTickImprovement = false,
            leadMomentumRate = leadMomentumRate,
        )
        if (!queueGate.approved) {
            lastRejectCode[idx] = REJECT_QUEUE_GATE
            lastRejectReason[idx] = queueGate.reason
            return
        }

        val diag = slowSupervisor.getDiagnostics()
        val pl = profitLockScratch
        makerExecutor.getProfitLockStateInto(pl)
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
                lastCappedKellyFraction = sizing.cappedKellyFraction
                lastKellySmoothedWinProb = sizing.smoothedWinProb
                lastKellySampleSize = sizing.sampleSize
                lastClampedKellyNotional[idx] = 0.0
                lastRejectCode[idx] = REJECT_KELLY_SIZING
                lastRejectReason[idx] = sizing.rejectReason?.name
                return
            }
            lastCappedKellyFraction = sizing.cappedKellyFraction
            lastKellySmoothedWinProb = sizing.smoothedWinProb
            lastKellySampleSize = sizing.sampleSize
            notionalUsdt = sizing.notionalUsdt
        }

        val symThrottle = makerExecutor.getSymbolSizeThrottle(sym, nowMs)
        val throttledNotional = if (!isTopUp) {
            val rawHint = if (effectiveMaxSlots >= 2) (0.95f / effectiveMaxSlots.toFloat()) else 0.95f
            val slotHint = rawHint * symThrottle.toFloat()
            val pBayesEff = if (lastKellySampleSize > 0) {
                lastKellySmoothedWinProb.toFloat()
            } else {
                (1.0 - max(diag.compositeToxicity, lastVpinProxy[idx].toDouble())).coerceIn(0.05, 0.95).toFloat()
            }
            val kellyFloorMapped = SovereignTelemetryConfig.computeClampedKellyNotional(
                equityUsdt = accountScalarsScratch.totalEquityUsdt,
                rawKelly = lastCappedKellyFraction.toFloat(),
                pBayes = pBayesEff,
                slotFractionHint = slotHint,
                freeUsdt = accountScalarsScratch.freeUsdt,
                minNotionalUsdt = rules.minNotional,
                stepSize = rules.stepSize,
                execBidPx = bPrice,
                rlsEdge = diag.edgeScore.toFloat(),
            )
            val scaled = if (symThrottle < 0.999) max(rules.minNotional, notionalUsdt * symThrottle) else notionalUsdt
            val cappedTarget = if (kellyFloorMapped >= rules.minNotional - 1e-9) {
                min(scaled, kellyFloorMapped)
            } else {
                0.0
            }
            val bounded = if (cappedTarget >= rules.minNotional - 1e-9 && rules.stepSize > 0.0 && bPrice > 0.0) {
                val steppedNotional = com.sovereign.protocol.core.MathUtils.roundToStep(cappedTarget / bPrice, rules.stepSize) * bPrice
                if (steppedNotional >= rules.minNotional - 1e-9) {
                    cappedTarget
                } else if (kellyFloorMapped >= rules.minNotional - 1e-9 &&
                    kellyFloorMapped <= accountScalarsScratch.freeUsdt + 1e-9
                ) {
                    kellyFloorMapped
                } else {
                    0.0
                }
            } else {
                cappedTarget
            }
            lastClampedKellyNotional[idx] = bounded
            if (bounded < rules.minNotional - 1e-9) {
                lastRejectCode[idx] = REJECT_KELLY_SIZING
                lastRejectReason[idx] = "BELOW_EXCHANGE_MIN_NOTIONAL"
                return
            }
            bounded
        } else {
            notionalUsdt
        }

        val atrVal = barBank.getAtr1m(idx)
        val entryAtrBps = if (atrVal != null && atrVal > 0.0 && mid > 0.0) (atrVal / mid) * 1e4 else 2.5
        val placed = makerExecutor.placeMakerBuy(
            symbol = sym,
            bestBid = bPrice,
            bestAsk = aPrice,
            notionalUsdt = throttledNotional,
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
            initialCancelAheadRatePerSec = ofiBank.bidCancelRateQty[idx],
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
            emitImmediateQuotesAndPositions(nowMs)
        } else {
            lastRejectCode[idx] = REJECT_ESCROW_GUARD
        }
    }

    private fun handleExecutedTradeEvent(ev: ExecutedTradeEvent, idx: Int, nowMs: Long) {
        val rules = symbolRules[idx]
        if (ev.side == OrderSide.BUY) {
            benignRequoteCountOnSignal[idx] = 0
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
                val microForSell = if (stoikovBank.microPrice[idx] > 0.0) {
                    stoikovBank.microPrice[idx]
                } else {
                    0.5 * (bPrice + aPrice)
                }
                val tpOrder = makerExecutor.placeMakerSell(
                    symbol = ev.symbol,
                    bestBid = bPrice,
                    bestAsk = aPrice,
                    rules = rules,
                    bookQtyAtOrderPrice = bestAskQty[idx],
                    nowMs = nowMs,
                    reason = "PRE_POSITIONED_TP0_TRAP",
                    explicitOrderPrice = tp0Price,
                    microPrice = microForSell,
                    quoteTtlMs = if (useNativeVerticalPrimary) 3_500L else adaptiveBank.quoteTtlMs[idx],
                )
                if (tpOrder != null) {
                    if (useNativeVerticalPrimary) {
                        shadowBridge.setOwnOrder(idx, 0.0, 0.0, tpOrder.orderPrice, tpOrder.amount)
                    }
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
            emitImmediateQuotesAndPositions(nowMs)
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
            if (makerExecutor.getPosition(ev.symbol) == null) {
                lastAskRepriceMs[idx] = 0L
            }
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
        emitImmediateQuotesAndPositions(nowMs)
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
        subCode: Int = ExecutionLogRingBuffer.SUB_NONE,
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
            subCode = subCode,
        )
        executionCacheDirty = true
        val log = stateStore.ndjsonLog ?: return
        executionRing.readLatestSnapshot()?.let { log.appendAsync(it) }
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
        if (useNativeVerticalPrimary && nowMs - lastNativeSnapshotMs >= 250L) {
            if (shadowBridge.isZeroCopyBound) {
                shadowBridge.runSnapshotSliceZeroCopy(nowMs * 1_000_000L)
            } else {
                shadowBridge.runSnapshotSlice(nowMs * 1_000_000L)
            }
            lastNativeSnapshotMs = nowMs
        }
        makerExecutor.flushDirtyPersistIfNeeded()
        makerExecutor.reconcileStalledCancels(nowMs)
        if (proactiveShieldActive && makerExecutor.activeOrderSymbolMask != 0) {
            pullAllExposedMakerBuysOnShield(nowMs)
        }
        if (nowMs - lastReadinessCheckMs >= 1_000L) {
            lastReadinessCheckMs = nowMs
            syncNativeFlags(nowMs)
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
        val avgSlip = if (cs.totalFilledOrders > 0) cs.totalSlippageBpsSum / cs.totalFilledOrders else 0.0
        val useNative = useNativeVerticalPrimary && fullLongOut[1] > 0L

        val placedTotal = if (useNative) fullLongOut[2].toInt().coerceAtLeast(cs.totalOrdersPlaced) else cs.totalOrdersPlaced
        val filledTotal = if (useNative) fullLongOut[3].toInt().coerceAtLeast(cs.totalFilledOrders) else cs.totalFilledOrders
        val advTotal = if (useNative) fullLongOut[4].toInt().coerceAtLeast(cs.totalAdverseCancels) else cs.totalAdverseCancels
        val fillRate = if (placedTotal > 0) filledTotal.toDouble() / placedTotal else 0.0
        val advRate = if (placedTotal > 0) advTotal.toDouble() / placedTotal else 0.0

        var totalHawkes = 0.0
        var activeCount = 0
        var toxicCount = 0
        val nativeFlowEntropy = if (useNative && fullScalarOut[11] > 0.0) fullScalarOut[11] else 0.65
        val pairStats = ArrayList<SupervisorPairStat>(N)
        for (i in 0 until N) {
            val placed = pairOrderCount[i]
            val advPct = if (placed > 0) (pairAdverseCancelCount[i].toDouble() / placed) * 100.0 else 0.0
            if (useNative) {
                val dBase = i * 30
                val iBase = i * 10
                val pWhale = fullSymDoubleOut[dBase + 1]
                val rawVpin = fullSymDoubleOut[dBase + 2]
                val pTox = fullSymDoubleOut[dBase + 3]
                val cGraph = fullSymDoubleOut[dBase + 4]
                val sprBps = fullSymDoubleOut[dBase + 14]
                val ofiNorm = fullSymDoubleOut[dBase + 15]
                val kfVelBps = fullSymDoubleOut[dBase + 16]
                val regimeCode = fullSymIntOut[iBase + 0]
                val isBookActive = fullSymIntOut[iBase + 4] != 0
                if (isBookActive) activeCount++
                if (regimeCode == NativeKernelBridge.REGIME_TOXIC_AVALANCHE) toxicCount++
                totalHawkes += pWhale
                val mappedSpoofScore = ((pTox - 0.55) / 0.45).coerceIn(0.0, 1.0)
                val mappedLiquidityVacuum = if (!isBookActive) {
                    0.50
                } else {
                    ((rawVpin - 0.72) / 0.28).coerceIn(0.0, 1.0)
                }
                pairStats.add(
                    SupervisorPairStat(
                        symbol = SovereignConfig.TRADING_PAIRS[i],
                        sectorScore = cGraph,
                        netFlow = ofiNorm,
                        markout5sBps = sectorEngine.ewmaMarkout5sBps[i],
                        adverseCancelRatePct = advPct,
                        fillCount = sectorEngine.fillCount[i],
                        quarantined = sectorEngine.isQuarantined(i, nowMs),
                        rhoSigma = 1.0 + max(0.0, pTox - 0.50) * 2.0,
                        regimeScore = fullSymDoubleOut[dBase + 5],
                        spreadBps = sprBps,
                        spoofScore = mappedSpoofScore,
                        kalmanInnovation = kfVelBps,
                        sigmaBaseBps = fullSymDoubleOut[dBase + 20],
                        liquidityVacuumRatio = mappedLiquidityVacuum,
                        orderflowEntropy = nativeFlowEntropy,
                        adverseProb = pTox,
                    )
                )
            } else {
                val hTot = hawkesBank.getTotalIntensity(i, nowMs)
                totalHawkes += hTot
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
        }

        val btcIdx = SovereignConfig.BTC_INDEX
        val btcFair = if (useNative) {
            val anchor = fullSymDoubleOut[btcIdx * 30 + 19]
            val kfX = fullSymDoubleOut[btcIdx * 30 + 0]
            if (anchor > 0.0) anchor * (1.0 + kfX * 1e-4) else latestMidPrices[btcIdx].takeIf { it > 0.0 }
        } else {
            kalmanBank.getFairPrice(btcIdx).takeIf { it > 0.0 }
        }
        val btcVelZ = if (useNative) fullSymDoubleOut[btcIdx * 30 + 16] else kalmanBank.getVelocityZScore(btcIdx)
        val breadth = if (useNative && activeCount > 0) (activeCount - toxicCount).toDouble() / activeCount.toDouble() else sectorEngine.marketBreadth
        val riskOff = if (useNative && activeCount > 0) {
            (toxicCount > (activeCount * 2) / 3) ||
                (toxicCount > activeCount / 2 && accountScalarsScratch.drawdownPct >= 0.50)
        } else {
            sectorEngine.riskOffActive
        }

        return SupervisorTelemetrySummary(
            fillRate = fillRate,
            adverseCancelRate = advRate,
            avgRealizedSlippageBps = avgSlip,
            meanHawkesIntensity = totalHawkes / N.toDouble(),
            btcVelocityZScore = btcVelZ,
            btcFairPrice = btcFair,
            equityUsdt = accountScalarsScratch.totalEquityUsdt,
            drawdownPct = accountScalarsScratch.drawdownPct,
            closedTradesCount = makerExecutor.getTradeCount(),
            marketBreadth = breadth,
            riskOffActive = riskOff,
            ewmaFeedJitterMs = ewmaFeedJitterMs,
            ewmaRealizedEdgeBps = ewmaRealizedEdgeBps,
            totalOrdersPlaced = placedTotal,
            totalAdverseCancels = advTotal,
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

    private fun populateSliceWithLiveBbo(
        idx: Int,
        bp: Double,
        bq: Double,
        ap: Double,
        aq: Double,
    ): Int {
        val dCount = depthCounts[idx].coerceIn(0, MAX_DEPTH)
        if (dCount <= 1) {
            sliceBidPrices[0] = bp
            sliceBidQtys[0] = bq
            sliceAskPrices[0] = ap
            sliceAskQtys[0] = aq
            return 1
        }
        val base = idx * MAX_DEPTH
        val tol = max(1e-9, symbolRules[idx].tickSize * 0.25)
        if (abs(depthBidPrices[base] - bp) <= tol) {
            copyDepthSlice(idx)
            sliceBidQtys[0] = bq
            if (abs(sliceAskPrices[0] - ap) <= tol) sliceAskQtys[0] = aq
            return dCount
        }
        val outDepth = min(MAX_DEPTH, dCount + 1)
        sliceBidPrices[0] = bp
        sliceBidQtys[0] = bq
        sliceAskPrices[0] = ap
        sliceAskQtys[0] = aq
        for (k in 0 until (outDepth - 1)) {
            sliceBidPrices[k + 1] = depthBidPrices[base + k]
            sliceBidQtys[k + 1] = depthBidQtys[base + k]
            sliceAskPrices[k + 1] = depthAskPrices[base + k]
            sliceAskQtys[k + 1] = depthAskQtys[base + k]
        }
        return outDepth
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
        cachedRecentEventsList = recentEvents.toList()
    }

    private fun currentUtcDayString(tsMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(tsMs))
    }

    // ==================== Coalesced 250ms Snapshot Publisher (1,000 us Isolated Budget) ====================

    fun publishSnapshotNow() {
        postControl(Runnable { publishSnapshot(nowMsFn(), asyncUiProjection = false) })
    }

    internal fun publishSnapshotSync(nowMs: Long = nowMsFn()) {
        publishSnapshot(nowMs, asyncUiProjection = false)
    }

    private val asyncSnapshotRunnable = Runnable {
        try {
            val slot = pendingSnapshotSlot.get() ?: return@Runnable
            activeSnapshotSlot.set(slot)
            pendingSnapshotSlot.compareAndSet(slot, null)
            try {
                emitUiSnapshotFromSlot(slot)
            } finally {
                activeSnapshotSlot.compareAndSet(slot, null)
            }
        } finally {
            uiProjInFlight.set(false)
        }
    }

    private fun claimFreeSnapshotSlot(): SnapshotStageSlot {
        val pending = pendingSnapshotSlot.get()
        val active = activeSnapshotSlot.get()
        for (k in 0 until snapshotSlots.size) {
            val candidate = snapshotSlots[k]
            if (candidate !== pending && candidate !== active) {
                return candidate
            }
        }
        return snapshotSlots[0]
    }

    private fun claimFreeImmSlot(): ImmediateUiSlot {
        val pending = pendingImmSlot.get()
        val active = activeImmSlot.get()
        for (k in 0 until immSlots.size) {
            val candidate = immSlots[k]
            if (candidate !== pending && candidate !== active) {
                return candidate
            }
        }
        return immSlots[0]
    }

    private fun publishSnapshot(nowMs: Long, asyncUiProjection: Boolean = false) {
        if (asyncUiProjection && !uiProjInFlight.compareAndSet(false, true)) {
            return
        }
        var dispatchedAsync = false
        try {
            val tSnapStart = System.nanoTime()
            snapshotDirty = false
            lastSnapshotPublishMs = nowMs

            val slot = claimFreeSnapshotSlot()
            makerExecutor.getHotAccountScalars(latestMidPrices, accountScalarsScratch, nowMs = nowMs)
            val freeUsdtNow = accountScalarsScratch.freeUsdt
            val lockedOrderUsdtNow = accountScalarsScratch.lockedOrderUsdt
            val openExposureNow = accountScalarsScratch.openCryptoExposureUsdt
            val totalEquityNow = accountScalarsScratch.totalEquityUsdt
            val unrealizedPnlNow = accountScalarsScratch.unrealizedPnlUsdt
            val peakEquityNow = accountScalarsScratch.peakEquityUsdt
            val drawdownPctNow = accountScalarsScratch.drawdownPct
            val openPositionsCountNow = accountScalarsScratch.openPositionsCount
            val conservationErrNow = accountScalarsScratch.balanceConservationErrorUsdt
            val accountingOkNow = accountScalarsScratch.accountingInvariantOk
            val realizedPnlNow = makerExecutor.getRealizedPnlUsdt()
            val activeSlotSymbols = accountScalarsScratch.activeSlotCount
            val maxSlotsNow = accountScalarsScratch.maxSlots

            val diag = slowSupervisor.getDiagnostics()
            val supParams = slowSupervisor.getParams()
            val pl = makerExecutor.getProfitLockState()
            val snapTradeCount = makerExecutor.getTradeCount()
            if (snapTradeCount != snapLastDualTradeCount || abs(totalEquityNow - snapLastDualEquity) >= 0.002) {
                KellyMath.computeDualHorizonControlInto(
                    equityUsdt = totalEquityNow,
                    peakEquityUsdt = peakEquityNow,
                    lockedProfitFloorUsdt = pl.lockedProfitFloorUsdt,
                    consecutiveLossStreak = pl.consecutiveLossStreak,
                    uncertainty = diag.uncertainty,
                    edgeScore = diag.edgeScore,
                    closedTrades = makerExecutor.getClosedTrades(),
                    out = dualControlScratch,
                )
                snapLastDualTradeCount = snapTradeCount
                snapLastDualEquity = totalEquityNow
            }
            val dual = dualControlScratch
            val nextStepTarget = ((((pl.realizedEquityHwmUsdt - pl.initialCapitalUsdt) / 0.50).toInt() + 1) * 0.50) + pl.initialCapitalUsdt
            val nextLockVal = KellyMath.computeIrreversibleProfitFloor(
                initialCapitalUsdt = pl.initialCapitalUsdt,
                highWaterMarkEquityUsdt = nextStepTarget,
                previousFloorUsdt = pl.lockedProfitFloorUsdt,
            )

            val genesisRemSec = getGenesisWarmupRemainingSec(nowMs)
            val verticalPrimary = useNativeVerticalPrimary
            var wroteSharedThisTick = false
            val ranNativeRecently = verticalPrimary && (nowMs - lastNativeSnapshotMs) < 50L
            if (verticalPrimary && nowMs - lastNativeSnapshotMs >= 250L) {
                if (shadowBridge.isZeroCopyBound) {
                    shadowBridge.runSnapshotSliceZeroCopy(nowMs * 1_000_000L)
                    wroteSharedThisTick = true
                } else {
                    shadowBridge.runSnapshotSlice(nowMs * 1_000_000L)
                }
                lastNativeSnapshotMs = nowMs
            }
            val hasFullNative = verticalPrimary && shadowBridge.fetchFullTelemetry(
                fullScalarOut = fullScalarOut,
                fullLongOut = fullLongOut,
                fullSymDoubleOut = fullSymDoubleOut,
                fullSymIntOut = fullSymIntOut,
                fullSymLongOut = fullSymLongOut,
                writeIfNeeded = !wroteSharedThisTick && !ranNativeRecently,
            )

            // Tight zero-alloc scalar sync & lock-free copy into pre-allocated triple-buffer slot
            if (hasFullNative) {
                val nativeCrossedCount = fullLongOut[10].toInt()
                if (nativeCrossedCount > crossedShieldCount) crossedShieldCount = nativeCrossedCount
                for (i in 0 until N) {
                    val dBase = i * 30
                    val iBase = i * 10
                    val anchor = fullSymDoubleOut[dBase + 19]
                    val kfXBps = fullSymDoubleOut[dBase + 0]
                    if (anchor > 0.0) {
                        fairExitPrice[i] = anchor * (1.0 + kfXBps * 1e-4)
                    }
                    val dynMinSpread = fullSymDoubleOut[dBase + 20].takeIf { it > 0.0 } ?: lastDynamicMinSpreadBps[i]
                    val phiOu = fullSymDoubleOut[dBase + 23].toFloat()
                    val entryRegime = SovereignTelemetryConfig.classifyEntryRegime(fullSymIntOut[iBase + 0], phiOu)
                    lastDynamicMinSpreadBps[i] = dynMinSpread
                    lastEffectiveLeadFloorBps[i] = fullSymDoubleOut[dBase + 21]
                    lastClampedKellyNotional[i] = fullSymDoubleOut[dBase + 22]
                    lastPhiOu[i] = phiOu
                    lastEntryRegimeCode[i] = entryRegime.code

                    val sprBps = fullSymDoubleOut[dBase + 14]
                    val rej = fullSymIntOut[iBase + 7]
                    lastRejectCode[i] = rej
                    when (rej) {
                        REJECT_GENESIS_WARMUP -> lastRejectVal1[i] = genesisRemSec.toDouble()
                        REJECT_SPREAD_TIGHT -> {
                            lastRejectVal1[i] = sprBps
                            lastRejectVal2[i] = dynMinSpread
                        }
                        REJECT_SCORE_LOW -> {
                            lastRejectVal1[i] = fullSymDoubleOut[dBase + 4]
                            lastRejectVal2[i] = 0.50
                        }
                        REJECT_LEAD_NOT_POSITIVE -> {
                            val evalDelta = if (shadowBridge.isZeroCopyBound) {
                                shadowBridge.readEvalLeadDelta(i)
                            } else {
                                fullSymDoubleOut[dBase + 17]
                            }
                            val evalFloor = if (shadowBridge.isZeroCopyBound) {
                                shadowBridge.readEvalLeadFloor(i)
                            } else {
                                fullSymDoubleOut[dBase + 21]
                            }
                            val useLatched = evalFloor.isFinite() && evalFloor != 0.0 && evalDelta.isFinite()
                            lastRejectVal1[i] = if (useLatched) evalDelta else fullSymDoubleOut[dBase + 17]
                            lastRejectVal2[i] = if (useLatched) evalFloor else fullSymDoubleOut[dBase + 21]
                            if (useLatched && lastRejectVal1[i] >= lastRejectVal2[i]) {
                                lastRejectCode[i] = REJECT_NONE
                            }
                        }
                    }

                    val bidState = fullSymIntOut[iBase + 8]
                    val askState = fullSymIntOut[iBase + 9]
                    shadowLastBidPx[i] = if (bidState in 1..3) fullSymDoubleOut[dBase + 24] else 0.0
                    shadowLastAskPx[i] = if (askState in 1..3) fullSymDoubleOut[dBase + 25] else 0.0
                    shadowLastInvQty[i] = fullSymDoubleOut[dBase + 9]
                }
            }

            System.arraycopy(fullScalarOut, 0, slot.scalarOut, 0, 16)
            System.arraycopy(fullLongOut, 0, slot.longOut, 0, 12)
            System.arraycopy(fullSymDoubleOut, 0, slot.symDoubleOut, 0, N * 30)
            System.arraycopy(fullSymIntOut, 0, slot.symIntOut, 0, N * 10)
            System.arraycopy(fullSymLongOut, 0, slot.symLongOut, 0, N * 4)
            System.arraycopy(bestBidPrice, 0, slot.bestBid, 0, N)
            System.arraycopy(bestAskPrice, 0, slot.bestAsk, 0, N)
            System.arraycopy(latestMidPrices, 0, slot.latestMid, 0, N)
            System.arraycopy(mexcBookValid, 0, slot.mexcValid, 0, N)
            System.arraycopy(mexcBookTsMs, 0, slot.mexcTs, 0, N)
            System.arraycopy(fairExitPrice, 0, slot.fairExit, 0, N)
            System.arraycopy(shadowLastBidPx, 0, slot.shadowBid, 0, N)
            System.arraycopy(shadowLastAskPx, 0, slot.shadowAsk, 0, N)
            System.arraycopy(shadowLastQty, 0, slot.shadowQty, 0, N)
            System.arraycopy(shadowLastInvQty, 0, slot.shadowInv, 0, N)
            System.arraycopy(lastDynamicMinSpreadBps, 0, slot.dynMinSpread, 0, N)
            System.arraycopy(lastEffectiveLeadFloorBps, 0, slot.effLeadFloor, 0, N)
            System.arraycopy(lastClampedKellyNotional, 0, slot.clampedKelly, 0, N)
            System.arraycopy(lastVpinProxy, 0, slot.vpinProxy, 0, N)
            System.arraycopy(lastPhiOu, 0, slot.phiOu, 0, N)
            System.arraycopy(lastEntryRegimeCode, 0, slot.entryRegime, 0, N)
            System.arraycopy(lastOrderflowEntropy, 0, slot.flowEntropy, 0, N)
            System.arraycopy(lastRejectCode, 0, slot.rejectCode, 0, N)
            System.arraycopy(lastRejectVal1, 0, slot.rejectVal1, 0, N)
            System.arraycopy(lastRejectVal2, 0, slot.rejectVal2, 0, N)
            System.arraycopy(lastRejectReason, 0, slot.rejectReason, 0, N)
            System.arraycopy(staleReason, 0, slot.staleReason, 0, N)
            System.arraycopy(binanceMicroPrice, 0, slot.binMicro, 0, N)
            for (i in 0 until N) {
                slot.binFresh[i] = isBinanceFresh(i, nowMs)
                if (!hasFullNative) {
                    slot.stoikovMicro[i] = stoikovBank.microPrice[i]
                    slot.stoikovSpread[i] = stoikovBank.spread[i]
                    slot.ofiEma[i] = ofiBank.ofiEma[i]
                    slot.spoofScore[i] = ofiBank.spoofScore[i]
                    slot.spoofBlocked[i] = ofiBank.spoofBlocked[i]
                    slot.hawkesBuy[i] = hawkesBank.getLambdaBuy(i, nowMs)
                    slot.hawkesSell[i] = hawkesBank.getLambdaSell(i, nowMs)
                    slot.hawkesH[i] = hawkesBank.getHRatio(i, nowMs)
                    slot.hawkesTot[i] = hawkesBank.getTotalIntensity(i, nowMs)
                    slot.kalmanFair[i] = kalmanBank.getFairPrice(i)
                    slot.kalmanVel[i] = kalmanBank.velocity[i]
                    slot.kalmanVelZ[i] = kalmanBank.getVelocityZScore(i)
                    slot.basisDelta[i] = basisBank.getBasisDelta(i)
                    slot.atr1m[i] = barBank.getAtr1m(i)
                    slot.rhoSigma[i] = adaptiveBank.rhoSigma[i]
                    slot.regimeScore[i] = adaptiveBank.regimeScore[i]
                    slot.ofiGate[i] = adaptiveBank.ofiGate[i]
                    slot.hawkesGate[i] = adaptiveBank.hawkesGate[i]
                    slot.advCancelBps[i] = adaptiveBank.adverseCancelBps[i]
                    slot.quoteTtlMs[i] = adaptiveBank.quoteTtlMs[i]
                    slot.hBuy[i] = adaptiveBank.hBuy[i]
                    slot.hBuyCancel[i] = adaptiveBank.hBuyCancelGate[i]
                    slot.macroRegime[i] = barBank.regime[i]
                    slot.trendElast[i] = barBank.trendElasticity[i]
                    slot.bbWidth[i] = barBank.bbWidth[i].takeIf { it > 0.0 }
                    slot.squeezeInt[i] = lastSqueezeIntensity[i]
                    slot.squeezeAct[i] = lastSqueezeActive[i]
                    slot.sectorScore[i] = sectorEngine.sectorScore[i]
                    slot.netFlow[i] = sectorEngine.netFlow[i]
                    slot.sectorRank[i] = sectorEngine.sectorRank[i]
                    slot.quarantined[i] = sectorEngine.isQuarantined(i, nowMs)
                    slot.quarRem[i] = sectorEngine.getQuarantineRemainingSec(i, nowMs)
                    slot.decayedAdvPct[i] = sectorEngine.computeAdverseProb(i) * 100.0
                    slot.contScore[i] = lastContinuumScore[i]
                    slot.contThresh[i] = lastContinuumThreshold[i]
                }
            }
            val binBtcBinLog = if (!hasFullNative) kalmanBank.lastObsLogPrice[N + SovereignConfig.BTC_INDEX] else 0.0
            val binBtcMexcLog = if (!hasFullNative) kalmanBank.lastObsLogPrice[SovereignConfig.BTC_INDEX] else 0.0

            // Record isolated sub-300us STAGE_SNAPSHOT latency BEFORE heavy allocations & list copies
            stageProfiler.recordStageNs(StageProfiler.STAGE_SNAPSHOT, System.nanoTime() - tSnapStart)

            if (executionCacheDirty) {
                executionCacheDirty = false
                val hotRecent = executionRing.readRecentSnapshots(40)
                if (hotRecent.isNotEmpty()) {
                    cachedRecentExecutions.clear()
                    cachedRecentExecutions.addAll(hotRecent)
                    cachedRecentExecutionsList = hotRecent
                }
            }

            val shadowEnabledNow = shadowModeEnabled
            val shadowAvailableNow = shadowBridge.isAvailable
            val nonFullShadowSnap: ShadowKernelUiSnapshot? = if (!hasFullNative && shadowEnabledNow && shadowAvailableNow) {
                var activeMask = 0
                for (i in 0 until N) {
                    if (mexcBookValid[i] && bestBidPrice[i] > 0.0) activeMask = activeMask or (1 shl i)
                }
                shadowBridge.captureShadowSnapshot(bestBidPrice, fairExitPrice, activeMask)
            } else {
                null
            }

            stageProfiler.snapshotStats(uiStageStatsScratch)
            slot.seq = snapSeqGen.incrementAndGet()
            slot.nowMs = nowMs
            slot.freeUsdt = freeUsdtNow
            slot.lockedOrderUsdt = lockedOrderUsdtNow
            slot.openExposure = openExposureNow
            slot.totalEquity = totalEquityNow
            slot.unrealizedPnl = unrealizedPnlNow
            slot.peakEquity = peakEquityNow
            slot.drawdownPct = drawdownPctNow
            slot.openPositionsCount = openPositionsCountNow
            slot.conservationErr = conservationErrNow
            slot.accountingOk = accountingOkNow
            slot.realizedPnl = realizedPnlNow
            slot.activeSlotSymbols = activeSlotSymbols
            slot.maxSlots = maxSlotsNow

            slot.diag = diag
            slot.supParams = supParams
            slot.pl = pl
            slot.dual.lockCushionUsdt = dual.lockCushionUsdt
            slot.dual.cbCushionUsdt = dual.cbCushionUsdt
            slot.dual.activeCushionUsdt = dual.activeCushionUsdt
            slot.dual.normalizedLockRatio = dual.normalizedLockRatio
            slot.dual.tauLock = dual.tauLock
            slot.dual.streakDamping = dual.streakDamping
            slot.dual.velocityMultiplier = dual.velocityMultiplier
            slot.dual.riskThrottleFactor = dual.riskThrottleFactor
            slot.nextStepTarget = nextStepTarget
            slot.nextLockVal = nextLockVal
            slot.genesisRemSec = genesisRemSec
            slot.hasFullNative = hasFullNative
            slot.nonFullShadowSnap = nonFullShadowSnap
            slot.verticalPrimary = verticalPrimary
            slot.shadowEnabledNow = shadowEnabledNow
            slot.shadowAvailableNow = shadowAvailableNow
            slot.activeOrdersCopy = makerExecutor.getAllRestingOrders()
            slot.positionsCopy = makerExecutor.getPositionsCollection().toList()
            slot.cs = makerExecutor.getCancelStats()
            slot.eventsCopy = cachedRecentEventsList
            slot.execsCopy = cachedRecentExecutionsList
            slot.initCap = makerExecutor.getInitialCapitalUsdt()
            slot.cbTriggered = makerExecutor.isCircuitBreakerTriggered()
            slot.globalStopShield = makerExecutor.isInGlobalStopShield(nowMs)
            slot.haltedNow = halted
            slot.forceTradeNow = forceTradeMode
            slot.paperTradingNow = apiCredentials.paperTrading
            slot.hasCredsNow = apiCredentials.hasCredentials
            slot.harvestNow = harvestModeActive
            slot.sessionPeakNow = sessionRealizedPeakPnlUsdt
            slot.sessionDayNow = sessionHwmDayUtc
            slot.sessionTradesNow = sessionTradesCount
            slot.marketBreadthNow = sectorEngine.marketBreadth
            slot.riskOffNow = sectorEngine.riskOffActive
            slot.nextSupInSec = slowSupervisor.getNextRunInSeconds(nowMs)
            slot.brainPersistedNow = brainPersisted
            slot.mexcConnNow = mexcConnected
            slot.binConnNow = binanceConnected
            slot.hotTicksNow = hotTickCount
            slot.mexcMsgsNow = wsHub?.getMexcMessageCount() ?: hotTickCount
            slot.binMsgsNow = wsHub?.getBinanceMessageCount() ?: 0L
            slot.crossedNow = crossedShieldCount
            slot.jitterNow = ewmaFeedJitterMs
            slot.srvOffsetNow = wsHub?.serverTimeOffsetMs ?: 0L
            slot.rateDepthNow = wsHub?.getRateQueueDepth() ?: 0
            slot.staleDropsNow = staleFeedTicksDropped.get() + (wsHub?.staleFeedTicksDropped?.get() ?: 0L)
            slot.restFallbackCountNow = restFallbackCount.get()
            slot.restFallbackActiveNow = lastRestFallbackMexcMs > 0L && (nowMs - lastRestFallbackMexcMs) in 0L..3_500L
            slot.waveWinsNow = waveWins
            slot.waveLossesNow = waveLosses
            slot.maxWaveCapNow = maxWaveCapturePct
            slot.lastRotTagNow = lastRotationTag
            slot.cappedKellyFracNow = lastCappedKellyFraction
            slot.meanTickUsNow = stageProfiler.getMeanUs(StageProfiler.STAGE_TICK_TOTAL)
            slot.p99TickUsNow = stageProfiler.getPercentileUs(StageProfiler.STAGE_TICK_TOTAL, 0.99)
            slot.snapshotUsNow = stageProfiler.getMeanUs(StageProfiler.STAGE_SNAPSHOT)
            slot.stageStatsCopy = uiStageStatsScratch.toList()
            slot.hardwareTelemetryNow = buildHardwareTelemetrySnapshot()
            slot.binBtcBinLog = binBtcBinLog
            slot.binBtcMexcLog = binBtcMexcLog

            if (asyncUiProjection) {
                pendingSnapshotSlot.set(slot)
                uiProjectionExecutor.execute(asyncSnapshotRunnable)
                dispatchedAsync = true
            } else {
                emitUiSnapshotFromSlot(slot)
            }
        } finally {
            if (asyncUiProjection && !dispatchedAsync) {
                uiProjInFlight.set(false)
            }
        }
    }

    private fun advanceEmittedSnapSeq(seq: Long): Boolean {
        while (true) {
            val prev = lastEmittedSnapSeq.get()
            if (seq <= prev) return false
            if (lastEmittedSnapSeq.compareAndSet(prev, seq)) return true
        }
    }

    private fun emitUiSnapshotFromSlot(slot: SnapshotStageSlot) {
        val nowMs = slot.nowMs
        val diag = slot.diag ?: return
        val supParams = slot.supParams ?: return
        val pl = slot.pl ?: return
        val activeOrdersCopy = slot.activeOrdersCopy
        val positionsCopy = slot.positionsCopy
        val cs = slot.cs
        val hasFullNative = slot.hasFullNative
        val verticalPrimary = slot.verticalPrimary
        val shadowEnabledNow = slot.shadowEnabledNow
        val shadowAvailableNow = slot.shadowAvailableNow
        val haltedNow = slot.haltedNow
        val genesisRemSec = slot.genesisRemSec
        val cbTriggered = slot.cbTriggered
        val activeSlotSymbols = slot.activeSlotSymbols
        val maxSlotsNow = slot.maxSlots
        val cappedKellyFracNow = slot.cappedKellyFracNow
        val mexcConnNow = slot.mexcConnNow
        val binConnNow = slot.binConnNow
        val hotTicksNow = slot.hotTicksNow
        val paperTradingNow = slot.paperTradingNow

        var restingOrdersValNow = 0.0
        for (ord in activeOrdersCopy) {
            restingOrdersValNow += max(0.0, ord.amount - ord.filled) * ord.orderPrice
        }
        val metrics = AccountMetricsSnapshot(
            usdtBalance = slot.freeUsdt + slot.lockedOrderUsdt,
            freeUsdt = slot.freeUsdt,
            lockedOrderUsdt = slot.lockedOrderUsdt,
            restingOrdersValueUsdt = restingOrdersValNow,
            assetBalances = emptyMap(),
            lockedAssetBalances = emptyMap(),
            openCryptoExposureUsdt = slot.openExposure,
            totalEquityUsdt = slot.totalEquity,
            totalRealizedPnlUsdt = slot.realizedPnl,
            unrealizedPnlUsdt = slot.unrealizedPnl,
            peakEquityUsdt = slot.peakEquity,
            drawdownPct = slot.drawdownPct,
            openPositionsCount = slot.openPositionsCount,
            balanceConservationErrorUsdt = slot.conservationErr,
            accountingInvariantOk = slot.accountingOk,
        )

        val shadowSnap = if (hasFullNative) {
            shadowBridge.buildShadowSnapshotFromFullBuffers(
                fullScalarOut = slot.scalarOut,
                fullLongOut = slot.longOut,
                fullSymDoubleOut = slot.symDoubleOut,
                fullSymIntOut = slot.symIntOut,
                fullSymLongOut = slot.symLongOut,
            )
        } else {
            slot.nonFullShadowSnap ?: ShadowKernelUiSnapshot(
                nativeLoaded = shadowAvailableNow,
                shadowEnabled = shadowEnabledNow,
            )
        }

        val avgSlip = if (cs.totalFilledOrders > 0) cs.totalSlippageBpsSum / cs.totalFilledOrders else 0.0
        val execMetrics = SovereignTelemetryConfig.resolveUnifiedExecutionMetrics(
            useNativePrimary = hasFullNative,
            nativePlaced = shadowSnap.ordersPlaced,
            nativeFilled = shadowSnap.ordersFilled,
            nativeAdverseCancels = shadowSnap.adverseCancels,
            nativeStaleCancels = shadowSnap.staleCancels,
            nativeFillRatePct = shadowSnap.fillRatePct,
            nativeCancelToFillRatio = shadowSnap.cancelToFillRatio,
            nativeAdverseCancelRatePct = shadowSnap.adverseCancelRatePct,
            kotlinPlaced = cs.totalOrdersPlaced,
            kotlinFilled = cs.totalFilledOrders,
            kotlinAdverseCancels = cs.totalAdverseCancels,
            kotlinStaleCancels = cs.totalStaleCancels,
        )
        val readinessSnap = readinessMonitor.getStatus(
            totalOrdersPlaced = execMetrics.totalOrdersPlaced,
            totalFilledOrders = execMetrics.totalFilledOrders,
            totalAdverseCancels = execMetrics.totalAdverseCancels,
            totalStaleCancels = execMetrics.totalStaleCancels,
            avgSlippageBps = avgSlip,
            ssotFillRatePct = execMetrics.fillRatePct,
            ssotCancelToFillRatio = execMetrics.cancelToFillRatio,
        )

        var staleCount = 0
        var freshBinancePairs = 0
        val symSnaps = ArrayList<SymbolMicrostructureSnapshot>(N)

        val posBySym = HashMap<String, ExitPositionState>(positionsCopy.size * 2 + 1)
        for (p in positionsCopy) posBySym[p.symbol] = p
        val orderBySym = HashMap<String, RestingOrder>(activeOrdersCopy.size * 2 + 1)
        for (o in activeOrdersCopy) {
            val prev = orderBySym[o.symbol]
            if (prev == null || o.side == OrderSide.SELL) orderBySym[o.symbol] = o
        }

        if (hasFullNative) {
            for (i in 0 until N) {
                val sym = SovereignConfig.TRADING_PAIRS[i]
                val dBase = i * 30
                val iBase = i * 10
                val bookAge = if (slot.mexcTs[i] > 0L) max(0L, nowMs - slot.mexcTs[i]) else 0L
                val isStale = !slot.mexcValid[i] || bookAge > SovereignConfig.maxBookAgeMs(i)
                if (isStale) staleCount++
                val binFresh = slot.binFresh[i]
                if (binFresh) freshBinancePairs++

                val activeOrder = orderBySym[sym]
                val pos = posBySym[sym]
                val bidState = slot.symIntOut[iBase + 8]
                val nativeActiveBid = if (bidState in 1..3) slot.symDoubleOut[dBase + 24] else 0.0

                val status = when {
                    haltedNow -> SymbolEngineStatus.HALTED
                    (supParams.pairBlacklist.contains(sym)) -> SymbolEngineStatus.BLACKLISTED
                    !slot.mexcValid[i] && slot.staleReason[i] == "WARMUP" -> SymbolEngineStatus.WARMUP
                    isStale -> SymbolEngineStatus.STALE_HALT
                    else -> SymbolEngineStatus.ACTIVE
                }

                val strategy = when {
                    haltedNow -> SymbolStrategyLabel.HALTED
                    pos != null -> SymbolStrategyLabel.IN_POSITION
                    (activeOrder != null && activeOrder.side == OrderSide.BUY) || nativeActiveBid > 0.0 -> SymbolStrategyLabel.MAKER_BID
                    status == SymbolEngineStatus.WARMUP || genesisRemSec > 0 -> SymbolStrategyLabel.WARMUP
                    status == SymbolEngineStatus.STALE_HALT -> SymbolStrategyLabel.STALE_HALT
                    else -> SymbolStrategyLabel.HOLD
                }

                val bPrice = slot.symDoubleOut[dBase + 10].takeIf { it > 0.0 } ?: slot.bestBid[i].takeIf { it > 0.0 }
                val aPrice = slot.symDoubleOut[dBase + 11].takeIf { it > 0.0 } ?: slot.bestAsk[i].takeIf { it > 0.0 }
                val mid = if (bPrice != null && aPrice != null) 0.5 * (bPrice + aPrice) else slot.latestMid[i].takeIf { it > 0.0 }
                val micro = slot.symDoubleOut[dBase + 12].takeIf { it > 0.0 }
                val fairPx = slot.fairExit[i].takeIf { it > 0.0 }
                val sprBps = slot.symDoubleOut[dBase + 14].takeIf { it > 0.0 }
                val pWhale = slot.symDoubleOut[dBase + 1]
                val pTox = slot.symDoubleOut[dBase + 3]
                val cGraph = slot.symDoubleOut[dBase + 4]
                val tExitMs = (slot.symDoubleOut[dBase + 6] * 1000.0).toLong().coerceAtLeast(1500L)
                val quoteTtlDispMs = if (strategy == SymbolStrategyLabel.IN_POSITION) tExitMs else tExitMs.coerceIn(2_500L, 3_680L)
                val dynMinSpread = slot.dynMinSpread[i]
                val effLeadFloor = slot.effLeadFloor[i]
                val clampedKelly = slot.clampedKelly[i]
                val entryRegime = EntryGateRegime.fromCode(slot.entryRegime[i])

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
                } ?: if (nativeActiveBid > 0.0 && pos == null) {
                    val estNotional = if (clampedKelly > 0.0) clampedKelly else slot.clampedKelly[i]
                    val amt = when {
                        slot.symDoubleOut[dBase + 26] > 0.0 -> slot.symDoubleOut[dBase + 26]
                        slot.shadowQty[i] > 0.0 -> slot.shadowQty[i]
                        estNotional > 0.0 -> estNotional / nativeActiveBid
                        else -> 0.0
                    }
                    val estQAhead = max(0.0, bestBidQty[i].takeIf { it > 0.0 } ?: amt)
                    val tol = max(1e-9, symbolRules[i].tickSize * 0.25)
                    val atBbo = bPrice != null && nativeActiveBid >= bPrice - tol
                    val ticksBehind = if (!atBbo && bPrice != null && symbolRules[i].tickSize > 0.0) {
                        max(1.0, (bPrice - nativeActiveBid) / symbolRules[i].tickSize)
                    } else 0.0
                    val estPFill = QueueEstimatorMath.computeFillProbability(
                        qAhead = estQAhead,
                        ewmaAggressorRate = max(1e-4, amt * 0.5),
                        ewmaCancelAheadRate = 0.0,
                        ewmaTradeSize = max(1e-6, amt),
                        tauRemSec = quoteTtlDispMs / 1000.0,
                        isAtBbo = atBbo,
                        ticksBehindTouch = ticksBehind,
                    )
                    RestingOrderUiSnapshot(
                        side = OrderSide.BUY.name,
                        price = nativeActiveBid,
                        amount = amt,
                        filled = slot.symDoubleOut[dBase + 27],
                        qAhead = estQAhead,
                        expectedFillTimeMs = quoteTtlDispMs.toDouble(),
                        fillProbability = estPFill,
                        reason = "C++_MATRIX_BID",
                        state = NativeKernelBridge.orderStateName(bidState),
                    )
                } else null

                val wavePct = if (pos != null && mid != null && pos.avgEntryPrice > 0.0) {
                    ((mid - pos.avgEntryPrice) / pos.avgEntryPrice) * 100.0
                } else 0.0

                symSnaps.add(
                    SymbolMicrostructureSnapshot(
                        index = i,
                        symbol = sym,
                        assetName = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                        status = status,
                        staleReason = if (isStale) (slot.staleReason[i] ?: "STALE_BOOK") else null,
                        midPrice = mid,
                        microPrice = micro,
                        fairExitPrice = fairPx,
                        bestBid = bPrice,
                        bestAsk = aPrice,
                        spreadBps = sprBps,
                        bookAgeMs = bookAge,
                        ofiEma = slot.symDoubleOut[dBase + 15],
                        spoofScore = pTox,
                        spoofBlocked = slot.symIntOut[iBase + 0] == NativeKernelBridge.REGIME_TOXIC_AVALANCHE,
                        hawkesBuyIntensity = 1.0 - pWhale,
                        hawkesSellIntensity = pWhale,
                        hawkesHRatio = 1.0 - 2.0 * pWhale,
                        hawkesTotalIntensity = slot.symDoubleOut[dBase + 5],
                        kalmanFairPrice = fairPx,
                        kalmanVelocity = slot.symDoubleOut[dBase + 16],
                        kalmanVelocityZ = slot.symDoubleOut[dBase + 16],
                        binanceMicroPrice = if (binFresh) slot.symDoubleOut[dBase + 13].takeIf { it > 0.0 } else null,
                        leadDeltaBps = if (binFresh) slot.symDoubleOut[dBase + 17] else null,
                        basisBps = slot.symDoubleOut[dBase + 18],
                        quoteTtlMs = quoteTtlDispMs,
                        sectorScore = cGraph,
                        continuumScore = cGraph,
                        continuumThreshold = 0.50,
                        strategy = strategy,
                        rules = symbolRules[i],
                        hasPosition = pos != null,
                        exitStageLabel = pos?.exitStageLabel,
                        waveCapturePct = wavePct,
                        escalatorLockPct = pos?.waveHighProfitFloorRatio?.times(100.0),
                        lastRejectReason = if (pos != null || activeOrder != null) null else formatRejectReasonFromStaged(slot, i),
                        restingOrder = restUi,
                        dynamicMinSpreadBps = dynMinSpread,
                        effectiveLeadFloorBps = effLeadFloor,
                        clampedKellyNotional = clampedKelly,
                        flowEntropy = slot.scalarOut[11],
                        entryGateRegime = entryRegime,
                    )
                )
            }
        } else {
            for (i in 0 until N) {
                val sym = SovereignConfig.TRADING_PAIRS[i]
                val bookAge = if (slot.mexcTs[i] > 0L) max(0L, nowMs - slot.mexcTs[i]) else 0L
                val isStale = !slot.mexcValid[i] || bookAge > SovereignConfig.maxBookAgeMs(i)
                if (isStale) staleCount++
                val binFresh = slot.binFresh[i]
                if (binFresh) freshBinancePairs++

                val activeOrder = orderBySym[sym]
                val pos = posBySym[sym]

                val status = when {
                    haltedNow -> SymbolEngineStatus.HALTED
                    (supParams.pairBlacklist.contains(sym)) -> SymbolEngineStatus.BLACKLISTED
                    !slot.mexcValid[i] && slot.staleReason[i] == "WARMUP" -> SymbolEngineStatus.WARMUP
                    isStale -> SymbolEngineStatus.STALE_HALT
                    else -> SymbolEngineStatus.ACTIVE
                }

                val strategy = when {
                    haltedNow -> SymbolStrategyLabel.HALTED
                    pos != null -> SymbolStrategyLabel.IN_POSITION
                    activeOrder != null && activeOrder.side == OrderSide.BUY -> SymbolStrategyLabel.MAKER_BID
                    status == SymbolEngineStatus.WARMUP || genesisRemSec > 0 -> SymbolStrategyLabel.WARMUP
                    status == SymbolEngineStatus.STALE_HALT -> SymbolStrategyLabel.STALE_HALT
                    else -> SymbolStrategyLabel.HOLD
                }

                val bPrice = slot.bestBid[i].takeIf { it > 0.0 }
                val aPrice = slot.bestAsk[i].takeIf { it > 0.0 }
                val mid = slot.latestMid[i].takeIf { it > 0.0 }
                val micro = slot.stoikovMicro[i].takeIf { it > 0.0 }
                val sprBps = if (mid != null && slot.stoikovSpread[i] > 0.0) (slot.stoikovSpread[i] / mid) * 1e4 else null
                val hasLead = binFresh && slot.binMicro[i] > 0.0 && micro != null
                val leadDeltaBps = if (hasLead) {
                    (ln(slot.binMicro[i]) - slot.basisDelta[i] - ln(micro!!)) * 1e4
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

                val previewClampedKelly = if (slot.clampedKelly[i] > 0.0) {
                    slot.clampedKelly[i]
                } else {
                    val slotHint = if (metrics.totalEquityUsdt >= SovereignTelemetryConfig.TWO_SLOT_EQUITY_USDT) 0.48f else 0.95f
                    val previewPBayes = if (lastKellySampleSize > 0) {
                        lastKellySmoothedWinProb.toFloat()
                    } else {
                        (1.0 - diag.compositeToxicity).coerceIn(0.05, 0.95).toFloat()
                    }
                    SovereignTelemetryConfig.computeClampedKellyNotional(
                        equityUsdt = metrics.totalEquityUsdt,
                        rawKelly = cappedKellyFracNow.toFloat(),
                        pBayes = previewPBayes,
                        slotFractionHint = slotHint,
                        freeUsdt = metrics.freeUsdt,
                        minNotionalUsdt = symbolRules[i].minNotional,
                        stepSize = symbolRules[i].stepSize,
                        execBidPx = bPrice ?: 0.0,
                        rlsEdge = diag.edgeScore.toFloat(),
                    )
                }

                symSnaps.add(
                    SymbolMicrostructureSnapshot(
                        index = i,
                        symbol = sym,
                        assetName = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                        status = status,
                        staleReason = if (isStale) (slot.staleReason[i] ?: "STALE_BOOK") else null,
                        midPrice = mid,
                        microPrice = micro,
                        fairExitPrice = slot.fairExit[i].takeIf { it > 0.0 },
                        bestBid = bPrice,
                        bestAsk = aPrice,
                        spreadBps = sprBps,
                        bookAgeMs = bookAge,
                        ofiEma = slot.ofiEma[i],
                        spoofScore = slot.spoofScore[i],
                        spoofBlocked = slot.spoofBlocked[i],
                        hawkesBuyIntensity = slot.hawkesBuy[i],
                        hawkesSellIntensity = slot.hawkesSell[i],
                        hawkesHRatio = slot.hawkesH[i],
                        hawkesTotalIntensity = slot.hawkesTot[i],
                        kalmanFairPrice = slot.kalmanFair[i].takeIf { it > 0.0 },
                        kalmanVelocity = slot.kalmanVel[i],
                        kalmanVelocityZ = slot.kalmanVelZ[i],
                        binanceMicroPrice = if (binFresh) slot.binMicro[i].takeIf { it > 0.0 } else null,
                        leadDeltaBps = leadDeltaBps,
                        basisBps = slot.basisDelta[i] * 1e4,
                        atr1m = slot.atr1m[i],
                        rhoSigma = slot.rhoSigma[i],
                        regimeScore = slot.regimeScore[i],
                        ofiGate = slot.ofiGate[i],
                        hawkesGate = slot.hawkesGate[i],
                        adverseCancelBps = slot.advCancelBps[i],
                        quoteTtlMs = slot.quoteTtlMs[i],
                        hBuy = slot.hBuy[i],
                        hBuyCancelGate = slot.hBuyCancel[i],
                        macroRegime = slot.macroRegime[i],
                        trendElasticity = slot.trendElast[i],
                        bbWidth = slot.bbWidth[i],
                        squeezeIntensity = slot.squeezeInt[i],
                        squeezeActive = slot.squeezeAct[i],
                        sectorScore = slot.sectorScore[i],
                        netFlow = slot.netFlow[i],
                        sectorRank = slot.sectorRank[i].takeIf { it > 0 },
                        quarantined = slot.quarantined[i],
                        quarantineRemainingSec = slot.quarRem[i],
                        decayedAdversePct = slot.decayedAdvPct[i],
                        continuumScore = slot.contScore[i],
                        continuumThreshold = slot.contThresh[i],
                        strategy = strategy,
                        rules = symbolRules[i],
                        hasPosition = pos != null,
                        exitStageLabel = pos?.exitStageLabel,
                        waveCapturePct = wavePct,
                        escalatorLockPct = pos?.waveHighProfitFloorRatio?.times(100.0),
                        lastRejectReason = if (pos != null || activeOrder != null) null else formatRejectReasonFromStaged(slot, i),
                        restingOrder = restUi,
                        dynamicMinSpreadBps = slot.dynMinSpread[i],
                        effectiveLeadFloorBps = slot.effLeadFloor[i],
                        clampedKellyNotional = previewClampedKelly,
                        flowEntropy = slot.flowEntropy[i],
                        entryGateRegime = EntryGateRegime.fromCode(slot.entryRegime[i]),
                    )
                )
            }
        }

        val posUiList = buildPositionUiListFromStaged(nowMs, positionsCopy, slot.latestMid)
        val restingQuotesList = buildRestingQuoteUiListFromStaged(
            slot = slot,
            hasFullNative = hasFullNative,
            verticalPrimary = verticalPrimary,
            activeOrders = activeOrdersCopy,
            posBySym = posBySym,
        )

        val netPnl = metrics.totalEquityUsdt - slot.initCap
        val netPnlPct = if (slot.initCap > 0.0) (netPnl / slot.initCap) * 100.0 else 0.0

        val btcDriftBps: Double?
        val btcVelZ: Double
        val btcShieldBlocked: Boolean
        if (hasFullNative) {
            btcVelZ = slot.symDoubleOut[16]
            btcDriftBps = if (slot.binFresh[SovereignConfig.BTC_INDEX]) slot.symDoubleOut[17] else null
            btcShieldBlocked = btcVelZ < -3.0 || (btcDriftBps != null && btcDriftBps < -8.0)
        } else {
            val btcIdx = SovereignConfig.BTC_INDEX
            val hasBtcDrift = slot.binFresh[btcIdx] &&
                slot.binMicro[btcIdx] > 0.0 &&
                slot.stoikovMicro[btcIdx] > 0.0
            btcDriftBps = if (hasBtcDrift) {
                ((if (slot.binBtcBinLog != 0.0) slot.binBtcBinLog else ln(slot.binMicro[btcIdx])) -
                    slot.basisDelta[btcIdx] -
                    (if (slot.binBtcMexcLog != 0.0) slot.binBtcMexcLog else ln(slot.stoikovMicro[btcIdx]))) * 1e4
            } else null
            btcVelZ = slot.kalmanVelZ[btcIdx]
            btcShieldBlocked = btcVelZ < -0.55 || (btcDriftBps != null && btcDriftBps < -8.0)
        }

        val anyPositiveSymbolKelly = symSnaps.firstOrNull { it.status == SymbolEngineStatus.ACTIVE && it.clampedKellyNotional > 0.0 }
            ?: symSnaps.firstOrNull { it.clampedKellyNotional > 0.0 }
        val primaryGateSym = anyPositiveSymbolKelly
            ?: symSnaps.firstOrNull { it.status == SymbolEngineStatus.ACTIVE }
            ?: symSnaps.firstOrNull()
        val activePositionOrQuote = activeSlotSymbols > 0 ||
            metrics.openPositionsCount > 0 ||
            activeOrdersCopy.isNotEmpty() ||
            metrics.lockedOrderUsdt > 0.0 ||
            metrics.openCryptoExposureUsdt > 0.0
        val rawGateKelly = primaryGateSym?.clampedKellyNotional ?: slot.clampedKelly[0]
        if (cbTriggered || haltedNow || metrics.totalEquityUsdt < 5.0) {
            lastKnownActiveKellyNotional = 0.0
        } else if (rawGateKelly > 0.0) {
            lastKnownActiveKellyNotional = rawGateKelly
        }
        val effectiveGateKelly = when {
            rawGateKelly > 0.0 -> rawGateKelly
            cbTriggered || haltedNow || supParams.regime == SupervisorRegime.TOXIC_HALT || metrics.totalEquityUsdt < 5.0 -> 0.0
            lastKnownActiveKellyNotional > 0.0 -> lastKnownActiveKellyNotional
            activePositionOrQuote -> {
                val slotHint = if (metrics.totalEquityUsdt >= SovereignTelemetryConfig.TWO_SLOT_EQUITY_USDT) 0.48f else 0.95f
                val previewPBayes = if (lastKellySampleSize > 0) {
                    lastKellySmoothedWinProb.toFloat()
                } else {
                    (1.0 - diag.compositeToxicity).coerceIn(0.05, 0.95).toFloat()
                }
                val theoretical = SovereignTelemetryConfig.computeClampedKellyNotional(
                    equityUsdt = metrics.totalEquityUsdt,
                    rawKelly = cappedKellyFracNow.toFloat(),
                    pBayes = previewPBayes,
                    slotFractionHint = slotHint,
                    freeUsdt = max(metrics.freeUsdt, metrics.totalEquityUsdt * slotHint),
                    minNotionalUsdt = primaryGateSym?.rules?.minNotional ?: 5.0,
                    stepSize = primaryGateSym?.rules?.stepSize ?: 0.0001,
                    execBidPx = primaryGateSym?.bestBid ?: 0.0,
                    rlsEdge = diag.edgeScore.toFloat(),
                )
                val deployedNotional = max(
                    activeOrdersCopy.maxOfOrNull { it.orderPrice * it.amount } ?: 0.0,
                    positionsCopy.maxOfOrNull { it.totalCostUsdt } ?: 0.0,
                )
                val resolved = if (theoretical > 0.0) theoretical else deployedNotional
                if (resolved > 0.0) lastKnownActiveKellyNotional = resolved
                resolved
            }
            else -> 0.0
        }

        val summaryGate = SovereignTelemetryConfig.buildSnapshotTelemetry(
            dynamicMinSpreadBps = primaryGateSym?.dynamicMinSpreadBps ?: slot.dynMinSpread[0],
            effectiveLeadFloorBps = primaryGateSym?.effectiveLeadFloorBps ?: slot.effLeadFloor[0],
            clampedKellyNotional = effectiveGateKelly,
            cappedKellyFraction = cappedKellyFracNow,
            flowEntropy = diag.orderflowEntropy,
            vpin = (primaryGateSym?.index ?: 0).let { slot.vpinProxy[it].toDouble() },
            phiOu = (primaryGateSym?.index ?: 0).let { slot.phiOu[it].toDouble() },
            entryRegime = primaryGateSym?.entryGateRegime ?: EntryGateRegime.RANGING,
            equityUsdt = metrics.totalEquityUsdt,
        )

        val snap = EngineSnapshot(
            version = 2,
            connected = mexcConnNow || hotTicksNow > 0L,
            halted = haltedNow,
            forceTradeMode = slot.forceTradeNow && paperTradingNow,
            paperTrading = paperTradingNow,
            hasApiCredentials = slot.hasCredsNow,
            executionMode = if (paperTradingNow) "PAPER_MODE" else "LIVE_SPOT_V3",
            feedMode = if (freshBinancePairs > 0 || binConnNow) "DUAL_LEAD" else "MEXC_STANDALONE",
            genesisWarmup = genesisRemSec > 0,
            genesisWarmupRemainingSec = genesisRemSec,
            harvestModeActive = slot.harvestNow,
            sessionRealizedPeakPnlUsdt = slot.sessionPeakNow,
            sessionHwmDayUtc = slot.sessionDayNow,
            sessionTradesCount = slot.sessionTradesNow,
            btcShieldBlocked = btcShieldBlocked,
            globalStopShieldActive = slot.globalStopShield,
            btcKalmanVelocityZ = btcVelZ,
            btcLeadDriftBps = btcDriftBps,
            marketBreadth = slot.marketBreadthNow,
            riskOffActive = slot.riskOffNow,
            supervisorRegime = supParams.regime,
            supervisorSource = supParams.source,
            supervisorKellyScale = supParams.kellyScale,
            supervisorAtrTrailMult = supParams.atrTrailMult,
            supervisorRationale = supParams.rationale,
            nextSupervisorRunInSec = slot.nextSupInSec,
            brainPersisted = slot.brainPersistedNow,
            brainDiagnostics = diag,
            profitLock = ProfitLockUiSnapshot(
                initialCapitalUsdt = pl.initialCapitalUsdt,
                realizedEquityHwmUsdt = pl.realizedEquityHwmUsdt,
                lockedProfitFloorUsdt = pl.lockedProfitFloorUsdt,
                consecutiveLossStreak = pl.consecutiveLossStreak,
                lockCushionUsdt = slot.dual.lockCushionUsdt,
                cbCushionUsdt = slot.dual.cbCushionUsdt,
                activeCushionUsdt = slot.dual.activeCushionUsdt,
                normalizedLockRatio = slot.dual.normalizedLockRatio,
                tauLock = slot.dual.tauLock,
                streakDamping = slot.dual.streakDamping,
                velocityMultiplier = slot.dual.velocityMultiplier,
                riskThrottleFactor = slot.dual.riskThrottleFactor,
                nextProfitLockTargetUsdt = slot.nextStepTarget,
                nextProfitLockValueUsdt = slot.nextLockVal,
            ),
            feedHealth = FeedHealthUiSnapshot(
                mexcConnected = mexcConnNow,
                binanceConnected = binConnNow,
                binanceAvailable = freshBinancePairs > 0 || binConnNow,
                mexcMessages = slot.mexcMsgsNow,
                binanceMessages = slot.binMsgsNow,
                staleSymbolsCount = staleCount,
                crossedShieldCount = slot.crossedNow,
                ewmaFeedJitterMs = slot.jitterNow,
                serverTimeOffsetMs = slot.srvOffsetNow,
                liveRateQueueDepth = slot.rateDepthNow,
                staleFeedTicksDropped = slot.staleDropsNow,
                restFallbackCount = slot.restFallbackCountNow,
                isRestFallbackActive = slot.restFallbackActiveNow,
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
                circuitBreakerTriggered = cbTriggered,
                openPositionsCount = metrics.openPositionsCount,
                balanceConservationErrorUsdt = metrics.balanceConservationErrorUsdt,
                accountingInvariantOk = metrics.accountingInvariantOk,
            ),
            execStats = ExecutionStatsSnapshot(
                totalOrdersPlaced = execMetrics.totalOrdersPlaced,
                totalFilledOrders = execMetrics.totalFilledOrders,
                totalAdverseCancels = execMetrics.totalAdverseCancels,
                totalStaleCancels = execMetrics.totalStaleCancels,
                totalBenignRequotes = cs.totalBenignRequotes,
                fillRatePct = execMetrics.fillRatePct,
                adverseCancelRatePct = execMetrics.adverseCancelRatePct,
                cancelToFillRatio = execMetrics.cancelToFillRatio,
                avgSlippageBps = avgSlip,
                activeSlotCount = max(activeSlotSymbols, restingQuotesList.count { it.side == "BUY" }),
                maxSlots = maxSlotsNow,
            ),
            readiness = readinessSnap,
            shadowKernel = shadowSnap,
            gateTelemetry = summaryGate,
            hardwareTelemetry = slot.hardwareTelemetryNow,
            waveWins = slot.waveWinsNow,
            waveLosses = slot.waveLossesNow,
            maxWaveCapturePct = slot.maxWaveCapNow,
            lastRotationTag = slot.lastRotTagNow,
            positions = posUiList,
            symbols = symSnaps,
            recentExecutions = slot.execsCopy,
            recentEvents = slot.eventsCopy,
            stageStats = slot.stageStatsCopy,
            meanTickUs = slot.meanTickUsNow,
            p99TickUs = slot.p99TickUsNow,
            snapshotUs = slot.snapshotUsNow,
            totalHotTicks = hotTicksNow,
            snapshotPublishedAtMs = nowMs,
        )

        val kernelCode = if (hasFullNative || (shadowEnabledNow && shadowAvailableNow)) {
            shadowSnap.regimeCode
        } else {
            when (supParams.regime) {
                SupervisorRegime.TRENDING -> NativeKernelBridge.REGIME_TRANSIENT_EXPLOIT
                SupervisorRegime.TOXIC_HALT -> NativeKernelBridge.REGIME_TOXIC_AVALANCHE
                SupervisorRegime.RANGING -> NativeKernelBridge.REGIME_BENIGN
            }
        }
        val kernelLabel = NativeKernelBridge.regimeName(kernelCode)
        val unifiedDataState = SovereignTelemetryConfig.buildUnifiedDataState(
            connected = mexcConnNow || hotTicksNow > 0L,
            liveTrading = !paperTradingNow,
            readinessMetCount = readinessSnap.criteria.metCount(),
            readinessTotalCount = 10,
            readyForLiveCapital = readinessSnap.readyForLiveCapital,
            totalEquityUsdt = metrics.totalEquityUsdt,
            freeUsdt = metrics.freeUsdt,
            lockedUsdt = metrics.lockedOrderUsdt,
            spotAssetsUsdt = metrics.openCryptoExposureUsdt,
            netPnlUsdt = netPnl,
            netPnlPct = netPnlPct,
            drawdownPct = metrics.drawdownPct,
            kernelStatusCode = kernelCode,
            kernelStatusLabel = kernelLabel,
            circuitBreakerTriggered = cbTriggered,
            halted = haltedNow,
            conservationDeltaUsd = metrics.balanceConservationErrorUsdt,
            accountingInvariantOk = metrics.accountingInvariantOk,
            hmmRegime = supParams.regime,
            hmmTrendingBelief = diag.beliefs.trending.toFloat(),
            hmmRangingBelief = diag.beliefs.ranging.toFloat(),
            hmmToxicBelief = diag.beliefs.toxicHalt.toFloat(),
            rlsEdgeLcb = diag.edgeScore,
            flowEntropy = diag.orderflowEntropy,
            klSurprise = diag.klSurprise,
            nextSupervisorRunInSec = slot.nextSupInSec,
            execMetrics = execMetrics,
            activeSlotCount = max(activeSlotSymbols, restingQuotesList.count { it.side == "BUY" }),
            maxSlots = maxSlotsNow,
            gateTelemetry = summaryGate,
            positions = posUiList,
            restingQuotes = restingQuotesList,
            hardwareTelemetry = slot.hardwareTelemetryNow,
        )
        if (advanceEmittedSnapSeq(slot.seq)) {
            _dataStateFlow.value = unifiedDataState
            _snapshotFlow.value = snap
        }
    }

    private fun buildPositionUiListFromStaged(
        nowMs: Long,
        openPositions: List<ExitPositionState>,
        mids: DoubleArray,
    ): List<PositionUiSnapshot> {
        if (openPositions.isEmpty()) return emptyList()
        return openPositions.map { p ->
            val i = SovereignConfig.symbolIndexOf(p.symbol)
            val mark = if (i >= 0 && mids[i] > 0.0) mids[i] else p.avgEntryPrice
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
    }

    private fun buildRestingQuoteUiListFromStaged(
        slot: SnapshotStageSlot,
        hasFullNative: Boolean,
        verticalPrimary: Boolean,
        activeOrders: List<RestingOrder>,
        posBySym: Map<String, ExitPositionState>,
    ): List<RestingQuoteUiSnapshot> {
        val quotes = ArrayList<RestingQuoteUiSnapshot>(activeOrders.size + 2)
        var seenBuyMask = 0
        var seenSellMask = 0

        for (ord in activeOrders) {
            val idx = SovereignConfig.symbolIndexOf(ord.symbol)
            val baseAsset = if (idx >= 0) SovereignConfig.ASSET_DISPLAY_NAMES[idx] else ord.symbol.removeSuffix("/USDT")
            if (idx >= 0) {
                if (ord.side == OrderSide.BUY) seenBuyMask = seenBuyMask or (1 shl idx)
                else seenSellMask = seenSellMask or (1 shl idx)
            }
            quotes.add(
                RestingQuoteUiSnapshot(
                    symbol = ord.symbol,
                    baseAsset = baseAsset,
                    side = ord.side.name,
                    price = ord.orderPrice,
                    amount = ord.amount,
                    notionalUsdt = ord.orderPrice * ord.amount,
                    qAhead = ord.qAhead,
                    fillProbability = ord.fillProbability,
                    state = ord.state.name,
                    reason = ord.reason,
                    source = "MAKER_EXECUTOR",
                )
            )
        }

        if (verticalPrimary) {
            for (i in 0 until N) {
                val sym = SovereignConfig.TRADING_PAIRS[i]
                val dBase = i * 30
                val iBase = i * 10
                val bidState = if (hasFullNative) slot.symIntOut[iBase + 8] else NativeKernelBridge.ORDER_OPEN
                val askState = if (hasFullNative) slot.symIntOut[iBase + 9] else NativeKernelBridge.ORDER_OPEN
                val bidPx = if (hasFullNative) {
                    if (bidState in 1..3) slot.symDoubleOut[dBase + 24] else 0.0
                } else {
                    slot.shadowBid[i]
                }
                val askPx = if (hasFullNative) {
                    if (askState in 1..3) slot.symDoubleOut[dBase + 25] else 0.0
                } else {
                    slot.shadowAsk[i]
                }
                if (bidPx > 0.0 && (seenBuyMask and (1 shl i)) == 0) {
                    val estNotional = slot.clampedKelly[i]
                    val amt = when {
                        hasFullNative && slot.symDoubleOut[dBase + 26] > 0.0 -> slot.symDoubleOut[dBase + 26]
                        slot.shadowQty[i] > 0.0 -> slot.shadowQty[i]
                        estNotional > 0.0 -> estNotional / bidPx
                        else -> 0.0
                    }
                    quotes.add(
                        RestingQuoteUiSnapshot(
                            symbol = sym,
                            baseAsset = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                            side = OrderSide.BUY.name,
                            price = bidPx,
                            amount = amt,
                            notionalUsdt = bidPx * amt,
                            state = NativeKernelBridge.orderStateName(bidState),
                            reason = "C++_MATRIX_BID",
                            source = "C++_MATRIX",
                        )
                    )
                }
                val posQty = posBySym[sym]?.quantity ?: 0.0
                val invQty = if (hasFullNative) slot.symDoubleOut[dBase + 9] else slot.shadowInv[i]
                if (askPx > 0.0 && (seenSellMask and (1 shl i)) == 0 && (invQty > 0.0 || posQty > 0.0)) {
                    val amt = invQty.takeIf { it > 0.0 } ?: posQty
                    quotes.add(
                        RestingQuoteUiSnapshot(
                            symbol = sym,
                            baseAsset = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                            side = OrderSide.SELL.name,
                            price = askPx,
                            amount = amt,
                            notionalUsdt = askPx * amt,
                            state = NativeKernelBridge.orderStateName(askState),
                            reason = "C++_MATRIX_ASK",
                            source = "C++_MATRIX",
                        )
                    )
                }
            }
        }
        return quotes
    }

    private fun buildPositionUiList(nowMs: Long): List<PositionUiSnapshot> {
        return buildPositionUiListFromStaged(nowMs, makerExecutor.getPositionsCollection().toList(), latestMidPrices)
    }

    private fun buildRestingQuoteUiList(hasFullNative: Boolean): List<RestingQuoteUiSnapshot> {
        val activeOrders = makerExecutor.getAllRestingOrders()
        val quotes = ArrayList<RestingQuoteUiSnapshot>(activeOrders.size + 2)
        var seenBuyMask = 0
        var seenSellMask = 0

        for (ord in activeOrders) {
            val idx = SovereignConfig.symbolIndexOf(ord.symbol)
            val baseAsset = if (idx >= 0) SovereignConfig.ASSET_DISPLAY_NAMES[idx] else ord.symbol.removeSuffix("/USDT")
            if (idx >= 0) {
                if (ord.side == OrderSide.BUY) seenBuyMask = seenBuyMask or (1 shl idx)
                else seenSellMask = seenSellMask or (1 shl idx)
            }
            quotes.add(
                RestingQuoteUiSnapshot(
                    symbol = ord.symbol,
                    baseAsset = baseAsset,
                    side = ord.side.name,
                    price = ord.orderPrice,
                    amount = ord.amount,
                    notionalUsdt = ord.orderPrice * ord.amount,
                    qAhead = ord.qAhead,
                    fillProbability = ord.fillProbability,
                    state = ord.state.name,
                    reason = ord.reason,
                    source = "MAKER_EXECUTOR",
                )
            )
        }

        if (useNativeVerticalPrimary) {
            for (i in 0 until N) {
                val sym = SovereignConfig.TRADING_PAIRS[i]
                val dBase = i * 30
                val iBase = i * 10
                val bidState = if (hasFullNative) fullSymIntOut[iBase + 8] else NativeKernelBridge.ORDER_OPEN
                val askState = if (hasFullNative) fullSymIntOut[iBase + 9] else NativeKernelBridge.ORDER_OPEN
                val bidPx = if (hasFullNative) {
                    if (bidState in 1..3) fullSymDoubleOut[dBase + 24] else 0.0
                } else shadowLastBidPx[i]
                val askPx = if (hasFullNative) {
                    if (askState in 1..3) fullSymDoubleOut[dBase + 25] else 0.0
                } else shadowLastAskPx[i]
                if (bidPx > 0.0 && (seenBuyMask and (1 shl i)) == 0) {
                    val estNotional = lastClampedKellyNotional[i]
                    val amt = when {
                        hasFullNative && fullSymDoubleOut[dBase + 26] > 0.0 -> fullSymDoubleOut[dBase + 26]
                        shadowLastQty[i] > 0.0 -> shadowLastQty[i]
                        estNotional > 0.0 -> estNotional / bidPx
                        else -> 0.0
                    }
                    quotes.add(
                        RestingQuoteUiSnapshot(
                            symbol = sym,
                            baseAsset = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                            side = OrderSide.BUY.name,
                            price = bidPx,
                            amount = amt,
                            notionalUsdt = bidPx * amt,
                            state = NativeKernelBridge.orderStateName(bidState),
                            reason = "C++_MATRIX_BID",
                            source = "C++_MATRIX",
                        )
                    )
                }
                if (askPx > 0.0 && (seenSellMask and (1 shl i)) == 0 && (shadowLastInvQty[i] > 0.0 || makerExecutor.getPosition(sym) != null)) {
                    val amt = shadowLastInvQty[i].takeIf { it > 0.0 } ?: (makerExecutor.getPosition(sym)?.quantity ?: 0.0)
                    quotes.add(
                        RestingQuoteUiSnapshot(
                            symbol = sym,
                            baseAsset = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                            side = OrderSide.SELL.name,
                            price = askPx,
                            amount = amt,
                            notionalUsdt = askPx * amt,
                            state = NativeKernelBridge.orderStateName(askState),
                            reason = "C++_MATRIX_ASK",
                            source = "C++_MATRIX",
                        )
                    )
                }
            }
        }
        return quotes
    }

    private val immediateUiRunnable = Runnable {
        try {
            val slot = pendingImmSlot.get() ?: return@Runnable
            activeImmSlot.set(slot)
            pendingImmSlot.compareAndSet(slot, null)
            val posList: List<PositionUiSnapshot>
            val quotesList: List<RestingQuoteUiSnapshot>
            val activeSlots: Int
            val isConnected: Boolean
            try {
                val nowMs = slot.nowMs
                isConnected = slot.connected
                activeSlots = slot.activeSlotsCount
                if (slot.positionsCount == 0) {
                    posList = emptyList()
                } else {
                    val outP = ArrayList<PositionUiSnapshot>(slot.positionsCount)
                    for (k in 0 until slot.positionsCount) {
                        val p = slot.positionsBuf[k] ?: continue
                        val i = SovereignConfig.symbolIndexOf(p.symbol)
                        val mark = if (i >= 0 && slot.midBuf[i] > 0.0) slot.midBuf[i] else p.avgEntryPrice
                        val valUsdt = p.quantity * mark
                        val upnl = valUsdt - p.totalCostUsdt
                        val upnlPct = if (p.totalCostUsdt > 0.0) (upnl / p.totalCostUsdt) * 100.0 else 0.0
                        outP.add(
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
                        )
                    }
                    posList = outP
                }
                val outQ = ArrayList<RestingQuoteUiSnapshot>(slot.ordersCount + 2)
                var seenBuyMask = 0
                var seenSellMask = 0
                for (k in 0 until slot.ordersCount) {
                    val ord = slot.ordersBuf[k] ?: continue
                    val idx = SovereignConfig.symbolIndexOf(ord.symbol)
                    val baseAsset = if (idx >= 0) SovereignConfig.ASSET_DISPLAY_NAMES[idx] else ord.symbol.removeSuffix("/USDT")
                    if (idx >= 0) {
                        if (ord.side == OrderSide.BUY) seenBuyMask = seenBuyMask or (1 shl idx)
                        else seenSellMask = seenSellMask or (1 shl idx)
                    }
                    outQ.add(
                        RestingQuoteUiSnapshot(
                            symbol = ord.symbol,
                            baseAsset = baseAsset,
                            side = ord.side.name,
                            price = ord.orderPrice,
                            amount = ord.amount,
                            notionalUsdt = ord.orderPrice * ord.amount,
                            qAhead = ord.qAhead,
                            fillProbability = ord.fillProbability,
                            state = ord.state.name,
                            reason = ord.reason,
                            source = "MAKER_EXECUTOR",
                        )
                    )
                }
                if (slot.useNative) {
                    for (i in 0 until N) {
                        val sym = SovereignConfig.TRADING_PAIRS[i]
                        val bidPx = slot.shadowBid[i]
                        if (bidPx > 0.0 && (seenBuyMask and (1 shl i)) == 0) {
                            val amt = slot.shadowQty[i]
                            outQ.add(
                                RestingQuoteUiSnapshot(
                                    symbol = sym,
                                    baseAsset = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                                    side = OrderSide.BUY.name,
                                    price = bidPx,
                                    amount = amt,
                                    notionalUsdt = bidPx * amt,
                                    state = NativeKernelBridge.orderStateName(NativeKernelBridge.ORDER_OPEN),
                                    reason = "C++_MATRIX_BID",
                                    source = "C++_MATRIX",
                                )
                            )
                        }
                        val askPx = slot.shadowAsk[i]
                        val invQty = slot.shadowInv[i]
                        if (askPx > 0.0 && (seenSellMask and (1 shl i)) == 0 && invQty > 0.0) {
                            outQ.add(
                                RestingQuoteUiSnapshot(
                                    symbol = sym,
                                    baseAsset = SovereignConfig.ASSET_DISPLAY_NAMES[i],
                                    side = OrderSide.SELL.name,
                                    price = askPx,
                                    amount = invQty,
                                    notionalUsdt = askPx * invQty,
                                    state = NativeKernelBridge.orderStateName(NativeKernelBridge.ORDER_OPEN),
                                    reason = "C++_MATRIX_ASK",
                                    source = "C++_MATRIX",
                                )
                            )
                        }
                    }
                }
                quotesList = outQ
            } finally {
                activeImmSlot.compareAndSet(slot, null)
            }
            val current = _dataStateFlow.value
            _dataStateFlow.value = current.copy(
                connected = isConnected,
                activeSlotCount = max(activeSlots, quotesList.count { it.side == "BUY" }),
                positions = posList,
                restingQuotes = quotesList,
            )
        } finally {
            immediateUiInFlight.set(false)
        }
    }

    private fun emitImmediateQuotesAndPositions(nowMs: Long) {
        if (!connectNetwork) {
            val posUiList = buildPositionUiList(nowMs)
            val quotesList = buildRestingQuoteUiList(hasFullNative = false)
            val current = _dataStateFlow.value
            _dataStateFlow.value = current.copy(
                connected = mexcConnected || hotTickCount > 0L,
                activeSlotCount = max(makerExecutor.getActiveSlotSymbolsCount(), quotesList.count { it.side == "BUY" }),
                positions = posUiList,
                restingQuotes = quotesList,
            )
            return
        }
        snapshotDirty = true
        if (!immediateUiInFlight.compareAndSet(false, true)) return
        var dispatched = false
        try {
            val slot = claimFreeImmSlot()
            slot.nowMs = nowMs
            slot.connected = mexcConnected || hotTickCount > 0L
            slot.activeSlotsCount = makerExecutor.getActiveSlotSymbolsCount()
            slot.useNative = useNativeVerticalPrimary
            var pCnt = 0
            for (p in makerExecutor.getPositionsCollection()) {
                if (pCnt < slot.positionsBuf.size) slot.positionsBuf[pCnt++] = p
            }
            slot.positionsCount = pCnt
            var oCnt = 0
            for (i in 0 until N) {
                val sym = SovereignConfig.TRADING_PAIRS[i]
                makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.BUY)?.let {
                    if (oCnt < slot.ordersBuf.size) slot.ordersBuf[oCnt++] = it
                }
                makerExecutor.getActiveOrderForSymbolSide(sym, OrderSide.SELL)?.let {
                    if (oCnt < slot.ordersBuf.size) slot.ordersBuf[oCnt++] = it
                }
            }
            slot.ordersCount = oCnt
            System.arraycopy(latestMidPrices, 0, slot.midBuf, 0, N)
            System.arraycopy(shadowLastBidPx, 0, slot.shadowBid, 0, N)
            System.arraycopy(shadowLastAskPx, 0, slot.shadowAsk, 0, N)
            System.arraycopy(shadowLastQty, 0, slot.shadowQty, 0, N)
            System.arraycopy(shadowLastInvQty, 0, slot.shadowInv, 0, N)
            pendingImmSlot.set(slot)
            uiProjectionExecutor.execute(immediateUiRunnable)
            dispatched = true
        } finally {
            if (!dispatched) immediateUiInFlight.set(false)
        }
    }

    private fun formatRejectReasonFromStaged(slot: SnapshotStageSlot, idx: Int): String? {
        val code = slot.rejectCode[idx]
        if (code == REJECT_NONE) return null
        if (code == REJECT_QUEUE_GATE || code == REJECT_KELLY_SIZING) {
            return slot.rejectReason[idx] ?: if (code == REJECT_QUEUE_GATE) "QUEUE_GATE_REJECTED" else "KELLY_REJECT"
        }
        val v1 = slot.rejectVal1[idx]
        val v2 = slot.rejectVal2[idx]
        val qv1 = (v1 * 100.0).roundToLong()
        val qv2 = (v2 * 100.0).roundToLong()
        if (slot.cachedFmtCode[idx] == code && slot.cachedFmtV1[idx] == qv1 && slot.cachedFmtV2[idx] == qv2) {
            return slot.cachedFormattedReject[idx]
        }
        val formatted = when (code) {
            REJECT_OPERATOR_HALT -> "OPERATOR_HALT"
            REJECT_CIRCUIT_BREAKER -> "CIRCUIT_BREAKER"
            REJECT_GENESIS_WARMUP -> "GENESIS_WARMUP (${v1.toInt()}s)"
            REJECT_GLOBAL_STOP_SHIELD -> "GLOBAL_STOP_SHIELD"
            REJECT_SUPERVISOR_TOXIC -> "SUPERVISOR_TOXIC_GATE"
            REJECT_COOLDOWN -> "POST_EXIT_OR_CANCEL_COOLDOWN"
            REJECT_SPREAD_TIGHT -> String.format(Locale.US, "SPREAD_TOO_TIGHT (%.2fbps < %.2fbps)", v1, v2)
            REJECT_PAIR_QUARANTINED -> "PAIR_QUARANTINED"
            REJECT_SECTOR_FILTER -> "SECTOR_RANK_FILTER"
            REJECT_TOXIC_VETO -> "TOXIC_VETO"
            REJECT_BTC_SHIELD -> "BTC_SHIELD"
            REJECT_FLOW_CONTRADICTION -> "FLOW_CONTRADICTION"
            REJECT_DIRECTION_ALIGN -> "DIRECTION_NOT_ALIGNED"
            REJECT_SCORE_LOW -> String.format(Locale.US, "SCORE %.2f < %.2f", v1, v2)
            REJECT_CORR_BLOCK -> String.format(Locale.US, "CORR_BLOCK %.2f > 0.88", v1)
            REJECT_TOPUP_NOT_NEEDED -> "TOPUP_NOT_NEEDED"
            REJECT_ESCROW_GUARD -> "ESCROW_INSUFFICIENT"
            REJECT_FAIR_VALUE_EDGE -> "FAIR_VALUE_EDGE_LOW"
            REJECT_LEAD_NOT_POSITIVE -> if (v1 < v2) {
                String.format(Locale.US, "LEAD_NOT_POSITIVE (%.2fbps < %.2fbps)", v1, v2)
            } else {
                String.format(Locale.US, "LEAD_SYNCING (%.2fbps / %.2fbps)", v1, v2)
            }
            REJECT_MAX_SLOTS_REACHED -> "MAX_SLOTS_REACHED"
            REJECT_MIN_NOTIONAL -> "MIN_NOTIONAL_GUARD"
            REJECT_BUY_TTL_EXPIRED -> "BUY_TTL_EXPIRED"
            REJECT_UPWARD_RUNAWAY -> "UPWARD_RUNAWAY"
            REJECT_WIFI_SHIELD -> "WIFI_PROACTIVE_SHIELD"
            REJECT_NEGATIVE_ALPHA_OR_TOXIC -> "NEGATIVE_ALPHA_OR_TOXIC"
            else -> slot.rejectReason[idx]
        }
        slot.cachedFmtCode[idx] = code
        slot.cachedFmtV1[idx] = qv1
        slot.cachedFmtV2[idx] = qv2
        slot.cachedFormattedReject[idx] = formatted
        return formatted
    }

    private fun getGenesisWarmupRemainingSec(nowMs: Long): Int {
        if (hotTickCount >= SovereignConfig.GENESIS_WARMUP_TICKS) return 0
        val elapsed = max(0L, nowMs - startedAtMs)
        val remMs = SovereignConfig.GENESIS_WARMUP_MS - elapsed
        return if (remMs > 0L) ((remMs + 999L) / 1_000L).toInt() else 0
    }
}
