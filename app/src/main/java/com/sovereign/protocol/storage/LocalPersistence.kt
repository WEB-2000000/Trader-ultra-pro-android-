package com.sovereign.protocol.storage

import com.sovereign.protocol.ai.BayesianBeliefs
import com.sovereign.protocol.ai.BayesianBrainDiagnostics
import com.sovereign.protocol.ai.PersistedBayesianBrainState
import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.ExecutionLogUiEntry
import com.sovereign.protocol.engine.ApiCredentialsConfig
import com.sovereign.protocol.execution.EntryRegimeMode
import com.sovereign.protocol.execution.ExitPositionState
import com.sovereign.protocol.execution.PersistedPortfolioV2
import com.sovereign.protocol.execution.PostExitCooldownRecord
import com.sovereign.protocol.quant.SupervisorRegime
import com.sovereign.protocol.risk.ClosedTradeMetric
import com.sovereign.protocol.risk.ClosedTradeStat
import com.sovereign.protocol.risk.PersistedReadinessState
import com.sovereign.protocol.risk.ProfitLockState
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-Kotlin lightweight recursive-descent JSON reader & writer (zero third-party deps & zero android.* imports,
 * ensuring 100% JVM unit test compatibility and deterministic persistence off the hot actor thread).
 */
internal object MiniJson {
    sealed class Val {
        data object Null : Val()
        data class Bool(val v: Boolean) : Val()
        data class Num(val v: Double) : Val()
        data class Str(val v: String) : Val()
        data class Arr(val items: List<Val>) : Val()
        data class Obj(val map: Map<String, Val>) : Val()

        fun asObj(): Map<String, Val>? = (this as? Obj)?.map
        fun asArr(): List<Val>? = (this as? Arr)?.items
        fun asStr(def: String = ""): String = (this as? Str)?.v ?: def
        fun asDouble(def: Double = 0.0): Double = (this as? Num)?.v?.takeIf { it.isFinite() } ?: def
        fun asLong(def: Long = 0L): Long = (this as? Num)?.v?.takeIf { it.isFinite() }?.toLong() ?: def
        fun asInt(def: Int = 0): Int = (this as? Num)?.v?.takeIf { it.isFinite() }?.toInt() ?: def
        fun asBool(def: Boolean = false): Boolean = (this as? Bool)?.v ?: def
    }

    fun parse(input: String): Val? = try {
        Parser(input).parseValue()
    } catch (_: Exception) {
        null
    }

    private class Parser(private val s: String) {
        private var pos = 0
        private val len = s.length

        private fun skipWs() {
            while (pos < len) {
                val c = s[pos]
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++ else break
            }
        }

        fun parseValue(): Val {
            skipWs()
            if (pos >= len) error("EOF")
            return when (val c = s[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> Val.Str(parseString())
                't', 'f' -> parseBool()
                'n' -> parseNull()
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected char $c")
            }
        }

        private fun parseObj(): Val.Obj {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, Val>()
            if (pos < len && s[pos] == '}') {
                pos++
                return Val.Obj(map)
            }
            while (pos < len) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos >= len || s[pos] != ':') error("Expected :")
                pos++
                val v = parseValue()
                map[key] = v
                skipWs()
                if (pos < len && s[pos] == ',') {
                    pos++
                } else if (pos < len && s[pos] == '}') {
                    pos++
                    return Val.Obj(map)
                } else {
                    error("Malformed object")
                }
            }
            error("Unterminated object")
        }

        private fun parseArr(): Val.Arr {
            pos++ // '['
            skipWs()
            val items = ArrayList<Val>()
            if (pos < len && s[pos] == ']') {
                pos++
                return Val.Arr(items)
            }
            while (pos < len) {
                items.add(parseValue())
                skipWs()
                if (pos < len && s[pos] == ',') {
                    pos++
                } else if (pos < len && s[pos] == ']') {
                    pos++
                    return Val.Arr(items)
                } else {
                    error("Malformed array")
                }
            }
            error("Unterminated array")
        }

        private fun parseString(): String {
            if (pos >= len || s[pos] != '"') error("Expected quote")
            pos++
            val sb = StringBuilder()
            while (pos < len) {
                val c = s[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\' && pos < len) {
                    when (val esc = s[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 <= len) {
                                val hex = s.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            error("Unterminated string")
        }

        private fun parseBool(): Val.Bool = if (s.startsWith("true", pos)) {
            pos += 4
            Val.Bool(true)
        } else if (s.startsWith("false", pos)) {
            pos += 5
            Val.Bool(false)
        } else {
            error("Invalid bool")
        }

        private fun parseNull(): Val.Null {
            if (!s.startsWith("null", pos)) error("Invalid null")
            pos += 4
            return Val.Null
        }

        private fun parseNumber(): Val.Num {
            val start = pos
            while (pos < len) {
                val c = s[pos]
                if ((c in '0'..'9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    pos++
                } else {
                    break
                }
            }
            val numStr = s.substring(start, pos)
            val parsed = numStr.toDoubleOrNull() ?: error("Bad number $numStr")
            return Val.Num(parsed)
        }
    }

    fun escape(raw: String): String {
        val sb = StringBuilder(raw.length + 8)
        sb.append('"')
        for (c in raw) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append(String.format(Locale.US, "\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun fmtNum(d: Double): String = if (d.isFinite()) d.toString() else "0.0"
}

data class SessionRatchetBundle(
    val sessionStartEquityUsdt: Double,
    val sessionRealizedPeakPnlUsdt: Double,
    val sessionHwmDayUtc: String,
    val harvestModeActive: Boolean,
    val sessionTradesCount: Int,
)

data class ActiveWaveMetaBundle(
    val waveWins: Int,
    val waveLosses: Int,
    val pyramidsCount: Int,
    val lastClosedSymbol: String?,
    val lastClosedAtMs: Long,
    val lastRotationTag: String?,
)

data class PersistedEngineBrainBundle(
    val version: Int = 1,
    val savedAtMs: Long,
    val ewmaRealizedEdgeBps: Double,
    val bayesianBrain: PersistedBayesianBrainState,
    val readiness: PersistedReadinessState,
    val profitLock: ProfitLockState,
    val sessionRatchet: SessionRatchetBundle,
    val activeWaveMeta: ActiveWaveMetaBundle,
    val postExitCooldowns: Map<String, PostExitCooldownRecord>,
)

/**
 * Android Translation Guard #6:
 * Async atomic temp-file + rename writer off the hot actor thread.
 */
class AsyncAtomicJsonStore(private val targetFile: File) {
    private val pendingJson = AtomicReference<String?>(null)
    private val ioExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SovereignAtomicIO-${targetFile.name}").apply { isDaemon = true }
    }
    @Volatile
    private var scheduled = false

    fun readSync(): String? = try {
        if (targetFile.exists() && targetFile.isFile) targetFile.readText(Charsets.UTF_8) else null
    } catch (_: Exception) {
        null
    }

    fun enqueueWrite(jsonContent: String, immediate: Boolean = false) {
        pendingJson.set(jsonContent)
        if (immediate) {
            ioExecutor.execute { flushPendingSync() }
            return
        }
        synchronized(this) {
            if (!scheduled) {
                scheduled = true
                ioExecutor.schedule({
                    synchronized(this@AsyncAtomicJsonStore) { scheduled = false }
                    flushPendingSync()
                }, 400L, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun flushNowSync() {
        flushPendingSync()
    }

    private fun flushPendingSync() {
        val content = pendingJson.getAndSet(null) ?: return
        try {
            targetFile.parentFile?.mkdirs()
            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
            FileOutputStream(tmpFile).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            if (!tmpFile.renameTo(targetFile)) {
                targetFile.writeText(content, Charsets.UTF_8)
                tmpFile.delete()
            }
        } catch (_: Exception) {
            // Non-fatal persistence safeguard
        }
    }

    fun close() {
        flushNowSync()
        ioExecutor.shutdown()
    }
}

/**
 * Android Translation Guard #6:
 * Off-hot-path 500ms batched NDJSON execution log with 2,000-line / 5MB rotation.
 */
class PersistentNdjsonLog(private val logFile: File) {
    companion object {
        const val MAX_LINES = 2_000
        const val MAX_BYTES = 5L * 1024L * 1024L
    }

    private val queue = ArrayDeque<ExecutionLogUiEntry>(64)
    private val lock = Any()
    private val ioExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SovereignNdjsonLog").apply { isDaemon = true }
    }
    @Volatile
    private var flushScheduled = false
    private var approximateLines = 0

    init {
        if (logFile.exists()) {
            try {
                approximateLines = logFile.useLines { it.count() }
            } catch (_: Exception) {
                approximateLines = 0
            }
        }
    }

    fun appendAsync(entry: ExecutionLogUiEntry) {
        synchronized(lock) {
            queue.addLast(entry)
            if (!flushScheduled) {
                flushScheduled = true
                ioExecutor.schedule({ flushBatchSync() }, 500L, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun loadRecentSync(limit: Int = 30): List<ExecutionLogUiEntry> {
        if (!logFile.exists() || !logFile.isFile) return emptyList()
        return try {
            val lines = logFile.readLines(Charsets.UTF_8)
            val tail = lines.takeLast(limit).asReversed()
            val parsed = ArrayList<ExecutionLogUiEntry>(tail.size)
            for (line in tail) {
                if (line.isBlank()) continue
                val obj = MiniJson.parse(line)?.asObj() ?: continue
                parsed.add(
                    ExecutionLogUiEntry(
                        id = obj["id"]?.asStr() ?: continue,
                        seq = obj["seq"]?.asLong() ?: 0L,
                        symbol = obj["symbol"]?.asStr() ?: continue,
                        side = obj["side"]?.asStr("BUY") ?: "BUY",
                        orderType = obj["orderType"]?.asStr("LIMIT_MAKER") ?: "LIMIT_MAKER",
                        action = obj["action"]?.asStr("") ?: "",
                        detail = obj["detail"]?.asStr("") ?: "",
                        timestampMs = obj["timestampMs"]?.asLong() ?: 0L,
                        price = obj["price"]?.asDouble() ?: 0.0,
                        quantity = obj["quantity"]?.asDouble() ?: 0.0,
                        profitUsdt = obj["profitUsdt"]?.asDouble() ?: 0.0,
                        profitPct = obj["profitPct"]?.asDouble() ?: 0.0,
                        feeUsdt = obj["feeUsdt"]?.asDouble() ?: 0.0,
                    )
                )
            }
            parsed
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearSync() {
        synchronized(lock) { queue.clear() }
        try {
            if (logFile.exists()) logFile.writeText("", Charsets.UTF_8)
            approximateLines = 0
        } catch (_: Exception) {
        }
    }

    fun flushNowSync() {
        flushBatchSync()
    }

    private fun flushBatchSync() {
        val batch = synchronized(lock) {
            flushScheduled = false
            if (queue.isEmpty()) return
            val list = ArrayList<ExecutionLogUiEntry>(queue.size)
            while (queue.isNotEmpty()) list.add(queue.removeFirst())
            list
        }
        try {
            logFile.parentFile?.mkdirs()
            if (logFile.exists() && (approximateLines >= MAX_LINES || logFile.length() >= MAX_BYTES)) {
                val backup = File(logFile.parentFile, "${logFile.name}.1")
                if (backup.exists()) backup.delete()
                logFile.renameTo(backup)
                approximateLines = 0
            }
            BufferedWriter(OutputStreamWriter(FileOutputStream(logFile, true), Charsets.UTF_8)).use { writer ->
                for (e in batch) {
                    writer.write(encodeEntry(e))
                    writer.newLine()
                    approximateLines++
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun encodeEntry(e: ExecutionLogUiEntry): String = buildString(256) {
        append("{\"id\":").append(MiniJson.escape(e.id))
        append(",\"seq\":").append(e.seq)
        append(",\"symbol\":").append(MiniJson.escape(e.symbol))
        append(",\"side\":").append(MiniJson.escape(e.side))
        append(",\"orderType\":").append(MiniJson.escape(e.orderType))
        append(",\"action\":").append(MiniJson.escape(e.action))
        append(",\"detail\":").append(MiniJson.escape(e.detail))
        append(",\"timestampMs\":").append(e.timestampMs)
        append(",\"price\":").append(MiniJson.fmtNum(e.price))
        append(",\"quantity\":").append(MiniJson.fmtNum(e.quantity))
        append(",\"profitUsdt\":").append(MiniJson.fmtNum(e.profitUsdt))
        append(",\"profitPct\":").append(MiniJson.fmtNum(e.profitPct))
        append(",\"feeUsdt\":").append(MiniJson.fmtNum(e.feeUsdt))
        append('}')
    }

    fun close() {
        flushBatchSync()
        ioExecutor.shutdown()
    }
}

class SovereignStateStore(rootDir: File?) {
    private val portfolioStore = rootDir?.let { AsyncAtomicJsonStore(File(it, "portfolio-state.json")) }
    private val brainStore = rootDir?.let { AsyncAtomicJsonStore(File(it, "engine-brain-state.json")) }
    private val apiConfigStore = rootDir?.let { AsyncAtomicJsonStore(File(it, "api-config.json")) }
    val ndjsonLog: PersistentNdjsonLog? = rootDir?.let { PersistentNdjsonLog(File(it, "logs/execution-log.ndjson")) }

    fun loadApiConfig(): ApiCredentialsConfig {
        val raw = apiConfigStore?.readSync() ?: return ApiCredentialsConfig()
        val obj = MiniJson.parse(raw)?.asObj() ?: return ApiCredentialsConfig()
        return ApiCredentialsConfig(
            apiKey = obj["apiKey"]?.asStr("") ?: "",
            apiSecret = obj["apiSecret"]?.asStr("") ?: "",
            paperTrading = obj["paperTrading"]?.asBool(true) ?: true,
        )
    }

    fun saveApiConfig(config: ApiCredentialsConfig) {
        val json = buildString(128) {
            append("{\"apiKey\":").append(MiniJson.escape(config.apiKey.trim()))
            append(",\"apiSecret\":").append(MiniJson.escape(config.apiSecret.trim()))
            append(",\"paperTrading\":").append(config.paperTrading)
            append('}')
        }
        apiConfigStore?.enqueueWrite(json, immediate = true)
    }

    fun loadPortfolio(): PersistedPortfolioV2? {
        val raw = portfolioStore?.readSync() ?: return null
        val obj = MiniJson.parse(raw)?.asObj() ?: return null
        val positions = obj["positions"]?.asArr()?.mapNotNull { item ->
            val p = item.asObj() ?: return@mapNotNull null
            val sym = p["symbol"]?.asStr() ?: return@mapNotNull null
            val qty = p["quantity"]?.asDouble() ?: return@mapNotNull null
            val avg = p["avgEntryPrice"]?.asDouble() ?: return@mapNotNull null
            ExitPositionState(
                symbol = sym,
                baseAsset = p["baseAsset"]?.asStr(sym.substringBefore('/')) ?: sym.substringBefore('/'),
                quantity = qty,
                avgEntryPrice = avg,
                totalCostUsdt = p["totalCostUsdt"]?.asDouble(qty * avg) ?: (qty * avg),
                openedAtMs = p["openedAtMs"]?.asLong() ?: 0L,
                highestPrice = p["highestPrice"]?.asDouble(avg) ?: avg,
                breakevenLocked = p["breakevenLocked"]?.asBool(false) ?: false,
                slPctAtEntry = p["slPctAtEntry"]?.asDouble(0.0024) ?: 0.0024,
                entryAtrBps = p["entryAtrBps"]?.asDouble(),
                maxAdverseExcursionBps = p["maxAdverseExcursionBps"]?.asDouble(0.0) ?: 0.0,
                entryMode = EntryRegimeMode.CONTINUUM,
                waveHighProfitFloorRatio = p["waveHighProfitFloorRatio"]?.asDouble(),
                exitStageLabel = p["exitStageLabel"]?.asStr(),
                pyramidCount = p["pyramidCount"]?.asInt(0) ?: 0,
                trancheCount = p["trancheCount"]?.asInt(1) ?: 1,
                lastTrancheEntryPrice = p["lastTrancheEntryPrice"]?.asDouble(avg) ?: avg,
            )
        } ?: emptyList()

        val closedTrades = obj["closedTrades"]?.asArr()?.mapNotNull { item ->
            val c = item.asObj() ?: return@mapNotNull null
            ClosedTradeStat(
                pnlRatio = c["pnlRatio"]?.asDouble() ?: return@mapNotNull null,
                timestampMs = c["timestampMs"]?.asLong() ?: 0L,
            )
        } ?: emptyList()

        return PersistedPortfolioV2(
            version = obj["version"]?.asInt(2) ?: 2,
            initialCapitalUsdt = obj["initialCapitalUsdt"]?.asDouble(SovereignConfig.DEFAULT_PAPER_BALANCE_USDT)
                ?: SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
            usdtBalance = obj["usdtBalance"]?.asDouble(SovereignConfig.DEFAULT_PAPER_BALANCE_USDT)
                ?: SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
            freeUsdt = obj["freeUsdt"]?.asDouble(SovereignConfig.DEFAULT_PAPER_BALANCE_USDT)
                ?: SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
            lockedOrderUsdt = obj["lockedOrderUsdt"]?.asDouble(0.0) ?: 0.0,
            peakEquityUsdt = obj["peakEquityUsdt"]?.asDouble(SovereignConfig.DEFAULT_PAPER_BALANCE_USDT)
                ?: SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
            realizedPnlUsdt = obj["realizedPnlUsdt"]?.asDouble(0.0) ?: 0.0,
            realizedEquityHwmUsdt = obj["realizedEquityHwmUsdt"]?.asDouble(SovereignConfig.DEFAULT_PAPER_BALANCE_USDT)
                ?: SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
            lockedProfitFloorUsdt = obj["lockedProfitFloorUsdt"]?.asDouble(9.70) ?: 9.70,
            consecutiveLossStreak = obj["consecutiveLossStreak"]?.asInt(0) ?: 0,
            lastLossAtMs = obj["lastLossAtMs"]?.asLong(0L) ?: 0L,
            tradeCount = obj["tradeCount"]?.asInt(0) ?: 0,
            circuitBreakerTriggered = obj["circuitBreakerTriggered"]?.asBool(false) ?: false,
            positions = positions,
            closedTrades = closedTrades,
            totalOrdersPlaced = obj["totalOrdersPlaced"]?.asInt(0) ?: 0,
            totalFilledOrders = obj["totalFilledOrders"]?.asInt(0) ?: 0,
            totalAdverseCancels = obj["totalAdverseCancels"]?.asInt(0) ?: 0,
            totalStaleCancels = obj["totalStaleCancels"]?.asInt(0) ?: 0,
            totalBenignRequotes = obj["totalBenignRequotes"]?.asInt(0) ?: 0,
            totalSlippageBpsSum = obj["totalSlippageBpsSum"]?.asDouble(0.0) ?: 0.0,
        )
    }

    fun savePortfolio(p: PersistedPortfolioV2, immediate: Boolean = false) {
        val json = buildString(1024) {
            append("{\"version\":").append(p.version)
            append(",\"initialCapitalUsdt\":").append(MiniJson.fmtNum(p.initialCapitalUsdt))
            append(",\"usdtBalance\":").append(MiniJson.fmtNum(p.usdtBalance))
            append(",\"freeUsdt\":").append(MiniJson.fmtNum(p.freeUsdt))
            append(",\"lockedOrderUsdt\":").append(MiniJson.fmtNum(p.lockedOrderUsdt))
            append(",\"peakEquityUsdt\":").append(MiniJson.fmtNum(p.peakEquityUsdt))
            append(",\"realizedPnlUsdt\":").append(MiniJson.fmtNum(p.realizedPnlUsdt))
            append(",\"realizedEquityHwmUsdt\":").append(MiniJson.fmtNum(p.realizedEquityHwmUsdt))
            append(",\"lockedProfitFloorUsdt\":").append(MiniJson.fmtNum(p.lockedProfitFloorUsdt))
            append(",\"consecutiveLossStreak\":").append(p.consecutiveLossStreak)
            append(",\"lastLossAtMs\":").append(p.lastLossAtMs)
            append(",\"tradeCount\":").append(p.tradeCount)
            append(",\"circuitBreakerTriggered\":").append(p.circuitBreakerTriggered)
            append(",\"totalOrdersPlaced\":").append(p.totalOrdersPlaced)
            append(",\"totalFilledOrders\":").append(p.totalFilledOrders)
            append(",\"totalAdverseCancels\":").append(p.totalAdverseCancels)
            append(",\"totalStaleCancels\":").append(p.totalStaleCancels)
            append(",\"totalBenignRequotes\":").append(p.totalBenignRequotes)
            append(",\"totalSlippageBpsSum\":").append(MiniJson.fmtNum(p.totalSlippageBpsSum))
            append(",\"positions\":[")
            p.positions.forEachIndexed { idx, pos ->
                if (idx > 0) append(',')
                append("{\"symbol\":").append(MiniJson.escape(pos.symbol))
                append(",\"baseAsset\":").append(MiniJson.escape(pos.baseAsset))
                append(",\"quantity\":").append(MiniJson.fmtNum(pos.quantity))
                append(",\"avgEntryPrice\":").append(MiniJson.fmtNum(pos.avgEntryPrice))
                append(",\"totalCostUsdt\":").append(MiniJson.fmtNum(pos.totalCostUsdt))
                append(",\"openedAtMs\":").append(pos.openedAtMs)
                append(",\"highestPrice\":").append(MiniJson.fmtNum(pos.highestPrice))
                append(",\"breakevenLocked\":").append(pos.breakevenLocked)
                append(",\"slPctAtEntry\":").append(MiniJson.fmtNum(pos.slPctAtEntry))
                append(",\"maxAdverseExcursionBps\":").append(MiniJson.fmtNum(pos.maxAdverseExcursionBps))
                if (pos.waveHighProfitFloorRatio != null) {
                    append(",\"waveHighProfitFloorRatio\":").append(MiniJson.fmtNum(pos.waveHighProfitFloorRatio))
                }
                if (pos.exitStageLabel != null) {
                    append(",\"exitStageLabel\":").append(MiniJson.escape(pos.exitStageLabel))
                }
                append(",\"pyramidCount\":").append(pos.pyramidCount)
                append(",\"trancheCount\":").append(pos.trancheCount)
                append(",\"lastTrancheEntryPrice\":").append(MiniJson.fmtNum(pos.lastTrancheEntryPrice))
                append('}')
            }
            append("],\"closedTrades\":[")
            p.closedTrades.forEachIndexed { idx, c ->
                if (idx > 0) append(',')
                append("{\"pnlRatio\":").append(MiniJson.fmtNum(c.pnlRatio))
                append(",\"timestampMs\":").append(c.timestampMs).append('}')
            }
            append("]}")
        }
        portfolioStore?.enqueueWrite(json, immediate = immediate)
    }

    fun loadBrainBundle(): PersistedEngineBrainBundle? {
        val raw = brainStore?.readSync() ?: return null
        val obj = MiniJson.parse(raw)?.asObj() ?: return null
        val brainObj = obj["bayesianBrain"]?.asObj() ?: return null
        val readObj = obj["readiness"]?.asObj() ?: return null
        val lockObj = obj["profitLock"]?.asObj() ?: return null
        val sessObj = obj["sessionRatchet"]?.asObj() ?: return null
        val waveObj = obj["activeWaveMeta"]?.asObj()

        val diagObj = brainObj["lastDiagnostics"]?.asObj()
        val regimeStr = brainObj["currentRegime"]?.asStr("RANGING") ?: "RANGING"
        val regime = runCatching { SupervisorRegime.valueOf(regimeStr) }.getOrDefault(SupervisorRegime.RANGING)

        val beliefsList = brainObj["beliefs"]?.asArr()?.map { it.asDouble() } ?: listOf(0.25, 0.65, 0.10)
        val diag = diagObj?.let { d ->
            BayesianBrainDiagnostics(
                beliefs = BayesianBeliefs(
                    trending = beliefsList.getOrElse(0) { 0.25 },
                    ranging = beliefsList.getOrElse(1) { 0.65 },
                    toxicHalt = beliefsList.getOrElse(2) { 0.10 },
                ),
                regime = regime,
                bayesianSurprise = d["bayesianSurprise"]?.asDouble(0.0) ?: 0.0,
                klSurprise = d["klSurprise"]?.asDouble(0.0) ?: 0.0,
                innovationSurprise = d["innovationSurprise"]?.asDouble(0.0) ?: 0.0,
                uncertainty = d["uncertainty"]?.asDouble(0.1) ?: 0.1,
                orderflowEntropy = d["orderflowEntropy"]?.asDouble(1.0) ?: 1.0,
                liquidityVacuum = d["liquidityVacuum"]?.asDouble(0.0) ?: 0.0,
                compositeToxicity = d["compositeToxicity"]?.asDouble(0.0) ?: 0.0,
                edgeMean = d["edgeMean"]?.asDouble(0.0) ?: 0.0,
                edgeStd = d["edgeStd"]?.asDouble(0.5) ?: 0.5,
                edgeScore = d["edgeScore"]?.asDouble(0.0) ?: 0.0,
                rlsUpdatesCount = brainObj["rlsUpdatesCount"]?.asInt(0) ?: 0,
            )
        }

        val brainState = PersistedBayesianBrainState(
            version = brainObj["version"]?.asInt(1) ?: 1,
            theta = brainObj["theta"]?.asArr()?.map { it.asDouble() } ?: return null,
            covP = brainObj["covP"]?.asArr()?.map { it.asDouble() } ?: return null,
            beliefs = beliefsList,
            currentRegime = regime,
            rlsUpdatesCount = brainObj["rlsUpdatesCount"]?.asInt(0) ?: 0,
            lastDiagnostics = diag,
        )

        val readiness = PersistedReadinessState(
            version = readObj["version"]?.asInt(1) ?: 1,
            markout5sBpsHistory = readObj["markout5sBpsHistory"]?.asArr()?.map { it.asDouble() } ?: emptyList(),
            closedTrades = readObj["closedTrades"]?.asArr()?.mapNotNull { el ->
                val t = el.asObj() ?: return@mapNotNull null
                ClosedTradeMetric(
                    profitUsdt = t["profitUsdt"]?.asDouble() ?: 0.0,
                    profitRatio = t["profitRatio"]?.asDouble() ?: 0.0,
                    feeUsdt = t["feeUsdt"]?.asDouble() ?: 0.0,
                    notionalUsdt = t["notionalUsdt"]?.asDouble() ?: 0.0,
                    timestampMs = t["timestampMs"]?.asLong() ?: 0L,
                )
            } ?: emptyList(),
            maxDrawdownPct = readObj["maxDrawdownPct"]?.asDouble(0.0) ?: 0.0,
            accountingMismatchCount = readObj["accountingMismatchCount"]?.asInt(0) ?: 0,
        )

        val profitLock = ProfitLockState(
            initialCapitalUsdt = lockObj["initialCapitalUsdt"]?.asDouble(10.0) ?: 10.0,
            realizedEquityHwmUsdt = lockObj["realizedEquityHwmUsdt"]?.asDouble(10.0) ?: 10.0,
            lockedProfitFloorUsdt = lockObj["lockedProfitFloorUsdt"]?.asDouble(9.70) ?: 9.70,
            consecutiveLossStreak = lockObj["consecutiveLossStreak"]?.asInt(0) ?: 0,
            lastLossAtMs = lockObj["lastLossAtMs"]?.asLong(0L) ?: 0L,
        )

        val cooldowns = LinkedHashMap<String, PostExitCooldownRecord>()
        obj["postExitCooldowns"]?.asObj()?.forEach { (sym, v) ->
            val rec = v.asObj() ?: return@forEach
            cooldowns[sym] = PostExitCooldownRecord(
                closedAtMs = rec["closedAtMs"]?.asLong(0L) ?: 0L,
                pnlRatio = rec["pnlRatio"]?.asDouble(0.0) ?: 0.0,
            )
        }

        return PersistedEngineBrainBundle(
            version = obj["version"]?.asInt(1) ?: 1,
            savedAtMs = obj["savedAtMs"]?.asLong(0L) ?: 0L,
            ewmaRealizedEdgeBps = obj["ewmaRealizedEdgeBps"]?.asDouble(0.0) ?: 0.0,
            bayesianBrain = brainState,
            readiness = readiness,
            profitLock = profitLock,
            sessionRatchet = SessionRatchetBundle(
                sessionStartEquityUsdt = sessObj["sessionStartEquityUsdt"]?.asDouble(10.0) ?: 10.0,
                sessionRealizedPeakPnlUsdt = sessObj["sessionRealizedPeakPnlUsdt"]?.asDouble(0.0) ?: 0.0,
                sessionHwmDayUtc = sessObj["sessionHwmDayUtc"]?.asStr("") ?: "",
                harvestModeActive = sessObj["harvestModeActive"]?.asBool(false) ?: false,
                sessionTradesCount = sessObj["sessionTradesCount"]?.asInt(0) ?: 0,
            ),
            activeWaveMeta = ActiveWaveMetaBundle(
                waveWins = waveObj?.get("waveWins")?.asInt(0) ?: 0,
                waveLosses = waveObj?.get("waveLosses")?.asInt(0) ?: 0,
                pyramidsCount = waveObj?.get("pyramidsCount")?.asInt(0) ?: 0,
                lastClosedSymbol = waveObj?.get("lastClosedSymbol")?.asStr()?.takeIf { it.isNotEmpty() },
                lastClosedAtMs = waveObj?.get("lastClosedAtMs")?.asLong(0L) ?: 0L,
                lastRotationTag = waveObj?.get("lastRotationTag")?.asStr()?.takeIf { it.isNotEmpty() },
            ),
            postExitCooldowns = cooldowns,
        )
    }

    fun saveBrainBundle(bundle: PersistedEngineBrainBundle, immediate: Boolean = false) {
        val json = buildString(2048) {
            append("{\"version\":").append(bundle.version)
            append(",\"savedAtMs\":").append(bundle.savedAtMs)
            append(",\"ewmaRealizedEdgeBps\":").append(MiniJson.fmtNum(bundle.ewmaRealizedEdgeBps))

            val b = bundle.bayesianBrain
            append(",\"bayesianBrain\":{\"version\":").append(b.version)
            append(",\"theta\":[")
            b.theta.forEachIndexed { idx, v -> if (idx > 0) append(','); append(MiniJson.fmtNum(v)) }
            append("],\"covP\":[")
            b.covP.forEachIndexed { idx, v -> if (idx > 0) append(','); append(MiniJson.fmtNum(v)) }
            append("],\"beliefs\":[")
            b.beliefs.forEachIndexed { idx, v -> if (idx > 0) append(','); append(MiniJson.fmtNum(v)) }
            append("],\"currentRegime\":").append(MiniJson.escape(b.currentRegime.name))
            append(",\"rlsUpdatesCount\":").append(b.rlsUpdatesCount)
            b.lastDiagnostics?.let { d ->
                append(",\"lastDiagnostics\":{")
                append("\"bayesianSurprise\":").append(MiniJson.fmtNum(d.bayesianSurprise))
                append(",\"klSurprise\":").append(MiniJson.fmtNum(d.klSurprise))
                append(",\"innovationSurprise\":").append(MiniJson.fmtNum(d.innovationSurprise))
                append(",\"uncertainty\":").append(MiniJson.fmtNum(d.uncertainty))
                append(",\"orderflowEntropy\":").append(MiniJson.fmtNum(d.orderflowEntropy))
                append(",\"liquidityVacuum\":").append(MiniJson.fmtNum(d.liquidityVacuum))
                append(",\"compositeToxicity\":").append(MiniJson.fmtNum(d.compositeToxicity))
                append(",\"edgeMean\":").append(MiniJson.fmtNum(d.edgeMean))
                append(",\"edgeStd\":").append(MiniJson.fmtNum(d.edgeStd))
                append(",\"edgeScore\":").append(MiniJson.fmtNum(d.edgeScore))
                append('}')
            }
            append('}')

            val r = bundle.readiness
            append(",\"readiness\":{\"version\":").append(r.version)
            append(",\"markout5sBpsHistory\":[")
            r.markout5sBpsHistory.forEachIndexed { idx, v -> if (idx > 0) append(','); append(MiniJson.fmtNum(v)) }
            append("],\"closedTrades\":[")
            r.closedTrades.forEachIndexed { idx, tr ->
                if (idx > 0) append(',')
                append("{\"profitUsdt\":").append(MiniJson.fmtNum(tr.profitUsdt))
                append(",\"profitRatio\":").append(MiniJson.fmtNum(tr.profitRatio))
                append(",\"feeUsdt\":").append(MiniJson.fmtNum(tr.feeUsdt))
                append(",\"notionalUsdt\":").append(MiniJson.fmtNum(tr.notionalUsdt))
                append(",\"timestampMs\":").append(tr.timestampMs).append('}')
            }
            append("],\"maxDrawdownPct\":").append(MiniJson.fmtNum(r.maxDrawdownPct))
            append(",\"accountingMismatchCount\":").append(r.accountingMismatchCount).append('}')

            val pl = bundle.profitLock
            append(",\"profitLock\":{\"initialCapitalUsdt\":").append(MiniJson.fmtNum(pl.initialCapitalUsdt))
            append(",\"realizedEquityHwmUsdt\":").append(MiniJson.fmtNum(pl.realizedEquityHwmUsdt))
            append(",\"lockedProfitFloorUsdt\":").append(MiniJson.fmtNum(pl.lockedProfitFloorUsdt))
            append(",\"consecutiveLossStreak\":").append(pl.consecutiveLossStreak)
            append(",\"lastLossAtMs\":").append(pl.lastLossAtMs).append('}')

            val sr = bundle.sessionRatchet
            append(",\"sessionRatchet\":{\"sessionStartEquityUsdt\":").append(MiniJson.fmtNum(sr.sessionStartEquityUsdt))
            append(",\"sessionRealizedPeakPnlUsdt\":").append(MiniJson.fmtNum(sr.sessionRealizedPeakPnlUsdt))
            append(",\"sessionHwmDayUtc\":").append(MiniJson.escape(sr.sessionHwmDayUtc))
            append(",\"harvestModeActive\":").append(sr.harvestModeActive)
            append(",\"sessionTradesCount\":").append(sr.sessionTradesCount).append('}')

            val w = bundle.activeWaveMeta
            append(",\"activeWaveMeta\":{\"waveWins\":").append(w.waveWins)
            append(",\"waveLosses\":").append(w.waveLosses)
            append(",\"pyramidsCount\":").append(w.pyramidsCount)
            append(",\"lastClosedSymbol\":").append(MiniJson.escape(w.lastClosedSymbol ?: ""))
            append(",\"lastClosedAtMs\":").append(w.lastClosedAtMs)
            append(",\"lastRotationTag\":").append(MiniJson.escape(w.lastRotationTag ?: "")).append('}')

            append(",\"postExitCooldowns\":{")
            var firstCd = true
            for ((sym, rec) in bundle.postExitCooldowns) {
                if (!firstCd) append(',')
                firstCd = false
                append(MiniJson.escape(sym)).append(":{\"closedAtMs\":").append(rec.closedAtMs)
                append(",\"pnlRatio\":").append(MiniJson.fmtNum(rec.pnlRatio)).append('}')
            }
            append("}}")
        }
        brainStore?.enqueueWrite(json, immediate = immediate)
    }

    fun flushAll() {
        portfolioStore?.flushNowSync()
        brainStore?.flushNowSync()
        apiConfigStore?.flushNowSync()
        ndjsonLog?.flushNowSync()
    }

    fun close() {
        portfolioStore?.close()
        brainStore?.close()
        apiConfigStore?.close()
        ndjsonLog?.close()
    }
}
