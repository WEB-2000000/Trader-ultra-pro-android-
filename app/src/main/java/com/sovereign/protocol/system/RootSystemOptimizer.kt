package com.sovereign.protocol.system

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
data class RootOptimizerStatus(
    val rootAvailable: Boolean = false,
    val rootOptimized: Boolean = false,
    val topAppApplied: Boolean = false,
    val dozeWhitelisted: Boolean = false,
    val a76Pinned: Boolean = false,
    val hotTid: Int = 0,
    val a55ThreadsPinnedCount: Int = 0,
    val tcpTuned: Boolean = false,
    val congestionControl: String = "cubic",
    val fqQdiscSupported: Boolean = false,
    val powerSaveOff: Boolean = false,
    val scanThrottlingDisabled: Boolean = false,
    val wifiLockHeld: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val socTempC: Double = 0.0,
    val lastError: String? = null,
)

data class ShellCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String = "",
)

interface PersistentSuSession {
    val isOpen: Boolean
    fun open(): Boolean
    fun execute(command: String, timeoutMs: Long = 3_000L): ShellCommandResult
    fun close()
}

private class ProcessPersistentSuSession : PersistentSuSession {
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private var seq = 0L

    override val isOpen: Boolean
        get() = process?.isAlive == true

    override fun open(): Boolean {
        if (isOpen) return true
        val candidates = arrayOf("su", "/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su")
        for (bin in candidates) {
            try {
                val pb = ProcessBuilder(bin)
                pb.redirectErrorStream(true)
                val proc = pb.start()
                val w = BufferedWriter(OutputStreamWriter(proc.outputStream))
                val r = BufferedReader(InputStreamReader(proc.inputStream))
                process = proc
                writer = w
                reader = r

                // Allow up to 12s for Magisk/Superuser interactive grant prompt while returning immediately if denied.
                val probe = execute("id -u", timeoutMs = 12_000L)
                if (probe.exitCode == 0 && probe.stdout.trim().startsWith("0")) {
                    return true
                }
                close()
                // If `su` spawned and denied/exited cleanly, don't spin through extra aliases.
                if (probe.exitCode != -1 || probe.stderr != "Timeout or EOF") {
                    return false
                }
            } catch (_: Throwable) {
                close()
            }
        }
        return false
    }

    override fun execute(command: String, timeoutMs: Long): ShellCommandResult {
        val w = writer ?: return ShellCommandResult(-1, "", "Session closed")
        val r = reader ?: return ShellCommandResult(-1, "", "Session closed")
        if (!isOpen) return ShellCommandResult(-1, "", "Process dead")

        val marker = "__SOV_CMD_${++seq}__"
        return try {
            w.write(command)
            w.newLine()
            w.write("printf '\\n%s:%d\\n' '$marker' \$?")
            w.newLine()
            w.flush()

            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                var readAny = false
                while (r.ready()) {
                    readAny = true
                    val line = r.readLine() ?: break
                    val markerIdx = line.indexOf("$marker:")
                    if (markerIdx >= 0) {
                        val exitStr = line.substring(markerIdx + marker.length + 1).trim()
                        val code = exitStr.toIntOrNull() ?: 0
                        return ShellCommandResult(code, sb.toString().trim())
                    }
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(line)
                }
                if (!readAny) {
                    if (!isOpen) {
                        while (r.ready()) {
                            val line = r.readLine() ?: break
                            val markerIdx = line.indexOf("$marker:")
                            if (markerIdx >= 0) {
                                val exitStr = line.substring(markerIdx + marker.length + 1).trim()
                                val code = exitStr.toIntOrNull() ?: 0
                                return ShellCommandResult(code, sb.toString().trim())
                            }
                            if (sb.isNotEmpty()) sb.append('\n')
                            sb.append(line)
                        }
                        break
                    }
                    Thread.sleep(5L)
                }
            }
            ShellCommandResult(-1, sb.toString().trim(), if (isOpen) "Timeout or EOF" else "Root shell exited")
        } catch (t: Throwable) {
            close()
            ShellCommandResult(-1, "", t.message ?: t.javaClass.simpleName)
        }
    }

    override fun close() {
        try {
            writer?.apply {
                write("exit\n")
                flush()
                close()
            }
        } catch (_: Throwable) {
        }
        try {
            reader?.close()
        } catch (_: Throwable) {
        }
        try {
            process?.let { p ->
                if (!p.waitFor(300L, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            }
        } catch (_: Throwable) {
        }
        writer = null
        reader = null
        process = null
    }
}

/**
 * Rooted Android System, Wi-Fi & CPU Affinity Optimizer targeting Xiaomi Redmi Note 9T 5G
 * (MediaTek Dimensity 800U: 6x Cortex-A55 cores 0-5 / mask 0x3f, 2x Cortex-A76 cores 6-7 / mask 0xc0).
 *
 * Strictly zero-overhead on the C++20/Kotlin hot path:
 * - Maintains at most ONE persistent interactive `su` background session on `Dispatchers.IO`.
 * - Never spawns `su` or runs blocking I/O inside `FastBrainActor` tick/message loops.
 * - Degrades cleanly to Standard Userland (with Android WifiLock + WakeLock) when root is absent or denied.
 */
class RootSystemOptimizer(
    private val appContext: Context? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sessionFactory: () -> PersistentSuSession = { ProcessPersistentSuSession() },
    private val pidProvider: () -> Int = { resolveCurrentPid() },
    private val packageNameProvider: (Context?) -> String = { ctx -> ctx?.packageName ?: "com.sovereign.protocol" },
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
    private val rootRetryCooldownMs: Long = 30_000L,
) {
    private sealed interface Command {
        data class StartOptimization(val initialHotTid: Int) : Command
        data class PinHotThread(val tid: Int) : Command
        data object ReapplyWifiPowerSaveOff : Command
        data object SampleThermalZones : Command
        data object RetryOptimization : Command
        data class StopAndRestore(val shutdownScope: Boolean) : Command
    }

    @Volatile
    var status: RootOptimizerStatus = RootOptimizerStatus()
        private set

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val commandChannel = Channel<Command>(capacity = Channel.UNLIMITED)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private var suSession: PersistentSuSession? = null
    private var lastRootProbeFailedAtMs: Long = Long.MIN_VALUE
    private var lastThermalSampleAtMs: Long = 0L

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var prevScanAlwaysEnabled: String? = null
    private var prevScanThrottleEnabled: Boolean? = null
    @Volatile private var currentHotTid: Int = 0

    init {
        scope.launch {
            for (cmd in commandChannel) {
                when (cmd) {
                    is Command.StartOptimization -> handleStartOptimization(cmd.initialHotTid)
                    is Command.PinHotThread -> handlePinHotThread(cmd.tid)
                    is Command.ReapplyWifiPowerSaveOff -> handleReapplyWifiPowerSave()
                    is Command.SampleThermalZones -> handleSampleThermalZones()
                    is Command.RetryOptimization -> {
                        lastRootProbeFailedAtMs = Long.MIN_VALUE
                        if (started.get()) {
                            handleStartOptimization(currentHotTid)
                        }
                    }
                    is Command.StopAndRestore -> {
                        handleStopAndRestore()
                        if (cmd.shutdownScope) {
                            commandChannel.close()
                            scope.cancel()
                        }
                    }
                }
            }
        }
    }

    /** Non-blocking: safe to invoke from engine start on any thread. */
    fun startOptimization(initialHotTid: Int = 0) {
        if (closed.get()) return
        started.set(true)
        if (initialHotTid > 0) {
            currentHotTid = initialHotTid
        }
        acquireKotlinHardwareLocks()
        commandChannel.trySend(Command.StartOptimization(currentHotTid))
    }

    /**
     * Strictly non-blocking & allocation-minimal call for `FastBrainActor.runHotActorLoop()` startup.
     * Never spawns processes or runs I/O on caller thread.
     */
    fun onHotThreadRegistered(tid: Int) {
        if (tid <= 0 || closed.get()) return
        currentHotTid = tid
        commandChannel.trySend(Command.PinHotThread(tid))
    }

    /** Called by `NetworkLinkMonitor` on Wi-Fi reconnect callbacks to re-apply `power_save off`. */
    fun reapplyWifiPowerSaveOff() {
        if (!started.get() || closed.get()) return
        commandChannel.trySend(Command.ReapplyWifiPowerSaveOff)
    }

    /** Non-blocking request to sample `/sys/class/thermal` via the already-open root session (max every 5s). */
    fun requestThermalSampleIfRootOpen() {
        if (!started.get() || closed.get()) return
        val session = suSession
        if (session == null || !session.isOpen) return
        val now = nowMsFn()
        if (now - lastThermalSampleAtMs < 5_000L) return
        commandChannel.trySend(Command.SampleThermalZones)
    }

    /** Manual or UI-triggered retry if root was granted after initial launch. */
    fun retryRootOptimization() {
        if (closed.get()) return
        acquireKotlinHardwareLocks()
        commandChannel.trySend(Command.RetryOptimization)
    }

    /** Restores background scan settings cleanly and closes the persistent `su` session on stop. */
    fun stopAndRestore() {
        started.set(false)
        releaseKotlinHardwareLocks()
        if (!closed.get()) {
            commandChannel.trySend(Command.StopAndRestore(shutdownScope = false))
        }
    }

    fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        started.set(false)
        releaseKotlinHardwareLocks()
        commandChannel.trySend(Command.StopAndRestore(shutdownScope = true))
    }

    private fun acquireKotlinHardwareLocks() {
        val ctx = appContext?.applicationContext ?: return
        var wifiAcquired = wifiLock?.isHeld == true
        var wakeAcquired = wakeLock?.isHeld == true

        if (!wifiAcquired) {
            runCatching {
                val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    val lock = wifiLock ?: wm.createWifiLock(mode, WIFI_LOCK_TAG).apply {
                        setReferenceCounted(false)
                    }
                    wifiLock = lock
                    if (!lock.isHeld) {
                        lock.acquire()
                    }
                    wifiAcquired = lock.isHeld
                }
            }
        }

        if (!wakeAcquired) {
            runCatching {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null) {
                    val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                        setReferenceCounted(false)
                    }
                    wakeLock = wl
                    if (!wl.isHeld) {
                        wl.acquire()
                    }
                    wakeAcquired = wl.isHeld
                }
            }
        }

        status = status.copy(
            wifiLockHeld = wifiAcquired,
            wakeLockHeld = wakeAcquired,
        )
    }

    private fun releaseKotlinHardwareLocks() {
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wifiLock = null
        wakeLock = null
        status = status.copy(wifiLockHeld = false, wakeLockHeld = false)
    }

    private fun ensureSession(): PersistentSuSession? {
        val existing = suSession
        if (existing != null && existing.isOpen) return existing
        suSession = null
        val now = nowMsFn()
        if (lastRootProbeFailedAtMs != Long.MIN_VALUE &&
            now >= lastRootProbeFailedAtMs &&
            (now - lastRootProbeFailedAtMs) < rootRetryCooldownMs
        ) {
            return null
        }
        val created = sessionFactory()
        return if (created.open()) {
            suSession = created
            lastRootProbeFailedAtMs = Long.MIN_VALUE
            status = status.copy(rootAvailable = true, lastError = null)
            created
        } else {
            lastRootProbeFailedAtMs = now
            status = status.copy(
                rootAvailable = false,
                rootOptimized = false,
                topAppApplied = false,
                dozeWhitelisted = false,
                a76Pinned = false,
                powerSaveOff = false,
                scanThrottlingDisabled = false,
                congestionControl = "cubic",
                fqQdiscSupported = false,
                socTempC = 0.0,
                lastError = "Root access unavailable or denied — standard userland",
            )
            null
        }
    }

    private fun handleStartOptimization(initialHotTid: Int) {
        val session = ensureSession() ?: return
        val pid = pidProvider()
        val pkg = sanitizePackageName(packageNameProvider(appContext))

        // 1. top-app cpuset + Doze whitelist
        val topAppRes = session.execute(
            "CP_OK=0; DZ_OK=0; " +
                "if (echo $pid > /dev/cpuset/top-app/tasks 2>/dev/null || echo $pid > /dev/cpuset/top-app/cgroup.procs 2>/dev/null); then CP_OK=1; fi; " +
                "if dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1; then DZ_OK=1; fi; " +
                "echo \"CP_OK:\$CP_OK\"; echo \"DZ_OK:\$DZ_OK\"",
        )
        val topAppApplied = topAppRes.stdout.lineSequence().any { it.trim() == "CP_OK:1" } ||
            (!topAppRes.stdout.contains("CP_OK:") && topAppRes.exitCode == 0)
        val dozeWhitelisted = topAppRes.stdout.lineSequence().any { it.trim() == "DZ_OK:1" } ||
            (!topAppRes.stdout.contains("DZ_OK:") && topAppRes.exitCode == 0)

        // 2. Pin hot thread to Cortex-A76 big cores (0xc0 = cores 6-7) + renice -15, other app threads to Cortex-A55 (0x3f = cores 0-5)
        val hotTid = if (initialHotTid > 0) initialHotTid else currentHotTid
        val affinityResult = applyCpuAffinity(session, pid, hotTid)

        // 3. Apply safe Linux kernel TCP tuning flags (strictly NO tcp_low_latency, tcp_fack, or tcp_timestamps=0)
        val tcpProbe = session.execute(
            "echo \"CC:\$(cat /proc/sys/net/ipv4/tcp_available_congestion_control 2>/dev/null)\"; " +
                "echo \"QD:\$(cat /proc/sys/net/core/default_qdisc 2>/dev/null)\"; " +
                "tc qdisc show dev wlan0 2>/dev/null || true",
        )
        val (selectedCc, fqSupported) = parseAndSelectCongestionControl(tcpProbe.stdout)
        val tcpCmd = buildSafeTcpSysctlCommand(selectedCc)
        val tcpRes = session.execute(tcpCmd)

        // 4. Capture previous Wi-Fi scan settings, then disable Wi-Fi power-save & background scanning
        //    CRITICAL: Never run `exit` inside the persistent `su` shell!
        val prevRes = session.execute(
            "echo \"SCAN:\$(settings get global wifi_scan_always_enabled 2>/dev/null)\"; " +
                "echo \"THROTTLE:\$(cmd wifi get-scan-throttle-enabled 2>/dev/null)\"",
        )
        parsePreviousWifiScanSettings(prevRes.stdout)

        val wifiRes = session.execute(buildWifiPowerSaveCommand())
        val powerSaveDisabled = wifiRes.stdout.lineSequence().any { it.trim() == "PS_OK:1" } ||
            (!wifiRes.stdout.contains("PS_OK:") && wifiRes.exitCode == 0)

        // 5. Initial SoC thermal sample
        val initialTempC = sampleThermalViaSession(session)

        status = status.copy(
            rootAvailable = true,
            rootOptimized = true,
            topAppApplied = topAppApplied,
            dozeWhitelisted = dozeWhitelisted,
            a76Pinned = affinityResult.a76Pinned,
            hotTid = hotTid,
            a55ThreadsPinnedCount = affinityResult.a55PinnedCount,
            tcpTuned = tcpRes.exitCode == 0,
            congestionControl = selectedCc,
            fqQdiscSupported = fqSupported,
            powerSaveOff = powerSaveDisabled,
            scanThrottlingDisabled = true,
            socTempC = if (initialTempC > 0.0) initialTempC else status.socTempC,
            lastError = null,
        )
    }

    private fun handlePinHotThread(tid: Int) {
        if (!started.get()) return
        val wasOpen = suSession?.isOpen == true
        val session = ensureSession() ?: return
        if (!wasOpen) {
            handleStartOptimization(tid)
            return
        }
        val pid = pidProvider()
        val res = applyCpuAffinity(session, pid, tid)
        status = status.copy(
            a76Pinned = res.a76Pinned,
            hotTid = tid,
            a55ThreadsPinnedCount = res.a55PinnedCount,
        )
    }

    private fun handleReapplyWifiPowerSave() {
        val session = ensureSession() ?: return
        val res = session.execute(
            "PS_OK=0; " +
                "if iw dev wlan0 set power_save off >/dev/null 2>&1 || " +
                "/vendor/bin/iw dev wlan0 set power_save off >/dev/null 2>&1; then PS_OK=1; fi; " +
                "echo \"PS_OK:\$PS_OK\"",
        )
        val ok = res.stdout.lineSequence().any { it.trim() == "PS_OK:1" } ||
            (!res.stdout.contains("PS_OK:") && res.exitCode == 0)
        status = status.copy(
            powerSaveOff = ok,
            lastError = if (ok) null else "iw power_save off failed",
        )
    }

    private fun handleSampleThermalZones() {
        val session = suSession ?: return
        if (!session.isOpen) return
        val now = nowMsFn()
        if (now - lastThermalSampleAtMs < 5_000L) return
        lastThermalSampleAtMs = now
        val tempC = sampleThermalViaSession(session)
        if (tempC > 0.0) {
            status = status.copy(socTempC = tempC)
        }
    }

    private fun sampleThermalViaSession(session: PersistentSuSession): Double {
        lastThermalSampleAtMs = nowMsFn()
        val res = session.execute(
            "for z in /sys/class/thermal/thermal_zone*/temp; do cat \"\$z\" 2>/dev/null; done",
            timeoutMs = 1_500L,
        )
        if (res.exitCode != 0) return 0.0
        var maxC = 0.0
        for (line in res.stdout.lineSequence()) {
            val c = NetworkLinkMonitor.parseThermalTempCelsius(line) ?: continue
            if (c > maxC) maxC = c
        }
        return maxC
    }

    private fun handleStopAndRestore() {
        val session = suSession
        if (session != null && session.isOpen) {
            val restoreCmd = buildString {
                prevScanAlwaysEnabled?.let { prev ->
                    if (prev == "0" || prev == "1") {
                        append("settings put global wifi_scan_always_enabled $prev 2>/dev/null || true; ")
                    }
                }
                prevScanThrottleEnabled?.let { enabled ->
                    val arg = if (enabled) "enabled" else "disabled"
                    append("cmd wifi set-scan-throttle-enabled $arg 2>/dev/null || true; ")
                }
                append("iw dev wlan0 set power_save on 2>/dev/null || /vendor/bin/iw dev wlan0 set power_save on 2>/dev/null || true")
            }
            if (restoreCmd.isNotEmpty()) {
                session.execute(restoreCmd, timeoutMs = 1_500L)
            }
            session.close()
        }
        suSession = null
        status = status.copy(
            rootOptimized = false,
            a76Pinned = false,
            powerSaveOff = false,
            scanThrottlingDisabled = false,
            socTempC = 0.0,
        )
    }

    private data class AffinityApplyResult(val a76Pinned: Boolean, val a55PinnedCount: Int)

    private fun applyCpuAffinity(session: PersistentSuSession, pid: Int, hotTid: Int): AffinityApplyResult {
        val cmd = buildAffinityCommand(pid = pid, hotTid = hotTid)
        val res = session.execute(cmd)
        var a76Pinned = false
        var a55Count = 0
        for (line in res.stdout.lineSequence()) {
            when {
                line.startsWith("A76_OK:") -> a76Pinned = line.substringAfter("A76_OK:").trim() == "1"
                line.startsWith("A55_COUNT:") -> a55Count = line.substringAfter("A55_COUNT:").trim().toIntOrNull() ?: 0
            }
        }
        return AffinityApplyResult(a76Pinned = a76Pinned, a55PinnedCount = a55Count)
    }

    private fun parsePreviousWifiScanSettings(stdout: String) {
        for (line in stdout.lineSequence()) {
            when {
                line.startsWith("SCAN:") -> {
                    val v = line.substringAfter("SCAN:").trim()
                    if (v == "0" || v == "1") prevScanAlwaysEnabled = v
                }
                line.startsWith("THROTTLE:") -> {
                    val v = line.substringAfter("THROTTLE:").trim().lowercase()
                    when {
                        v.contains("true") || v.contains("enabled") -> prevScanThrottleEnabled = true
                        v.contains("false") || v.contains("disabled") -> prevScanThrottleEnabled = false
                    }
                }
            }
        }
    }

    private fun buildWifiPowerSaveCommand(): String =
        "PS_OK=0; " +
            "if iw dev wlan0 set power_save off >/dev/null 2>&1 || " +
            "/vendor/bin/iw dev wlan0 set power_save off >/dev/null 2>&1 || " +
            "/system/bin/iw dev wlan0 set power_save off >/dev/null 2>&1 || " +
            "iwpriv wlan0 set power_save=0 >/dev/null 2>&1; then PS_OK=1; fi; " +
            "settings put global wifi_scan_always_enabled 0 2>/dev/null || true; " +
            "cmd wifi set-scan-throttle-enabled false 2>/dev/null || true; " +
            "echo \"PS_OK:\$PS_OK\""

    companion object {
        const val MASK_A76_BIG_CORES = "c0"
        const val MASK_A55_LITTLE_CORES = "3f"
        const val HOT_THREAD_NICE = -15
        private const val WIFI_LOCK_TAG = "SovereignProtocol:WifiLowLatency"
        private const val WAKE_LOCK_TAG = "SovereignProtocol::HotActorWakeLock"

        fun selectCongestionControl(
            availableCcOutput: String?,
            defaultQdiscOutput: String?,
            wlanQdiscOutput: String? = null,
        ): Pair<String, Boolean> {
            val availableTokens = availableCcOutput
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            val hasBbr = availableTokens.any { it == "bbr" }
            val defaultQdisc = defaultQdiscOutput?.trim()?.lowercase().orEmpty()
            val wlanHasFq = wlanQdiscOutput?.lowercase()?.contains("qdisc fq ") == true
            val fqSupported = defaultQdisc == "fq" || wlanHasFq
            return if (hasBbr && fqSupported) {
                "bbr" to true
            } else {
                "cubic" to false
            }
        }

        fun parseAndSelectCongestionControl(probeOutput: String): Pair<String, Boolean> {
            var ccLine = ""
            var qdLine = ""
            val tcLines = StringBuilder()
            for (line in probeOutput.lineSequence()) {
                when {
                    line.startsWith("CC:") -> ccLine = line.substringAfter("CC:").trim()
                    line.startsWith("QD:") -> qdLine = line.substringAfter("QD:").trim()
                    else -> tcLines.append(line).append('\n')
                }
            }
            return selectCongestionControl(ccLine, qdLine, tcLines.toString())
        }

        fun buildSafeTcpSysctlCommand(congestionControl: String): String {
            val safeCc = if (congestionControl == "bbr") "bbr" else "cubic"
            return "sysctl -w " +
                "net.ipv4.tcp_slow_start_after_idle=0 " +
                "net.ipv4.tcp_autocorking=0 " +
                "net.ipv4.tcp_tw_reuse=1 " +
                "net.ipv4.tcp_timestamps=1 " +
                "net.ipv4.tcp_congestion_control=$safeCc " +
                ">/dev/null 2>&1 || (" +
                "echo 0 > /proc/sys/net/ipv4/tcp_slow_start_after_idle 2>/dev/null; " +
                "echo 0 > /proc/sys/net/ipv4/tcp_autocorking 2>/dev/null; " +
                "echo 1 > /proc/sys/net/ipv4/tcp_tw_reuse 2>/dev/null; " +
                "echo 1 > /proc/sys/net/ipv4/tcp_timestamps 2>/dev/null; " +
                "echo $safeCc > /proc/sys/net/ipv4/tcp_congestion_control 2>/dev/null)"
        }

        fun buildAffinityCommand(pid: Int, hotTid: Int): String = buildString {
            append("A76_OK=0; A55_C=0; ")
            if (hotTid > 0) {
                append("if taskset -p $MASK_A76_BIG_CORES $hotTid >/dev/null 2>&1; then A76_OK=1; fi; ")
                append("renice -n $HOT_THREAD_NICE -p $hotTid >/dev/null 2>&1 || renice $HOT_THREAD_NICE $hotTid >/dev/null 2>&1 || true; ")
            }
            if (pid > 0) {
                append("for t in /proc/$pid/task/*; do ")
                append("tid=\${t##*/}; ")
                append("case \"\$tid\" in ''|*[!0-9]*) continue ;; esac; ")
                if (hotTid > 0) {
                    append("if [ \"\$tid\" -eq $hotTid ]; then continue; fi; ")
                }
                append("if taskset -p $MASK_A55_LITTLE_CORES \"\$tid\" >/dev/null 2>&1; then A55_C=\$((A55_C + 1)); fi; ")
                append("done; ")
            }
            append("echo \"A76_OK:\$A76_OK\"; echo \"A55_COUNT:\$A55_C\"")
        }

        private fun sanitizePackageName(raw: String): String {
            val cleaned = raw.filter { it.isLetterOrDigit() || it == '.' || it == '_' }
            return cleaned.ifEmpty { "com.sovereign.protocol" }
        }

        private fun resolveCurrentPid(): Int = try {
            android.os.Process.myPid()
        } catch (_: Throwable) {
            0
        }
    }
}
