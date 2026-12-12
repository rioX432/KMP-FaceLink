package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.ArmTrackingData
import io.github.kmpfacelink.model.BodyTrackingData
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HandTrackingData
import io.github.kmpfacelink.model.HolisticTrackingData
import io.github.kmpfacelink.model.ThermalState
import io.github.kmpfacelink.model.TrackingModality
import io.github.kmpfacelink.util.PlatformLock
import io.github.kmpfacelink.util.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlin.time.TimeSource

/** One sub-tracker emission, tagged with its modality. */
internal sealed interface ModalityObservation {
    val modality: TrackingModality

    /** The sub-tracker's own public timestamp; its meaning is given by [TrackingTimestampSemantics]. */
    val timestampMs: Long

    data class Face(val data: FaceTrackingData) : ModalityObservation {
        override val modality: TrackingModality get() = TrackingModality.FACE
        override val timestampMs: Long get() = data.timestampMs
    }

    data class Hand(val data: HandTrackingData) : ModalityObservation {
        override val modality: TrackingModality get() = TrackingModality.HAND
        override val timestampMs: Long get() = data.timestampMs
    }

    data class Body(val data: BodyTrackingData) : ModalityObservation {
        override val modality: TrackingModality get() = TrackingModality.BODY
        override val timestampMs: Long get() = data.timestampMs
    }
}

/**
 * Platform-independent core of both `CompositeHolisticTracker`s (#987).
 *
 * Every sub-tracker emission produces an aggregate as soon as its own modality is active, so a healthy face keeps
 * emitting while a hand or body tracker failed, is disabled, has not emitted yet or stopped emitting. Only data of
 * currently active modalities is included; a missing modality is null, never zero-filled or held from a stalled source.
 * `activeModalities` reports the actual active set. Camera ownership stays in the platform composites.
 *
 * Other modalities are attached through the bounded [HolisticTemporalJoin] (#988) rather than as "latest values", and
 * body/hand pairs that are not comparable or too far apart are not fused into one arm (see [lastArmPairOutcome]).
 * The aggregate `timestampMs` is the latest timestamp among the included modalities; each modality keeps its own.
 *
 * @param semantics what each modality's `timestampMs` measures; modalities without an entry join by arrival time only
 * @param nowNanos the composite's monotonic clock, read when an emission or lifecycle event arrives
 */
internal class HolisticAssembler(
    configured: Set<TrackingModality>,
    private val armFusion: ArmFusionProcessor?,
    semantics: Map<TrackingModality, TrackingTimestampSemantics> = emptyMap(),
    private val nowNanos: () -> Long = monotonicNanoClock(),
    private val policy: ModalityAvailabilityPolicy = ModalityAvailabilityPolicy(),
    joinPolicy: TemporalJoinPolicy = TemporalJoinPolicy(),
) {
    private val lock = PlatformLock()
    private var availability = ModalityAvailability.initial(configured)
    private val join = HolisticTemporalJoin<ModalityObservation>(semantics, joinPolicy)
    private var sessionGeneration: ULong = 0u
    private var lastFrame: JoinedFrame<ModalityObservation>? = null
    private var lastArmPair: ArmPairOutcome? = null

    fun availability(): ModalityAvailability = lock.withLock { availability }

    /** The join result behind the most recent aggregate (diagnostics and tests). */
    fun lastJoinedFrame(): JoinedFrame<ModalityObservation>? = lock.withLock { lastFrame }

    /** Whether the most recent aggregate fused, or why it refused to fuse, its body and hand observations. */
    fun lastArmPairOutcome(): ArmPairOutcome? = lock.withLock { lastArmPair }

    /** Join buffer statistics (diagnostics and tests). */
    fun joinStats(): Pair<Long, Map<TrackingModality, Int>> = lock.withLock {
        join.droppedCount() to TrackingModality.entries.associateWith { join.bufferedCount(it) }
    }

    /** Starts a session: configured modalities become starting and every value from an earlier session is dropped. */
    fun onSessionStarted() = lock.withLock {
        reduce(ModalityEvent.SessionStarted(nowNanos()))
        sessionGeneration += 1u
        clearValuesLocked()
    }

    /** Records that [modality]'s tracker failed to start; it stays failed until the next session. */
    fun onStartFailed(modality: TrackingModality, reason: String) = lock.withLock {
        reduce(ModalityEvent.StartFailed(modality, reason))
    }

    /** Ends the session; later emissions are ignored until [onSessionStarted]. */
    fun onSessionStopped() = lock.withLock {
        reduce(ModalityEvent.SessionStopped)
        clearValuesLocked()
    }

    /** Accepts one emission and returns the aggregate to emit, or null when this emission must not be emitted. */
    fun accept(observation: ModalityObservation): HolisticTrackingData? = lock.withLock {
        val arrival = nowNanos()
        reduce(ModalityEvent.Observed(observation.modality, arrival))
        val active = availability.activeModalities
        if (observation.modality !in active) return@withLock null
        val joinObservation = JoinObservation(
            modality = observation.modality,
            value = observation,
            timestampMs = observation.timestampMs,
            arrivalNanos = arrival,
            sessionGeneration = sessionGeneration,
        )
        val frame = join.offer(joinObservation, active) ?: return@withLock null
        lastFrame = frame
        buildAggregateLocked(frame, active)
    }

    private fun buildAggregateLocked(
        frame: JoinedFrame<ModalityObservation>,
        active: Set<TrackingModality>,
    ): HolisticTrackingData {
        val faceObservation = frame.observationOf(TrackingModality.FACE)
        val handObservation = frame.observationOf(TrackingModality.HAND)
        val bodyObservation = frame.observationOf(TrackingModality.BODY)
        val face = (faceObservation?.value as? ModalityObservation.Face)?.data
        val hand = (handObservation?.value as? ModalityObservation.Hand)?.data
        val body = (bodyObservation?.value as? ModalityObservation.Body)?.data
        val included = listOfNotNull(faceObservation, handObservation, bodyObservation)
        return HolisticTrackingData(
            face = face,
            hand = hand,
            body = body,
            arm = fuseArmsLocked(frame, bodyObservation, handObservation, body, hand),
            timestampMs = included.maxOf { it.timestampMs },
            activeModalities = active,
            thermalState = mostSevereThermalState(face?.thermalState, hand?.thermalState, body?.thermalState),
        )
    }

    /**
     * Fuses only a comparable body/hand pair. When the pair is refused, the fresher source (the driver, else the later
     * arrival, else body) is fused alone, so an old observation never refines a new one.
     */
    private fun fuseArmsLocked(
        frame: JoinedFrame<ModalityObservation>,
        bodyObservation: JoinObservation<ModalityObservation>?,
        handObservation: JoinObservation<ModalityObservation>?,
        body: BodyTrackingData?,
        hand: HandTrackingData?,
    ): ArmTrackingData? {
        val fusion = armFusion ?: return null
        val outcome = join.armPairOutcome(bodyObservation, handObservation)
        lastArmPair = outcome
        if (outcome == ArmPairOutcome.PAIRED || outcome == ArmPairOutcome.SINGLE_SOURCE) {
            return fusion.process(body, hand)
        }
        val handArrival = handObservation?.arrivalNanos ?: Long.MIN_VALUE
        val bodyArrival = bodyObservation?.arrivalNanos ?: Long.MIN_VALUE
        val keepHand = when (frame.driver.modality) {
            TrackingModality.HAND -> true
            TrackingModality.BODY -> false
            TrackingModality.FACE -> handArrival > bodyArrival
        }
        return if (keepHand) fusion.process(null, hand) else fusion.process(body, null)
    }

    private fun reduce(event: ModalityEvent) {
        availability = reduceModalityAvailability(availability, event, policy)
    }

    private fun clearValuesLocked() {
        join.startSession(sessionGeneration)
        lastFrame = null
        lastArmPair = null
        armFusion?.reset()
    }
}

/** Merges the sub-tracker flows (null for an absent tracker) into aggregates produced by [HolisticAssembler.accept]. */
internal fun HolisticAssembler.assemble(
    face: Flow<FaceTrackingData>?,
    hand: Flow<HandTrackingData>?,
    body: Flow<BodyTrackingData>?,
): Flow<HolisticTrackingData> = listOfNotNull(
    face?.map { ModalityObservation.Face(it) },
    hand?.map { ModalityObservation.Hand(it) },
    body?.map { ModalityObservation.Body(it) },
).merge().mapNotNull { accept(it) }

/** The most severe of the given thermal states, or [ThermalState.NOMINAL] when none is known. */
internal fun mostSevereThermalState(vararg states: ThermalState?): ThermalState =
    states.filterNotNull().maxByOrNull { it.ordinal } ?: ThermalState.NOMINAL

/** A monotonic nanosecond clock starting at zero when created; one clock domain for every arrival it timestamps. */
internal fun monotonicNanoClock(): () -> Long {
    val origin = TimeSource.Monotonic.markNow()
    return { origin.elapsedNow().inWholeNanoseconds }
}
