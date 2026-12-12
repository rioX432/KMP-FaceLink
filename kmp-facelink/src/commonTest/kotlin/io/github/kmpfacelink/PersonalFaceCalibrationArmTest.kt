@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.calibration.PersonalFaceCalibration
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationArm
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationArm.Enrollment
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationArm.Mapping
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateObservationReceipt
import io.github.kmpfacelink.model.CandidateObservationSession
import io.github.kmpfacelink.model.CandidateReadiness
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceLandmark
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.InferenceRunningMode
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackingContextEpoch
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SHA-256 of the inspected Face Landmarker bundle; see MediaPipeFaceMeshContract for its provenance. */
private const val ARM_TEST_FACE_LANDMARKER_SHA256 = "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff"
private const val TOLERANCE = 0.0001f
private const val EXPIRY_MS = 100_000L

/**
 * Synthetic comparison of the personal-calibration arms: the existing neutral+activation linear default, a power-curve
 * mapping and a short neutral-only enrollment. No real face data; every value is hand-checkable.
 */
class PersonalFaceCalibrationArmTest {
    private val left = BlendShape.EYE_BLINK_LEFT
    private val right = BlendShape.EYE_BLINK_RIGHT
    private val puff = BlendShape.CHEEK_PUFF
    private val context = PersonalFaceCalibrationContext(
        enrollment = ParticipantEnrollmentBinding("local-synthetic"),
        epoch = TrackingContextEpoch(
            epochId = 1u,
            sessionInstanceId = SessionInstanceId("synthetic-session"),
            estimator = EstimatorArtifact(
                FaceTrackingBackend.MEDIAPIPE,
                Known("test"),
                Known(ARM_TEST_FACE_LANDMARKER_SHA256),
            ),
            platform = PlatformIdentity("synthetic", Known("test"), Known("test"), Known("face")),
            runningMode = Known(InferenceRunningMode.VIDEO),
            resolvedDelegate = Known("CPU"),
            inputWidth = Known(640),
            inputHeight = Known(480),
            mirroredBeforeInference = Known(false),
            configuredTransforms = emptyList(),
            activeBlendShapes = setOf(left, right, puff),
        ),
        processingRevision = 0u,
        preprocessingId = "synthetic-unmirrored",
    )

    private val squareRoot = Mapping.PowerCurve(SQUARE_ROOT_PERMILLE)
    private val square = Mapping.PowerCurve(SQUARE_PERMILLE)
    private val arms = listOf(
        PersonalFaceCalibrationArm.DEFAULT,
        PersonalFaceCalibrationArm(Enrollment.NEUTRAL_AND_ACTIVATION, squareRoot),
        PersonalFaceCalibrationArm(Enrollment.NEUTRAL_AND_ACTIVATION, square),
        PersonalFaceCalibrationArm(Enrollment.NEUTRAL_ONLY, Mapping.Linear),
        PersonalFaceCalibrationArm(Enrollment.NEUTRAL_ONLY, squareRoot),
    )

    @Test
    fun defaultArmIsThePublicFitWithUnchangedIdentityAndValues() {
        // Arrange
        val neutral = take(0, mapOf(left to 0.1f))
        val activation = mapOf(left to take(ACTIVATION_START_MS, mapOf(left to 0.6f)))

        // Act
        val public = assertNotNull(fit(neutral, activation))
        val viaArm = assertNotNull(fit(neutral, activation, PersonalFaceCalibrationArm.DEFAULT))

        // Assert
        val descriptor = public.producersFor(context).single().descriptor
        assertEquals("personal-calibration:estimator-neutral:eyeBlinkLeft", descriptor.producerId)
        assertEquals("personal-calibration-linear/v1", descriptor.implementationRevision)
        val armDescriptor = viaArm.producersFor(context).single().descriptor
        assertEquals(descriptor.producerId, armDescriptor.producerId)
        assertEquals(descriptor.implementationRevision, armDescriptor.implementationRevision)
        assertEquals(descriptor.semanticId, armDescriptor.semanticId)
        for (step in 0..STEPS) {
            val sample = frame(EVALUATION_MS + step, mapOf(left to step / STEPS.toFloat()))
            assertEquals(valueOf(public, sample, left), valueOf(viaArm, sample, left))
        }
    }

    @Test
    fun everyArmCarriesItsOwnProducerIdAndImplementationRevision() {
        // Arrange
        val neutral = take(0, mapOf(left to 0.1f))
        val activation = mapOf(left to take(ACTIVATION_START_MS, mapOf(left to 0.6f)))

        // Act
        val descriptors = arms.map { arm -> assertNotNull(fit(neutral, activation, arm)) }
            .map { it.producersFor(context).single().descriptor }

        // Assert
        assertEquals(
            listOf(
                "personal-calibration:estimator-neutral:eyeBlinkLeft",
                "personal-calibration-power-e500:estimator-neutral:eyeBlinkLeft",
                "personal-calibration-power-e2000:estimator-neutral:eyeBlinkLeft",
                "personal-calibration-neutral-only:estimator-neutral:eyeBlinkLeft",
                "personal-calibration-neutral-only-power-e500:estimator-neutral:eyeBlinkLeft",
            ),
            descriptors.map { it.producerId },
        )
        assertEquals(
            listOf(
                "personal-calibration-linear/v1",
                "personal-calibration-power/v1",
                "personal-calibration-power/v1",
                "personal-calibration-neutral-only-linear/v1",
                "personal-calibration-neutral-only-power/v1",
            ),
            descriptors.map { it.implementationRevision },
        )
        // All arms can run side by side in one replay session without id collisions.
        val factories = arms.flatMap { arm -> assertNotNull(fit(neutral, activation, arm)).producersFor(context) }
        val receipt = CandidateObservationSession(factories)
            .observe(frame(EVALUATION_MS, mapOf(left to 0.35f)), CandidateSelectionPolicy.DEFAULT_OFF)
        assertEquals(arms.size, receipt.alternatives.size)
    }

    @Test
    fun powerCurveIsMonotonicBoundedAndKeepsBothAnchors() {
        // Arrange
        val neutral = take(0, mapOf(left to 0.2f))
        val activation = mapOf(left to take(ACTIVATION_START_MS, mapOf(left to 0.6f)))
        val linear = assertNotNull(fit(neutral, activation))
        val curves = listOf(squareRoot, square, Mapping.PowerCurve(IDENTITY_PERMILLE)).associateWith { mapping ->
            val arm = PersonalFaceCalibrationArm(Enrollment.NEUTRAL_AND_ACTIVATION, mapping)
            assertNotNull(fit(neutral, activation, arm))
        }

        for ((mapping, profile) in curves) {
            // Act
            val outputs = (0..STEPS).map { step ->
                val sample = frame(EVALUATION_MS + step, mapOf(left to step / STEPS.toFloat()))
                valueOf(linear, sample, left) to valueOf(profile, sample, left)
            }

            // Assert
            val exponent = mapping.exponentPermille / PERMILLE
            assertTrue(outputs.all { (_, mapped) -> mapped in 0f..1f }, "bounded for $mapping")
            assertTrue(outputs.zipWithNext().all { (a, b) -> b.second >= a.second }, "monotonic for $mapping")
            for ((reference, mapped) in outputs) assertEquals(reference.pow(exponent), mapped, TOLERANCE)
            assertEquals(0f, valueAt(profile, 0.2f, left), "baseline maps to 0 for $mapping")
            assertEquals(1f, valueAt(profile, 0.6f, left), TOLERANCE, "upper anchor maps to 1 for $mapping")
        }
        assertFailsWith<IllegalArgumentException> { Mapping.PowerCurve(0) }
        val tooSteep = PersonalFaceCalibrationArm.MAX_EXPONENT_PERMILLE + 1
        assertFailsWith<IllegalArgumentException> { Mapping.PowerCurve(tooSteep) }
    }

    @Test
    fun neutralOnlyFitsTheShortWindowAgainstTheEstimatorMaximumAndIgnoresActivationValues() {
        // Arrange: 0.2 for the first second of neutral, then a drift to 0.6 that the short window must not see.
        val neutral = (0 until LONG_NEUTRAL_FRAMES).map { i ->
            val time = i * FRAME_MS
            frame(time, mapOf(left to if (time < PersonalFaceCalibrationArm.NEUTRAL_ONLY_WINDOW_MS) 0.2f else 0.6f))
        }
        val arm = PersonalFaceCalibrationArm(Enrollment.NEUTRAL_ONLY, Mapping.Linear)
        val afterNeutral = neutral.last().identity.timestampMs + FRAME_MS

        // Act
        val withoutActivation = assertNotNull(fit(neutral, mapOf(left to emptyList()), arm))
        val withActivation = assertNotNull(fit(neutral, mapOf(left to take(afterNeutral, mapOf(left to 0.3f))), arm))

        // Assert: baseline 0.2, span 1 - 0.2.
        assertEquals(0.5f, valueAt(withoutActivation, 0.6f, left), TOLERANCE)
        assertEquals(0f, valueAt(withoutActivation, 0.2f, left))
        assertEquals(1f, valueAt(withoutActivation, 1f, left), TOLERANCE)
        for (raw in listOf(0.1f, 0.4f, 0.9f)) {
            assertEquals(valueAt(withoutActivation, raw, left), valueAt(withActivation, raw, left))
        }
        // The evaluation window opens only after every supplied enrollment frame, as for the default arm.
        val duringActivation = observe(withActivation, frame(afterNeutral + 2, mapOf(left to 0.6f)))
        assertEquals(CandidateReadiness.REJECTED, duringActivation.alternatives.single().readiness)
    }

    @Test
    fun neutralOnlyAbstainsForApertureGeometryBecauseItHasNoDeclaredMaximum() {
        // Arrange
        val landmarks = List(LANDMARKS) { FaceLandmark(0.5f, 0.5f, null) }
        val neutral = List(MIN_SAMPLES) { frame(it.toLong(), landmarks = landmarks) }

        // Act
        val profile = PersonalFaceCalibration.fitArm(
            context,
            PersonalFaceCalibrationSource.MEDIAPIPE_APERTURE,
            neutral,
            mapOf(left to emptyList()),
            EXPIRY_MS,
            PersonalFaceCalibrationArm(Enrollment.NEUTRAL_ONLY, Mapping.Linear),
        )

        // Assert
        assertNull(profile)
    }

    @Test
    fun asymmetricSidesKeepIndependentRangesInEveryArm() {
        // Arrange: left rests at 0.1 and reaches 0.5; right rests at 0.3 and reaches 0.9.
        val neutral = take(0, mapOf(left to 0.1f, right to 0.3f))
        val activation = mapOf(
            left to take(ACTIVATION_START_MS, mapOf(left to 0.5f, right to 0.3f)),
            right to take(ACTIVATION_START_MS, mapOf(left to 0.1f, right to 0.9f)),
        )
        val expectedLinear = mapOf(
            Enrollment.NEUTRAL_AND_ACTIVATION to (0.5f to 0.5f),
            Enrollment.NEUTRAL_ONLY to ((0.3f - 0.1f) / 0.9f to (0.6f - 0.3f) / 0.7f),
        )

        for (arm in arms) {
            // Act
            val profile = assertNotNull(fit(neutral, activation, arm))
            val receipt = observe(profile, frame(EVALUATION_MS, mapOf(left to 0.3f, right to 0.6f)))

            // Assert
            val (leftLinear, rightLinear) = assertNotNull(expectedLinear[arm.enrollment])
            assertEquals(arm.mapping.reference(leftLinear), receipt.value(left), TOLERANCE, "left for $arm")
            assertEquals(arm.mapping.reference(rightLinear), receipt.value(right), TOLERANCE, "right for $arm")
        }
    }

    @Test
    fun singleFrameOutliersDoNotMoveTheBaselineOrSpanInAnyArm() {
        // Arrange: one blink spike inside neutral and one dropout inside the activation take.
        val neutral = List(MIN_SAMPLES) { i -> frame(i * FRAME_MS, mapOf(left to if (i == 2) 0.95f else 0.2f)) }
        val activation = List(MIN_SAMPLES) { i ->
            frame(ACTIVATION_START_MS + i, mapOf(left to if (i == 0) 0f else 0.6f))
        }
        val clean = take(0, mapOf(left to 0.2f))
        val cleanActivation = take(ACTIVATION_START_MS, mapOf(left to 0.6f))

        for (arm in arms) {
            // Act
            val noisy = assertNotNull(fit(neutral, mapOf(left to activation), arm))
            val reference = assertNotNull(fit(clean, mapOf(left to cleanActivation), arm))

            // Assert
            for (raw in listOf(0.2f, 0.35f, 0.6f, 0.9f)) {
                assertEquals(valueAt(reference, raw, left), valueAt(noisy, raw, left), "raw $raw for $arm")
            }
        }
    }

    @Test
    fun prolongedPuffDuringEvaluationNeverAdaptsAnyFrozenProfile() {
        // Arrange
        val neutral = take(0, mapOf(puff to 0.05f))
        val activation = mapOf(puff to take(ACTIVATION_START_MS, mapOf(puff to 0.65f)))

        for (arm in arms) {
            val profile = assertNotNull(fit(neutral, activation, arm))
            val session = session(profile)
            fun puffAt(time: Long, raw: Float) =
                session.observe(frame(time, mapOf(puff to raw)), CandidateSelectionPolicy.DEFAULT_OFF).value(puff)
            val before = puffAt(EVALUATION_MS, 0.5f)

            // Act: a minute-long held puff at 30 fps.
            val held = (1..HELD_FRAMES).map { i -> puffAt(EVALUATION_MS + i * FRAME_MS, 0.5f) }
            val afterTime = EVALUATION_MS + (HELD_FRAMES + 1) * FRAME_MS
            val after = puffAt(afterTime, 0.5f)
            val release = puffAt(afterTime + FRAME_MS, 0.05f)

            // Assert
            assertTrue(held.all { it == before }, "held output constant for $arm")
            assertEquals(before, after, "no drift for $arm")
            assertEquals(0f, release, "neutral still maps to 0 for $arm")
        }
    }

    @Test
    fun puffHeldThroughNeutralIsAbsorbedByNeutralOnlyButYieldsNoRangeWithActivation() {
        // Arrange: the person holds the puff for the whole neutral take, then "activates" at the same level.
        val neutral = take(0, mapOf(puff to 0.8f))
        val activation = mapOf(puff to take(ACTIVATION_START_MS, mapOf(puff to 0.8f)))

        // Act
        val withActivation = fit(neutral, activation, PersonalFaceCalibrationArm.DEFAULT)
        val neutralOnly = assertNotNull(
            fit(neutral, activation, PersonalFaceCalibrationArm(Enrollment.NEUTRAL_ONLY, Mapping.Linear)),
        )

        // Assert: activation enrollment refuses a span it cannot see; neutral-only reads the held puff as rest.
        assertNull(withActivation)
        assertEquals(0f, valueAt(neutralOnly, 0.8f, puff))
    }

    @Test
    fun incompleteEnrollmentYieldsNoProfileForTheArmsThatNeedIt() {
        // Arrange
        val shortNeutral = take(0, mapOf(left to 0.1f), frames = MIN_SAMPLES - 1)
        val neutral = take(0, mapOf(left to 0.1f))
        val shortActivation = mapOf(left to take(ACTIVATION_START_MS, mapOf(left to 0.6f), frames = MIN_SAMPLES - 1))
        val noActivation = mapOf(left to emptyList<CandidateObservationInput>())
        // Five neutral frames over two seconds: only three fall inside the short window.
        val sparseNeutral = List(MIN_SAMPLES) { i -> frame(i * SPARSE_FRAME_MS, mapOf(left to 0.1f)) }

        for (arm in arms) {
            val neutralOnly = arm.enrollment == Enrollment.NEUTRAL_ONLY

            // Act / Assert
            assertNull(fit(shortNeutral, shortActivation, arm), "short neutral for $arm")
            assertNull(fit(emptyList(), noActivation, arm), "no neutral for $arm")
            assertEquals(neutralOnly, fit(neutral, shortActivation, arm) != null, "short activation for $arm")
            assertEquals(neutralOnly, fit(neutral, noActivation, arm) != null, "no activation for $arm")
            if (neutralOnly) assertNull(fit(sparseNeutral, noActivation, arm), "sparse short window for $arm")
        }
    }

    @Test
    fun constantZeroOrAbsentInputNeverBecomesARecoveredExpression() {
        // Arrange
        val neutral = take(0, mapOf(left to 0f))
        val activation = mapOf(left to take(ACTIVATION_START_MS, mapOf(left to 0f)))

        for (arm in arms) {
            // Act
            val profile = fit(neutral, activation, arm)

            // Assert
            if (arm.enrollment == Enrollment.NEUTRAL_AND_ACTIVATION) {
                assertNull(profile, "flat activation yields no range for $arm")
                continue
            }
            val fitted = assertNotNull(profile)
            assertEquals(0f, valueAt(fitted, 0f, left), "zero input stays zero for $arm")
            val absent = observe(fitted, frame(EVALUATION_MS))
            assertEquals(CandidateReadiness.MISSING_INPUT, absent.alternatives.single().readiness, "absent for $arm")
            assertNull(absent.alternatives.single().value)
        }
    }

    @Test
    fun refittingTheSameTakesReproducesIdenticalReceiptsInEveryArm() {
        // Arrange
        val neutral = List(MIN_SAMPLES * 2) { i -> frame(i * FRAME_MS, mapOf(left to 0.1f + i * 0.01f)) }
        val activation = mapOf(
            left to List(MIN_SAMPLES * 2) { i -> frame(ACTIVATION_START_MS + i, mapOf(left to 0.5f + i * 0.02f)) },
        )
        val evaluation = (0..STEPS).map { frame(EVALUATION_MS + it, mapOf(left to it / STEPS.toFloat())) }

        for (arm in arms) {
            // Act
            val first = assertNotNull(fit(neutral, activation, arm))
            val second = assertNotNull(fit(neutral, activation, arm))
            val firstSession = session(first)
            val secondSession = session(second)

            // Assert
            for (sample in evaluation) {
                assertEquals(
                    firstSession.observe(sample, CandidateSelectionPolicy.DEFAULT_OFF).fingerprint(),
                    secondSession.observe(sample, CandidateSelectionPolicy.DEFAULT_OFF).fingerprint(),
                    "receipts for $arm",
                )
            }
        }
    }

    private fun Mapping.reference(linear: Float): Float = when (this) {
        Mapping.Linear -> linear
        is Mapping.PowerCurve -> linear.pow(exponentPermille / PERMILLE)
    }

    private fun fit(
        neutral: List<CandidateObservationInput>,
        activation: Map<BlendShape, List<CandidateObservationInput>>,
        arm: PersonalFaceCalibrationArm? = null,
    ): PersonalFaceCalibration? = if (arm == null) {
        PersonalFaceCalibration.fit(context, PersonalFaceCalibrationSource.ESTIMATOR, neutral, activation, EXPIRY_MS)
    } else {
        PersonalFaceCalibration.fitArm(
            context,
            PersonalFaceCalibrationSource.ESTIMATOR,
            neutral,
            activation,
            EXPIRY_MS,
            arm,
        )
    }

    private fun session(profile: PersonalFaceCalibration) = CandidateObservationSession(profile.producersFor(context))

    private fun observe(
        profile: PersonalFaceCalibration,
        input: CandidateObservationInput,
    ): CandidateObservationReceipt = session(profile).observe(input, CandidateSelectionPolicy.DEFAULT_OFF)

    private fun valueOf(profile: PersonalFaceCalibration, input: CandidateObservationInput, shape: BlendShape): Float =
        observe(profile, input).value(shape)

    private fun valueAt(profile: PersonalFaceCalibration, raw: Float, shape: BlendShape): Float =
        valueOf(profile, frame(EVALUATION_MS, mapOf(shape to raw)), shape)

    private fun CandidateObservationReceipt.fingerprint(): List<List<Any?>> = alternatives.map {
        listOf(it.producerId, it.implementationRevision, it.value?.toRawBits(), it.readiness, it.reason)
    }

    private fun CandidateObservationReceipt.value(shape: BlendShape): Float =
        assertNotNull(alternatives.first { it.proposedTarget == shape }.value)

    private fun take(
        startMs: Long,
        values: Map<BlendShape, Float>,
        frames: Int = MIN_SAMPLES,
    ): List<CandidateObservationInput> = List(frames) { frame(startMs + it, values) }

    private fun frame(
        time: Long,
        values: Map<BlendShape, Float> = emptyMap(),
        landmarks: List<FaceLandmark> = emptyList(),
    ) = CandidateObservationInput(CandidateInputIdentity(1u, 0u, 0, time), values, landmarks, 640, 480)

    private companion object {
        const val MIN_SAMPLES = 5
        const val STEPS = 100
        const val FRAME_MS = 33L
        const val SPARSE_FRAME_MS = 400L
        const val LONG_NEUTRAL_FRAMES = 60
        const val HELD_FRAMES = 1_800
        const val ACTIVATION_START_MS = 5_000L
        const val EVALUATION_MS = 10_000L
        const val LANDMARKS = 478
        const val PERMILLE = 1_000f
        const val SQUARE_ROOT_PERMILLE = 500
        const val SQUARE_PERMILLE = 2_000
        const val IDENTITY_PERMILLE = 1_000
    }
}
