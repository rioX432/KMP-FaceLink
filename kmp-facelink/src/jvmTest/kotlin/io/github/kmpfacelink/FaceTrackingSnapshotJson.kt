package io.github.kmpfacelink

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceLandmark
import io.github.kmpfacelink.model.FaceObservationProvenance
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.GazeData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.LiveLinkBlendShapes
import io.github.kmpfacelink.model.TrackedFace
import io.github.kmpfacelink.model.TrackingContextEpoch

/** Schema identifier of one encoded [FaceTrackingData] snapshot; the Rust codec checks the same string. */
internal const val FACE_TRACKING_SNAPSHOT_SCHEMA: String = "facelink-face-tracking-snapshot/1"

/**
 * Test-only writer for `facelink-face-tracking-snapshot/1`, the JSON form of one [FaceTrackingData].
 *
 * It mirrors every constructor property of [FaceTrackingData] and the types it references, and nothing
 * else: derived properties (`GazeData.combinedYaw`, the epoch fingerprints) are recomputable and not
 * written. The format matches `rust/crates/facelink-replay/src/snapshot.rs`:
 *
 * - every key is written, nullable properties as `null`, in a fixed order;
 * - floats are JSON numbers ([Float.toString], which is a valid JSON number for finite values);
 *   integers are decimal strings so 64-bit values survive double-based readers;
 * - blend shape maps are objects keyed by ARKit name and blend shape sets are arrays of ARKit
 *   names, both in [LiveLinkBlendShapes] order; an absent shape is an absent key, never a zero;
 * - [DimensionValue] is `{"state":"KNOWN","value":…}`, `{"state":"NOT_APPLICABLE"}` or
 *   `{"state":"UNKNOWN"}`.
 *
 * A non-finite float or a string with an unpaired surrogate cannot be written as JSON and is refused.
 */
internal object FaceTrackingSnapshotJson {

    /** Encodes [data] as one line of JSON. */
    fun encode(data: FaceTrackingData): String {
        val out = SnapshotWriter()
        out.beginObject()
        out.key("schema_version").string(FACE_TRACKING_SNAPSHOT_SCHEMA)
        out.key("blend_shapes").shapes(data.blendShapes)
        out.key("head_transform").transform(data.headTransform)
        out.key("gaze_data").nullable(data.gazeData) { gaze(it) }
        out.key("landmarks").nullable(data.landmarks) { landmarks(it) }
        out.key("source_image_width").integer(data.sourceImageWidth.toString())
        out.key("source_image_height").integer(data.sourceImageHeight.toString())
        out.key("timestamp_ms").integer(data.timestampMs.toString())
        out.key("is_tracking").boolean(data.isTracking)
        out.key("faces").list(data.faces) { face(it) }
        out.key("thermal_state").string(data.thermalState.name)
        out.key("context_epoch").nullable(data.contextEpoch) { epoch(it) }
        out.endObject()
        return out.toString()
    }
}

/** ARKit names in Live Link wire order, resolved by name so the enum's anatomical ordinals never leak in. */
private val LIVE_LINK_ORDER: List<BlendShape> = LiveLinkBlendShapes.names.map { name ->
    requireNotNull(BlendShape.fromArKitName(name)) { "Live Link name $name is not a BlendShape" }
}

private class SnapshotWriter {
    private val out = StringBuilder()
    private var needsComma = false

    override fun toString(): String = out.toString()

    fun beginObject(): SnapshotWriter = open('{')

    fun endObject(): SnapshotWriter = close('}')

    fun key(name: String): SnapshotWriter {
        separate()
        writeString(name)
        out.append(':')
        return this
    }

    fun string(value: String): SnapshotWriter = scalar { writeString(value) }

    fun integer(decimal: String): SnapshotWriter = scalar { writeString(decimal) }

    fun boolean(value: Boolean): SnapshotWriter = scalar { out.append(value) }

    fun float(value: Float): SnapshotWriter {
        require(value.isFinite()) { "JSON cannot carry the non-finite float $value" }
        return scalar { out.append(value.toString()) }
    }

    fun <T> nullable(value: T?, write: SnapshotWriter.(T) -> Unit): SnapshotWriter {
        if (value == null) scalar { out.append("null") } else write(value)
        return this
    }

    fun <T> list(items: List<T>, write: SnapshotWriter.(T) -> Unit): SnapshotWriter {
        open('[')
        items.forEach { write(it) }
        return close(']')
    }

    fun shapes(values: BlendShapeData): SnapshotWriter {
        beginObject()
        LIVE_LINK_ORDER.forEach { shape -> values[shape]?.let { key(shape.arKitName).float(it) } }
        return endObject()
    }

    fun shapeSet(values: Set<BlendShape>): SnapshotWriter =
        list(LIVE_LINK_ORDER.filter { it in values }) { string(it.arKitName) }

    fun transform(value: HeadTransform): SnapshotWriter {
        beginObject()
        key("pitch").float(value.pitch)
        key("yaw").float(value.yaw)
        key("roll").float(value.roll)
        key("position_x").float(value.positionX)
        key("position_y").float(value.positionY)
        key("position_z").float(value.positionZ)
        key("transform_matrix").nullable(value.transformMatrix) { matrix -> list(matrix.toList()) { float(it) } }
        return endObject()
    }

    fun gaze(value: GazeData): SnapshotWriter {
        beginObject()
        key("left_eye_yaw").float(value.leftEyeYaw)
        key("left_eye_pitch").float(value.leftEyePitch)
        key("right_eye_yaw").float(value.rightEyeYaw)
        key("right_eye_pitch").float(value.rightEyePitch)
        return endObject()
    }

    fun landmarks(points: List<FaceLandmark>): SnapshotWriter = list(points) { point ->
        beginObject()
        key("x").float(point.x)
        key("y").float(point.y)
        key("relative_depth").nullable(point.relativeDepth) { float(it) }
        key("visibility").nullable(point.visibility) { float(it) }
        key("presence").nullable(point.presence) { float(it) }
        endObject()
    }

    fun face(value: TrackedFace): SnapshotWriter {
        beginObject()
        key("face_index").integer(value.faceIndex.toString())
        key("blend_shapes").shapes(value.blendShapes)
        key("head_transform").transform(value.headTransform)
        key("gaze_data").nullable(value.gazeData) { gaze(it) }
        key("landmarks").nullable(value.landmarks) { landmarks(it) }
        key("confidence").float(value.confidence)
        key("provenance").nullable(value.provenance) { provenance(it) }
        return endObject()
    }

    fun provenance(value: FaceObservationProvenance): SnapshotWriter {
        beginObject()
        key("context_epoch_id").integer(value.contextEpochId.toString())
        key("face_index").integer(value.faceIndex.toString())
        key("pipeline_kind").string(value.pipelineKind.name)
        key("applied_transforms").list(value.appliedTransforms) { transform ->
            beginObject()
            key("kind").string(transform.kind.name)
            key("transform_fingerprint").string(transform.transformFingerprint)
            endObject()
        }
        key("calibration_phase").string(value.calibrationPhase.name)
        key("calibration_state_revision").integer(value.calibrationStateRevision.toString())
        key("processing_state_revision").integer(value.processingStateRevision.toString())
        key("materialization").string(value.materialization.name)
        key("emitted_blend_shapes").shapeSet(value.emittedBlendShapes)
        return endObject()
    }

    fun epoch(value: TrackingContextEpoch): SnapshotWriter {
        beginObject()
        key("epoch_id").integer(value.epochId.toString())
        key("session_instance_id").string(value.sessionInstanceId.opaqueValue)
        key("estimator").beginObject()
        key("family").string(value.estimator.family.name)
        key("library_version").dimension(value.estimator.libraryVersion) { string(it) }
        key("model_sha256").dimension(value.estimator.modelSha256) { string(it) }
        endObject()
        key("platform").beginObject()
        key("platform").string(value.platform.platform)
        key("os_version").dimension(value.platform.osVersion) { string(it) }
        key("device_model").dimension(value.platform.deviceModel) { string(it) }
        key("estimator_configuration_id").dimension(value.platform.estimatorConfigurationId) { string(it) }
        endObject()
        key("running_mode").dimension(value.runningMode) { string(it.name) }
        key("resolved_delegate").dimension(value.resolvedDelegate) { string(it) }
        key("input_width").dimension(value.inputWidth) { integer(it.toString()) }
        key("input_height").dimension(value.inputHeight) { integer(it.toString()) }
        key("mirrored_before_inference").dimension(value.mirroredBeforeInference) { boolean(it) }
        key("configured_transforms").list(value.configuredTransforms) { spec ->
            beginObject()
            key("kind").string(spec.kind.name)
            key("implementation_id").string(spec.implementationId)
            key("configuration_fingerprint").string(spec.configurationFingerprint)
            key("state_dependence").string(spec.stateDependence.name)
            endObject()
        }
        key("active_blend_shapes").shapeSet(value.activeBlendShapes)
        return endObject()
    }

    fun <T> dimension(value: DimensionValue<T>, known: SnapshotWriter.(T) -> Unit): SnapshotWriter {
        beginObject()
        when (value) {
            is DimensionValue.Known -> {
                key("state").string("KNOWN")
                key("value").known(value.value)
            }
            DimensionValue.NotApplicable -> key("state").string("NOT_APPLICABLE")
            DimensionValue.Unknown -> key("state").string("UNKNOWN")
        }
        return endObject()
    }

    private fun open(bracket: Char): SnapshotWriter {
        separate()
        out.append(bracket)
        needsComma = false
        return this
    }

    private fun close(bracket: Char): SnapshotWriter {
        out.append(bracket)
        needsComma = true
        return this
    }

    /** A value directly after a key never takes a comma; [key] already placed one before the key. */
    private fun separate() {
        if (needsComma && out.last() != ':') out.append(',')
    }

    private inline fun scalar(write: () -> Unit): SnapshotWriter {
        separate()
        write()
        needsComma = true
        return this
    }

    private fun writeString(value: String) {
        out.append('"')
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                char == '"' -> out.append("\\\"")
                char == '\\' -> out.append("\\\\")
                char == '\n' -> out.append("\\n")
                char == '\r' -> out.append("\\r")
                char == '\t' -> out.append("\\t")
                char < ' ' -> out.append(unicodeEscape(char))
                char.isHighSurrogate() -> {
                    val low = value.getOrNull(index + 1)
                    require(low != null && low.isLowSurrogate()) { "unpaired surrogate at index $index" }
                    out.append(char).append(low)
                    index++
                }
                char.isLowSurrogate() -> throw IllegalArgumentException("unpaired surrogate at index $index")
                else -> out.append(char)
            }
            index++
        }
        out.append('"')
    }

    private fun unicodeEscape(char: Char): String =
        "\\u" + char.code.toString(HEX_RADIX).padStart(UNICODE_ESCAPE_DIGITS, '0')

    private companion object {
        const val HEX_RADIX = 16
        const val UNICODE_ESCAPE_DIGITS = 4
    }
}
