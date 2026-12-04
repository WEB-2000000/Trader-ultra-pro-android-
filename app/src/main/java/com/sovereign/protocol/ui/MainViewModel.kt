package com.sovereign.protocol.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.sovereign.protocol.config.DataState
import com.sovereign.protocol.engine.ApiCredentialsConfig
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.engine.SovereignEngineService
import kotlinx.coroutines.flow.StateFlow

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val engineService = SovereignEngineService(
        rootDir = application.filesDir,
        connectNetwork = true,
        appContext = application.applicationContext,
    )

    val snapshotFlow: StateFlow<EngineSnapshot> = engineService.snapshotFlow
    val dataStateFlow: StateFlow<DataState> = engineService.dataStateFlow

    init {
        engineService.startEngine()
    }

    fun getCurrentApiConfig(): ApiCredentialsConfig = engineService.getCurrentApiConfig()

    fun setHalted(halt: Boolean) = engineService.setHalted(halt)

    fun setForceTradeMode(enabled: Boolean) = engineService.setForceTradeMode(enabled)

    fun setShadowModeEnabled(enabled: Boolean) = engineService.setShadowModeEnabled(enabled)

    fun recalibrateBrain() = engineService.recalibrateBrain()

    fun clearAllQuarantines() = engineService.clearAllQuarantines()

    fun resetCapital() = engineService.resetCapital()

    fun resetCircuitBreaker() = engineService.resetCircuitBreaker()

    fun emergencyFlatten() = engineService.emergencyFlatten()

    fun applyApiCredentials(config: ApiCredentialsConfig) = engineService.applyApiCredentials(config)

    fun retryRootOptimization() = engineService.retryRootOptimization()

    override fun onCleared() {
        super.onCleared()
        engineService.shutdownEngine()
    }
}
