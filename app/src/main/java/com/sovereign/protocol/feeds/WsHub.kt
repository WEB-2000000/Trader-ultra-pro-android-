package com.sovereign.protocol.feeds

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.engine.ApiCredentialsConfig
import com.sovereign.protocol.execution.LiveOrderClient
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.storage.MiniJson
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.math.BigDecimal
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Android Translation Guards #1, #2, #4:
 * - #1 Dynamic MEXC /api/v3/exchangeInfo precision (tickSize, stepSize, minNotional).
 * - #2 Multiplexed dual-socket feeds (1 Binance combined WS + 1 MEXC subscription WS) + REST /depth?limit=20 resync.
 * - #4 Signed MEXC v3 REST client rate-limited <= 6 req/sec with server-time offset & non-blocking queue.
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
}

class WsHub(
    private val sink: WsFeedSink,
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        private const val MEXC_REST_BASE = "https://api.mexc.com"
        private const val MEXC_WS_URL = "wss://wbs-api.mexc.com/ws"
        private const val BINANCE_REST_BOOK_URL =
            "https://api.binance.com/api/v3/ticker/bookTicker?symbols=%5B%22BTCUSDT%22,%22ETHUSDT%22,%22SOLUSDT%22,%22NEARUSDT%22,%22BNBUSDT%22,%22XRPUSDT%22,%22SUIUSDT%22,%22AVAXUSDT%22,%22LINKUSDT%22,%22ADAUSDT%22%5D"
        private const val MIN_REST_INTERVAL_MS = 175L // <= ~5.7 req/s (< 6 req/s guard)
        private const val MAX_DEPTH_LEVELS = 20
        private const val TICKER_REFRESH_COOLDOWN_MS = 1_400L
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val ioScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SovereignNetIO").apply { isDaemon = true }
    }

    private val restRateQueue = ArrayDeque<() -> Unit>(32)
    private var lastRestDispatchMs: Long = 0L
    private var restDrainScheduled = false

    private val running = AtomicBoolean(false)
    private var mexcWs: WebSocket? = null
    private var binanceWs: WebSocket? = null
    @Volatile var mexcConnected: Boolean = false
        private set
    @Volatile var binanceConnected: Boolean = false
        private set

    private var mexcReconnectAttempt = 0
    private var binanceReconnectAttempt = 0
    private val mexcMsgCounter = AtomicLong(0L)
    private val binanceMsgCounter = AtomicLong(0L)
    @Volatile var serverTimeOffsetMs: Long = 0L
        private set

    private val depthResyncPending = BooleanArray(SovereignConfig.PAIR_COUNT)
    private val lastDepthResyncMs = LongArray(SovereignConfig.PAIR_COUNT)
    private val restTickerInFlight = AtomicBoolean(false)
    @Volatile private var lastRestTickerRefreshMs: Long = 0L

    private val symbolRules = Array(SovereignConfig.PAIR_COUNT) { idx -> SymbolRules.defaultForIndex(idx) }
    @Volatile private var apiCredentials: ApiCredentialsConfig = ApiCredentialsConfig()

    val liveOrderClient: LiveOrderClient = MexcRestLiveClient()

    fun updateCredentials(config: ApiCredentialsConfig) {
        apiCredentials = config
    }

    fun getSymbolRules(idx: Int): SymbolRules = symbolRules[idx.coerceIn(0, SovereignConfig.PAIR_COUNT - 1)]

    fun getMexcMessageCount(): Long = mexcMsgCounter.get()
    fun getBinanceMessageCount(): Long = binanceMsgCounter.get()
    fun getRateQueueDepth(): Int = synchronized(restRateQueue) { restRateQueue.size }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        ioScheduler.execute {
            syncServerTimeSync()
            hydrateMarketsSync()
            // Hydrate all 10 live top-of-book quotes immediately before slow per-symbol kline seeding
            fetchBookTickersSync(fetchMexc = true, fetchBinance = true)
            if (running.get()) {
                connectMexcWebSocket()
                connectBinanceWebSocket()
                seedInitialCandlesSync()
            }
        }
        ioScheduler.scheduleAtFixedRate({
            if (running.get() && mexcConnected) {
                mexcWs?.send("{\"method\":\"PING\"}")
            }
        }, 20, 20, TimeUnit.SECONDS)
    }

    /**
     * Triggered by FastBrainActor's 1s watchdog when any pair lacks a fresh WS book tick (>= 1.5s)
     * or when Binance WS is unreachable on mobile carriers (keeps quiet/low-volume pairs 10/10 LIVE).
     */
    fun triggerRestTickerRefresh(fetchMexc: Boolean, fetchBinance: Boolean) {
        if (!running.get() || (!fetchMexc && !fetchBinance)) return
        val now = nowMsFn()
        if (now - lastRestTickerRefreshMs < TICKER_REFRESH_COOLDOWN_MS) return
        if (!restTickerInFlight.compareAndSet(false, true)) return
        lastRestTickerRefreshMs = now
        ioScheduler.execute {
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
        mexcConnected = false
        binanceConnected = false
        mexcWs?.close(1000, "Engine stopped")
        mexcWs = null
        binanceWs?.close(1000, "Engine stopped")
        binanceWs = null
        sink.onFeedConnectionChanged(mexcConnected = false, binanceConnected = false, note = "Disconnected")
    }

    fun shutdown() {
        stop()
        ioScheduler.shutdown()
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
        enqueueRateLimitedRest {
            try {
                val req = Request.Builder()
                    .url("$MEXC_REST_BASE/api/v3/depth?symbol=$exSymbol&limit=20")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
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
                    }
                }
            } catch (_: Exception) {
            } finally {
                synchronized(depthResyncPending) {
                    depthResyncPending[symbolIndex] = false
                }
            }
        }
    }

    private fun enqueueRateLimitedRest(task: () -> Unit) {
        synchronized(restRateQueue) {
            if (restRateQueue.size >= 40) return
            restRateQueue.addLast(task)
            scheduleDrainLocked()
        }
    }

    private fun scheduleDrainLocked() {
        if (restDrainScheduled) return
        val now = System.currentTimeMillis()
        val delay = max(0L, lastRestDispatchMs + MIN_REST_INTERVAL_MS - now)
        restDrainScheduled = true
        ioScheduler.schedule({ drainNextRestTask() }, delay, TimeUnit.MILLISECONDS)
    }

    private fun drainNextRestTask() {
        val nextTask: (() -> Unit)?
        synchronized(restRateQueue) {
            restDrainScheduled = false
            nextTask = if (restRateQueue.isNotEmpty()) restRateQueue.removeFirst() else null
            if (nextTask != null) {
                lastRestDispatchMs = System.currentTimeMillis()
                if (restRateQueue.isNotEmpty()) scheduleDrainLocked()
            }
        }
        nextTask?.invoke()
    }

    private fun syncServerTimeSync() {
        try {
            val req = Request.Builder().url("$MEXC_REST_BASE/api/v3/time").get().build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return
                val obj = MiniJson.parse(body)?.asObj() ?: return
                val srvTime = obj["serverTime"]?.asLong() ?: return
                if (srvTime > 0L) {
                    serverTimeOffsetMs = srvTime - System.currentTimeMillis()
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
                val body = resp.body?.string() ?: return
                if (!resp.isSuccessful) return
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
        } catch (_: Exception) {
        }
    }

    private fun seedInitialCandlesSync() {
        for (i in 0 until SovereignConfig.PAIR_COUNT) {
            if (!running.get()) return
            val exSym = SovereignConfig.EXCHANGE_SYMBOLS[i]
            try {
                val req = Request.Builder()
                    .url("$MEXC_REST_BASE/api/v3/klines?symbol=$exSym&interval=1m&limit=250")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string() ?: return@use
                    if (!resp.isSuccessful) return@use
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
            } catch (_: Exception) {
            }
        }
    }

    private fun fetchBookTickersSync(fetchMexc: Boolean, fetchBinance: Boolean) {
        if (fetchMexc) {
            try {
                val req = Request.Builder().url("$MEXC_REST_BASE/api/v3/ticker/bookTicker").get().build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrEmpty()) {
                        emitBookTickerJsonArray(body, isBinance = false)
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (fetchBinance) {
            try {
                val req = Request.Builder().url(BINANCE_REST_BOOK_URL).get().build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string()
                    if (resp.isSuccessful && !body.isNullOrEmpty()) {
                        emitBookTickerJsonArray(body, isBinance = true)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun emitBookTickerJsonArray(jsonBody: String, isBinance: Boolean) {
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
            if (!b.isFinite() || !a.isFinite() || b <= 0.0 || a <= 0.0 || b >= a) continue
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
     * Android Translation Guard #2: 1 combined MEXC subscription socket (wbs-api.mexc.com, Protobuf .pb streams, 20 <= 30 cap).
     */
    private fun connectMexcWebSocket() {
        if (!running.get()) return
        val req = Request.Builder().url(MEXC_WS_URL).build()
        mexcWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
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
                // Text messages on wbs-api.mexc.com are JSON control ACKs / PONGs; only market frames contain "d":
                if (text.contains("\"d\":")) {
                    mexcMsgCounter.incrementAndGet()
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    sink.onRawFeedBytes(bytes, bytes.size, nowMsFn())
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                mexcMsgCounter.incrementAndGet()
                val raw = bytes.toByteArray()
                sink.onRawFeedBytes(raw, raw.size, nowMsFn())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                mexcConnected = false
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC WS Closing ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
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
        val streamNames = SovereignConfig.BINANCE_STREAMS_LOWER.joinToString("/") { s ->
            "$s@bookTicker/$s@aggTrade"
        }
        val port = if (binanceReconnectAttempt % 2 == 0) 443 else 9443
        val url = "wss://stream.binance.com:$port/stream?streams=$streamNames"
        val req = Request.Builder().url(url).build()
        binanceWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                binanceConnected = true
                binanceReconnectAttempt = 0
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "Binance Lead Active")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                binanceMsgCounter.incrementAndGet()
                val bytes = text.toByteArray(Charsets.UTF_8)
                sink.onRawFeedBytes(bytes, bytes.size, nowMsFn())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                binanceMsgCounter.incrementAndGet()
                val raw = bytes.toByteArray()
                sink.onRawFeedBytes(raw, raw.size, nowMsFn())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                binanceConnected = false
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "Binance Lead Offline")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                binanceConnected = false
                sink.onFeedConnectionChanged(mexcConnected, binanceConnected, "MEXC Standalone Mode")
                scheduleBinanceReconnect()
            }
        })
    }

    private fun scheduleMexcReconnect() {
        if (!running.get()) return
        val delayMs = min(15_000L, (1_000.0 * 1.8.pow(mexcReconnectAttempt++)).toLong())
        ioScheduler.schedule({ if (running.get()) connectMexcWebSocket() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun scheduleBinanceReconnect() {
        if (!running.get()) return
        val delayMs = min(20_000L, (1_500.0 * 1.8.pow(binanceReconnectAttempt++)).toLong())
        ioScheduler.schedule({ if (running.get()) connectBinanceWebSocket() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun parseJsonNumberOrStr(v: MiniJson.Val?): Double = when (v) {
        is MiniJson.Val.Num -> if (v.v.isFinite()) v.v else 0.0
        is MiniJson.Val.Str -> v.v.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        else -> 0.0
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

            enqueueRateLimitedRest {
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
                        if (resp.isSuccessful) {
                            val exId = MiniJson.parse(body)?.asObj()?.get("orderId")?.asStr()?.ifEmpty { clientOrderId }
                                ?: clientOrderId
                            sink.onLiveOrderAccepted(clientOrderId, exId, onAccepted)
                        } else {
                            sink.onLiveOrderRejected(clientOrderId, "HTTP_${resp.code}", onRejected)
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
            enqueueRateLimitedRest {
                try {
                    val ts = System.currentTimeMillis() + serverTimeOffsetMs
                    val query = "symbol=$exSym&side=SELL&type=LIMIT&timeInForce=IOC&quantity=$qtyStr&price=$priceStr&recvWindow=5000&timestamp=$ts"
                    val sig = hmacSha256Hex(creds.apiSecret, query)
                    val req = Request.Builder()
                        .url("$MEXC_REST_BASE/api/v3/order?$query&signature=$sig")
                        .header("X-MEXC-APIKEY", creds.apiKey)
                        .post(ByteArray(0).toRequestBody(null))
                        .build()
                    client.newCall(req).execute().close()
                } catch (_: Exception) {
                }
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
                onError()
                return
            }
            val exSym = symbol.replace("/", "")
            val paramName = if (exchangeOrderIdOrClientId.startsWith("mk-")) "origClientOrderId" else "orderId"
            enqueueRateLimitedRest {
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
                        if (resp.isSuccessful) onSuccess() else onError()
                    }
                } catch (_: Exception) {
                    onError()
                }
            }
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
    }
}
