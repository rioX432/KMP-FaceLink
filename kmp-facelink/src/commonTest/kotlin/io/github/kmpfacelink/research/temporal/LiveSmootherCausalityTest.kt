package io.github.kmpfacelink.research.temporal

import io.github.kmpfacelink.model.BlendShape
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Causality invariant for every live face smoother (#1004): the output at frame `k` may depend only
 * on frames `0..k`. Changing any later value or timestamp must leave the already-emitted prefix
 * bit-identical. A filter that peeked ahead, or an offline smoother presented as real time, fails.
 */
class LiveSmootherCausalityTest {

    private val candidates = LiveSmootherCandidates.sweeps() + LiveSmootherCandidates.predictive()

    @Test
    fun everyFamilyIsCovered() {
        val families = candidates.map { it.family }.toSet()

        assertEquals(
            setOf(
                LiveSmootherCandidates.NONE,
                LiveSmootherCandidates.EMA,
                LiveSmootherCandidates.ONE_EURO,
                LiveSmootherCandidates.CATEGORY_AWARE,
                LiveSmootherCandidates.KALMAN,
                LiveSmootherCandidates.NEURO,
                LiveSmootherCandidates.TIMESTAMP_ONE_EURO,
            ),
            families,
        )
        assertEquals(families, LiveSmootherCandidates.defaults().map { it.family }.toSet())
    }

    @Test
    fun perturbingFutureValuesLeavesThePrefixUnchanged() {
        val input = noisyInput()
        for (candidate in candidates) {
            for (split in SPLITS) {
                val perturbed = input.mapValues { index, value -> if (index >= split) 1.0 - value else value }

                val base = run(candidate, input)
                val changed = run(candidate, perturbed)

                assertPrefixEqual(candidate, split, base, changed)
            }
        }
    }

    @Test
    fun perturbingFutureTimestampsLeavesThePrefixUnchanged() {
        val input = noisyInput()
        for (candidate in candidates) {
            for (split in SPLITS) {
                val shifted = LongArray(input.size) { index ->
                    input.timestampsMs[index] + if (index >= split) FUTURE_SHIFT_MS else 0L
                }
                val perturbed = TimedSignal(shifted, input.values)

                val base = run(candidate, input)
                val changed = run(candidate, perturbed)

                assertPrefixEqual(candidate, split, base, changed)
            }
        }
    }

    @Test
    fun aFreshLaneIsDeterministic() {
        val input = noisyInput()
        for (candidate in candidates) {
            val first = run(candidate, input)
            val second = run(candidate, input)

            assertTrue(first.contentEquals(second), "${candidate.family} ${candidate.setting} is not deterministic")
        }
    }

    private fun run(candidate: LiveSmootherCandidate, input: TimedSignal): DoubleArray {
        val lane = candidate.create(CHANNEL)
        return DoubleArray(input.size) { lane.step(input.values[it], input.timestampsMs[it]) }
    }

    private fun assertPrefixEqual(
        candidate: LiveSmootherCandidate,
        split: Int,
        base: DoubleArray,
        changed: DoubleArray,
    ) {
        for (index in 0 until split) {
            assertEquals(
                base[index],
                changed[index],
                "${candidate.family} ${candidate.setting}: frame $index changed when frames >= $split did",
            )
        }
    }

    private fun noisyInput(): TimedSignal {
        val timestamps = SyntheticTemporalSignals.irregularTimestamps(FRAMES, PERIOD_MS, JITTER_MS, SEED)
        val blink = SyntheticTemporalSignals.blinkPeak(timestamps, BLINK_START_MS, BLINK_DURATION_MS, LOW, HIGH)
        return SyntheticTemporalSignals.withNoise(blink, NOISE, SEED)
    }

    private companion object {
        val CHANNEL = BlendShape.EYE_BLINK_LEFT
        val SPLITS = listOf(1, 2, 9, 10, 20, 39)
        const val FRAMES = 40
        const val PERIOD_MS = 33L
        const val JITTER_MS = 12L
        const val SEED = 1004
        const val BLINK_START_MS = 400L
        const val BLINK_DURATION_MS = 133L
        const val LOW = 0.05
        const val HIGH = 0.95
        const val NOISE = 0.03
        const val FUTURE_SHIFT_MS = 17L
    }
}
