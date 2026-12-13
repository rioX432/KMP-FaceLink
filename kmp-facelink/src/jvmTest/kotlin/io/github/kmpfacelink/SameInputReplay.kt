package io.github.kmpfacelink

import io.github.kmpfacelink.internal.onnx.FaceDetector
import io.github.kmpfacelink.internal.onnx.JvmObservationContext
import io.github.kmpfacelink.internal.onnx.LandmarkInference
import io.github.kmpfacelink.internal.onnx.OnnxModelLoader
import io.github.kmpfacelink.internal.onnx.inferOnnxFrame
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.SmoothingConfig
import io.github.kmpfacelink.util.createFaceSmoother
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.security.MessageDigest

internal const val SAME_INPUT_MANIFEST_SCHEMA = "facelink-same-input-replay/1"
internal const val ARM_STREAM_SCHEMA = "facelink-arm-stream/1"
internal const val FACELINK_ONNX_IMPLEMENTATION = "kmp-facelink-jvm-onnx"
internal const val FACELINK_LIVE_STREAM_IMPLEMENTATION = "kmp-facelink-android-mediapipe"
internal const val ARM_TIMING_CLOCK_ID = "jvm-nanotime-since-arm-start"

private const val RGBA_BYTES = 4
private const val BGR_BYTES = 3
private const val RED = 0
private const val GREEN = 1
private const val BLUE = 2
private const val ALPHA = 3
private const val OPAQUE = 0xFF
private const val BYTE_MASK = 0xFF
private const val PIXEL_FORMAT = "RGBA_8888"
private const val PRE_ROLL = "PRE_ROLL"
private const val ADMITTED = "ADMITTED"

/** One admitted frame of a `facelink-same-input-replay/1` clip, with its source identity. */
internal class SameInputFrame(
    val frameId: String,
    val epochId: String,
    val phase: String,
    val sourceTimestampMs: Long,
    val decodedSha256: String,
)

/** The parts of a validated manifest that an adapter needs; pixels are verified separately. */
internal class SameInputClip(
    val manifestSha256: String,
    val synthetic: Boolean,
    val sessionId: String,
    val width: Int,
    val height: Int,
    val mirrored: Boolean,
    val framesSha256: String,
    val admitted: List<SameInputFrame>,
)

/**
 * One FaceLink processing arm over the decoded-RGB lane. [smoothing] null is the raw estimator output;
 * otherwise the production live smoother for that config corrects it, reset after tracking loss as the
 * Android `FaceResultProcessor.resetSmoothingAfterTrackingLoss` does.
 */
internal class FaceLinkArmSpec(val armId: String, val smoothing: SmoothingConfig?)

/**
 * Reads a manifest that `same_input_contract.py` has already validated strictly. Only the fields an adapter
 * consumes are read, and the decoded pixel format and source kind are checked again here.
 */
internal fun parseSameInputManifest(bytes: ByteArray): SameInputClip {
    val manifest = runCatching { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject }
        .getOrElse { throw ReplayInputException("manifest is not a JSON object") }
    inputCheck(manifest.string("schema_version") == SAME_INPUT_MANIFEST_SCHEMA) {
        "manifest schema_version must be $SAME_INPUT_MANIFEST_SCHEMA"
    }
    val camera = manifest.obj("camera")
    inputCheck(camera.string("pixel_format") == PIXEL_FORMAT) { "pixel_format must be $PIXEL_FORMAT" }
    val admitted = manifest.field("frames").jsonArray.map { it.jsonObject }
        .filter { it.string("arrival") == ADMITTED }
        .map { frame ->
            SameInputFrame(
                frameId = frame.string("frame_id"),
                epochId = frame.string("epoch_id"),
                phase = frame.string("phase"),
                sourceTimestampMs = frame.long("source_timestamp_ms"),
                decodedSha256 = frame.string("decoded_sha256"),
            )
        }
    return SameInputClip(
        manifestSha256 = sha256Hex(bytes),
        synthetic = manifest.field("synthetic").jsonPrimitive.content.toBooleanStrict(),
        sessionId = manifest.string("session_id"),
        width = camera.field("width").jsonPrimitive.content.toInt(),
        height = camera.field("height").jsonPrimitive.content.toInt(),
        mirrored = camera.field("mirrored").jsonPrimitive.content.toBooleanStrict(),
        framesSha256 = manifest.string("frames_sha256"),
        admitted = admitted,
    )
}

/** Splits the decoded frames file, refusing any frame whose bytes are not the ones the manifest pins. */
internal fun loadDecodedFrames(clip: SameInputClip, data: ByteArray): List<ByteArray> {
    val size = clip.width * clip.height * RGBA_BYTES
    inputCheck(data.size == size * clip.admitted.size) {
        "frames file holds ${data.size} bytes, expected ${size * clip.admitted.size}"
    }
    inputCheck(sha256Hex(data) == clip.framesSha256) { "frames file SHA-256 differs from manifest" }
    return clip.admitted.mapIndexed { index, frame ->
        data.copyOfRange(index * size, (index + 1) * size).also { pixels ->
            inputCheck(sha256Hex(pixels) == frame.decodedSha256) {
                "decoded pixels of frame ${frame.frameId} differ from the manifest"
            }
        }
    }
}

private inline fun inputCheck(condition: Boolean, message: () -> String) {
    if (!condition) throw ReplayInputException(message())
}

/**
 * Converts canonical straight RGBA to the `TYPE_3BYTE_BGR` image the desktop pipeline infers. Alpha must be
 * opaque: compositing a translucent pixel would be a preprocessing choice this adapter refuses to make.
 */
internal fun rgbaToBgrImage(rgba: ByteArray, width: Int, height: Int): BufferedImage {
    val image = BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR)
    val target = (image.raster.dataBuffer as DataBufferByte).data
    for (pixel in 0 until width * height) {
        val source = pixel * RGBA_BYTES
        require(rgba[source + ALPHA].toInt() and BYTE_MASK == OPAQUE) { "pixel $pixel is not opaque" }
        target[pixel * BGR_BYTES] = rgba[source + BLUE]
        target[pixel * BGR_BYTES + 1] = rgba[source + GREEN]
        target[pixel * BGR_BYTES + 2] = rgba[source + RED]
    }
    return image
}

/** Runs one arm over every admitted frame, pre-roll included, from a cold start. Header row first. */
internal fun runFaceLinkArm(
    clip: SameInputClip,
    frames: List<ByteArray>,
    spec: FaceLinkArmSpec,
    sourceSha: String,
): List<String> {
    require(SHA1_PATTERN.matches(sourceSha)) { "implementation source SHA must be 40 lowercase hex" }
    require(frames.size == clip.admitted.size) { "one decoded frame per admitted manifest frame is required" }
    val rows = mutableListOf(armHeader(clip, spec, sourceSha, available = true).toString())
    val loader = OnnxModelLoader()
    try {
        loader.loadModels()
        val detector = FaceDetector(loader.detection)
        val landmarks = LandmarkInference(loader.landmark)
        // A fresh context per arm: no tracking or epoch state is carried in from another take.
        val context = JvmObservationContext(sessionInstanceId = SessionInstanceId("same-input:${spec.armId}"))
        val smoother = spec.smoothing?.let { requireNotNull(it.createFaceSmoother()) { "config creates no smoother" } }
        val origin = System.nanoTime()
        clip.admitted.forEachIndexed { index, frame ->
            val submitNs = System.nanoTime() - origin
            val image = rgbaToBgrImage(frames[index], clip.width, clip.height)
            val snapshot = context.snapshot(frame.sourceTimestampMs, clip.width, clip.height)
            val data = context.inferOnnxFrame(image, snapshot, detector, landmarks, null)
            val resultNs = System.nanoTime() - origin
            val raw = if (data.isTracking) HashMap(data.blendShapes) else null
            val output = when {
                raw == null -> null.also { smoother?.reset() }
                smoother == null -> raw
                else -> HashMap(smoother.smooth(raw, frame.sourceTimestampMs))
            }
            val emitNs = System.nanoTime() - origin
            rows += armRecord(clip, frame, raw, output, longArrayOf(submitNs, resultNs, emitNs)).toString()
        }
    } finally {
        loader.release()
    }
    return rows
}

/** The JVM tracker has no asynchronous paced path, so the LIVE_STREAM lane is reported, never substituted. */
internal fun liveStreamUnavailableArm(clip: SameInputClip, armId: String, sourceSha: String): List<String> {
    require(SHA1_PATTERN.matches(sourceSha)) { "implementation source SHA must be 40 lowercase hex" }
    return listOf(armHeader(clip, FaceLinkArmSpec(armId, null), sourceSha, available = false).toString())
}

internal fun faceLinkConfigurationId(spec: FaceLinkArmSpec, available: Boolean): String =
    if (available) "jvm-onnx-image;smoothing=${spec.smoothing ?: "none"}" else "android-mediapipe-live-stream"

private fun armHeader(clip: SameInputClip, spec: FaceLinkArmSpec, sourceSha: String, available: Boolean): JsonObject {
    val configurationId = faceLinkConfigurationId(spec, available)
    return buildJsonObject {
        put("kind", "header")
        put("schema_version", ARM_STREAM_SCHEMA)
        put("synthetic", clip.synthetic)
        put("arm_id", spec.armId)
        put(
            "implementation",
            buildJsonObject {
                put("name", if (available) FACELINK_ONNX_IMPLEMENTATION else FACELINK_LIVE_STREAM_IMPLEMENTATION)
                put("source_sha", sourceSha)
                put("configuration_id", configurationId)
                put("configuration_sha256", configurationSha256(configurationId))
            },
        )
        put("lane", "DECODED_RGB")
        put("running_mode", if (available) "IMAGE" else "LIVE_STREAM")
        put("execution", if (available) "OFFLINE_SYNCHRONOUS" else "PACED_ASYNC")
        put("lane_status", if (available) "AVAILABLE" else "UNAVAILABLE")
        put("unavailable_reason", if (available) JsonNull else JsonPrimitive(LIVE_STREAM_UNAVAILABLE))
        put("input_manifest_sha256", clip.manifestSha256)
        put("lane_input_sha256", clip.framesSha256)
        put("source_session_id", clip.sessionId)
        // The desktop pipeline never flips the image it is given.
        put("mirrored_before_inference", false)
        put("upstream_corrections", JsonArray(emptyList()))
        put("corrections", corrections(spec.smoothing))
        put("timing_clock_id", if (available) JsonPrimitive(ARM_TIMING_CLOCK_ID) else JsonNull)
    }
}

private fun corrections(smoothing: SmoothingConfig?): JsonArray = buildJsonArray {
    if (smoothing != null) {
        add(
            buildJsonObject {
                put("id", "live-smoother:$smoothing")
                put("kind", "TEMPORAL")
            },
        )
    }
}

private fun armRecord(
    clip: SameInputClip,
    frame: SameInputFrame,
    raw: Map<BlendShape, Float>?,
    output: Map<BlendShape, Float>?,
    timing: LongArray,
): JsonObject = buildJsonObject {
    put("kind", "result")
    put("frame_id", frame.frameId)
    put("session_id", clip.sessionId)
    put("epoch_id", frame.epochId)
    put("source_timestamp_ms", frame.sourceTimestampMs.toString())
    put("input_sha256", frame.decodedSha256)
    put("status", if (raw == null) "UNTRACKED" else "TRACKED")
    put("pre_roll", frame.phase == PRE_ROLL)
    put(
        "timing",
        buildJsonObject {
            put("submit_ns", timing[0].toString())
            put("result_ns", timing[1].toString())
            put("emit_ns", timing[2].toString())
        },
    )
    // Untracked frames carry null coefficients: nothing was estimated, which is not the same as zero.
    put("raw", raw?.let(::shapesJson) ?: JsonNull)
    put("output", output?.let(::shapesJson) ?: JsonNull)
}

private fun configurationSha256(configurationId: String): String {
    val identity = "$configurationId|detection=${OnnxModelLoader.DETECTION_MODEL_SHA256}|" +
        "landmark=${OnnxModelLoader.LANDMARK_MODEL_SHA256}"
    return sha256Hex(identity.encodeToByteArray())
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private const val LIVE_STREAM_UNAVAILABLE =
    "the JVM ONNX tracker has no asynchronous LIVE_STREAM path and no device runs here; " +
        "IMAGE results are never reported as LIVE_STREAM"
