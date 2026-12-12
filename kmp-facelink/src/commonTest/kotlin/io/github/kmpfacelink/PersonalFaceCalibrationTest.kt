@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.calibration.MediaPipeAperture
import io.github.kmpfacelink.calibration.PersonalFaceCalibration
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateObservationProducerFactory
import io.github.kmpfacelink.model.CandidateObservationReceipt
import io.github.kmpfacelink.model.CandidateObservationSession
import io.github.kmpfacelink.model.CandidateReadiness
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.CandidateSelectionRoute
import io.github.kmpfacelink.model.CandidateSelectionSource
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceLandmark
import io.github.kmpfacelink.model.FaceTrackingBackend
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

/** SHA-256 of the inspected Face Landmarker bundle; see MediaPipeFaceMeshContract for its provenance. */
private const val VERIFIED_FACE_LANDMARKER_SHA256 = "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff"

private class ReplayHarness(
    factories: List<CandidateObservationProducerFactory>,
    private val policy: CandidateSelectionPolicy = CandidateSelectionPolicy.DEFAULT_OFF,
) {
    private val session = CandidateObservationSession(factories)

    fun observe(input: CandidateObservationInput): CandidateObservationReceipt = session.observe(input, policy)
}

class PersonalFaceCalibrationTest {
    private val left = BlendShape.EYE_BLINK_LEFT
    private val right = BlendShape.EYE_BLINK_RIGHT
    private val jaw = BlendShape.JAW_OPEN
    private val context = PersonalFaceCalibrationContext(
        enrollment = ParticipantEnrollmentBinding("local-synthetic"),
        epoch = TrackingContextEpoch(
            epochId = 1u,
            sessionInstanceId = SessionInstanceId("synthetic-session"),
            estimator = EstimatorArtifact(
                FaceTrackingBackend.MEDIAPIPE,
                Known("test"),
                Known(VERIFIED_FACE_LANDMARKER_SHA256),
            ),
            platform = PlatformIdentity("synthetic", Known("test"), Known("test"), Known("face")),
            runningMode = Known(InferenceRunningMode.VIDEO),
            resolvedDelegate = Known("CPU"),
            inputWidth = Known(640),
            inputHeight = Known(480),
            mirroredBeforeInference = Known(false),
            configuredTransforms = emptyList(),
            activeBlendShapes = setOf(left, right, jaw),
        ),
        processingRevision = 0u,
        preprocessingId = "synthetic-unmirrored",
    )

    @Test
    fun extractsAnIndependentRangeFromEachExplicitTake() {
        val profile = assertNotNull(estimatorProfile())
        val baseline = ReplayHarness(profile.producersFor(context))
        val sample = frame(20, mapOf(left to 0.45f, right to 0.7f))
        val observations = baseline.observe(sample)
        assertEquals(sample.estimator, observations.selected)
        assertEquals(0.5f, observations.channel(left), 0.0001f)
        assertEquals(0.5f, observations.channel(right), 0.0001f)

        val selected = replay(profile).observe(sample)
        assertEquals(0.5f, assertNotNull(selected.selected[left]), 0.0001f)
        val source = selected.selectionProvenance.first { it.target == left }.source
        assertEquals(CandidateSelectionSource.ALTERNATIVE, source)
        assertEquals(0.45f, selected.estimator[left])
    }

    @Test
    fun rangeDoesNotDriftAcrossHeldExpressionsAndRejectsExpiredOrMismatchedInputs() {
        val profile = assertNotNull(estimatorProfile())
        val session = replay(profile)
        for (time in 20L..90L) {
            assertEquals(1f, session.observe(frame(time, mapOf(left to 0.9f))).channel(left))
        }
        assertEquals(0f, session.observe(frame(91, mapOf(left to 0.2f))).channel(left))
        assertEquals(0.5f, session.observe(frame(92, mapOf(left to 0.45f))).channel(left), 0.0001f)
        val expired = session.observe(frame(100, mapOf(left to 0.6f)))
        assertEquals(0.6f, expired.selected[left])
        assertEquals(CandidateReadiness.REJECTED, expired.alternatives.first { it.proposedTarget == left }.readiness)

        val changedSettings = context.copy(preprocessingId = "different")
        val changedParticipant = context.copy(enrollment = ParticipantEnrollmentBinding("other"))
        val changedSession = context.copy(epoch = context.epoch.copy(sessionInstanceId = SessionInstanceId("other")))
        for (runtime in listOf(changedSettings, changedParticipant, changedSession)) {
            val mismatched = replay(profile, runtime).observe(frame(20, mapOf(left to 0.7f)))
            assertEquals(0.7f, mismatched.selected[left])
            val observation = mismatched.alternatives.first { it.proposedTarget == left }
            assertEquals(CandidateReadiness.REJECTED, observation.readiness)
        }
        val priorTake = replay(profile).observe(frame(12, mapOf(left to 0.7f)))
        assertEquals(0.7f, priorTake.selected[left])
    }

    @Test
    fun apertureAbstainsForOtherBackendsAndForNonMediaPipeLandmarkLayouts() {
        val neutral = List(5) { apertureFrame(it.toLong(), leftGap = 10f, rightGap = 8f, lipGap = 2f) }
        val wink = List(5) { apertureFrame(10L + it, leftGap = 2f, rightGap = 8f, lipGap = 2f) }
        val otherBackend = context.copy(
            epoch = context.epoch.copy(estimator = context.epoch.estimator.copy(family = FaceTrackingBackend.ONNX)),
        )
        assertNull(
            PersonalFaceCalibration.fit(
                otherBackend,
                PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
                neutral,
                mapOf(left to wink),
                100,
            ),
        )
        val shortLayout = neutral.map { frame(it.identity.timestampMs, landmarks = it.landmarks.take(68)) }
        val shortWink = wink.map { frame(it.identity.timestampMs, landmarks = it.landmarks.take(68)) }
        assertNull(
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
                shortLayout,
                mapOf(left to shortWink),
                100,
            ),
        )
    }

    @Test
    fun missingConstantOrInvalidSignalsDoNotCreateAProfileOrSelectedValue() {
        val neutral = List(5) { frame(it.toLong(), mapOf(left to 0f)) }
        val activation = List(5) { frame(10L + it, mapOf(left to 0f, right to 0.7f)) }
        assertNull(
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.ESTIMATOR,
                neutral,
                mapOf(left to activation, right to activation),
                100,
            ),
        )
        val missing = replay(assertNotNull(estimatorProfile())).observe(frame(20))
        assertEquals(emptyMap(), missing.selected)
        assertEquals(CandidateReadiness.MISSING_INPUT, missing.alternatives.first().readiness)
        val invalid = replay(assertNotNull(estimatorProfile())).observe(frame(20, mapOf(left to Float.NaN)))
        assertEquals(CandidateReadiness.MISSING_INPUT, invalid.alternatives.first().readiness)
        assertFailsWith<IllegalArgumentException> {
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.ESTIMATOR,
                neutral.reversed(),
                mapOf(left to activation),
                100,
            )
        }
    }

    @Test
    fun geometryUsesPixelAspectAndKeepsTheSidesDistinct() {
        val neutral = List(5) { apertureFrame(it.toLong(), leftGap = 10f, rightGap = 8f, lipGap = 2f) }
        val wink = List(5) { apertureFrame(10L + it, leftGap = 2f, rightGap = 8f, lipGap = 2f) }
        val jawOpen = List(5) { apertureFrame(15L + it, leftGap = 10f, rightGap = 8f, lipGap = 18f) }
        val activation = mapOf(left to wink, right to wink, jaw to jawOpen)
        val profile = assertNotNull(
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
                neutral,
                activation,
                100,
            ),
        )
        val session = replay(profile)
        val apertureSample = apertureFrame(30, leftGap = 6f, rightGap = 8f, lipGap = 10f)
        val output = session.observe(apertureSample)
        assertEquals(0.5f, output.channel(left), 0.0001f)
        assertEquals(0.5f, output.channel(jaw), 0.0001f)
        assertNull(output.selected[right])
        assertEquals(emptyMap(), session.observe(frame(31)).selected)
        val widerImage = CandidateObservationInput(
            apertureSample.identity,
            apertureSample.estimator,
            apertureSample.landmarks.map { it.copy(x = it.x / 2f) },
            1280,
            480,
        )
        val model = assertNotNull(context.verifiedApertureModel())
        val aperture = assertNotNull(MediaPipeAperture.read(apertureSample, left, model))
        assertEquals(aperture, assertNotNull(MediaPipeAperture.read(widerImage, left, model)), 0.0001f)
        val mirrored = context.copy(epoch = context.epoch.copy(mirroredBeforeInference = Known(true)))
        assertNull(
            PersonalFaceCalibration.fit(
                mirrored,
                PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
                neutral,
                activation,
                100,
            ),
        )
    }

    @Test
    fun apertureFailsClosedOutsideTheVerifiedModelContract() {
        val neutral = List(5) { apertureFrame(it.toLong(), leftGap = 10f, rightGap = 8f, lipGap = 2f) }
        val wink = List(5) { apertureFrame(10L + it, leftGap = 2f, rightGap = 8f, lipGap = 2f) }
        fun fitIn(runtime: PersonalFaceCalibrationContext) = PersonalFaceCalibration.fit(
            runtime,
            PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
            neutral,
            mapOf(left to wink),
            100,
        )
        fun withHash(hash: DimensionValue<String>) = context.copy(
            epoch = context.epoch.copy(estimator = context.epoch.estimator.copy(modelSha256 = hash)),
        )
        assertNotNull(fitIn(context), "the verified model with an unmirrored, known-size input is the positive case")
        assertNotNull(fitIn(withHash(Known(VERIFIED_FACE_LANDMARKER_SHA256.uppercase()))), "hex case is not identity")

        // Unknown or unreported models: a 478-point layout alone must not enable the readout.
        assertNull(fitIn(withHash(Known("a".repeat(64)))), "unknown model hash")
        assertNull(fitIn(withHash(DimensionValue.Unknown)), "unreported model hash")
        assertNull(fitIn(withHash(DimensionValue.NotApplicable)), "model hash not applicable")

        // Preprocessing contract: unmirrored input with known geometry.
        for (mirroring in listOf(Known(true), DimensionValue.Unknown)) {
            val mirrored = context.copy(epoch = context.epoch.copy(mirroredBeforeInference = mirroring))
            assertNull(fitIn(mirrored), "mirroring $mirroring")
        }
        val unknownGeometry = context.copy(
            epoch = context.epoch.copy(inputWidth = DimensionValue.Unknown, inputHeight = DimensionValue.Unknown),
        )
        assertNull(fitIn(unknownGeometry), "unknown input geometry")
        val mirroredContext = context.copy(epoch = context.epoch.copy(mirroredBeforeInference = Known(true)))
        assertNull(mirroredContext.verifiedApertureModel())
    }

    @Test
    fun apertureAbstainsForCoefficientOnlyInputEvenOnTheVerifiedModel() {
        val coefficientOnly = context.copy(
            epoch = context.epoch.copy(
                inputWidth = DimensionValue.NotApplicable,
                inputHeight = DimensionValue.NotApplicable,
            ),
        )
        fun coefficients(time: Long, value: Float) =
            CandidateObservationInput(CandidateInputIdentity(1u, 0u, 0, time), mapOf(left to value))
        assertNull(
            PersonalFaceCalibration.fit(
                coefficientOnly,
                PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
                List(5) { coefficients(it.toLong(), 0.1f) },
                mapOf(left to List(5) { coefficients(10L + it, 0.9f) }),
                100,
            ),
        )
        val model = assertNotNull(context.verifiedApertureModel())
        assertNull(MediaPipeAperture.read(coefficients(1, 0.5f), left, model))
    }

    @Test
    fun apertureRequiresTheVerifiedLandmarkCountAtFitAndAtReplay() {
        val neutral = List(5) { apertureFrame(it.toLong(), leftGap = 10f, rightGap = 8f, lipGap = 2f) }
        val wink = List(5) { apertureFrame(10L + it, leftGap = 2f, rightGap = 8f, lipGap = 2f) }
        val model = assertNotNull(context.verifiedApertureModel())
        val sample = apertureFrame(30, leftGap = 6f, rightGap = 8f, lipGap = 10f)
        // 468 is the legacy Face Mesh layout without iris points; 479 is any other count. Both abstain.
        for (count in listOf(468, 479)) {
            val padding = List(maxOf(0, count - 478)) { FaceLandmark(0.5f, 0.5f, null) }
            val resized = frame(30, landmarks = sample.landmarks.take(count) + padding)
            assertEquals(count, resized.landmarks.size)
            assertNull(MediaPipeAperture.read(resized, left, model), "$count landmarks")
        }
        val profile = assertNotNull(
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
                neutral,
                mapOf(left to wink),
                100,
            ),
        )
        val replayed = replay(profile).observe(frame(31, landmarks = sample.landmarks.take(468)))
        val observation = replayed.alternatives.first { it.proposedTarget == left }
        assertEquals(CandidateReadiness.MISSING_INPUT, observation.readiness)
        assertNull(replayed.selected[left])
    }

    private fun estimatorProfile(): PersonalFaceCalibration? {
        val neutral = List(5) { i -> frame(i.toLong(), mapOf(left to if (i == 4) 0.95f else 0.2f, right to 0.55f)) }
        val leftActivation = List(5) { i -> frame(10L + i, mapOf(left to if (i == 0) 0.3f else 0.7f)) }
        val rightActivation = List(5) { i -> frame(10L + i, mapOf(right to 0.85f)) }
        return PersonalFaceCalibration.fit(
            context,
            PersonalFaceCalibrationSource.ESTIMATOR,
            neutral,
            mapOf(left to leftActivation, right to rightActivation),
            100,
        )
    }

    private fun replay(
        profile: PersonalFaceCalibration,
        runtime: PersonalFaceCalibrationContext = context,
    ): ReplayHarness {
        val factories = profile.producersFor(runtime)
        val selection = factories.associate { factory ->
            val target = assertNotNull(factory.descriptor.proposedTarget)
            target to CandidateSelectionRoute(factory.descriptor.producerId)
        }
        return ReplayHarness(factories, CandidateSelectionPolicy(selection))
    }

    private fun CandidateObservationReceipt.channel(shape: BlendShape): Float =
        assertNotNull(alternatives.first { it.proposedTarget == shape }.value)

    private fun frame(
        time: Long,
        values: Map<BlendShape, Float> = emptyMap(),
        landmarks: List<FaceLandmark> = emptyList(),
    ) = CandidateObservationInput(CandidateInputIdentity(1u, 0u, 0, time), values, landmarks, 640, 480)

    private fun apertureFrame(time: Long, leftGap: Float, rightGap: Float, lipGap: Float): CandidateObservationInput {
        val points = MutableList(478) { FaceLandmark(0f, 0f, null) }
        fun point(index: Int, x: Float, y: Float) {
            points[index] = FaceLandmark(x / 640, y / 480, null)
        }
        point(263, 370f, 100f)
        point(362, 330f, 100f)
        point(33, 250f, 100f)
        point(133, 290f, 100f)
        for ((upper, lower) in listOf(387 to 373, 385 to 380)) {
            point(upper, 350f, 100f)
            point(lower, 350f, 100f + leftGap)
        }
        for ((upper, lower) in listOf(160 to 144, 158 to 153)) {
            point(upper, 270f, 100f)
            point(lower, 270f, 100f + rightGap)
        }
        point(61, 290f, 180f)
        point(291, 330f, 180f)
        point(13, 310f, 180f)
        point(14, 310f, 180f + lipGap)
        return frame(time, landmarks = points)
    }
}
