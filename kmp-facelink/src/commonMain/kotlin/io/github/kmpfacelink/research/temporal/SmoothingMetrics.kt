package io.github.kmpfacelink.research.temporal

import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Pure metrics for comparing a causal smoother's output with a known synthetic truth (#1004).
 *
 * Times are in milliseconds of sample time: they measure the phase delay a filter adds to the
 * signal, not how long the filter takes to compute. Level crossings are linearly interpolated
 * between samples and are always computed the same way for the truth and the output, so an
 * unsmoothed output scores a delay of exactly zero whatever the frame spacing.
 *
 * A metric returns null when the quantity does not exist for this output (a crossing never
 * happens, a signal never settles) rather than substituting a number that looks like a result.
 */
internal object SmoothingMetrics {

    /**
     * Delay of the output's rising crossing of the midpoint between [baseline] and [peak] behind the
     * truth's, searching from [fromMs]. Null when either never crosses (a missed onset).
     */
    fun onsetDelayMs(truth: TimedSignal, output: TimedSignal, fromMs: Long, baseline: Double, peak: Double): Double? {
        val level = midpoint(baseline, peak)
        val rising = peak > baseline
        val truthCrossing = LevelCrossings.firstCrossingMs(truth, fromMs, level, rising) ?: return null
        val outputCrossing = LevelCrossings.firstCrossingMs(output, fromMs, level, rising) ?: return null
        return outputCrossing - truthCrossing
    }

    /**
     * Delay of the output's return across the midpoint behind the truth's. Each signal is searched
     * from its own apex after its own onset, so the onset is not counted twice. Null when either
     * signal never crosses on the way up (an erased event has no offset) or never returns.
     */
    fun offsetDelayMs(truth: TimedSignal, output: TimedSignal, fromMs: Long, baseline: Double, peak: Double): Double? {
        val level = midpoint(baseline, peak)
        val rising = peak > baseline
        val truthReturn = LevelCrossings.returnCrossingMs(truth, fromMs, baseline, level, rising) ?: return null
        val outputReturn = LevelCrossings.returnCrossingMs(output, fromMs, baseline, level, rising) ?: return null
        return outputReturn - truthReturn
    }

    /**
     * `1 - outputExcursion / truthExcursion` inside the window, where an excursion is the largest
     * distance from [baseline]. 0 keeps the full peak, 1 erases it; negative means the output
     * overshot the truth. Null when the truth has no excursion in the window.
     */
    fun peakAttenuation(truth: TimedSignal, output: TimedSignal, fromMs: Long, toMs: Long, baseline: Double): Double? {
        val truthExcursion = maxExcursion(truth, fromMs, toMs, baseline) ?: return null
        if (truthExcursion == 0.0) return null
        val outputExcursion = maxExcursion(output, fromMs, toMs, baseline) ?: return null
        return 1.0 - outputExcursion / truthExcursion
    }

    /**
     * How far the output goes past [finalLevel] after [fromMs], as a fraction of the step size
     * `|finalLevel - baseline|`; 0 when it never passes it.
     */
    fun overshoot(output: TimedSignal, fromMs: Long, baseline: Double, finalLevel: Double): Double {
        val amplitude = abs(finalLevel - baseline)
        require(amplitude > 0.0) { "a step needs distinct baseline and final levels" }
        val direction = sign(finalLevel - baseline)
        val excess = output.indicesIn(fromMs, Long.MAX_VALUE)
            .maxOfOrNull { direction * (output.values[it] - finalLevel) }
        return (excess ?: 0.0).coerceAtLeast(0.0) / amplitude
    }

    /** Population standard deviation of the output inside the window; null when it holds no sample. */
    fun staticJitter(output: TimedSignal, fromMs: Long, toMs: Long): Double? {
        val window = output.indicesIn(fromMs, toMs)
        if (window.isEmpty()) return null
        val mean = window.sumOf { output.values[it] } / window.count()
        return sqrt(window.sumOf { (output.values[it] - mean).let { d -> d * d } } / window.count())
    }

    /**
     * Time from [fromMs] until the output enters `finalLevel +- band` and stays there for every later
     * sample. Null when the last sample is still outside the band.
     */
    fun settlingTimeMs(output: TimedSignal, fromMs: Long, finalLevel: Double, band: Double): Double? {
        require(band >= 0.0) { "band must be non-negative" }
        val window = output.indicesIn(fromMs, Long.MAX_VALUE)
        if (window.isEmpty()) return null
        val lastOutside = window.lastOrNull { abs(output.values[it] - finalLevel) > band }
        return when (lastOutside) {
            null -> (output.timestampsMs[window.first] - fromMs).toDouble()
            window.last -> null
            else -> (output.timestampsMs[lastOutside + 1] - fromMs).toDouble()
        }
    }

    /**
     * Time from reacquisition at [reacquiredMs] until the output settles within [band] of the level
     * the truth holds after the dropout. Same rule as [settlingTimeMs].
     */
    fun recoveryAfterDropoutMs(output: TimedSignal, reacquiredMs: Long, truthLevel: Double, band: Double): Double? =
        settlingTimeMs(output, reacquiredMs, truthLevel, band)

    /**
     * The largest distance from [baseline] the output reaches inside the window after an isolated
     * outlier, as a fraction of the outlier's own distance from it. 0 rejects the outlier entirely,
     * 1 passes it through unchanged.
     */
    fun falseOutlierPeak(output: TimedSignal, fromMs: Long, toMs: Long, baseline: Double, outlier: Double): Double? {
        val outlierExcursion = abs(outlier - baseline)
        require(outlierExcursion > 0.0) { "the outlier must differ from the baseline" }
        return maxExcursion(output, fromMs, toMs, baseline)?.let { it / outlierExcursion }
    }

    /** Peak-to-peak range of the output over that of the truth inside the window. */
    fun amplitudeRatio(truth: TimedSignal, output: TimedSignal, fromMs: Long, toMs: Long): Double? {
        val truthRange = range(truth, fromMs, toMs) ?: return null
        if (truthRange == 0.0) return null
        return range(output, fromMs, toMs)?.let { it / truthRange }
    }
}

/** Interpolated level crossings shared by the delay metrics. */
internal object LevelCrossings {

    /**
     * Interpolated time at which [signal] first crosses [level] at or after [fromMs], moving up when
     * [rising] and down otherwise; null when it never does.
     */
    fun firstCrossingMs(signal: TimedSignal, fromMs: Long, level: Double, rising: Boolean): Double? {
        val t = signal.timestampsMs
        val v = signal.values
        val start = t.indexOfFirst { it >= fromMs }
        if (start < 0) return null
        if (reached(v[start], level, rising)) return t[start].toDouble()
        for (index in start + 1 until signal.size) {
            if (reached(v[index], level, rising)) {
                val fraction = (level - v[index - 1]) / (v[index] - v[index - 1])
                return t[index - 1] + fraction * (t[index] - t[index - 1])
            }
        }
        return null
    }

    /** The crossing back across [level] after the apex that follows the first onset crossing. */
    fun returnCrossingMs(signal: TimedSignal, fromMs: Long, baseline: Double, level: Double, rising: Boolean): Double? {
        val onset = firstCrossingMs(signal, fromMs, level, rising) ?: return null
        val apex = signal.indicesIn(onset.toLong(), Long.MAX_VALUE)
            .maxByOrNull { abs(signal.values[it] - baseline) } ?: return null
        return firstCrossingMs(signal, signal.timestampsMs[apex], level, !rising)
    }

    private fun reached(value: Double, level: Double, rising: Boolean): Boolean =
        if (rising) value >= level else value <= level
}

private fun midpoint(baseline: Double, peak: Double): Double = (baseline + peak) / 2.0

private fun maxExcursion(signal: TimedSignal, fromMs: Long, toMs: Long, baseline: Double): Double? =
    signal.indicesIn(fromMs, toMs).maxOfOrNull { abs(signal.values[it] - baseline) }

private fun range(signal: TimedSignal, fromMs: Long, toMs: Long): Double? {
    val window = signal.indicesIn(fromMs, toMs)
    if (window.isEmpty()) return null
    return window.maxOf { signal.values[it] } - window.minOf { signal.values[it] }
}
