@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.calibration.PersonalFaceCalibration
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.BlendShapeRoute
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservation
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateObservationReceipt
import io.github.kmpfacelink.model.CandidateObservationSession
import io.github.kmpfacelink.model.CandidateProducerOutput
import io.github.kmpfacelink.model.CandidateReadiness
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.CandidateSelectionRoute
import io.github.kmpfacelink.model.CandidateSelectionSource
import io.github.kmpfacelink.model.DerivedFaceSignal
import io.github.kmpfacelink.model.DerivedFaceSignalDecision
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.InferenceRunningMode
import io.github.kmpfacelink.model.ParticipantCalibrationDecisionProvenance
import io.github.kmpfacelink.model.ParticipantCalibrationLifecycle
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackingContextEpoch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Mutation regressions for candidate receipts and confidence semantics (#996).
 *
 * Each case takes a valid receipt or decision, applies one mutation a regression could introduce,
 * and shows that existing production checks reject it: a receipt from the wrong context, and a
 * fallback value presented as if it came from a calibrated, ready producer.
 */
class CandidateConformanceMutationTest {
    private val blink = BlendShape.EYE_BLINK_LEFT
    private val context = PersonalFaceCalibrationContext(
        enrollment = ParticipantEnrollmentBinding("local-synthetic"),
        epoch = TrackingContextEpoch(
            epochId = EPOCH,
            sessionInstanceId = SessionInstanceId("synthetic-session"),
            estimator = EstimatorArtifact(FaceTrackingBackend.MEDIAPIPE, Known("test"), Known("test-model")),
            platform = PlatformIdentity("synthetic", Known("test"), Known("test"), Known("face")),
            runningMode = Known(InferenceRunningMode.VIDEO),
            resolvedDelegate = Known("CPU"),
            inputWidth = Known(WIDTH),
            inputHeight = Known(HEIGHT),
            mirroredBeforeInference = Known(false),
            configuredTransforms = emptyList(),
            activeBlendShapes = setOf(blink),
        ),
        processingRevision = REVISION,
        preprocessingId = "synthetic-unmirrored",
    )

    @Test
    fun unmutatedReceiptSelectsTheCalibratedValue() {
        val receipt = replay(input(identity()))

        val observation = receipt.alternatives.single()
        assertEquals(CandidateReadiness.READY, observation.readiness)
        assertEquals(CandidateSelectionSource.ALTERNATIVE, receipt.provenanceOf(blink).source)
        assertEquals(HALF, assertNotNull(receipt.selected[blink]), TOLERANCE)
    }

    @Test
    fun replayInputRelabelledWithAnotherContextIsRejectedAndFallsBackToTheEstimator() {
        val relabelled = mapOf(
            "contextEpochId" to input(identity(epoch = EPOCH + 1u)),
            "processingStateRevision" to input(identity(revision = REVISION + 1u)),
            "faceIndex" to input(identity(faceIndex = 1)),
            "imageGeometry" to input(identity(), width = WIDTH * 2),
        )

        for ((field, mutated) in relabelled) {
            val receipt = replay(mutated)

            val observation = receipt.alternatives.single()
            assertEquals(CandidateReadiness.REJECTED, observation.readiness, field)
            assertEquals("calibration_context_mismatch", observation.reason, field)
            assertNull(observation.value, "$field: a rejected observation must carry no value")
            assertEquals(ESTIMATOR_VALUE, receipt.selected[blink], field)
            assertEquals(CandidateSelectionSource.ESTIMATOR, receipt.provenanceOf(blink).source, field)
        }
    }

    @Test
    fun enrollmentTakesFromAnotherContextCannotFitAProfile() {
        val foreignNeutral = List(SAMPLES) { input(identity(epoch = EPOCH + 1u, time = it.toLong()), NEUTRAL) }

        assertFailsWith<IllegalArgumentException> {
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.ESTIMATOR,
                foreignNeutral,
                mapOf(blink to activationTake()),
                EXPIRY,
            )
        }
    }

    @Test
    fun receiptCarryingAnObservationFromAnotherInputIsRejected() {
        val genuine = replay(input(identity()))
        val foreign = genuine.alternatives.single().withIdentity(identity(epoch = EPOCH + 1u))

        assertFailsWith<IllegalArgumentException> {
            CandidateObservationReceipt(
                identity = genuine.identity,
                estimator = genuine.estimator,
                alternatives = listOf(foreign),
                selected = genuine.selected,
                selectionProvenance = genuine.selectionProvenance,
            )
        }
    }

    @Test
    fun nonReadyProducerOutputCannotCarryAFallbackNumber() {
        for (readiness in CandidateReadiness.entries.filter { it != CandidateReadiness.READY }) {
            assertFailsWith<IllegalArgumentException>(readiness.name) {
                CandidateProducerOutput(value = FALLBACK_VALUE, readiness = readiness, reason = "fallback")
            }
        }
        assertFailsWith<IllegalArgumentException> {
            CandidateProducerOutput(value = null, readiness = CandidateReadiness.READY, reason = null)
        }
    }

    @Test
    fun fallbackLifecycleCannotBeAdvertisedAsTheCalibratedRoute() {
        for (lifecycle in fallbackLifecycles()) {
            assertFailsWith<IllegalArgumentException>("$lifecycle as Alternative") {
                decision(lifecycle, BlendShapeRoute.Alternative("candidate"), candidateValue = FALLBACK_VALUE)
            }
        }
    }

    @Test
    fun fallbackRouteCannotExposeACandidateValue() {
        val fallbackRoutes = listOf(BlendShapeRoute.Estimator, BlendShapeRoute.ExplicitInput, BlendShapeRoute.Disabled)
        for (lifecycle in fallbackLifecycles()) {
            for (route in fallbackRoutes) {
                assertFailsWith<IllegalArgumentException>("$lifecycle via $route") {
                    decision(lifecycle, route, candidateValue = FALLBACK_VALUE)
                }
                val honest = decision(lifecycle, route, candidateValue = null)
                assertNull(honest.candidateValue)
            }
        }
    }

    private fun replay(input: CandidateObservationInput): CandidateObservationReceipt {
        val profile = assertNotNull(fitProfile())
        val factories = profile.producersFor(context)
        val routes = factories.associate { factory ->
            assertNotNull(factory.descriptor.proposedTarget) to CandidateSelectionRoute(factory.descriptor.producerId)
        }
        return CandidateObservationSession(factories).observe(input, CandidateSelectionPolicy(routes))
    }

    private fun fitProfile(): PersonalFaceCalibration? = PersonalFaceCalibration.fit(
        context,
        PersonalFaceCalibrationSource.ESTIMATOR,
        List(SAMPLES) { input(identity(time = it.toLong()), NEUTRAL) },
        mapOf(blink to activationTake()),
        EXPIRY,
    )

    private fun activationTake(): List<CandidateObservationInput> =
        List(SAMPLES) { input(identity(time = ACTIVATION_START + it), ACTIVE) }

    private fun identity(
        epoch: ULong = EPOCH,
        revision: ULong = REVISION,
        faceIndex: Int = 0,
        time: Long = EVALUATION_TIME,
    ): CandidateInputIdentity = CandidateInputIdentity(epoch, revision, faceIndex, time)

    private fun input(
        identity: CandidateInputIdentity,
        value: Float = ESTIMATOR_VALUE,
        width: Int = WIDTH,
    ): CandidateObservationInput =
        CandidateObservationInput(identity, mapOf(blink to value), emptyList(), width, HEIGHT)

    private fun CandidateObservationReceipt.provenanceOf(shape: BlendShape) =
        selectionProvenance.single { it.target == shape }

    private fun CandidateObservation.withIdentity(other: CandidateInputIdentity) = CandidateObservation(
        identity = other,
        producerId = producerId,
        implementationRevision = implementationRevision,
        semanticId = semanticId,
        semanticIntent = semanticIntent,
        proposedTarget = proposedTarget,
        value = value,
        readiness = readiness,
        reason = reason,
    )

    private fun fallbackLifecycles(): List<ParticipantCalibrationLifecycle> = listOf(
        ParticipantCalibrationLifecycle.Unavailable("participant calibration is disabled"),
        ParticipantCalibrationLifecycle.Collecting(ParticipantEnrollmentBinding("local"), 1, SAMPLES),
        ParticipantCalibrationLifecycle.Expired("profile", 1u, EXPIRY),
        ParticipantCalibrationLifecycle.Mismatched("profile", 1u, setOf("context.mirroredBeforeInference")),
    )

    private fun decision(
        lifecycle: ParticipantCalibrationLifecycle,
        route: BlendShapeRoute,
        candidateValue: Float?,
    ): DerivedFaceSignalDecision = DerivedFaceSignalDecision.create(
        signal = DerivedFaceSignal.CheekPuffCandidate,
        canonicalValue = ESTIMATOR_VALUE,
        candidateValue = candidateValue,
        lifecycle = lifecycle,
        provenance = ParticipantCalibrationDecisionProvenance(
            targetSignal = DerivedFaceSignal.CheekPuffCandidate,
            canonicalBlendShape = BlendShape.CHEEK_PUFF,
            runtimeConfigurationFingerprint = "a".repeat(SHA256_HEX_LENGTH),
            runtimeEpochFingerprint = "b".repeat(SHA256_HEX_LENGTH),
            profileId = null,
            profileRevision = null,
            candidateId = null,
            evidenceReceiptSha256 = null,
        ),
        route = route,
    )

    private companion object {
        const val EPOCH: ULong = 7u
        const val REVISION: ULong = 3u
        const val WIDTH = 640
        const val HEIGHT = 480
        const val SAMPLES = 5
        const val ACTIVATION_START = 10L
        const val EVALUATION_TIME = 40L
        const val EXPIRY = 1_000L
        const val NEUTRAL = 0.2f
        const val ACTIVE = 0.8f
        const val ESTIMATOR_VALUE = 0.5f
        const val HALF = 0.5f
        const val FALLBACK_VALUE = 0.4f
        const val TOLERANCE = 1e-4f
        const val SHA256_HEX_LENGTH = 64
    }
}
