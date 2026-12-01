package com.sovereign.protocol.engine

import com.sovereign.protocol.config.SovereignConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Zero-allocation JNI bridge to the C++20 / ARM64 NEON Unified Monolithic Kernel (libsovereign_kernel.so).
 * Gracefully degrades on host JVM unit-test environments where the Android NDK .so is unavailable.
 */
class NativeKernelBridge(
    initialCapitalUsdt: Double = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT,
) : AutoCloseable {

    companion object {
        const val ACTION_NONE = 0
        const val ACTION_PLACE_MAKER_BUY = 1
        const val ACTION_MODIFY_MAKER_BUY = 2
        const val ACTION_CANCEL_BUY = 3
        const val ACTION_PLACE_MAKER_SELL = 4
        const val ACTION_MODIFY_MAKER_SELL = 5
        const val ACTION_COLLAR_IOC_EXIT = 6

        const val REGIME_BENIGN = 0
        const val REGIME_TRANSIENT_EXPLOIT = 1
        const val REGIME_TOXIC_AVALANCHE = 2

        private const val DIRECT_BUF_CAP = 8192
        private const val N = SovereignConfig.PAIR_COUNT

        val isLibraryLoaded: Boolean = try {
            System.loadLibrary("sovereign_kernel")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }

        fun regimeName(code: Int): String = when (code) {
            REGIME_TRANSIENT_EXPLOIT -> "EXPLOIT"
            REGIME_TOXIC_AVALANCHE -> "AVALANCHE"
            else -> "BENIGN"
        }

        fun actionName(code: Int): String = when (code) {
            ACTION_PLACE_MAKER_BUY -> "MAKER_BUY"
            ACTION_MODIFY_MAKER_BUY -> "MOD_BUY"
            ACTION_CANCEL_BUY -> "CXL_BUY"
            ACTION_PLACE_MAKER_SELL -> "MAKER_SELL"
            ACTION_MODIFY_MAKER_SELL -> "MOD_SELL"
            ACTION_COLLAR_IOC_EXIT -> "COLLAR_IOC"
            else -> "NONE"
        }
    }

    private var nativeHandle: Long = if (isLibraryLoaded) {
        nativeCreateKernel(initialCapitalUsdt)
    } else {
        0L
    }

    val isAvailable: Boolean
        get() = isLibraryLoaded && nativeHandle != 0L

    // Pre-allocated off-heap DirectByteBuffer & flat primitive telemetry buffers (zero hot-path alloc)
    private val directBuf: ByteBuffer = ByteBuffer.allocateDirect(DIRECT_BUF_CAP).order(ByteOrder.nativeOrder())
    private val scalarOut = DoubleArray(13)
    private val longOut = LongArray(10)
    private val symDoubleOut = DoubleArray(N * 10)
    private val symIntOut = IntArray(N * 4)

    fun resetPaper(initialCapitalUsdt: Double = SovereignConfig.DEFAULT_PAPER_BALANCE_USDT) {
        val h = nativeHandle
        if (h != 0L) nativeResetPaper(h, initialCapitalUsdt)
    }

    fun setEngineFlags(halted: Boolean, paperTrading: Boolean, forceTrade: Boolean, warmupActive: Boolean) {
        val h = nativeHandle
        if (h != 0L) nativeSetEngineFlags(h, halted, paperTrading, forceTrade, warmupActive)
    }

    fun resetCircuitBreaker() {
        val h = nativeHandle
        if (h != 0L) nativeResetCircuitBreaker(h)
    }

    fun setSymbolRules(symIdx: Int, tickSize: Double, stepSize: Double, minNotional: Double) {
        val h = nativeHandle
        if (h != 0L && symIdx in 0 until N) {
            nativeSetSymbolRules(h, symIdx, tickSize, stepSize, minNotional)
        }
    }

    fun setOwnOrder(symIdx: Int, bidPx: Double, bidQty: Double, askPx: Double, askQty: Double) {
        val h = nativeHandle
        if (h != 0L && symIdx in 0 until N) {
            nativeSetOwnOrder(h, symIdx, bidPx, bidQty, askPx, askQty)
        }
    }

    fun processRawFrame(bytes: ByteArray, length: Int, nowNs: Long): Int {
        val h = nativeHandle
        if (h == 0L || length <= 0 || length > DIRECT_BUF_CAP) return ACTION_NONE
        directBuf.clear()
        directBuf.put(bytes, 0, length)
        directBuf.flip()
        return nativeProcessDirectBuffer(h, directBuf, length, nowNs)
    }

    fun processDirectFrame(
        bytes: ByteArray,
        length: Int,
        nowNs: Long,
        outLong: LongArray,
        outDouble: DoubleArray,
        outDealPx: DoubleArray,
        outDealQty: DoubleArray,
        outDealBuy: IntArray,
    ): Int {
        val h = nativeHandle
        if (h == 0L || length <= 0 || length > DIRECT_BUF_CAP) {
            outLong[0] = 0L
            outLong[1] = -1L
            return ACTION_NONE
        }
        directBuf.clear()
        directBuf.put(bytes, 0, length)
        directBuf.flip()
        return nativeProcessDirectFrame(
            h,
            directBuf,
            length,
            nowNs,
            outLong,
            outDouble,
            outDealPx,
            outDealQty,
            outDealBuy,
        )
    }

    fun processDirectBuffer(buf: ByteBuffer, length: Int, nowNs: Long): Int {
        val h = nativeHandle
        if (h == 0L || length <= 0 || !buf.isDirect) return ACTION_NONE
        return nativeProcessDirectBuffer(h, buf, length, nowNs)
    }

    fun onMexcBook(
        symIdx: Int,
        bidPx: Double,
        bidQty: Double,
        askPx: Double,
        askQty: Double,
        nowNs: Long,
    ): Int {
        val h = nativeHandle
        if (h == 0L || symIdx !in 0 until N) return ACTION_NONE
        return nativeOnMexcBook(h, symIdx, bidPx, bidQty, askPx, askQty, nowNs)
    }

    fun onBinanceBook(
        symIdx: Int,
        bidPx: Double,
        bidQty: Double,
        askPx: Double,
        askQty: Double,
        nowNs: Long,
    ) {
        val h = nativeHandle
        if (h == 0L || symIdx !in 0 until N) return
        nativeOnBinanceBook(h, symIdx, bidPx, bidQty, askPx, askQty, nowNs)
    }

    fun onTrade(
        symIdx: Int,
        price: Double,
        qty: Double,
        isBuyAggressor: Boolean,
        isBinance: Boolean,
        nowNs: Long,
    ) {
        val h = nativeHandle
        if (h == 0L || symIdx !in 0 until N) return
        nativeOnTrade(h, symIdx, price, qty, isBuyAggressor, isBinance, nowNs)
    }

    fun simulateFill(
        symIdx: Int,
        isBuy: Boolean,
        fillPx: Double,
        fillQty: Double,
        nowNs: Long,
    ): Boolean {
        val h = nativeHandle
        if (h == 0L || symIdx !in 0 until N) return false
        return nativeSimulateFill(h, symIdx, isBuy, fillPx, fillQty, nowNs)
    }

    fun triggerCircuitBreaker(nowNs: Long) {
        val h = nativeHandle
        if (h != 0L) nativeTriggerCircuitBreaker(h, nowNs)
    }

    fun fetchFullTelemetry(
        fullScalarOut: DoubleArray,
        fullLongOut: LongArray,
        fullSymDoubleOut: DoubleArray,
        fullSymIntOut: IntArray,
    ): Boolean {
        val h = nativeHandle
        if (h == 0L) return false
        nativeGetFullTelemetryInto(h, fullScalarOut, fullLongOut, fullSymDoubleOut, fullSymIntOut)
        return true
    }

    fun buildShadowSnapshotFromFullBuffers(
        fullScalarOut: DoubleArray,
        fullLongOut: LongArray,
        fullSymDoubleOut: DoubleArray,
        fullSymIntOut: IntArray,
    ): ShadowKernelUiSnapshot {
        val totalTicks = fullLongOut[1]
        val ordersPlaced = fullLongOut[2]
        val ordersFilled = fullLongOut[3]
        val adverseCancels = fullLongOut[4]
        val staleCancels = if (fullLongOut.size > 11) fullLongOut[11] else 0L
        // SSOT: Fill Rate, Cancel:Fill, and Adverse Cancel Rate computed once in C++ Kernel
        val fillRatePct = if (fullScalarOut.size > 12) fullScalarOut[12] else 0.0
        val cancelToFillRatio = if (fullScalarOut.size > 13) fullScalarOut[13] else 0.0
        val advRatePct = if (fullScalarOut.size > 14) fullScalarOut[14] else 0.0
        val symStride = if (fullSymDoubleOut.size >= N * 26) 26 else 24

        var worstRegime = REGIME_BENIGN
        var maxVpin = 0.0
        var maxPTox = 0.0
        val symMetrics = ArrayList<ShadowSymbolTelemetry>(N)

        for (i in 0 until N) {
            val dBase = i * symStride
            val iBase = i * 8
            val reg = fullSymIntOut[iBase + 0]
            if (reg > worstRegime) worstRegime = reg

            val vpin = fullSymDoubleOut[dBase + 2]
            val pTox = fullSymDoubleOut[dBase + 3]
            if (vpin > maxVpin) maxVpin = vpin
            if (pTox > maxPTox) maxPTox = pTox

            symMetrics.add(
                ShadowSymbolTelemetry(
                    symbolIndex = i,
                    regimeCode = reg,
                    lastActionCode = fullSymIntOut[iBase + 1],
                    resyncRequired = fullSymIntOut[iBase + 2] != 0,
                    trendingDefense = fullSymIntOut[iBase + 3] != 0,
                    kfXBps = fullSymDoubleOut[dBase + 0],
                    pWhale = fullSymDoubleOut[dBase + 1],
                    vpin = vpin,
                    pHatTox = pTox,
                    cGraph = fullSymDoubleOut[dBase + 4],
                    sT = fullSymDoubleOut[dBase + 5],
                    tExitS = fullSymDoubleOut[dBase + 6],
                    execBidPx = fullSymDoubleOut[dBase + 7],
                    execAskPx = fullSymDoubleOut[dBase + 8],
                    invQty = fullSymDoubleOut[dBase + 9],
                    parityDiffBps = 0.0,
                    dynamicMinSpreadBps = fullSymDoubleOut[dBase + 20],
                    effectiveLeadFloorBps = fullSymDoubleOut[dBase + 21],
                    clampedKellyNotional = fullSymDoubleOut[dBase + 22],
                    phiOu = fullSymDoubleOut[dBase + 23],
                    activeBidPx = if (symStride >= 26) fullSymDoubleOut[dBase + 24] else 0.0,
                    activeAskPx = if (symStride >= 26) fullSymDoubleOut[dBase + 25] else 0.0,
                )
            )
        }

        return ShadowKernelUiSnapshot(
            nativeLoaded = true,
            shadowEnabled = true,
            regimeCode = worstRegime,
            regimeLabel = regimeName(worstRegime),
            hotMeanUs = fullScalarOut[7],
            hotP99Us = fullScalarOut[8],
            hotP99Ns = fullLongOut[0],
            snapshotUs = fullScalarOut[9],
            equityUsdt = fullScalarOut[0],
            conservationDeltaUsd = fullScalarOut[6],
            totalTicks = totalTicks,
            ordersPlaced = ordersPlaced,
            ordersFilled = ordersFilled,
            adverseCancels = adverseCancels,
            staleCancels = staleCancels,
            fillRatePct = fillRatePct,
            adverseCancelRatePct = advRatePct,
            cancelToFillRatio = cancelToFillRatio,
            rVgaUpdates = fullLongOut[5],
            maxSlots = fullLongOut[6].toInt().coerceAtLeast(1),
            circuitBreakerTriggered = fullLongOut[7] != 0L,
            maxVpin = maxVpin,
            maxPTox = maxPTox,
            parityAvgBps = 0.0,
            parityScorePct = 100.0,
            perSym = symMetrics,
        )
    }

    fun captureShadowSnapshot(
        kotlinBestBids: DoubleArray,
        kotlinFairPrices: DoubleArray,
        kotlinActiveSymbolsMask: Int,
    ): ShadowKernelUiSnapshot {
        val h = nativeHandle
        if (h == 0L) {
            return ShadowKernelUiSnapshot(nativeLoaded = false, shadowEnabled = false)
        }
        nativeGetTelemetryInto(h, scalarOut, longOut, symDoubleOut, symIntOut)

        val totalTicks = longOut[1]
        val ordersPlaced = longOut[2]
        val ordersFilled = longOut[3]
        val adverseCancels = longOut[4]
        val fillRatePct = scalarOut[10]
        val cancelToFillRatio = scalarOut[11]
        val advRatePct = scalarOut[12]

        var worstRegime = REGIME_BENIGN
        var paritySumBps = 0.0
        var parityCount = 0
        var maxVpin = 0.0
        var maxPTox = 0.0

        val symMetrics = ArrayList<ShadowSymbolTelemetry>(N)
        for (i in 0 until N) {
            val dBase = i * 10
            val iBase = i * 4
            val reg = symIntOut[iBase + 0]
            if (reg > worstRegime) worstRegime = reg

            val vpin = symDoubleOut[dBase + 2]
            val pTox = symDoubleOut[dBase + 3]
            if (vpin > maxVpin) maxVpin = vpin
            if (pTox > maxPTox) maxPTox = pTox

            val shadowBid = symDoubleOut[dBase + 7]
            val ktBid = kotlinBestBids[i]
            val parityBps = if (shadowBid > 0.0 && ktBid > 0.0 && (kotlinActiveSymbolsMask and (1 shl i)) != 0) {
                val diffBps = abs(((shadowBid - ktBid) / ktBid) * 1e4)
                paritySumBps += diffBps
                parityCount++
                diffBps
            } else {
                0.0
            }

            symMetrics.add(
                ShadowSymbolTelemetry(
                    symbolIndex = i,
                    regimeCode = reg,
                    lastActionCode = symIntOut[iBase + 1],
                    resyncRequired = symIntOut[iBase + 2] != 0,
                    trendingDefense = symIntOut[iBase + 3] != 0,
                    kfXBps = symDoubleOut[dBase + 0],
                    pWhale = symDoubleOut[dBase + 1],
                    vpin = vpin,
                    pHatTox = pTox,
                    cGraph = symDoubleOut[dBase + 4],
                    sT = symDoubleOut[dBase + 5],
                    tExitS = symDoubleOut[dBase + 6],
                    execBidPx = shadowBid,
                    execAskPx = symDoubleOut[dBase + 8],
                    invQty = symDoubleOut[dBase + 9],
                    parityDiffBps = parityBps,
                )
            )
        }

        val parityAvgBps = if (parityCount > 0) paritySumBps / parityCount else 0.0
        val parityPct = (100.0 - parityAvgBps * 2.5).coerceIn(0.0, 100.0)

        return ShadowKernelUiSnapshot(
            nativeLoaded = true,
            shadowEnabled = true,
            regimeCode = worstRegime,
            regimeLabel = regimeName(worstRegime),
            hotMeanUs = scalarOut[7],
            hotP99Us = scalarOut[8],
            hotP99Ns = longOut[0],
            snapshotUs = scalarOut[9],
            equityUsdt = scalarOut[0],
            conservationDeltaUsd = scalarOut[6],
            totalTicks = totalTicks,
            ordersPlaced = ordersPlaced,
            ordersFilled = ordersFilled,
            adverseCancels = adverseCancels,
            fillRatePct = fillRatePct,
            adverseCancelRatePct = advRatePct,
            cancelToFillRatio = cancelToFillRatio,
            rVgaUpdates = longOut[5],
            maxSlots = longOut[6].toInt().coerceAtLeast(1),
            circuitBreakerTriggered = longOut[7] != 0L,
            maxVpin = maxVpin,
            maxPTox = maxPTox,
            parityAvgBps = parityAvgBps,
            parityScorePct = parityPct,
            perSym = symMetrics,
        )
    }

    override fun close() {
        val h = nativeHandle
        if (h != 0L) {
            nativeHandle = 0L
            nativeDestroyKernel(h)
        }
    }

    private external fun nativeCreateKernel(initialCapitalUsdt: Double): Long
    private external fun nativeDestroyKernel(handle: Long)
    private external fun nativeResetPaper(handle: Long, initialCapitalUsdt: Double)
    private external fun nativeSetEngineFlags(handle: Long, halted: Boolean, paperTrading: Boolean, forceTrade: Boolean, warmupActive: Boolean)
    private external fun nativeResetCircuitBreaker(handle: Long)
    private external fun nativeSetSymbolRules(handle: Long, symIdx: Int, tickSize: Double, stepSize: Double, minNotional: Double)
    private external fun nativeSetOwnOrder(handle: Long, symIdx: Int, bidPx: Double, bidQty: Double, askPx: Double, askQty: Double)
    private external fun nativeProcessDirectBuffer(handle: Long, directBuf: ByteBuffer, length: Int, nowNs: Long): Int
    private external fun nativeProcessDirectFrame(
        handle: Long,
        directBuf: ByteBuffer,
        length: Int,
        nowNs: Long,
        longOut: LongArray,
        doubleOut: DoubleArray,
        dealPxOut: DoubleArray,
        dealQtyOut: DoubleArray,
        dealBuyOut: IntArray,
    ): Int
    private external fun nativeOnMexcBook(handle: Long, symIdx: Int, bidPx: Double, bidQty: Double, askPx: Double, askQty: Double, nowNs: Long): Int
    private external fun nativeOnBinanceBook(handle: Long, symIdx: Int, bidPx: Double, bidQty: Double, askPx: Double, askQty: Double, nowNs: Long)
    private external fun nativeOnTrade(handle: Long, symIdx: Int, price: Double, qty: Double, isBuyAggressor: Boolean, isBinance: Boolean, nowNs: Long)
    private external fun nativeSimulateFill(handle: Long, symIdx: Int, isBuy: Boolean, fillPx: Double, fillQty: Double, nowNs: Long): Boolean
    private external fun nativeTriggerCircuitBreaker(handle: Long, nowNs: Long)
    private external fun nativeGetTelemetryInto(handle: Long, scalarOut: DoubleArray, longOut: LongArray, symDoubleOut: DoubleArray, symIntOut: IntArray)
    private external fun nativeGetFullTelemetryInto(handle: Long, scalarOut: DoubleArray, longOut: LongArray, symDoubleOut: DoubleArray, symIntOut: IntArray)
}
