package io.github.kmpfacelink.research.temporal

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyntheticTemporalSignalsTest {

    private val timestamps = SyntheticTemporalSignals.uniformTimestamps(count = 10, periodMs = 10L)

    @Test
    fun uniformTimestampsAreEvenlySpaced() {
        assertContentEquals(longArrayOf(5L, 15L, 25L), SyntheticTemporalSignals.uniformTimestamps(3, 10L, 5L))
    }

    @Test
    fun irregularTimestampsAreStrictlyIncreasingBoundedAndReproducible() {
        val first = SyntheticTemporalSignals.irregularTimestamps(200, 33L, 15L, seed = 7)
        val second = SyntheticTemporalSignals.irregularTimestamps(200, 33L, 15L, seed = 7)

        assertContentEquals(first, second)
        for (index in 1 until first.size) {
            assertTrue(first[index] - first[index - 1] in 18L..48L, "spacing at $index")
        }
        assertTrue((1 until first.size).map { first[it] - first[it - 1] }.toSet().size > 1, "spacing must vary")
    }

    @Test
    fun stepSwitchesAtTheFirstSampleAtOrAfterItsTime() {
        val step = SyntheticTemporalSignals.step(timestamps, atMs = 30L, from = 0.1, to = 0.8)

        assertEquals(listOf(0.1, 0.1, 0.1, 0.8), step.values.take(4))
    }

    @Test
    fun blinkPeakRisesToItsPeakAtMidDurationAndReturns() {
        val blink = SyntheticTemporalSignals.blinkPeak(
            timestamps,
            startMs = 20L,
            durationMs = 40L,
            baseline = 0.1,
            peak = 0.9
        )

        assertEquals(0.1, blink.values[2], EPS)
        assertEquals(0.5, blink.values[3], EPS)
        assertEquals(0.9, blink.values[4], EPS)
        assertEquals(0.5, blink.values[5], EPS)
        assertEquals(0.1, blink.values[6], EPS)
    }

    @Test
    fun impulseOutlierChangesExactlyOneSample() {
        val outlier = SyntheticTemporalSignals.impulseOutlier(timestamps, atMs = 25L, baseline = 0.05, outlier = 0.95)

        assertEquals(1, outlier.values.count { it == 0.95 })
        assertEquals(0.95, outlier.values[3])
    }

    @Test
    fun oscillationAndRampFollowTheirFormulas() {
        val wave = SyntheticTemporalSignals.oscillation(timestamps, frequencyHz = 25.0, offset = 0.5, amplitude = 0.2)
        val ramp = SyntheticTemporalSignals.ramp(timestamps, startMs = 20L, endMs = 60L, from = 0.0, to = 0.8)

        assertEquals(0.5, wave.values[0], EPS)
        assertEquals(0.7, wave.values[1], EPS)
        assertEquals(listOf(0.0, 0.0, 0.0, 0.2, 0.4, 0.6, 0.8, 0.8), ramp.values.take(8).map { round(it) })
    }

    @Test
    fun noiseIsReproducibleZeroMeanAndClamped() {
        val flat = SyntheticTemporalSignals.step(SyntheticTemporalSignals.uniformTimestamps(4000, 1L), 0L, 0.5, 0.5)

        val first = SyntheticTemporalSignals.withNoise(flat, 0.05, seed = 3)
        val second = SyntheticTemporalSignals.withNoise(flat, 0.05, seed = 3)
        val extreme = SyntheticTemporalSignals.withNoise(flat, 5.0, seed = 3)

        assertContentEquals(first.values, second.values)
        assertTrue(abs(first.values.average() - 0.5) < 0.005, "mean ${first.values.average()}")
        val stdDev = SmoothingMetrics.staticJitter(first, 0L, Long.MAX_VALUE) ?: error("empty")
        assertTrue(abs(stdDev - 0.05) < 0.005, "stdDev $stdDev")
        assertTrue(extreme.values.all { it in 0.0..1.0 })
    }

    @Test
    fun dropoutRemovesTheFramesInsideTheInterval() {
        val signal = SyntheticTemporalSignals.step(timestamps, 0L, 0.3, 0.3)

        val dropped = SyntheticTemporalSignals.withDropout(signal, fromMs = 20L, toMs = 50L)

        assertContentEquals(longArrayOf(0L, 10L, 50L, 60L, 70L, 80L, 90L), dropped.timestampsMs)
    }

    private fun round(value: Double): Double = kotlin.math.round(value * 1e9) / 1e9

    private companion object {
        const val EPS = 1e-9
    }
}
