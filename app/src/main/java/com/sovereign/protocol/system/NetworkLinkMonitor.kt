package com.sovereign.protocol.system

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

@Immutable
data class LinkHealthState(
    val hasTelemetrySample: Boolean = false,
    val wifiConnected: Boolean = false,
    val rssiDbm: Int = 0,
    val linkSpeedMbps: Int = 0,
    val frequencyMhz: Int = 0,
    val is5Ghz: Boolean = false,
    val rxDropDelta: Long = 0L,
    val txDropDelta: Long = 0L,
    val rxErrorDelta: Long = 0L,
    val txErrorDelta: Long = 0L,
    val maxTempC: Double = 0.0,
    val proactiveShieldActive: Boolean = false,
    val shieldReason: String? = null,
    val sampledAtMs: Long = 0L,
)

data class NetDevCounters(
    val rxErrors: Long,
    val rxDrops: Long,
    val txErrors: Long,
    val txDrops: Long,
)

data class WifiLinkSample(
    val connected: Boolean,
    val rssiDbm: Int,
    val linkSpeedMbps: Int,
    val frequencyMhz: Int,
)

/**
 * Proactive Wi-Fi Link & SoC Thermal Monitor (zero `su` spawns).
 *
 * Polls every 1000 ms on a background `Dispatchers.IO` coroutine:
 * - Queries Wi-Fi RSSI, link speed, and 5 GHz band (>= 4900 MHz)
 * - Parses `/proc/net/dev` for `wlan0` RX/TX packet drop/error deltas
 * - Reads `/sys/class/thermal/thermal_zoneN/temp` max SoC temperature, falling back cleanly
 *   when SELinux blocks sysfs (using optional cached root thermal or standard `BatteryManager`).
 * - Triggers `proactiveShieldActive = true` when RSSI < -74 dBm, RX drop delta > 0,
 *   or link falls back off 5 GHz, BEFORE WebSocket jitter spikes.
 * - Registers a `ConnectivityManager.NetworkCallback` to invoke `onWifiReconnect()` ONLY on
 *   Wi-Fi reconnect events so `RootSystemOptimizer` can re-apply `iw dev wlan0 set power_save off`.
 */
class NetworkLinkMonitor(
    private val appContext: Context? = null,
    private val onWifiReconnect: (() -> Unit)? = null,
    private val onHealthUpdated: ((LinkHealthState) -> Unit)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
    private val pollIntervalMs: Long = 1_000L,
    private val wifiSampler: (() -> WifiLinkSample?)? = null,
    private val procNetDevReader: () -> String? = { readTextFileSafe(File("/proc/net/dev")) },
    private val thermalReader: () -> Double = { readMaxThermalCelsiusDefault() },
    private val fallbackThermalReader: (() -> Double)? = null,
) {
    @Volatile
    var linkHealthState: LinkHealthState = LinkHealthState()
        private set

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var pollJob: Job? = null
    private val closed = AtomicBoolean(false)

    private var prevNetDev: NetDevCounters? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var callbackWifiInfo: WifiInfo? = null
    @Volatile private var lastActiveWifiNetId: Long? = null
    @Volatile private var wifiWasLostOrNeverSeen: Boolean = false

    fun start() {
        if (closed.get()) return
        if (pollJob?.isActive == true) return
        registerNetworkCallbackIfNeeded()
        pollJob = scope.launch {
            while (isActive && !closed.get()) {
                sampleOnce()
                delay(pollIntervalMs)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        unregisterNetworkCallbackIfNeeded()
    }

    fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        stop()
        scope.cancel()
    }

    internal fun sampleOnce(): LinkHealthState {
        val nowMs = nowMsFn()
        val wifiSample = (wifiSampler ?: { sampleWifiFromSystem() }).invoke()
        val netDevText = runCatching { procNetDevReader() }.getOrNull()
        val currCounters = netDevText?.let { parseProcNetDevInterface(it, "wlan0") }
        val prev = prevNetDev
        val rxDropDelta = if (currCounters != null && prev != null) {
            max(0L, currCounters.rxDrops - prev.rxDrops)
        } else 0L
        val txDropDelta = if (currCounters != null && prev != null) {
            max(0L, currCounters.txDrops - prev.txDrops)
        } else 0L
        val rxErrDelta = if (currCounters != null && prev != null) {
            max(0L, currCounters.rxErrors - prev.rxErrors)
        } else 0L
        val txErrDelta = if (currCounters != null && prev != null) {
            max(0L, currCounters.txErrors - prev.txErrors)
        } else 0L
        if (currCounters != null) {
            prevNetDev = currCounters
        }
        val sysfsTempC = runCatching { thermalReader() }.getOrDefault(0.0)
        val rootOrExtraTempC = if (sysfsTempC > 0.0) {
            sysfsTempC
        } else {
            runCatching { fallbackThermalReader?.invoke() ?: 0.0 }.getOrDefault(0.0)
        }
        val maxTempC = if (rootOrExtraTempC > 0.0) {
            rootOrExtraTempC
        } else {
            readBatteryTempCelsiusFallback()
        }

        val evaluated = evaluateLinkHealth(
            wifiSample = wifiSample,
            rxDropDelta = rxDropDelta,
            txDropDelta = txDropDelta,
            rxErrorDelta = rxErrDelta,
            txErrorDelta = txErrDelta,
            maxTempC = maxTempC,
            sampledAtMs = nowMs,
        )
        linkHealthState = evaluated
        onHealthUpdated?.invoke(evaluated)
        return evaluated
    }

    private fun sampleWifiFromSystem(): WifiLinkSample? {
        val ctx = appContext?.applicationContext ?: return null
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val activeNet = cm?.activeNetwork
            val caps = if (activeNet != null) cm.getNetworkCapabilities(activeNet) else null
            val wifiCapActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val info: WifiInfo? = callbackWifiInfo ?: run {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (caps?.transportInfo as? WifiInfo) ?: @Suppress("DEPRECATION") wm?.connectionInfo
                } else {
                    @Suppress("DEPRECATION") wm?.connectionInfo
                }
            }
            val rssi = info?.rssi ?: -127
            val speed = info?.linkSpeed ?: 0
            val freq = info?.frequency ?: 0
            val connected = wifiCapActive || (info != null && info.networkId != -1 && rssi > -120)
            WifiLinkSample(
                connected = connected,
                rssiDbm = rssi,
                linkSpeedMbps = speed,
                frequencyMhz = freq,
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun readBatteryTempCelsiusFallback(): Double {
        val ctx = appContext?.applicationContext ?: return 0.0
        return try {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 0.0
            val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (tenths == Int.MIN_VALUE || tenths <= 0) return 0.0
            val c = tenths / 10.0
            if (c in 5.0..120.0) c else 0.0
        } catch (_: Throwable) {
            0.0
        }
    }

    private fun registerNetworkCallbackIfNeeded() {
        val ctx = appContext?.applicationContext ?: return
        if (registeredCallback != null) return
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val netId = network.networkHandle
                    val prevId = lastActiveWifiNetId
                    val isReconnect = wifiWasLostOrNeverSeen || (prevId != null && prevId != netId)
                    lastActiveWifiNetId = netId
                    wifiWasLostOrNeverSeen = false
                    if (isReconnect) {
                        onWifiReconnect?.invoke()
                    }
                }

                override fun onLost(network: Network) {
                    wifiWasLostOrNeverSeen = true
                    callbackWifiInfo = null
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val info = networkCapabilities.transportInfo as? WifiInfo
                        if (info != null) {
                            callbackWifiInfo = info
                        }
                    }
                }
            }
            cm.registerNetworkCallback(req, cb)
            registeredCallback = cb
        }
    }

    private fun unregisterNetworkCallbackIfNeeded() {
        val ctx = appContext?.applicationContext ?: return
        val cb = registeredCallback ?: return
        registeredCallback = null
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        }
    }

    companion object {
        const val MIN_5GHZ_FREQ_MHZ = 4900
        const val MIN_HEALTHY_RSSI_DBM = -74

        fun evaluateLinkHealth(
            wifiSample: WifiLinkSample?,
            rxDropDelta: Long,
            txDropDelta: Long,
            rxErrorDelta: Long,
            txErrorDelta: Long,
            maxTempC: Double,
            sampledAtMs: Long,
        ): LinkHealthState {
            if (wifiSample == null) {
                return LinkHealthState(
                    hasTelemetrySample = false,
                    wifiConnected = false,
                    rxDropDelta = rxDropDelta,
                    txDropDelta = txDropDelta,
                    rxErrorDelta = rxErrorDelta,
                    txErrorDelta = txErrorDelta,
                    maxTempC = maxTempC,
                    proactiveShieldActive = false,
                    shieldReason = null,
                    sampledAtMs = sampledAtMs,
                )
            }

            val is5Ghz = wifiSample.frequencyMhz >= MIN_5GHZ_FREQ_MHZ
            val reason = when {
                !wifiSample.connected -> "WIFI_DISCONNECTED"
                !is5Ghz -> "WIFI_2_4GHZ_BAND"
                wifiSample.rssiDbm < MIN_HEALTHY_RSSI_DBM -> "WIFI_RSSI_LOW"
                rxDropDelta > 0L -> "WIFI_RX_DROPS"
                else -> null
            }
            return LinkHealthState(
                hasTelemetrySample = true,
                wifiConnected = wifiSample.connected,
                rssiDbm = wifiSample.rssiDbm,
                linkSpeedMbps = wifiSample.linkSpeedMbps,
                frequencyMhz = wifiSample.frequencyMhz,
                is5Ghz = is5Ghz,
                rxDropDelta = rxDropDelta,
                txDropDelta = txDropDelta,
                rxErrorDelta = rxErrorDelta,
                txErrorDelta = txErrorDelta,
                maxTempC = maxTempC,
                proactiveShieldActive = reason != null,
                shieldReason = reason,
                sampledAtMs = sampledAtMs,
            )
        }

        fun parseProcNetDevInterface(content: String, iface: String = "wlan0"): NetDevCounters? {
            val targetPrefix = "$iface:"
            for (rawLine in content.lineSequence()) {
                val trimmed = rawLine.trim()
                if (!trimmed.startsWith(targetPrefix)) continue
                val afterColon = trimmed.substring(targetPrefix.length).trim()
                val cols = afterColon.split(Regex("\\s+"))
                // /proc/net/dev columns after ':':
                // 0:rx_bytes 1:rx_packets 2:rx_errs 3:rx_drop 4:rx_fifo 5:rx_frame 6:rx_compressed 7:rx_multicast
                // 8:tx_bytes 9:tx_packets 10:tx_errs 11:tx_drop ...
                if (cols.size < 12) return null
                val rxErrs = cols[2].toLongOrNull() ?: 0L
                val rxDrops = cols[3].toLongOrNull() ?: 0L
                val txErrs = cols[10].toLongOrNull() ?: 0L
                val txDrops = cols[11].toLongOrNull() ?: 0L
                return NetDevCounters(
                    rxErrors = rxErrs,
                    rxDrops = rxDrops,
                    txErrors = txErrs,
                    txDrops = txDrops,
                )
            }
            return null
        }

        fun parseThermalTempCelsius(rawContent: String): Double? {
            val raw = rawContent.trim().toDoubleOrNull() ?: return null
            if (!raw.isFinite()) return null
            val celsius = if (abs(raw) >= 200.0) raw / 1000.0 else raw
            return if (celsius in -30.0..150.0) celsius else null
        }

        fun readMaxThermalCelsiusDefault(): Double {
            val dir = File("/sys/class/thermal")
            if (!dir.isDirectory) return 0.0
            val zones = dir.listFiles { f -> f.isDirectory && f.name.startsWith("thermal_zone") } ?: return 0.0
            var maxTemp = 0.0
            for (zone in zones) {
                val tempText = readTextFileSafe(File(zone, "temp")) ?: continue
                val c = parseThermalTempCelsius(tempText) ?: continue
                if (c > maxTemp) maxTemp = c
            }
            return maxTemp
        }

        private fun readTextFileSafe(file: File): String? = try {
            if (file.canRead()) file.readText() else null
        } catch (_: Throwable) {
            null
        }
    }
}
