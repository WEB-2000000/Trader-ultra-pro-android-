package com.sovereign.protocol.core

import com.sovereign.protocol.config.SovereignConfig

/**
 * Invariant 5: Zero-Allocation ASCII Byte Scanner for Binance Combined Stream & MEXC Spot v3 WS Frames.
 * Scans UTF-8 ByteArray directly into primitive scratch fields without JSONObject, Regex, or String allocations.
 */
class AsciiByteScanner {
    companion object {
        const val MSG_UNKNOWN: Int = 0
        const val MSG_BINANCE_BOOK_TICKER: Int = 1
        const val MSG_BINANCE_AGG_TRADE: Int = 2
        const val MSG_MEXC_BOOK_TICKER: Int = 3
        const val MSG_MEXC_DEAL: Int = 4

        const val MAX_DEALS_BATCH: Int = 64

        private val BINANCE_BOOK_KEY = "@bookTicker".toByteArray(Charsets.US_ASCII)
        private val BINANCE_TRADE_KEY = "@aggTrade".toByteArray(Charsets.US_ASCII)
        private val MEXC_BOOK_KEY = "public.bookTicker".toByteArray(Charsets.US_ASCII)
        private val MEXC_AGGRE_BOOK_KEY = "aggre.bookTicker".toByteArray(Charsets.US_ASCII)
        private val MEXC_DEAL_KEY = "public.deals".toByteArray(Charsets.US_ASCII)
        private val MEXC_AGGRE_DEAL_KEY = "aggre.deals".toByteArray(Charsets.US_ASCII)

        private val EXCHANGE_SYMBOLS_BYTES: Array<ByteArray> = Array(SovereignConfig.PAIR_COUNT) { i ->
            SovereignConfig.EXCHANGE_SYMBOLS[i].toByteArray(Charsets.US_ASCII)
        }
        private val BINANCE_LOWER_BYTES: Array<ByteArray> = Array(SovereignConfig.PAIR_COUNT) { i ->
            SovereignConfig.BINANCE_STREAMS_LOWER[i].toByteArray(Charsets.US_ASCII)
        }
    }

    // Pre-allocated primitive output fields (read immediately by Single-Writer Actor)
    var msgType: Int = MSG_UNKNOWN
    var symbolIndex: Int = -1
    var bidPrice: Double = 0.0
    var bidQty: Double = 0.0
    var askPrice: Double = 0.0
    var askQty: Double = 0.0
    var tradePrice: Double = 0.0
    var tradeQty: Double = 0.0
    var tradeIsBuyAggressor: Boolean = true
    var eventTimestampMs: Long = 0L

    // Pre-allocated batch buffers for PublicAggreDealsV3Api (.pb aggregated deals)
    val dealPrices = DoubleArray(MAX_DEALS_BATCH)
    val dealQtys = DoubleArray(MAX_DEALS_BATCH)
    val dealIsBuy = BooleanArray(MAX_DEALS_BATCH)
    val dealTimes = LongArray(MAX_DEALS_BATCH)
    var dealCount: Int = 0

    private fun resetOutputs() {
        msgType = MSG_UNKNOWN
        symbolIndex = -1
        bidPrice = 0.0
        bidQty = 0.0
        askPrice = 0.0
        askQty = 0.0
        tradePrice = 0.0
        tradeQty = 0.0
        tradeIsBuyAggressor = true
        eventTimestampMs = 0L
        dealCount = 0
    }

    fun scanFrame(bytes: ByteArray, length: Int = bytes.size, fallbackNowMs: Long = 0L): Int {
        resetOutputs()
        if (length <= 4) return MSG_UNKNOWN

        // Fast check whether this frame is UTF-8 JSON (starts with '{' after optional whitespace) or binary Protobuf
        var firstIdx = 0
        while (firstIdx < length && (bytes[firstIdx] == ' '.code.toByte() || bytes[firstIdx] == '\n'.code.toByte() || bytes[firstIdx] == '\r'.code.toByte() || bytes[firstIdx] == '\t'.code.toByte())) {
            firstIdx++
        }
        if (firstIdx >= length) return MSG_UNKNOWN

        if (bytes[firstIdx] != '{'.code.toByte()) {
            return parseMexcProtobufWrapper(bytes, length, fallbackNowMs)
        }

        val isMexcBook = containsBytes(bytes, length, MEXC_BOOK_KEY) || containsBytes(bytes, length, MEXC_AGGRE_BOOK_KEY)
        val isMexcDeal = !isMexcBook && (containsBytes(bytes, length, MEXC_DEAL_KEY) || containsBytes(bytes, length, MEXC_AGGRE_DEAL_KEY))
        val isBinanceBook = !isMexcBook && !isMexcDeal && containsBytes(bytes, length, BINANCE_BOOK_KEY)
        val isBinanceTrade = !isMexcBook && !isMexcDeal && !isBinanceBook && containsBytes(bytes, length, BINANCE_TRADE_KEY)

        return when {
            isBinanceBook -> parseBinanceBookTicker(bytes, length, fallbackNowMs)
            isBinanceTrade -> parseBinanceAggTrade(bytes, length, fallbackNowMs)
            isMexcBook -> parseMexcBookTicker(bytes, length, fallbackNowMs)
            isMexcDeal -> parseMexcDeal(bytes, length, fallbackNowMs)
            else -> MSG_UNKNOWN
        }
    }

    private fun parseBinanceBookTicker(bytes: ByteArray, length: Int, fallbackNowMs: Long): Int {
        val symIdx = findSymbolIndex(bytes, length, preferLower = false)
        if (symIdx < 0) return MSG_UNKNOWN
        val b = findQuotedOrRawDouble(bytes, length, 'b'.code.toByte())
        val bigB = findQuotedOrRawDouble(bytes, length, 'B'.code.toByte())
        val a = findQuotedOrRawDouble(bytes, length, 'a'.code.toByte())
        val bigA = findQuotedOrRawDouble(bytes, length, 'A'.code.toByte())
        val ts = findRawLong(bytes, length, 'E'.code.toByte()).let { if (it > 0L) it else fallbackNowMs }
        if (!b.isFinite() || !a.isFinite() || b <= 0.0 || a <= 0.0) return MSG_UNKNOWN
        symbolIndex = symIdx
        bidPrice = b
        bidQty = if (bigB.isFinite() && bigB > 0.0) bigB else 1.0
        askPrice = a
        askQty = if (bigA.isFinite() && bigA > 0.0) bigA else 1.0
        eventTimestampMs = ts
        msgType = MSG_BINANCE_BOOK_TICKER
        return msgType
    }

    private fun parseBinanceAggTrade(bytes: ByteArray, length: Int, fallbackNowMs: Long): Int {
        val symIdx = findSymbolIndex(bytes, length, preferLower = false)
        if (symIdx < 0) return MSG_UNKNOWN
        val p = findQuotedOrRawDouble(bytes, length, 'p'.code.toByte())
        val q = findQuotedOrRawDouble(bytes, length, 'q'.code.toByte())
        val ts = findRawLong(bytes, length, 'T'.code.toByte()).let { if (it > 0L) it else fallbackNowMs }
        val isBuyerMaker = findBooleanField(bytes, length, 'm'.code.toByte(), defaultVal = false)
        if (!p.isFinite() || !q.isFinite() || p <= 0.0 || q <= 0.0) return MSG_UNKNOWN
        symbolIndex = symIdx
        tradePrice = p
        tradeQty = q
        // m == true means buyer is market maker -> sell aggressor
        tradeIsBuyAggressor = !isBuyerMaker
        eventTimestampMs = ts
        msgType = MSG_BINANCE_AGG_TRADE
        return msgType
    }

    private fun parseMexcBookTicker(bytes: ByteArray, length: Int, fallbackNowMs: Long): Int {
        val symIdx = findSymbolIndex(bytes, length, preferLower = false)
        if (symIdx < 0) return MSG_UNKNOWN
        val b = findQuotedOrRawDouble(bytes, length, 'b'.code.toByte())
        val bigB = findQuotedOrRawDouble(bytes, length, 'B'.code.toByte())
        val a = findQuotedOrRawDouble(bytes, length, 'a'.code.toByte())
        val bigA = findQuotedOrRawDouble(bytes, length, 'A'.code.toByte())
        val ts = findRawLong(bytes, length, 't'.code.toByte()).let { if (it > 0L) it else fallbackNowMs }
        // CRITICAL: IEEE-754 NaN <= 0.0 evaluates to false! Always check isFinite() so subscription ACKs return MSG_UNKNOWN.
        if (!b.isFinite() || !a.isFinite() || b <= 0.0 || a <= 0.0) return MSG_UNKNOWN
        symbolIndex = symIdx
        bidPrice = b
        bidQty = if (bigB.isFinite() && bigB > 0.0) bigB else 1.0
        askPrice = a
        askQty = if (bigA.isFinite() && bigA > 0.0) bigA else 1.0
        eventTimestampMs = ts
        msgType = MSG_MEXC_BOOK_TICKER
        return msgType
    }

    private fun parseMexcDeal(bytes: ByteArray, length: Int, fallbackNowMs: Long): Int {
        val symIdx = findSymbolIndex(bytes, length, preferLower = false)
        if (symIdx < 0) return MSG_UNKNOWN
        val p = findQuotedOrRawDouble(bytes, length, 'p'.code.toByte())
        val v = findQuotedOrRawDouble(bytes, length, 'v'.code.toByte())
        val sideCode = findRawLong(bytes, length, 'S'.code.toByte())
        val ts = findRawLong(bytes, length, 't'.code.toByte()).let { if (it > 0L) it else fallbackNowMs }
        if (!p.isFinite() || !v.isFinite() || p <= 0.0 || v <= 0.0) return MSG_UNKNOWN
        symbolIndex = symIdx
        tradePrice = p
        tradeQty = v
        // MEXC S: 1 = Buy, 2 = Sell
        tradeIsBuyAggressor = sideCode != 2L
        dealPrices[0] = p
        dealQtys[0] = v
        dealIsBuy[0] = tradeIsBuyAggressor
        dealTimes[0] = ts
        dealCount = 1
        eventTimestampMs = ts
        msgType = MSG_MEXC_DEAL
        return msgType
    }

    /**
     * Zero-allocation Protobuf wire decoder for MEXC Spot v3 PushDataV3ApiWrapper (.pb feeds on wss://wbs-api.mexc.com/ws):
     * - 1 (string): channel
     * - 3 (string): symbol (also supports tag 2 or extraction from channel suffix)
     * - 5 (varint): createTime
     * - 6 (varint): sendTime
     * - 302 / 315 (message): PublicBookTickerV3Api / PublicAggreBookTickerV3Api
     * - 301 / 314 (message): PublicDealsV3Api / PublicAggreDealsV3Api
     */
    private fun parseMexcProtobufWrapper(bytes: ByteArray, length: Int, fallbackNowMs: Long): Int {
        var pos = 0
        var resolvedSymIdx = -1
        var channelStart = -1
        var channelEnd = -1
        var wrapperCreateTime = 0L
        var wrapperSendTime = 0L
        var bookStart = -1
        var bookEnd = -1
        var dealsStart = -1
        var dealsEnd = -1

        while (pos < length) {
            val tag = readVarint(bytes, pos, length)
            if (tag < 0L) return MSG_UNKNOWN
            pos = varintNextPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> {
                    val v = readVarint(bytes, pos, length)
                    if (v < 0L && varintNextPos < 0) return MSG_UNKNOWN
                    pos = varintNextPos
                    if (fieldNum == 5) wrapperCreateTime = v
                    else if (fieldNum == 6) wrapperSendTime = v
                }
                1 -> {
                    pos += 8
                    if (pos > length) return MSG_UNKNOWN
                }
                2 -> {
                    val lenLong = readVarint(bytes, pos, length)
                    if (lenLong < 0L) return MSG_UNKNOWN
                    pos = varintNextPos
                    val subLen = lenLong.toInt()
                    if (subLen < 0 || pos + subLen > length) return MSG_UNKNOWN
                    val subStart = pos
                    val subEnd = pos + subLen
                    pos = subEnd
                    when (fieldNum) {
                        1 -> {
                            channelStart = subStart
                            channelEnd = subEnd
                        }
                        2, 3 -> {
                            if (resolvedSymIdx < 0) {
                                resolvedSymIdx = matchExactSymbol(bytes, subStart, subEnd)
                            }
                        }
                        302, 315 -> {
                            bookStart = subStart
                            bookEnd = subEnd
                        }
                        301, 314 -> {
                            dealsStart = subStart
                            dealsEnd = subEnd
                        }
                    }
                }
                5 -> {
                    pos += 4
                    if (pos > length) return MSG_UNKNOWN
                }
                else -> return MSG_UNKNOWN
            }
        }

        if (resolvedSymIdx < 0 && channelStart >= 0) {
            // Channel ends with `@BTCUSDT`
            var atPos = channelEnd - 1
            while (atPos >= channelStart && bytes[atPos] != '@'.code.toByte()) atPos--
            if (atPos >= channelStart && atPos + 1 < channelEnd) {
                resolvedSymIdx = matchExactSymbol(bytes, atPos + 1, channelEnd)
            }
        }
        if (resolvedSymIdx < 0) return MSG_UNKNOWN

        val ts = when {
            wrapperSendTime > 0L -> wrapperSendTime
            wrapperCreateTime > 0L -> wrapperCreateTime
            else -> fallbackNowMs
        }

        if (bookStart >= 0) {
            return decodeProtoBookTicker(bytes, bookStart, bookEnd, resolvedSymIdx, ts)
        }
        if (dealsStart >= 0) {
            return decodeProtoDeals(bytes, dealsStart, dealsEnd, resolvedSymIdx, ts)
        }
        return MSG_UNKNOWN
    }

    private fun decodeProtoBookTicker(
        bytes: ByteArray,
        start: Int,
        end: Int,
        symIdx: Int,
        tsMs: Long,
    ): Int {
        var pos = start
        var b = Double.NaN
        var bigB = Double.NaN
        var a = Double.NaN
        var bigA = Double.NaN

        while (pos < end) {
            val tag = readVarint(bytes, pos, end)
            if (tag < 0L) return MSG_UNKNOWN
            pos = varintNextPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> {
                    if (readVarint(bytes, pos, end) < 0L && varintNextPos < 0) return MSG_UNKNOWN
                    pos = varintNextPos
                }
                1 -> {
                    pos += 8
                    if (pos > end) return MSG_UNKNOWN
                }
                2 -> {
                    val lenLong = readVarint(bytes, pos, end)
                    if (lenLong < 0L) return MSG_UNKNOWN
                    pos = varintNextPos
                    val strLen = lenLong.toInt()
                    if (strLen < 0 || pos + strLen > end) return MSG_UNKNOWN
                    val sStart = pos
                    val sEnd = pos + strLen
                    pos = sEnd
                    when (fieldNum) {
                        1 -> b = parseAsciiDouble(bytes, sStart, sEnd)
                        2 -> bigB = parseAsciiDouble(bytes, sStart, sEnd)
                        3 -> a = parseAsciiDouble(bytes, sStart, sEnd)
                        4 -> bigA = parseAsciiDouble(bytes, sStart, sEnd)
                    }
                }
                5 -> {
                    pos += 4
                    if (pos > end) return MSG_UNKNOWN
                }
                else -> return MSG_UNKNOWN
            }
        }

        if (!b.isFinite() || !a.isFinite() || b <= 0.0 || a <= 0.0) return MSG_UNKNOWN
        symbolIndex = symIdx
        bidPrice = b
        bidQty = if (bigB.isFinite() && bigB > 0.0) bigB else 1.0
        askPrice = a
        askQty = if (bigA.isFinite() && bigA > 0.0) bigA else 1.0
        eventTimestampMs = tsMs
        msgType = MSG_MEXC_BOOK_TICKER
        return msgType
    }

    private fun decodeProtoDeals(
        bytes: ByteArray,
        start: Int,
        end: Int,
        symIdx: Int,
        wrapperTsMs: Long,
    ): Int {
        var pos = start
        var count = 0
        while (pos < end) {
            val tag = readVarint(bytes, pos, end)
            if (tag < 0L) break
            pos = varintNextPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> {
                    if (readVarint(bytes, pos, end) < 0L && varintNextPos < 0) return MSG_UNKNOWN
                    pos = varintNextPos
                }
                1 -> {
                    pos += 8
                    if (pos > end) return MSG_UNKNOWN
                }
                2 -> {
                    val lenLong = readVarint(bytes, pos, end)
                    if (lenLong < 0L) return MSG_UNKNOWN
                    pos = varintNextPos
                    val itemLen = lenLong.toInt()
                    if (itemLen < 0 || pos + itemLen > end) return MSG_UNKNOWN
                    val iStart = pos
                    val iEnd = pos + itemLen
                    pos = iEnd
                    if (fieldNum == 1 && count < MAX_DEALS_BATCH) {
                        var ipos = iStart
                        var p = Double.NaN
                        var q = Double.NaN
                        var tradeType = 1L
                        var itemTime = wrapperTsMs
                        while (ipos < iEnd) {
                            val itag = readVarint(bytes, ipos, iEnd)
                            if (itag < 0L) break
                            ipos = varintNextPos
                            val ifield = (itag ushr 3).toInt()
                            val iwire = (itag and 0x07L).toInt()
                            when (iwire) {
                                0 -> {
                                    val iv = readVarint(bytes, ipos, iEnd)
                                    if (varintNextPos < 0) break
                                    ipos = varintNextPos
                                    if (ifield == 3) tradeType = iv
                                    else if (ifield == 4 && iv > 0L) itemTime = iv
                                }
                                1 -> {
                                    ipos += 8
                                    if (ipos > iEnd) break
                                }
                                2 -> {
                                    val slen = readVarint(bytes, ipos, iEnd).toInt()
                                    if (slen < 0 || varintNextPos + slen > iEnd) break
                                    val ss = varintNextPos
                                    val se = ss + slen
                                    ipos = se
                                    if (ifield == 1) p = parseAsciiDouble(bytes, ss, se)
                                    else if (ifield == 2) q = parseAsciiDouble(bytes, ss, se)
                                }
                                5 -> {
                                    ipos += 4
                                    if (ipos > iEnd) break
                                }
                                else -> break
                            }
                        }
                        if (p.isFinite() && q.isFinite() && p > 0.0 && q > 0.0) {
                            val isBuy = tradeType != 2L
                            dealPrices[count] = p
                            dealQtys[count] = q
                            dealIsBuy[count] = isBuy
                            dealTimes[count] = itemTime
                            count++
                        }
                    }
                }
                5 -> {
                    pos += 4
                    if (pos > end) return MSG_UNKNOWN
                }
                else -> return MSG_UNKNOWN
            }
        }
        if (count <= 0) return MSG_UNKNOWN
        val lastIdx = count - 1
        symbolIndex = symIdx
        dealCount = count
        tradePrice = dealPrices[lastIdx]
        tradeQty = dealQtys[lastIdx]
        tradeIsBuyAggressor = dealIsBuy[lastIdx]
        eventTimestampMs = dealTimes[lastIdx]
        msgType = MSG_MEXC_DEAL
        return msgType
    }

    private var varintNextPos: Int = 0

    private fun readVarint(bytes: ByteArray, start: Int, limit: Int): Long {
        var pos = start
        var shift = 0
        var result = 0L
        while (pos < limit && shift < 64) {
            val b = bytes[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                varintNextPos = pos
                return result
            }
            shift += 7
        }
        varintNextPos = -1
        return -1L
    }

    private fun matchExactSymbol(bytes: ByteArray, start: Int, end: Int): Int {
        val targetLen = end - start
        if (targetLen <= 0) return -1
        for (symIdx in 0 until SovereignConfig.PAIR_COUNT) {
            val pat = EXCHANGE_SYMBOLS_BYTES[symIdx]
            if (pat.size == targetLen && matchesAt(bytes, end, start, pat)) {
                return symIdx
            }
        }
        return -1
    }

    private fun findSymbolIndex(bytes: ByteArray, length: Int, preferLower: Boolean): Int {
        // First scan `"s":"BTCUSDT"`
        var i = 0
        while (i < length - 8) {
            if (bytes[i] == '"'.code.toByte() &&
                bytes[i + 1] == 's'.code.toByte() &&
                bytes[i + 2] == '"'.code.toByte() &&
                bytes[i + 3] == ':'.code.toByte()
            ) {
                var p = i + 4
                while (p < length && (bytes[p] == ' '.code.toByte() || bytes[p] == '"'.code.toByte())) p++
                for (symIdx in 0 until SovereignConfig.PAIR_COUNT) {
                    val pat = EXCHANGE_SYMBOLS_BYTES[symIdx]
                    if (matchesAt(bytes, length, p, pat)) return symIdx
                }
            }
            i++
        }
        // Fallback scan in stream/channel names (uppercase or lowercase)
        val table = if (preferLower) BINANCE_LOWER_BYTES else EXCHANGE_SYMBOLS_BYTES
        for (symIdx in 0 until SovereignConfig.PAIR_COUNT) {
            if (containsBytes(bytes, length, table[symIdx])) return symIdx
            if (containsBytes(bytes, length, BINANCE_LOWER_BYTES[symIdx])) return symIdx
        }
        return -1
    }

    private fun findQuotedOrRawDouble(bytes: ByteArray, length: Int, keyChar: Byte): Double {
        var i = 0
        val limit = length - 5
        while (i < limit) {
            if (bytes[i] == '"'.code.toByte() &&
                bytes[i + 1] == keyChar &&
                bytes[i + 2] == '"'.code.toByte() &&
                bytes[i + 3] == ':'.code.toByte()
            ) {
                var p = i + 4
                while (p < length && bytes[p] == ' '.code.toByte()) p++
                val quoted = p < length && bytes[p] == '"'.code.toByte()
                if (quoted) p++
                if (p < length && ((bytes[p] in '0'.code.toByte()..'9'.code.toByte()) || bytes[p] == '-'.code.toByte())) {
                    return parseAsciiDouble(bytes, p, length)
                }
            }
            i++
        }
        return Double.NaN
    }

    private fun findRawLong(bytes: ByteArray, length: Int, keyChar: Byte): Long {
        var i = 0
        val limit = length - 5
        while (i < limit) {
            if (bytes[i] == '"'.code.toByte() &&
                bytes[i + 1] == keyChar &&
                bytes[i + 2] == '"'.code.toByte() &&
                bytes[i + 3] == ':'.code.toByte()
            ) {
                var p = i + 4
                while (p < length && (bytes[p] == ' '.code.toByte() || bytes[p] == '"'.code.toByte())) p++
                if (p < length && bytes[p] in '0'.code.toByte()..'9'.code.toByte()) {
                    var res = 0L
                    while (p < length && bytes[p] in '0'.code.toByte()..'9'.code.toByte()) {
                        res = res * 10L + (bytes[p] - '0'.code.toByte())
                        p++
                    }
                    return res
                }
            }
            i++
        }
        return 0L
    }

    private fun findBooleanField(bytes: ByteArray, length: Int, keyChar: Byte, defaultVal: Boolean): Boolean {
        var i = 0
        val limit = length - 7
        while (i < limit) {
            if (bytes[i] == '"'.code.toByte() &&
                bytes[i + 1] == keyChar &&
                bytes[i + 2] == '"'.code.toByte() &&
                bytes[i + 3] == ':'.code.toByte()
            ) {
                var p = i + 4
                while (p < length && bytes[p] == ' '.code.toByte()) p++
                if (p < length) {
                    if (bytes[p] == 't'.code.toByte()) return true
                    if (bytes[p] == 'f'.code.toByte()) return false
                }
            }
            i++
        }
        return defaultVal
    }

    private fun containsBytes(haystack: ByteArray, haystackLen: Int, needle: ByteArray): Boolean {
        val nLen = needle.size
        if (nLen == 0 || haystackLen < nLen) return false
        val limit = haystackLen - nLen
        val first = needle[0]
        var i = 0
        while (i <= limit) {
            if (haystack[i] == first && matchesAt(haystack, haystackLen, i, needle)) {
                return true
            }
            i++
        }
        return false
    }

    private fun matchesAt(haystack: ByteArray, haystackLen: Int, offset: Int, needle: ByteArray): Boolean {
        if (offset + needle.size > haystackLen) return false
        for (j in needle.indices) {
            if (haystack[offset + j] != needle[j]) return false
        }
        return true
    }

    /**
     * Parses ASCII floating point number directly from [bytes] starting at [start] without String allocation.
     */
    fun parseAsciiDouble(bytes: ByteArray, start: Int, length: Int): Double {
        var p = start
        if (p >= length) return Double.NaN
        var neg = false
        if (bytes[p] == '-'.code.toByte()) {
            neg = true
            p++
        }
        var mantissa = 0L
        var fracDiv = 1.0
        var seenDot = false
        var seenDigit = false
        while (p < length) {
            val b = bytes[p]
            if (b in '0'.code.toByte()..'9'.code.toByte()) {
                seenDigit = true
                val digit = b - '0'.code.toByte()
                if (mantissa < 900_000_000_000_000_000L) {
                    mantissa = mantissa * 10L + digit
                    if (seenDot) {
                        fracDiv *= 10.0
                    }
                }
                p++
            } else if (b == '.'.code.toByte() && !seenDot) {
                seenDot = true
                p++
            } else if (b == 'e'.code.toByte() || b == 'E'.code.toByte()) {
                // Rare scientific notation fallback
                p++
                var expNeg = false
                if (p < length && bytes[p] == '-'.code.toByte()) {
                    expNeg = true
                    p++
                } else if (p < length && bytes[p] == '+'.code.toByte()) {
                    p++
                }
                var expVal = 0
                while (p < length && bytes[p] in '0'.code.toByte()..'9'.code.toByte()) {
                    expVal = expVal * 10 + (bytes[p] - '0'.code.toByte())
                    p++
                }
                val baseVal = (mantissa.toDouble() / fracDiv)
                val pow10 = Math.pow(10.0, (if (expNeg) -expVal else expVal).toDouble())
                val signed = if (neg) -baseVal * pow10 else baseVal * pow10
                return signed
            } else {
                break
            }
        }
        if (!seenDigit) return Double.NaN
        val absVal = mantissa.toDouble() / fracDiv
        return if (neg) -absVal else absVal
    }
}
