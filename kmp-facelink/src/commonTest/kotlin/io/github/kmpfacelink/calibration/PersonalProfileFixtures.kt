@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.InferenceRunningMode
import io.github.kmpfacelink.model.ParticipantCalibrationClock
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackingContextEpoch
import io.github.kmpfacelink.model.TransformSpec
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Synthetic fixtures for the personal-profile lifecycle tests. No face data; every value is hand-checkable. */
internal object PersonalProfileFixtures {
    /** SHA-256 of the inspected Face Landmarker bundle; see MediaPipeFaceMeshContract for its provenance. */
    const val MODEL_SHA256 = "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff"
    const val OTHER_MODEL_SHA256 = "0000000000000000000000000000000000000000000000000000000000000001"
    const val ENROLLMENT = "local-synthetic-a"
    const val TTL_MS = 86_400_000L
    const val START_EPOCH_MS = 1_700_000_000_000L
    const val TAKE_FRAMES = 10
    const val FRAME_MS = 33L

    val left = BlendShape.EYE_BLINK_LEFT
    val right = BlendShape.EYE_BLINK_RIGHT
    val jaw = BlendShape.JAW_OPEN
    val channels = setOf(left, right, jaw)

    class MutableClock(var now: Long = START_EPOCH_MS) : ParticipantCalibrationClock {
        override fun nowEpochMs(): Long = now
    }

    @Suppress("LongParameterList") // Every argument is one context dimension a test varies.
    fun epoch(
        session: String = "synthetic-session-1",
        epochId: ULong = 1u,
        model: DimensionValue<String> = Known(MODEL_SHA256),
        mirrored: DimensionValue<Boolean> = Known(false),
        width: DimensionValue<Int> = Known(WIDTH),
        height: DimensionValue<Int> = Known(HEIGHT),
        transforms: List<TransformSpec> = emptyList(),
    ) = TrackingContextEpoch(
        epochId = epochId,
        sessionInstanceId = SessionInstanceId(session),
        estimator = EstimatorArtifact(FaceTrackingBackend.MEDIAPIPE, Known("test"), model),
        platform = PlatformIdentity("synthetic", Known("test"), Known("test"), Known("face")),
        runningMode = Known(InferenceRunningMode.VIDEO),
        resolvedDelegate = Known("CPU"),
        inputWidth = width,
        inputHeight = height,
        mirroredBeforeInference = mirrored,
        configuredTransforms = transforms,
        activeBlendShapes = channels,
    )

    fun context(
        epoch: TrackingContextEpoch = epoch(),
        enrollment: String = ENROLLMENT,
        preprocessing: String = "synthetic-raw-v1",
    ) = PersonalFaceCalibrationContext(ParticipantEnrollmentBinding(enrollment), epoch, 0u, preprocessing)

    fun input(
        epoch: TrackingContextEpoch,
        timestampMs: Long,
        values: Map<BlendShape, Float>,
    ): CandidateObservationInput {
        val identity = CandidateInputIdentity(epoch.epochId, 0u, 0, timestampMs)
        val width = (epoch.inputWidth as? Known)?.value ?: return CandidateObservationInput(identity, values)
        val height = (epoch.inputHeight as Known).value
        return CandidateObservationInput(identity, values, emptyList(), width, height)
    }

    fun face(epoch: TrackingContextEpoch, timestampMs: Long, values: Map<BlendShape, Float>) =
        PersonalProfileObservation.Face(epoch, input(epoch, timestampMs, values))

    fun begin(lifecycle: PersonalProfileLifecycle, context: PersonalFaceCalibrationContext): PersonalProfileRefusal? =
        lifecycle.beginEnrollment(
            context,
            PersonalFaceCalibrationSource.ESTIMATOR,
            PersonalFaceCalibrationArm.DEFAULT,
            channels,
        )

    fun refusal(result: PersonalProfileCommitResult): PersonalProfileRefusal =
        assertIs<PersonalProfileCommitResult.Refused>(result).reason

    fun lifecycle(clock: MutableClock = MutableClock()) =
        PersonalProfileLifecycle(clock, TTL_MS).also { it.optIn() }

    /** Offers [frames] identical frames from [startMs] and asserts each is accepted. */
    fun offerTake(
        enrollment: PersonalProfileEnrollment,
        startMs: Long,
        values: Map<BlendShape, Float>,
        frames: Int = TAKE_FRAMES,
    ) {
        repeat(frames) { index ->
            val offer = enrollment.offer(face(enrollment.context.epoch, startMs + index * FRAME_MS, values))
            assertEquals(PersonalProfileOffer.ACCEPTED, offer)
        }
        enrollment.endTake()
    }

    /**
     * Enrolls neutral (each channel at its [neutral] value) then one activation take per channel reaching [active],
     * starting at [startMs], and commits.
     */
    fun enroll(
        lifecycle: PersonalProfileLifecycle,
        context: PersonalFaceCalibrationContext = context(),
        neutral: Map<BlendShape, Float> = mapOf(left to 0.1f, right to 0.2f, jaw to 0.05f),
        active: Map<BlendShape, Float> = mapOf(left to 0.6f, right to 0.8f, jaw to 0.55f),
        arm: PersonalFaceCalibrationArm = PersonalFaceCalibrationArm.DEFAULT,
        startMs: Long = 0L,
    ): PersonalProfileCommitResult {
        assertEquals(null, lifecycle.beginEnrollment(context, PersonalFaceCalibrationSource.ESTIMATOR, arm, channels))
        val enrollment = requireNotNull(lifecycle.enrollment)
        assertEquals(null, enrollment.beginNeutral())
        offerTake(enrollment, startMs, neutral)
        var time = startMs + TAKE_GAP_MS
        for (shape in channels) {
            assertEquals(null, enrollment.beginActivation(shape))
            offerTake(enrollment, time, neutral + (shape to active.getValue(shape)))
            time += TAKE_GAP_MS
        }
        return lifecycle.commit()
    }

    fun committed(result: PersonalProfileCommitResult): PersonalProfileCommitResult.Committed = assertIs(result)

    /** Bit patterns of a value map, so equality is exact rather than tolerance-based. */
    fun bits(values: Map<BlendShape, Float>): Map<BlendShape, Int> = values.mapValues { it.value.toRawBits() }

    const val WIDTH = 640
    const val HEIGHT = 480
    const val TAKE_GAP_MS = 1_000L
    const val EVALUATION_MS = 100_000L
}
