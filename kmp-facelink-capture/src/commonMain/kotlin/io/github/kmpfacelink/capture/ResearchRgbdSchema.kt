package io.github.kmpfacelink.capture

import kotlinx.serialization.Serializable

/**
 * On-disk contract of an opt-in [CaptureStorageProfile.RESEARCH_RGBD_V1] take.
 *
 * A research take extends, rather than replaces, the schema-5 coefficient take: the take manifest,
 * study run identity and storage receipt keep their existing meaning, and this sidecar adds the
 * source-resolution RGB planes and the optional depth stream. The manifest is written last and is
 * what marks the take complete; every payload and record file is bound to it by length and digest.
 *
 * Depth follows Apple's documented contract for `ARFrame.capturedDepthData`: it arrives at its own
 * cadence and may be absent for a color frame. A missing depth frame is therefore never synthesized,
 * zero-filled or interpolated; it is simply absent, and the replay reports it as missing.
 */
internal object ResearchRgbdFormat {
    const val SCHEMA_VERSION: Int = 1
    const val MANIFEST_FILE: String = "research-rgbd.json"
    const val RGB_RECORDS_FILE: String = "rgb-records.json"
    const val DEPTH_RECORDS_FILE: String = "depth-records.json"
    const val RGB_PAYLOAD_FILE: String = "rgb.planes"
    const val DEPTH_PAYLOAD_FILE: String = "depth.maps"

    /** Payload files the reader may open only after authorization and manifest verification. */
    val PAYLOAD_FILES: List<String> = listOf(RGB_RECORDS_FILE, DEPTH_RECORDS_FILE, RGB_PAYLOAD_FILE, DEPTH_PAYLOAD_FILE)
}

/** Original sensor pixel layout, recorded instead of converted while capturing. */
@Serializable
internal enum class ResearchRgbPixelFormat(val planeBytesPerPixel: List<Int>, val chromaSubsampled: Boolean) {
    /** Single interleaved plane, 8 bits per channel. */
    BGRA_8888(listOf(4), chromaSubsampled = false),

    /** ARKit `capturedImage` layout: full-range luma plane plus interleaved half-resolution CbCr. */
    YCBCR_420_BIPLANAR_FULL_RANGE(listOf(1, 2), chromaSubsampled = true),

    /** Video-range variant of the biplanar 4:2:0 layout. */
    YCBCR_420_BIPLANAR_VIDEO_RANGE(listOf(1, 2), chromaSubsampled = true),

    /** Lossless canonical copy (straight RGBA) when the source layout cannot be retained. */
    RGBA_8888_LOSSLESS_CANONICAL(listOf(4), chromaSubsampled = false),
}

/** One stored plane. Row padding is kept, so `byteLength == bytesPerRow * height`. */
@Serializable
internal data class ResearchPlane(
    val width: Int,
    val height: Int,
    val bytesPerPixel: Int,
    val bytesPerRow: Int,
    val byteLength: Long,
) {
    init {
        require(width > 0 && height > 0) { "plane must be non-empty" }
        require(bytesPerRow.toLong() >= width.toLong() * bytesPerPixel) { "plane row stride is too small" }
        require(byteLength == bytesPerRow.toLong() * height) { "plane length differs from stride x height" }
    }
}

/** Pinhole intrinsics in pixels of the stated reference resolution. */
@Serializable
internal data class ResearchIntrinsics(
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val referenceWidth: Int,
    val referenceHeight: Int,
) {
    init {
        require(listOf(fx, fy, cx, cy).all { it.isFinite() }) { "intrinsics must be finite" }
        require(fx > 0.0 && fy > 0.0) { "focal lengths must be positive" }
        require(referenceWidth > 0 && referenceHeight > 0) { "intrinsics reference resolution is missing" }
    }
}

/** Clockwise rotation from the stored buffer to upright display; mirroring is recorded separately. */
@Serializable
internal enum class ResearchOrientation { UP, RIGHT, DOWN, LEFT }

/** Region of the source buffer the estimator saw, in source pixels. */
@Serializable
internal data class ResearchCrop(val x: Int, val y: Int, val width: Int, val height: Int) {
    init {
        require(x >= 0 && y >= 0 && width > 0 && height > 0) { "crop must be a non-empty in-bounds rectangle" }
    }
}

/** Geometry of one RGB frame as delivered, not as it would be after a canonicalization step. */
@Serializable
internal data class ResearchRgbGeometry(
    val sourceWidth: Int,
    val sourceHeight: Int,
    val intrinsics: ResearchIntrinsics,
    val orientation: ResearchOrientation,
    val mirrored: Boolean,
    val crop: ResearchCrop,
) {
    init {
        require(sourceWidth > 0 && sourceHeight > 0) { "source resolution is missing" }
        require(crop.x + crop.width <= sourceWidth && crop.y + crop.height <= sourceHeight) {
            "crop exceeds the source buffer"
        }
    }
}

/**
 * The ARKit face observation delivered with this frame. [anchorPresent] and [isTracked] are kept
 * apart: an anchor can exist while ARKit reports it is not tracked, and that distinction is part of
 * what a replay must count. [coefficients] is sparse; an absent key means "not produced".
 */
@Serializable
internal data class ResearchArkitObservation(
    val anchorPresent: Boolean,
    val isTracked: Boolean?,
    val coefficients: Map<String, Float>,
) {
    init {
        require(anchorPresent == (isTracked != null)) { "isTracked is recorded exactly when an anchor exists" }
        require(anchorPresent || coefficients.isEmpty()) { "coefficients require an anchor" }
        require(coefficients.values.all { it.isFinite() }) { "coefficients must be finite" }
    }
}

/** Per accepted RGB source frame: identity, the three monotonic clocks, layout and payload binding. */
@Serializable
internal data class ResearchRgbFrameRecord(
    val sessionId: String,
    val frameSeq: Long,
    val analysisFrameSeq: Int,
    val captureNs: Long,
    val submissionNs: Long,
    val anchorNs: Long?,
    val pixelFormat: ResearchRgbPixelFormat,
    val planes: List<ResearchPlane>,
    val geometry: ResearchRgbGeometry,
    val observation: ResearchArkitObservation,
    val payloadOffset: Long,
    val payloadLength: Long,
    val payloadSha256: String,
)

/** Whether the map holds metric depth (meters) or disparity (1/meters), per AVDepthData. */
@Serializable
internal enum class ResearchDepthKind { DEPTH_METERS, DISPARITY_INVERSE_METERS }

@Serializable
internal enum class ResearchDepthSampleType(val bytesPerSample: Int) { FLOAT16(2), FLOAT32(4) }

/** `AVDepthData.Accuracy`, or [NOT_SUPPLIED] when the source did not report it. */
@Serializable
internal enum class ResearchDepthAccuracy { ABSOLUTE, RELATIVE, NOT_SUPPLIED }

/** `AVDepthData.Quality`, or [NOT_SUPPLIED] when the source did not report it. */
@Serializable
internal enum class ResearchDepthQuality { HIGH, LOW, NOT_SUPPLIED }

/** Relationship between the depth map grid and the RGB grid of the same take. */
@Serializable
internal enum class ResearchDepthRegistration {
    /** Same field of view, orientation and mirroring as the RGB frame (possibly at lower resolution). */
    REGISTERED_TO_RGB,

    /** Separate grid; only usable with [ResearchDepthCalibration.extrinsicsToRgbRowMajor3x4]. */
    UNREGISTERED_WITH_EXTRINSICS,
}

/** Depth camera calibration as supplied (`AVCameraCalibrationData`); nothing is defaulted. */
@Serializable
internal data class ResearchDepthCalibration(
    val intrinsics: ResearchIntrinsics,
    val extrinsicsToRgbRowMajor3x4: List<Double>?,
    val lensDistortionCenterX: Double?,
    val lensDistortionCenterY: Double?,
    val lensDistortionLookupTableSha256: String?,
) {
    init {
        require(extrinsicsToRgbRowMajor3x4 == null || extrinsicsToRgbRowMajor3x4.size == EXTRINSIC_VALUES) {
            "extrinsics must be a 3x4 row-major matrix"
        }
        require(extrinsicsToRgbRowMajor3x4.orEmpty().all { it.isFinite() }) { "extrinsics must be finite" }
        require(lensDistortionLookupTableSha256 == null || lensDistortionLookupTableSha256.isLowercaseSha256()) {
            "invalid lens distortion table digest"
        }
    }

    companion object {
        const val EXTRINSIC_VALUES: Int = 12
    }
}

/** Optional per-pixel confidence plane, one byte per pixel, with the supplier's level count. */
@Serializable
internal data class ResearchDepthConfidence(
    val levels: Int,
    val offset: Long,
    val length: Long,
    val sha256: String,
)

/** One depth map with its own timestamp, layout, semantics, calibration and validity mask. */
@Serializable
internal data class ResearchDepthFrameRecord(
    val sessionId: String,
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
    val payloadOffset: Long,
    val payloadLength: Long,
    val payloadSha256: String,
    val validMaskOffset: Long,
    val validMaskLength: Long,
    val validMaskSha256: String,
    val validPixelCount: Int,
    val confidence: ResearchDepthConfidence?,
)

/** Capture configuration recorded verbatim; the reader never infers these from the pixels. */
@Serializable
internal data class ResearchAcquisitionContext(
    val captureMode: String,
    val videoFormatWidth: Int,
    val videoFormatHeight: Int,
    val videoFormatFramesPerSecond: Int,
    val deviceModel: String,
    val osVersion: String,
    val clockDomain: String,
) {
    init {
        require(captureMode.isNotBlank() && deviceModel.isNotBlank() && osVersion.isNotBlank()) {
            "capture mode, device model and OS version are required"
        }
        require(videoFormatWidth > 0 && videoFormatHeight > 0 && videoFormatFramesPerSecond > 0) {
            "video format is required"
        }
        require(clockDomain.isNotBlank()) { "clock domain is required" }
    }
}

/** Frames that reached the recorder but were deliberately not admitted. */
@Serializable
internal data class ResearchAdmissionCounters(
    val lateEpochRgbRejected: Int,
    val lateEpochDepthRejected: Int,
) {
    init {
        require(lateEpochRgbRejected >= 0 && lateEpochDepthRejected >= 0) { "admission counters must be non-negative" }
    }
}

/**
 * The completion record. Its presence, verified digests and authorization binding make a take readable.
 *
 * Payload files are bound segment by segment rather than by one whole-file digest, so a device
 * recorder never has to hold a multi-gigabyte take in memory: each frame's planes (and each depth
 * map, mask and confidence plane) carry their own digest in the records file, the segments must be
 * contiguous and cover exactly the stated byte count, and `*PayloadSegmentsSha256` is the digest of
 * the ordered segment digests joined with LF.
 */
@Serializable
internal data class ResearchRgbdManifest(
    val schemaVersion: Int,
    val takeId: String,
    val studyRun: StudyRunIdentity,
    val storageReceipt: CaptureStorageReceipt,
    val authorizationSha256: String,
    val coefficientTakeManifestSha256: String,
    val acquisition: ResearchAcquisitionContext,
    val sessionId: String,
    val sessionEpoch: Long,
    val rgbFrameCount: Int,
    val depthFrameCount: Int,
    val rgbRecordsSha256: String,
    val depthRecordsSha256: String,
    val rgbPayloadBytes: Long,
    val rgbPayloadSegmentsSha256: String,
    val depthPayloadBytes: Long,
    val depthPayloadSegmentsSha256: String,
    val admission: ResearchAdmissionCounters,
) {
    init {
        require(schemaVersion == ResearchRgbdFormat.SCHEMA_VERSION) { "unsupported research manifest schema" }
        require(studyRun.storageProfile == CaptureStorageProfile.RESEARCH_RGBD_V1) { "not a research study run" }
        require(studyRun.protocolId == RESEARCH_RGBD_17_PROTOCOL_ID) { "not the research protocol" }
        require(storageReceipt.profile == CaptureStorageProfile.RESEARCH_RGBD_V1) { "not a research storage receipt" }
        storageReceipt.requireSchema4Consistency(rgbFrameCount)
        val digests = listOf(
            authorizationSha256,
            coefficientTakeManifestSha256,
            rgbRecordsSha256,
            depthRecordsSha256,
            rgbPayloadSegmentsSha256,
            depthPayloadSegmentsSha256,
        )
        require(digests.all { it.isLowercaseSha256() }) { "research manifest digests must be lowercase SHA-256" }
        require(rgbFrameCount >= 0 && depthFrameCount >= 0) { "frame counts must be non-negative" }
        require(rgbPayloadBytes >= 0 && depthPayloadBytes >= 0) { "payload sizes must be non-negative" }
    }
}
