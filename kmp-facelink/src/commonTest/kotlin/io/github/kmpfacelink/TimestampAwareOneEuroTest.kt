package io.github.kmpfacelink

import io.github.kmpfacelink.experimental.TimestampAwareOneEuro
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.SmoothingConfig
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TimestampAwareOneEuroTest {

    // minCutoff 1 Hz, beta 0, derivative cutoff 1 Hz for every category => fixed low-pass.
    private val fixed = SmoothingConfig.OneEuro(minCutoff = 1f, beta = 0f, dCutoff = 1f)
    private val config = SmoothingConfig.CategoryAware(
        mouthConfig = fixed,
        eyeConfig = fixed,
        browConfig = fixed,
        cheekConfig = fixed,
        jawConfig = fixed,
        otherConfig = fixed,
    )

    private fun filter(resetGapMs: Long = 300L) = TimestampAwareOneEuro(config, resetGapMs)

    private fun assertNear(expected: Double, actual: Float, tolerance: Double = 1e-6) {
        assertTrue(abs(expected - actual) <= tolerance, "expected $expected but was $actual")
    }

    private val left = BlendShape.EYE_BLINK_LEFT
    private val right = BlendShape.EYE_BLINK_RIGHT

    /** F02: independent fixed low-pass values (alpha = r / (1 + r), r = 2*pi*dt). */
    @Test
    fun scalarOracleMatchesIndependentLowPass() {
        val f = filter()
        assertNear(0.0, f.smooth(mapOf(left to 0f), 0L).getValue(left))
        assertNear(0.385869545095038, f.smooth(mapOf(left to 1f), 100L).getValue(left))
        assertNear(0.727855903193318, f.smooth(mapOf(left to 1f), 300L).getValue(left))
    }

    /** F03: a channel missing between valid frames re-seeds; the other keeps its state. */
    @Test
    fun missingChannelReseedsAndOtherChannelContinues() {
        val f = filter()
        f.smooth(mapOf(left to .8f, right to .1f), 0L)
        val mid = f.smooth(mapOf(right to .2f), 33L)
        assertFalse(left in mid, "missing channel must stay absent")
        val last = f.smooth(mapOf(left to .3f, right to .3f), 66L)
        assertNear(0.3, last.getValue(left), 1e-6)

        // Continuous right channel must equal a filter that never saw the left channel.
        val solo = filter()
        solo.smooth(mapOf(right to .1f), 0L)
        solo.smooth(mapOf(right to .2f), 33L)
        val expected = solo.smooth(mapOf(right to .3f), 66L).getValue(right)
        assertEquals(expected, last.getValue(right))
        assertTrue(abs(last.getValue(right) - .3f) > 1e-3f, "right channel must still be filtered")
    }

    /** F04: a gap equal to resetGapMs filters; a gap above it re-seeds with derivative 0. */
    @Test
    fun resetGapBoundary() {
        val f250 = filter(resetGapMs = 250L)
        f250.smooth(mapOf(left to 0f), 0L)
        val equal = f250.smooth(mapOf(left to 1f), 250L).getValue(left)
        assertTrue(equal < 1f && equal > 0f, "equality must filter normally, was $equal")

        val f251 = filter(resetGapMs = 250L)
        f251.smooth(mapOf(left to 0f), 0L)
        assertEquals(1f, f251.smooth(mapOf(left to 1f), 251L).getValue(left))
        // Derivative was zeroed: the next step matches a freshly seeded filter.
        val fresh = filter(resetGapMs = 250L)
        fresh.smooth(mapOf(left to 1f), 251L)
        assertEquals(
            fresh.smooth(mapOf(left to 0f), 351L).getValue(left),
            f251.smooth(mapOf(left to 0f), 351L).getValue(left),
        )
    }

    @Test
    fun resetClearsAllChannels() {
        val f = filter()
        f.smooth(mapOf(left to 0f, right to 0f), 0L)
        f.reset()
        val out = f.smooth(mapOf(left to 1f, right to 1f), 10L)
        assertEquals(1f, out.getValue(left))
        assertEquals(1f, out.getValue(right))
    }

    @Test
    fun resultIsFreshMapEachCall() {
        val f = filter()
        val first = f.smooth(mapOf(left to .5f), 0L)
        f.smooth(mapOf(left to .9f), 33L)
        assertEquals(.5f, first.getValue(left))
    }

    /** F06 (synthetic): the filter follows real timestamps, so irregular spacing differs from uniform. */
    @Test
    fun usesActualTimestampsNotFrameIndex() {
        val uniform = filter()
        val irregular = filter()
        uniform.smooth(mapOf(left to 0f), 0L)
        irregular.smooth(mapOf(left to 0f), 0L)
        val a = uniform.smooth(mapOf(left to 1f), 100L).getValue(left)
        val b = irregular.smooth(mapOf(left to 1f), 40L).getValue(left)
        assertTrue(b < a, "shorter real interval must smooth more: $b vs $a")
    }
}
