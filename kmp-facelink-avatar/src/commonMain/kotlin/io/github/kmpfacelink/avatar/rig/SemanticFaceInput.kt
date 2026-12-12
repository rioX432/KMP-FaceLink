package io.github.kmpfacelink.avatar.rig

import io.github.kmpfacelink.avatar.valueOrRestPose
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HeadTransform

/**
 * A known semantic face state used to drive rigs in conformance tests and the common mapping.
 *
 * Every field describes the performer, never a rig. Weights are in [0, 1]; gaze is in [-1, 1];
 * head angles are in degrees with the same sign convention as [HeadTransform].
 *
 * @property eyeClosureLeft left eyelid closure (ARKit `eyeBlinkLeft`)
 * @property eyeClosureRight right eyelid closure (ARKit `eyeBlinkRight`)
 * @property jawOpen jaw opening for speech (ARKit `jawOpen`)
 * @property lipSeal lip closure independent of the jaw (ARKit `mouthClose`)
 * @property smileLeft left mouth-corner smile (ARKit `mouthSmileLeft`)
 * @property smileRight right mouth-corner smile (ARKit `mouthSmileRight`)
 * @property cheekPuff cheek inflation (ARKit `cheekPuff`)
 * @property gazeHorizontal positive toward the performer's left (ARKit look-out-left / look-in-right)
 * @property gazeVertical positive up
 * @property headYaw head yaw in degrees
 * @property headPitch head pitch in degrees
 * @property headRoll head roll in degrees
 * @property isTracking whether the face is currently tracked
 */
internal data class SemanticFaceInput(
    val eyeClosureLeft: Float = 0f,
    val eyeClosureRight: Float = 0f,
    val jawOpen: Float = 0f,
    val lipSeal: Float = 0f,
    val smileLeft: Float = 0f,
    val smileRight: Float = 0f,
    val cheekPuff: Float = 0f,
    val gazeHorizontal: Float = 0f,
    val gazeVertical: Float = 0f,
    val headYaw: Float = 0f,
    val headPitch: Float = 0f,
    val headRoll: Float = 0f,
    val isTracking: Boolean = true,
) {
    /** Mean of both eyelid closures. */
    val eyeClosureMean: Float get() = (eyeClosureLeft + eyeClosureRight) * HALF

    /** Mean of both mouth-corner smiles. */
    val smileMean: Float get() = (smileLeft + smileRight) * HALF

    /**
     * The ARKit-convention [FaceTrackingData] that carries exactly this semantic state, so existing
     * blend-shape mappers can be driven by the same known input as the common mapping.
     */
    fun toFaceTrackingData(timestampMs: Long = 0L): FaceTrackingData {
        if (!isTracking) return FaceTrackingData.notTracking(timestampMs)
        val shapes = linkedMapOf(
            BlendShape.EYE_BLINK_LEFT to eyeClosureLeft,
            BlendShape.EYE_BLINK_RIGHT to eyeClosureRight,
            BlendShape.JAW_OPEN to jawOpen,
            BlendShape.MOUTH_CLOSE to lipSeal,
            BlendShape.MOUTH_SMILE_LEFT to smileLeft,
            BlendShape.MOUTH_SMILE_RIGHT to smileRight,
            BlendShape.CHEEK_PUFF to cheekPuff,
        )
        shapes += gazeShapes()
        return FaceTrackingData(
            blendShapes = shapes,
            headTransform = HeadTransform(pitch = headPitch, yaw = headYaw, roll = headRoll),
            timestampMs = timestampMs,
            isTracking = true,
        )
    }

    private fun gazeShapes(): Map<BlendShape, Float> {
        val toLeft = gazeHorizontal.coerceAtLeast(0f)
        val toRight = (-gazeHorizontal).coerceAtLeast(0f)
        val up = gazeVertical.coerceAtLeast(0f)
        val down = (-gazeVertical).coerceAtLeast(0f)
        return mapOf(
            // Looking toward the performer's left: left eye looks out, right eye looks in.
            BlendShape.EYE_LOOK_OUT_LEFT to toLeft,
            BlendShape.EYE_LOOK_IN_RIGHT to toLeft,
            BlendShape.EYE_LOOK_IN_LEFT to toRight,
            BlendShape.EYE_LOOK_OUT_RIGHT to toRight,
            BlendShape.EYE_LOOK_UP_LEFT to up,
            BlendShape.EYE_LOOK_UP_RIGHT to up,
            BlendShape.EYE_LOOK_DOWN_LEFT to down,
            BlendShape.EYE_LOOK_DOWN_RIGHT to down,
        )
    }

    private companion object {
        const val HALF = 0.5f
    }
}

/**
 * The semantic state carried by ARKit-convention [FaceTrackingData]; the inverse of
 * [SemanticFaceInput.toFaceTrackingData] for the shapes it writes. Shapes the estimator did not
 * produce are read as rest.
 */
internal fun FaceTrackingData.toSemanticInput(): SemanticFaceInput {
    if (!isTracking) return SemanticFaceInput(isTracking = false)
    val bs = blendShapes
    fun delta(plus: BlendShape, minus: BlendShape) = bs.valueOrRestPose(plus) - bs.valueOrRestPose(minus)
    val horizontal = delta(BlendShape.EYE_LOOK_OUT_LEFT, BlendShape.EYE_LOOK_IN_LEFT) +
        delta(BlendShape.EYE_LOOK_IN_RIGHT, BlendShape.EYE_LOOK_OUT_RIGHT)
    val vertical = delta(BlendShape.EYE_LOOK_UP_LEFT, BlendShape.EYE_LOOK_DOWN_LEFT) +
        delta(BlendShape.EYE_LOOK_UP_RIGHT, BlendShape.EYE_LOOK_DOWN_RIGHT)
    return SemanticFaceInput(
        eyeClosureLeft = bs.valueOrRestPose(BlendShape.EYE_BLINK_LEFT),
        eyeClosureRight = bs.valueOrRestPose(BlendShape.EYE_BLINK_RIGHT),
        jawOpen = bs.valueOrRestPose(BlendShape.JAW_OPEN),
        lipSeal = bs.valueOrRestPose(BlendShape.MOUTH_CLOSE),
        smileLeft = bs.valueOrRestPose(BlendShape.MOUTH_SMILE_LEFT),
        smileRight = bs.valueOrRestPose(BlendShape.MOUTH_SMILE_RIGHT),
        cheekPuff = bs.valueOrRestPose(BlendShape.CHEEK_PUFF),
        gazeHorizontal = horizontal * EYE_PAIR_MEAN,
        gazeVertical = vertical * EYE_PAIR_MEAN,
        headYaw = headTransform.yaw,
        headPitch = headTransform.pitch,
        headRoll = headTransform.roll,
    )
}

private const val EYE_PAIR_MEAN = 0.5f
