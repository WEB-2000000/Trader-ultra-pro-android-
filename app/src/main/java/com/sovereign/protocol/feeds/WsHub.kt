package com.sovereign.protocol.feeds

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.core.AsciiByteScanner
import com.sovereign.protocol.engine.ApiCredentialsConfig
import com.sovereign.protocol.execution.LiveOrderClient
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.storage.MiniJson
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

enum class RestPriority {
    P0_CRITICAL,   // Cancel, CB COLLAR_IOC, queryOrderStatus, listenKey control
    P1_ORDER,      // Normal LIMIT_MAKER placement (sheddable when queue saturated)
    P2_BACKGROUND, // Depth resync, openOrders sync, klines, exchangeInfo, time, ticker refresh
}

object RestBackoffPolicy {
    fun parseRetryAfterMs(retryAfterHeader: String?): Long? {
        val raw = retryAfterHeader?.trim() ?: return null
        if (raw.isEmpty()) return null
        val secs = raw.toDoubleOrNull() ?: return null
        if (!secs.isFinite() || secs <= 0.0) return null
        return min(60_000L, (secs * 1_000.0).toLong())
    }

    fun computeBackoffMs(
        httpCode: Int,
        retryAfterHeader: String?,
        attempt: Int,
        jitterSeedMs: Long = System.currentTimeMillis(),
    ): Long {
        val clampedAttempt = attempt.coerceIn(0, 6)
        val baseExpMs = min(30_000L, 500L shl clampedAttempt)
        val jitterMs = (kotlin.math.abs(jitterSeedMs) % 250L)
        val retryAfterMs = parseRetryAfterMs(retryAfterHeader) ?: 0L
        val raw = max(baseExpMs + jitterMs, retryAfterMs)
        return if (httpCode == 418) {
            min(60_000L, max(5_000L, raw))
        } else {
            min(60_000L, raw)
        }
    }
}

class RestPriorityScheduler(
    private val p0Cap: Int = 64,
    private val p1Cap: Int = 24,
    private val p2Cap: Int = 32,
) {
    private val lock = Any()
    private val p0Queue = ArrayDeque<() -> Unit>(p0Cap)
    private val p1Queue = ArrayDeque<() -> Unit>(p1Cap)
    private val p2Queue = ArrayDeque<() -> Unit>(p2Cap)

    fun enqueue(
        priority: RestPriority,
        task: () -> Unit,
        onShed: (() -> Unit)? = null,
    ): Boolean {
        val accepted = synchronized(lock) {
            when (priority) {
                RestPriority.P0_CRITICAL -> {
                    if (p0Queue.size >= p0Cap) false
                    else {
                        p0Queue.addLast(task)
                        true
                    }
                }
                RestPriority.P1_ORDER -> {
                    if (p1Queue.size >= p1Cap) false
                    else {
                        p1Queue.addLast(task)
                        true
                    }
                }
                RestPriority.P2_BACKGROUND -> {
                    if (p2Queue.size >= p2Cap) false
                    else {
                        p2Queue.addLast(task)
                        true
                    }
                }
            }
        }
        if (!accepted) {
            onShed?.invoke()
        }
        return accepted
    }

    fun pollNext(): (() -> Unit)? = synchronized(lock) {
        when {
            p0Queue.isNotEmpty() -> p0Queue.removeFirst()
            p1Queue.isNotEmpty() -> p1Queue.removeFirst()
            p2Queue.isNotEmpty() -> p2Queue.removeFirst()
            else -> null
        }
    }

    fun isEmpty(): Boolean = synchronized(lock) {
        p0Queue.isEmpty() && p1Queue.isEmpty() && p2Queue.isEmpty()
    }

    fun totalSize(): Int = synchronized(lock) {
        p0Queue.size + p1Queue.size + p2Queue.size
    }

    fun size(priority: RestPriority): Int = synchronized(lock) {
        when (priority) {
            RestPriority.P0_CRITICAL -> p0Queue.size
            RestPriority.P1_ORDER -> p1Queue.size
            RestPriority.P2_BACKGROUND -> p2Queue.size
        }
    }
}

/**
 * Android Translation Guards #1, #2, #4:
 * - #1 Dynamic MEXC /api/v3/exchangeInfo precision (tickSize, stepSize, minNotional).
 * - #2 Multiplexed dual-socket feeds (1 Binance combined WS + 1 MEXC subscription WS + Private User Stream) + REST /depth?limit=20 resync.
 * - #4 Signed MEXC v3 REST client with 3-tier priority rate-limiter, HTTP 429/418 exponential backoff, and 10s openOrders reconciliation.
 */
interface WsFeedSink {
    fun onRawFeedBytes(bytes: ByteArray, length: Int, receivedAtMs: Long)
    fun onRestBookTickers(
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        askPrices: DoubleArray,
        askQtys: DoubleArray,
        validMask: Int,
        isBinance: Boolean,
        receivedAtMs: Long,
    )
    fun onMexcDepthResync(
        symbolIndex: Int,
        bidPrices: DoubleArray,
        bidQtys: DoubleArray,
        askPrices: DoubleArray,
        askQtys: DoubleArray,
        depthCount: Int,
        receivedAtMs: Long,
    )
    fun onCandleSeed(symbolIndex: Int, high: Double, low: Double, close: Double, tsMs: Long)
    fun onSymbolRulesUpdated(symbolIndex: Int, rules: SymbolRules)
    fun onFeedConnectionChanged(mexcConnected: Boolean, binanceConnected: Boolean, note: String? = null)
    fun onLiveOrderAccepted(clientOrderId: String, exchangeOrderId: String, callback: (String) -> Unit)
    fun onLiveOrderRejected(clientOrderId: String, errorMsg: String, callback: (String) -> Unit)
    fun onRawDirectFrame(
        buf: ByteBuffer,
        length: Int,
        poolIndex: Int,
        receivedAtMs: Long,
        releaseFn: (Int) -> Unit,
    ) {
        releaseFn(poolIndex)
    }
    fun onLiveCancelResult(
        clientOrderId: String,
        success: Boolean,
        errorMsg: String?,
        onSuccess: () -> Unit,
        onError: () -> Unit,
    ) {
        if (success) onSuccess() else onError()
    }
    fun onLiveOrderStatus(
        exchangeOrderIdOrClientId: String,
        status: String,
        filled: Double,
        price: Double,
        onResult: (String, Double, Double) -> Unit,
    ) {
        onResult(status, filled, price)
    }
    fun onLiveOrderStatusError(onError: () -> Unit) {
        onError()
    }
    fun onLivePrivateOrder(
        orderId: String,
        symbol: String,
        side: OrderSide,
        status: String,
        price: Double,
        filled: Double,
        timestampMs: Long,
    ) {}
    fun onLivePrivateTrade(
        orderId: String?,
        symbol: String,
        side: OrderSide,
        price: Double,
        amount: Double,
        feeCost: Double,
        timestampMs: Long,
    ) {}
    fun onRestRateLimitState(
        cooldownUntilMs: Long,
        rateLimitHits: Long,
        note: String?,
    ) {}
    fun getActiveLiveSymbols(): List<String> = emptyList()
}

class WsHub(
    private val sink: WsFeedSink,
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        private const val MEXC_REST_BASE = "https://api.mexc.com"
        private const val BINANCE_TIME_URL = "https://api.binance.com/api/v3/time"
        private const val MEXC_WS_URL = "wss://wbs-api.mexc.com/ws"
        private const val BINANCE_REST_BOOK_URL =
            "https://api.binance.com/api/v3/ticker/bookTicker?symbols=%5B%22BTCUSDT%22,%22ETHUSDT%22,%22SOLUSDT%22,%22NEARUSDT%22,%22BNBUSDT%22,%22XRPUSDT%22,%22SUIUSDT%22,%22AVAXUSDT%22,%22LINKUSDT%22,%22ADAUSDT%22%5D"
        private const val MIN_REST_INTERVAL_MS = 175L // <= ~5.7 req/s (< 6 req/s guard)
        private const val MAX_DEPTH_LEVELS = 20
        private const val TICKER_REFRESH_COOLDOWN_MS = 1_400L
        private const val DIRECT_FRAME_POOL_SIZE = 64
        private const val DIRECT_FRAME_CAP_BYTES = 8192
        private const val PARSE_RING_SLOTS = 64
        private const val PARSE_RING_MASK = PARSE_RING_SLOTS - 1
        private const val LISTEN_KEY_RENEW_INTERVAL_MS = 25L * 60_000L
        private const val OPEN_ORDERS_SYNC_INTERVAL_MS = 10_000L
        private const val TIME_SYNC_INTERVAL_MS = 30_000L
        private const val SKEW_RESYNC_COOLDOWN_MS = 5_000L
        const val QUEUE_AGE_MAX_MS = 250L
        const val FEED_AGE_MAX_MS_AGGRE = 2_500L
        const val FEED_AGE_MAX_MS_RAW = 1_000L
        const val DEFAULT_MIN_RTT_FLOOR_MS = 5L
        const val STALE_TICK_MAX_AGE_MS = QUEUE_AGE_MAX_MS
    }

    private val wsDispatcher: Dispatcher = Dispatcher(
        Executors.newCachedThreadPool { r ->
            Thread(r, "SovereignWsIO").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
            }
        }
    ).apply {
        maxRequests = 32
        maxRequestsPerHost = 12
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(wsDispatcher)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private val ioScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SovereignNetIO").apply { isDaemon = true }
    }

    private val restIoScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SovereignRestIO").apply { isDaemon = true }
    }

    private val restScheduler = RestPriorityScheduler()
    private val restDrainLock = Any()
    private var lastRestDispatchMs: Long = 0L
    private var restDrainScheduled = false
    @Volatile var rateLimitCooldownUntilMs: Long = 0L
        private set
    @Volatile var rateLimitHits: Long = 0L
        private set
    @Volatile var lastRestError: String? = null
        private set

    private val running = AtomicBoolean(false)
    private var mexcWs: WebSocket? = null
    private var binanceWs: WebSocket? = null
    private var userStreamWs: WebSocket? = null
    @Volatile private var listenKey: String? = null
    @Volatile private var lastListenKeyRenewMs: Long = 0L
    @Volatile private var lastOpenOrdersSyncMs: Long = 0L
    @Volatile var mexcConnected: Boolean = false
        private set
    @Volatile var binanceConnected: Boolean = false
        private set
    @Volatile var userStreamConnected: Boolean = false
        private set

    private var mexcReconnectAttempt = 0
    private var binanceReconnectAttempt = 0
    private var userStreamReconnectAttempt = 0
    private val mexcReconnectPending = AtomicBoolean(false)
    private val binanceReconnectPending = AtomicBoolean(false)
    private val userStreamReconnectPending = AtomicBoolean(false)
    private val mexcMsgCounter = AtomicLong(0L)
    private val binanceMsgCounter = AtomicLong(0L)
    val staleFeedTicksDropped = AtomicLong(0L)
    @Volatile var serverTimeOffsetMs: Long = 0L
        private set
    @Volatile var binanceTimeOffsetMs: Long = 0L
        private set
    @Volatile private var mexcTimeSynced: Boolean = false
    @Volatile private var binanceTimeSynced: Boolean = false
    @Volatile private var mexcMinRttMs: Long = Long.MAX_VALUE
    @Volatile private var binanceMinRttMs: Long = Long.MAX_VALUE
    @Volatile private var mexcMinRttFloorMs: Long = DEFAULT_MIN_RTT_FLOOR_MS
    @Volatile private var binanceMinRttFloorMs: Long = DEFAULT_MIN_RTT_FLOOR_MS
    @Volatile private var lastSkewResyncTriggerMs: Long = 0L
    private val clockResyncInFlight = AtomicBoolean(false)
    private val consecutiveClockSkewDrops = AtomicLong(0L)

    fun getBaselineMinRttFloorMs(isBinance: Boolean): Long =
        if (isBinance) binanceMinRttFloorMs else mexcMinRttFloorMs

    fun getConsecutiveClockSkewDrops(): Long = consecutiveClockSkewDrops.get()

    private val depthResyncPending = BooleanArray(SovereignConfig.PAIR_COUNT)
    private val lastDepthResyncMs = LongArray(SovereignConfig.PAIR_COUNT)
    private val restTickerInFlight = AtomicBoolean(false)
    @Volatile private var lastRestTickerRefreshMs: Long = 0L

    private val symbolRules = Array(SovereignConfig.PAIR_COUNT) { idx -> SymbolRules.defaultForIndex(idx) }
    @Volatile private var apiCredentials: ApiCredentialsConfig = ApiCredentialsConfig()

    // Lock-free pre-allocated off-heap DirectByteBuffer pool + dedicated high-priority FEED_PARSE ring
    private val directFramePool = Array(DIRECT_FRAME_POOL_SIZE) {
        ByteBuffer.allocateDirect(DIRECT_FRAME_CAP_BYTES).order(ByteOrder.nativeOrder())
    }
    private val freeDirectSlots = ArrayBlockingQueue<Int>(DIRECT_FRAME_POOL_SIZE).apply {
        for (i in 0 until DIRECT_FRAME_POOL_SIZE) offer(i)
    }
    private val releasePoolSlot: (Int) -> Unit = { idx ->
        if (idx in 0 until DIRECT_FRAME_POOL_SIZE) {
            freeDirectSlots.offer(idx)
        }
    }
    private val parseRingBufs = Array(PARSE_RING_SLOTS) {
        ByteBuffer.allocateDirect(DIRECT_FRAME_CAP_BYTES).order(ByteOrder.nativeOrder())
    }
    private val parseRingLen = IntArray(PARSE_RING_SLOTS)
    private val parseRingTsMs = LongArray(PARSE_RING_SLOTS)
    private val parseRingIsBinance = BooleanArray(PARSE_RING_SLOTS)
    private val parseRingSeq = Array(PARSE_RING_SLOTS) { idx -> AtomicLong(idx.toLong()) }
    private val parseRingWriteSeq = AtomicLong(0L)
    private var parseRingReadIdx: Long = 0L
    private val parserStagingBytes = ByteArray(DIRECT_FRAME_CAP_BYTES)
    private val parserScanner = AsciiByteScanner()
    @Volatile private var parserAlive: Boolean = false
    @Volatile private var parserThread: Thread? = null
    private val wsUtf8Encoder = ThreadLocal.withInitial {
        Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
    }

    private fun ensureFeedParserThreadStarted() {
        if (parserAlive && parserThread != null) return
        synchronized(this) {
            if (parserAlive && parserThread != null) return
            parserAlive = true
            val t = Thread({ runFeedParserLoop() }, "SovereignFeedParser").apply {
                priority = Thread.MAX_PRIORITY
                isDaemon = true
            }
            parserThread = t
            t.start()
        }
    }

    private fun tryClaimParseSlot(): Long {
        var spins = 0
        while (true) {
            val pos = parseRingWriteSeq.get()
            val slotIdx = (pos and PARSE_RING_MASK.toLong()).toInt()
            val seq = parseRingSeq[slotIdx].get()
            val diff = seq - pos
            if (diff == 0L) {
                if (parseRingWriteSeq.compareAndSet(pos, pos + 1L)) return pos
            } else if (diff < 0L) {
                return -1L
            }
            if (++spins > 16) Thread.yield()
        }
    }

    private fun drainNextParseSlot(): Boolean {
        val readIdx = parseRingReadIdx
        val slotIdx = (readIdx and PARSE_RING_MASK.toLong()).toInt()
        val expectedSeq = readIdx + 1L
        var seq = parseRingSeq[slotIdx].get()
        if (seq != expectedSeq) {
            if (parseRingWriteSeq.get() <= readIdx) return false
            var spins = 0
            while (seq != expectedSeq) {
                if (!parserAlive || spins >= 2000) return false
                if (++spins > 64) Thread.yield()
                seq = parseRingSeq[slotIdx].get()
            }
        }
        val buf = parseRingBufs[slotIdx]
        val len = parseRingLen[slotIdx]
        val tsMs = parseRingTsMs[slotIdx]
        val isBin = parseRingIsBinance[slotIdx]
        try {
            evaluateAndDispatchFrame(buf, len, tsMs, isBin)
        } catch (_: Throwable) {
        } finally {
            parseRingSeq[slotIdx].set(readIdx + PARSE_RING_SLOTS.toLong())
            parseRingReadIdx = readIdx + 1L
        }
        return true
    }

    private fun runFeedParserLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        while (parserAlive) {
            var didWork = false
            while (parserAlive && drainNextParseSlot()) {
                didWork = true
            }
            if (!didWork && parserAlive) {
                val expectedRead = parseRingReadIdx + 1L
                val slotIdx = (parseRingReadIdx and PARSE_RING_MASK.toLong()).toInt()
                if (parseRingSeq[slotIdx].get() != expectedRead) {
                    LockSupport.parkNanos(2_000_000L)
                }
            }
        }
    }

    internal fun isStaleTickAge(
        eventTsMs: Long,
        receivedAtMs: Long,
        nowMs: Long,
        timeOffsetMs: Long,
        clockSynced: Boolean = true,
        msgType: Int = AsciiByteScanner.MSG_MEXC_BOOK_TICKER,
        baselineMinRttFloorMs: Long = DEFAULT_MIN_RTT_FLOOR_MS,
    ): Boolean {
        val queueAgeMs = nowMs - receivedAtMs
        if (queueAgeMs > QUEUE_AGE_MAX_MS) return true
        if (eventTsMs > 0L) {
            val rawFeedAgeMs = (receivedAtMs + timeOffsetMs) - eventTsMs
            val clampedFloorMs = max(DEFAULT_MIN_RTT_FLOOR_MS, baselineMinRttFloorMs)
            // Clamp negative/clock-skewed feedAgeMs against baseline min-RTT floor so Android NTP drift
            // never silently drops live MEXC .pb@100ms or Binance @aggTrade frames.
            val effectiveFeedAgeMs = if (rawFeedAgeMs < clampedFloorMs) clampedFloorMs else rawFeedAgeMs
            val maxFeedAgeMs = if (msgType == AsciiByteScanner.MSG_BINANCE_BOOK_TICKER) {
                FEED_AGE_MAX_MS_RAW
            } else {
                FEED_AGE_MAX_MS_AGGRE
            }
            val maxRecognizedLagMs = if (clockSynced) 60_000L else 5_000L
            if (effectiveFeedAgeMs in (maxFeedAgeMs + 1L)..maxRecognizedLagMs) {
                return true
            }
        }
        return false
    }

    private fun triggerSkewResyncIfNeeded(nowMs: Long) {
        if (!running.get()) return
        if (nowMs - lastSkewResyncTriggerMs < SKEW_RESYNC_COOLDOWN_MS) return
        if (!clockResyncInFlight.compareAndSet(false, true)) return
        lastSkewResyncTriggerMs = nowMs
        restIoScheduler.execute {
            try {
                if (running.get()) {
                    syncServerTimeSync()
                }
            } finally {
                clockResyncInFlight.set(false)
            }
        }
    }

    internal fun evaluateAndDispatchFrame(
        buf: ByteBuffer,
        length: Int,
        receivedAtMs: Long,
        isBinance: Boolean,
    ): Boolean {
        val safeLen = length.coerceIn(0, DIRECT_FRAME_CAP_BYTES)
        if (safeLen <= 0) return false
        val nowMs = nowMsFn()
        if (nowMs - receivedAtMs > QUEUE_AGE_MAX_MS) {
            staleFeedTicksDropped.incrementAndGet()
            return false
        }
        val dup = buf.duplicate()
        dup.position(0)
        dup.limit(safeLen)
        dup.get(parserStagingBytes, 0, safeLen)
        val msgType = parserScanner.scanFrame(parserStagingBytes, safeLen, 0L)
        val eventTs = parserScanner.eventTimestampMs
        val isBinMsg = isBinance ||
            msgType == AsciiByteScanner.MSG_BINANCE_BOOK_TICKER ||
            msgType == AsciiByteScanner.MSG_BINANCE_AGG_TRADE
        val offset = if (isBinMsg) binanceTimeOffsetMs else serverTimeOffsetMs
        val synced = if (isBinMsg) binanceTimeSynced else mexcTimeSynced
        val minRttFloorMs = getBaselineMinRttFloorMs(isBinMsg)
        if (eventTs > 0L) {
            val rawFeedAgeMs = (receivedAtMs + offset) - eventTs
            if (rawFeedAgeMs < -500L) {
                triggerSkewResyncIfNeeded(nowMs)
            }
        }
        if (isStaleTickAge(eventTs, receivedAtMs, nowMs, offset, synced, msgType, minRttFloorMs)) {
            staleFeedTicksDropped.incrementAndGet()
            val drops = consecutiveClockSkewDrops.incrementAndGet()
            if (drops >= 3L) {
                triggerSkewResyncIfNeeded(nowMs)
            }
            return false
        }
        consecutiveClockSkewDrops.set(0L)
        val poolIdx = freeDirectSlots.poll()
        if (poolIdx != null) {
            val outBuf = directFramePool[poolIdx]
            outBuf.clear()
            outBuf.put(parserStagingBytes, 0, safeLen)
            outBuf.flip()
            sink.onRawDirectFrame(outBuf, safeLen, poolIdx, receivedAtMs, releasePoolSlot)
        } else {
            sink.onRawFeedBytes(parserStagingBytes, safeLen, receivedAtMs)
        }
        return true
    }

    private fun dispatchTextFrameZeroCopy(text: String, receivedAtMs: Long, isBinance: Boolean = false) {
        val lenEstMax = text.length * 3
        if (running.get() && lenEstMax <= DIRECT_FRAME_CAP_BYTES) {
            ensureFeedParserThreadStarted()
            val ticket = tryClaimParseSlot()
            if (ticket >= 0L) {
                val slotIdx = (ticket and PARSE_RING_MASK.toLong()).toInt()
                val buf = parseRingBufs[slotIdx]
                buf.clear()
                val enc = wsUtf8Encoder.get()!!
                enc.reset()
                val res = enc.encode(CharBuffer.wrap(text), buf, true)
                if (!res.isOverflow) {
                    enc.flush(buf)
                    val written = buf.position()
                    buf.flip()
                    parseRingLen[slotIdx] = written
                    parseRingTsMs[slotIdx] = receivedAtMs
                    parseRingIsBinance[slotIdx] = isBinance
                    parseRingSeq[slotIdx].set(ticket + 1L)
                    LockSupport.unpark(parserThread)
                    return
                }
            }
        }
        val poolIdx = if (lenEstMax <= DIRECT_FRAME_CAP_BYTES) freeDirectSlots.poll() else null
        if (poolIdx != null) {
            val buf = directFramePool[poolIdx]
            buf.clear()
            val enc = wsUtf8Encoder.get()!!
            enc.reset()
            val res = enc.encode(CharBuffer.wrap(text), buf, true)
            if (!res.isOverflow) {
                enc.flush(buf)
                val written = buf.position()
                buf.flip()
                sink.onRawDirectFrame(buf, written, poolIdx, receivedAtMs, releasePoolSlot)
                return
            }
            freeDirectSlots.offer(poolIdx)
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        sink.onRawFeedBytes(bytes, bytes.size, receivedAtMs)
    }

    private fun dispatchBinaryFrameZeroCopy(bytes: ByteString, receivedAtMs: Long, isBinance: Boolean = false) {
        val sz = bytes.size
        if (running.get() && sz <= DIRECT_FRAME_CAP_BYTES) {
            ensureFeedParserThreadStarted()
            val ticket = tryClaimParseSlot()
            if (ticket >= 0L) {
                val slotIdx = (ticket and PARSE_RING_MASK.toLong()).toInt()
                val buf = parseRingBufs[slotIdx]
                buf.clear()
                buf.put(bytes.asByteBuffer())
                buf.flip()
                parseRingLen[slotIdx] = sz
                parseRingTsMs[slotIdx] = receivedAtMs
                parseRingIsBinance[slotIdx] = isBinance
                parseRingSeq[slotIdx].set(ticket + 1L)
                LockSupport.unpark(parserThread)
                return
            }
        }
        val poolIdx = if (sz <= DIRECT_FRAME_CAP_BYTES) freeDirectSlots.poll() else null
        if (poolIdx != null) {
            val buf = directFramePool[poolIdx]
            buf.clear()
            buf.put(bytes.asByteBuffer())
            buf.flip()
            sink.onRawDirectFrame(buf, sz, poolIdx, receivedAtMs, releasePoolSlot)
            return
        }
        val raw = bytes.toByteArray()
        sink.onRawFeedBytes(raw, raw.size, receivedAtMs)
    }

    val liveOrderClient: LiveOrderClient = MexcRestLiveClient()

    fun updateCredentials(config: ApiCredentialsConfig) {
        val prev = apiCredentials
        apiCredentials = config
        if (running.get()) {
            val shouldBeLive = !config.paperTrading && config.hasCredentials
            val wasLive = !prev.paperTrading && prev.hasCredentials
            if (shouldBeLive && (!wasLive || prev.apiKey != config.apiKey || !userStreamConnected)) {
                restIoScheduler.execute { renewOrConnectUserDataStreamSync() }
            } else if (!shouldBeLive && (wasLive || userStreamWs != null)) {
                restIoScheduler.execute { stopUserDataStream() }
            }
        }
    }

    fun getSymbolRules(idx: Int): SymbolRules = symbolRules[idx.coerceIn(0, SovereignConfig.PAIR_COUNT - 1)]

    fun getMexcMessageCount(): Long = mexcMsgCounter.get()
    fun getBinanceMessageCount(): Long = binanceMsgCounter.get()
    fun getRateQueueDepth(): Int = restScheduler.totalSize()
    fun getRateQueueDepth(priority: RestPriority): Int = restScheduler.size(priority)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        ensureFeedParserThreadStarted()
        restIoScheduler.execute {
            syncServerTimeSync()
            hydrateMarketsSync()
            // Hydrate all 10 live top-of-book quotes immediately before slow per-symbol kline seeding
            fetchBookTickersSync(fetchMexc = true, fetchBinance = true)
            if (running.get()) {
                ioScheduler.execute {
                    if (running.get()) {
                        connectMexcWebSocket()
                        connectBinanceWebSocket()
                    }
                }
                if (!apiCredentials.paperTrading && apiCredentials.hasCredentials) {
                    renewOrConnectUserDataStreamSync()
                }
                seedInitialCandlesSync()
            }
        }
        ioScheduler.scheduleAtFixedRate({
            try {
                if (running.get()) {
                    if (mexcConnected) {
                        mexcWs?.send("{\"method\":\"PING\"}")
                    }
                    if (userStreamConnected) {
                        userStreamWs?.send("{\"method\":\"PING\"}")
                    }
                }
            } catch (_: Throwable) {
            }
        }, 20, 20, TimeUnit.SECONDS)

        restIoScheduler.scheduleAtFixedRate({
            try {
                if (running.get()) {
                    syncServerTimeSync()
                }
            } catch (_: Throwable) {
            }
        }, 30, 30, TimeUnit.SECONDS)

        restIoScheduler.scheduleAtFixedRate({
            try {
                if (running.get() && !apiCredentials.paperTrading && apiCredentials.hasCredentials) {
                    val now = nowMsFn()
                    val currentKey = listenKey
                    if (currentKey == null || now - lastListenKeyRenewMs >= LISTEN_KEY_RENEW_INTERVAL_MS) {
                        renewOrConnectUserDataStreamSync()
                    }
                    if (now - lastOpenOrdersSyncMs >= OPEN_ORDERS_SYNC_INTERVAL_MS) {
                        lastOpenOrdersSyncMs = now
                        reconcileOpenOrdersAsync()
                    }
                }
            } catch (_: Throwable) {
            }
        }, 10, 10, TimeUnit.SECONDS)
    }

    /**
     * Triggered by FastBrainActor's 1s watchdog when any pair lacks a fresh WS book tick (>= 1.5s)
     * or when Binance WS is unreachable on mobile carriers (keeps quiet/low-volume pairs 10/10 LIVE).
     */
    fun triggerRestTickerRefresh(fetchMexc: Boolean, fetchBinance: Boolean) {
        if (!running.get() || (!fetchMexc && !fetchBinance)) return
        val now = nowMsFn()
        if (now < rateLimitCooldownUntilMs && fetchMexc && !fetchBinance) return
        if (now - lastRestTickerRefreshMs < TICKER_REFRESH_COOLDOWN_MS) return
        if (!restTickerInFlight.compareAndSet(false, true)) return
        lastRestTickerRefreshMs = now
        restIoScheduler.execute {
            try {
                if (running.get()) {
                    fetchBookTickersSync(fetchMexc = fetchMexc, fetchBinance = fetchBinance)
                }
            } finally {
                restTickerInFlight.set(false)
            }
        }
    }

    fun stop() {
        running.set(false)
        mexcReconnectPending.set(false)
        binanceReconnectPending.set(false)
        userStreamReconnectPending.set(false)
        mexcConnected = false
        binanceConnected = false
        val prevMexc = mexcWs
        mexcWs = null
        prevMexc?.close(1000, "Engine stopped")
        val prevBinance = binanceWs
        binanceWs = null
        prevBinance?.close(1000, "Engine stopped")
        stopUserDataStream()
        sink.onFeedConnectionChanged(mexcConnected = false, binanceConnected = false, note = "Disconnected")
    }

    fun shutdown() {
        stop()
        parserAlive = false
        parserThread?.let { LockSupport.unpark(it) }
        try {
            parserThread?.join(1_000L)
        } catch (_: InterruptedException) {
        }
        parserThread = null
        ioScheduler.shutdown()
        restIoScheduler.shutdown()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    /**
     * Android Translation Guard #2: Async REST /api/v3/depth?limit=20 triggered when CROSSED_BOOK_SHIELD detects bid >= ask.
     */
    fun triggerDepthResync(symbolIndex: Int) {
        if (symbolIndex !in 0 until SovereignConfig.PAIR_COUNT || !running.get()) return
        val now = nowMsFn()
        synchronized(depthResyncPending) {
            if (depthResyncPending[symbolIndex] || now - lastDepthResyncMs[symbolIndex] < 1_000L) {
                return
            }
            depthResyncPending[symbolIndex] = true
            lastDepthResyncMs[symbolIndex] = now
        }
        val exSymbol = SovereignConfig.EXCHANGE_SYMBOLS[symbolIndex]
        enqueueRateLimitedRest(
            priority = RestPriority.P2_BACKGROUND,
            onShed = {
                synchronized(depthResyncPending) {
                    depthResyncPending[symbolIndex] = false
                }
                reportRestError("DEPTH_$exSymbol", "RATE_QUEUE_SHED")
            },
        ) {
            try {
                val req = Request.Builder()
                    .url("$MEXC_REST_BASE/api/v3/depth?symbol=$exSymbol&limit=20")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 429 || resp.code == 418) {
                        handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "DEPTH_$exSymbol")
                        return@use
                    }
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrEmpty()) {
                        val obj = MiniJson.parse(body)?.asObj()
                        val bidsArr = obj?.get("bids")?.asArr()
                        val asksArr = obj?.get("asks")?.asArr()
                        if (bidsArr != null && asksArr != null && bidsArr.isNotEmpty() && asksArr.isNotEmpty()) {
                            val n = min(MAX_DEPTH_LEVELS, min(bidsArr.size, asksArr.size))
                            val bp = DoubleArray(n)
                            val bq = DoubleArray(n)
                            val ap = DoubleArray(n)
                            val aq = DoubleArray(n)
                            var validN = 0
                            for (i in 0 until n) {
                                val bPair = bidsArr[i].asArr() ?: continue
                                val aPair = asksArr[i].asArr() ?: continue
                                val bPrice = parseJsonNumberOrStr(bPair.getOrNull(0))
                                val bQty = parseJsonNumberOrStr(bPair.getOrNull(1))
                                val aPrice = parseJsonNumberOrStr(aPair.getOrNull(0))
                                val aQty = parseJsonNumberOrStr(aPair.getOrNull(1))
                                if (bPrice > 0.0 && bQty > 0.0 && aPrice > 0.0 && aQty > 0.0) {
                                    bp[validN] = bPrice
                                    bq[validN] = bQty
                                    ap[validN] = aPrice
                                    aq[validN] = aQty
                                    validN++
                                }
                            }
                            if (validN > 0 && bp[0] < ap[0]) {
                                sink.onMexcDepthResync(symbolIndex, bp, bq, ap, aq, validN, nowMsFn())
                            }
                        }
                    } else {
                        reportRestError("DEPTH_$exSymbol", "HTTP_${resp.code}")
                    }
                }
            } catch (e: Exception) {
                reportRestError("DEPTH_$exSymbol", e.message ?: "NET_ERR")
            } finally {
                synchronized(depthResyncPending) {
                    depthResyncPending[symbolIndex] = false
                }
            }
        }
    }

    private fun handleRateLimitResponse(
        httpCode: Int,
        retryAfterHeader: String?,
        attempt: Int,
        context: String,
    ): Long {
        val now = nowMsFn()
        val backoffMs = RestBackoffPolicy.computeBackoffMs(
            httpCode = httpCode,
            retryAfterHeader = retryAfterHeader,
            attempt = attempt,
            jitterSeedMs = now,
        )
        rateLimitCooldownUntilMs = max(rateLimitCooldownUntilMs, now + backoffMs)
        rateLimitHits++
        val note = "MEXC $context HTTP_$httpCode cooldown ${backoffMs}ms"
        lastRestError = note
        sink.onRestRateLimitState(rateLimitCooldownUntilMs, rateLimitHits, note)
        return backoffMs
    }

    private fun reportRestError(context: String, detail: String) {
        val note = "$context: $detail"
        lastRestError = note
        sink.onRestRateLimitState(rateLimitCooldownUntilMs, rateLimitHits, note)
    }

    private fun enqueueRateLimitedRest(
        priority: RestPriority = RestPriority.P2_BACKGROUND,
        onShed: (() -> Unit)? = null,
        task: () -> Unit,
    ) {
        val enqueued = restScheduler.enqueue(priority, task, onShed)
        if (!enqueued) return
        synchronized(restDrainLock) {
            scheduleDrainLocked()
        }
    }

    private fun scheduleDrainLocked() {
        if (restDrainScheduled) return
        val now = nowMsFn()
        val earliestDispatch = max(lastRestDispatchMs + MIN_REST_INTERVAL_MS, rateLimitCooldownUntilMs)
        val delay = max(0L, earliestDispatch - now)
        restDrainScheduled = true
        restIoScheduler.schedule({ drainNextRestTask() }, delay, TimeUnit.MILLISECONDS)
    }

    private fun drainNextRestTask() {
        val nextTask: (() -> Unit)?
        synchronized(restDrainLock) {
            restDrainScheduled = false
            val now = nowMsFn()
            val earliestDispatch = max(lastRestDispatchMs + MIN_REST_INTERVAL_MS, rateLimitCooldownUntilMs)
            if (now < earliestDispatch) {
                if (!restScheduler.isEmpty()) {
                    scheduleDrainLocked()
                }
                return
            }
            nextTask = restScheduler.pollNext()
            if (nextTask != null) {
                lastRestDispatchMs = now
                if (!restScheduler.isEmpty()) {
                    scheduleDrainLocked()
                }
            }
        }
        nextTask?.invoke()
    }

    internal fun applyTimeSyncSample(srvTime: Long, t0: Long, t1: Long, isBinance: Boolean) {
        if (srvTime <= 0L) return
        val rttMs = max(0L, t1 - t0)
        val midpoint = t0 + (rttMs ushr 1)
        val offsetSample = srvTime - midpoint
        val boundedRtt = max(2L, rttMs)
        if (isBinance) {
            val prevMin = binanceMinRttMs
            val nextMin = if (prevMin == Long.MAX_VALUE) boundedRtt else min(prevMin, boundedRtt)
            binanceMinRttMs = nextMin
            binanceMinRttFloorMs = max(DEFAULT_MIN_RTT_FLOOR_MS, min(50L, nextMin ushr 1))
            val spikeProbe = binanceTimeSynced &&
                prevMin != Long.MAX_VALUE &&
                rttMs > max(500L, prevMin * 4L) &&
                kotlin.math.abs(offsetSample - binanceTimeOffsetMs) <= 1_000L
            if (!spikeProbe) {
                binanceTimeOffsetMs = offsetSample
                binanceTimeSynced = true
            }
        } else {
            val prevMin = mexcMinRttMs
            val nextMin = if (prevMin == Long.MAX_VALUE) boundedRtt else min(prevMin, boundedRtt)
            mexcMinRttMs = nextMin
            mexcMinRttFloorMs = max(DEFAULT_MIN_RTT_FLOOR_MS, min(50L, nextMin ushr 1))
            val spikeProbe = mexcTimeSynced &&
                prevMin != Long.MAX_VALUE &&
                rttMs > max(500L, prevMin * 4L) &&
                kotlin.math.abs(offsetSample - serverTimeOffsetMs) <= 1_000L
            if (!spikeProbe) {
                serverTimeOffsetMs = offsetSample
                mexcTimeSynced = true
            }
        }
    }

    private fun syncServerTimeSync() {
        try {
            val t0 = nowMsFn()
            val req = Request.Builder().url("$MEXC_REST_BASE/api/v3/time").get().build()
            client.newCall(req).execute().use { resp ->
                val t1 = nowMsFn()
                if (resp.code == 429 || resp.code == 418) {
                    handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "TIME")
                    return@use
                }
                val body = resp.body?.string() ?: return@use
                if (!resp.isSuccessful) {
                    reportRestError("TIME", "HTTP_${resp.code}")
                    return@use
                }
                val obj = MiniJson.parse(body)?.asObj() ?: return@use
                val srvTime = obj["serverTime"]?.asLong() ?: return@use
                applyTimeSyncSample(srvTime, t0, t1, isBinance = false)
            }
        } catch (e: Exception) {
            reportRestError("TIME", e.message ?: "NET_ERR")
        }
        try {
            val t0 = nowMsFn()
            val req = Request.Builder().url(BINANCE_TIME_URL).get().build()
            client.newCall(req).execute().use { resp ->
                val t1 = nowMsFn()
                val body = resp.body?.string() ?: return@use
                if (resp.isSuccessful) {
                    val obj = MiniJson.parse(body)?.asObj() ?: return@use
                    val srvTime = obj["serverTime"]?.asLong() ?: return@use
                    applyTimeSyncSample(srvTime, t0, t1, isBinance = true)
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Android Translation Guard #1: Real dynamic precision from MEXC /api/v3/exchangeInfo.
     */
    private fun hydrateMarketsSync() {
        try {
            val req = Request.Builder().url("$MEXC_REST_BASE/api/v3/exchangeInfo").get().build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 429 || resp.code == 418) {
                    handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "EXCHANGE_INFO")
                    return
                }
                val body = resp.body?.string() ?: return
                if (!resp.isSuccessful) {
                    reportRestError("EXCHANGE_INFO", "HTTP_${resp.code}")
                    return
                }
                val root = MiniJson.parse(body)?.asObj() ?: return
                val symbolsArr = root["symbols"]?.asArr() ?: return
                for (entry in symbolsArr) {
                    val symObj = entry.asObj() ?: continue
                    val rawSym = symObj["symbol"]?.asStr() ?: continue
                    val idx = SovereignConfig.symbolIndexOf(rawSym)
                    if (idx < 0) continue

                    val quotePrec = symObj["quoteAssetPrecision"]?.asInt(-1)
                        ?.takeIf { it > 0 } ?: symObj["quotePrecision"]?.asInt(4) ?: 4
                    val basePrecStr = symObj["baseSizePrecision"]?.asStr("") ?: ""
                    val quoteMinStr = symObj["quoteAmountPrecision"]?.asStr("") ?: ""

                    var tickSize = 10.0.pow(-quotePrec.coerceIn(1, 10))
                    var stepSize = basePrecStr.toDoubleOrNull()?.takeIf { it > 0.0 }
                        ?: 10.0.pow(-(symObj["baseAssetPrecision"]?.asInt(4) ?: 4).coerceIn(1, 10))
                    var minNotional = quoteMinStr.toDoubleOrNull()?.takeIf { it >= 1.0 }
                        ?: SovereignConfig.DEFAULT_MIN_NOTIONAL_USDT

                    val filters = symObj["filters"]?.asArr()
                    if (filters != null) {
                        for (f in filters) {
                            val fObj = f.asObj() ?: continue
                            when (fObj["filterType"]?.asStr()) {
                                "PRICE_FILTER" -> {
                                    val t = parseJsonNumberOrStr(fObj["tickSize"])
                                    if (t > 0.0) tickSize = t
                                }
                                "LOT_SIZE" -> {
                                    val s = parseJsonNumberOrStr(fObj["stepSize"])
                                    if (s > 0.0) stepSize = s
                                }
                                "MIN_NOTIONAL", "NOTIONAL" -> {
                                    val m = parseJsonNumberOrStr(fObj["minNotional"])
                                    if (m >= 1.0) minNotional = m
                                }
                            }
                        }
                    }

                    val updated = SymbolRules(
                        symbol = SovereignConfig.TRADING_PAIRS[idx],
                        tickSize = tickSize,
                        stepSize = stepSize,
                        minAmount = stepSize,
                        minNotional = max(SovereignConfig.DEFAULT_MIN_NOTIONAL_USDT, minNotional),
                    )
                    symbolRules[idx] = updated
                    sink.onSymbolRulesUpdated(idx, updated)
                }
            }
        } catch (e: Exception) {
            reportRestError("EXCHANGE_INFO", e.message ?: "NET_ERR")
        }
    }

    private fun seedInitialCandlesSync() {
        for (i in 0 until SovereignConfig.PAIR_COUNT) {
            if (!running.get()) return
            if (nowMsFn() < rateLimitCooldownUntilMs) return
            val exSym = SovereignConfig.EXCHANGE_SYMBOLS[i]
            try {
                val req = Request.Builder()
                    .url("$MEXC_REST_BASE/api/v3/klines?symbol=$exSym&interval=1m&limit=250")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 429 || resp.code == 418) {
                        handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "KLINES_$exSym")
                        return
                    }
                    val body = resp.body?.string() ?: return@use
                    if (!resp.isSuccessful) {
                        reportRestError("KLINES_$exSym", "HTTP_${resp.code}")
                        return@use
                    }
                    val rows = MiniJson.parse(body)?.asArr() ?: return@use
                    for (r in rows) {
                        val row = r.asArr() ?: continue
                        if (row.size < 5) continue
                        val ts = row[0].asLong(0L)
                        val high = parseJsonNumberOrStr(row[2])
                        val low = parseJsonNumberOrStr(row[3])
                        val close = parseJsonNumberOrStr(row[4])
                        if (ts > 0L && high > 0.0 && low > 0.0 && close > 0.0) {
                            sink.onCandleSeed(i, high, low, close, ts)
                        }
                    }
                }
                Thread.sleep(60L)
            } catch (e: Exception) {
                reportRestError("KLINES_$exSym", e.message ?: "NET_ERR")
            }
        }
    }

    private fun fetchBookTickersSync(fetchMexc: Boolean, fetchBinance: Boolean) {
        if (fetchMexc && nowMsFn() >= rateLimitCooldownUntilMs) {
            try {
                val req = Request.Builder().url("$MEXC_REST_BASE/api/v3/ticker/bookTicker").get().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 429 || resp.code == 418) {
                        handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "BOOK_TICKER")
                        return@use
                    }
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrEmpty()) {
                        emitBookTickerJsonArray(body, isBinance = false)
                    } else if (!resp.isSuccessful) {
                        reportRestError("MEXC_BOOK_TICKER", "HTTP_${resp.code}")
                    }
                }
            } catch (e: Exception) {
                reportRestError("MEXC_BOOK_TICKER", e.message ?: "NET_ERR")
            }
        }
        if (fetchBinance) {
            try {
                val req = Request.Builder().url(BINANCE_REST_BOOK_URL).get().build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrEmpty()) {
                        emitBookTickerJsonArray(body, isBinance = true)
                    } else if (!resp.isSuccessful) {
                        reportRestError("BINANCE_BOOK_TICKER", "HTTP_${resp.code}")
                    }
                }
            } catch (e: Exception) {
                reportRestError("BINANCE_BOOK_TICKER", e.message ?: "NET_ERR")
            }
        }
    }

    internal fun emitBookTickerJsonArray(jsonBody: String, isBinance: Boolean) {
        val arr = MiniJson.parse(jsonBody)?.asArr() ?: return
        val n = SovereignConfig.PAIR_COUNT
        val bids = DoubleArray(n)
        val bidQtys = DoubleArray(n)
        val asks = DoubleArray(n)
        val askQtys = DoubleArray(n)
        var mask = 0
        for (entry in arr) {
            val obj = entry.asObj() ?: continue
            val sym = obj["symbol"]?.asStr() ?: continue
            val idx = SovereignConfig.symbolIndexOf(sym)
            if (idx !in 0 until n) continue
            val b = parseJsonNumberOrStr(obj["bidPrice"])
            val a = parseJsonNumberOrStr(obj["askPrice"])
            val isTier1 = (idx == SovereignConfig.BTC_INDEX || idx == SovereignConfig.ETH_INDEX)
            if (!b.isFinite() || !a.isFinite() || b <= 0.0 || a <= 0.0 || b > a || (!isTier1 && b == a)) continue
            val bq = parseJsonNumberOrStr(obj["bidQty"]).let { if (it.isFinite() && it > 0.0) it else 1.0 }
            val aq = parseJsonNumberOrStr(obj["askQty"]).let { if (it.isFinite() && it > 0.0) it else 1.0 }
            bids[idx] = b
            bidQtys[idx] = bq
            asks[idx] = a
            askQtys[idx] = aq
            mask = mask or (1 shl idx)
        }
        if (mask != 0) {
            sink.onRestBookTickers(bids, bidQtys, asks, askQtys, mask, isBinance, nowMsFn())
        }
    }

    /**
     * Live Private User Data Stream (MEXC v3 listenKey lifecycle + WS push for private orders/deals).
     */
    private fun renewOrConnectUserDataStreamSync() {
        val creds = apiCredentials
        if (!running.get() || creds.paperTrading || !creds.hasCredentials) {
            stopUserDataStream()
            return
        }
        val existingKey = listenKey
        if (existingKey == null) {
            val createdKey = requestListenKeySync(creds, isPut = false, existingKey = null) ?: return
            listenKey = createdKey
            lastListenKeyRenewMs = nowMsFn()
            ioScheduler.execute { connectUserDataWebSocket(createdKey) }
        } else {
            val ok = requestListenKeySync(creds, isPut = true, existingKey = existingKey) != null
            if (ok) {
                lastListenKeyRenewMs = nowMsFn()
                if (!userStreamConnected && userStreamWs == null) {
                    ioScheduler.execute { connectUserDataWebSocket(existingKey) }
                }
            } else {
                val createdKey = requestListenKeySync(creds, isPut = false, existingKey = null) ?: return
                listenKey = createdKey
                lastListenKeyRenewMs = nowMsFn()
                ioScheduler.execute { connectUserDataWebSocket(createdKey) }
            }
        }
    }

    private fun requestListenKeySync(
        creds: ApiCredentialsConfig,
        isPut: Boolean,
        existingKey: String?,
    ): String? {
        try {
            val ts = System.currentTimeMillis() + serverTimeOffsetMs
            val query = if (isPut && existingKey != null) {
                "listenKey=$existingKey&recvWindow=5000&timestamp=$ts"
            } else {
                "recvWindow=5000&timestamp=$ts"
            }
            val sig = hmacSha256Hex(creds.apiSecret, query)
            val url = "$MEXC_REST_BASE/api/v3/userDataStream?$query&signature=$sig"
            val builder = Request.Builder().url(url).header("X-MEXC-APIKEY", creds.apiKey)
            val req = if (isPut) builder.put(ByteArray(0).toRequestBody(null)).build() else builder.post(ByteArray(0).toRequestBody(null)).build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 429 || resp.code == 418) {
                    handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "LISTEN_KEY")
                    return null
                }
                val body = resp.body?.string() ?: ""
                if (resp.isSuccessful) {
                    val key = MiniJson.parse(body)?.asObj()?.get("listenKey")?.asStr()?.takeIf { it.isNotEmpty() }
                    return key ?: existingKey
                } else {
                    reportRestError("LISTEN_KEY", "HTTP_${resp.code}")
                    return null
                }
            }
        } catch (e: Exception) {
            reportRestError("LISTEN_KEY", e.message ?: "NET_ERR")
            return null
        }
    }

    private fun connectUserDataWebSocket(key: String) {
        if (!running.get() || apiCredentials.paperTrading) return
        userStreamReconnectPending.set(false)
        val prevWs = userStreamWs
        userStreamWs = null
        prevWs?.close(1000, "Reconnect")
        val req = Request.Builder().url("$MEXC_WS_URL?listenKey=$key").build()
        userStreamWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (userStreamWs !== webSocket) return
                userStreamConnected = true
                userStreamReconnectAttempt = 0
                webSocket.send(
                    """{"method":"SUBSCRIPTION","params":["spot@private.orders.v3.api.pb","spot@private.deals.v3.api.pb"]}"""
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (userStreamWs !== webSocket) return
                if (text.contains("\"d\":") || text.contains("\"executionReport\"") || text.contains("\"orderId\"")) {
                    handlePrivateStreamMessage(text)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (userStreamWs !== webSocket) return
                handlePrivateBinaryFrame(bytes)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (userStreamWs !== webSocket) return
                userStreamConnected = false
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (userStreamWs !== webSocket) return
                userStreamWs = null
                userStreamConnected = false
                if (running.get() && code != 1000) {
                    scheduleUserStreamReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (userStreamWs !== webSocket) return
                userStreamWs = null
                userStreamConnected = false
                reportRestError("USER_STREAM", t.message ?: "WS_FAILURE")
                scheduleUserStreamReconnect()
            }
        })
    }

    private fun scheduleUserStreamReconnect() {
        if (!running.get() || apiCredentials.paperTrading || !apiCredentials.hasCredentials) return
        if (!userStreamReconnectPending.compareAndSet(false, true)) return
        val delayMs = min(20_000L, (1_500.0 * 1.8.pow(userStreamReconnectAttempt++)).toLong())
        restIoScheduler.schedule({
            userStreamReconnectPending.set(false)
            if (running.get() && !apiCredentials.paperTrading && apiCredentials.hasCredentials) {
                renewOrConnectUserDataStreamSync()
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun stopUserDataStream() {
        userStreamConnected = false
        val prevWs = userStreamWs
        userStreamWs = null
        prevWs?.close(1000, "User stream stopped")
        val keyToClose = listenKey
        listenKey = null
        val creds = apiCredentials
        if (keyToClose != null && creds.hasCredentials && !creds.paperTrading) {
            try {
                val ts = System.currentTimeMillis() + serverTimeOffsetMs
                val query = "listenKey=$keyToClose&recvWindow=5000&timestamp=$ts"
                val sig = hmacSha256Hex(creds.apiSecret, query)
                val req = Request.Builder()
                    .url("$MEXC_REST_BASE/api/v3/userDataStream?$query&signature=$sig")
                    .header("X-MEXC-APIKEY", creds.apiKey)
                    .delete()
                    .build()
                client.newCall(req).execute().close()
            } catch (e: Exception) {
                lastRestError = "DELETE_LISTEN_KEY: ${e.message ?: "NET_ERR"}"
            }
        }
    }

    /**
     * 10s Dead-Man's Switch: signed GET /api/v3/openOrders reconciliation for any symbols with resting orders.
     */
    internal fun reconcileOpenOrdersAsync() {
        val creds = apiCredentials
        if (!running.get() || creds.paperTrading || !creds.hasCredentials) return
        val activeSyms = sink.getActiveLiveSymbols()
        if (activeSyms.isEmpty()) return
        for (sym in activeSyms) {
            val exSym = sym.replace("/", "")
            enqueueRateLimitedRest(priority = RestPriority.P2_BACKGROUND) {
                try {
                    val ts = System.currentTimeMillis() + serverTimeOffsetMs
                    val query = "symbol=$exSym&recvWindow=5000&timestamp=$ts"
                    val sig = hmacSha256Hex(creds.apiSecret, query)
                    val req = Request.Builder()
                        .url("$MEXC_REST_BASE/api/v3/openOrders?$query&signature=$sig")
                        .header("X-MEXC-APIKEY", creds.apiKey)
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.code == 429 || resp.code == 418) {
                            handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "OPEN_ORDERS_$exSym")
                            return@use
                        }
                        val body = resp.body?.string() ?: return@use
                        if (!resp.isSuccessful) {
                            reportRestError("OPEN_ORDERS_$exSym", "HTTP_${resp.code}")
                            return@use
                        }
                        val arr = MiniJson.parse(body)?.asArr() ?: return@use
                        for (entry in arr) {
                            val o = entry.asObj() ?: continue
                            val oid = o["orderId"]?.asStr()?.ifEmpty { o["clientOrderId"]?.asStr("") ?: "" } ?: ""
                            if (oid.isEmpty()) continue
                            val canonicalSym = normalizeSymbol(o["symbol"]?.asStr() ?: exSym)
                            val sideStr = o["side"]?.asStr()?.uppercase() ?: "BUY"
                            val side = if (sideStr == "SELL") OrderSide.SELL else OrderSide.BUY
                            val status = o["status"]?.asStr()?.ifEmpty { "NEW" } ?: "NEW"
                            val px = parseJsonNumberOrStr(o["price"])
                            val filled = parseJsonNumberOrStr(o["executedQty"])
                            val tsEv = o["updateTime"]?.asLong(0L)?.takeIf { it > 0L }
                                ?: o["time"]?.asLong(0L)?.takeIf { it > 0L }
                                ?: nowMsFn()
                            sink.onLivePrivateOrder(oid, canonicalSym, side, status, px, filled, tsEv)
                        }
                    }
                } catch (e: Exception) {
                    reportRestError("OPEN_ORDERS_$exSym", e.message ?: "NET_ERR")
                }
            }
        }
    }

    internal fun handlePrivateStreamMessage(text: String) {
        val root = MiniJson.parse(text)?.asObj() ?: return
        val channel = root["c"]?.asStr()?.ifEmpty { root["channel"]?.asStr("") ?: "" } ?: ""
        val rawSym = root["s"]?.asStr()?.ifEmpty { root["symbol"]?.asStr("") ?: "" } ?: ""
        val dObj = root["d"]?.asObj()
        val nowTs = root["t"]?.asLong(0L)?.takeIf { it > 0L } ?: nowMsFn()

        if (channel.contains("private.orders") && dObj != null) {
            val exId = dObj["i"]?.asStr()?.ifEmpty { dObj["orderId"]?.asStr("") ?: "" } ?: ""
            val clientOid = dObj["c"]?.asStr()?.ifEmpty { dObj["clientOrderId"]?.asStr("") ?: "" } ?: ""
            val oid = exId.ifEmpty { clientOid }
            if (oid.isEmpty()) return
            val canonicalSym = normalizeSymbol(rawSym.ifEmpty { dObj["s"]?.asStr("") ?: "" })
            val sideInt = dObj["S"]?.asInt(0) ?: 0
            val sideStr = dObj["side"]?.asStr()?.uppercase() ?: ""
            val side = if (sideInt == 2 || sideStr == "SELL") OrderSide.SELL else OrderSide.BUY
            val status = decodeMexcPrivateOrderStatus(dObj["s"], dObj["status"]?.asStr())
            val px = parseJsonNumberOrStr(dObj["p"]).takeIf { it > 0.0 } ?: parseJsonNumberOrStr(dObj["price"])
            val filled = parseJsonNumberOrStr(dObj["cv"]).takeIf { it > 0.0 }
                ?: parseJsonNumberOrStr(dObj["z"]).takeIf { it > 0.0 }
                ?: parseJsonNumberOrStr(dObj["executedQty"])
            val ts = dObj["O"]?.asLong(0L)?.takeIf { it > 0L } ?: nowTs
            sink.onLivePrivateOrder(oid, canonicalSym, side, status, px, filled, ts)
            return
        }

        if (channel.contains("private.deals") && dObj != null) {
            val oid = dObj["i"]?.asStr()?.ifEmpty { dObj["orderId"]?.asStr("") ?: "" }?.takeIf { it.isNotEmpty() }
            val canonicalSym = normalizeSymbol(rawSym.ifEmpty { dObj["s"]?.asStr("") ?: "" })
            val sideInt = dObj["S"]?.asInt(0) ?: 0
            val sideStr = dObj["side"]?.asStr()?.uppercase() ?: ""
            val side = if (sideInt == 2 || sideStr == "SELL") OrderSide.SELL else OrderSide.BUY
            val px = parseJsonNumberOrStr(dObj["p"]).takeIf { it > 0.0 } ?: parseJsonNumberOrStr(dObj["price"])
            val qty = parseJsonNumberOrStr(dObj["v"]).takeIf { it > 0.0 } ?: parseJsonNumberOrStr(dObj["qty"])
            val fee = parseJsonNumberOrStr(dObj["n"]).takeIf { it >= 0.0 } ?: parseJsonNumberOrStr(dObj["commission"])
            val ts = dObj["t"]?.asLong(0L)?.takeIf { it > 0L } ?: nowTs
            if (px > 0.0 && qty > 0.0) {
                sink.onLivePrivateTrade(oid, canonicalSym, side, px, qty, fee, ts)
            }
        }
    }

    private fun handlePrivateBinaryFrame(bytes: ByteString) {
        val raw = bytes.toByteArray()
        var pos = 0
        var channel = ""
        var sym = ""
        var sendTime = nowMsFn()
        var payload: ByteArray? = null
        var payloadField = 0
        while (pos < raw.size) {
            val tag = readVarint(raw, pos)
            pos = nextVarintPos(raw, pos)
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            when (wire) {
                0 -> pos = nextVarintPos(raw, pos)
                2 -> {
                    val len = readVarint(raw, pos).toInt()
                    pos = nextVarintPos(raw, pos)
                    if (len < 0 || pos + len > raw.size) return
                    when (field) {
                        1 -> channel = String(raw, pos, len, Charsets.UTF_8)
                        3 -> sym = String(raw, pos, len, Charsets.UTF_8)
                        304, 305, 306, 307, 308 -> {
                            payload = raw.copyOfRange(pos, pos + len)
                            payloadField = field
                        }
                    }
                    pos += len
                }
                else -> return
            }
            if (field == 6 && wire == 0) {
                // sendTime handled cleanly
            }
        }
        val pl = payload ?: return
        val canonicalSym = normalizeSymbol(sym)
        if (channel.contains("private.orders") || payloadField == 304 || payloadField == 307) {
            var oid = ""
            var clientOid = ""
            var price = 0.0
            var cumQty = 0.0
            var tradeType = 1
            var statusCode = 1
            var p = 0
            while (p < pl.size) {
                val tag = readVarint(pl, p)
                p = nextVarintPos(pl, p)
                val f = (tag ushr 3).toInt()
                val w = (tag and 7L).toInt()
                when (w) {
                    0 -> {
                        val v = readVarint(pl, p).toInt()
                        p = nextVarintPos(pl, p)
                        when (f) {
                            11 -> tradeType = v
                            17, 18 -> statusCode = v
                        }
                    }
                    2 -> {
                        val len = readVarint(pl, p).toInt()
                        p = nextVarintPos(pl, p)
                        if (len < 0 || p + len > pl.size) return
                        val s = String(pl, p, len, Charsets.UTF_8)
                        when (f) {
                            1 -> oid = s
                            2 -> clientOid = s
                            3 -> price = s.toDoubleOrNull() ?: price
                            6 -> cumQty = s.toDoubleOrNull() ?: cumQty
                        }
                        p += len
                    }
                    else -> return
                }
            }
            val finalId = oid.ifEmpty { clientOid }
            if (finalId.isNotEmpty()) {
                val side = if (tradeType == 2) OrderSide.SELL else OrderSide.BUY
                val statusStr = when (statusCode) {
                    2 -> "FILLED"
                    3 -> "PARTIALLY_FILLED"
                    4 -> "CANCELED"
                    5 -> "CANCELED"
                    else -> "NEW"
                }
                sink.onLivePrivateOrder(finalId, canonicalSym, side, statusStr, price, cumQty, sendTime)
            }
        } else if (channel.contains("private.deals") || payloadField == 306) {
            var oid: String? = null
            var price = 0.0
            var qty = 0.0
            var fee = 0.0
            var tradeType = 1
            var p = 0
            while (p < pl.size) {
                val tag = readVarint(pl, p)
                p = nextVarintPos(pl, p)
                val f = (tag ushr 3).toInt()
                val w = (tag and 7L).toInt()
                when (w) {
                    0 -> {
                        val v = readVarint(pl, p).toInt()
                        p = nextVarintPos(pl, p)
                        if (f == 3 || f == 4) tradeType = v
                    }
                    2 -> {
                        val len = readVarint(pl, p).toInt()
                        p = nextVarintPos(pl, p)
                        if (len < 0 || p + len > pl.size) return
                        val s = String(pl, p, len, Charsets.UTF_8)
                        when (f) {
                            1 -> price = s.toDoubleOrNull() ?: price
                            2 -> qty = s.toDoubleOrNull() ?: qty
                            5 -> oid = s
                            7 -> fee = s.toDoubleOrNull() ?: fee
                        }
                        p += len
                    }
                    else -> return
                }
            }
            if (price > 0.0 && qty > 0.0) {
                val side = if (tradeType == 2) OrderSide.SELL else OrderSide.BUY
                sink.onLivePrivateTrade(oid, canonicalSym, side, price, qty, fee, sendTime)
            }
        }
    }

    private fun readVarint(buf: ByteArray, start: Int): Long {
        var v = 0L
        var shift = 0
        var idx = start
        while (idx < buf.size && shift < 63) {
            val b = buf[idx].toInt() and 0xFF
            v = v or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
            idx++
        }
        return v
    }

    private fun nextVarintPos(buf: ByteArray, start: Int): Int {
        var idx = start
        while (idx < buf.size) {
            if ((buf[idx].toInt() and 0x80) == 0) return idx + 1
            idx++
        }
        return idx
    }

    private fun decodeMexcPrivateOrderStatus(sVal: MiniJson.Val?, statusStr: String?): String {
        if (!statusStr.isNullOrBlank()) return statusStr.uppercase()
        return when (sVal) {
            is MiniJson.Val.Num -> when (sVal.v.toInt()) {
                1 -> "NEW"
                2 -> "FILLED"
                3 -> "PARTIALLY_FILLED"
                4 -> "CANCELED"
                5 -> "CANCELED"
                else -> "NEW"
            }
            is MiniJson.Val.Str -> when (sVal.v.uppercase()) {
                "1" -> "NEW"
                "2" -> "FILLED"
                "3" -> "PARTIALLY_FILLED"
                "4", "5" -> "CANCELED"
                else -> sVal.v.uppercase()
            }
            else -> "NEW"
        }
    }

    private fun normalizeSymbol(raw: String): String {
        val idx = SovereignConfig.symbolIndexOf(raw)
        return if (idx >= 0) SovereignConfig.TRADING_PAIRS[idx] else raw
    }

    /**
     * Android Translation Guard #2: 1 combined MEXC subscription socket (wbs-api.mexc.com, Protobuf .pb streams, 20 <= 30 cap).
     */
    private fun connectMexcWebSocket() {
        if (!running.get()) return
        mexcReconnectPending.set(false)
        val prevWs = mexcWs
        mexcWs = null
        prevWs?.cancel()
        val req = Request.Builder().url(MEXC_WS_URL).build()
        mexcWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (mexcWs !== webSocket) return
                mexcConnected = true
                mexcReconnectAttempt = 0
                val paramsList = buildString {
                    append('[')
                    var first = true
                    for (sym in SovereignConfig.EXCHANGE_SYMBOLS) {
                        if (!first) append(',')
                        first = false
                        append("\"spot@public.aggre.bookTicker.v3.api.pb@100ms@$sym\",")
                        append("\"spot@public.aggre.deals.v3.api.pb@100ms@$sym\"")
                    }
                    append(']')
                }
                webSocket.send("{\"method\":\"SUBSCRIPTION\",\"params\":$paramsList}")
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC .pb WS Connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (mexcWs !== webSocket) return
                // Text messages on wbs-api.mexc.com are JSON control ACKs / PONGs; only market frames contain "d":
                if (text.contains("\"d\":")) {
                    mexcMsgCounter.incrementAndGet()
                    dispatchTextFrameZeroCopy(text, nowMsFn(), isBinance = false)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (mexcWs !== webSocket) return
                mexcMsgCounter.incrementAndGet()
                dispatchBinaryFrameZeroCopy(bytes, nowMsFn(), isBinance = false)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (mexcWs !== webSocket) return
                mexcConnected = false
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC WS Closing ($code)")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (mexcWs !== webSocket) return
                mexcWs = null
                mexcConnected = false
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC Closed ($code)")
                if (running.get() && code != 1000) {
                    scheduleMexcReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (mexcWs !== webSocket) return
                mexcWs = null
                mexcConnected = false
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC Reconnecting...")
                scheduleMexcReconnect()
            }
        })
    }

    /**
     * Android Translation Guard #2: 1 combined Binance lead stream socket for all 10 pairs (alternates port 443 / 9443 for mobile ISP compatibility).
     */
    private fun connectBinanceWebSocket() {
        if (!running.get()) return
        binanceReconnectPending.set(false)
        val prevWs = binanceWs
        binanceWs = null
        prevWs?.cancel()
        val streamNames = SovereignConfig.BINANCE_STREAMS_LOWER.joinToString("/") { s ->
            "$s@bookTicker/$s@aggTrade"
        }
        val port = if (binanceReconnectAttempt % 2 == 0) 443 else 9443
        val url = "wss://stream.binance.com:$port/stream?streams=$streamNames"
        val req = Request.Builder().url(url).build()
        binanceWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (binanceWs !== webSocket) return
                val wasConnected = binanceConnected
                binanceConnected = true
                binanceReconnectAttempt = 0
                if (!wasConnected) {
                    sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "Binance Lead Active")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (binanceWs !== webSocket) return
                binanceMsgCounter.incrementAndGet()
                dispatchTextFrameZeroCopy(text, nowMsFn(), isBinance = true)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (binanceWs !== webSocket) return
                binanceMsgCounter.incrementAndGet()
                dispatchBinaryFrameZeroCopy(bytes, nowMsFn(), isBinance = true)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (binanceWs !== webSocket) return
                val wasConnected = binanceConnected
                binanceConnected = false
                if (wasConnected) {
                    sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "Binance Lead Offline")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (binanceWs !== webSocket) return
                binanceWs = null
                val wasConnected = binanceConnected
                binanceConnected = false
                if (wasConnected) {
                    sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "Binance Lead Offline ($code)")
                }
                if (running.get() && code != 1000) {
                    scheduleBinanceReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (binanceWs !== webSocket) return
                binanceWs = null
                val wasConnected = binanceConnected
                binanceConnected = false
                if (wasConnected) {
                    sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC Standalone Mode")
                }
                scheduleBinanceReconnect()
            }
        })
    }

    private fun scheduleMexcReconnect() {
        if (!running.get()) return
        if (!mexcReconnectPending.compareAndSet(false, true)) return
        val delayMs = min(15_000L, (1_000.0 * 1.8.pow(mexcReconnectAttempt++)).toLong())
        ioScheduler.schedule({
            mexcReconnectPending.set(false)
            if (running.get()) connectMexcWebSocket()
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun scheduleBinanceReconnect() {
        if (!running.get()) return
        if (!binanceReconnectPending.compareAndSet(false, true)) return
        val delayMs = min(20_000L, (1_500.0 * 1.8.pow(binanceReconnectAttempt++)).toLong())
        ioScheduler.schedule({
            binanceReconnectPending.set(false)
            if (running.get()) connectBinanceWebSocket()
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun parseJsonNumberOrStr(v: MiniJson.Val?): Double = when (v) {
        is MiniJson.Val.Num -> if (v.v.isFinite()) v.v else 0.0
        is MiniJson.Val.Str -> v.v.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        else -> 0.0
    }

    private fun hmacSha256Hex(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val bytes = mac.doFinal(data.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02x", b))
        }
        return sb.toString()
    }

    private inner class MexcRestLiveClient : LiveOrderClient {
        override fun createPostOnlyLimitOrderAsync(
            symbol: String,
            side: OrderSide,
            amount: Double,
            price: Double,
            clientOrderId: String,
            onAccepted: (String) -> Unit,
            onRejected: (String) -> Unit,
        ) {
            val creds = apiCredentials
            if (!creds.hasCredentials || creds.paperTrading) {
                sink.onLiveOrderRejected(clientOrderId, "NO_LIVE_CREDENTIALS", onRejected)
                return
            }
            val exSym = symbol.replace("/", "")
            val sideStr = if (side == OrderSide.BUY) "BUY" else "SELL"
            val qtyStr = BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString()
            val priceStr = BigDecimal.valueOf(price).stripTrailingZeros().toPlainString()

            enqueueRateLimitedRest(
                priority = RestPriority.P1_ORDER,
                onShed = {
                    sink.onLiveOrderRejected(clientOrderId, "RATE_QUEUE_SHED", onRejected)
                },
            ) {
                try {
                    val ts = System.currentTimeMillis() + serverTimeOffsetMs
                    val query = "symbol=$exSym&side=$sideStr&type=LIMIT_MAKER&quantity=$qtyStr&price=$priceStr&newClientOrderId=$clientOrderId&recvWindow=5000&timestamp=$ts"
                    val sig = hmacSha256Hex(creds.apiSecret, query)
                    val req = Request.Builder()
                        .url("$MEXC_REST_BASE/api/v3/order?$query&signature=$sig")
                        .header("X-MEXC-APIKEY", creds.apiKey)
                        .post(ByteArray(0).toRequestBody(null))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string() ?: ""
                        if (resp.code == 429 || resp.code == 418) {
                            handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "NEW_ORDER_$exSym")
                        }
                        if (resp.isSuccessful) {
                            val exId = MiniJson.parse(body)?.asObj()?.get("orderId")?.asStr()?.ifEmpty { clientOrderId }
                                ?: clientOrderId
                            sink.onLiveOrderAccepted(clientOrderId, exId, onAccepted)
                        } else {
                            val errCode = MiniJson.parse(body)?.asObj()?.get("code")?.asInt(0) ?: 0
                            val errMsg = if (errCode != 0) "HTTP_${resp.code}_$errCode" else "HTTP_${resp.code}"
                            sink.onLiveOrderRejected(clientOrderId, errMsg, onRejected)
                        }
                    }
                } catch (e: Exception) {
                    sink.onLiveOrderRejected(clientOrderId, e.message ?: "NET_ERR", onRejected)
                }
            }
        }

        override fun createCollarIocSellAsync(symbol: String, amount: Double, collarPrice: Double) {
            val creds = apiCredentials
            if (!creds.hasCredentials || creds.paperTrading) return
            val exSym = symbol.replace("/", "")
            val qtyStr = BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString()
            val priceStr = BigDecimal.valueOf(collarPrice).stripTrailingZeros().toPlainString()
            enqueueRateLimitedRest(priority = RestPriority.P0_CRITICAL) {
                var lastErr = "UNKNOWN"
                for (attempt in 0 until 3) {
                    try {
                        val ts = System.currentTimeMillis() + serverTimeOffsetMs
                        val query = "symbol=$exSym&side=SELL&type=LIMIT&timeInForce=IOC&quantity=$qtyStr&price=$priceStr&recvWindow=5000&timestamp=$ts"
                        val sig = hmacSha256Hex(creds.apiSecret, query)
                        val req = Request.Builder()
                            .url("$MEXC_REST_BASE/api/v3/order?$query&signature=$sig")
                            .header("X-MEXC-APIKEY", creds.apiKey)
                            .post(ByteArray(0).toRequestBody(null))
                            .build()
                        client.newCall(req).execute().use { resp ->
                            val body = resp.body?.string() ?: ""
                            if (resp.isSuccessful) {
                                val obj = MiniJson.parse(body)?.asObj()
                                val oid = obj?.get("orderId")?.asStr()?.ifEmpty { null }
                                val filled = parseJsonNumberOrStr(obj?.get("executedQty"))
                                val px = parseJsonNumberOrStr(obj?.get("price")).takeIf { it > 0.0 } ?: collarPrice
                                val status = obj?.get("status")?.asStr()?.ifEmpty { "FILLED" } ?: "FILLED"
                                if (oid != null && filled > 0.0) {
                                    sink.onLivePrivateOrder(oid, normalizeSymbol(exSym), OrderSide.SELL, status, px, filled, nowMsFn())
                                }
                                return@enqueueRateLimitedRest
                            }
                            if (resp.code == 429 || resp.code == 418) {
                                val waitMs = handleRateLimitResponse(resp.code, resp.header("Retry-After"), attempt, "CB_IOC_$exSym")
                                lastErr = "HTTP_${resp.code}"
                                if (attempt < 2) Thread.sleep(min(2_500L, waitMs))
                            } else if (resp.code in 500..599 && attempt < 2) {
                                lastErr = "HTTP_${resp.code}"
                                Thread.sleep(250L shl attempt)
                            } else {
                                val errCode = MiniJson.parse(body)?.asObj()?.get("code")?.asInt(0) ?: 0
                                reportRestError("CB_IOC_$exSym", "HTTP_${resp.code}_$errCode")
                                return@enqueueRateLimitedRest
                            }
                        }
                    } catch (e: Exception) {
                        lastErr = e.message ?: "NET_ERR"
                        if (attempt < 2) {
                            try { Thread.sleep(250L shl attempt) } catch (_: InterruptedException) { break }
                        }
                    }
                }
                reportRestError("CB_IOC_$exSym", "FAILED_AFTER_RETRIES: $lastErr")
            }
        }

        override fun cancelOrderAsync(
            exchangeOrderIdOrClientId: String,
            symbol: String,
            onSuccess: () -> Unit,
            onError: () -> Unit,
        ) {
            val creds = apiCredentials
            if (!creds.hasCredentials || creds.paperTrading) {
                sink.onLiveCancelResult(exchangeOrderIdOrClientId, false, "NO_LIVE_CREDENTIALS", onSuccess, onError)
                return
            }
            val exSym = symbol.replace("/", "")
            val paramName = if (exchangeOrderIdOrClientId.startsWith("mk-")) "origClientOrderId" else "orderId"
            enqueueRateLimitedRest(priority = RestPriority.P0_CRITICAL) {
                try {
                    val ts = System.currentTimeMillis() + serverTimeOffsetMs
                    val query = "symbol=$exSym&$paramName=$exchangeOrderIdOrClientId&recvWindow=5000&timestamp=$ts"
                    val sig = hmacSha256Hex(creds.apiSecret, query)
                    val req = Request.Builder()
                        .url("$MEXC_REST_BASE/api/v3/order?$query&signature=$sig")
                        .header("X-MEXC-APIKEY", creds.apiKey)
                        .delete()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string() ?: ""
                        if (resp.code == 429 || resp.code == 418) {
                            handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "CANCEL_$exSym")
                        }
                        if (resp.isSuccessful) {
                            sink.onLiveCancelResult(exchangeOrderIdOrClientId, true, null, onSuccess, onError)
                        } else {
                            val errCode = MiniJson.parse(body)?.asObj()?.get("code")?.asInt(0) ?: 0
                            val msg = if (errCode != 0) "HTTP_${resp.code}_$errCode" else "HTTP_${resp.code}"
                            sink.onLiveCancelResult(exchangeOrderIdOrClientId, false, msg, onSuccess, onError)
                        }
                    }
                } catch (e: Exception) {
                    sink.onLiveCancelResult(
                        exchangeOrderIdOrClientId,
                        false,
                        e.message ?: "NET_ERR",
                        onSuccess,
                        onError,
                    )
                }
            }
        }

        override fun queryOrderStatusAsync(
            exchangeOrderIdOrClientId: String,
            symbol: String,
            onResult: (status: String, filled: Double, price: Double) -> Unit,
            onError: () -> Unit,
        ) {
            val creds = apiCredentials
            if (!creds.hasCredentials || creds.paperTrading) {
                sink.onLiveOrderStatusError(onError)
                return
            }
            val exSym = symbol.replace("/", "")
            val paramName = if (exchangeOrderIdOrClientId.startsWith("mk-")) "origClientOrderId" else "orderId"
            enqueueRateLimitedRest(priority = RestPriority.P0_CRITICAL) {
                try {
                    val ts = System.currentTimeMillis() + serverTimeOffsetMs
                    val query = "symbol=$exSym&$paramName=$exchangeOrderIdOrClientId&recvWindow=5000&timestamp=$ts"
                    val sig = hmacSha256Hex(creds.apiSecret, query)
                    val req = Request.Builder()
                        .url("$MEXC_REST_BASE/api/v3/order?$query&signature=$sig")
                        .header("X-MEXC-APIKEY", creds.apiKey)
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string() ?: ""
                        if (resp.code == 429 || resp.code == 418) {
                            handleRateLimitResponse(resp.code, resp.header("Retry-After"), 0, "QUERY_ORDER_$exSym")
                        }
                        if (resp.isSuccessful && body.isNotEmpty()) {
                            val obj = MiniJson.parse(body)?.asObj()
                            if (obj != null) {
                                val status = obj["status"]?.asStr()?.ifEmpty { "NEW" } ?: "NEW"
                                val filled = parseJsonNumberOrStr(obj["executedQty"])
                                val rawPx = parseJsonNumberOrStr(obj["price"])
                                val cumQuote = parseJsonNumberOrStr(obj["cummulativeQuoteQty"])
                                val px = if (rawPx > 0.0) {
                                    rawPx
                                } else if (filled > 0.0 && cumQuote > 0.0) {
                                    cumQuote / filled
                                } else {
                                    0.0
                                }
                                sink.onLiveOrderStatus(exchangeOrderIdOrClientId, status, filled, px, onResult)
                                return@enqueueRateLimitedRest
                            }
                        }
                        reportRestError("QUERY_ORDER_$exSym", "HTTP_${resp.code}")
                        sink.onLiveOrderStatusError(onError)
                    }
                } catch (e: Exception) {
                    reportRestError("QUERY_ORDER_$exSym", e.message ?: "NET_ERR")
                    sink.onLiveOrderStatusError(onError)
                }
            }
        }
    }
}
