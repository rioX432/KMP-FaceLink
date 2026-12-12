package io.github.kmpfacelink.calibration

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceLandmark
import kotlin.math.sqrt

@ExperimentalFaceLinkApi
internal object MediaPipeAperture {
    private class Aperture(
        val width: Pair<Int, Int>,
        val gap: Pair<Int, Int>,
        val secondGap: Pair<Int, Int>? = null,
        val direction: Float = 1f,
    )

    // Label sides follow MediaPipe's anatomical topology on unmirrored estimator input.
    private val leftEye = Aperture(263 to 362, 387 to 373, 385 to 380, direction = -1f)
    private val rightEye = Aperture(33 to 133, 160 to 144, 158 to 153, direction = -1f)
    private val lips = Aperture(61 to 291, 13 to 14)

    /**
     * Reads one aperture from [input], which must come from the [model] verified for the calibration context. Pixel
     * distances need real geometry, and the landmark count must match that model's verified topology; coefficient-only
     * input and any other layout abstain.
     */
    fun read(
        input: CandidateObservationInput,
        shape: BlendShape,
        model: MediaPipeFaceMeshContract.VerifiedModel,
    ): Float? {
        if (input.imageGeometry !is DimensionValue.Known || input.landmarks.size != model.landmarkCount) {
            return null
        }
        val aperture = when (shape) {
            BlendShape.EYE_BLINK_LEFT -> leftEye
            BlendShape.EYE_BLINK_RIGHT -> rightEye
            BlendShape.JAW_OPEN -> lips
            else -> null
        }
        return aperture?.let { ratio(input, it) }
    }

    private fun ratio(input: CandidateObservationInput, aperture: Aperture): Float? {
        val width = distancePx(input, aperture.width) ?: return null
        val firstGap = distancePx(input, aperture.gap) ?: return null
        val secondGap = aperture.secondGap?.let { distancePx(input, it) ?: return null } ?: firstGap
        return if (width >= 1f) aperture.direction * (firstGap + secondGap) / (2f * width) else null
    }

    private fun distancePx(input: CandidateObservationInput, endpoints: Pair<Int, Int>): Float? {
        val a = input.landmarks.getOrNull(endpoints.first) ?: return null
        val b = input.landmarks.getOrNull(endpoints.second) ?: return null
        if (!a.isInImage() || !b.isInImage()) return null
        val dx = (a.x - b.x) * input.sourceImageWidth
        val dy = (a.y - b.y) * input.sourceImageHeight
        return sqrt(dx * dx + dy * dy)
    }

    private fun FaceLandmark.isInImage(): Boolean = x in 0f..1f && y in 0f..1f
}
