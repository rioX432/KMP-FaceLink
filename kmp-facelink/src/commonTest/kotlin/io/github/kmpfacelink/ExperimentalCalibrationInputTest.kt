@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.calibration.PersonalFaceCalibration
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource
import io.github.kmpfacelink.experimental.ExperimentalFacePacket
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessingConfig
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.ExperimentalPacketStatus
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.experimental.calibrationInputOrNull
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateObservationSession
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.CandidateSelectionRoute
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceLandmark
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.InferenceRunningMode
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackingContextEpoch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ExperimentalCalibrationInputTest {
    private val epoch = TrackingContextEpoch(
        epochId = 4u,
        sessionInstanceId = SessionInstanceId("arkit-session"),
        estimator = EstimatorArtifact(FaceTrackingBackend.ARKIT, Known("test"), DimensionValue.Unknown),
        platform = PlatformIdentity("synthetic", Known("test"), DimensionValue.Unknown, Known("raw")),
        runningMode = Known(InferenceRunningMode.VIDEO),
        resolvedDelegate = Known("CPU"),
        inputWidth = DimensionValue.NotApplicable,
        inputHeight = DimensionValue.NotApplicable,
        mirroredBeforeInference = Known(false),
        configuredTransforms = emptyList(),
        activeBlendShapes = setOf(LEFT_BLINK),
    )
    private val context = PersonalFaceCalibrationContext(ParticipantEnrollmentBinding("synthetic"), epoch, 0u, "coeff")

    private fun processor() = ExperimentalFaceProcessor(
        ExperimentalFaceProcessingConfig("enroll", ExperimentalProcessingMode.BASELINE),
    )

    private fun arKitFrame(time: Long, value: Float): FaceTrackingData =
        experimentalTestFrame(time, mapOf(LEFT_BLINK to value), epoch = epoch)
            .copy(sourceImageWidth = 0, sourceImageHeight = 0)

    private fun take(proc: ExperimentalFaceProcessor, start: Long, value: Float): List<CandidateObservationInput> =
        List(5) { index ->
            assertNotNull(proc.process(arKitFrame(start + index, value)).calibrationInputOrNull())
        }

    private fun fitFromPackets(): PersonalFaceCalibration {
        val proc = processor()
        return assertNotNull(
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.ESTIMATOR,
                take(proc, 0, 0.2f),
                mapOf(LEFT_BLINK to take(proc, 10, 0.7f)),
                1000,
            ),
        )
    }

    @Test
    fun arKitCoefficientOnlyPacketsEnrollAnEstimatorProfileAndEvaluateIt() {
        val profile = fitFromPackets()
        val factories = profile.producersFor(context)
        val session = CandidateObservationSession(factories)
        val policy = CandidateSelectionPolicy(
            mapOf(LEFT_BLINK to CandidateSelectionRoute(factories.single().descriptor.producerId)),
        )
        val evaluation = assertNotNull(processor().process(arKitFrame(20, 0.45f)).calibrationInputOrNull())
        val receipt = session.observe(evaluation, policy)
        // (0.45 - 0.2) / (0.7 - 0.2)
        assertEquals(0.5f, assertNotNull(receipt.selected[LEFT_BLINK]), 1e-6f)
    }

    @Test
    fun enrollmentInputCarriesRawEstimatorValuesAndIdentityNotSelectedOrPublishedPlanes() {
        val packet = processor().process(arKitFrame(1, 0.3f))
        val input = assertNotNull(packet.calibrationInputOrNull())
        val receipt = assertNotNull(packet.candidateReceipt)
        assertEquals(receipt.identity, input.identity)
        assertEquals(mapOf(LEFT_BLINK to 0.3f), input.estimator)
        assertEquals(DimensionValue.NotApplicable, input.imageGeometry)
        assertEquals(emptyList(), input.landmarks)
    }

    @Test
    fun knownGeometryPacketKeepsRawLandmarksAndSize() {
        val points = listOf(FaceLandmark(0.25f, 0.5f, null))
        val frame = experimentalTestFrame(1, landmarks = points)
        val input = assertNotNull(processor().process(frame).calibrationInputOrNull())
        assertEquals(640, input.sourceImageWidth)
        assertEquals(480, input.sourceImageHeight)
        assertEquals(points, input.landmarks)
    }

    @Test
    fun rejectedAndNoFacePacketsYieldNoEnrollmentInput() {
        val proc = processor()
        val noFace: ExperimentalFacePacket = proc.process(FaceTrackingData.notTracking(5))
        assertEquals(ExperimentalPacketStatus.NO_FACE, noFace.status)
        assertNull(noFace.calibrationInputOrNull())
        assertNotNull(proc.process(arKitFrame(6, 0.1f)).calibrationInputOrNull())
        val duplicate = proc.process(arKitFrame(6, 0.1f))
        assertNull(duplicate.calibrationInputOrNull())
    }

    @Test
    fun coefficientOnlyAndKnownGeometryInputsNeverCrossMatch() {
        val knownInput = CandidateObservationInput(
            CandidateInputIdentity(4u, 0u, 0, 1),
            mapOf(LEFT_BLINK to 0.2f),
            emptyList(),
            640,
            480,
        )
        val proc = processor()
        assertFailsWith<IllegalArgumentException> {
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.ESTIMATOR,
                listOf(knownInput),
                mapOf(LEFT_BLINK to take(proc, 10, 0.7f)),
                1000,
            )
        }
    }

    @Test
    fun apertureStaysUnavailableOnCoefficientOnlyContexts() {
        val proc = processor()
        val result = PersonalFaceCalibration.fit(
            context,
            PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
            take(proc, 0, 0.2f),
            mapOf(BlendShape.EYE_BLINK_LEFT to take(proc, 10, 0.7f)),
            1000,
        )
        assertNull(result)
    }

    @Test
    fun sameCoefficientsFitIdenticallyThroughKnownGeometryAndCoefficientOnlyForms() {
        val knownEpoch = epoch.copy(inputWidth = Known(640), inputHeight = Known(480))
        val knownContext = context.copy(epoch = knownEpoch)
        fun known(time: Long, value: Float) = CandidateObservationInput(
            CandidateInputIdentity(4u, 0u, 0, time),
            mapOf(LEFT_BLINK to value),
            emptyList(),
            640,
            480,
        )
        val knownProfile = assertNotNull(
            PersonalFaceCalibration.fit(
                knownContext,
                PersonalFaceCalibrationSource.ESTIMATOR,
                List(5) { known(it.toLong(), 0.2f) },
                mapOf(LEFT_BLINK to List(5) { known(10L + it, 0.7f) }),
                1000,
            ),
        )
        fun evaluate(
            profile: PersonalFaceCalibration,
            ctx: PersonalFaceCalibrationContext,
            input: CandidateObservationInput
        ) =
            CandidateObservationSession(profile.producersFor(ctx)).observe(input, CandidateSelectionPolicy.DEFAULT_OFF)
                .alternatives.single().value
        val viaCoefficients = evaluate(
            fitFromPackets(),
            context,
            assertNotNull(processor().process(arKitFrame(20, 0.45f)).calibrationInputOrNull()),
        )
        assertEquals(evaluate(knownProfile, knownContext, known(20, 0.45f)), viaCoefficients)
    }
}
