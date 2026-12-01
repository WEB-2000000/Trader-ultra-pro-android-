package com.sovereign.protocol.core

import com.sovereign.protocol.config.SovereignConfig

/**
 * Invariant 5: Zero-Allocation 256-Slot Primitive Execution Log Ring Buffer.
 * Hot-path writes touch ONLY pre-allocated LongArray / IntArray / DoubleArray slots.
 * UI & NDJSON projection happens strictly off the hot path on 250ms Snapshot cadence.
 */
class ExecutionLogRingBuffer {
    companion object {
        const val CAPACITY: Int = 256

        const val SIDE_BUY: Int = 0
        const val SIDE_SELL: Int = 1

        const val ORDER_LIMIT_MAKER: Int = 0
        const val ORDER_COLLAR_IOC: Int = 1

        const val ACTION_QUOTE_PLACED: Int = 0
        const val ACTION_BUY_FILLED: Int = 1
        const val ACTION_TP0_PLACED: Int = 2
        const val ACTION_EXIT_FILLED: Int = 3
        const val ACTION_ADVERSE_CANCEL: Int = 4
        const val ACTION_STALE_CANCEL: Int = 5
        const val ACTION_BENIGN_REQUOTE: Int = 6
        const val ACTION_EXIT_REQUOTE: Int = 7
        const val ACTION_TOPUP_PLACED: Int = 8
        const val ACTION_CIRCUIT_BREAKER: Int = 9
        const val ACTION_DWARF_RECYCLE: Int = 10
        const val ACTION_HARVEST_LOCK: Int = 11

        const val SUB_NONE: Int = 0
        const val SUB_CANCEL_LEAD: Int = 1
        const val SUB_CANCEL_HAZARD: Int = 2
        const val SUB_CANCEL_SPOOF: Int = 3
        const val SUB_CANCEL_FLOW_FLIP: Int = 4
        const val SUB_CANCEL_QUEUE: Int = 5
        const val SUB_CANCEL_SPREAD: Int = 6
        const val SUB_CANCEL_TTL: Int = 7

        val ACTION_LABELS: Array<String> = arrayOf(
            "QUOTE_PLACED",
            "BUY_FILLED",
            "TP0_PLACED",
            "EXIT_FILLED",
            "ADVERSE_CANCEL",
            "STALE_CANCEL",
            "BENIGN_REQUOTE",
            "EXIT_REQUOTE",
            "TOPUP_PLACED",
            "CIRCUIT_BREAKER",
            "DWARF_RECYCLE",
            "HARVEST_LOCK",
        )
    }

    private val seqIds: LongArray = LongArray(CAPACITY)
    private val timestampsMs: LongArray = LongArray(CAPACITY)
    private val symbolIndices: IntArray = IntArray(CAPACITY)
    private val sides: IntArray = IntArray(CAPACITY)
    private val orderTypes: IntArray = IntArray(CAPACITY)
    private val actionCodes: IntArray = IntArray(CAPACITY)
    private val subCodes: IntArray = IntArray(CAPACITY)
    private val prices: DoubleArray = DoubleArray(CAPACITY)
    private val quantities: DoubleArray = DoubleArray(CAPACITY)
    private val profitUsdts: DoubleArray = DoubleArray(CAPACITY)
    private val profitPcts: DoubleArray = DoubleArray(CAPACITY)
    private val feeUsdts: DoubleArray = DoubleArray(CAPACITY)
    private val reasonMetricsBps: DoubleArray = DoubleArray(CAPACITY)

    private var writeCursor: Int = 0
    private var totalCount: Long = 0L

    fun recordHot(
        timestampMs: Long,
        symbolIndex: Int,
        side: Int,
        orderType: Int,
        actionCode: Int,
        price: Double,
        quantity: Double,
        profitUsdt: Double = 0.0,
        profitPct: Double = 0.0,
        feeUsdt: Double = 0.0,
        metricBps: Double = 0.0,
        subCode: Int = SUB_NONE,
    ): Long {
        val seq = ++totalCount
        val slot = writeCursor
        seqIds[slot] = seq
        timestampsMs[slot] = timestampMs
        symbolIndices[slot] = symbolIndex.coerceIn(0, SovereignConfig.PAIR_COUNT - 1)
        sides[slot] = side
        orderTypes[slot] = orderType
        actionCodes[slot] = actionCode.coerceIn(0, ACTION_LABELS.size - 1)
        subCodes[slot] = subCode
        prices[slot] = price
        quantities[slot] = quantity
        profitUsdts[slot] = profitUsdt
        profitPcts[slot] = profitPct
        feeUsdts[slot] = feeUsdt
        reasonMetricsBps[slot] = metricBps

        writeCursor = (slot + 1) and (CAPACITY - 1) // CAPACITY == 256 power-of-2 mask
        return seq
    }

    fun getTotalWritten(): Long = totalCount

    /**
     * Off-hot-path UI snapshot read returning the most recent entry without allocating a list.
     */
    fun readLatestSnapshot(): ExecutionLogUiEntry? {
        if (totalCount <= 0L) return null
        val idx = (writeCursor - 1) and (CAPACITY - 1)
        return buildUiEntry(idx)
    }

    /**
     * Off-hot-path UI snapshot read returning newest-first entries (up to [limit]).
     */
    fun readRecentSnapshots(limit: Int = 40): List<ExecutionLogUiEntry> {
        val count = minOf(totalCount, CAPACITY.toLong()).toInt().coerceAtMost(limit)
        if (count <= 0) return emptyList()
        val list = ArrayList<ExecutionLogUiEntry>(count)
        for (i in 0 until count) {
            val idx = (writeCursor - 1 - i) and (CAPACITY - 1)
            list.add(buildUiEntry(idx))
        }
        return list
    }

    private fun buildUiEntry(idx: Int): ExecutionLogUiEntry {
        val act = actionCodes[idx]
        val sub = subCodes[idx]
        val symIdx = symbolIndices[idx]
        val orderTypeStr = if (orderTypes[idx] == ORDER_COLLAR_IOC) "COLLAR_IOC" else "LIMIT_MAKER"
        val sideStr = if (sides[idx] == SIDE_SELL) "SELL" else "BUY"
        val metric = reasonMetricsBps[idx]
        val actionName = ACTION_LABELS[act]
        val detail = when (act) {
            ACTION_QUOTE_PLACED -> "Resting 0% LIMIT_MAKER Bid @ ${formatCompact(prices[idx])}"
            ACTION_BUY_FILLED -> "Spot 1x Filled Qty=${formatQty(quantities[idx])} @ ${formatCompact(prices[idx])}"
            ACTION_TP0_PLACED -> "Pre-Positioned TP0 Trap (+${String.format(java.util.Locale.US, "%.1f", metric)} bps)"
            ACTION_EXIT_FILLED -> "Closed @ ${formatCompact(prices[idx])} (${String.format(java.util.Locale.US, "%+.2f", profitPcts[idx])}%)"
            ACTION_ADVERSE_CANCEL -> when (sub) {
                SUB_CANCEL_LEAD -> "0% Lead Escape (${String.format(java.util.Locale.US, "%+.1f", metric)} bps)"
                SUB_CANCEL_HAZARD -> "0% Toxic Hazard Pull (hBuy=${String.format(java.util.Locale.US, "%.2f", metric)})"
                SUB_CANCEL_SPOOF -> "0% Spoof Evict (score=${String.format(java.util.Locale.US, "%.2f", metric)})"
                SUB_CANCEL_QUEUE -> "0% Queue Collapse (${String.format(java.util.Locale.US, "%.0f", metric.coerceIn(0.0, 100.0))}% depth)"
                SUB_CANCEL_FLOW_FLIP -> "0% Adverse Flow Flip (OFI=${String.format(java.util.Locale.US, "%+.2f", metric)})"
                else -> "0% Early Toxic/Lead Evict (${String.format(java.util.Locale.US, "%+.1f", metric)} bps)"
            }
            ACTION_STALE_CANCEL -> when (sub) {
                SUB_CANCEL_SPREAD -> "Spread Compression (< 2t: ${String.format(java.util.Locale.US, "%.1f", metric)}t)"
                else -> "0% Calm TTL Expiry (${String.format(java.util.Locale.US, "%.0f", kotlin.math.max(0.0, metric))}ms)"
            }
            ACTION_BENIGN_REQUOTE -> "Queue Preemption / Benign Refresh"
            ACTION_EXIT_REQUOTE -> "Monotonic Maker Exit Ratchet @ ${formatCompact(prices[idx])}"
            ACTION_TOPUP_PLACED -> "Dwarf Top-Up Bid @ ${formatCompact(prices[idx])}"
            ACTION_CIRCUIT_BREAKER -> "3.00% Equity DD Collar Protection"
            ACTION_DWARF_RECYCLE -> "Dwarf Fast-Recycle (+${String.format(java.util.Locale.US, "%.1f", metric)} bps)"
            else -> "Harvest 1-Slot Ratchet Guard"
        }
        return ExecutionLogUiEntry(
            id = "tx-${seqIds[idx]}",
            seq = seqIds[idx],
            symbol = SovereignConfig.TRADING_PAIRS[symIdx],
            side = sideStr,
            orderType = orderTypeStr,
            action = actionName,
            detail = detail,
            timestampMs = timestampsMs[idx],
            price = prices[idx],
            quantity = quantities[idx],
            profitUsdt = profitUsdts[idx],
            profitPct = profitPcts[idx],
            feeUsdt = feeUsdts[idx],
        )
    }

    fun clear() {
        writeCursor = 0
        totalCount = 0L
        seqIds.fill(0L)
        subCodes.fill(SUB_NONE)
    }

    private fun formatCompact(v: Double): String = when {
        v >= 1000.0 -> String.format(java.util.Locale.US, "$%.2f", v)
        v >= 10.0 -> String.format(java.util.Locale.US, "$%.3f", v)
        v >= 0.1 -> String.format(java.util.Locale.US, "$%.4f", v)
        else -> String.format(java.util.Locale.US, "$%.6f", v)
    }

    private fun formatQty(v: Double): String = String.format(java.util.Locale.US, "%.5f", v)
}

data class ExecutionLogUiEntry(
    val id: String,
    val seq: Long,
    val symbol: String,
    val side: String,
    val orderType: String,
    val action: String,
    val detail: String,
    val timestampMs: Long,
    val price: Double,
    val quantity: Double,
    val profitUsdt: Double,
    val profitPct: Double,
    val feeUsdt: Double,
)
