package com.sovereign.protocol.engine

import androidx.compose.runtime.Immutable
import com.sovereign.protocol.ai.BayesianBrainDiagnostics
import com.sovereign.protocol.ai.SupervisorSource
import com.sovereign.protocol.config.EntryGateRegime
import com.sovereign.protocol.config.HardwareTelemetryState
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.config.SovereignGateTelemetry
import com.sovereign.protocol.core.ExecutionLogUiEntry
import com.sovereign.protocol.core.StageProfiler
import com.sovereign.protocol.core.StageStatsSnapshot
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.quant.MacroRegimeState
import com.sovereign.protocol.quant.SupervisorRegime
import com.sovereign.protocol.risk.ReadinessStatusSnapshot

@Immutable
data class ApiCredentialsConfig(
    val apiKey: String = "",
    val apiSecret: String = "",
    val paperTrading: Boolean = true,
) {
    val hasCredentials: Boolean
        get() = apiKey.isNotBlank() && apiSecret.isNotBlank()
}

enum class SymbolEngineStatus { WARMUP, ACTIVE, STALE_HALT, BLACKLISTED, HALTED }

enum class SymbolStrategyLabel { WARMUP, HOLD, MAKER_BID, IN_POSITION, STALE_HALT, HALTED }

@Immutable
data class RestingOrderUiSnapshot(
    val side: String,
    val price: Double,
    val amount: Double,
    val filled: Double,
    val qAhead: Double,
    val expectedFillTimeMs: Double,
    val fillProbability: Double,
    val reason: String,
    val state: String,
    val orderNonce: Long = 0L,
    val stateTickId: Long = 0L,
)

@Immutable
data class PositionUiSnapshot(
    val symbol: String,
    val baseAsset: String,
    val quantity: Double,
    val avgEntryPrice: Double,
    val currentPrice: Double,
    val marketValueUsdt: Double,
    val unrealizedPnlUsdt: Double,
    val unrealizedPnlPct: Double,
    val exitStageLabel: String,
    val breakevenLocked: Boolean,
    val waveHighProfitFloorPct: Double?,
    val holdDurationSec: Long,
)

@Immutable
data class SymbolMicrostructureSnapshot(
    val index: Int,
    val symbol: String,
    val assetName: String,
    val status: SymbolEngineStatus,
    val staleReason: String? = null,
    val midPrice: Double? = null,
    val microPrice: Double? = null,
    val fairExitPrice: Double? = null,
    val bestBid: Double? = null,
    val bestAsk: Double? = null,
    val spreadBps: Double? = null,
    val bookAgeMs: Long = 0L,
    val ofiEma: Double? = null,
    val spoofScore: Double? = null,
    val spoofBlocked: Boolean = false,
    val hawkesBuyIntensity: Double? = null,
    val hawkesSellIntensity: Double? = null,
    val hawkesHRatio: Double? = null,
    val hawkesTotalIntensity: Double? = null,
    val kalmanFairPrice: Double? = null,
    val kalmanVelocity: Double? = null,
    val kalmanVelocityZ: Double? = null,
    val binanceMicroPrice: Double? = null,
    val leadDeltaBps: Double? = null,
    val basisBps: Double = 0.0,
    val atr1m: Double? = null,
    val rhoSigma: Double = 1.0,
    val regimeScore: Double = 0.0,
    val ofiGate: Double = 0.164,
    val hawkesGate: Double = 0.195,
    val adverseCancelBps: Double = 3.5,
    val quoteTtlMs: Long = 3_600L,
    val hBuy: Double = 0.0,
    val hBuyCancelGate: Double = 0.42,
    val macroRegime: MacroRegimeState = MacroRegimeState.NEUTRAL_HOLD,
    val trendElasticity: Double = 0.65,
    val bbWidth: Double? = null,
    val squeezeIntensity: Double = 0.0,
    val squeezeActive: Boolean = false,
    val sectorScore: Double = 0.0,
    val netFlow: Double = 0.0,
    val sectorRank: Int? = null,
    val quarantined: Boolean = false,
    val quarantineRemainingSec: Int = 0,
    val decayedAdversePct: Double = 40.0,
    val continuumScore: Double = 0.0,
    val continuumThreshold: Double = 0.26,
    val strategy: SymbolStrategyLabel = SymbolStrategyLabel.WARMUP,
    val rules: SymbolRules = SymbolRules.defaultForIndex(0),
    val hasPosition: Boolean = false,
    val exitStageLabel: String? = null,
    val waveCapturePct: Double = 0.0,
    val escalatorLockPct: Double? = null,
    val lastRejectReason: String? = null,
    val restingOrder: RestingOrderUiSnapshot? = null,
    val dynamicMinSpreadBps: Double = 1.50,
    val effectiveLeadFloorBps: Double = -3.50,
    val clampedKellyNotional: Double = 0.0,
    val flowEntropy: Double = 1.0,
    val entryGateRegime: EntryGateRegime = EntryGateRegime.RANGING,
)

@Immutable
data class ProfitLockUiSnapshot(
    val initialCapitalUsdt: Double = 10.0,
    val realizedEquityHwmUsdt: Double = 10.0,
    val lockedProfitFloorUsdt: Double = 9.70,
    val consecutiveLossStreak: Int = 0,
    val lockCushionUsdt: Double = 0.30,
    val cbCushionUsdt: Double = 0.30,
    val activeCushionUsdt: Double = 0.30,
    val normalizedLockRatio: Double = 1.0,
    val tauLock: Double = 0.964,
    val streakDamping: Double = 1.0,
    val velocityMultiplier: Double = 1.0,
    val riskThrottleFactor: Double = 0.964,
    val nextProfitLockTargetUsdt: Double = 10.50,
    val nextProfitLockValueUsdt: Double = 10.175,
)

@Immutable
data class FeedHealthUiSnapshot(
    val mexcConnected: Boolean = false,
    val binanceConnected: Boolean = false,
    val binanceAvailable: Boolean = false,
    val mexcMessages: Long = 0L,
    val binanceMessages: Long = 0L,
    val staleSymbolsCount: Int = 0,
    val crossedShieldCount: Int = 0,
    val ewmaFeedJitterMs: Double = 0.0,
    val serverTimeOffsetMs: Long = 0L,
    val liveRateQueueDepth: Int = 0,
    val staleFeedTicksDropped: Long = 0L,
    val restFallbackCount: Long = 0L,
    val isRestFallbackActive: Boolean = false,
)

@Immutable
data class EngineKpiSnapshot(
    val totalEquityUsdt: Double = 10.0,
    val freeUsdt: Double = 10.0,
    val lockedOrderUsdt: Double = 0.0,
    val openCryptoExposureUsdt: Double = 0.0,
    val restingOrdersValueUsdt: Double = 0.0,
    val peakEquityUsdt: Double = 10.0,
    val netPnlUsdt: Double = 0.0,
    val netPnlPct: Double = 0.0,
    val realizedPnlUsdt: Double = 0.0,
    val unrealizedPnlUsdt: Double = 0.0,
    val drawdownPct: Double = 0.0,
    val circuitBreakerTriggered: Boolean = false,
    val openPositionsCount: Int = 0,
    val balanceConservationErrorUsdt: Double = 0.0,
    val accountingInvariantOk: Boolean = true,
)

@Immutable
data class ExecutionStatsSnapshot(
    val totalOrdersPlaced: Int = 0,
    val totalFilledOrders: Int = 0,
    val totalAdverseCancels: Int = 0,
    val totalStaleCancels: Int = 0,
    val totalBenignRequotes: Int = 0,
    val fillRatePct: Double = 0.0,
    val adverseCancelRatePct: Double = 0.0,
    val cancelToFillRatio: Double = 0.0,
    val avgSlippageBps: Double = 0.0,
    val activeSlotCount: Int = 0,
    val maxSlots: Int = 1,
)

@Immutable
data class ShadowSymbolTelemetry(
    val symbolIndex: Int = 0,
    val regimeCode: Int = 0,
    val lastActionCode: Int = 0,
    val resyncRequired: Boolean = false,
    val trendingDefense: Boolean = false,
    val kfXBps: Double = 0.0,
    val pWhale: Double = 0.0,
    val vpin: Double = 0.0,
    val pHatTox: Double = 0.0,
    val cGraph: Double = 0.0,
    val sT: Double = 0.0,
    val tExitS: Double = 10.0,
    val execBidPx: Double = 0.0,
    val execAskPx: Double = 0.0,
    val invQty: Double = 0.0,
    val parityDiffBps: Double = 0.0,
    val dynamicMinSpreadBps: Double = 0.0,
    val effectiveLeadFloorBps: Double = 0.0,
    val clampedKellyNotional: Double = 0.0,
    val phiOu: Double = 0.72,
    val activeBidPx: Double = 0.0,
    val activeAskPx: Double = 0.0,
    val bidOrderState: Int = 0,
    val askOrderState: Int = 0,
    val bidOrderNonce: Long = 0L,
    val askOrderNonce: Long = 0L,
)

@Immutable
data class ShadowKernelUiSnapshot(
    val nativeLoaded: Boolean = false,
    val shadowEnabled: Boolean = true,
    val regimeCode: Int = 0,
    val regimeLabel: String = "BENIGN",
    val hotMeanUs: Double = 0.0,
    val hotP99Us: Double = 0.0,
    val hotP99Ns: Long = 0L,
    val snapshotUs: Double = 0.0,
    val equityUsdt: Double = 10.0,
    val conservationDeltaUsd: Double = 0.0,
    val totalTicks: Long = 0L,
    val ordersPlaced: Long = 0L,
    val ordersFilled: Long = 0L,
    val adverseCancels: Long = 0L,
    val staleCancels: Long = 0L,
    val fillRatePct: Double = 0.0,
    val adverseCancelRatePct: Double = 0.0,
    val cancelToFillRatio: Double = 0.0,
    val rVgaUpdates: Long = 0L,
    val maxSlots: Int = 1,
    val circuitBreakerTriggered: Boolean = false,
    val maxVpin: Double = 0.0,
    val maxPTox: Double = 0.0,
    val parityAvgBps: Double = 0.0,
    val parityScorePct: Double = 100.0,
    val perSym: List<ShadowSymbolTelemetry> = emptyList(),
)

@Immutable
data class EngineSnapshot(
    val version: Int = 2,
    val connected: Boolean = false,
    val halted: Boolean = false,
    val forceTradeMode: Boolean = false,
    val paperTrading: Boolean = true,
    val hasApiCredentials: Boolean = false,
    val executionMode: String = "PAPER_MODE",
    val feedMode: String = "MEXC_STANDALONE",
    val genesisWarmup: Boolean = true,
    val genesisWarmupRemainingSec: Int = 15,
    val harvestModeActive: Boolean = false,
    val sessionRealizedPeakPnlUsdt: Double = 0.0,
    val sessionHwmDayUtc: String = "",
    val sessionTradesCount: Int = 0,
    val btcShieldBlocked: Boolean = false,
    val globalStopShieldActive: Boolean = false,
    val btcKalmanVelocityZ: Double = 0.0,
    val btcLeadDriftBps: Double? = null,
    val marketBreadth: Double = 0.0,
    val riskOffActive: Boolean = false,
    val supervisorRegime: SupervisorRegime = SupervisorRegime.RANGING,
    val supervisorSource: SupervisorSource = SupervisorSource.DETERMINISTIC_DEFAULT,
    val supervisorKellyScale: Double = 0.25,
    val supervisorAtrTrailMult: Double = 2.0,
    val supervisorRationale: String = "Deterministic microstructure baseline.",
    val nextSupervisorRunInSec: Int = 5,
    val brainPersisted: Boolean = false,
    val brainDiagnostics: BayesianBrainDiagnostics = BayesianBrainDiagnostics(),
    val profitLock: ProfitLockUiSnapshot = ProfitLockUiSnapshot(),
    val feedHealth: FeedHealthUiSnapshot = FeedHealthUiSnapshot(),
    val kpis: EngineKpiSnapshot = EngineKpiSnapshot(),
    val execStats: ExecutionStatsSnapshot = ExecutionStatsSnapshot(),
    val readiness: ReadinessStatusSnapshot = ReadinessStatusSnapshot(),
    val shadowKernel: ShadowKernelUiSnapshot = ShadowKernelUiSnapshot(),
    val gateTelemetry: SovereignGateTelemetry = SovereignGateTelemetry(),
    val hardwareTelemetry: HardwareTelemetryState = HardwareTelemetryState(),
    val waveWins: Int = 0,
    val waveLosses: Int = 0,
    val maxWaveCapturePct: Double = 0.0,
    val lastRotationTag: String? = null,
    val positions: List<PositionUiSnapshot> = emptyList(),
    val symbols: List<SymbolMicrostructureSnapshot> = emptyList(),
    val recentExecutions: List<ExecutionLogUiEntry> = emptyList(),
    val recentEvents: List<String> = emptyList(),
    val stageStats: List<StageStatsSnapshot> = emptyList(),
    val meanTickUs: Double = 0.0,
    val p99TickUs: Double = 0.0,
    val snapshotUs: Double = 0.0,
    val totalHotTicks: Long = 0L,
    val snapshotPublishedAtMs: Long = 0L,
) {
    companion object {
        fun initial(): EngineSnapshot {
            val defaultSymbols = List(SovereignConfig.PAIR_COUNT) { idx ->
                SymbolMicrostructureSnapshot(
                    index = idx,
                    symbol = SovereignConfig.TRADING_PAIRS[idx],
                    assetName = SovereignConfig.ASSET_DISPLAY_NAMES[idx],
                    status = SymbolEngineStatus.WARMUP,
                    strategy = SymbolStrategyLabel.WARMUP,
                    rules = SymbolRules.defaultForIndex(idx),
                )
            }
            val defaultStages = List(StageProfiler.STAGE_COUNT) { s ->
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
            return EngineSnapshot(
                symbols = defaultSymbols,
                stageStats = defaultStages,
            )
        }
    }
}
