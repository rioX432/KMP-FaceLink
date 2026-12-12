package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.util.GazeEstimator

/** Projects the published coefficients for rendering with gaze estimated from the same plane. */
@ExperimentalFaceLinkApi
public fun ExperimentalFacePacket.toExperimentalTrackingData(): FaceTrackingData? = when (status) {
    ExperimentalPacketStatus.REJECTED_INPUT -> null
    ExperimentalPacketStatus.NO_FACE -> FaceTrackingData.notTracking(raw.timestampMs)
    ExperimentalPacketStatus.ACCEPTED -> {
        val published = checkNotNull(publishedBlendShapes).toMap()
        val gaze = GazeEstimator.estimate(published)
        val landmarks = raw.landmarks?.toList()
        val primary = raw.faces.single()
        val face = primary.copy(
            blendShapes = published,
            gazeData = gaze,
            headTransform = primary.headTransform.snapshot(),
            landmarks = landmarks,
            provenance = null,
        )
        raw.copy(
            blendShapes = published,
            gazeData = gaze,
            headTransform = raw.headTransform.snapshot(),
            landmarks = landmarks,
            faces = listOf(face),
            contextEpoch = null,
        )
    }
}
