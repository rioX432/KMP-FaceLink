@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.sample.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.calibration.PersonalFaceCalibration
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource
import io.github.kmpfacelink.experimental.ExperimentalFacePacket
import io.github.kmpfacelink.experimental.ExperimentalInputRejection
import io.github.kmpfacelink.experimental.ExperimentalPacketStatus
import io.github.kmpfacelink.experimental.ExperimentalPersonalBinding
import io.github.kmpfacelink.experimental.calibrationInputOrNull
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.CandidateSelectionRoute
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackingContextEpoch

/** Channels the sample can enroll. Each activation stage is selected explicitly. */
public enum class EnrollmentChannel(public val shape: BlendShape) {
    BLINK_LEFT(BlendShape.EYE_BLINK_LEFT),
    BLINK_RIGHT(BlendShape.EYE_BLINK_RIGHT),
    JAW_OPEN(BlendShape.JAW_OPEN),
}

public sealed interface EnrollmentState {
    public data object Idle : EnrollmentState
    public data object Neutral : EnrollmentState
    public data class Activation(val channel: EnrollmentChannel) : EnrollmentState
    public data object Ready : EnrollmentState
    public data object Insufficient : EnrollmentState
    public data object Applied : EnrollmentState
}

/** Why the last attempt ended without a usable profile, or why capture stopped. */
public enum class EnrollmentFailure {
    BUFFER_LIMIT,
    SOURCE_CHANGED,
    NEUTRAL_MISSING,
    NEUTRAL_TOO_SHORT,
    NO_ACTIVATION,
    EXPIRY_OVERFLOW,
    FIT_REJECTED,
    NO_USABLE_CHANNEL,
    APERTURE_UNSUPPORTED,
    EXPIRED,
}

public data class EnrollmentSnapshot(
    val state: EnrollmentState,
    val capturing: Boolean,
    val bufferedCount: Int,
    val takenChannels: Set<EnrollmentChannel>,
    val readyChannels: Set<EnrollmentChannel>,
    val insufficientChannels: Set<EnrollmentChannel>,
    val failure: EnrollmentFailure?,
    val profileActive: Boolean,
    val profileExpiresAtMs: Long?,
)

/** A fitted profile together with the ready-only REPLACE routes that use it. */
public class AppliedProfile internal constructor(
    public val binding: ExperimentalPersonalBinding,
    public val policy: CandidateSelectionPolicy,
    public val expiresAtMs: Long,
)

/**
 * Host-only temporary enrollment. Inputs come from the packet's candidate receipt, never from selected or
 * published values. Nothing is persisted, and every buffer is bounded by [MAX_BUFFERED_INPUTS]. Not thread-safe:
 * drive it from the same single-threaded scope as the packet collector.
 */
public class EnrollmentController(
    private val source: PersonalFaceCalibrationSource = PersonalFaceCalibrationSource.ESTIMATOR,
) {
    private var state: EnrollmentState = EnrollmentState.Idle
    private var capturing = false
    private var failure: EnrollmentFailure? = null
    private var attemptCount = 0

    private var attemptKey: SourceKey? = null
    private var attemptEpoch: TrackingContextEpoch? = null
    private var attemptRevision: ULong = 0u
    private var bufferedCount = 0
    private var lastAcceptedMs = -1L
    private var neutralDone = false
    private val neutral = ArrayList<CandidateObservationInput>()
    private val activation = LinkedHashMap<EnrollmentChannel, MutableList<CandidateObservationInput>>()
    private var currentTake: MutableList<CandidateObservationInput>? = null

    /** Channels with a non-empty take, frozen when the observations are released after a fit. */
    private var releasedTakenChannels: Set<EnrollmentChannel>? = null
    private var ready: Set<EnrollmentChannel> = emptySet()
    private var insufficient: Set<EnrollmentChannel> = emptySet()
    private var pending: PendingProfile? = null

    private var applied: AppliedState? = null

    public val appliedProfile: AppliedProfile? get() = applied?.profile

    public fun snapshot(): EnrollmentSnapshot = EnrollmentSnapshot(
        state = state,
        capturing = capturing,
        bufferedCount = bufferedCount,
        takenChannels = releasedTakenChannels ?: activation.filterValues { it.isNotEmpty() }.keys.toSet(),
        readyChannels = ready,
        insufficientChannels = insufficient,
        failure = failure,
        profileActive = applied != null,
        profileExpiresAtMs = applied?.profile?.expiresAtMs,
    )

    public fun beginNeutral() {
        resetAttempt()
        state = EnrollmentState.Neutral
        capturing = true
        currentTake = neutral
    }

    public fun finishNeutral() {
        if (state != EnrollmentState.Neutral || neutralDone) return
        capturing = false
        currentTake = null
        if (neutral.size < MIN_TAKE_SAMPLES) {
            failure = EnrollmentFailure.NEUTRAL_TOO_SHORT
            neutralDone = false
        } else {
            neutralDone = true
            failure = null
        }
    }

    public fun beginActivation(channel: EnrollmentChannel) {
        val inNeutralStage = state == EnrollmentState.Neutral
        val inActivationStage = state is EnrollmentState.Activation
        if ((!inNeutralStage && !inActivationStage) || capturing) return
        if (!neutralDone) {
            failure = EnrollmentFailure.NEUTRAL_MISSING
            return
        }
        // A repeated take for the same channel replaces the earlier one; its inputs leave the shared budget.
        activation.remove(channel)?.let { bufferedCount -= it.size }
        val take = ArrayList<CandidateObservationInput>()
        activation[channel] = take
        currentTake = take
        state = EnrollmentState.Activation(channel)
        capturing = true
        failure = null
    }

    public fun finishActivation() {
        if (state !is EnrollmentState.Activation || !capturing) return
        capturing = false
        currentTake = null
    }

    /**
     * Fits the captured takes. Ends in READY (at least one ready channel) or INSUFFICIENT. Whatever the outcome, the
     * neutral and activation observations are released afterwards: the fitted profile keeps only scalar ranges, and
     * the attempt cannot capture again without [beginNeutral], which starts a new attempt. The display metadata
     * (sample count, state, taken, ready and insufficient channels, failure) is kept.
     */
    public fun finishProfile() {
        if (state !is EnrollmentState.Activation && state != EnrollmentState.Neutral) return
        capturing = false
        currentTake = null
        val epoch = attemptEpoch
        val takes = activation.filterValues { it.isNotEmpty() }
        val last = takes.values.maxOfOrNull { it.last().identity.timestampMs }
        when {
            epoch == null || !neutralDone -> fail(EnrollmentFailure.NEUTRAL_MISSING)
            last == null -> fail(EnrollmentFailure.NO_ACTIVATION)
            last > Long.MAX_VALUE - PROFILE_TTL_MS -> fail(EnrollmentFailure.EXPIRY_OVERFLOW)
            else -> fit(epoch, takes, last + PROFILE_TTL_MS)
        }
        releaseObservations(takes.keys)
    }

    /** Observations still held in memory; zero once an attempt has been fitted, cancelled or discarded. */
    internal val retainedObservationCount: Int get() = neutral.size + activation.values.sumOf { it.size }

    private fun releaseObservations(taken: Set<EnrollmentChannel>) {
        releasedTakenChannels = taken.toSet()
        neutral.clear()
        neutral.trimToSize()
        activation.clear()
        currentTake = null
        capturing = false
    }

    private fun fit(
        epoch: TrackingContextEpoch,
        takes: Map<EnrollmentChannel, MutableList<CandidateObservationInput>>,
        expiresAtMs: Long,
    ) {
        val context = PersonalFaceCalibrationContext(
            enrollment = ParticipantEnrollmentBinding("sample-temporary-$attemptCount"),
            epoch = epoch,
            processingRevision = attemptRevision,
            preprocessingId = PREPROCESSING_ID,
        )
        val profile = try {
            PersonalFaceCalibration.fit(
                context = context,
                source = source,
                neutral = neutral.toList(),
                activation = takes.mapKeys { it.key.shape }.mapValues { it.value.toList() },
                expiresAtTimestampMs = expiresAtMs,
            )
        } catch (_: IllegalArgumentException) {
            return fail(EnrollmentFailure.FIT_REJECTED)
        }
        if (profile == null) {
            val unsupported = source == PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE &&
                epoch.estimator.family == FaceTrackingBackend.MEDIAPIPE
            return fail(
                if (unsupported) EnrollmentFailure.APERTURE_UNSUPPORTED else EnrollmentFailure.NO_USABLE_CHANNEL,
            )
        }
        val readyShapes = profile.producersFor(context).mapNotNull { it.descriptor.proposedTarget }.toSet()
        ready = EnrollmentChannel.entries.filter { it.shape in readyShapes && it in takes }.toSet()
        insufficient = takes.keys - ready
        pending = PendingProfile(context, profile, expiresAtMs)
        failure = if (ready.isEmpty()) EnrollmentFailure.NO_USABLE_CHANNEL else null
        state = if (ready.isEmpty()) settledState(EnrollmentState.Insufficient) else EnrollmentState.Ready
    }

    /** A retained profile keeps the state at APPLIED; a failed retry must not show INSUFFICIENT beside it. */
    private fun settledState(fallback: EnrollmentState): EnrollmentState =
        if (applied != null) EnrollmentState.Applied else fallback

    /** Publishes the READY profile with REPLACE routes for the ready channels only. */
    public fun apply(): AppliedProfile? {
        val candidate = pending
        if (state != EnrollmentState.Ready || candidate == null) return null
        val factories = candidate.profile.producersFor(candidate.context)
        val routes = factories.mapNotNull { factory ->
            factory.descriptor.proposedTarget?.let { it to CandidateSelectionRoute(factory.descriptor.producerId) }
        }.toMap()
        val profile = AppliedProfile(
            binding = ExperimentalPersonalBinding("sample-temporary-$attemptCount", candidate.context, candidate.profile),
            policy = CandidateSelectionPolicy(routes),
            expiresAtMs = candidate.expiresAtMs,
        )
        applied = AppliedState(profile, SourceKey.of(candidate.context.epoch, candidate.context.processingRevision))
        state = EnrollmentState.Applied
        capturing = false
        pending = null
        return profile
    }

    /**
     * Discards the current attempt. A previously applied profile stays only while its own context is still valid,
     * so a failed or cancelled retry never invalidates a good profile.
     */
    public fun cancel() {
        resetAttempt()
        state = if (applied != null) EnrollmentState.Applied else EnrollmentState.Idle
    }

    /** Full stop or release: drops the attempt and any applied profile. */
    public fun discardAll() {
        resetAttempt()
        applied = null
        failure = null
        state = EnrollmentState.Idle
    }

    /**
     * Offers one packet to the capture buffer and checks source validity. Returns true when the applied profile was
     * discarded (source change or expiry), so the caller must rebuild the processor without it.
     */
    public fun observe(packet: ExperimentalFacePacket): Boolean {
        val identity = packet.candidateReceipt?.identity
        val epoch = packet.raw.contextEpoch
        var profileDropped = false
        if (identity != null && epoch != null) {
            val key = SourceKey.of(epoch, identity.processingStateRevision)
            profileDropped = dropAppliedIfInvalid(key, identity.timestampMs)
            invalidateAttemptIfSourceChanged(key)
        }
        if (!profileDropped) profileDropped = dropAppliedIfRejectedForContext(packet)
        if (capturing) capture(packet)
        return profileDropped
    }

    /**
     * A bound processor rejects every later frame once the source context moves away from the fitted one, and a
     * rejected packet carries no receipt identity. Drop the profile on that signal, or on a different epoch.
     */
    private fun dropAppliedIfRejectedForContext(packet: ExperimentalFacePacket): Boolean {
        val current = applied ?: return false
        val epoch = packet.raw.contextEpoch
        val contextRejected = packet.status == ExperimentalPacketStatus.REJECTED_INPUT &&
            packet.rejection in CONTEXT_REJECTIONS
        val epochMoved = epoch != null &&
            (epoch.sessionInstanceId != current.key.session || epoch.epochId != current.key.epochId)
        val expired = packet.status == ExperimentalPacketStatus.REJECTED_INPUT &&
            packet.raw.timestampMs >= current.profile.expiresAtMs
        val reason = when {
            contextRejected || epochMoved -> EnrollmentFailure.SOURCE_CHANGED
            expired -> EnrollmentFailure.EXPIRED
            else -> return false
        }
        applied = null
        failure = reason
        if (state == EnrollmentState.Applied) state = EnrollmentState.Idle
        return true
    }

    private fun dropAppliedIfInvalid(key: SourceKey, timestampMs: Long): Boolean {
        val current = applied ?: return false
        val reason = when {
            current.key != key -> EnrollmentFailure.SOURCE_CHANGED
            timestampMs >= current.profile.expiresAtMs -> EnrollmentFailure.EXPIRED
            else -> return false
        }
        applied = null
        failure = reason
        if (state == EnrollmentState.Applied) state = EnrollmentState.Idle
        return true
    }

    private fun invalidateAttemptIfSourceChanged(key: SourceKey) {
        val started = attemptKey ?: return
        if (started == key) return
        resetAttempt()
        failure = EnrollmentFailure.SOURCE_CHANGED
        state = if (applied != null) EnrollmentState.Applied else EnrollmentState.Idle
    }

    private fun capture(packet: ExperimentalFacePacket) {
        val take = currentTake ?: return
        val input = packet.calibrationInputOrNull() ?: return
        val epoch = packet.raw.contextEpoch ?: return
        val timestamp = input.identity.timestampMs
        if (timestamp <= lastAcceptedMs) return
        if (take === neutral && neutral.size >= MAX_NEUTRAL_INPUTS) {
            // The neutral take ends itself so the rest of the budget stays available for activation takes.
            finishNeutral()
            return
        }
        if (bufferedCount >= MAX_BUFFERED_INPUTS) {
            capturing = false
            currentTake = null
            failure = EnrollmentFailure.BUFFER_LIMIT
            return
        }
        if (attemptKey == null) {
            // Defensive copy: the packet's collections must not alias the context kept for the whole attempt.
            attemptEpoch = epoch.copy(
                configuredTransforms = epoch.configuredTransforms.toList(),
                activeBlendShapes = epoch.activeBlendShapes.toSet(),
            )
            attemptRevision = input.identity.processingStateRevision
            attemptKey = SourceKey.of(epoch, attemptRevision)
        }
        take.add(input)
        bufferedCount++
        lastAcceptedMs = timestamp
    }

    private fun fail(reason: EnrollmentFailure) {
        failure = reason
        pending = null
        ready = emptySet()
        insufficient = activation.filterValues { it.isNotEmpty() }.keys.toSet()
        state = settledState(EnrollmentState.Insufficient)
    }

    private fun resetAttempt() {
        capturing = false
        currentTake = null
        attemptKey = null
        attemptEpoch = null
        attemptRevision = 0u
        bufferedCount = 0
        lastAcceptedMs = -1L
        neutralDone = false
        neutral.clear()
        neutral.trimToSize()
        activation.clear()
        releasedTakenChannels = null
        ready = emptySet()
        insufficient = emptySet()
        pending = null
        failure = null
        attemptCount++
    }

    private class PendingProfile(
        val context: PersonalFaceCalibrationContext,
        val profile: PersonalFaceCalibration,
        val expiresAtMs: Long,
    )

    private class AppliedState(val profile: AppliedProfile, val key: SourceKey)

    private data class SourceKey(val session: SessionInstanceId, val epochId: ULong, val revision: ULong) {
        companion object {
            fun of(epoch: TrackingContextEpoch, revision: ULong) =
                SourceKey(epoch.sessionInstanceId, epoch.epochId, revision)
        }
    }

    public companion object {
        /** Total accepted inputs across neutral and all activation takes. */
        public const val MAX_BUFFERED_INPUTS: Int = 600

        /**
         * Neutral capture finishes itself at this many inputs (an addition to the contract, so activation takes keep
         * half of the budget); the UI shows no separate indication.
         */
        public const val MAX_NEUTRAL_INPUTS: Int = 300
        public const val MIN_TAKE_SAMPLES: Int = 5
        public const val PROFILE_TTL_MS: Long = 3_600_000L
        private const val PREPROCESSING_ID = "sample-raw-v1"
        private val CONTEXT_REJECTIONS = setOf(
            ExperimentalInputRejection.PROFILE_CONTEXT_MISMATCH,
            ExperimentalInputRejection.SOURCE_SESSION_CHANGED,
        )
    }
}
