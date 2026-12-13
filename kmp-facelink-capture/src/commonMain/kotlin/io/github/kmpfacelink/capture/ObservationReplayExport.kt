package io.github.kmpfacelink.capture

import io.github.kmpfacelink.experimental.ExperimentalTemporalAlgorithm
import io.github.kmpfacelink.experimental.ExperimentalTemporalConfig
import io.github.kmpfacelink.model.LiveLinkBlendShapes
import io.github.kmpfacelink.model.SmoothingConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Turns one coefficient-only take into a `facelink-observation-replay/1` input, the observation
 * lane the same-input replay harness (#1043) and the Kotlin/Rust experimental processors consume.
 *
 * The contract is the one `tools/facelink_conformance/replay_contract.py` validates on master. It
 * admits synthetic input only (`header.synthetic` must be true, input kind
 * `COEFFICIENT_ONLY_SYNTHETIC`), so this exporter refuses a take unless the caller declares it
 * synthetic. Exporting a real calibration take needs that contract to admit authorized captures
 * first; nothing here works around the refusal.
 *
 * Every result record is exported in stream order, pre-roll included, because the pre-roll exists
 * to rebuild the processor's state before the scored spans. Blend shapes stay sparse: a frame
 * without a face carries an empty map and `is_tracking: false`, never zeros. MediaPipe's
 * `_neutral` category is not an ARKit channel and is dropped by name; any other name outside the
 * 52 Live Link channels, and any value outside 0..1, refuses the export instead of being clamped.
 */
internal object ObservationReplayExport {
    const val SCHEMA_VERSION: String = "facelink-observation-replay/1"
    const val INPUT_KIND: String = "COEFFICIENT_ONLY_SYNTHETIC"
    const val SOURCE_CLOCK_ID: String = "camera-capture-timestamp-ms"
    const val CONFIGURATION_ID: String = "calibration-take-export-baseline"
    const val MEDIAPIPE_NEUTRAL_CATEGORY: String = "_neutral"

    /** One take is one tracking epoch: the estimator's state carries over only inside a take. */
    private const val EPOCH_ID = "1"
    private const val SOURCE_PROCESSING_REVISION = "0"
    private const val NS_PER_MS = 1_000_000L

    private val channels: Set<String> = LiveLinkBlendShapes.names.toSet()
    private val json = Json { prettyPrint = false }

    /** JSONL text, one header line then one line per result record, each ending in `\n`. */
    fun export(manifest: TakeManifest, records: List<InferenceRecord>, declaredSynthetic: Boolean): String {
        require(declaredSynthetic) {
            "$SCHEMA_VERSION admits synthetic input only; a real take cannot be exported until it admits captures"
        }
        require(manifest.storageReceipt.profile == CaptureStorageProfile.COEFFICIENTS_ONLY_V1) {
            "only coefficient-only takes are exported"
        }
        require(records.isNotEmpty()) { "a replay input needs at least one frame" }
        require(records.size == manifest.inferenceResults) { "record count differs from the take manifest" }
        val names = manifest.blendshapeNames
        require(names.size == InferenceRecordFormat.BLENDSHAPE_COUNT) { "the take does not name its blend shapes" }
        require(names.toSet().size == names.size) { "blend shape names must be unique" }
        names.forEach { name ->
            require(name == MEDIAPIPE_NEUTRAL_CATEGORY || name in channels) { "unknown blend shape name $name" }
        }
        val context = context(manifest)
        return buildString {
            append(json.encodeToString(JsonElement.serializer(), header(manifest))).append('\n')
            records.forEachIndexed { index, record ->
                val frame = frame(index + 1, record, names, context)
                append(json.encodeToString(JsonElement.serializer(), frame)).append('\n')
            }
        }
    }

    private fun context(manifest: TakeManifest): JsonObject = buildJsonObject {
        put("source_session_id", manifest.takeId)
        put("epoch_id", EPOCH_ID)
        put("source_processing_revision", SOURCE_PROCESSING_REVISION)
        val condition = manifest.condition
        put(
            "source_configuration_id",
            "${condition.runningMode}:${condition.delegate}:${condition.modelSha256}",
        )
    }

    private fun header(manifest: TakeManifest): JsonObject = buildJsonObject {
        put("kind", "header")
        put("schema_version", SCHEMA_VERSION)
        put("fixture_id", "calibration-take:${manifest.takeId}")
        put("run_id", manifest.studyRun.runId)
        put("synthetic", true)
        put("input_kind", INPUT_KIND)
        put("source_clock_id", SOURCE_CLOCK_ID)
        put("processing", processing())
    }

    /**
     * BASELINE: no temporal filter, calibration or selection route, so the processor passes the
     * estimator's values through. The temporal parameters are the SDK's own defaults
     * ([ExperimentalTemporalConfig] with [ExperimentalTemporalAlgorithm.NONE]); the contract requires
     * them to be present and NONE does not read them.
     */
    private fun processing(): JsonObject {
        val defaults = ExperimentalTemporalConfig(ExperimentalTemporalAlgorithm.NONE)
        val categories = defaults.categories
        return buildJsonObject {
            put("configuration_id", CONFIGURATION_ID)
            put("mode", "BASELINE")
            put(
                "temporal",
                buildJsonObject {
                    put("algorithm", ExperimentalTemporalAlgorithm.NONE.name)
                    put("one_euro", oneEuro(defaults.oneEuro))
                    put(
                        "categories",
                        buildJsonObject {
                            put("mouth", oneEuro(categories.mouthConfig))
                            put("eye", oneEuro(categories.eyeConfig))
                            put("brow", oneEuro(categories.browConfig))
                            put("cheek", oneEuro(categories.cheekConfig))
                            put("jaw", oneEuro(categories.jawConfig))
                            put("other", oneEuro(categories.otherConfig))
                        },
                    )
                    put("reset_gap_ms", defaults.resetGapMs.toString())
                },
            )
            put("selection_routes", buildJsonObject {})
            put("calibration", JsonNull)
        }
    }

    private fun oneEuro(config: SmoothingConfig.OneEuro): JsonObject = buildJsonObject {
        put("min_cutoff_hz", config.minCutoff)
        put("beta", config.beta)
        put("d_cutoff_hz", config.dCutoff)
        put("prediction_ms", config.predictionMs)
    }

    private fun frame(sequence: Int, record: InferenceRecord, names: List<String>, context: JsonObject): JsonObject {
        require(record.captureTimestampNs >= 0L) { "capture timestamps must not be negative" }
        val coefficients = record.blendshapes
        val tracking = record.hasFace && !record.inferenceFailed && coefficients != null
        return buildJsonObject {
            put("kind", "frame")
            put("observation_sequence", sequence.toString())
            put("context", context)
            put("timestamp_ms", (record.captureTimestampNs / NS_PER_MS).toString())
            put("is_tracking", tracking)
            put("blend_shapes", if (tracking) shapes(requireNotNull(coefficients), names) else JsonObject(emptyMap()))
        }
    }

    private fun shapes(values: FloatArray, names: List<String>): JsonObject {
        val shapes = LinkedHashMap<String, JsonElement>()
        values.forEachIndexed { index, value ->
            val name = names[index]
            if (name == MEDIAPIPE_NEUTRAL_CATEGORY) return@forEachIndexed
            require(value.isFinite() && value in 0f..1f) { "blend shape $name is outside 0..1" }
            shapes[name] = JsonPrimitive(value)
        }
        return JsonObject(shapes)
    }
}
