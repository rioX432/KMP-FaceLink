package io.github.kmpfacelink

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.SmoothingConfig
import io.github.kmpfacelink.util.createFaceSmoother
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal const val LIVE_SMOOTHER_SCHEMA_VERSION = "facelink-live-smoother-replay/1"
internal const val LIVE_SMOOTHER_OUTPUT_SCHEMA_VERSION = "facelink-live-smoother-output/1"

/** Contract identifier of the live smoother that each `smoothing.type` selects. */
private val SMOOTHER_IDS = mapOf(
    "EMA" to "kotlin-live-ema",
    "ONE_EURO" to "kotlin-live-one-euro",
    "CATEGORY_AWARE" to "kotlin-live-category-aware",
    "KALMAN" to "kotlin-live-kalman",
)

/** One `smooth` or `reset` call on the live smoother, in input order. */
internal sealed class LiveSmootherOperation(val sequence: ULong) {
    class Frame(sequence: ULong, val timestampMs: Long, val blendShapes: Map<BlendShape, Float>) :
        LiveSmootherOperation(sequence)

    class Reset(sequence: ULong) : LiveSmootherOperation(sequence)
}

internal class LiveSmootherReplay(
    val fixtureId: String,
    val runId: String,
    val smootherId: String,
    val config: SmoothingConfig,
    val operations: List<LiveSmootherOperation>,
)

/** Whether the first line is a header naming `facelink-live-smoother-replay/1`. */
internal fun declaresLiveSmootherSchema(bytes: ByteArray): Boolean {
    val first = bytes.toString(Charsets.UTF_8).substringBefore('\n')
    val header = runCatching { Json.parseToJsonElement(first).jsonObject }.getOrNull() ?: return false
    val schema = header["schema_version"] as? JsonPrimitive
    return schema?.isString == true && schema.content == LIVE_SMOOTHER_SCHEMA_VERSION
}

/**
 * Reads the canonical snapshot written by `validate_replay_input.py`. Only the structure needed to build real
 * objects is checked again here; the `SmoothingConfig` constructors apply their own `require` checks.
 */
internal fun parseLiveSmootherReplay(bytes: ByteArray): LiveSmootherReplay {
    val rows = bytes.toString(Charsets.UTF_8).split('\n').filter { it.isNotEmpty() }.mapIndexed { index, line ->
        runCatching { Json.parseToJsonElement(line).jsonObject }
            .getOrElse { throw ReplayInputException("line ${index + 1}: not a JSON object") }
    }
    val header = rows.firstOrNull()?.takeIf { it.string("kind") == "header" }
        ?: throw ReplayInputException("line 1: first row must be the header")
    val smoothing = header.obj("smoothing")
    val type = smoothing.string("type")
    return LiveSmootherReplay(
        fixtureId = header.string("fixture_id"),
        runId = header.string("run_id"),
        smootherId = smootherId(type),
        config = smoothingConfig(type, smoothing),
        operations = rows.drop(1).map(::parseOperation),
    )
}

private fun smootherId(type: String): String =
    SMOOTHER_IDS[type] ?: throw ReplayInputException("unsupported smoothing type $type")

private fun smoothingConfig(type: String, smoothing: JsonObject): SmoothingConfig = when (type) {
    "EMA" -> SmoothingConfig.Ema(alpha = smoothing.float("alpha"))
    "ONE_EURO" -> oneEuro(smoothing)
    "CATEGORY_AWARE" -> smoothing.obj("categories").let { categories ->
        SmoothingConfig.CategoryAware(
            mouthConfig = oneEuro(categories.obj("mouth")),
            eyeConfig = oneEuro(categories.obj("eye")),
            browConfig = oneEuro(categories.obj("brow")),
            cheekConfig = oneEuro(categories.obj("cheek")),
            jawConfig = oneEuro(categories.obj("jaw")),
            otherConfig = oneEuro(categories.obj("other")),
        )
    }
    "KALMAN" -> SmoothingConfig.Kalman(
        processNoise = smoothing.float("process_noise"),
        measurementNoise = smoothing.float("measurement_noise"),
        predictionFrames = smoothing.string("prediction_frames").toIntOrNull()
            ?: throw ReplayInputException("prediction_frames must be a decimal Int32 string"),
    )
    else -> throw ReplayInputException("unsupported smoothing type $type")
}

private fun parseOperation(row: JsonObject): LiveSmootherOperation = when (row.string("kind")) {
    "frame" -> LiveSmootherOperation.Frame(
        sequence = row.ulong("sequence"),
        timestampMs = row.long("timestamp_ms"),
        blendShapes = shapes(row.obj("blend_shapes")),
    )
    "reset" -> LiveSmootherOperation.Reset(row.ulong("sequence"))
    else -> throw ReplayInputException("record kind must be frame or reset")
}

/** Drives the smoother `createFaceSmoother()` builds for the header config and returns the rows, header first. */
internal fun runLiveSmootherReplay(
    replay: LiveSmootherReplay,
    implementationSourceSha: String,
    inputSha256: String,
): List<String> {
    require(SHA1_PATTERN.matches(implementationSourceSha)) { "implementation source SHA must be 40 lowercase hex" }
    require(SHA256_PATTERN.matches(inputSha256)) { "input SHA-256 must be 64 lowercase hex" }
    val smoother = requireNotNull(replay.config.createFaceSmoother()) { "smoothing type creates no smoother" }
    val rows = ArrayList<String>(replay.operations.size + 1)
    rows += buildJsonObject {
        put("kind", "header")
        put("schema_version", LIVE_SMOOTHER_OUTPUT_SCHEMA_VERSION)
        put("fixture_id", replay.fixtureId)
        put("run_id", replay.runId)
        put("implementation", "kotlin")
        put("implementation_source_sha", implementationSourceSha)
        put("input_sha256", inputSha256)
        put("smoother_id", replay.smootherId)
    }.toString()
    for (operation in replay.operations) {
        rows += when (operation) {
            is LiveSmootherOperation.Frame -> buildJsonObject {
                // The smoother may return its scratch map, so it is serialized before the next call.
                val smoothed = smoother.smooth(operation.blendShapes, operation.timestampMs)
                put("kind", "frame")
                put("sequence", operation.sequence.toString())
                put("timestamp_ms", operation.timestampMs.toString())
                put("smoothed", shapesJson(smoothed))
            }
            is LiveSmootherOperation.Reset -> buildJsonObject {
                smoother.reset()
                put("kind", "reset")
                put("sequence", operation.sequence.toString())
            }
        }.toString()
    }
    return rows
}
