package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateObservationProducer
import io.github.kmpfacelink.model.CandidateObservationProducerFactory
import io.github.kmpfacelink.model.CandidateProducerDescriptor
import io.github.kmpfacelink.model.CandidateProducerOutput
import io.github.kmpfacelink.model.CandidateReadiness
import io.github.kmpfacelink.model.CandidateSemanticIntent
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.TrackingContextEpoch

/** The enrollment, estimator, preprocessing and session used for an in-memory replay profile. */
@ExperimentalFaceLinkApi
public data class PersonalFaceCalibrationContext(
    val enrollment: ParticipantEnrollmentBinding,
    val epoch: TrackingContextEpoch,
    val processingRevision: ULong,
    val preprocessingId: String,
) {
    init {
        require(preprocessingId.isNotBlank()) { "preprocessingId must not be blank" }
    }

    internal fun matches(input: CandidateObservationInput): Boolean =
        input.identity.contextEpochId == epoch.epochId &&
            input.identity.processingStateRevision == processingRevision &&
            input.identity.faceIndex == 0 &&
            geometryMatches(input)

    // Coefficient-only input matches only an epoch that itself declares no image geometry; a known-size input never
    // matches such an epoch, so known-image behavior stays strict.
    private fun geometryMatches(input: CandidateObservationInput): Boolean =
        if (epoch.inputWidth == DimensionValue.NotApplicable && epoch.inputHeight == DimensionValue.NotApplicable) {
            input.imageGeometry == DimensionValue.NotApplicable
        } else {
            epoch.inputWidth == DimensionValue.Known(input.sourceImageWidth) &&
                epoch.inputHeight == DimensionValue.Known(input.sourceImageHeight) &&
                input.imageGeometry is DimensionValue.Known
        }

    /** The model whose topology and preprocessing were verified for aperture readout, or null (fail closed). */
    internal fun verifiedApertureModel(): MediaPipeFaceMeshContract.VerifiedModel? =
        MediaPipeFaceMeshContract.verifiedModelFor(epoch)

    internal fun supportsMediaPipeAperture(): Boolean = verifiedApertureModel() != null
}

/** Observation to normalize using explicit neutral and activation takes. */
@ExperimentalFaceLinkApi
public enum class PersonalFaceCalibrationSource {
    ESTIMATOR,

    /**
     * MediaPipe eyelid and inner-lip apertures. Inner-lip aperture is a proxy for jaw opening. Available only for a
     * Face Landmarker model whose hash, landmark topology and preprocessing were verified; any other context yields
     * no profile.
     */
    MEDIAPIPE_APERTURE,
}

/**
 * Frozen calibration for controlled replay. Callers supply explicitly captured, authorized
 * enrollment takes and a separate evaluation take. Frame timestamps must share one clock.
 * Profiles retain scalar ranges only, with no persistence or automatic runtime selection.
 * [fit] always uses the neutral+activation linear arm; other comparison arms are internal to controlled replay.
 */
@ExperimentalFaceLinkApi
public class PersonalFaceCalibration private constructor(
    private val context: PersonalFaceCalibrationContext,
    internal val source: PersonalFaceCalibrationSource,
    internal val arm: PersonalFaceCalibrationArm,
    private val ranges: Map<BlendShape, CalibrationRange>,
    private val lastEnrollmentMs: Long,
    private val expiresAtMs: Long,
) {
    /** The frozen per-channel ranges, for the internal profile lifecycle's versioned codec only. */
    internal val channelRanges: Map<BlendShape, CalibrationRange> get() = ranges

    /** The last enrollment frame time; evaluation frames at or before it are rejected. */
    internal val lastEnrollmentTimestampMs: Long get() = lastEnrollmentMs

    /** Registers each ready channel as a separately identified alternative in replay. */
    public fun producersFor(runtime: PersonalFaceCalibrationContext): List<CandidateObservationProducerFactory> =
        ranges.map { (shape, range) ->
            val sourceId = when (source) {
                PersonalFaceCalibrationSource.ESTIMATOR -> "estimator-neutral"
                PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE -> "mediapipe-aperture"
            }
            val producerDescriptor = CandidateProducerDescriptor(
                producerId = "${arm.producerPrefix}:$sourceId:${shape.arKitName}",
                implementationRevision = arm.implementationRevision,
                semanticId = "canonical:${shape.arKitName}",
                semanticIntent = CandidateSemanticIntent.CANONICAL_ALTERNATIVE_CANDIDATE,
                proposedTarget = shape,
            )
            object : CandidateObservationProducerFactory {
                override val descriptor: CandidateProducerDescriptor = producerDescriptor

                override fun create(): CandidateObservationProducer = Producer(runtime, shape, range)
            }
        }

    private inner class Producer(
        private val runtime: PersonalFaceCalibrationContext,
        private val shape: BlendShape,
        private val range: CalibrationRange,
    ) : CandidateObservationProducer {
        override fun observe(input: CandidateObservationInput): CandidateProducerOutput {
            if (runtime != context || !context.matches(input)) {
                return CandidateProducerOutput.absent(CandidateReadiness.REJECTED, "calibration_context_mismatch")
            }
            val timestamp = input.identity.timestampMs
            if (timestamp <= lastEnrollmentMs || timestamp >= expiresAtMs) {
                return CandidateProducerOutput.absent(
                    CandidateReadiness.REJECTED,
                    "calibration_time_outside_evaluation",
                )
            }
            val raw = readChannel(input, source, shape, context)
                ?: return CandidateProducerOutput.absent(CandidateReadiness.MISSING_INPUT, "calibration_signal_missing")
            val linear = ((raw - range.neutral) / range.span).coerceIn(0f, 1f)
            return CandidateProducerOutput.ready(arm.mapping.apply(linear))
        }
    }

    /** Read-only equality check against the context this profile was fitted in; exposes no range data. */
    internal fun matchesFittingContext(context: PersonalFaceCalibrationContext): Boolean = this.context == context

    /** One frozen channel range: the neutral baseline and the span to the upper anchor, in source units. */
    internal data class CalibrationRange(val neutral: Float, val span: Float)

    public companion object {
        /** Fit each observable channel independently. Returns null when none has a usable range. */
        public fun fit(
            context: PersonalFaceCalibrationContext,
            source: PersonalFaceCalibrationSource,
            neutral: List<CandidateObservationInput>,
            activation: Map<BlendShape, List<CandidateObservationInput>>,
            expiresAtTimestampMs: Long,
        ): PersonalFaceCalibration? =
            fitArm(context, source, neutral, activation, expiresAtTimestampMs, PersonalFaceCalibrationArm.DEFAULT)

        /**
         * Fit one comparison [arm]. The default arm is exactly the public [fit]. The neutral-only arm fits the
         * channels named by [activation]'s keys from the short neutral window alone. Neutral frames after that window
         * and any activation frames are not fitted but still delay the evaluation window, so every arm fitted on the
         * same takes is evaluated on the same frames.
         */
        @Suppress("LongParameterList") // The public fit's inputs plus the arm, so the default arm is exactly fit.
        internal fun fitArm(
            context: PersonalFaceCalibrationContext,
            source: PersonalFaceCalibrationSource,
            neutral: List<CandidateObservationInput>,
            activation: Map<BlendShape, List<CandidateObservationInput>>,
            expiresAtTimestampMs: Long,
            arm: PersonalFaceCalibrationArm,
        ): PersonalFaceCalibration? {
            if (source == PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE && !context.supportsMediaPipeAperture()) {
                return null
            }
            val neutralOnly = arm.enrollment == PersonalFaceCalibrationArm.Enrollment.NEUTRAL_ONLY
            if (neutralOnly && source != PersonalFaceCalibrationSource.ESTIMATOR) return null
            require(neutral.all(context::matches) && activation.values.all { take -> take.all(context::matches) }) {
                "calibration inputs must match the primary face and preprocessing epoch"
            }
            val lastNeutralMs = neutral.lastOrNull()?.identity?.timestampMs ?: return null
            require(neutral.isOrderedAfter(-1L) && activation.values.all { it.isOrderedAfter(lastNeutralMs) }) {
                "calibration takes must be ordered with activation after neutral"
            }
            val lastActivationMs = activation.values.mapNotNull { it.lastOrNull()?.identity?.timestampMs }.maxOrNull()
            val lastEnrollmentMs = when {
                lastActivationMs != null -> lastActivationMs
                neutralOnly -> lastNeutralMs
                else -> return null
            }
            require(expiresAtTimestampMs > lastEnrollmentMs) { "calibration expiry must follow enrollment" }

            val ranges = if (neutralOnly) {
                neutralOnlyRanges(context, neutral, activation.keys)
            } else {
                activationRanges(context, source, neutral, activation)
            }
            return ranges.takeIf { it.isNotEmpty() }?.let {
                PersonalFaceCalibration(context, source, arm, it, lastEnrollmentMs, expiresAtTimestampMs)
            }
        }

        /**
         * Rebuilds a frozen profile from ranges that an earlier [fitArm] produced, bound to [context]. The same
         * source rules as [fitArm] apply, and every range must still be one [fitArm] could have produced: finite,
         * wider than the minimum span and, for estimator coefficients, a baseline inside the declared 0..1 range.
         * Returns null (fail closed) otherwise. Evaluation frames must follow [notBeforeTimestampMs] and precede
         * [expiresAtTimestampMs], exactly as for a fitted profile.
         */
        @Suppress("LongParameterList") // The fitted profile's state, restored field by field.
        internal fun restore(
            context: PersonalFaceCalibrationContext,
            source: PersonalFaceCalibrationSource,
            arm: PersonalFaceCalibrationArm,
            ranges: Map<BlendShape, CalibrationRange>,
            notBeforeTimestampMs: Long,
            expiresAtTimestampMs: Long,
        ): PersonalFaceCalibration? {
            val supported = when {
                source == PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE -> context.supportsMediaPipeAperture() &&
                    arm.enrollment != PersonalFaceCalibrationArm.Enrollment.NEUTRAL_ONLY
                else -> true
            }
            val restorable = supported && rangesAreRestorable(source, ranges)
            return if (restorable && expiresAtTimestampMs > notBeforeTimestampMs) {
                PersonalFaceCalibration(
                    context,
                    source,
                    arm,
                    ranges.toMap(),
                    notBeforeTimestampMs,
                    expiresAtTimestampMs,
                )
            } else {
                null
            }
        }

        /** Whether [ranges] is a non-empty set that [fitArm] could have produced for [source]. */
        internal fun rangesAreRestorable(
            source: PersonalFaceCalibrationSource,
            ranges: Map<BlendShape, CalibrationRange>,
        ): Boolean = ranges.isNotEmpty() && ranges.values.all { it.isRestorable(source) }

        private fun CalibrationRange.isRestorable(source: PersonalFaceCalibrationSource): Boolean =
            neutral.isFinite() && span.isFinite() && span > MIN_SPAN &&
                (source != PersonalFaceCalibrationSource.ESTIMATOR || neutral in 0f..ESTIMATOR_DECLARED_MAXIMUM)

        private fun activationRanges(
            context: PersonalFaceCalibrationContext,
            source: PersonalFaceCalibrationSource,
            neutral: List<CandidateObservationInput>,
            activation: Map<BlendShape, List<CandidateObservationInput>>,
        ): Map<BlendShape, CalibrationRange> = buildMap {
            for ((shape, take) in activation) {
                val neutralRange = neutral.mapNotNull { readChannel(it, source, shape, context) }.sorted()
                val activeRange = take.mapNotNull { readChannel(it, source, shape, context) }.sorted()
                if (neutralRange.size < MIN_SAMPLES || activeRange.size < MIN_SAMPLES) continue
                val baseline = neutralRange[neutralRange.size / 2]
                val span = activeRange[activeRange.size / ACTIVATION_QUANTILE_DIVISOR] - baseline
                if (span > MIN_SPAN) put(shape, CalibrationRange(baseline, span))
            }
        }

        // Same upper-median baseline as the activation arm; the estimator's declared maximum is the upper anchor.
        private fun neutralOnlyRanges(
            context: PersonalFaceCalibrationContext,
            neutral: List<CandidateObservationInput>,
            channels: Set<BlendShape>,
        ): Map<BlendShape, CalibrationRange> {
            val windowEndMs = neutral.first().identity.timestampMs + PersonalFaceCalibrationArm.NEUTRAL_ONLY_WINDOW_MS
            val window = neutral.takeWhile { it.identity.timestampMs < windowEndMs }
            return buildMap {
                for (shape in channels) {
                    val source = PersonalFaceCalibrationSource.ESTIMATOR
                    val neutralRange = window.mapNotNull { readChannel(it, source, shape, context) }.sorted()
                    if (neutralRange.size < MIN_SAMPLES) continue
                    val baseline = neutralRange[neutralRange.size / 2]
                    val span = ESTIMATOR_DECLARED_MAXIMUM - baseline
                    if (span > MIN_SPAN) put(shape, CalibrationRange(baseline, span))
                }
            }
        }

        private fun List<CandidateObservationInput>.isOrderedAfter(start: Long): Boolean {
            var previous = start
            for (input in this) {
                if (input.identity.timestampMs <= previous) return false
                previous = input.identity.timestampMs
            }
            return true
        }

        private fun readChannel(
            input: CandidateObservationInput,
            source: PersonalFaceCalibrationSource,
            shape: BlendShape,
            context: PersonalFaceCalibrationContext,
        ): Float? = when (source) {
            PersonalFaceCalibrationSource.ESTIMATOR -> input.estimator[shape]?.takeIf { it in 0f..1f }
            PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE ->
                context.verifiedApertureModel()?.let { MediaPipeAperture.read(input, shape, it) }
        }

        private const val MIN_SAMPLES = 5
        private const val MIN_SPAN = 0.025f
        private const val ACTIVATION_QUANTILE_DIVISOR = 5
        private const val ESTIMATOR_DECLARED_MAXIMUM = 1f
    }
}
