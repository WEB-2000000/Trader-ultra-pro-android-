package com.sovereign.protocol.config

/**
 * Sovereign Protocol — Halal Spot Constitutional Configuration & Universe Constants.
 * Invariant 1: SPOT_ONLY = true, LEVERAGE = 1, FEE_RATE = 0.0.
 */
object SovereignConfig {
    const val PROTOCOL_NAME: String = "Sovereign Protocol"
    const val EXCHANGE: String = "mexc"
    const val API_VERSION: String = "v3"
    const val MARKET_TYPE: String = "spot"

    // Constitutional Invariant 1: 100% Halal Spot Only
    const val SPOT_ONLY: Boolean = true
    const val LEVERAGE: Int = 1
    const val ALLOW_SHORT: Boolean = false
    const val FEE_RATE: Double = 0.0
    const val DEFAULT_PAPER_BALANCE_USDT: Double = 10.0

    // Android Translation Guard #2: Tightened Mobile Lead & Book Freshness
    const val MAX_LEAD_AGE_MS: Long = 1_200L
    const val MAX_TIER1_BOOK_AGE_MS: Long = 2_500L
    const val MAX_TIER2_BOOK_AGE_MS: Long = 5_500L

    // Android Translation Guard #1: Spread & Precision Guards
    const val MIN_SPREAD_TICKS: Int = 2
    const val MIN_SPREAD_BPS: Double = 1.8
    const val DEFAULT_MIN_NOTIONAL_USDT: Double = 5.0

    // Warmup thresholds
    const val GENESIS_WARMUP_MS: Long = 15_000L
    const val GENESIS_WARMUP_TICKS: Int = 120

    // UI Coalescing & Budget
    const val SNAPSHOT_PUBLISH_INTERVAL_MS: Long = 250L
    const val SNAPSHOT_IDLE_REFRESH_MS: Long = 1_000L
    const val SNAPSHOT_BUDGET_US: Long = 1_000L
    const val HOT_PATH_TARGET_US: Double = 8.0
    const val HOT_PATH_P99_TARGET_US: Double = 8.0

    // Curated 10 Liquid Halal Spot Pairs (indexed 0..9 for flat primitive arrays)
    const val PAIR_COUNT: Int = 10

    val TRADING_PAIRS: Array<String> = arrayOf(
        "BTC/USDT",
        "ETH/USDT",
        "SOL/USDT",
        "NEAR/USDT",
        "BNB/USDT",
        "XRP/USDT",
        "SUI/USDT",
        "AVAX/USDT",
        "LINK/USDT",
        "ADA/USDT",
    )

    val ASSET_DISPLAY_NAMES: Array<String> = arrayOf(
        "Bitcoin Spot",
        "Ethereum Spot",
        "Solana Spot",
        "NEAR Protocol Spot",
        "BNB Spot",
        "XRP Spot",
        "Sui Spot",
        "Avalanche Spot",
        "Chainlink Spot",
        "Cardano Spot",
    )

    val BASE_ASSETS: Array<String> = arrayOf(
        "BTC", "ETH", "SOL", "NEAR", "BNB", "XRP", "SUI", "AVAX", "LINK", "ADA"
    )

    val EXCHANGE_SYMBOLS: Array<String> = arrayOf(
        "BTCUSDT", "ETHUSDT", "SOLUSDT", "NEARUSDT", "BNBUSDT",
        "XRPUSDT", "SUIUSDT", "AVAXUSDT", "LINKUSDT", "ADAUSDT"
    )

    val BINANCE_STREAMS_LOWER: Array<String> = arrayOf(
        "btcusdt", "ethusdt", "solusdt", "nearusdt", "bnbusdt",
        "xrpusdt", "suiusdt", "avaxusdt", "linkusdt", "adausdt"
    )

    // Fallback default tick sizes overridden at startup via MEXC /api/v3/exchangeInfo
    val DEFAULT_TICK_SIZES: DoubleArray = doubleArrayOf(
        0.01,   // BTCUSDT
        0.01,   // ETHUSDT
        0.01,   // SOLUSDT
        0.001,  // NEARUSDT
        0.01,   // BNBUSDT
        0.0001, // XRPUSDT
        0.0001, // SUIUSDT
        0.01,   // AVAXUSDT
        0.001,  // LINKUSDT
        0.0001, // ADAUSDT
    )

    val DEFAULT_STEP_SIZES: DoubleArray = doubleArrayOf(
        0.00001, // BTCUSDT
        0.0001,  // ETHUSDT
        0.01,    // SOLUSDT
        0.1,     // NEARUSDT
        0.001,   // BNBUSDT
        0.01,    // XRPUSDT
        0.1,     // SUIUSDT
        0.01,    // AVAXUSDT
        0.01,    // LINKUSDT
        0.1,     // ADAUSDT
    )

    const val BTC_INDEX: Int = 0
    const val ETH_INDEX: Int = 1

    fun symbolIndexOf(symbol: String?): Int {
        if (symbol == null) return -1
        for (i in 0 until PAIR_COUNT) {
            if (TRADING_PAIRS[i] == symbol || EXCHANGE_SYMBOLS[i].equals(symbol, ignoreCase = true)) {
                return i
            }
        }
        return -1
    }

    fun isTier1(index: Int): Boolean = index in 0..2

    fun maxBookAgeMs(index: Int): Long =
        if (isTier1(index)) MAX_TIER1_BOOK_AGE_MS else MAX_TIER2_BOOK_AGE_MS
}
