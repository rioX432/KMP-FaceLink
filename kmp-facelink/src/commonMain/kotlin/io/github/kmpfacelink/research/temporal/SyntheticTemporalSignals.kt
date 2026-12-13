package io.github.kmpfacelink.research.temporal

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Deterministic synthetic blend-shape signals for the causal smoothing benchmark (#1004).
 *
 * Every generator is a pure function of its arguments (noise and timestamp jitter take an explicit
 * seed), so a benchmark report can be reproduced bit for bit. These are idealised shapes chosen to
 * isolate one behaviour each; they are not recordings of faces and say nothing about how a real
 * blink or mouth movement looks to a particular estimator.
 */
internal object SyntheticTemporalSignals {

    /** `count` timestamps starting at [startMs], [periodMs] apart. */
    fun uniformTimestamps(count: Int, periodMs: Long, startMs: Long = 0L): LongArray {
        require(count > 0) { "count must be positive" }
        require(periodMs > 0L) { "periodMs must be positive" }
        return LongArray(count) { startMs + it * periodMs }
    }

    /**
     * `count` strictly increasing timestamps whose spacing is [meanPeriodMs] plus a uniform offset in
     * `[-jitterMs, +jitterMs]`, never less than one millisecond.
     */
    fun irregularTimestamps(count: Int, meanPeriodMs: Long, jitterMs: Long, seed: Int, startMs: Long = 0L): LongArray {
        require(count > 0) { "count must be positive" }
        require(meanPeriodMs > 0L && jitterMs >= 0L) { "period must be positive and jitter non-negative" }
        val random = Random(seed)
        val out = LongArray(count)
        out[0] = startMs
        for (index in 1 until count) {
            val spacing = meanPeriodMs + random.nextLong(-jitterMs, jitterMs + 1)
            out[index] = out[index - 1] + spacing.coerceAtLeast(1L)
        }
        return out
    }

    /** [from] before [atMs], [to] from [atMs] on. */
    fun step(timestampsMs: LongArray, atMs: Long, from: Double, to: Double): TimedSignal =
        TimedSignal(timestampsMs, DoubleArray(timestampsMs.size) { if (timestampsMs[it] < atMs) from else to })

    /**
     * A raised-cosine peak from [baseline] to [peak] and back, lasting [durationMs] from [startMs]:
     * the shape of a fast blink, which closes and reopens within a few frames.
     */
    fun blinkPeak(
        timestampsMs: LongArray,
        startMs: Long,
        durationMs: Long,
        baseline: Double,
        peak: Double
    ): TimedSignal {
        require(durationMs > 0L) { "durationMs must be positive" }
        return TimedSignal(
            timestampsMs,
            DoubleArray(timestampsMs.size) { index ->
                val phase = (timestampsMs[index] - startMs).toDouble() / durationMs
                if (phase <= 0.0 || phase >= 1.0) {
                    baseline
                } else {
                    baseline + (peak - baseline) * HALF * (1.0 - cos(2.0 * PI * phase))
                }
            },
        )
    }

    /** [baseline] everywhere except the single first sample at or after [atMs], which is [outlier]. */
    fun impulseOutlier(timestampsMs: LongArray, atMs: Long, baseline: Double, outlier: Double): TimedSignal {
        val index = timestampsMs.indexOfFirst { it >= atMs }
        require(index >= 0) { "no sample at or after $atMs" }
        return TimedSignal(timestampsMs, DoubleArray(timestampsMs.size) { if (it == index) outlier else baseline })
    }

    /** `offset + amplitude * sin(2 pi f t)`, e.g. a mouth opening and closing while speaking. */
    fun oscillation(timestampsMs: LongArray, frequencyHz: Double, offset: Double, amplitude: Double): TimedSignal =
        TimedSignal(
            timestampsMs,
            DoubleArray(timestampsMs.size) { index ->
                offset + amplitude * sin(2.0 * PI * frequencyHz * timestampsMs[index] / MILLIS_PER_SECOND)
            },
        )

    /** [from] until [startMs], a straight line to [to] at [endMs], then [to]. */
    fun ramp(timestampsMs: LongArray, startMs: Long, endMs: Long, from: Double, to: Double): TimedSignal {
        require(endMs > startMs) { "endMs must follow startMs" }
        return TimedSignal(
            timestampsMs,
            DoubleArray(timestampsMs.size) { index ->
                val t = timestampsMs[index]
                when {
                    t <= startMs -> from
                    t >= endMs -> to
                    else -> from + (to - from) * (t - startMs).toDouble() / (endMs - startMs)
                }
            },
        )
    }

    /** Adds zero-mean Gaussian noise with [stdDev] and clamps to the blend-shape range 0..1. */
    fun withNoise(signal: TimedSignal, stdDev: Double, seed: Int): TimedSignal {
        require(stdDev >= 0.0) { "stdDev must be non-negative" }
        val random = Random(seed)
        return signal.mapValues { _, value -> (value + stdDev * gaussian(random)).coerceIn(0.0, 1.0) }
    }

    /** Removes every sample with `fromMs <= timestamp < toMs`, as when frames are not delivered. */
    fun withDropout(signal: TimedSignal, fromMs: Long, toMs: Long): TimedSignal {
        require(toMs > fromMs) { "toMs must follow fromMs" }
        val kept = signal.timestampsMs.indices.filter { index ->
            signal.timestampsMs[index] < fromMs || signal.timestampsMs[index] >= toMs
        }
        require(kept.isNotEmpty()) { "dropout removed every sample" }
        return TimedSignal(
            LongArray(kept.size) { signal.timestampsMs[kept[it]] },
            DoubleArray(kept.size) { signal.values[kept[it]] },
        )
    }

    // Box-Muller transform; 1 - nextDouble() keeps the logarithm's argument in (0, 1].
    private fun gaussian(random: Random): Double {
        val u1 = 1.0 - random.nextDouble()
        val u2 = random.nextDouble()
        return sqrt(BOX_MULLER_SCALE * ln(u1)) * cos(2.0 * PI * u2)
    }

    private const val HALF = 0.5
    private const val BOX_MULLER_SCALE = -2.0
    private const val MILLIS_PER_SECOND = 1000.0
}
