package com.sovereign.protocol.engine

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import com.sovereign.protocol.config.DataState
import com.sovereign.protocol.config.SovereignConfig
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import kotlin.math.abs

/**
 * Sovereign Protocol — Engine Orchestrator & Shadow Comparison Service.
 *
 * Bridges the verified single-writer Kotlin Hot Actor (Primary Engine) with the
 * C++20 / ARM64 NEON Unified Monolithic Kernel (Shadow Mode), enforcing:
 * - Constitutional Invariant 1: 100% Halal Spot Only (1x)
 * - Constitutional Invariant 2: 0% LIMIT_MAKER / CB-only COLLAR_IOC
 * - Constitutional Invariant 4: 4-Bucket Balance Conservation (< $0.001) & Slot Gate ($11.40)
 * - Paper Trading ($10.00) ON by default.
 */
class SovereignEngineService(
    rootDir: File? = null,
    connectNetwork: Boolean = true,
    appContext: Context? = null,
) : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): SovereignEngineService = this@SovereignEngineService
    }

    private val binder = LocalBinder()

    val actor: FastBrainActor by lazy {
        FastBrainActor(
            rootDir = rootDir ?: runCatching { filesDir }.getOrNull(),
            connectNetwork = connectNetwork,
            appContext = appContext ?: runCatching { applicationContext }.getOrNull(),
        )
    }

    val snapshotFlow: StateFlow<EngineSnapshot>
        get() = actor.snapshotFlow

    val dataStateFlow: StateFlow<DataState>
        get() = actor.dataStateFlow

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        actor.shutdown()
        super.onDestroy()
    }

    fun startEngine() = actor.start()

    fun stopEngine() = actor.stop()

    fun shutdownEngine() = actor.shutdown()

    fun getCurrentApiConfig(): ApiCredentialsConfig = actor.getCurrentApiConfig()

    fun setHalted(halt: Boolean) = actor.setHalted(halt)

    fun setForceTradeMode(enabled: Boolean) = actor.setForceTradeMode(enabled)

    fun setShadowModeEnabled(enabled: Boolean) = actor.setShadowModeEnabled(enabled)

    fun recalibrateBrain() = actor.recalibrateBrain()

    fun clearAllQuarantines() = actor.clearAllQuarantines()

    fun resetCapital(capitalUsdt: Double = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT) =
        actor.resetCapital(capitalUsdt)

    fun resetCircuitBreaker() = actor.resetCircuitBreaker()

    fun emergencyFlatten() = actor.emergencyFlatten()

    fun applyApiCredentials(config: ApiCredentialsConfig) = actor.applyApiCredentials(config)

    fun retryRootOptimization() = actor.retryRootOptimization()

    companion object {
        const val TWO_SLOT_EQUITY_THRESHOLD_USDT = 11.40

        fun computeMaxSlots(equityUsdt: Double): Int =
            if (equityUsdt >= TWO_SLOT_EQUITY_THRESHOLD_USDT) 2 else 1

        fun computeFourBucketDelta(
            freeUsdt: Double,
            lockedUsdt: Double,
            assetValueUsdt: Double,
            initialCapitalUsdt: Double,
            realizedPnlUsdt: Double,
            unrealizedPnlUsdt: Double,
        ): Double {
            val assets = freeUsdt + lockedUsdt + assetValueUsdt
            val equityLedger = initialCapitalUsdt + realizedPnlUsdt + unrealizedPnlUsdt
            return abs(assets - equityLedger)
        }
    }
}
