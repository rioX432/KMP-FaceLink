@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.sample.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CalibrationPhase
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.DimensionValue.Known
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceObservationProvenance
import io.github.kmpfacelink.model.FacePipelineKind
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.InferenceMaterialization
import io.github.kmpfacelink.model.InferenceRunningMode
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.TrackedFace
import io.github.kmpfacelink.model.TrackingContextEpoch

internal val CHANNELS = setOf(BlendShape.EYE_BLINK_LEFT, BlendShape.EYE_BLINK_RIGHT, BlendShape.JAW_OPEN)

internal fun syntheticEpoch(epochId: ULong = 1u, session: String = "sample-session") = TrackingContextEpoch(
    epochId = epochId,
    sessionInstanceId = SessionInstanceId(session),
    estimator = EstimatorArtifact(FaceTrackingBackend.ARKIT, Known("test"), DimensionValue.Unknown),
    platform = PlatformIdentity("synthetic", Known("test"), DimensionValue.Unknown, Known("raw")),
    runningMode = Known(InferenceRunningMode.VIDEO),
    resolvedDelegate = Known("CPU"),
    inputWidth = DimensionValue.NotApplicable,
    inputHeight = DimensionValue.NotApplicable,
    mirroredBeforeInference = Known(false),
    configuredTransforms = emptyList(),
    activeBlendShapes = CHANNELS,
)

internal fun syntheticFrame(
    timestamp: Long,
    left: Float = 0.1f,
    right: Float = 0.1f,
    jaw: Float = 0.1f,
    epoch: TrackingContextEpoch = syntheticEpoch(),
): FaceTrackingData {
    val values = mapOf(
        BlendShape.EYE_BLINK_LEFT to left,
        BlendShape.EYE_BLINK_RIGHT to right,
        BlendShape.JAW_OPEN to jaw,
    )
    val provenance = FaceObservationProvenance(
        contextEpochId = epoch.epochId,
        faceIndex = 0,
        pipelineKind = FacePipelineKind.PRIMARY,
        appliedTransforms = emptyList(),
        calibrationPhase = CalibrationPhase.DISABLED,
        calibrationStateRevision = 0u,
        processingStateRevision = 0u,
        materialization = InferenceMaterialization.FULL_INFERENCE,
        emittedBlendShapes = values.keys,
    )
    return FaceTrackingData(
        blendShapes = values,
        headTransform = HeadTransform(),
        timestampMs = timestamp,
        isTracking = true,
        faces = listOf(TrackedFace(0, values, HeadTransform(), provenance = provenance)),
        contextEpoch = epoch,
    )
}
