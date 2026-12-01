package com.sovereign.protocol.network

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.engine.NativeKernelBridge
import com.sovereign.protocol.feeds.WsFeedSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.pow

/**
 * Single-Dispatcher Coroutines Dual-Feed WebSocket Manager (Binance Lead + MEXC Spot).
 * Copies raw frames into a pre-allocated DirectByteBuffer for zero-alloc C++ NDK shadow ingestion
 * while dispatching Depth Resync via MexcRestClient when CROSSED_BOOK_SHIELD fires.
 */
class DualFeedWebSocketManager(
    private val sink: WsFeedSink,
    private val shadowBridge: NativeKernelBridge? = null,
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        private const val MEXC_WS_URL = "wss://wbs-api.mexc.com/ws"
        private const val DIRECT_BUF_CAPACITY = 8192
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    val restClient = MexcRestClient(httpClient, nowMsFn)

    private val ioDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val directFrameBuffer: ByteBuffer = ByteBuffer
        .allocateDirect(DIRECT_BUF_CAPACITY)
        .order(ByteOrder.nativeOrder())

    private val running = AtomicBoolean(false)
    private var pingJob: Job? = null
    private var mexcWs: WebSocket? = null
    private var binanceWs: WebSocket? = null

    @Volatile var mexcConnected: Boolean = false
        private set
    @Volatile var binanceConnected: Boolean = false
        private set

    private var mexcReconnectAttempt = 0
    private var binanceReconnectAttempt = 0
    val mexcMsgCount = AtomicLong(0L)
    val binanceMsgCount = AtomicLong(0L)
    private val depthResyncPending = BooleanArray(SovereignConfig.PAIR_COUNT)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            restClient.syncServerTime()
            val rulesMap = restClient.fetchExchangeInfo()
            for ((idx, rules) in rulesMap) {
                sink.onSymbolRulesUpdated(idx, rules)
                shadowBridge?.setSymbolRules(idx, rules.tickSize, rules.stepSize, rules.minNotional)
            }
            if (running.get()) {
                connectMexc()
                connectBinance()
            }
        }
        pingJob = scope.launch {
            while (isActive && running.get()) {
                delay(20_000L)
                if (mexcConnected) {
                    mexcWs?.send("{\"method\":\"PING\"}")
                }
            }
        }
    }

    fun triggerDepthResync(symbolIndex: Int) {
        if (symbolIndex !in 0 until SovereignConfig.PAIR_COUNT || !running.get()) return
        synchronized(depthResyncPending) {
            if (depthResyncPending[symbolIndex]) return
            depthResyncPending[symbolIndex] = true
        }
        scope.launch {
            try {
                val snap = restClient.fetchDepth20(symbolIndex)
                if (snap != null) {
                    sink.onMexcDepthResync(
                        symbolIndex = snap.symbolIndex,
                        bidPrices = snap.bidPrices,
                        bidQtys = snap.bidQtys,
                        askPrices = snap.askPrices,
                        askQtys = snap.askQtys,
                        depthCount = snap.depthCount,
                        receivedAtMs = snap.timestampMs,
                    )
                }
            } finally {
                synchronized(depthResyncPending) {
                    depthResyncPending[symbolIndex] = false
                }
            }
        }
    }

    private fun ingestZeroAllocShadow(bytes: ByteArray, length: Int) {
        val bridge = shadowBridge ?: return
        if (!bridge.isAvailable || length <= 0 || length > DIRECT_BUF_CAPACITY) return
        synchronized(directFrameBuffer) {
            directFrameBuffer.clear()
            directFrameBuffer.put(bytes, 0, length)
            directFrameBuffer.flip()
            bridge.processDirectBuffer(directFrameBuffer, length, System.nanoTime())
        }
    }

    private fun connectMexc() {
        if (!running.get()) return
        val req = Request.Builder().url(MEXC_WS_URL).build()
        mexcWs = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                mexcConnected = true
                mexcReconnectAttempt = 0
                val params = buildString {
                    append('[')
                    SovereignConfig.EXCHANGE_SYMBOLS.forEachIndexed { idx, sym ->
                        if (idx > 0) append(',')
                        append("\"spot@public.aggre.bookTicker.v3.api.pb@100ms@$sym\",")
                        append("\"spot@public.aggre.deals.v3.api.pb@100ms@$sym\"")
                    }
                    append(']')
                }
                webSocket.send("{\"method\":\"SUBSCRIPTION\",\"params\":$params}")
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC Dual-Feed Active")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("\"d\":")) {
                    mexcMsgCount.incrementAndGet()
                    val raw = text.toByteArray(Charsets.UTF_8)
                    ingestZeroAllocShadow(raw, raw.size)
                    sink.onRawFeedBytes(raw, raw.size, nowMsFn())
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                mexcMsgCount.incrementAndGet()
                val raw = bytes.toByteArray()
                ingestZeroAllocShadow(raw, raw.size)
                sink.onRawFeedBytes(raw, raw.size, nowMsFn())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                mexcConnected = false
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC Reconnecting")
                if (running.get()) {
                    val d = min(15_000L, (1_000.0 * 1.8.pow(mexcReconnectAttempt++)).toLong())
                    scope.launch {
                        delay(d)
                        connectMexc()
                    }
                }
            }
        })
    }

    private fun connectBinance() {
        if (!running.get()) return
        val streams = SovereignConfig.BINANCE_STREAMS_LOWER.joinToString("/") { s ->
            "$s@bookTicker/$s@aggTrade"
        }
        val port = if (binanceReconnectAttempt % 2 == 0) 443 else 9443
        val req = Request.Builder().url("wss://stream.binance.com:$port/stream?streams=$streams").build()
        binanceWs = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                binanceConnected = true
                binanceReconnectAttempt = 0
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "Binance Lead Active")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                binanceMsgCount.incrementAndGet()
                val raw = text.toByteArray(Charsets.UTF_8)
                ingestZeroAllocShadow(raw, raw.size)
                sink.onRawFeedBytes(raw, raw.size, nowMsFn())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                binanceMsgCount.incrementAndGet()
                val raw = bytes.toByteArray()
                ingestZeroAllocShadow(raw, raw.size)
                sink.onRawFeedBytes(raw, raw.size, nowMsFn())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                binanceConnected = false
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC Solo Mode")
                if (running.get()) {
                    val d = min(20_000L, (1_500.0 * 1.8.pow(binanceReconnectAttempt++)).toLong())
                    scope.launch {
                        delay(d)
                        connectBinance()
                    }
                }
            }
        })
    }

    fun stop() {
        running.set(false)
        pingJob?.cancel()
        mexcWs?.close(1000, "Stopped")
        mexcWs = null
        binanceWs?.close(1000, "Stopped")
        binanceWs = null
        mexcConnected = false
        binanceConnected = false
    }

    fun shutdown() {
        stop()
        scope.cancel()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }
}
