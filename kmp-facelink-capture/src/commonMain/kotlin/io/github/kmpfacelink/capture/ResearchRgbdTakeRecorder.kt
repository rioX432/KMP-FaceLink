package io.github.kmpfacelink.capture

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString

/** One accepted-candidate RGB frame; the plane bytes are copied in so the producer may reuse its buffer. */
internal class ResearchRgbFrameInput(val meta: ResearchRgbFrameMeta, planeBytes: List<ByteArray>) {
    val planes: List<ByteArray> = planeBytes.map { it.copyOf() }
}

/** One depth map with its binary validity mask and optional confidence plane, copied in. */
internal class ResearchDepthFrameInput(
    val meta: ResearchDepthFrameMeta,
    map: ByteArray,
    validMask: ByteArray,
    confidence: ByteArray?,
) {
    val map: ByteArray = map.copyOf()
    val validMask: ByteArray = validMask.copyOf()
    val confidence: ByteArray? = confidence?.copyOf()
}

internal data class ResearchRecorderConfig(
    val takeId: String,
    val sessionId: String,
    val sessionEpoch: Long,
    val acquisition: ResearchAcquisitionContext,
    val maxTakeBytes: Long,
)

internal enum class ResearchAdmission { ACCEPTED, REJECTED_LATE_EPOCH }

private enum class RecorderState { OPEN, FAILED, CANCELLED, PUBLISHED }

/**
 * Writes one research take, all or nothing.
 *
 * Construction refuses anything but a granted research authorization for the exact research study
 * run, before any storage is created, so a coefficient-only run can never reach this writer. Every
 * failure (invalid format, clock regression, storage or record cap, write error) discards the
 * incomplete location through the shared [cleanupIncompleteTakeOnFailure] rule and poisons the
 * recorder; [cancel] discards too. Only [finish] publishes, after writing the manifest last.
 */
internal class ResearchRgbdTakeRecorder(
    private val store: ResearchTakeStore,
    private val grant: ResearchAuthorizationDecision.Granted,
    private val studyRun: StudyRunIdentity,
    private val config: ResearchRecorderConfig,
    private val digest: H2Sha256,
) {
    private val handle: String
    private var state = RecorderState.OPEN
    private var bytesWritten = 0L
    private val rgbRecords = mutableListOf<ResearchRgbFrameRecord>()
    private val depthRecords = mutableListOf<ResearchDepthFrameRecord>()
    private val rgbSegments = mutableListOf<String>()
    private val depthSegments = mutableListOf<String>()
    private var rgbPayloadBytes = 0L
    private var depthPayloadBytes = 0L
    private var lateEpochRgb = 0
    private var lateEpochDepth = 0

    init {
        val authorization = grant.authorization
        val authorized = studyRun.schemaVersion == StudyRunIdentity.SCHEMA_VERSION &&
            studyRun.storageProfile == CaptureStorageProfile.RESEARCH_RGBD_V1 &&
            studyRun.protocolId == RESEARCH_RGBD_17_PROTOCOL_ID &&
            studyRun.runId == authorization.runId &&
            config.maxTakeBytes in 1..authorization.maxTakeBytes
        if (!authorized) {
            throw ResearchCaptureException(ResearchCaptureFailure.AUTHORIZATION, "research take is not authorized")
        }
        require(
            config.takeId.isNotBlank() && config.sessionId.isNotBlank()
        ) { "take and session identity are required" }
        handle = store.createIncomplete(config.takeId)
    }

    val rgbFramesAccepted: Int get() = rgbRecords.size
    val depthFramesAccepted: Int get() = depthRecords.size

    fun acceptRgb(epoch: Long, input: ResearchRgbFrameInput): ResearchAdmission {
        requireOpen()
        if (epoch != config.sessionEpoch) {
            lateEpochRgb++
            return ResearchAdmission.REJECTED_LATE_EPOCH
        }
        guarded {
            val meta = input.meta
            ResearchRgbdValidation.requireRgbLayout(meta)
            ResearchRgbdValidation.requireRgbClocks(meta, rgbRecords.lastOrNull()?.captureNs)
            requireSameSource(meta.geometry)
            requireRecordCap(rgbRecords.size)
            val planeBytes = input.planes
            requireFormat(planeBytes.size == meta.planes.size, "plane byte count differs from plane layout")
            meta.planes.forEachIndexed { index, plane ->
                requireFormat(
                    planeBytes[index].size.toLong() == plane.byteLength,
                    "plane $index length differs from layout"
                )
            }
            val frameBytes = concat(planeBytes)
            reserve(frameBytes.size.toLong())
            write(ResearchRgbdFormat.RGB_PAYLOAD_FILE, frameBytes)
            val segment = digest.digest(frameBytes)
            rgbSegments += segment
            rgbRecords += meta.toRecord(config.sessionId, rgbPayloadBytes, frameBytes.size.toLong(), segment)
            rgbPayloadBytes += frameBytes.size
        }
        return ResearchAdmission.ACCEPTED
    }

    fun acceptDepth(epoch: Long, input: ResearchDepthFrameInput): ResearchAdmission {
        requireOpen()
        if (epoch != config.sessionEpoch) {
            lateEpochDepth++
            return ResearchAdmission.REJECTED_LATE_EPOCH
        }
        guarded {
            val meta = input.meta
            ResearchRgbdValidation.requireDepthLayout(meta)
            ResearchRgbdValidation.requireDepthClock(meta, depthRecords.lastOrNull()?.captureNs)
            requireRecordCap(depthRecords.size)
            val valid = ResearchRgbdValidation.requireDepthValues(meta, input.map, input.validMask, input.confidence)
            val parts = listOfNotNull(input.map, input.validMask, input.confidence)
            reserve(parts.sumOf { it.size.toLong() })
            val placed = parts.map { part -> placeDepthSegment(part) }
            depthRecords += meta.toRecord(config.sessionId, placed, valid)
        }
        return ResearchAdmission.ACCEPTED
    }

    /** Discards the incomplete take. Safe to call repeatedly and after a failure. */
    fun cancel() {
        if (state != RecorderState.OPEN) return
        state = RecorderState.CANCELLED
        store.discard(handle)
    }

    /** Writes records, then the manifest last, and atomically publishes the take. */
    fun finish(coefficientTakeManifestSha256: String): ResearchRgbdManifest {
        requireOpen()
        return guarded {
            val rgbJson = rawFrameJson.encodeToString(ListSerializer(ResearchRgbFrameRecord.serializer()), rgbRecords)
                .encodeToByteArray()
            val depthJson = rawFrameJson.encodeToString(
                ListSerializer(ResearchDepthFrameRecord.serializer()),
                depthRecords
            )
                .encodeToByteArray()
            reserve(rgbJson.size.toLong() + depthJson.size)
            // Both payload files always exist, so an absent depth stream is an empty file, not a missing one.
            write(ResearchRgbdFormat.RGB_PAYLOAD_FILE, ByteArray(0))
            write(ResearchRgbdFormat.DEPTH_PAYLOAD_FILE, ByteArray(0))
            write(ResearchRgbdFormat.RGB_RECORDS_FILE, rgbJson)
            write(ResearchRgbdFormat.DEPTH_RECORDS_FILE, depthJson)
            val manifest = manifest(coefficientTakeManifestSha256, digest.digest(rgbJson), digest.digest(depthJson))
            val manifestBytes = rawFrameJson.encodeToString(manifest).encodeToByteArray()
            reserve(manifestBytes.size.toLong())
            write(ResearchRgbdFormat.MANIFEST_FILE, manifestBytes)
            store.publish(handle, config.takeId)
            state = RecorderState.PUBLISHED
            manifest
        }
    }

    private fun manifest(coefficientSha256: String, rgbRecordsSha256: String, depthRecordsSha256: String) =
        ResearchRgbdManifest(
            schemaVersion = ResearchRgbdFormat.SCHEMA_VERSION,
            takeId = config.takeId,
            studyRun = studyRun,
            storageReceipt = storageReceipt(),
            authorizationSha256 = grant.sha256,
            coefficientTakeManifestSha256 = coefficientSha256,
            acquisition = config.acquisition,
            sessionId = config.sessionId,
            sessionEpoch = config.sessionEpoch,
            rgbFrameCount = rgbRecords.size,
            depthFrameCount = depthRecords.size,
            rgbRecordsSha256 = rgbRecordsSha256,
            depthRecordsSha256 = depthRecordsSha256,
            rgbPayloadBytes = rgbPayloadBytes,
            rgbPayloadSegmentsSha256 = segmentsDigest(digest, rgbSegments),
            depthPayloadBytes = depthPayloadBytes,
            depthPayloadSegmentsSha256 = segmentsDigest(digest, depthSegments),
            admission = ResearchAdmissionCounters(lateEpochRgb, lateEpochDepth),
        )

    private fun storageReceipt(): CaptureStorageReceipt {
        val geometry = rgbRecords.firstOrNull()?.geometry
            ?: throw ResearchCaptureException(
                ResearchCaptureFailure.INVALID_FORMAT,
                "a research take needs an RGB frame",
            )
        return researchStorageReceipt(geometry.sourceWidth, geometry.sourceHeight)
    }

    private fun placeDepthSegment(part: ByteArray): Triple<Long, Long, String> {
        write(ResearchRgbdFormat.DEPTH_PAYLOAD_FILE, part)
        val segment = digest.digest(part)
        depthSegments += segment
        val placed = Triple(depthPayloadBytes, part.size.toLong(), segment)
        depthPayloadBytes += part.size
        return placed
    }

    private fun requireSameSource(geometry: ResearchRgbGeometry) {
        val first = rgbRecords.firstOrNull()?.geometry ?: return
        requireFormat(
            first.sourceWidth == geometry.sourceWidth && first.sourceHeight == geometry.sourceHeight,
            "source resolution changed within a take",
        )
    }

    private fun requireRecordCap(admitted: Int) {
        if (admitted >= CaptureStorageReceipt.MAX_RECORDS_PER_TAKE) {
            throw ResearchCaptureException(ResearchCaptureFailure.RECORD_CAP, "research record cap reached")
        }
    }

    private fun reserve(bytes: Long) {
        if (bytesWritten + bytes > config.maxTakeBytes) {
            throw ResearchCaptureException(ResearchCaptureFailure.STORAGE_CAP, "research take storage cap reached")
        }
        bytesWritten += bytes
    }

    private fun write(file: String, bytes: ByteArray) {
        try {
            store.append(handle, file, bytes)
        } catch (failure: Exception) {
            throw ResearchCaptureException(ResearchCaptureFailure.WRITE, "research payload write failed", failure)
        }
    }

    private fun requireOpen() {
        if (state != RecorderState.OPEN) {
            val failure = if (state == RecorderState.CANCELLED) {
                ResearchCaptureFailure.CANCELLED
            } else {
                ResearchCaptureFailure.WRITE
            }
            throw ResearchCaptureException(failure, "research take is ${state.name.lowercase()}")
        }
    }

    private inline fun <T> guarded(block: () -> T): T {
        var completed = false
        try {
            val result = cleanupIncompleteTakeOnFailure(handle, store::discard, block)
            completed = true
            return result
        } finally {
            if (!completed) state = RecorderState.FAILED
        }
    }

    private fun requireFormat(condition: Boolean, message: String) {
        if (!condition) throw ResearchCaptureException(ResearchCaptureFailure.INVALID_FORMAT, message)
    }
}

internal fun researchStorageReceipt(sourceWidth: Int, sourceHeight: Int): CaptureStorageReceipt = CaptureStorageReceipt(
    profile = CaptureStorageProfile.RESEARCH_RGBD_V1,
    pixelSemantics = CapturePixelSemantics.RESEARCH_SOURCE_LOSSLESS,
    sourceWidth = sourceWidth,
    sourceHeight = sourceHeight,
    storedWidth = sourceWidth,
    storedHeight = sourceHeight,
    orientationPolicy = "RECORDED_PER_FRAME",
    mirrorPolicy = "RECORDED_PER_FRAME",
    canonicalizationAlgorithm = "NONE",
)

/** Digest of the ordered segment digests joined with LF; the empty list digests the empty string. */
internal fun segmentsDigest(digest: H2Sha256, segments: List<String>): String =
    digest.digest(segments.joinToString(separator = "\n").encodeToByteArray())

private fun concat(parts: List<ByteArray>): ByteArray {
    val result = ByteArray(parts.sumOf { it.size })
    var offset = 0
    for (part in parts) {
        part.copyInto(result, offset)
        offset += part.size
    }
    return result
}

private fun ResearchRgbFrameMeta.toRecord(sessionId: String, offset: Long, length: Long, sha256: String) =
    ResearchRgbFrameRecord(
        sessionId = sessionId,
        frameSeq = frameSeq,
        analysisFrameSeq = analysisFrameSeq,
        captureNs = captureNs,
        submissionNs = submissionNs,
        anchorNs = anchorNs,
        pixelFormat = pixelFormat,
        planes = planes,
        geometry = geometry,
        observation = observation,
        payloadOffset = offset,
        payloadLength = length,
        payloadSha256 = sha256,
    )

private fun ResearchDepthFrameMeta.toRecord(
    sessionId: String,
    placed: List<Triple<Long, Long, String>>,
    validPixelCount: Int,
): ResearchDepthFrameRecord {
    val (mapOffset, mapLength, mapSha) = placed[0]
    val (maskOffset, maskLength, maskSha) = placed[1]
    val confidence = placed.getOrNull(2)?.let { (offset, length, sha) ->
        ResearchDepthConfidence(checkNotNull(confidenceLevels), offset, length, sha)
    }
    return ResearchDepthFrameRecord(
        sessionId = sessionId, depthSeq = depthSeq, captureNs = captureNs, width = width, height = height,
        kind = kind, sampleType = sampleType, bytesPerRow = bytesPerRow, orientation = orientation,
        mirrored = mirrored, registration = registration, calibration = calibration, filtered = filtered,
        accuracy = accuracy, quality = quality, payloadOffset = mapOffset, payloadLength = mapLength,
        payloadSha256 = mapSha, validMaskOffset = maskOffset, validMaskLength = maskLength,
        validMaskSha256 = maskSha, validPixelCount = validPixelCount, confidence = confidence,
    )
}
