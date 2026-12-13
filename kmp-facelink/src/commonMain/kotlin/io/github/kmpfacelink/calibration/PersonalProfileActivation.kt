@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateObservationProducer
import io.github.kmpfacelink.model.CandidateReadiness

/**
 * Output for one observation. [values] is sparse like every blend-shape map: a channel absent from the input stays
 * absent. With [fallback] set, [values] equals the uncalibrated baseline exactly. Otherwise [calibrated] names the
 * channels the profile replaced; every other present channel is the baseline value, and [channelFallbacks] gives the
 * producer's reason for each profile channel it did not replace.
 */
internal class PersonalProfileOutput(
    val values: Map<BlendShape, Float>,
    val calibrated: Set<BlendShape>,
    val fallback: PersonalProfileRefusal?,
    val channelFallbacks: Map<BlendShape, String>,
) {
    companion object {
        fun baseline(values: Map<BlendShape, Float>, reason: PersonalProfileRefusal): PersonalProfileOutput =
            PersonalProfileOutput(values.toMap(), emptySet(), reason, emptyMap())
    }
}

/**
 * A committed profile bound to one runtime context. Values come only from the existing [PersonalFaceCalibration]
 * producers for that context; the profile is frozen, so no observation ever changes it.
 */
internal class PersonalProfileActivation private constructor(
    val record: PersonalProfileRecord,
    val runtime: PersonalFaceCalibrationContext,
    calibration: PersonalFaceCalibration,
) {
    private val producers: Map<BlendShape, CandidateObservationProducer> =
        calibration.producersFor(runtime).associate { factory ->
            requireNotNull(factory.descriptor.proposedTarget) { "calibration producers are canonical" } to
                factory.create()
        }
    private var lastAppliedMs = -1L

    fun apply(face: PersonalProfileObservation.Face, nowEpochMs: Long): PersonalProfileOutput {
        val baseline = face.input.estimator
        val reason = when {
            nowEpochMs >= record.expiresAtEpochMs -> PersonalProfileRefusal.EXPIRED
            !face.isFrom(runtime) -> PersonalProfileRefusal.CONTEXT_MISMATCH
            face.timestampMs == lastAppliedMs -> PersonalProfileRefusal.DOUBLE_APPLICATION
            face.timestampMs < lastAppliedMs -> PersonalProfileRefusal.STALE_INPUT
            else -> null
        }
        if (reason != null) return PersonalProfileOutput.baseline(baseline, reason)
        lastAppliedMs = face.timestampMs
        val values = HashMap(baseline)
        val calibrated = LinkedHashSet<BlendShape>()
        val channelFallbacks = LinkedHashMap<BlendShape, String>()
        for ((shape, producer) in producers) {
            val output = producer.observe(face.input)
            val value = output.value
            if (output.readiness == CandidateReadiness.READY && value != null) {
                values[shape] = value
                calibrated += shape
            } else {
                channelFallbacks[shape] = output.reason ?: output.readiness.name
            }
        }
        return PersonalProfileOutput(values, calibrated, null, channelFallbacks)
    }

    companion object {
        /** Why [record] may not be applied in [runtime] now, or null when it may. */
        fun refusal(
            record: PersonalProfileRecord?,
            runtime: PersonalFaceCalibrationContext?,
            optedIn: Boolean,
            nowEpochMs: Long,
        ): PersonalProfileRefusal? = when {
            !optedIn -> PersonalProfileRefusal.NOT_OPTED_IN
            record == null -> PersonalProfileRefusal.NO_PROFILE
            runtime == null -> PersonalProfileRefusal.NO_RUNTIME
            nowEpochMs >= record.expiresAtEpochMs -> PersonalProfileRefusal.EXPIRED
            runtime.enrollment != record.binding.enrollment -> PersonalProfileRefusal.WRONG_IDENTITY
            else -> PersonalProfileBinding.refusalFor(runtime.epoch)
                ?: PersonalProfileRefusal.CONTEXT_MISMATCH.takeIf { mismatches(record, runtime).isNotEmpty() }
        }

        /** Binding fields that differ between [record] and [runtime]. */
        fun mismatches(record: PersonalProfileRecord, runtime: PersonalFaceCalibrationContext): Set<String> {
            val binding = record.binding
            val current = PersonalProfileBinding.of(runtime, binding.source, binding.arm) ?: return setOf("context")
            return binding.differences(current)
        }

        /** Rebuilds the frozen profile for [runtime]; null (fail closed) when the ranges are not restorable. */
        fun create(
            record: PersonalProfileRecord,
            runtime: PersonalFaceCalibrationContext,
            notBeforeTimestampMs: Long,
        ): PersonalProfileActivation? {
            val binding = record.binding
            val calibration = PersonalFaceCalibration.restore(
                runtime,
                binding.source,
                binding.arm,
                record.ranges,
                notBeforeTimestampMs,
                Long.MAX_VALUE,
            ) ?: return null
            return PersonalProfileActivation(record, runtime, calibration)
        }
    }
}
