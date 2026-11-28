# Sovereign Protocol (Android Native Kotlin)

Native Android **100% Halal Spot (`1x`) Quantitative Trading Engine** ported with 1:1 mathematical fidelity from `Trader-X` (`Sovereign Protocol`) into Kotlin, Jetpack Compose, and a zero-allocation sub-`8 µs` (`< 0.008 ms/tick`) hot-path actor.

## 5 Non-Negotiable Constitutional Invariants
1. **100% Halal Spot-Only (`1x`):** `SPOT_ONLY = true`, `LEVERAGE = 1`, `ALLOW_SHORT = false`, `FEE_RATE = 0.0`. Zero margin, futures, or shorting.
2. **`0%` Fee `LIMIT_MAKER` (`postOnly`) Execution:** Normal entries and exits execute strictly via `LIMIT_MAKER`. `COLLAR_IOC` (`0.05%` emergency taker cap) is strictly reserved for the **`3.00%` equity drawdown circuit breaker** or explicit operator emergency flatten.
3. **Queue Priority Discipline (`Reprice = 0`):** Entry bids sit strictly at `bestBid` (`forceTickImprovement = false`) with zero upward chasing.
4. **4-Bucket Balance Conservation:** `Free USDT + Locked + Spot Asset Value == Initial Capital + Realized PnL + Unrealized PnL` (`abs(delta) < $0.001`).
5. **Sub-`8 µs` Zero-Allocation Hot Path:** Single-writer flat primitive arrays (`DoubleArray`/`LongArray`/`IntArray`) on `FastBrainActor`, zero-allocation `AsciiByteScanner`, `O(1)` 64-bucket `StageProfiler` (`SNAPSHOT` isolated on a `1,000 µs` budget), and a zero-allocation `256`-slot `ExecutionLogRingBuffer`.

## 6 Android Translation Guards
1. **Dynamic MEXC `exchangeInfo` Precision:** Hydrates live per-symbol `tickSize`, `stepSize`, and `minNotional` (`>= $5.00`) from `/api/v3/exchangeInfo`, enforcing `spreadTicks >= 2 && spreadBps >= 1.8`.
2. **Multiplexed Dual-Socket Feeds + `CROSSED_BOOK_SHIELD`:** Single Binance combined stream socket (`@bookTicker`/`@aggTrade`, `MAX_LEAD_AGE_MS = 1,200 ms`) and single MEXC multiplexed socket (`public.bookTicker` + `public.deals`). Any `bid >= ask` frame invalidates the local book, triggers `CROSSED_BOOK_SHIELD`, and dispatches an async `/api/v3/depth?limit=20` resync.
3. **Calm Queue Persistence:** 1:1 `QueueEstimator` fill probability and adverse selection hysteresis over flat primitive buffers.
4. **Rate-Limited MEXC v3 Signer:** HMAC-SHA256 REST order queue (`<= 6 req/sec`) with `/api/v3/time` clock offset sync.
5. **Coalesced UI Projection:** `StateFlow<EngineSnapshot>` coalesced at `250 ms` dirty / `1,000 ms` idle cadence across 4 Compose M3 tabs (`Overview`, `Matrix`, `Executions`, `Controls`).
6. **Atomic Background Storage:** Off-hot-path atomic temp-and-rename JSON persistence (`portfolio-state.json`, `engine-brain-state.json`, `api-credentials.json`) and 500ms batched `execution-log.ndjson` writes.

## Build & Verification
```bash
# Run JVM quantitative invariants & sub-8us hot-path benchmark
gradle :app:testDebugUnitTest

# Build Android debug APK
gradle :app:assembleDebug
```
