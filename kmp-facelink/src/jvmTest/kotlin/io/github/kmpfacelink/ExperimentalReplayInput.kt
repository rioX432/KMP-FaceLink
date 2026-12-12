@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.calibration.PersonalFaceCalibration
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationContext
import io.github.kmpfacelink.calibration.PersonalFaceCalibrationSource
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessingConfig
import io.github.kmpfacelink.experimental.ExperimentalPersonalBinding
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.experimental.ExperimentalTemporalAlgorithm
import io.github.kmpfacelink.experimental.ExperimentalTemporalConfig
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CandidateInputIdentity
import io.github.kmpfacelink.model.CandidateObservationInput
import io.github.kmpfacelink.model.CandidateSelectionMode
import io.github.kmpfacelink.model.CandidateSelectionPolicy
import io.github.kmpfacelink.model.CandidateSelectionRoute
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.EstimatorArtifact
import io.github.kmpfacelink.model.FaceTrackingBackend
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.ParticipantEnrollmentBinding
import io.github.kmpfacelink.model.PlatformIdentity
import io.github.kmpfacelink.model.SessionInstanceId
import io.github.kmpfacelink.model.SmoothingConfig
import io.github.kmpfacelink.model.TrackingContextEpoch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Thrown for input that the Python prevalidator should already have rejected. The Kotlin side repeats only the
 * structural checks it needs to build real objects; it never relaxes the contract.
 */
internal class ReplayInputException(message: String) : IllegalArgumentException(message)

internal const val SYNTHETIC_PLATFORM = "synthetic-conformance"

internal data class ReplayContext(
    val sourceSessionId: String,
    val epochId: ULong,
    val sourceProcessingRevision: ULong,
    val sourceConfigurationId: String,
)

internal class ReplayFrame(
    val observationSequence: ULong,
    val context: ReplayContext,
    val timestampMs: Long,
    val isTracking: Boolean,
    val blendShapes: Map<BlendShape, Float>,
)

internal class ReplayHeader(
    val fixtureId: String,
    val runId: String,
    val config: ExperimentalFaceProcessingConfig,
)

internal class ReplayInput(val header: ReplayHeader, val frames: List<ReplayFrame>)

/** Coefficient-only epoch: ARKit-shaped family with no image geometry, so only the estimator branch applies. */
internal fun syntheticEpoch(context: ReplayContext): TrackingContextEpoch = TrackingContextEpoch(
    epochId = context.epochId,
    sessionInstanceId = SessionInstanceId(context.sourceSessionId),
    estimator = EstimatorArtifact(
        FaceTrackingBackend.ARKIT,
        DimensionValue.NotApplicable,
        DimensionValue.NotApplicable,
    ),
    platform = PlatformIdentity(
        SYNTHETIC_PLATFORM,
        DimensionValue.NotApplicable,
        DimensionValue.NotApplicable,
        DimensionValue.Known(context.sourceConfigurationId),
    ),
    runningMode = DimensionValue.NotApplicable,
    resolvedDelegate = DimensionValue.NotApplicable,
    inputWidth = DimensionValue.NotApplicable,
    inputHeight = DimensionValue.NotApplicable,
    mirroredBeforeInference = DimensionValue.NotApplicable,
    configuredTransforms = emptyList(),
    activeBlendShapes = BlendShape.entries.toSet(),
)

/** An untracked frame that still carries values reaches the real MALFORMED_NO_FACE guard unchanged. */
internal fun ReplayFrame.toFaceTrackingData(): FaceTrackingData {
    if (!isTracking) {
        return FaceTrackingData.notTracking(timestampMs).copy(blendShapes = blendShapes)
    }
    return syntheticTrackedFrame(this)
}

internal fun parseReplay(bytes: ByteArray): ReplayInput {
    val lines = bytes.toString(Charsets.UTF_8).split('\n').filter { it.isNotEmpty() }
    if (lines.isEmpty()) throw ReplayInputException("empty replay")
    val rows = lines.mapIndexed { index, line ->
        runCatching { Json.parseToJsonElement(line).jsonObject }
            .getOrElse { throw ReplayInputException("line ${index + 1}: not a JSON object") }
    }
    val header = parseHeader(rows.first())
    val frames = rows.drop(1).mapIndexed { index, row -> parseFrame(row, index + 2) }
    return ReplayInput(header, frames)
}

private fun parseHeader(row: JsonObject): ReplayHeader {
    if (row.string("kind") != "header") throw ReplayInputException("line 1: first row must be the header")
    val processing = row.obj("processing")
    return ReplayHeader(
        fixtureId = row.string("fixture_id"),
        runId = row.string("run_id"),
        config = buildConfig(processing),
    )
}

private fun buildConfig(processing: JsonObject): ExperimentalFaceProcessingConfig {
    val mode = ExperimentalProcessingMode.valueOf(processing.string("mode"))
    val temporal = buildTemporal(processing.obj("temporal"))
    val calibration = processing["calibration"]?.takeUnless { it is JsonNull }?.jsonObject
    val binding = calibration?.let { buildBinding(it) }
    val routes = processing.obj("selection_routes").entries.associate { (target, route) ->
        val item = route.jsonObject
        val shape = BlendShape.fromArKitName(target) ?: throw ReplayInputException("unknown channel $target")
        shape to CandidateSelectionRoute(
            producerId = item.string("producer_id"),
            mode = CandidateSelectionMode.valueOf(item.string("mode")),
            alternativeWeight = item.float("alternative_weight"),
        )
    }
    return ExperimentalFaceProcessingConfig(
        configurationId = processing.string("configuration_id"),
        mode = mode,
        selectionPolicy = CandidateSelectionPolicy(routes),
        temporal = temporal,
        personalBinding = binding,
    )
}

private fun buildTemporal(temporal: JsonObject): ExperimentalTemporalConfig {
    val categories = temporal.obj("categories")
    return ExperimentalTemporalConfig(
        algorithm = ExperimentalTemporalAlgorithm.valueOf(temporal.string("algorithm")),
        oneEuro = oneEuro(temporal.obj("one_euro")),
        categories = SmoothingConfig.CategoryAware(
            mouthConfig = oneEuro(categories.obj("mouth")),
            eyeConfig = oneEuro(categories.obj("eye")),
            browConfig = oneEuro(categories.obj("brow")),
            cheekConfig = oneEuro(categories.obj("cheek")),
            jawConfig = oneEuro(categories.obj("jaw")),
            otherConfig = oneEuro(categories.obj("other")),
        ),
        resetGapMs = temporal.long("reset_gap_ms"),
    )
}

private fun oneEuro(params: JsonObject) = SmoothingConfig.OneEuro(
    minCutoff = params.float("min_cutoff_hz"),
    beta = params.float("beta"),
    dCutoff = params.float("d_cutoff_hz"),
    predictionMs = params.float("prediction_ms"),
)

private fun buildBinding(calibration: JsonObject): ExperimentalPersonalBinding {
    val context = parseContext(calibration.obj("binding"))
    val fittingContext = PersonalFaceCalibrationContext(
        enrollment = ParticipantEnrollmentBinding(calibration.string("enrollment_binding")),
        epoch = syntheticEpoch(context),
        processingRevision = context.sourceProcessingRevision,
        preprocessingId = calibration.string("preprocessing_id"),
    )
    val neutral = fitTake(calibration["neutral_take"], context)
    val activation = calibration.obj("activation_takes").entries.associate { (name, take) ->
        val shape = BlendShape.fromArKitName(name) ?: throw ReplayInputException("unknown channel $name")
        shape to fitTake(take, context)
    }
    // The real fitter derives every range; nothing here supplies an expected value.
    val profile = PersonalFaceCalibration.fit(
        context = fittingContext,
        source = PersonalFaceCalibrationSource.ESTIMATOR,
        neutral = neutral,
        activation = activation,
        expiresAtTimestampMs = calibration.long("expires_at_ms"),
    ) ?: throw ReplayInputException("calibration produced no usable channel")
    return ExperimentalPersonalBinding(calibration.string("profile_tag"), fittingContext, profile)
}

private fun fitTake(take: JsonElement?, context: ReplayContext): List<CandidateObservationInput> =
    (take ?: throw ReplayInputException("missing calibration take")).jsonArray.map { sample ->
        val item = sample.jsonObject
        CandidateObservationInput(
            identity = CandidateInputIdentity(
                contextEpochId = context.epochId,
                processingStateRevision = context.sourceProcessingRevision,
                faceIndex = 0,
                timestampMs = item.long("timestamp_ms"),
            ),
            estimator = shapes(item.obj("values")),
        )
    }

private fun parseFrame(row: JsonObject, lineNumber: Int): ReplayFrame {
    if (row.string("kind") != "frame") throw ReplayInputException("line $lineNumber: expected a frame row")
    return ReplayFrame(
        observationSequence = row.ulong("observation_sequence"),
        context = parseContext(row.obj("context")),
        timestampMs = row.long("timestamp_ms"),
        isTracking = row.boolean("is_tracking"),
        blendShapes = shapes(row.obj("blend_shapes")),
    )
}

private fun parseContext(context: JsonObject) = ReplayContext(
    sourceSessionId = context.string("source_session_id"),
    epochId = context.ulong("epoch_id"),
    sourceProcessingRevision = context.ulong("source_processing_revision"),
    sourceConfigurationId = context.string("source_configuration_id"),
)

private fun shapes(values: JsonObject): Map<BlendShape, Float> = values.entries.associate { (name, value) ->
    (BlendShape.fromArKitName(name) ?: throw ReplayInputException("unknown channel $name")) to
        value.jsonPrimitive.content.toFloat()
}

private fun JsonObject.field(key: String): JsonElement =
    this[key] ?: throw ReplayInputException("missing key $key")

private fun JsonObject.obj(key: String): JsonObject = field(key).jsonObject

private fun JsonObject.string(key: String): String =
    field(key).jsonPrimitive.takeIf { it.isString }?.content ?: throw ReplayInputException("$key must be a string")

private fun JsonObject.float(key: String): Float = field(key).jsonPrimitive.content.toFloat()

private fun JsonObject.boolean(key: String): Boolean =
    (field(key) as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: throw ReplayInputException("$key must be bool")

private fun JsonObject.long(key: String): Long =
    string(key).toLongOrNull() ?: throw ReplayInputException("$key must be a decimal Int64 string")

private fun JsonObject.ulong(key: String): ULong =
    string(key).toULongOrNull() ?: throw ReplayInputException("$key must be a decimal UInt64 string")
