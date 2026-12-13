@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.TrackingContextEpoch
import io.github.kmpfacelink.model.TransformKind

/** Why the internal personal-profile lifecycle refused a step or fell back to the uncalibrated baseline. */
internal enum class PersonalProfileRefusal {
    NOT_OPTED_IN,
    NO_ENROLLMENT,
    NO_NEUTRAL_TAKE,
    TAKE_IN_PROGRESS,

    /** A neutral take may not be restarted once an activation take exists; start a new enrollment instead. */
    OUT_OF_ORDER_TAKE,
    UNSUPPORTED_CHANNEL,
    NO_PROFILE,
    NO_RUNTIME,

    /** The model hash, input geometry or mirroring is unknown, so a profile cannot be bound to it. */
    UNKNOWN_CONTEXT,

    /** The pipeline already applies a calibrator; a personal profile on top would calibrate twice. */
    ALREADY_CALIBRATED,
    WRONG_IDENTITY,
    CONTEXT_MISMATCH,
    EXPIRED,
    EXPIRY_OVERFLOW,
    INVALID_PROFILE,
    CORRUPT_PROFILE,
    UNSUPPORTED_VERSION,
    STALE_REVISION,
    FIT_REJECTED,
    NO_USABLE_CHANNEL,
    NO_FACE,
    STALE_INPUT,

    /** The same input identity was already calibrated once. */
    DOUBLE_APPLICATION,
}

/**
 * One observation offered to the lifecycle, together with the full epoch it was produced in, so that a session or
 * epoch change is visible even though [CandidateObservationInput]'s identity carries no session.
 */
internal sealed interface PersonalProfileObservation {
    val timestampMs: Long

    class Face(val epoch: TrackingContextEpoch, val input: CandidateObservationInput) : PersonalProfileObservation {
        override val timestampMs: Long get() = input.identity.timestampMs
    }

    /** The tracker reported no face (lost or stale). No value is ever invented for it. */
    class NoFace(override val timestampMs: Long) : PersonalProfileObservation
}

/**
 * Everything a personal profile is valid for: the enrolled identity, the calibration source and arm (id and
 * revision), the preprocessing, and the estimator/runtime/input context. Session and epoch are deliberately not part
 * of it, so a profile can be re-validated in a later session of the same configuration; [configurationFingerprint]
 * is [TrackingContextEpoch.configurationFingerprint], which already covers the model hash, library, platform,
 * runtime, delegate, input size, mirroring, configured transforms and active shapes. The explicit fields repeat the
 * parts a mismatch report names.
 */
internal data class PersonalProfileBinding(
    val enrollment: ParticipantEnrollmentBinding,
    val source: PersonalFaceCalibrationSource,
    val arm: PersonalFaceCalibrationArm,
    val preprocessingId: String,
    val estimatorFamily: FaceTrackingBackend,
    /** Null when the estimator has no model file (not applicable); an unknown hash is never bound. */
    val modelSha256: String?,
    /** Null (with [inputHeight]) for coefficient-only estimators without image geometry. */
    val inputWidth: Int?,
    val inputHeight: Int?,
    val mirroredBeforeInference: Boolean,
    val configurationFingerprint: String,
) {
    /** Orientation class of the input, derived from the exact size; `none` for coefficient-only input. */
    val inputOrientation: String
        get() {
            val width = inputWidth ?: return ORIENTATION_NONE
            val height = inputHeight ?: return ORIENTATION_NONE
            return when {
                width > height -> ORIENTATION_LANDSCAPE
                width < height -> ORIENTATION_PORTRAIT
                else -> ORIENTATION_SQUARE
            }
        }

    /** Names of every differing field; empty when [other] is the same binding. */
    fun differences(other: PersonalProfileBinding): Set<String> = buildSet {
        if (enrollment != other.enrollment) add("enrollment")
        if (source != other.source) add("source")
        if (arm.producerPrefix != other.arm.producerPrefix) add("arm.id")
        if (arm.implementationRevision != other.arm.implementationRevision) add("arm.revision")
        if (preprocessingId != other.preprocessingId) add("preprocessing")
        if (estimatorFamily != other.estimatorFamily) add("estimator.family")
        if (modelSha256 != other.modelSha256) add("estimator.modelSha256")
        if (inputWidth != other.inputWidth || inputHeight != other.inputHeight) add("input.resolution")
        if (inputOrientation != other.inputOrientation) add("input.orientation")
        if (mirroredBeforeInference != other.mirroredBeforeInference) add("input.mirrored")
        if (configurationFingerprint != other.configurationFingerprint) add("configuration")
    }

    // Never prints the enrollment binding or anything derived from the person.
    override fun toString(): String =
        "PersonalProfileBinding(arm=${arm.implementationRevision}, configuration=$configurationFingerprint)"

    companion object {
        private const val ORIENTATION_NONE = "none"
        private const val ORIENTATION_LANDSCAPE = "landscape"
        private const val ORIENTATION_PORTRAIT = "portrait"
        private const val ORIENTATION_SQUARE = "square"

        /** Why no profile may be enrolled in or applied to [epoch], or null when it may. */
        fun refusalFor(epoch: TrackingContextEpoch): PersonalProfileRefusal? {
            val geometryKnown = epoch.inputWidth is DimensionValue.Known && epoch.inputHeight is DimensionValue.Known
            val geometryAbsent = epoch.inputWidth == DimensionValue.NotApplicable &&
                epoch.inputHeight == DimensionValue.NotApplicable
            return when {
                epoch.configuredTransforms.any { it.kind == TransformKind.CALIBRATOR } ->
                    PersonalProfileRefusal.ALREADY_CALIBRATED
                epoch.estimator.modelSha256 == DimensionValue.Unknown -> PersonalProfileRefusal.UNKNOWN_CONTEXT
                epoch.mirroredBeforeInference !is DimensionValue.Known -> PersonalProfileRefusal.UNKNOWN_CONTEXT
                !geometryKnown && !geometryAbsent -> PersonalProfileRefusal.UNKNOWN_CONTEXT
                else -> null
            }
        }

        /** The binding for [context], or null when [refusalFor] refuses its epoch. */
        fun of(
            context: PersonalFaceCalibrationContext,
            source: PersonalFaceCalibrationSource,
            arm: PersonalFaceCalibrationArm,
        ): PersonalProfileBinding? {
            val epoch = context.epoch
            if (refusalFor(epoch) != null) return null
            val mirrored = (epoch.mirroredBeforeInference as? DimensionValue.Known)?.value ?: return null
            return PersonalProfileBinding(
                enrollment = context.enrollment,
                source = source,
                arm = arm,
                preprocessingId = context.preprocessingId,
                estimatorFamily = epoch.estimator.family,
                modelSha256 = (epoch.estimator.modelSha256 as? DimensionValue.Known)?.value,
                inputWidth = (epoch.inputWidth as? DimensionValue.Known)?.value,
                inputHeight = (epoch.inputHeight as? DimensionValue.Known)?.value,
                mirroredBeforeInference = mirrored,
                configurationFingerprint = epoch.configurationFingerprint,
            )
        }
    }
}
