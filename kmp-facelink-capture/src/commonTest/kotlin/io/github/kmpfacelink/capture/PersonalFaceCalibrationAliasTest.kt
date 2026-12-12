@file:Suppress("DEPRECATION")

package io.github.kmpfacelink.capture

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.CandidateSelectionRoute
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.InferenceRunningMode
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackingContextEpoch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Capture keeps source aliases of the core calibration types and drives them through its replay session. */
class PersonalFaceCalibrationAliasTest {
    private val shape = BlendShape.EYE_BLINK_LEFT
    private val context = PersonalFaceCalibrationContext(
        enrollment = ParticipantEnrollmentBinding("local-synthetic"),
        epoch = TrackingContextEpoch(
            epochId = 1u,
            sessionInstanceId = SessionInstanceId("synthetic-session"),
            estimator = EstimatorArtifact(FaceTrackingBackend.MEDIAPIPE, Known("test"), Known("a".repeat(64))),
            platform = PlatformIdentity("synthetic", Known("test"), Known("test"), Known("face")),
            runningMode = Known(InferenceRunningMode.VIDEO),
            resolvedDelegate = Known("CPU"),
            inputWidth = Known(640),
            inputHeight = Known(480),
            mirroredBeforeInference = Known(false),
            configuredTransforms = emptyList(),
            activeBlendShapes = setOf(shape),
        ),
        processingRevision = 0u,
        preprocessingId = "synthetic-unmirrored",
    )

    @Test
    fun aliasedProfileIsReplayableThroughTheCaptureSession() {
        val neutral = List(5) { frame(it.toLong(), 0.2f) }
        val activation = List(5) { frame(10L + it, 0.7f) }
        val profile = assertNotNull(
            PersonalFaceCalibration.fit(
                context,
                PersonalFaceCalibrationSource.ESTIMATOR,
                neutral,
                mapOf(shape to activation),
                100,
            ),
        )
        val factories = profile.producersFor(context)
        val route = CandidateSelectionRoute(factories.single().descriptor.producerId)
        val session = CandidateObservationReplaySession(factories, CandidateSelectionPolicy(mapOf(shape to route)))
        assertEquals(0.5f, assertNotNull(session.observe(frame(20, 0.45f)).selected[shape]), 0.0001f)
    }

    private fun frame(time: Long, value: Float) =
        CandidateObservationInput(CandidateInputIdentity(1u, 0u, 0, time), mapOf(shape to value), emptyList(), 640, 480)
}
