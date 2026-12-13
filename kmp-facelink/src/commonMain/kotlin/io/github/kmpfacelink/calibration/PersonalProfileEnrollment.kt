@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateObservationInput

/** What happened to one observation offered to an enrollment. */
internal enum class PersonalProfileOffer {
    ACCEPTED,

    /** The enrollment was committed, cancelled or reset; it holds nothing and accepts nothing. */
    CLOSED,
    NO_TAKE,

    /** Another session, epoch, processing revision, face or input geometry than the enrollment's. */
    CONTEXT_MISMATCH,

    /** At or before the last accepted timestamp (duplicate, reordered or stale frame). */
    STALE,

    /** The face was lost; the current take is discarded because a take must be continuous. */
    TAKE_INTERRUPTED,

    /** The sample bound is reached; the current take ends and the sample is not kept. */
    BUFFER_FULL,
}

/**
 * One explicit, opt-in enrollment attempt: a neutral take, then optional per-channel activation takes, all from one
 * context. Every observation is checked against that context and the shared sample bound before it is kept, and
 * nothing is fitted or updated from a live observation: [PersonalProfileFitter] fits the takes once, on commit.
 * Not thread-safe.
 */
internal class PersonalProfileEnrollment(
    val context: PersonalFaceCalibrationContext,
    val source: PersonalFaceCalibrationSource,
    val arm: PersonalFaceCalibrationArm,
    val channels: Set<BlendShape>,
    private val maxSamples: Int,
) {
    private val neutral = ArrayList<CandidateObservationInput>()
    private val activation = LinkedHashMap<BlendShape, MutableList<CandidateObservationInput>>()
    private var current: MutableList<CandidateObservationInput>? = null
    private var lastAcceptedMs = -1L
    private var closed = false

    /** Observations held in memory; zero once the attempt is released. */
    val bufferedCount: Int get() = neutral.size + activation.values.sumOf { it.size }

    val takeInProgress: Boolean get() = current != null

    fun beginNeutral(): PersonalProfileRefusal? = when {
        closed -> PersonalProfileRefusal.NO_ENROLLMENT
        current != null -> PersonalProfileRefusal.TAKE_IN_PROGRESS
        activation.isNotEmpty() -> PersonalProfileRefusal.OUT_OF_ORDER_TAKE
        else -> {
            neutral.clear()
            current = neutral
            null
        }
    }

    /** Starts the activation take for [shape]; a repeated take replaces the earlier one. */
    fun beginActivation(shape: BlendShape): PersonalProfileRefusal? = when {
        closed -> PersonalProfileRefusal.NO_ENROLLMENT
        current != null -> PersonalProfileRefusal.TAKE_IN_PROGRESS
        shape !in channels -> PersonalProfileRefusal.UNSUPPORTED_CHANNEL
        neutral.isEmpty() -> PersonalProfileRefusal.NO_NEUTRAL_TAKE
        else -> {
            val take = ArrayList<CandidateObservationInput>()
            activation[shape] = take
            current = take
            null
        }
    }

    fun endTake() {
        current = null
    }

    fun offer(observation: PersonalProfileObservation): PersonalProfileOffer {
        if (closed) return PersonalProfileOffer.CLOSED
        val take = current ?: return PersonalProfileOffer.NO_TAKE
        val face = when (observation) {
            is PersonalProfileObservation.NoFace -> {
                take.clear()
                current = null
                return PersonalProfileOffer.TAKE_INTERRUPTED
            }
            is PersonalProfileObservation.Face -> observation
        }
        return when {
            !face.isFrom(context) -> PersonalProfileOffer.CONTEXT_MISMATCH
            face.timestampMs <= lastAcceptedMs -> PersonalProfileOffer.STALE
            bufferedCount >= maxSamples -> {
                current = null
                PersonalProfileOffer.BUFFER_FULL
            }
            else -> {
                take.add(face.input)
                lastAcceptedMs = face.timestampMs
                PersonalProfileOffer.ACCEPTED
            }
        }
    }

    /** Copies of the takes for fitting: the neutral take and one (possibly empty) take per enrolled channel. */
    fun takes(): Pair<List<CandidateObservationInput>, Map<BlendShape, List<CandidateObservationInput>>> =
        neutral.toList() to channels.associateWith { activation[it]?.toList().orEmpty() }

    /** Drops every observation and closes the attempt. */
    fun release() {
        closed = true
        current = null
        neutral.clear()
        activation.clear()
    }
}

/** True when this observation comes from exactly [context]: same epoch (and session) and a matching input. */
internal fun PersonalProfileObservation.Face.isFrom(context: PersonalFaceCalibrationContext): Boolean =
    epoch == context.epoch && input.identity.contextEpochId == epoch.epochId && context.matches(input)

/** Why one requested channel is not in a committed profile. */
internal enum class PersonalProfileChannelRefusal {
    /** The existing fit produced no usable range (too few samples or a span below the minimum). */
    INSUFFICIENT_RANGE,

    /**
     * The neutral take shows a held expression: its baseline is at or above
     * [PersonalProfileFitter.NEUTRAL_BASELINE_CEILING], or at or above
     * [PersonalProfileFitter.HELD_EXPRESSION_RATIO_THRESHOLD] of the person's own activation anchor.
     */
    HELD_EXPRESSION_AS_NEUTRAL,
}

/** Held-expression check result for one channel with a fitted range; a commit-time result, never persisted. */
internal enum class PersonalProfileHeldExpressionStatus {
    /** Refused as [PersonalProfileChannelRefusal.HELD_EXPRESSION_AS_NEUTRAL] by the ceiling or the ratio. */
    DETECTED,

    /** The person-relative ratio was computed and neither the ratio nor the ceiling fired. */
    NOT_DETECTED,

    /**
     * No person-relative ratio exists (neutral-only arm without an activation anchor, or a source without a declared
     * scale) and the ceiling, where it applies, did not fire. A held expression below the ceiling cannot be seen.
     */
    NOT_DETECTABLE,
}

/** Result of fitting an enrollment. Nothing is committed unless it is [Fitted]. */
internal sealed interface PersonalProfileFit {
    class Fitted(
        val record: PersonalProfileRecord,
        val refusedChannels: Map<BlendShape, PersonalProfileChannelRefusal>,
        val heldExpression: Map<BlendShape, PersonalProfileHeldExpressionStatus>,
        val enrollmentFloorMs: Long,
    ) : PersonalProfileFit

    /** [refusedChannels] and [heldExpression] are filled only when every fitted channel was refused. */
    class Refused(
        val reason: PersonalProfileRefusal,
        val refusedChannels: Map<BlendShape, PersonalProfileChannelRefusal> = emptyMap(),
        val heldExpression: Map<BlendShape, PersonalProfileHeldExpressionStatus> = emptyMap(),
    ) : PersonalProfileFit
}

/** Fits and validates an enrollment with the existing [PersonalFaceCalibration.fitArm]; it never commits. */
internal object PersonalProfileFitter {
    /**
     * Highest estimator neutral baseline accepted as rest. A neutral take whose (upper-median) baseline is at least
     * half of the estimator's declared 0..1 range is treated as a held expression, and that channel is refused, so a
     * sustained smile or puff is never frozen as "neutral". It applies to estimator coefficients only, because
     * aperture geometry has no declared scale. Predeclared before any replay; not tuned on any result. It stays a hard
     * upper bound for every estimator arm, whatever [HELD_EXPRESSION_RATIO_THRESHOLD] says.
     */
    const val NEUTRAL_BASELINE_CEILING: Float = 0.5f

    /**
     * Pre-registered person-relative held-expression threshold (#1042; rule text in
     * `docs/evaluation/personal-profile-lifecycle.md`, "Pre-registered held-expression check").
     *
     * For an estimator channel fitted by a neutral+activation arm, the profile range holds the person's own neutral
     * baseline `b` (upper median of the neutral take) and span `s` to the activation anchor `a = b + s` (the
     * activation take's 20th percentile). The channel is refused as a held expression when `b / a` is at or above
     * this value (ties refuse), in addition to the ceiling. A neutral-only arm has no activation anchor, so only the
     * ceiling applies and a held expression below it is reported as not detectable, never as passed.
     *
     * The value was chosen after looking at exploratory ratios on the existing replay seed 1042 (largest honest
     * channel 0.371, smallest held jaw 0.564): it is a round value inside that gap. That is why it must be confirmed
     * on a fresh seed and must not be changed after that result.
     */
    const val HELD_EXPRESSION_RATIO_THRESHOLD: Float = 0.45f

    fun fit(enrollment: PersonalProfileEnrollment, revision: ULong, nowEpochMs: Long, ttlMs: Long): PersonalProfileFit {
        val (neutral, activation) = enrollment.takes()
        val binding = PersonalProfileBinding.of(enrollment.context, enrollment.source, enrollment.arm)
        val precondition = when {
            enrollment.takeInProgress -> PersonalProfileRefusal.TAKE_IN_PROGRESS
            neutral.isEmpty() -> PersonalProfileRefusal.NO_NEUTRAL_TAKE
            nowEpochMs > Long.MAX_VALUE - ttlMs -> PersonalProfileRefusal.EXPIRY_OVERFLOW
            else -> null
        }
        if (precondition != null || binding == null) {
            return refused(precondition ?: PersonalProfileRefusal.UNKNOWN_CONTEXT)
        }
        val fitted = try {
            PersonalFaceCalibration.fitArm(
                enrollment.context,
                enrollment.source,
                neutral,
                activation,
                Long.MAX_VALUE,
                enrollment.arm,
            )
        } catch (_: IllegalArgumentException) {
            return refused(PersonalProfileRefusal.FIT_REJECTED)
        } ?: return refused(PersonalProfileRefusal.NO_USABLE_CHANNEL)
        return validated(enrollment, fitted) { kept ->
            PersonalProfileRecord(revision, binding, kept, nowEpochMs, nowEpochMs + ttlMs)
        }
    }

    private fun validated(
        enrollment: PersonalProfileEnrollment,
        fitted: PersonalFaceCalibration,
        recordFor: (Map<BlendShape, PersonalFaceCalibration.CalibrationRange>) -> PersonalProfileRecord,
    ): PersonalProfileFit {
        val heldExpression = fitted.channelRanges.mapValues { (_, range) -> heldExpressionStatus(enrollment, range) }
        val held = heldExpression.filterValues { it == PersonalProfileHeldExpressionStatus.DETECTED }.keys
        val kept = fitted.channelRanges - held
        val refusedChannels = (enrollment.channels - kept.keys).associateWith { shape ->
            if (shape in held) {
                PersonalProfileChannelRefusal.HELD_EXPRESSION_AS_NEUTRAL
            } else {
                PersonalProfileChannelRefusal.INSUFFICIENT_RANGE
            }
        }
        if (kept.isEmpty()) {
            return PersonalProfileFit.Refused(PersonalProfileRefusal.NO_USABLE_CHANNEL, refusedChannels, heldExpression)
        }
        val record = recordFor(kept)
        // Validate everything before the caller may commit: a bit-exact codec round trip and a restorable profile.
        val decoded = PersonalProfileCodec.decode(PersonalProfileCodec.encode(record))
        val restorable = PersonalFaceCalibration.restore(
            enrollment.context,
            enrollment.source,
            enrollment.arm,
            kept,
            fitted.lastEnrollmentTimestampMs,
            Long.MAX_VALUE,
        ) != null
        if ((decoded as? PersonalProfileDecodeResult.Decoded)?.record != record || !restorable) {
            return refused(PersonalProfileRefusal.INVALID_PROFILE)
        }
        return PersonalProfileFit.Fitted(record, refusedChannels, heldExpression, fitted.lastEnrollmentTimestampMs)
    }

    /**
     * The pre-registered held-expression check for one fitted [range] (rule text in
     * `docs/evaluation/personal-profile-lifecycle.md`). The ceiling applies to every estimator arm; the ratio of the
     * neutral baseline to the person's own activation anchor applies only where the range has one. A ratio that is
     * not a number fails closed (detected).
     */
    private fun heldExpressionStatus(
        enrollment: PersonalProfileEnrollment,
        range: PersonalFaceCalibration.CalibrationRange,
    ): PersonalProfileHeldExpressionStatus {
        val hasActivationAnchor =
            enrollment.arm.enrollment == PersonalFaceCalibrationArm.Enrollment.NEUTRAL_AND_ACTIVATION
        return when {
            enrollment.source != PersonalFaceCalibrationSource.ESTIMATOR ->
                PersonalProfileHeldExpressionStatus.NOT_DETECTABLE
            range.neutral >= NEUTRAL_BASELINE_CEILING -> PersonalProfileHeldExpressionStatus.DETECTED
            !hasActivationAnchor -> PersonalProfileHeldExpressionStatus.NOT_DETECTABLE
            range.neutral / (range.neutral + range.span) < HELD_EXPRESSION_RATIO_THRESHOLD ->
                PersonalProfileHeldExpressionStatus.NOT_DETECTED
            else -> PersonalProfileHeldExpressionStatus.DETECTED
        }
    }

    private fun refused(reason: PersonalProfileRefusal): PersonalProfileFit = PersonalProfileFit.Refused(reason)
}
