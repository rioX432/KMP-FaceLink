package io.github.kmpfacelink.experimental

import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.TrackingContextEpoch

internal fun FaceTrackingData.snapshot(): FaceTrackingData = copy(
    blendShapes = blendShapes.toMap(),
    headTransform = headTransform.snapshot(),
    landmarks = landmarks?.toList(),
    faces = faces.map { face ->
        face.copy(
            blendShapes = face.blendShapes.toMap(),
            headTransform = face.headTransform.snapshot(),
            landmarks = face.landmarks?.toList(),
            provenance = face.provenance?.let { provenance ->
                provenance.copy(
                    appliedTransforms = provenance.appliedTransforms.toList(),
                    emittedBlendShapes = provenance.emittedBlendShapes.toSet(),
                )
            },
        )
    },
    contextEpoch = contextEpoch?.snapshot(),
)

internal fun HeadTransform.snapshot(): HeadTransform = copy(transformMatrix = transformMatrix?.copyOf())

internal fun TrackingContextEpoch.snapshot(): TrackingContextEpoch = copy(
    configuredTransforms = configuredTransforms.toList(),
    activeBlendShapes = activeBlendShapes.toSet(),
)
