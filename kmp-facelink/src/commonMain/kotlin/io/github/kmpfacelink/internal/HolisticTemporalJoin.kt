package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.TrackingModality
import kotlin.math.abs

/**
 * Bounded temporal join for holistic tracking (#988), following `docs/timing-contract.md`.
 *
 * Each arriving observation is the *driver* of one joined frame; the join never waits for other modalities. For every
 * other active modality it picks, from a small per-modality buffer, the observation closest to the driver:
 * - [JoinBasis.OBSERVATION_TIME] when both values are on the same clock with a non-mixed role (see
 *   [TrackingTimestampSemantics.isJoinableWith]); the match must lie within [TemporalJoinPolicy.maxSkewNanos].
 * - [JoinBasis.ARRIVAL_TIME] otherwise, using the composite's own arrival clock, because subtracting unrelated
 *   platform clocks is not allowed. This measures receipt skew, not observation skew.
 * In both cases the candidate must have arrived within [TemporalJoinPolicy.maxArrivalAgeNanos] of the driver, so a
 * long gap never revives an old value. Values are passed through unchanged, with their own timestamps; nothing is
 * interpolated or relabelled as fresh.
 *
 * Not thread-safe: the owner ([HolisticAssembler]) serializes calls.
 */
internal class HolisticTemporalJoin<T>(
    private val semantics: Map<TrackingModality, TrackingTimestampSemantics>,
    private val policy: TemporalJoinPolicy = TemporalJoinPolicy(),
) {
    private val buffers = TrackingModality.entries.associateWith { ArrayDeque<JoinObservation<T>>() }
    private var sessionGeneration: ULong = 0u
    private var nextSequence: Long = 0
    private var dropped: Long = 0

    /** Starts a new session: buffers are cleared and observations of earlier generations are refused. */
    fun startSession(generation: ULong) {
        sessionGeneration = generation
        buffers.values.forEach { it.clear() }
    }

    /** Number of observations evicted because a modality's buffer was full (queue pressure). */
    fun droppedCount(): Long = dropped

    /** Buffered observations per modality; never above [TemporalJoinPolicy.bufferCapacity]. */
    fun bufferedCount(modality: TrackingModality): Int = buffers.getValue(modality).size

    /**
     * Buffers [observation] and returns the frame it drives, or null when it belongs to another session or duplicates
     * an already buffered observation (same modality and timestamp). [active] limits which other modalities join.
     */
    fun offer(observation: JoinObservation<T>, active: Set<TrackingModality>): JoinedFrame<T>? {
        if (observation.sessionGeneration != sessionGeneration) return null
        val buffer = buffers.getValue(observation.modality)
        if (buffer.any { it.timestampMs == observation.timestampMs }) return null
        if (buffer.size >= policy.bufferCapacity) {
            buffer.removeFirst()
            dropped++
        }
        buffer.addLast(observation)
        val matches = TrackingModality.entries.associateWith { modality ->
            when {
                modality == observation.modality -> JoinMatch.Driver(observation)
                modality !in active -> JoinMatch.Excluded(JoinExclusion.INACTIVE)
                else -> match(observation, buffers.getValue(modality))
            }
        }
        nextSequence++
        return JoinedFrame(sequence = nextSequence, driver = observation, matches = matches)
    }

    /**
     * Decides whether [body] and [hand] may be fused into one arm estimate: both must be on a joinable clock and within
     * [TemporalJoinPolicy.maxSkewNanos] of each other. Arrival time is not accepted here, because pairing frames whose
     * observation times cannot be compared is exactly what fusion must not do.
     */
    fun armPairOutcome(body: JoinObservation<T>?, hand: JoinObservation<T>?): ArmPairOutcome {
        if (body == null || hand == null) return ArmPairOutcome.SINGLE_SOURCE
        val skew = observationSkewNanos(body, hand) ?: return ArmPairOutcome.EXCLUDED_CLOCK_INCOMPATIBLE
        return if (abs(skew) <= policy.maxSkewNanos) ArmPairOutcome.PAIRED else ArmPairOutcome.EXCLUDED_SKEW
    }

    private fun match(driver: JoinObservation<T>, buffer: ArrayDeque<JoinObservation<T>>): JoinMatch<T> {
        if (buffer.isEmpty()) return JoinMatch.Excluded(JoinExclusion.MISSING)
        val fresh = buffer.filter { abs(driver.arrivalNanos - it.arrivalNanos) <= policy.maxArrivalAgeNanos }
        if (fresh.isEmpty()) return JoinMatch.Excluded(JoinExclusion.STALE)
        val joinable = observationSkewNanos(driver, fresh.first()) != null
        val (basis, limit) = if (joinable) {
            JoinBasis.OBSERVATION_TIME to policy.maxSkewNanos
        } else {
            JoinBasis.ARRIVAL_TIME to policy.maxArrivalAgeNanos
        }
        val best = fresh
            .map { candidate -> candidate to skewFor(basis, driver, candidate) }
            .filter { (_, skew) -> abs(skew) <= limit }
            // Closest first; ties go to the earlier observation so the choice does not depend on arrival order.
            .minWithOrNull(compareBy<Pair<JoinObservation<T>, Long>>({ abs(it.second) }, { it.first.timestampMs }))
            ?: return JoinMatch.Excluded(JoinExclusion.SKEW_EXCEEDED)
        return JoinMatch.Matched(best.first, basis, best.second)
    }

    private fun skewFor(basis: JoinBasis, driver: JoinObservation<T>, candidate: JoinObservation<T>): Long =
        when (basis) {
            JoinBasis.OBSERVATION_TIME -> observationSkewNanos(candidate, driver) ?: Long.MAX_VALUE
            JoinBasis.ARRIVAL_TIME -> candidate.arrivalNanos - driver.arrivalNanos
        }

    /** Observation-time difference `a - b`, or null when the two modalities' clocks may not be compared. */
    private fun observationSkewNanos(a: JoinObservation<T>, b: JoinObservation<T>): Long? {
        val semanticsA = semantics[a.modality] ?: return null
        val semanticsB = semantics[b.modality] ?: return null
        if (!semanticsA.isJoinableWith(semanticsB)) return null
        return semanticsA.instantOfMillis(a.timestampMs).nanosSince(semanticsB.instantOfMillis(b.timestampMs))
    }
}

/**
 * Join limits. Defaults are documented policy choices, not measured accuracy thresholds (see `docs/timing-contract.md`):
 * - [maxSkewNanos] 50 ms: about 1.5 frame intervals at 30 fps. Android modalities of one shared frame carry identical
 *   timestamps (skew 0); a modality that skipped a frame is still matched to its neighbour, two skipped frames are not.
 * - [maxArrivalAgeNanos] 150 ms: bounds how long a value may be reused for other drivers and how far apart arrivals on
 *   unrelated clocks may be.
 * - [bufferCapacity] 4 observations per modality: enough for one frame of reordering at the rates above.
 */
internal data class TemporalJoinPolicy(
    val maxSkewNanos: Long = DEFAULT_MAX_SKEW_NANOS,
    val maxArrivalAgeNanos: Long = DEFAULT_MAX_ARRIVAL_AGE_NANOS,
    val bufferCapacity: Int = DEFAULT_BUFFER_CAPACITY,
) {
    init {
        require(maxSkewNanos >= 0) { "maxSkewNanos must not be negative" }
        require(maxArrivalAgeNanos >= 0) { "maxArrivalAgeNanos must not be negative" }
        require(bufferCapacity > 0) { "bufferCapacity must be positive" }
    }

    companion object {
        const val DEFAULT_MAX_SKEW_NANOS: Long = 50_000_000L
        const val DEFAULT_MAX_ARRIVAL_AGE_NANOS: Long = 150_000_000L
        const val DEFAULT_BUFFER_CAPACITY: Int = 4
    }
}

/** One modality value with its own timestamp, the composite arrival time and the session that produced it. */
internal data class JoinObservation<T>(
    val modality: TrackingModality,
    val value: T,
    val timestampMs: Long,
    val arrivalNanos: Long,
    val sessionGeneration: ULong,
)

/** Which clock a match was measured on. */
internal enum class JoinBasis {
    OBSERVATION_TIME,
    ARRIVAL_TIME,
}

/** Why a modality is absent from a joined frame. */
internal enum class JoinExclusion {
    /** The modality is not active (disabled, starting, stalled or failed). */
    INACTIVE,

    /** Nothing has been received from the modality in this session. */
    MISSING,

    /** Every buffered value arrived longer ago than the maximum arrival age. */
    STALE,

    /** Recent values exist, but none lies within the allowed skew of the driver. */
    SKEW_EXCEEDED,
}

/** The outcome for one modality in a [JoinedFrame]. */
internal sealed interface JoinMatch<out T> {
    data class Driver<T>(val observation: JoinObservation<T>) : JoinMatch<T>
    data class Matched<T>(val observation: JoinObservation<T>, val basis: JoinBasis, val skewNanos: Long) : JoinMatch<T>
    data class Excluded(val reason: JoinExclusion) : JoinMatch<Nothing>
}

/** Whether a body and a hand observation may be fused into one arm estimate. */
internal enum class ArmPairOutcome {
    /** Both present, comparable and within the allowed skew. */
    PAIRED,

    /** Fewer than two sources are present; single-source arm estimation applies. */
    SINGLE_SOURCE,

    /** Both present but their observation times are on clocks that cannot be compared. */
    EXCLUDED_CLOCK_INCOMPATIBLE,

    /** Both present but further apart than the allowed skew. */
    EXCLUDED_SKEW,
}

/** One join result. [sequence] increases strictly within a join instance, whatever the timestamps do. */
internal data class JoinedFrame<T>(
    val sequence: Long,
    val driver: JoinObservation<T>,
    val matches: Map<TrackingModality, JoinMatch<T>>,
) {
    /** The observation included for [modality], or null when it was excluded. */
    fun observationOf(modality: TrackingModality): JoinObservation<T>? = when (val match = matches[modality]) {
        is JoinMatch.Driver -> match.observation
        is JoinMatch.Matched -> match.observation
        is JoinMatch.Excluded, null -> null
    }
}
