package com.sovereign.protocol.core

import com.sovereign.protocol.config.SovereignConfig

/**
 * Invariant 5: O(1) 64-Bucket Log2-Nanosecond Stage Profiler.
 * Zero heap allocations on recordStageNs() / recordTickTotalNs().
 * SNAPSHOT projection is tracked in an isolated stage against a 1,000 us background budget.
 */
class StageProfiler {
    companion object {
        const val BUCKET_COUNT: Int = 64

        const val STAGE_FEED_PARSE: Int = 0
        const val STAGE_MICROSTRUCTURE: Int = 1
        const val STAGE_SECTOR_ROTATION: Int = 2
        const val STAGE_CONTINUUM_SIGNAL: Int = 3
        const val STAGE_MAKER_EXECUTION: Int = 4
        const val STAGE_EXIT_CONTROL: Int = 5
        const val STAGE_RISK_KELLY: Int = 6
        const val STAGE_TICK_TOTAL: Int = 7
        const val STAGE_SNAPSHOT: Int = 8
        const val STAGE_COUNT: Int = 9

        val STAGE_NAMES: Array<String> = arrayOf(
            "FEED_PARSE",
            "MICROSTRUCTURE",
            "SECTOR_ROTATION",
            "CONTINUUM_SIGNAL",
            "MAKER_EXECUTION",
            "EXIT_CONTROL",
            "RISK_KELLY",
            "TICK_TOTAL",
            "SNAPSHOT",
        )
    }

    private val histograms: LongArray = LongArray(STAGE_COUNT * BUCKET_COUNT)
    private val counts: LongArray = LongArray(STAGE_COUNT)
    private val sumNs: LongArray = LongArray(STAGE_COUNT)
    private val maxNs: LongArray = LongArray(STAGE_COUNT)

    fun recordStageNs(stageIndex: Int, elapsedNs: Long) {
        if (stageIndex < 0 || stageIndex >= STAGE_COUNT) return
        val clampedNs = if (elapsedNs < 0L) 0L else elapsedNs
        val bucket = if (clampedNs == 0L) 0 else (63 - java.lang.Long.numberOfLeadingZeros(clampedNs)).coerceIn(0, BUCKET_COUNT - 1)
        histograms[stageIndex * BUCKET_COUNT + bucket] += 1L
        counts[stageIndex] += 1L
        sumNs[stageIndex] += clampedNs
        if (clampedNs > maxNs[stageIndex]) {
            maxNs[stageIndex] = clampedNs
        }
    }

    fun getCount(stageIndex: Int): Long = counts[stageIndex]

    fun getMeanUs(stageIndex: Int): Double {
        val c = counts[stageIndex]
        if (c <= 0L) return 0.0
        return (sumNs[stageIndex].toDouble() / c.toDouble()) / 1_000.0
    }

    fun getMaxUs(stageIndex: Int): Double = maxNs[stageIndex].toDouble() / 1_000.0

    fun getPercentileUs(stageIndex: Int, quantile: Double): Double {
        val total = counts[stageIndex]
        if (total <= 0L) return 0.0
        val target = (total.toDouble() * quantile).toLong().coerceAtLeast(1L)
        var acc = 0L
        val base = stageIndex * BUCKET_COUNT
        for (b in 0 until BUCKET_COUNT) {
            val prevAcc = acc
            val countInBucket = histograms[base + b]
            acc += countInBucket
            if (acc >= target) {
                val maxObserved = maxNs[stageIndex].coerceAtLeast(1L)
                if (b == 0) return 0.0
                val lowerNs = 1L shl b
                val upperNs = if (b >= 62) maxObserved else (1L shl (b + 1)).coerceAtMost(maxObserved)
                val clampedLow = lowerNs.coerceAtMost(upperNs)
                val frac = if (countInBucket > 0L) {
                    ((target - prevAcc).toDouble() / countInBucket.toDouble()).coerceIn(0.0, 1.0)
                } else 0.5
                val interpNs = clampedLow.toDouble() + frac * (upperNs - clampedLow).toDouble()
                return interpNs / 1_000.0
            }
        }
        return maxNs[stageIndex].toDouble() / 1_000.0
    }

    fun snapshotStats(out: Array<StageStatsSnapshot>) {
        for (s in 0 until STAGE_COUNT) {
            out[s] = StageStatsSnapshot(
                stageName = STAGE_NAMES[s],
                count = counts[s],
                meanUs = getMeanUs(s),
                p50Us = getPercentileUs(s, 0.50),
                p99Us = getPercentileUs(s, 0.99),
                maxUs = getMaxUs(s),
                budgetUs = if (s == STAGE_SNAPSHOT) SovereignConfig.SNAPSHOT_BUDGET_US.toDouble() else SovereignConfig.HOT_PATH_TARGET_US,
            )
        }
    }

    fun reset() {
        histograms.fill(0L)
        counts.fill(0L)
        sumNs.fill(0L)
        maxNs.fill(0L)
    }
}

data class StageStatsSnapshot(
    val stageName: String,
    val count: Long,
    val meanUs: Double,
    val p50Us: Double,
    val p99Us: Double,
    val maxUs: Double,
    val budgetUs: Double,
)
