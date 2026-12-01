package com.sovereign.protocol.network

import com.sovereign.protocol.config.SovereignConfig
import com.sovereign.protocol.engine.ApiCredentialsConfig
import com.sovereign.protocol.execution.LiveOrderClient
import com.sovereign.protocol.execution.OrderSide
import com.sovereign.protocol.execution.SymbolRules
import com.sovereign.protocol.storage.MiniJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.math.BigDecimal
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class DepthSnapshot20(
    val symbolIndex: Int,
    val bidPrices: DoubleArray,
    val bidQtys: DoubleArray,
    val askPrices: DoubleArray,
    val askQtys: DoubleArray,
    val depthCount: Int,
    val timestampMs: Long,
)

/**
 * Signed MEXC Spot v3 REST Client (Rate-Limited < 6 req/s, 1x Halal Spot Only).
 * Enforces 0% postOnly LIMIT_MAKER on all normal entries/exits; reserves COLLAR_IOC strictly
 * for the 3.00% equity drawdown emergency circuit breaker.
 */
class MexcRestClient(
    private val httpClient: OkHttpClient,
    private val nowMsFn: () -> Long = { System.currentTimeMillis() },
) : LiveOrderClient {

    companion object {
        private const val MEXC_REST_BASE = "https://api.mexc.com"
        private const val MIN_REST_INTERVAL_MS = 175L // <= ~5.7 req/s (< 6 req/s guard)
        private const val MAX_DEPTH_LEVELS = 20
    }

    private val rateMutex = Mutex()
    private var lastRequestDispatchMs: Long = 0L

    @Volatile
    var serverTimeOffsetMs: Long = 0L
        private set

    @Volatile
    private var credentials: ApiCredentialsConfig = ApiCredentialsConfig()

    fun updateCredentials(config: ApiCredentialsConfig) {
        credentials = config
    }

    private suspend inline fun <T> rateLimited(crossinline block: () -> T): T {
        rateMutex.withLock {
            val now = nowMsFn()
            val waitMs = max(0L, lastRequestDispatchMs + MIN_REST_INTERVAL_MS - now)
            if (waitMs > 0L) {
                kotlinx.coroutines.delay(waitMs)
            }
            lastRequestDispatchMs = nowMsFn()
        }
        return withContext(Dispatchers.IO) { block() }
    }

    suspend fun syncServerTime(): Long = rateLimited {
        try {
            val req = Request.Builder().url("$MEXC_REST_BASE/api/v3/time").get().build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return@use serverTimeOffsetMs
                val srv = MiniJson.parse(body)?.asObj()?.get("serverTime")?.asLong() ?: return@use serverTimeOffsetMs
                if (srv > 0L) {
                    serverTimeOffsetMs = srv - nowMsFn()
                }
            }
        } catch (_: Exception) {
        }
        serverTimeOffsetMs
    }

    suspend fun fetchExchangeInfo(): Map<Int, SymbolRules> = rateLimited {
        val result = HashMap<Int, SymbolRules>(SovereignConfig.PAIR_COUNT)
        try {
            val req = Request.Builder().url("$MEXC_REST_BASE/api/v3/exchangeInfo").get().build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return@use
                if (!resp.isSuccessful) return@use
                val symbolsArr = MiniJson.parse(body)?.asObj()?.get("symbols")?.asArr() ?: return@use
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
                                    val t = parseJsonNumber(fObj["tickSize"])
                                    if (t > 0.0) tickSize = t
                                }
                                "LOT_SIZE" -> {
                                    val s = parseJsonNumber(fObj["stepSize"])
                                    if (s > 0.0) stepSize = s
                                }
                                "MIN_NOTIONAL", "NOTIONAL" -> {
                                    val m = parseJsonNumber(fObj["minNotional"])
                                    if (m >= 1.0) minNotional = m
                                }
                            }
                        }
                    }

                    result[idx] = SymbolRules(
                        symbol = SovereignConfig.TRADING_PAIRS[idx],
                        tickSize = tickSize,
                        stepSize = stepSize,
                        minAmount = stepSize,
                        minNotional = max(SovereignConfig.DEFAULT_MIN_NOTIONAL_USDT, minNotional),
                    )
                }
            }
        } catch (_: Exception) {
        }
        result
    }

    suspend fun fetchDepth20(symbolIndex: Int): DepthSnapshot20? = rateLimited {
        if (symbolIndex !in 0 until SovereignConfig.PAIR_COUNT) return@rateLimited null
        val exSymbol = SovereignConfig.EXCHANGE_SYMBOLS[symbolIndex]
        try {
            val req = Request.Builder()
                .url("$MEXC_REST_BASE/api/v3/depth?symbol=$exSymbol&limit=20")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return@use null
                if (!resp.isSuccessful) return@use null
                val obj = MiniJson.parse(body)?.asObj() ?: return@use null
                val bidsArr = obj["bids"]?.asArr() ?: return@use null
                val asksArr = obj["asks"]?.asArr() ?: return@use null
                val n = min(MAX_DEPTH_LEVELS, min(bidsArr.size, asksArr.size))
                if (n <= 0) return@use null
                val bp = DoubleArray(n)
                val bq = DoubleArray(n)
                val ap = DoubleArray(n)
                val aq = DoubleArray(n)
                var validN = 0
                for (i in 0 until n) {
                    val bPair = bidsArr[i].asArr() ?: continue
                    val aPair = asksArr[i].asArr() ?: continue
                    val bP = parseJsonNumber(bPair.getOrNull(0))
                    val bQ = parseJsonNumber(bPair.getOrNull(1))
                    val aP = parseJsonNumber(aPair.getOrNull(0))
                    val aQ = parseJsonNumber(aPair.getOrNull(1))
                    if (bP > 0.0 && bQ > 0.0 && aP > 0.0 && aQ > 0.0) {
                        bp[validN] = bP
                        bq[validN] = bQ
                        ap[validN] = aP
                        aq[validN] = aQ
                        validN++
                    }
                }
                if (validN > 0 && bp[0] < ap[0]) {
                    DepthSnapshot20(symbolIndex, bp, bq, ap, aq, validN, nowMsFn())
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun createPostOnlyLimitOrderAsync(
        symbol: String,
        side: OrderSide,
        amount: Double,
        price: Double,
        clientOrderId: String,
        onAccepted: (String) -> Unit,
        onRejected: (String) -> Unit,
    ) {
        val creds = credentials
        if (!creds.hasCredentials || creds.paperTrading) {
            onRejected("PAPER_OR_NO_CREDENTIALS")
            return
        }
        val exSym = symbol.replace("/", "")
        val sideStr = if (side == OrderSide.BUY) "BUY" else "SELL"
        val qtyStr = BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString()
        val priceStr = BigDecimal.valueOf(price).stripTrailingZeros().toPlainString()
        val ts = nowMsFn() + serverTimeOffsetMs
        val query = "symbol=$exSym&side=$sideStr&type=LIMIT_MAKER&quantity=$qtyStr&price=$priceStr&newClientOrderId=$clientOrderId&recvWindow=5000&timestamp=$ts"
        val sig = hmacSha256Hex(creds.apiSecret, query)
        val req = Request.Builder()
            .url("$MEXC_REST_BASE/api/v3/order?$query&signature=$sig")
            .header("X-MEXC-APIKEY", creds.apiKey)
            .post(ByteArray(0).toRequestBody(null))
            .build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: ""
                if (resp.isSuccessful) {
                    val exId = MiniJson.parse(body)?.asObj()?.get("orderId")?.asStr()?.ifEmpty { clientOrderId }
                        ?: clientOrderId
                    onAccepted(exId)
                } else {
                    onRejected("HTTP_${resp.code}")
                }
            }
        } catch (e: Exception) {
            onRejected(e.message ?: "NET_ERR")
        }
    }

    override fun createCollarIocSellAsync(symbol: String, amount: Double, collarPrice: Double) {
        val creds = credentials
        if (!creds.hasCredentials || creds.paperTrading) return
        val exSym = symbol.replace("/", "")
        val qtyStr = BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString()
        val priceStr = BigDecimal.valueOf(collarPrice).stripTrailingZeros().toPlainString()
        val ts = nowMsFn() + serverTimeOffsetMs
        val query = "symbol=$exSym&side=SELL&type=LIMIT&timeInForce=IOC&quantity=$qtyStr&price=$priceStr&recvWindow=5000&timestamp=$ts"
        val sig = hmacSha256Hex(creds.apiSecret, query)
        val req = Request.Builder()
            .url("$MEXC_REST_BASE/api/v3/order?$query&signature=$sig")
            .header("X-MEXC-APIKEY", creds.apiKey)
            .post(ByteArray(0).toRequestBody(null))
            .build()
        try {
            httpClient.newCall(req).execute().close()
        } catch (_: Exception) {
        }
    }

    override fun cancelOrderAsync(
        exchangeOrderIdOrClientId: String,
        symbol: String,
        onSuccess: () -> Unit,
        onError: () -> Unit,
    ) {
        val creds = credentials
        if (!creds.hasCredentials || creds.paperTrading) {
            onError()
            return
        }
        val exSym = symbol.replace("/", "")
        val paramName = if (exchangeOrderIdOrClientId.startsWith("mk-")) "origClientOrderId" else "orderId"
        val ts = nowMsFn() + serverTimeOffsetMs
        val query = "symbol=$exSym&$paramName=$exchangeOrderIdOrClientId&recvWindow=5000&timestamp=$ts"
        val sig = hmacSha256Hex(creds.apiSecret, query)
        val req = Request.Builder()
            .url("$MEXC_REST_BASE/api/v3/order?$query&signature=$sig")
            .header("X-MEXC-APIKEY", creds.apiKey)
            .delete()
            .build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) onSuccess() else onError()
            }
        } catch (_: Exception) {
            onError()
        }
    }

    private fun parseJsonNumber(v: MiniJson.Val?): Double = when (v) {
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
}
