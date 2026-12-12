package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.TrackingModality
import io.github.kmpfacelink.model.TrackingModality.BODY
import io.github.kmpfacelink.model.TrackingModality.FACE
import io.github.kmpfacelink.model.TrackingModality.HAND
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic-stream tests for the bounded holistic temporal join (#988). Times are virtual. */
class HolisticTemporalJoinTest {

    private val all = setOf(FACE, HAND, BODY)
    private val policy = TemporalJoinPolicy(
        maxSkewNanos = 50 * MS,
        maxArrivalAgeNanos = 150 * MS,
        bufferCapacity = 4,
    )

    private fun androidJoin() = HolisticTemporalJoin<String>(TrackingTimestampSemantics.ANDROID_HOLISTIC, policy)
        .also { it.startSession(1u) }

    private fun iosJoin() = HolisticTemporalJoin<String>(TrackingTimestampSemantics.IOS_HOLISTIC, policy)
        .also { it.startSession(1u) }

    private fun obs(modality: TrackingModality, ts: Long, arrivalMs: Long = ts, generation: ULong = 1u) =
        JoinObservation(modality, "$modality@$ts", ts, arrivalMs * MS, generation)

    @Test
    fun sameFrameTimestampsJoinWithZeroSkew() {
        val join = androidJoin()
        join.offer(obs(BODY, 100), all)
        join.offer(obs(HAND, 100), all)

        val frame = assertNotNull(join.offer(obs(FACE, 100, arrivalMs = 110), all))

        val body = assertIs<JoinMatch.Matched<String>>(frame.matches[BODY])
        assertEquals(JoinBasis.OBSERVATION_TIME, body.basis)
        assertEquals(0L, body.skewNanos)
        assertEquals("HAND@100", frame.observationOf(HAND)?.value)
    }

    @Test
    fun differentRatesMatchTheNearestObservationWithinSkew() {
        val join = androidJoin()
        // Body at ~10 fps, face at ~30 fps.
        join.offer(obs(BODY, 0), all)
        join.offer(obs(BODY, 100), all)

        val near = assertNotNull(join.offer(obs(FACE, 66), all))
        val far = assertNotNull(join.offer(obs(FACE, 33, arrivalMs = 70), all))

        assertEquals("BODY@100", near.observationOf(BODY)?.value)
        assertEquals("BODY@0", far.observationOf(BODY)?.value)
    }

    @Test
    fun observationBeyondMaxSkewIsExcludedWithAReason() {
        val join = androidJoin()
        join.offer(obs(BODY, 0), all)

        val frame = assertNotNull(join.offer(obs(FACE, 51), all))

        assertEquals(JoinMatch.Excluded(JoinExclusion.SKEW_EXCEEDED), frame.matches[BODY])
        assertNull(frame.observationOf(BODY))
    }

    @Test
    fun outOfOrderArrivalStillMatchesByObservationTime() {
        val join = androidJoin()
        // Body for frame 133 arrives before body for frame 100.
        join.offer(obs(BODY, 133, arrivalMs = 140), all)
        join.offer(obs(BODY, 100, arrivalMs = 150), all)

        val frame = assertNotNull(join.offer(obs(FACE, 100, arrivalMs = 155), all))

        assertEquals("BODY@100", frame.observationOf(BODY)?.value)
    }

    @Test
    fun delayedOrMissingModalityNeverBlocksTheDriver() {
        val join = androidJoin()

        val frame = assertNotNull(join.offer(obs(FACE, 100), all))

        assertEquals(JoinMatch.Driver(obs(FACE, 100)), frame.matches[FACE])
        assertEquals(JoinMatch.Excluded(JoinExclusion.MISSING), frame.matches[HAND])
        assertEquals(JoinMatch.Excluded(JoinExclusion.MISSING), frame.matches[BODY])
    }

    @Test
    fun inactiveModalityIsNeverJoined() {
        val join = androidJoin()
        join.offer(obs(HAND, 100), all)

        val frame = assertNotNull(join.offer(obs(FACE, 100), setOf(FACE)))

        assertEquals(JoinMatch.Excluded(JoinExclusion.INACTIVE), frame.matches[HAND])
    }

    @Test
    fun longGapMakesBufferedValuesStaleEvenWithMatchingTimestamps() {
        val join = androidJoin()
        join.offer(obs(BODY, 100, arrivalMs = 100), all)

        // Same observation timestamp, but the face result arrives 400 ms later: do not reuse the old body value.
        val frame = assertNotNull(join.offer(obs(FACE, 100, arrivalMs = 500), all))

        assertEquals(JoinMatch.Excluded(JoinExclusion.STALE), frame.matches[BODY])
    }

    @Test
    fun incompatibleClocksJoinByArrivalTimeOnly() {
        val join = iosJoin()
        // Vision wall-clock epoch milliseconds versus an ARKit uptime value: subtracting them would be meaningless.
        join.offer(obs(HAND, 1_765_000_000_000, arrivalMs = 1_000), all)

        val frame = assertNotNull(join.offer(obs(FACE, 5_000, arrivalMs = 1_040), all))

        val hand = assertIs<JoinMatch.Matched<String>>(frame.matches[HAND])
        assertEquals(JoinBasis.ARRIVAL_TIME, hand.basis)
        assertEquals(-40 * MS, hand.skewNanos)
    }

    @Test
    fun incompatibleClockArrivalsBeyondTheArrivalAgeAreStale() {
        val join = iosJoin()
        join.offer(obs(HAND, 1_765_000_000_000, arrivalMs = 1_000), all)

        val frame = assertNotNull(join.offer(obs(FACE, 5_000, arrivalMs = 1_151), all))

        assertEquals(JoinMatch.Excluded(JoinExclusion.STALE), frame.matches[HAND])
    }

    @Test
    fun equalTimestampDuplicateIsDroppedAndKeepsTheFirst() {
        val join = androidJoin()
        join.offer(obs(BODY, 100), all)

        val duplicate = join.offer(JoinObservation(BODY, "replay", 100, 101 * MS, 1u), all)

        assertNull(duplicate)
        assertEquals(1, join.bufferedCount(BODY))
    }

    @Test
    fun restartRefusesPreviousSessionObservationsAndClearsBuffers() {
        val join = androidJoin()
        join.offer(obs(BODY, 100), all)

        join.startSession(2u)
        val late = join.offer(obs(HAND, 100, generation = 1u), all)
        val fresh = assertNotNull(join.offer(obs(FACE, 100, generation = 2u), all))

        assertNull(late)
        assertEquals(JoinMatch.Excluded(JoinExclusion.MISSING), fresh.matches[BODY])
    }

    @Test
    fun queuePressureKeepsEachBufferBoundedAndCountsDrops() {
        val join = androidJoin()

        repeat(1_000) { i -> join.offer(obs(HAND, i.toLong()), all) }

        assertEquals(4, join.bufferedCount(HAND))
        assertEquals(996L, join.droppedCount())
    }

    @Test
    fun aggregateSequenceIncreasesStrictlyEvenWhenTimestampsGoBackwards() {
        val join = androidJoin()

        val sequences = listOf(obs(FACE, 200), obs(BODY, 100), obs(HAND, 150), obs(FACE, 233))
            .mapNotNull { join.offer(it, all)?.sequence }

        assertEquals(4, sequences.size)
        assertTrue(sequences.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun armPairWithinSkewIsFusedAndBeyondSkewIsExcluded() {
        val join = androidJoin()

        assertEquals(ArmPairOutcome.PAIRED, join.armPairOutcome(obs(BODY, 100), obs(HAND, 150)))
        assertEquals(ArmPairOutcome.EXCLUDED_SKEW, join.armPairOutcome(obs(BODY, 100), obs(HAND, 151)))
        assertEquals(ArmPairOutcome.SINGLE_SOURCE, join.armPairOutcome(obs(BODY, 100), null))
    }

    @Test
    fun armPairOnIncomparableClocksIsExcludedEvenWhenArrivalsCoincide() {
        val join = HolisticTemporalJoin<String>(
            semantics = mapOf(BODY to TrackingTimestampSemantics.ANDROID_MEDIAPIPE_SHARED_DELIVERY),
            policy = policy,
        )

        assertEquals(
            ArmPairOutcome.EXCLUDED_CLOCK_INCOMPATIBLE,
            join.armPairOutcome(obs(BODY, 100), obs(HAND, 100)),
        )
    }

    @Test
    fun matchesDoNotDependOnTheArrivalOrderOfBufferedObservations() {
        val buffered = listOf(obs(BODY, 70), obs(BODY, 130), obs(HAND, 100), obs(HAND, 90), obs(BODY, 100))
        val driver = obs(FACE, 100, arrivalMs = 140)

        val results = permutations(buffered).map { order ->
            val join = androidJoin()
            order.forEach { join.offer(it.copy(arrivalNanos = 120 * MS), all) }
            val frame = assertNotNull(join.offer(driver, all))
            frame.observationOf(BODY)?.value to frame.observationOf(HAND)?.value
        }.toSet()

        assertEquals(setOf("BODY@100" to "HAND@100"), results)
    }

    @Test
    fun tiedSkewPrefersTheEarlierObservationRegardlessOfOrder() {
        val tied = listOf(obs(BODY, 80), obs(BODY, 120))

        val picks = permutations(tied).map { order ->
            val join = androidJoin()
            order.forEach { join.offer(it, all) }
            join.offer(obs(FACE, 100, arrivalMs = 130), all)?.observationOf(BODY)?.value
        }.toSet()

        assertEquals(setOf<String?>("BODY@80"), picks)
    }

    private fun <E> permutations(items: List<E>): List<List<E>> =
        if (items.size <= 1) {
            listOf(items)
        } else {
            items.indices.flatMap { i ->
                permutations(items.filterIndexed { j, _ -> j != i }).map { listOf(items[i]) + it }
            }
        }

    private companion object {
        const val MS: Long = 1_000_000L
    }
}
