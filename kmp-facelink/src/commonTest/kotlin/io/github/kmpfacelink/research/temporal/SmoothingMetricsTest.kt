package io.github.kmpfacelink.research.temporal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SmoothingMetricsTest {

    private fun signal(vararg pairs: Pair<Long, Double>) =
        TimedSignal(LongArray(pairs.size) { pairs[it].first }, DoubleArray(pairs.size) { pairs[it].second })

    @Test
    fun crossingIsInterpolatedBetweenSamples() {
        val ramp = signal(0L to 0.0, 10L to 0.2, 20L to 0.6)

        val crossing = LevelCrossings.firstCrossingMs(ramp, 0L, 0.4, rising = true)

        assertEquals(15.0, assertNotNull(crossing), EPS)
        assertNull(LevelCrossings.firstCrossingMs(ramp, 0L, 0.7, rising = true))
        assertEquals(0.0, assertNotNull(LevelCrossings.firstCrossingMs(ramp, 0L, 0.1, rising = false)), EPS)
    }

    @Test
    fun unsmoothedOutputHasZeroOnsetAndOffsetDelay() {
        val truth = signal(0L to 0.0, 30L to 0.0, 60L to 1.0, 90L to 1.0, 120L to 0.0)

        assertEquals(0.0, assertNotNull(SmoothingMetrics.onsetDelayMs(truth, truth, 0L, 0.0, 1.0)), EPS)
        assertEquals(0.0, assertNotNull(SmoothingMetrics.offsetDelayMs(truth, truth, 0L, 0.0, 1.0)), EPS)
    }

    @Test
    fun aOneFrameLateCopyIsDelayedByOneFrame() {
        val truth = signal(0L to 0.0, 30L to 0.0, 60L to 1.0, 90L to 1.0, 120L to 0.0, 150L to 0.0)
        val late = signal(0L to 0.0, 30L to 0.0, 60L to 0.0, 90L to 1.0, 120L to 1.0, 150L to 0.0)

        assertEquals(30.0, assertNotNull(SmoothingMetrics.onsetDelayMs(truth, late, 0L, 0.0, 1.0)), EPS)
        assertEquals(30.0, assertNotNull(SmoothingMetrics.offsetDelayMs(truth, late, 0L, 0.0, 1.0)), EPS)
    }

    @Test
    fun anErasedEventHasNoOnsetOrOffset() {
        val truth = signal(0L to 0.0, 30L to 1.0, 60L to 0.0)
        val erased = signal(0L to 0.0, 30L to 0.3, 60L to 0.1)

        assertNull(SmoothingMetrics.onsetDelayMs(truth, erased, 0L, 0.0, 1.0))
        assertNull(SmoothingMetrics.offsetDelayMs(truth, erased, 0L, 0.0, 1.0))
    }

    @Test
    fun peakAttenuationIsTheLostFractionOfTheExcursion() {
        val truth = signal(0L to 0.1, 30L to 0.9, 60L to 0.1)
        val halved = signal(0L to 0.1, 30L to 0.5, 60L to 0.1)

        assertEquals(0.5, assertNotNull(SmoothingMetrics.peakAttenuation(truth, halved, 0L, 60L, 0.1)), EPS)
        assertEquals(0.0, assertNotNull(SmoothingMetrics.peakAttenuation(truth, truth, 0L, 60L, 0.1)), EPS)
        assertNull(SmoothingMetrics.peakAttenuation(signal(0L to 0.1), halved, 0L, 60L, 0.1))
    }

    @Test
    fun overshootIsMeasuredPastTheFinalLevelInEitherDirection() {
        val rising = signal(0L to 0.2, 30L to 0.9, 60L to 0.8)
        val falling = signal(0L to 0.8, 30L to 0.1, 60L to 0.2)
        val monotone = signal(0L to 0.2, 30L to 0.5, 60L to 0.8)

        assertEquals(1.0 / 6.0, SmoothingMetrics.overshoot(rising, 0L, 0.2, 0.8), EPS)
        assertEquals(1.0 / 6.0, SmoothingMetrics.overshoot(falling, 0L, 0.8, 0.2), EPS)
        assertEquals(0.0, SmoothingMetrics.overshoot(monotone, 0L, 0.2, 0.8), EPS)
    }

    @Test
    fun staticJitterIsThePopulationStandardDeviationInTheWindow() {
        val output = signal(0L to 9.0, 10L to 0.4, 20L to 0.6, 30L to 0.4, 40L to 0.6)

        assertEquals(0.1, assertNotNull(SmoothingMetrics.staticJitter(output, 10L, 40L)), EPS)
        assertNull(SmoothingMetrics.staticJitter(output, 41L, 50L))
    }

    @Test
    fun settlingCountsFromTheStepToTheFirstSampleThatStaysInTheBand() {
        val output = signal(0L to 0.0, 30L to 0.7, 60L to 0.85, 90L to 0.79, 120L to 0.8)

        assertEquals(60.0, assertNotNull(SmoothingMetrics.settlingTimeMs(output, 30L, 0.8, 0.02)), EPS)
        assertEquals(0.0, assertNotNull(SmoothingMetrics.settlingTimeMs(output, 30L, 0.8, 0.2)), EPS)
        assertNull(SmoothingMetrics.settlingTimeMs(signal(0L to 0.0, 30L to 0.5), 0L, 0.8, 0.02))
    }

    @Test
    fun recoveryAfterDropoutStartsAtReacquisition() {
        val output = signal(0L to 0.2, 600L to 0.4, 633L to 0.69, 666L to 0.7)

        assertEquals(33.0, assertNotNull(SmoothingMetrics.recoveryAfterDropoutMs(output, 600L, 0.7, 0.025)), EPS)
    }

    @Test
    fun falseOutlierPeakIsTheFractionOfTheOutlierPassedThrough() {
        val output = signal(0L to 0.05, 30L to 0.5, 60L to 0.2)

        assertEquals(0.5, assertNotNull(SmoothingMetrics.falseOutlierPeak(output, 0L, 60L, 0.05, 0.95)), EPS)
    }

    @Test
    fun amplitudeRatioComparesPeakToPeakRanges() {
        val truth = signal(0L to 0.1, 30L to 0.7, 60L to 0.1)
        val output = signal(0L to 0.25, 30L to 0.55, 60L to 0.25)

        assertEquals(0.5, assertNotNull(SmoothingMetrics.amplitudeRatio(truth, output, 0L, 60L)), EPS)
        assertEquals(1.0, assertNotNull(SmoothingMetrics.amplitudeRatio(truth, truth, 0L, 60L)), EPS)
    }

    private companion object {
        const val EPS = 1e-9
    }
}
