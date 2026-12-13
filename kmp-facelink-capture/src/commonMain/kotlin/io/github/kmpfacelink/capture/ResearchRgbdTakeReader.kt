package io.github.kmpfacelink.capture

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer

/** One verified RGB frame; [planes] are fresh copies of the stored source-format planes. */
internal class ResearchDecodedRgbFrame(val record: ResearchRgbFrameRecord, val planes: List<ByteArray>)

/** One verified depth map with its mask; invalid pixels are left exactly as stored and uninterpreted. */
internal class ResearchDecodedDepthFrame(
    val record: ResearchDepthFrameRecord,
    val map: ByteArray,
    val validMask: ByteArray,
    val confidence: ByteArray?,
)

internal class ResearchRgbdTake(
    val manifest: ResearchRgbdManifest,
    val rgbFrames: List<ResearchDecodedRgbFrame>,
    val depthFrames: List<ResearchDecodedDepthFrame>,
)

internal enum class ResearchReadFailure {
    NOT_PUBLISHED,
    MALFORMED_MANIFEST,
    AUTHORIZATION_MISMATCH,
    MISSING_FILE,
    HASH_MISMATCH,
    LENGTH_MISMATCH,
    INVALID_FORMAT,
}

internal sealed interface ResearchOpenResult {
    data class Opened(val take: ResearchRgbdTake) : ResearchOpenResult

    /** Authorization was refused; no store method was called. */
    data class Denied(val reason: String) : ResearchOpenResult

    data class Rejected(val failure: ResearchReadFailure, val detail: String) : ResearchOpenResult
}

private class ResearchReadException(val failure: ResearchReadFailure, message: String) : IllegalStateException(message)

/**
 * The only way to reopen a research take.
 *
 * Authorization is verified first and a denial returns before any store method runs, so neither
 * the manifest nor a payload is opened without a granted permission for the same run. A granted
 * open then verifies, in order: publication, manifest schema and authorization binding, record-file
 * digests, segment contiguity, per-segment digests, aggregate segment digests and per-frame format
 * (including depth validity masks). Any failure rejects the whole take; nothing partial is returned.
 */
internal class ResearchRgbdTakeReader(
    private val store: ResearchTakeStore,
    private val gate: ResearchAuthorizationGate,
    private val digest: H2Sha256,
) {
    fun open(
        takeId: String,
        authorizationBytes: ByteArray,
        expected: ResearchAuthorizationExpectation
    ): ResearchOpenResult {
        val grant = when (val decision = gate.verify(authorizationBytes, expected)) {
            is ResearchAuthorizationDecision.Denied -> return ResearchOpenResult.Denied(decision.reason)
            is ResearchAuthorizationDecision.Granted -> decision
        }
        return try {
            ResearchOpenResult.Opened(read(takeId, grant))
        } catch (failure: ResearchReadException) {
            ResearchOpenResult.Rejected(failure.failure, failure.message.orEmpty())
        } catch (failure: ResearchCaptureException) {
            ResearchOpenResult.Rejected(ResearchReadFailure.INVALID_FORMAT, failure.message.orEmpty())
        }
    }

    private fun read(takeId: String, grant: ResearchAuthorizationDecision.Granted): ResearchRgbdTake {
        if (takeId !in store.publishedTakeIds()) fail(ResearchReadFailure.NOT_PUBLISHED, "take is not published")
        val manifest = decode(ResearchReadFailure.MALFORMED_MANIFEST) {
            rawFrameJson.decodeFromString(
                ResearchRgbdManifest.serializer(),
                file(takeId, ResearchRgbdFormat.MANIFEST_FILE).decodeToString()
            )
        }
        if (manifest.takeId != takeId || manifest.authorizationSha256 != grant.sha256 ||
            manifest.studyRun.runId != grant.authorization.runId
        ) {
            fail(ResearchReadFailure.AUTHORIZATION_MISMATCH, "take is not bound to this authorization")
        }
        val rgbRecords =
            records(
                takeId,
                ResearchRgbdFormat.RGB_RECORDS_FILE,
                manifest.rgbRecordsSha256,
                ResearchRgbFrameRecord.serializer()
            )
        val depthRecords =
            records(
                takeId,
                ResearchRgbdFormat.DEPTH_RECORDS_FILE,
                manifest.depthRecordsSha256,
                ResearchDepthFrameRecord.serializer()
            )
        if (rgbRecords.size != manifest.rgbFrameCount || depthRecords.size != manifest.depthFrameCount) {
            fail(ResearchReadFailure.LENGTH_MISMATCH, "record count differs from manifest")
        }
        val rgbPayload = payload(takeId, ResearchRgbdFormat.RGB_PAYLOAD_FILE, manifest.rgbPayloadBytes)
        val depthPayload = payload(takeId, ResearchRgbdFormat.DEPTH_PAYLOAD_FILE, manifest.depthPayloadBytes)
        val rgb = decodeRgb(manifest, rgbRecords, rgbPayload)
        val depth = decodeDepth(manifest, depthRecords, depthPayload)
        return ResearchRgbdTake(manifest, rgb, depth)
    }

    private fun decodeRgb(
        manifest: ResearchRgbdManifest,
        records: List<ResearchRgbFrameRecord>,
        payload: ByteArray,
    ): List<ResearchDecodedRgbFrame> {
        val cursor = SegmentCursor(payload)
        var previousCapture: Long? = null
        val frames = records.map { record ->
            if (record.sessionId != manifest.sessionId) {
                fail(
                    ResearchReadFailure.INVALID_FORMAT,
                    "foreign session frame"
                )
            }
            val meta = record.toMeta()
            ResearchRgbdValidation.requireRgbLayout(meta)
            ResearchRgbdValidation.requireRgbClocks(meta, previousCapture)
            previousCapture = record.captureNs
            if (record.payloadLength != record.planes.sumOf { it.byteLength }) {
                fail(ResearchReadFailure.LENGTH_MISMATCH, "frame length differs from its planes")
            }
            val bytes = cursor.take(record.payloadOffset, record.payloadLength, record.payloadSha256)
            var planeOffset = 0
            ResearchDecodedRgbFrame(
                record,
                record.planes.map { plane ->
                    bytes.copyOfRange(
                        planeOffset,
                        planeOffset + plane.byteLength.toInt()
                    ).also { planeOffset += it.size }
                },
            )
        }
        cursor.finish(manifest.rgbPayloadSegmentsSha256)
        return frames
    }

    private fun decodeDepth(
        manifest: ResearchRgbdManifest,
        records: List<ResearchDepthFrameRecord>,
        payload: ByteArray,
    ): List<ResearchDecodedDepthFrame> {
        val cursor = SegmentCursor(payload)
        var previousCapture: Long? = null
        val frames = records.map { record ->
            if (record.sessionId != manifest.sessionId) {
                fail(
                    ResearchReadFailure.INVALID_FORMAT,
                    "foreign session depth"
                )
            }
            val meta = record.toMeta()
            ResearchRgbdValidation.requireDepthLayout(meta)
            ResearchRgbdValidation.requireDepthClock(meta, previousCapture)
            previousCapture = record.captureNs
            val map = cursor.take(record.payloadOffset, record.payloadLength, record.payloadSha256)
            val mask = cursor.take(record.validMaskOffset, record.validMaskLength, record.validMaskSha256)
            val confidence = record.confidence?.let { cursor.take(it.offset, it.length, it.sha256) }
            val valid = ResearchRgbdValidation.requireDepthValues(meta, map, mask, confidence)
            if (valid != record.validPixelCount) fail(ResearchReadFailure.INVALID_FORMAT, "valid pixel count differs")
            ResearchDecodedDepthFrame(record, map, mask, confidence)
        }
        cursor.finish(manifest.depthPayloadSegmentsSha256)
        return frames
    }

    private fun <T> records(
        takeId: String,
        file: String,
        expectedSha256: String,
        serializer: KSerializer<T>,
    ): List<T> {
        val bytes = file(takeId, file)
        if (digest.digest(bytes) != expectedSha256) fail(ResearchReadFailure.HASH_MISMATCH, "$file digest mismatch")
        return decode(ResearchReadFailure.INVALID_FORMAT) {
            rawFrameJson.decodeFromString(ListSerializer(serializer), bytes.decodeToString())
        }
    }

    private fun payload(takeId: String, file: String, expectedBytes: Long): ByteArray {
        val bytes = file(takeId, file)
        if (bytes.size.toLong() != expectedBytes) {
            fail(
                ResearchReadFailure.LENGTH_MISMATCH,
                "$file length differs from manifest"
            )
        }
        return bytes
    }

    private fun file(takeId: String, file: String): ByteArray =
        store.readPublished(takeId, file) ?: fail(ResearchReadFailure.MISSING_FILE, "$file is missing")

    /** Walks contiguous segments from offset zero, verifying each digest, then the aggregate. */
    private inner class SegmentCursor(private val payload: ByteArray) {
        private var position = 0L
        private val segments = mutableListOf<String>()

        fun take(offset: Long, length: Long, sha256: String): ByteArray {
            if (offset != position || length < 0 || offset + length > payload.size) {
                fail(ResearchReadFailure.LENGTH_MISMATCH, "payload segments are not contiguous")
            }
            val bytes = payload.copyOfRange(offset.toInt(), (offset + length).toInt())
            if (digest.digest(bytes) != sha256) {
                fail(
                    ResearchReadFailure.HASH_MISMATCH,
                    "payload segment digest mismatch"
                )
            }
            segments += sha256
            position += length
            return bytes
        }

        fun finish(expectedAggregate: String) {
            if (position != payload.size.toLong()) {
                fail(
                    ResearchReadFailure.LENGTH_MISMATCH,
                    "payload has unbound trailing bytes"
                )
            }
            if (segmentsDigest(digest, segments) != expectedAggregate) {
                fail(ResearchReadFailure.HASH_MISMATCH, "payload segment list digest mismatch")
            }
        }
    }

    private inline fun <T> decode(failure: ResearchReadFailure, block: () -> T): T = try {
        block()
    } catch (error: SerializationException) {
        fail(failure, error.message ?: "malformed JSON")
    } catch (error: IllegalArgumentException) {
        fail(failure, error.message ?: "invalid record")
    }

    private fun fail(failure: ResearchReadFailure, message: String): Nothing = throw ResearchReadException(
        failure,
        message
    )
}

private fun ResearchRgbFrameRecord.toMeta() = ResearchRgbFrameMeta(
    frameSeq, analysisFrameSeq, captureNs, submissionNs, anchorNs, pixelFormat, planes, geometry, observation,
)

private fun ResearchDepthFrameRecord.toMeta() = ResearchDepthFrameMeta(
    depthSeq, captureNs, width, height, kind, sampleType, bytesPerRow, orientation, mirrored, registration,
    calibration, filtered, accuracy, quality, confidence?.levels,
)
