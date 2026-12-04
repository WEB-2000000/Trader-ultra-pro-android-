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

        const val ORDER_NONE = 0
        const val ORDER_PENDING_NEW = 1
        const val ORDER_OPEN = 2
        const val ORDER_PARTIALLY_FILLED = 3
        const val ORDER_PENDING_CANCEL = 4
        const val ORDER_FILLED = 5
        const val ORDER_EVICTED = 6

        const val REJECT_NEGATIVE_ALPHA_OR_TOXIC = 26

        private const val DIRECT_BUF_CAP = 8192
        private const val HOT_SHARED_CAP = 1024
        private const val SNAP_SHARED_CAP = 4096

        private const val HOT_OFFSET_LONGS = 0
        private const val HOT_OFFSET_DOUBLES = 96
        private const val HOT_OFFSET_DEAL_PX = 176
        private const val HOT_OFFSET_DEAL_QTY = 304
        private const val HOT_OFFSET_DEAL_BUY = 432
        private const val HOT_OFFSET_STAGE_NS = 512
        private const val HOT_OFFSET_EXEC_METRICS = 560
        private const val HOT_OFFSET_EXTRA_STAGE_NS = 584
        private const val HOT_OFFSET_CTRL_IN = 768

        private const val SNAP_OFFSET_SCALAR_D = 0
        private const val SNAP_OFFSET_SCALAR_L = 128
        private const val SNAP_OFFSET_SYM_D = 224
        private const val SNAP_OFFSET_SYM_I = 2624
        private const val SNAP_OFFSET_SYM_L = 3024
        private const val SNAP_OFFSET_EVAL_LEAD = 3344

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

        fun orderStateName(code: Int): String = when (code) {
            ORDER_PENDING_NEW -> "PENDING_NEW"
            ORDER_OPEN -> "OPEN"
            ORDER_PARTIALLY_FILLED -> "PARTIALLY_FILLED"
            ORDER_PENDING_CANCEL -> "PENDING_CANCEL"
            ORDER_FILLED -> "FILLED"
            ORDER_EVICTED -> "EVICTED"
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

    // Pre-allocated off-heap DirectByteBuffers & flat primitive telemetry buffers (zero hot-path alloc)
    private val directBuf: ByteBuffer = ByteBuffer.allocateDirect(DIRECT_BUF_CAP).order(ByteOrder.nativeOrder())
    private val hotActionSharedBuf: ByteBuffer = ByteBuffer.allocateDirect(HOT_SHARED_CAP).order(ByteOrder.nativeOrder())
    private val snapshotSharedBuf: ByteBuffer = ByteBuffer.allocateDirect(SNAP_SHARED_CAP).order(ByteOrder.nativeOrder())
    private val sharedBuffersBound: Boolean = if (nativeHandle != 0L) {
        nativeBindSharedBuffers(nativeHandle, hotActionSharedBuf, snapshotSharedBuf)
    } else {
        false
    }
    private val scalarOut = DoubleArray(13)
    private val longOut = LongArray(10)
    private val symDoubleOut = DoubleArray(N * 10)
    private val symIntOut = IntArray(N * 4)

    private fun sliceSnapshotView(offset: Int, byteLen: Int): ByteBuffer =
        snapshotSharedBuf.duplicate().apply {
            position(offset)
            limit(offset + byteLen)
        }.slice().order(ByteOrder.nativeOrder())

    private val snapScalarDView = sliceSnapshotView(SNAP_OFFSET_SCALAR_D, 16 * 8).asDoubleBuffer()
    private val snapScalarLView = sliceSnapshotView(SNAP_OFFSET_SCALAR_L, 12 * 8).asLongBuffer()
    private val snapSymDView = sliceSnapshotView(SNAP_OFFSET_SYM_D, N * 30 * 8).asDoubleBuffer()
    private val snapSymIView = sliceSnapshotView(SNAP_OFFSET_SYM_I, N * 10 * 4).asIntBuffer()
    private val snapSymLView = sliceSnapshotView(SNAP_OFFSET_SYM_L, N * 4 * 8).asLongBuffer()

    val isZeroCopyBound: Boolean
        get() = isAvailable && sharedBuffersBound

    fun hotMsgType(): Int = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 0).toInt()
    fun hotSymIdx(): Int = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 8).toInt()
    fun hotAction(): Int = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 16).toInt()
    fun hotRejectCode(): Int = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 24).toInt()
    fun hotCrossedBook(): Int = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 32).toInt()
    fun hotEventTsMs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 40)
    fun hotIsBuyAggressor(): Boolean = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 48) != 0L
    fun hotDealCount(): Int = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 56).toInt()
    fun hotBidNonce(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 64)
    fun hotAskNonce(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 72)
    fun hotBidOrderState(): Int = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 80).toInt()
    fun hotAskOrderState(): Int = hotActionSharedBuf.getLong(HOT_OFFSET_LONGS + 88).toInt()

    fun hotExecPx(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 0)
    fun hotExecQty(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 8)
    fun hotBidPx(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 16)
    fun hotAskPx(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 24)
    fun hotBidQty(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 32)
    fun hotAskQty(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 40)
    fun hotTradePx(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 48)
    fun hotTradeQty(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 56)
    fun hotActiveBidPx(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 64)
    fun hotActiveAskPx(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DOUBLES + 72)

    fun hotStageParseNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_STAGE_NS + 0)
    fun hotStageMicroNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_STAGE_NS + 8)
    fun hotStageGraphNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_STAGE_NS + 16)
    fun hotStageRiskNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_STAGE_NS + 24)
    fun hotStageExecNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_STAGE_NS + 32)
    fun hotStageContinuumNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_EXTRA_STAGE_NS + 0)
    fun hotStageKellyNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_EXTRA_STAGE_NS + 8)
    fun hotStageExitNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_EXTRA_STAGE_NS + 16)
    fun hotHotTotalNs(): Long = hotActionSharedBuf.getLong(HOT_OFFSET_EXTRA_STAGE_NS + 24)

    fun hotLeadDeltaBps(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_EXEC_METRICS + 0)
    fun hotOfiNorm(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_EXEC_METRICS + 8)
    fun hotPHatTox(): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_EXEC_METRICS + 16)

    fun hotDealPx(index: Int): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DEAL_PX + (index shl 3))
    fun hotDealQty(index: Int): Double = hotActionSharedBuf.getDouble(HOT_OFFSET_DEAL_QTY + (index shl 3))
    fun hotDealIsBuy(index: Int): Boolean = hotActionSharedBuf.getInt(HOT_OFFSET_DEAL_BUY + (index shl 2)) != 0

    private var hotCtrlSeq: Int = 0

    fun writeHotControlIn(
        halted: Boolean,
        paperTrading: Boolean,
        forceTrade: Boolean,
        warmupActive: Boolean,
        ewmaJitterMs: Float,
        hotP99Us: Float,
        rlsEdge: Float = 0f,
        brainTrending: Boolean = false,
        brainToxicHalt: Boolean = false,
    ) {
        if (!sharedBuffersBound) return
        val nextSeq = hotCtrlSeq + 1
        hotCtrlSeq = if (nextSeq == 0) 1 else nextSeq
        hotActionSharedBuf.putInt(HOT_OFFSET_CTRL_IN + 0, if (halted) 1 else 0)
        hotActionSharedBuf.putInt(HOT_OFFSET_CTRL_IN + 4, if (paperTrading) 1 else 0)
        hotActionSharedBuf.putInt(HOT_OFFSET_CTRL_IN + 8, if (forceTrade) 1 else 0)
        hotActionSharedBuf.putInt(HOT_OFFSET_CTRL_IN + 12, if (warmupActive) 1 else 0)
        hotActionSharedBuf.putFloat(HOT_OFFSET_CTRL_IN + 16, if (ewmaJitterMs.isFinite() && ewmaJitterMs > 0f) ewmaJitterMs else 0f)
        hotActionSharedBuf.putFloat(HOT_OFFSET_CTRL_IN + 20, if (hotP99Us.isFinite() && hotP99Us > 0f) hotP99Us else 0f)
        hotActionSharedBuf.putFloat(HOT_OFFSET_CTRL_IN + 28, if (rlsEdge.isFinite()) rlsEdge else 0f)
        hotActionSharedBuf.putInt(HOT_OFFSET_CTRL_IN + 32, if (brainTrending) 1 else 0)
        hotActionSharedBuf.putInt(HOT_OFFSET_CTRL_IN + 36, if (brainToxicHalt) 1 else 0)
        hotActionSharedBuf.putInt(HOT_OFFSET_CTRL_IN + 24, hotCtrlSeq)
    }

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

    fun syncAccountBalances(freeUsdt: Double, lockedUsdt: Double) {
        val h = nativeHandle
        if (h != 0L) nativeSyncAccountBalances(h, freeUsdt, lockedUsdt)
    }

    fun reconcilePositionSsot(
        freeUsdt: Double,
        lockedUsdt: Double,
        symIdx: Int,
        invQty: Double,
        invCostUsdt: Double,
        nowNs: Long,
    ): Boolean {
        val h = nativeHandle
        if (h == 0L || symIdx !in 0 until N) return false
        return nativeReconcilePositionSsot(h, freeUsdt, lockedUsdt, symIdx, invQty, invCostUsdt, nowNs)
    }

    fun onExternalOrderCancel(symIdx: Int) {
        val h = nativeHandle
        if (h != 0L && symIdx in 0 until N) nativeOnExternalOrderCancel(h, symIdx)
    }

    fun readEvalLeadDelta(symIdx: Int): Double {
        if (!sharedBuffersBound || symIdx !in 0 until N) return 0.0
        return snapshotSharedBuf.getDouble(SNAP_OFFSET_EVAL_LEAD + (symIdx shl 3))
    }

    fun readEvalLeadFloor(symIdx: Int): Double {
        if (!sharedBuffersBound || symIdx !in 0 until N) return 0.0
        return snapshotSharedBuf.getDouble(SNAP_OFFSET_EVAL_LEAD + ((N + symIdx) shl 3))
    }

    fun reconcileOrderState(
        symIdx: Int,
        isBuy: Boolean,
        nonce: Long,
        newState: Int,
        orderPx: Double,
        filledQty: Double,
        totalQty: Double,
        nowNs: Long,
    ): Boolean {
        val h = nativeHandle
        if (h == 0L || symIdx !in 0 until N) return false
        return nativeReconcileOrderState(h, symIdx, isBuy, nonce, newState, orderPx, filledQty, totalQty, nowNs)
    }

    fun processRawFrame(bytes: ByteArray, length: Int, nowNs: Long): Int {
        val h = nativeHandle
        if (h == 0L || length <= 0 || length > DIRECT_BUF_CAP) return ACTION_NONE
        directBuf.clear()
        directBuf.put(bytes, 0, length)
        directBuf.flip()
        return nativeProcessDirectBuffer(h, directBuf, length, nowNs)
    }

    fun processDirectFrameZeroCopy(buf: ByteBuffer, length: Int, nowNs: Long): Int {
        val h = nativeHandle
        if (h == 0L || !sharedBuffersBound || length <= 0 || !buf.isDirect) return ACTION_NONE
        return nativeProcessDirectFrameZeroCopy(h, buf, length, nowNs)
    }

    fun processBytesZeroCopy(bytes: ByteArray, length: Int, nowNs: Long): Int {
        val h = nativeHandle
        if (h == 0L || !sharedBuffersBound || length <= 0 || length > DIRECT_BUF_CAP) {
            hotActionSharedBuf.putLong(HOT_OFFSET_LONGS + 0, 0L)
            hotActionSharedBuf.putLong(HOT_OFFSET_LONGS + 8, -1L)
            hotActionSharedBuf.putLong(HOT_OFFSET_LONGS + 16, ACTION_NONE.toLong())
            return ACTION_NONE
        }
        directBuf.clear()
        directBuf.put(bytes, 0, length)
        directBuf.flip()
        return nativeProcessDirectFrameZeroCopy(h, directBuf, length, nowNs)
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

    fun onMexcBookZeroCopy(
        symIdx: Int,
        bidPx: Double,
        bidQty: Double,
        askPx: Double,
        askQty: Double,
        nowNs: Long,
    ): Int {
        val h = nativeHandle
        if (h == 0L || !sharedBuffersBound || symIdx !in 0 until N) return ACTION_NONE
        return nativeOnMexcBookZeroCopy(h, symIdx, bidPx, bidQty, askPx, askQty, nowNs)
    }

    fun runSnapshotSlice(nowNs: Long) {
        val h = nativeHandle
        if (h != 0L) nativeRunSnapshotSlice(h, nowNs)
    }

    fun runSnapshotSliceZeroCopy(nowNs: Long): Boolean {
        val h = nativeHandle
        if (h == 0L || !sharedBuffersBound) return false
        nativeRunSnapshotSliceZeroCopy(h, nowNs)
        return true
    }

    fun readSnapshotSharedInto(
        fullScalarOut: DoubleArray,
        fullLongOut: LongArray,
        fullSymDoubleOut: DoubleArray,
        fullSymIntOut: IntArray,
        fullSymLongOut: LongArray? = null,
    ): Boolean {
        if (!sharedBuffersBound) return false
        val sCount = minOf(16, fullScalarOut.size)
        snapScalarDView.clear()
        snapScalarDView.get(fullScalarOut, 0, sCount)

        val lCount = minOf(12, fullLongOut.size)
        snapScalarLView.clear()
        snapScalarLView.get(fullLongOut, 0, lCount)

        if (fullSymDoubleOut.size >= N * 30) {
            snapSymDView.clear()
            snapSymDView.get(fullSymDoubleOut, 0, N * 30)
        } else {
            val symStride = 26
            for (sym in 0 until N) {
                val dstBase = sym * symStride
                val srcBase = sym * 30
                for (k in 0 until symStride) {
                    fullSymDoubleOut[dstBase + k] = snapshotSharedBuf.getDouble(SNAP_OFFSET_SYM_D + ((srcBase + k) shl 3))
                }
            }
        }
        if (fullSymIntOut.size >= N * 10) {
            snapSymIView.clear()
            snapSymIView.get(fullSymIntOut, 0, N * 10)
        } else {
            val intStride = 8
            for (sym in 0 until N) {
                val dstBase = sym * intStride
                val srcBase = sym * 10
                for (k in 0 until intStride) {
                    fullSymIntOut[dstBase + k] = snapshotSharedBuf.getInt(SNAP_OFFSET_SYM_I + ((srcBase + k) shl 2))
                }
            }
        }
        if (fullSymLongOut != null && fullSymLongOut.size >= N * 4) {
            snapSymLView.clear()
            snapSymLView.get(fullSymLongOut, 0, N * 4)
        }
        return true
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
        fullSymLongOut: LongArray? = null,
        writeIfNeeded: Boolean = true,
    ): Boolean {
        val h = nativeHandle
        if (h == 0L) return false
        if (sharedBuffersBound) {
            if (writeIfNeeded) {
                nativeWriteSnapshotShared(h)
            }
            return readSnapshotSharedInto(fullScalarOut, fullLongOut, fullSymDoubleOut, fullSymIntOut, fullSymLongOut)
        }
        nativeGetFullTelemetryInto(h, fullScalarOut, fullLongOut, fullSymDoubleOut, fullSymIntOut)
        return true
    }

    fun buildShadowSnapshotFromFullBuffers(
        fullScalarOut: DoubleArray,
        fullLongOut: LongArray,
        fullSymDoubleOut: DoubleArray,
        fullSymIntOut: IntArray,
        fullSymLongOut: LongArray? = null,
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
        val symStride = when {
            fullSymDoubleOut.size >= N * 30 -> 30
            fullSymDoubleOut.size >= N * 26 -> 26
            else -> 24
        }
        val intStride = if (fullSymIntOut.size >= N * 10) 10 else 8

        var activeTickedCount = 0
        var activeAvalancheCount = 0
        var activeExploitCount = 0
        var maxVpin = 0.0
        var maxPTox = 0.0
        val symMetrics = ArrayList<ShadowSymbolTelemetry>(N)

        for (i in 0 until N) {
            val dBase = i * symStride
            val iBase = i * intStride
            val lBase = i * 4
            val reg = fullSymIntOut[iBase + 0]
            val isActivelyTicked = fullSymIntOut[iBase + 4] != 0 || fullSymDoubleOut[dBase + 10] > 0.0
            if (isActivelyTicked) {
                activeTickedCount++
                if (reg == REGIME_TOXIC_AVALANCHE) {
                    activeAvalancheCount++
                } else if (reg == REGIME_TRANSIENT_EXPLOIT) {
                    activeExploitCount++
                }
            }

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
                    bidOrderState = if (intStride >= 10) fullSymIntOut[iBase + 8] else 0,
                    askOrderState = if (intStride >= 10) fullSymIntOut[iBase + 9] else 0,
                    bidOrderNonce = if (fullSymLongOut != null && fullSymLongOut.size >= N * 4) fullSymLongOut[lBase + 0] else 0L,
                    askOrderNonce = if (fullSymLongOut != null && fullSymLongOut.size >= N * 4) fullSymLongOut[lBase + 1] else 0L,
                )
            )
        }

        val summaryRegime = when {
            activeTickedCount > 0 && activeAvalancheCount * 2 >= activeTickedCount -> REGIME_TOXIC_AVALANCHE
            activeTickedCount > 0 && (activeExploitCount * 2 >= activeTickedCount || activeExploitCount >= 3 || activeAvalancheCount >= 1) -> REGIME_TRANSIENT_EXPLOIT
            else -> REGIME_BENIGN
        }

        return ShadowKernelUiSnapshot(
            nativeLoaded = true,
            shadowEnabled = true,
            regimeCode = summaryRegime,
            regimeLabel = regimeName(summaryRegime),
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

        var activeTickedCount = 0
        var activeAvalancheCount = 0
        var activeExploitCount = 0
        var paritySumBps = 0.0
        var parityCount = 0
        var maxVpin = 0.0
        var maxPTox = 0.0

        val symMetrics = ArrayList<ShadowSymbolTelemetry>(N)
        for (i in 0 until N) {
            val dBase = i * 10
            val iBase = i * 4
            val reg = symIntOut[iBase + 0]
            val isActivelyTicked = (kotlinActiveSymbolsMask and (1 shl i)) != 0
            if (isActivelyTicked) {
                activeTickedCount++
                if (reg == REGIME_TOXIC_AVALANCHE) {
                    activeAvalancheCount++
                } else if (reg == REGIME_TRANSIENT_EXPLOIT) {
                    activeExploitCount++
                }
            }

            val vpin = symDoubleOut[dBase + 2]
            val pTox = symDoubleOut[dBase + 3]
            if (vpin > maxVpin) maxVpin = vpin
            if (pTox > maxPTox) maxPTox = pTox

            val shadowBid = symDoubleOut[dBase + 7]
            val ktBid = kotlinBestBids[i]
            val parityBps = if (shadowBid > 0.0 && ktBid > 0.0 && isActivelyTicked) {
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

        val summaryRegime = when {
            activeTickedCount > 0 && activeAvalancheCount * 2 >= activeTickedCount -> REGIME_TOXIC_AVALANCHE
            activeTickedCount > 0 && (activeExploitCount * 2 >= activeTickedCount || activeExploitCount >= 3 || activeAvalancheCount >= 1) -> REGIME_TRANSIENT_EXPLOIT
            else -> REGIME_BENIGN
        }
        val parityAvgBps = if (parityCount > 0) paritySumBps / parityCount else 0.0
        val parityPct = (100.0 - parityAvgBps * 2.5).coerceIn(0.0, 100.0)

        return ShadowKernelUiSnapshot(
            nativeLoaded = true,
            shadowEnabled = true,
            regimeCode = summaryRegime,
            regimeLabel = regimeName(summaryRegime),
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
    private external fun nativeBindSharedBuffers(handle: Long, hotActionBuf: ByteBuffer, snapshotBuf: ByteBuffer): Boolean
    private external fun nativeResetPaper(handle: Long, initialCapitalUsdt: Double)
    private external fun nativeSetEngineFlags(handle: Long, halted: Boolean, paperTrading: Boolean, forceTrade: Boolean, warmupActive: Boolean)
    private external fun nativeResetCircuitBreaker(handle: Long)
    private external fun nativeSetSymbolRules(handle: Long, symIdx: Int, tickSize: Double, stepSize: Double, minNotional: Double)
    private external fun nativeSetOwnOrder(handle: Long, symIdx: Int, bidPx: Double, bidQty: Double, askPx: Double, askQty: Double)
    private external fun nativeReconcileOrderState(
        handle: Long,
        symIdx: Int,
        isBuy: Boolean,
        nonce: Long,
        newState: Int,
        orderPx: Double,
        filledQty: Double,
        totalQty: Double,
        nowNs: Long,
    ): Boolean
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
    private external fun nativeProcessDirectFrameZeroCopy(handle: Long, directBuf: ByteBuffer, length: Int, nowNs: Long): Int
    private external fun nativeOnMexcBook(handle: Long, symIdx: Int, bidPx: Double, bidQty: Double, askPx: Double, askQty: Double, nowNs: Long): Int
    private external fun nativeOnMexcBookZeroCopy(handle: Long, symIdx: Int, bidPx: Double, bidQty: Double, askPx: Double, askQty: Double, nowNs: Long): Int
    private external fun nativeRunSnapshotSlice(handle: Long, nowNs: Long)
    private external fun nativeRunSnapshotSliceZeroCopy(handle: Long, nowNs: Long)
    private external fun nativeWriteSnapshotShared(handle: Long)
    private external fun nativeOnBinanceBook(handle: Long, symIdx: Int, bidPx: Double, bidQty: Double, askPx: Double, askQty: Double, nowNs: Long)
    private external fun nativeOnTrade(handle: Long, symIdx: Int, price: Double, qty: Double, isBuyAggressor: Boolean, isBinance: Boolean, nowNs: Long)
    private external fun nativeSimulateFill(handle: Long, symIdx: Int, isBuy: Boolean, fillPx: Double, fillQty: Double, nowNs: Long): Boolean
    private external fun nativeTriggerCircuitBreaker(handle: Long, nowNs: Long)
    private external fun nativeGetTelemetryInto(handle: Long, scalarOut: DoubleArray, longOut: LongArray, symDoubleOut: DoubleArray, symIntOut: IntArray)
    private external fun nativeGetFullTelemetryInto(handle: Long, scalarOut: DoubleArray, longOut: LongArray, symDoubleOut: DoubleArray, symIntOut: IntArray)
    private external fun nativeSyncAccountBalances(handle: Long, freeUsdt: Double, lockedUsdt: Double)
    private external fun nativeReconcilePositionSsot(
        handle: Long,
        freeUsdt: Double,
        lockedUsdt: Double,
        symIdx: Int,
        invQty: Double,
        invCostUsdt: Double,
        nowNs: Long,
    ): Boolean
    private external fun nativeOnExternalOrderCancel(handle: Long, symIdx: Int)
}
