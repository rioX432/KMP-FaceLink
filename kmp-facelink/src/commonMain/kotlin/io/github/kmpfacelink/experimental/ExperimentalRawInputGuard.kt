@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.CONTEXT_MISMATCH
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.INTERPOLATED_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.INVALID_GEOMETRY
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.MALFORMED_NO_FACE
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.MISSING_CONTEXT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.MISSING_PROVENANCE
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.MULTIPLE_FACES
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.NON_FINITE_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.NON_RAW_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.OUT_OF_RANGE_INPUT
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.PRIMARY_MISMATCH
import io.github.kmpfacelink.experimental.ExperimentalInputRejection.UNKNOWN_GEOMETRY
import io.github.kmpfacelink.model.ALL_BLEND_SHAPES
import io.github.kmpfacelink.model.CalibrationPhase
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceLandmark
import io.github.kmpfacelink.model.FaceObservationProvenance
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.GazeData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.InferenceMaterialization
import io.github.kmpfacelink.model.TrackedFace
import io.github.kmpfacelink.model.TrackingContextEpoch
import io.github.kmpfacelink.model.TransformKind

internal fun FaceTrackingData.rawInputRejection(): ExperimentalInputRejection? {
    if (!isTracking) {
        return if (blendShapes.isNotEmpty() || faces.isNotEmpty() || !landmarks.isNullOrEmpty()) {
            MALFORMED_NO_FACE
        } else {
            null
        }
    }
    if (faces.size != 1) return MULTIPLE_FACES
    val primary = faces.single()
    if (!agreesWithPrimary(primary)) return PRIMARY_MISMATCH
    val epoch = contextEpoch ?: return MISSING_CONTEXT
    return validateTrackingValues(epoch, primary.provenance)
}

private fun FaceTrackingData.agreesWithPrimary(primary: TrackedFace): Boolean =
    primary.faceIndex == 0 && primary.blendShapes == blendShapes && primary.headTransform == headTransform &&
        primary.gazeData == gazeData && primary.landmarks == landmarks

private fun FaceTrackingData.validateTrackingValues(
    epoch: TrackingContextEpoch,
    provenance: FaceObservationProvenance?,
): ExperimentalInputRejection? = when {
    provenance == null -> MISSING_PROVENANCE
    provenance.contextEpochId != epoch.epochId || provenance.faceIndex != 0 -> CONTEXT_MISMATCH
    provenance.emittedBlendShapes != blendShapes.keys -> CONTEXT_MISMATCH
    !hasFiniteTrackingValues() -> NON_FINITE_INPUT
    blendShapes.values.any { it !in 0f..1f } -> OUT_OF_RANGE_INPUT
    provenance.materialization != InferenceMaterialization.FULL_INFERENCE -> INTERPOLATED_INPUT
    !provenance.isRaw(epoch) -> NON_RAW_INPUT
    else -> geometryRejection(epoch)
}

private fun FaceObservationProvenance.isRaw(epoch: TrackingContextEpoch): Boolean =
    calibrationPhase == CalibrationPhase.DISABLED && appliedTransforms.all {
        it.kind == TransformKind.ACTIVE_SHAPE_FILTER && epoch.activeBlendShapes == ALL_BLEND_SHAPES
    }

private fun FaceTrackingData.geometryRejection(epoch: TrackingContextEpoch): ExperimentalInputRejection? {
    val width = epoch.inputWidth
    val height = epoch.inputHeight
    return when {
        width == DimensionValue.Unknown || height == DimensionValue.Unknown -> UNKNOWN_GEOMETRY
        width is DimensionValue.Known && height is DimensionValue.Known ->
            INVALID_GEOMETRY.takeUnless { knownGeometryMatches(width.value, height.value) }
        width == DimensionValue.NotApplicable && height == DimensionValue.NotApplicable ->
            INVALID_GEOMETRY.takeUnless { coefficientOnlyGeometryMatches(epoch) }
        else -> INVALID_GEOMETRY
    }
}

private fun FaceTrackingData.knownGeometryMatches(width: Int, height: Int): Boolean =
    width > 0 && height > 0 && width == sourceImageWidth && height == sourceImageHeight

private fun FaceTrackingData.coefficientOnlyGeometryMatches(epoch: TrackingContextEpoch): Boolean =
    epoch.estimator.family == FaceTrackingBackend.ARKIT &&
        sourceImageWidth == 0 && sourceImageHeight == 0 && landmarks == null

private fun FaceTrackingData.hasFiniteTrackingValues(): Boolean =
    blendShapes.values.all(Float::isFinite) && headTransform.isFinite() &&
        gazeData?.isFinite() != false && landmarks?.all(FaceLandmark::isFinite) != false

private fun HeadTransform.isFinite(): Boolean =
    pitch.isFinite() && yaw.isFinite() && roll.isFinite() &&
        positionX.isFinite() && positionY.isFinite() && positionZ.isFinite() &&
        transformMatrix?.all(Float::isFinite) != false

private fun GazeData.isFinite(): Boolean =
    leftEyeYaw.isFinite() && leftEyePitch.isFinite() && rightEyeYaw.isFinite() && rightEyePitch.isFinite()

private fun FaceLandmark.isFinite(): Boolean =
    x.isFinite() && y.isFinite() && relativeDepth?.isFinite() != false &&
        visibility?.isFinite() != false && presence?.isFinite() != false
