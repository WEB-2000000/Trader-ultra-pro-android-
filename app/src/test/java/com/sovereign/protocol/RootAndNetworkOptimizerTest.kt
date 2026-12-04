package com.sovereign.protocol

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.engine.FastBrainActor
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.system.NetworkLinkMonitor
import com.sovereign.protocol.system.PersistentSuSession
import com.sovereign.protocol.system.RootSystemOptimizer
import com.sovereign.protocol.system.ShellCommandResult
import com.sovereign.protocol.system.WifiLinkSample
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RootAndNetworkOptimizerTest {

    private class FakePersistentSuSession(
        private val grantRoot: Boolean = true,
        private val fqSupported: Boolean = true,
    ) : PersistentSuSession {
        val executedCommands = CopyOnWriteArrayList<String>()
        val closedFlag = AtomicBoolean(false)
        private var openState = false

        override val isOpen: Boolean
            get() = openState && !closedFlag.get()

        override fun open(): Boolean {
            if (!grantRoot) return false
            openState = true
            return true
        }

        override fun execute(command: String, timeoutMs: Long): ShellCommandResult {
            if (!isOpen) return ShellCommandResult(-1, "", "Closed")
            // Guard against any command issuing bare `exit` inside the persistent shell
            if (Regex("(^|[;&|\\s])exit(\\s|\\$|$)").containsMatchIn(command)) {
                close()
                return ShellCommandResult(-1, "", "Root shell exited")
            }
            executedCommands.add(command)
            return when {
                command.contains("tcp_available_congestion_control") -> {
                    val out = if (fqSupported) {
                        "CC:cubic reno bbr\nQD:fq\nqdisc fq 0: root refcnt 2"
                    } else {
                        "CC:cubic reno bbr\nQD:pfifo_fast\nqdisc pfifo_fast 0: root refcnt 2"
                    }
                    ShellCommandResult(0, out)
                }
                command.contains("wifi_scan_always_enabled") && command.contains("SCAN:") -> {
                    ShellCommandResult(0, "SCAN:1\nTHROTTLE:true")
                }
                command.contains("PS_OK") -> {
                    ShellCommandResult(0, "PS_OK:1")
                }
                command.contains("CP_OK") -> {
                    ShellCommandResult(0, "CP_OK:1\nDZ_OK:1")
                }
                command.contains("/sys/class/thermal") -> {
                    ShellCommandResult(0, "49500\n42000")
                }
                command.contains("taskset -p") -> {
                    ShellCommandResult(0, "A76_OK:1\nA55_COUNT:7")
                }
                else -> ShellCommandResult(0, "")
            }
        }

        override fun close() {
            openState = false
            closedFlag.set(true)
        }
    }

    @Test
    fun safeTcpFlagsAndCongestionControlRespectFqQdiscInvariant() {
        val (bbrCc, bbrFq) = RootSystemOptimizer.selectCongestionControl(
            availableCcOutput = "cubic reno bbr",
            defaultQdiscOutput = "fq",
            wlanQdiscOutput = null,
        )
        assertEquals("bbr", bbrCc)
        assertTrue(bbrFq)

        val (fallbackCc, fallbackFq) = RootSystemOptimizer.selectCongestionControl(
            availableCcOutput = "cubic reno bbr",
            defaultQdiscOutput = "pfifo_fast",
            wlanQdiscOutput = "qdisc mq 0: root",
        )
        assertEquals("cubic", fallbackCc)
        assertFalse(fallbackFq)

        val sysctlCmd = RootSystemOptimizer.buildSafeTcpSysctlCommand("bbr")
        assertTrue(sysctlCmd.contains("tcp_slow_start_after_idle=0"))
        assertTrue(sysctlCmd.contains("tcp_autocorking=0"))
        assertTrue(sysctlCmd.contains("tcp_tw_reuse=1"))
        assertTrue(sysctlCmd.contains("tcp_timestamps=1"))
        assertFalse(sysctlCmd.contains("tcp_low_latency"))
        assertFalse(sysctlCmd.contains("tcp_fack"))
        assertFalse(sysctlCmd.contains("tcp_timestamps=0"))
    }

    @Test
    fun dimensity800uAffinityMasksTargetA76AndA55Separately() {
        val cmd = RootSystemOptimizer.buildAffinityCommand(pid = 4321, hotTid = 4350)
        assertTrue(cmd.contains("taskset -p c0 4350"))
        assertTrue(cmd.contains("renice -n -15 -p 4350"))
        assertTrue(cmd.contains("taskset -p 3f \"\$tid\""))
    }

    @Test
    fun persistentSuSessionCreatedOnceReappliesPowerSaveAndRestoresOnStop() {
        val sessionCount = AtomicInteger(0)
        val fakeSession = FakePersistentSuSession(grantRoot = true, fqSupported = true)
        val optimizer = RootSystemOptimizer(
            appContext = null,
            ioDispatcher = Dispatchers.Unconfined,
            sessionFactory = {
                sessionCount.incrementAndGet()
                fakeSession
            },
            pidProvider = { 1234 },
            packageNameProvider = { "com.sovereign.protocol" },
        )

        // Start with initialHotTid = 0 (mirrors async hot thread startup), then register hot TID
        optimizer.startOptimization(initialHotTid = 0)
        optimizer.onHotThreadRegistered(1299)
        optimizer.reapplyWifiPowerSaveOff()

        assertEquals(1, sessionCount.get())
        assertTrue(fakeSession.isOpen)
        assertTrue(optimizer.status.rootAvailable)
        assertTrue(optimizer.status.rootOptimized)
        assertTrue(optimizer.status.a76Pinned)
        assertEquals(1299, optimizer.status.hotTid)
        assertTrue(optimizer.status.powerSaveOff)
        assertEquals("bbr", optimizer.status.congestionControl)
        assertEquals(49.5, optimizer.status.socTempC, 1e-6)
        assertTrue(
            fakeSession.executedCommands.any { it.contains("iw dev wlan0 set power_save off") },
        )

        optimizer.stopAndRestore()
        assertFalse(optimizer.status.rootOptimized)
        assertTrue(fakeSession.closedFlag.get())
        assertTrue(
            fakeSession.executedCommands.any { it.contains("settings put global wifi_scan_always_enabled 1") },
        )
        assertTrue(
            fakeSession.executedCommands.any { it.contains("cmd wifi set-scan-throttle-enabled enabled") },
        )
        optimizer.shutdown()
    }

    @Test
    fun deniedRootDegradesGracefullyAndRecoversWhenGrantedOnRetry() {
        var allowRoot = false
        val optimizer = RootSystemOptimizer(
            appContext = null,
            ioDispatcher = Dispatchers.Unconfined,
            sessionFactory = { FakePersistentSuSession(grantRoot = allowRoot) },
            pidProvider = { 100 },
        )

        optimizer.startOptimization(initialHotTid = 200)
        optimizer.onHotThreadRegistered(201)
        optimizer.reapplyWifiPowerSaveOff()

        assertFalse(optimizer.status.rootAvailable)
        assertFalse(optimizer.status.rootOptimized)
        assertFalse(optimizer.status.a76Pinned)
        assertFalse(optimizer.status.powerSaveOff)
        assertEquals("cubic", optimizer.status.congestionControl)
        assertNotNull(optimizer.status.lastError)

        // Grant root later and trigger non-blocking retry -> transitions smoothly from Standard Userland to Root Optimized
        allowRoot = true
        optimizer.retryRootOptimization()
        assertTrue(optimizer.status.rootAvailable)
        assertTrue(optimizer.status.rootOptimized)
        assertTrue(optimizer.status.a76Pinned)
        assertEquals(201, optimizer.status.hotTid)
        assertTrue(optimizer.status.powerSaveOff)
        assertEquals("bbr", optimizer.status.congestionControl)

        optimizer.stopAndRestore()
        optimizer.shutdown()
    }

    @Test
    fun networkLinkMonitorUsesFallbackThermalWhenSysfsBlockedBySelinux() {
        val monitor = NetworkLinkMonitor(
            appContext = null,
            nowMsFn = { 5_000L },
            wifiSampler = { WifiLinkSample(connected = true, rssiDbm = -58, linkSpeedMbps = 866, frequencyMhz = 5180) },
            procNetDevReader = { null },
            thermalReader = { 0.0 },
            fallbackThermalReader = { 46.2 },
        )
        val health = monitor.sampleOnce()
        assertEquals(46.2, health.maxTempC, 1e-6)
        assertFalse(health.proactiveShieldActive)
        monitor.shutdown()
    }

    @Test
    fun networkLinkMonitorParsesProcNetDevThermalAndTriggersProactiveShield() {
        val netDevSample1 = """
            Inter-|   Receive                                                |  Transmit
             face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
                lo: 1000 10 0 0 0 0 0 0 1000 10 0 0 0 0 0 0
             wlan0: 500000 400 0 2 0 0 0 0 250000 300 0 1 0 0 0 0
        """.trimIndent()
        val netDevSample2WithDrop = """
            Inter-|   Receive                                                |  Transmit
             face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
             wlan0: 550000 440 0 5 0 0 0 0 270000 320 0 1 0 0 0 0
        """.trimIndent()

        var currentSample = WifiLinkSample(connected = true, rssiDbm = -54, linkSpeedMbps = 866, frequencyMhz = 5180)
        var currentNetDev = netDevSample1
        var currentTemp = 48.0

        val monitor = NetworkLinkMonitor(
            appContext = null,
            nowMsFn = { 10_000L },
            wifiSampler = { currentSample },
            procNetDevReader = { currentNetDev },
            thermalReader = { currentTemp },
        )

        val healthy = monitor.sampleOnce()
        assertTrue(healthy.hasTelemetrySample)
        assertTrue(healthy.is5Ghz)
        assertEquals(0L, healthy.rxDropDelta)
        assertFalse(healthy.proactiveShieldActive)
        assertEquals(48.0, healthy.maxTempC, 1e-6)

        // Degrade RSSI below -74 dBm -> proactive shield activates
        currentSample = WifiLinkSample(connected = true, rssiDbm = -78, linkSpeedMbps = 200, frequencyMhz = 5180)
        val weakRssi = monitor.sampleOnce()
        assertTrue(weakRssi.proactiveShieldActive)
        assertEquals("WIFI_RSSI_LOW", weakRssi.shieldReason)

        // Restore RSSI, drop to 2.4 GHz -> proactive shield stays active
        currentSample = WifiLinkSample(connected = true, rssiDbm = -52, linkSpeedMbps = 144, frequencyMhz = 2437)
        val band24 = monitor.sampleOnce()
        assertTrue(band24.proactiveShieldActive)
        assertEquals("WIFI_2_4GHZ_BAND", band24.shieldReason)

        // Restore 5 GHz, trigger wlan0 RX drop delta (+3 drops) -> proactive shield activates
        currentSample = WifiLinkSample(connected = true, rssiDbm = -54, linkSpeedMbps = 866, frequencyMhz = 5180)
        currentNetDev = netDevSample2WithDrop
        val rxDrop = monitor.sampleOnce()
        assertTrue(rxDrop.proactiveShieldActive)
        assertEquals(3L, rxDrop.rxDropDelta)
        assertEquals("WIFI_RX_DROPS", rxDrop.shieldReason)

        // Next clean 5 GHz sample with 0 drop delta -> shield recovers cleanly
        val recovered = monitor.sampleOnce()
        assertFalse(recovered.proactiveShieldActive)
        assertNull(recovered.shieldReason)
        assertEquals(48.0, NetworkLinkMonitor.parseThermalTempCelsius("48000\n")!!, 1e-6)
        assertEquals(48.5, NetworkLinkMonitor.parseThermalTempCelsius("48.5")!!, 1e-6)
        monitor.shutdown()
    }

    @Test
    fun proactiveShieldPullsExposedMakerBuyButPreservesMakerSellExits() {
        var now = 1_000_000L
        val actor = FastBrainActor(rootDir = null, connectNetwork = false, nowMsFn = { now })
        actor.makerExecutor.resetToDefaultCapital(20.0, now)
        val symBuy = SovereignConfig.TRADING_PAIRS[0] // BTCUSDT
        val symSell = SovereignConfig.TRADING_PAIRS[2] // SOLUSDT
        val buyRules = SymbolRules.defaultForIndex(0)
        val sellRules = SymbolRules.defaultForIndex(2)

        // Place a resting MAKER_BUY on BTCUSDT and an active inventory + MAKER_SELL on SOLUSDT
        val restingBuy = actor.makerExecutor.placeMakerBuy(
            symbol = symBuy,
            bestBid = 60_000.0,
            bestAsk = 60_001.0,
            notionalUsdt = 5.05,
            rules = buyRules,
            bookQtyAtOrderPrice = 1.0,
            nowMs = now,
            reason = "TEST_BUY",
            latestPrices = DoubleArray(SovereignConfig.PAIR_COUNT) { 100.0 }.also { it[0] = 60_000.5 },
        )
        assertNotNull(restingBuy)

        val sellBuy = actor.makerExecutor.placeMakerBuy(
            symbol = symSell,
            bestBid = 100.0,
            bestAsk = 100.1,
            notionalUsdt = 5.05,
            rules = sellRules,
            bookQtyAtOrderPrice = 0.0,
            nowMs = now,
            reason = "TEST_POS_ENTRY",
            latestPrices = DoubleArray(SovereignConfig.PAIR_COUNT) { 100.0 },
        )
        assertNotNull(sellBuy)
        val fill = actor.makerExecutor.onMexcTradePrint(
            symbol = symSell,
            tradePrice = 100.0,
            tradeAmount = sellBuy!!.amount,
            isBuyAggressor = false,
            timestampMs = now + 50L,
            rules = sellRules,
            atr1m = 0.05,
            midPriceAtFill = 100.05,
        )
        assertNotNull(fill)
        val restingSell = actor.makerExecutor.placeMakerSell(
            symbol = symSell,
            bestBid = 100.0,
            bestAsk = 100.1,
            rules = sellRules,
            bookQtyAtOrderPrice = 10.0,
            nowMs = now + 60L,
            reason = "PRE_POSITIONED_TP0_TRAP",
        )
        assertNotNull(restingSell)

        // Activate proactive Wi-Fi shield
        actor.setTestProactiveShield(true)
        now += 1_100L
        actor.applyDepthResyncSync(
            idx = 0,
            bidPrices = doubleArrayOf(60_000.0),
            bidQtys = doubleArrayOf(1.0),
            askPrices = doubleArrayOf(60_001.0),
            askQtys = doubleArrayOf(1.0),
            depthCount = 1,
            receivedAtMs = now,
        )
        // Drive periodic check to verify idle pairs also pull exposed BUY while leaving SELL intact
        actor.publishSnapshotSync(now)

        assertNull(actor.makerExecutor.getActiveOrderForSymbolSide(symBuy, OrderSide.BUY))
        val sellStillActive = actor.makerExecutor.getActiveOrderForSymbolSide(symSell, OrderSide.SELL)
        assertNotNull("MAKER_SELL exit must remain intact under proactive shield", sellStillActive)
        actor.shutdown()
    }
}
