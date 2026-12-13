package io.github.kmpfacelink.capture

import io.github.kmpfacelink.model.BlendShape

/** RGB frame metadata as delivered by the platform, before payload placement. */
internal data class ResearchRgbFrameMeta(
    val frameSeq: Long,
    val analysisFrameSeq: Int,
    val captureNs: Long,
    val submissionNs: Long,
    val anchorNs: Long?,
    val pixelFormat: ResearchRgbPixelFormat,
    val planes: List<ResearchPlane>,
    val geometry: ResearchRgbGeometry,
    val observation: ResearchArkitObservation,
)

/** Depth map metadata as delivered by the platform, before payload placement. */
internal data class ResearchDepthFrameMeta(
    val depthSeq: Long,
    val captureNs: Long,
    val width: Int,
    val height: Int,
    val kind: ResearchDepthKind,
    val sampleType: ResearchDepthSampleType,
    val bytesPerRow: Int,
    val orientation: ResearchOrientation,
    val mirrored: Boolean,
    val registration: ResearchDepthRegistration,
    val calibration: ResearchDepthCalibration?,
    val filtered: Boolean?,
    val accuracy: ResearchDepthAccuracy,
    val quality: ResearchDepthQuality,
    val confidenceLevels: Int?,
)

/**
 * Format checks shared by the recorder (before a frame is admitted) and the reader (before a stored
 * frame is decoded), so a take that the recorder could not have written is refused on reopen too.
 */
internal object ResearchRgbdValidation {
    private const val MIN_CONFIDENCE_LEVELS: Int = 2
    private const val VALID: Byte = 1
    private const val INVALID: Byte = 0

    fun requireRgbLayout(meta: ResearchRgbFrameMeta) {
        val format = meta.pixelFormat
        val planes = meta.planes
        requireFormat(planes.size == format.planeBytesPerPixel.size, "plane count does not match ${format.name}")
        planes.forEachIndexed { index, plane ->
            requireFormat(
                plane.bytesPerPixel == format.planeBytesPerPixel[index],
                "plane $index bytes-per-pixel mismatch"
            )
        }
        val luma = planes.first()
        requireFormat(
            luma.width == meta.geometry.sourceWidth && luma.height == meta.geometry.sourceHeight,
            "primary plane differs from the recorded source resolution",
        )
        if (format.chromaSubsampled) {
            val chroma = planes[1]
            requireFormat(
                chroma.width == (luma.width + 1) / 2 && chroma.height == (luma.height + 1) / 2,
                "chroma plane is not 4:2:0 subsampled",
            )
        }
        requireFormat(
            meta.observation.coefficients.keys.all { BlendShape.fromArKitName(it) != null },
            "observation carries a non-ARKit coefficient name",
        )
    }

    fun requireRgbClocks(meta: ResearchRgbFrameMeta, previousCaptureNs: Long?) {
        when {
            meta.captureNs < 0 || meta.submissionNs < meta.captureNs -> clockFailure("RGB submission precedes capture")
            previousCaptureNs != null && meta.captureNs <= previousCaptureNs ->
                clockFailure("RGB capture clock is not increasing")
            (meta.anchorNs != null) != meta.observation.anchorPresent || (meta.anchorNs ?: 0L) < 0L ->
                clockFailure("anchor clock is inconsistent")
        }
    }

    fun requireDepthLayout(meta: ResearchDepthFrameMeta) {
        requireFormat(meta.width > 0 && meta.height > 0, "depth map must be non-empty")
        requireFormat(
            meta.bytesPerRow.toLong() >= meta.width.toLong() * meta.sampleType.bytesPerSample,
            "depth row stride is too small",
        )
        requireFormat(
            meta.registration == ResearchDepthRegistration.REGISTERED_TO_RGB ||
                meta.calibration?.extrinsicsToRgbRowMajor3x4 != null,
            "unregistered depth requires supplied extrinsics",
        )
        requireFormat(
            meta.confidenceLevels == null || meta.confidenceLevels >= MIN_CONFIDENCE_LEVELS,
            "invalid confidence levels"
        )
    }

    fun requireDepthClock(meta: ResearchDepthFrameMeta, previousCaptureNs: Long?) {
        if (meta.captureNs < 0 || previousCaptureNs != null && meta.captureNs <= previousCaptureNs) {
            clockFailure("depth clock is not increasing")
        }
    }

    private fun clockFailure(message: String): Nothing =
        throw ResearchCaptureException(ResearchCaptureFailure.NON_MONOTONIC_CLOCK, message)

    fun depthMapBytes(meta: ResearchDepthFrameMeta): Long = meta.bytesPerRow.toLong() * meta.height

    /**
     * Checks the mask is binary and every pixel it marks valid holds a finite, positive sample.
     * Invalid pixels are left uninterpreted; this never rewrites or fills a sample. Returns the
     * valid-pixel count.
     */
    fun requireDepthValues(meta: ResearchDepthFrameMeta, map: ByteArray, mask: ByteArray, confidence: ByteArray?): Int {
        val pixels = meta.width * meta.height
        requireFormat(map.size.toLong() == depthMapBytes(meta), "depth map length differs from stride x height")
        requireFormat(mask.size == pixels, "validity mask must hold one byte per depth pixel")
        requireFormat(
            (confidence == null) == (meta.confidenceLevels == null),
            "confidence plane and level count disagree"
        )
        if (confidence != null) {
            val levels = meta.confidenceLevels ?: 0
            requireFormat(
                confidence.size == pixels && confidence.all {
                    (it.toInt() and BYTE_MASK) < levels
                },
                "invalid confidence plane"
            )
        }
        var valid = 0
        for (index in 0 until pixels) {
            when (mask[index]) {
                INVALID -> Unit
                VALID -> {
                    val sample = sampleAt(meta, map, index % meta.width, index / meta.width)
                    requireFormat(sample.isFinite() && sample > 0f, "a valid depth pixel holds no usable sample")
                    valid++
                }
                else -> throw ResearchCaptureException(
                    ResearchCaptureFailure.INVALID_FORMAT,
                    "validity mask is not binary"
                )
            }
        }
        return valid
    }

    private fun sampleAt(meta: ResearchDepthFrameMeta, map: ByteArray, x: Int, y: Int): Float {
        val offset = y * meta.bytesPerRow + x * meta.sampleType.bytesPerSample
        return when (meta.sampleType) {
            ResearchDepthSampleType.FLOAT16 -> researchHalfToFloat(researchLittleEndian(map, offset, HALF_BYTES))
            ResearchDepthSampleType.FLOAT32 -> Float.fromBits(researchLittleEndian(map, offset, FLOAT_BYTES))
        }
    }

    private fun requireFormat(condition: Boolean, message: String) {
        if (!condition) throw ResearchCaptureException(ResearchCaptureFailure.INVALID_FORMAT, message)
    }
}

private fun researchLittleEndian(bytes: ByteArray, offset: Int, count: Int): Int {
    var value = 0
    for (index in count - 1 downTo 0) {
        value = (value shl BITS_PER_BYTE) or (bytes[offset + index].toInt() and BYTE_MASK)
    }
    return value
}

/** IEEE 754 binary16 to binary32, including subnormals, infinities and NaN. */
internal fun researchHalfToFloat(bits: Int): Float {
    val sign = (bits ushr HALF_SIGN_SHIFT) and 1
    val exponent = (bits ushr HALF_MANTISSA_BITS) and HALF_EXPONENT_MASK
    val mantissa = bits and HALF_MANTISSA_MASK
    val magnitude = when (exponent) {
        0 -> mantissa * HALF_SUBNORMAL_SCALE
        HALF_EXPONENT_MASK -> if (mantissa == 0) Float.POSITIVE_INFINITY else Float.NaN
        else -> Float.fromBits(
            ((exponent - HALF_EXPONENT_BIAS + FLOAT_EXPONENT_BIAS) shl FLOAT_MANTISSA_BITS) or
                (mantissa shl (FLOAT_MANTISSA_BITS - HALF_MANTISSA_BITS)),
        )
    }
    return if (sign == 1) -magnitude else magnitude
}

private const val BYTE_MASK: Int = 0xff
private const val BITS_PER_BYTE: Int = 8
private const val HALF_BYTES: Int = 2
private const val FLOAT_BYTES: Int = 4
private const val HALF_SIGN_SHIFT: Int = 15
private const val HALF_MANTISSA_BITS: Int = 10
private const val HALF_EXPONENT_MASK: Int = 0x1f
private const val HALF_MANTISSA_MASK: Int = 0x3ff
private const val HALF_EXPONENT_BIAS: Int = 15
private const val FLOAT_EXPONENT_BIAS: Int = 127
private const val FLOAT_MANTISSA_BITS: Int = 23

/** 2^-24: the value of one binary16 subnormal step. */
private const val HALF_SUBNORMAL_SCALE: Float = 5.9604645E-8f
