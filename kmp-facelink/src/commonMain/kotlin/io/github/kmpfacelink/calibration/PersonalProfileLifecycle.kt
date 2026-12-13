@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.ParticipantCalibrationClock

/** Outcome of [PersonalProfileLifecycle.commit]. A refused commit leaves the committed profiles untouched. */
internal sealed interface PersonalProfileCommitResult {
    class Committed(
        val record: PersonalProfileRecord,
        val refusedChannels: Map<BlendShape, PersonalProfileChannelRefusal>,
        val heldExpression: Map<BlendShape, PersonalProfileHeldExpressionStatus>,
    ) : PersonalProfileCommitResult

    /** [refusedChannels] and [heldExpression] are filled only when the fit refused every fitted channel. */
    class Refused(
        val reason: PersonalProfileRefusal,
        val refusedChannels: Map<BlendShape, PersonalProfileChannelRefusal> = emptyMap(),
        val heldExpression: Map<BlendShape, PersonalProfileHeldExpressionStatus> = emptyMap(),
    ) : PersonalProfileCommitResult
}

/** Observable lifecycle state. Holds hashes and counts only, never ranges or observations. */
internal data class PersonalProfileSnapshot(
    val optedIn: Boolean,
    val enrolling: Boolean,
    val bufferedSamples: Int,
    val committedSha256: String?,
    val committedRevision: ULong?,
    val lastGoodSha256: String?,
    val active: Boolean,
    val inactiveReason: PersonalProfileRefusal?,
    val mismatchedFields: Set<String>,
)

/**
 * Internal, default-off personal-profile lifecycle for controlled replay (#1042). Nothing in the SDK creates one.
 *
 * - Enrollment is explicit and opt-in: [beginEnrollment] refuses until [optIn], and every enrollment holds at most
 *   `maxEnrollmentSamples` observations ([PersonalProfileEnrollment]).
 * - [commit] fits with the existing [PersonalFaceCalibration.fitArm], validates (codec round trip, restorable,
 *   pre-registered held-expression check) and only then swaps atomically: the previous profile becomes the
 *   last-good one.
 *   A refused commit changes nothing but the released enrollment.
 * - [rollback] restores the last-good profile, or, with none, removes the profile so output is the legacy baseline.
 *   [reset] deletes every profile and enrollment; [optOut] also withdraws consent.
 * - A profile is bound to identity, source, arm, preprocessing and the estimator/runtime/input context
 *   ([PersonalProfileBinding]) and to a wall-clock expiry. It is applied only after [bindRuntime] to a matching
 *   context; any mismatch, expiry, no-face, stale or repeated input falls back to the untouched baseline.
 * - Baseline and profile state are separate: [apply] never mutates its input or the profile, and a pipeline that
 *   already calibrates is refused ([PersonalProfileRefusal.ALREADY_CALIBRATED]).
 * - Persistence is [exportProfile]/[importProfile] text through [PersonalProfileCodec]; no file, network, logging or
 *   account sync happens here.
 *
 * Not thread-safe: drive it from one thread.
 */
internal class PersonalProfileLifecycle(
    private val clock: ParticipantCalibrationClock,
    private val profileTtlMs: Long,
    private val maxEnrollmentSamples: Int = MAX_ENROLLMENT_SAMPLES,
) {
    init {
        require(profileTtlMs > 0L) { "profileTtlMs must be positive" }
        require(maxEnrollmentSamples > 0) { "maxEnrollmentSamples must be positive" }
    }

    private class Committed(
        val record: PersonalProfileRecord,
        val enrollmentContext: PersonalFaceCalibrationContext?,
        val enrollmentFloorMs: Long,
    )

    private var optedIn = false
    private var committed: Committed? = null
    private var lastGood: Committed? = null
    private var runtime: PersonalFaceCalibrationContext? = null
    private var activation: PersonalProfileActivation? = null
    private var inactiveReason: PersonalProfileRefusal? = PersonalProfileRefusal.NOT_OPTED_IN
    private var mismatchedFields: Set<String> = emptySet()
    private var nextRevision: ULong = 1u

    /** The enrollment in progress, if any. */
    var enrollment: PersonalProfileEnrollment? = null
        private set

    fun snapshot(): PersonalProfileSnapshot = PersonalProfileSnapshot(
        optedIn = optedIn,
        enrolling = enrollment != null,
        bufferedSamples = enrollment?.bufferedCount ?: 0,
        committedSha256 = committed?.record?.contentSha256,
        committedRevision = committed?.record?.revision,
        lastGoodSha256 = lastGood?.record?.contentSha256,
        active = activation != null,
        inactiveReason = inactiveReason,
        mismatchedFields = mismatchedFields,
    )

    fun optIn() {
        optedIn = true
        refreshActivation()
    }

    /** Withdraws consent and deletes every profile and enrollment. */
    fun optOut() {
        optedIn = false
        reset()
    }

    /** Deletes every profile (current and last-good) and any enrollment. */
    fun reset() {
        cancelEnrollment()
        committed = null
        lastGood = null
        refreshActivation()
    }

    fun beginEnrollment(
        context: PersonalFaceCalibrationContext,
        source: PersonalFaceCalibrationSource,
        arm: PersonalFaceCalibrationArm,
        channels: Set<BlendShape>,
    ): PersonalProfileRefusal? {
        if (!optedIn) return PersonalProfileRefusal.NOT_OPTED_IN
        PersonalProfileBinding.refusalFor(context.epoch)?.let { return it }
        if (channels.isEmpty()) return PersonalProfileRefusal.UNSUPPORTED_CHANNEL
        cancelEnrollment()
        enrollment = PersonalProfileEnrollment(context, source, arm, channels.toSet(), maxEnrollmentSamples)
        return null
    }

    /** Drops the enrollment in progress; committed profiles are untouched. */
    fun cancelEnrollment() {
        enrollment?.release()
        enrollment = null
    }

    /** Fits, validates and atomically commits the enrollment. Its observations are released either way. */
    fun commit(): PersonalProfileCommitResult {
        val attempt = enrollment ?: return PersonalProfileCommitResult.Refused(PersonalProfileRefusal.NO_ENROLLMENT)
        val fit = if (optedIn) {
            PersonalProfileFitter.fit(attempt, nextRevision, clock.nowEpochMs(), profileTtlMs)
        } else {
            PersonalProfileFit.Refused(PersonalProfileRefusal.NOT_OPTED_IN)
        }
        cancelEnrollment()
        return when (fit) {
            is PersonalProfileFit.Refused ->
                PersonalProfileCommitResult.Refused(fit.reason, fit.refusedChannels, fit.heldExpression)
            is PersonalProfileFit.Fitted -> {
                install(Committed(fit.record, attempt.context, fit.enrollmentFloorMs))
                PersonalProfileCommitResult.Committed(fit.record, fit.refusedChannels, fit.heldExpression)
            }
        }
    }

    /** Restores the last-good profile, or removes the current one when there is none. False when nothing changed. */
    fun rollback(): Boolean {
        if (committed == null && lastGood == null) return false
        committed = lastGood
        lastGood = null
        refreshActivation()
        return true
    }

    /** Validates persisted text and atomically commits it; any refusal leaves the lifecycle unchanged. */
    fun importProfile(text: String): PersonalProfileRefusal? {
        if (!optedIn) return PersonalProfileRefusal.NOT_OPTED_IN
        val record = when (val decoded = PersonalProfileCodec.decode(text)) {
            is PersonalProfileDecodeResult.Decoded -> decoded.record
            is PersonalProfileDecodeResult.UnsupportedVersion -> return PersonalProfileRefusal.UNSUPPORTED_VERSION
            is PersonalProfileDecodeResult.Corrupt -> return PersonalProfileRefusal.CORRUPT_PROFILE
        }
        val binding = record.binding
        val neutralOnlyAperture = binding.source == PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE &&
            binding.arm.enrollment == PersonalFaceCalibrationArm.Enrollment.NEUTRAL_ONLY
        val current = committed?.record
        return when {
            neutralOnlyAperture || !PersonalFaceCalibration.rangesAreRestorable(binding.source, record.ranges) ->
                PersonalProfileRefusal.INVALID_PROFILE
            clock.nowEpochMs() >= record.expiresAtEpochMs -> PersonalProfileRefusal.EXPIRED
            current == record -> null
            current != null && record.revision <= current.revision -> PersonalProfileRefusal.STALE_REVISION
            else -> {
                install(Committed(record, enrollmentContext = null, enrollmentFloorMs = NO_FLOOR_MS))
                null
            }
        }
    }

    /** The committed profile as versioned, hash-checked text, or null when there is none. */
    fun exportProfile(): String? = committed?.record?.let(PersonalProfileCodec::encode)

    /**
     * Binds the runtime context the host is currently tracking with (null to unbind) and re-validates the committed
     * profile against it. Returns why the profile is not applied, or null when it is.
     */
    fun bindRuntime(context: PersonalFaceCalibrationContext?): PersonalProfileRefusal? {
        runtime = context
        refreshActivation()
        return inactiveReason
    }

    /** Applies the active profile to [observation], or returns the untouched baseline with the reason it did not. */
    fun apply(observation: PersonalProfileObservation): PersonalProfileOutput {
        val face = when (observation) {
            is PersonalProfileObservation.NoFace ->
                return PersonalProfileOutput.baseline(emptyMap(), PersonalProfileRefusal.NO_FACE)
            is PersonalProfileObservation.Face -> observation
        }
        val active = activation ?: return PersonalProfileOutput.baseline(
            face.input.estimator,
            inactiveReason ?: PersonalProfileRefusal.NO_PROFILE,
        )
        val output = active.apply(face, clock.nowEpochMs())
        if (output.fallback == PersonalProfileRefusal.EXPIRED) {
            activation = null
            inactiveReason = PersonalProfileRefusal.EXPIRED
        }
        return output
    }

    private fun install(next: Committed) {
        lastGood = committed
        committed = next
        if (next.record.revision >= nextRevision) nextRevision = next.record.revision + 1u
        refreshActivation()
    }

    private fun refreshActivation() {
        val current = committed
        val context = runtime
        var reason = PersonalProfileActivation.refusal(current?.record, context, optedIn, clock.nowEpochMs())
        val mismatch = reason == PersonalProfileRefusal.CONTEXT_MISMATCH
        mismatchedFields = if (mismatch && current != null && context != null) {
            PersonalProfileActivation.mismatches(current.record, context)
        } else {
            emptySet()
        }
        activation = if (reason == null && current != null && context != null) {
            val floor = if (current.enrollmentContext == context) current.enrollmentFloorMs else NO_FLOOR_MS
            PersonalProfileActivation.create(current.record, context, floor)
        } else {
            null
        }
        if (reason == null && activation == null) reason = PersonalProfileRefusal.INVALID_PROFILE
        inactiveReason = reason
    }

    companion object {
        /**
         * Enrollment sample bound across all takes: the longest replay protocol, 90 s, at up to 33 frames per second
         * (100 s at 30 fps).
         */
        const val MAX_ENROLLMENT_SAMPLES: Int = 3_000

        private const val NO_FLOOR_MS = -1L
    }
}
