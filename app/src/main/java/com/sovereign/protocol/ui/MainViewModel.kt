package com.sovereign.protocol.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.sovereign.protocol.engine.ApiCredentialsConfig
import com.sovereign.protocol.engine.EngineSnapshot
import com.sovereign.protocol.engine.FastBrainActor
import com.sovereign.protocol.storage.SovereignStateStore
import kotlinx.coroutines.flow.StateFlow

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val stateStore = SovereignStateStore(application.filesDir)
    private val actor = FastBrainActor(
        rootDir = application.filesDir,
        connectNetwork = true,
    )

    val snapshotFlow: StateFlow<EngineSnapshot> = actor.snapshotFlow

    init {
        actor.start()
    }

    fun getCurrentApiConfig(): ApiCredentialsConfig = stateStore.loadApiConfig()

    fun setHalted(halt: Boolean) = actor.setHalted(halt)

    fun setForceTradeMode(enabled: Boolean) = actor.setForceTradeMode(enabled)

    fun recalibrateBrain() = actor.recalibrateBrain()

    fun clearAllQuarantines() = actor.clearAllQuarantines()

    fun resetCapital() = actor.resetCapital()

    fun resetCircuitBreaker() = actor.resetCircuitBreaker()

    fun emergencyFlatten() = actor.emergencyFlatten()

    fun applyApiCredentials(config: ApiCredentialsConfig) = actor.applyApiCredentials(config)

    override fun onCleared() {
        super.onCleared()
        actor.shutdown()
    }
}
