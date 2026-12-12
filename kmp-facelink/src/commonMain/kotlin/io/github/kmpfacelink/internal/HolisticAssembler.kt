package io.github.kmpfacelink.internal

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

    data class Face(val data: FaceTrackingData) : ModalityObservation {
        override val modality: TrackingModality get() = TrackingModality.FACE
    }

    data class Hand(val data: HandTrackingData) : ModalityObservation {
        override val modality: TrackingModality get() = TrackingModality.HAND
    }

    data class Body(val data: BodyTrackingData) : ModalityObservation {
        override val modality: TrackingModality get() = TrackingModality.BODY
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
 * @param nowNanos the composite's monotonic clock, read when an emission or lifecycle event arrives
 */
internal class HolisticAssembler(
    configured: Set<TrackingModality>,
    private val armFusion: ArmFusionProcessor?,
    private val nowNanos: () -> Long = monotonicNanoClock(),
    private val policy: ModalityAvailabilityPolicy = ModalityAvailabilityPolicy(),
) {
    private val lock = PlatformLock()
    private var availability = ModalityAvailability.initial(configured)
    private var face: FaceTrackingData? = null
    private var hand: HandTrackingData? = null
    private var body: BodyTrackingData? = null

    fun availability(): ModalityAvailability = lock.withLock { availability }

    /** Starts a session: configured modalities become starting and every value from an earlier session is dropped. */
    fun onSessionStarted() = lock.withLock {
        reduce(ModalityEvent.SessionStarted(nowNanos()))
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
        reduce(ModalityEvent.Observed(observation.modality, nowNanos()))
        val active = availability.activeModalities
        if (observation.modality !in active) return@withLock null
        when (observation) {
            is ModalityObservation.Face -> face = observation.data
            is ModalityObservation.Hand -> hand = observation.data
            is ModalityObservation.Body -> body = observation.data
        }
        if (TrackingModality.FACE !in active) face = null
        if (TrackingModality.HAND !in active) hand = null
        if (TrackingModality.BODY !in active) body = null
        buildLatestValueAggregate(face, hand, body, active)
    }

    private fun buildLatestValueAggregate(
        face: FaceTrackingData?,
        hand: HandTrackingData?,
        body: BodyTrackingData?,
        active: Set<TrackingModality>,
    ): HolisticTrackingData = HolisticTrackingData(
        face = face,
        hand = hand,
        body = body,
        arm = armFusion?.process(body, hand),
        timestampMs = maxOf(face?.timestampMs ?: 0L, hand?.timestampMs ?: 0L, body?.timestampMs ?: 0L),
        activeModalities = active,
        thermalState = mostSevereThermalState(face?.thermalState, hand?.thermalState, body?.thermalState),
    )

    private fun reduce(event: ModalityEvent) {
        availability = reduceModalityAvailability(availability, event, policy)
    }

    private fun clearValuesLocked() {
        face = null
        hand = null
        body = null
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
