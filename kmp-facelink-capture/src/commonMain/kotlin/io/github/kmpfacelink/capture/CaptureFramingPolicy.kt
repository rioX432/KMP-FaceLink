package io.github.kmpfacelink.capture

import kotlin.math.abs

/**
 * Image sharpness as the variance of the 4-neighbour discrete Laplacian over a luma plane.
 *
 * Luma is on the 0..255 scale used by [HardGate]'s brightness band, so the variance is in squared
 * 8-bit luma units. Only interior pixels contribute: the kernel needs all four neighbours, and
 * padding the border would add edges that are not in the picture. The value depends on the crop
 * size and content, so it is only comparable between crops of the same kind (the face box of the
 * analysis frame), never across resolutions.
 */
internal object ImageSharpness {
    /** The kernel needs one neighbour on each side, so a plane must be at least 3 x 3. */
    const val MIN_SIDE: Int = 3

    // ITU-R BT.601 weights, the same ones the Android frame transformer uses for its luma estimate.
    private const val RED_WEIGHT = 0.299f
    private const val GREEN_WEIGHT = 0.587f
    private const val BLUE_WEIGHT = 0.114f
    private const val CHANNEL_MASK = 0xff
    private const val RED_SHIFT = 16
    private const val GREEN_SHIFT = 8
    private const val NEIGHBOURS = 4f

    /** Variance of the Laplacian, or null when the plane has no interior pixel. */
    fun laplacianVariance(luma: FloatArray, width: Int, height: Int): Float? {
        require(width >= 0 && height >= 0) { "plane size must not be negative" }
        require(luma.size == width * height) { "luma plane has ${luma.size} values for ${width}x$height" }
        if (width < MIN_SIDE || height < MIN_SIDE) return null
        var sum = 0.0
        var sumSquares = 0.0
        var count = 0
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val index = row + x
                val laplacian = luma[index - 1] + luma[index + 1] + luma[index - width] + luma[index + width] -
                    NEIGHBOURS * luma[index]
                sum += laplacian
                sumSquares += laplacian.toDouble() * laplacian
                count++
            }
        }
        val mean = sum / count
        return (sumSquares / count - mean * mean).coerceAtLeast(0.0).toFloat()
    }

    /**
     * Pixel rectangle of the face box in an image, clamped to the image and to at most [maxSide]
     * per side around the box centre, or null when fewer than [MIN_SIDE] pixels remain on a side.
     *
     * The cap keeps the per-frame cost bounded and the measured area roughly constant between near
     * and far faces; no resampling is done, so the variance is computed on the pixels themselves.
     */
    fun faceCrop(box: HardGate.FaceBox, imageWidth: Int, imageHeight: Int, maxSide: Int): PixelRect? {
        require(imageWidth >= 0 && imageHeight >= 0 && maxSide >= MIN_SIDE) { "invalid crop request" }
        val width = minOf((box.width * imageWidth).toInt(), maxSide)
        val height = minOf((box.height * imageHeight).toInt(), maxSide)
        val left = ((box.centerX * imageWidth).toInt() - width / 2).coerceIn(0, imageWidth)
        val top = ((box.centerY * imageHeight).toInt() - height / 2).coerceIn(0, imageHeight)
        val clampedWidth = minOf(width, imageWidth - left)
        val clampedHeight = minOf(height, imageHeight - top)
        if (clampedWidth < MIN_SIDE || clampedHeight < MIN_SIDE) return null
        return PixelRect(left, top, clampedWidth, clampedHeight)
    }

    /** Luma of packed ARGB pixels (`0xAARRGGBB`, as Android's `Bitmap.getPixels` returns them). */
    fun lumaOfArgb(argb: IntArray): FloatArray = FloatArray(argb.size) { index ->
        val pixel = argb[index]
        RED_WEIGHT * ((pixel shr RED_SHIFT) and CHANNEL_MASK) +
            GREEN_WEIGHT * ((pixel shr GREEN_SHIFT) and CHANNEL_MASK) +
            BLUE_WEIGHT * (pixel and CHANNEL_MASK)
    }
}

/** An integer pixel rectangle inside an image. */
internal data class PixelRect(val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * Pre-capture checks a protocol adds on top of [HardGate].
 *
 * [HardGate] stays exactly as it is for every protocol; a protocol that does not opt in gets
 * [LEGACY], which adds nothing, so its gate, hint and countdown behave as before.
 *
 * Head pose uses [HeadPose]'s sine proxies (|r20| for yaw, |r12| for pitch) rather than Euler
 * angles, so no rotation-order convention is assumed.
 */
internal data class CaptureFramingPolicy(
    val id: String,
    val requireFrontal: Boolean,
    val maxAbsYawSin: Float,
    val maxAbsPitchSin: Float,
    val requireSharpness: Boolean,
    val minLaplacianVariance: Float,
) {
    init {
        require(id.isNotBlank()) { "framing policy id is missing" }
        require(maxAbsYawSin in 0f..1f && maxAbsPitchSin in 0f..1f) { "pose limits are sines" }
        require(minLaplacianVariance >= 0f) { "sharpness floor must not be negative" }
    }

    companion object {
        /** Provisional ~15 degrees: sin(15 deg) = 0.259. Owner confirmation pending. */
        const val CALIBRATION_MAX_ABS_POSE_SIN: Float = 0.26f

        /**
         * Provisional floor on the face-box Laplacian variance. Not derived from data: the
         * calibration sidecar records the raw value at every start so the first pilot sessions can
         * replace it. Owner confirmation pending.
         */
        const val CALIBRATION_MIN_LAPLACIAN_VARIANCE: Float = 20f

        /** Largest face-box crop side, in analysis-frame pixels, that sharpness is computed over. */
        const val SHARPNESS_MAX_CROP_SIDE: Int = 128

        val LEGACY: CaptureFramingPolicy = CaptureFramingPolicy(
            id = "legacy-hard-gate-only",
            requireFrontal = false,
            maxAbsYawSin = 1f,
            maxAbsPitchSin = 1f,
            requireSharpness = false,
            minLaplacianVariance = 0f,
        )

        val CALIBRATION_V1: CaptureFramingPolicy = CaptureFramingPolicy(
            id = "threshold-calibration-framing/1",
            requireFrontal = true,
            maxAbsYawSin = CALIBRATION_MAX_ABS_POSE_SIN,
            maxAbsPitchSin = CALIBRATION_MAX_ABS_POSE_SIN,
            requireSharpness = true,
            minLaplacianVariance = CALIBRATION_MIN_LAPLACIAN_VARIANCE,
        )
    }
}

/** What the added checks concluded for one frame. Null means "not part of this protocol's gate". */
internal data class CaptureFramingResult(
    val frontal: Boolean?,
    val sharp: Boolean?,
    val laplacianVariance: Float?,
)

/**
 * Evaluates the opted-in checks for one frame.
 *
 * Without a usable face transform the frontality check fails rather than passing: [HardGate]
 * already blocks on a missing face, and a face whose pose cannot be read is not shown to be
 * frontal. Sharpness that the platform could not measure ([laplacianVariance] null) is reported
 * as null, not as a pass or a failure, so a platform that does not measure it does not invent a
 * value; the condition sidecar records that it was not observed.
 */
internal fun evaluateCaptureFraming(
    policy: CaptureFramingPolicy,
    transform: FloatArray?,
    laplacianVariance: Float?,
): CaptureFramingResult {
    val frontal = if (policy.requireFrontal) {
        val yaw = HeadPose.yawSin(transform)
        val pitch = HeadPose.pitchSin(transform)
        yaw != null && pitch != null && abs(yaw) <= policy.maxAbsYawSin && abs(pitch) <= policy.maxAbsPitchSin
    } else {
        null
    }
    val sharp = if (policy.requireSharpness && laplacianVariance != null) {
        laplacianVariance >= policy.minLaplacianVariance
    } else {
        null
    }
    return CaptureFramingResult(frontal, sharp, if (policy.requireSharpness) laplacianVariance else null)
}

/**
 * Whether a take may start: [HardGate] plus whichever added checks the protocol requires.
 *
 * For a protocol without added checks both are null and this is exactly [HardGate.Result.passed].
 */
internal val CaptureUiState.readyToRecord: Boolean
    get() = gate.passed && frontalGate != false && sharpnessGate != false

/**
 * The one unmet condition the participant is told about, highest priority first.
 *
 * The first six entries keep the order the shared capture screen has always used, so existing
 * protocols show the same line as before. The added checks come after them and can only appear
 * for a protocol that requires them.
 */
internal enum class CaptureGuidanceHint {
    FACE_NOT_FOUND,
    NOT_CENTERED,
    MOVE_CLOSER,
    MOVE_BACK,
    ADJUST_SIZE,
    ADJUST_LIGHTING,
    FACE_THE_CAMERA,
    HOLD_STILL_FOR_FOCUS,
    READY,
}

internal fun captureGuidanceHint(state: CaptureUiState): CaptureGuidanceHint = when {
    !state.gate.hasFace -> CaptureGuidanceHint.FACE_NOT_FOUND
    !state.gate.centered -> CaptureGuidanceHint.NOT_CENTERED
    state.distanceHint == HardGate.DistanceHint.MOVE_CLOSER -> CaptureGuidanceHint.MOVE_CLOSER
    state.distanceHint == HardGate.DistanceHint.MOVE_BACK -> CaptureGuidanceHint.MOVE_BACK
    !state.gate.sized || !state.gate.distanced -> CaptureGuidanceHint.ADJUST_SIZE
    !state.gate.bright -> CaptureGuidanceHint.ADJUST_LIGHTING
    state.frontalGate == false -> CaptureGuidanceHint.FACE_THE_CAMERA
    state.sharpnessGate == false -> CaptureGuidanceHint.HOLD_STILL_FOR_FOCUS
    else -> CaptureGuidanceHint.READY
}
