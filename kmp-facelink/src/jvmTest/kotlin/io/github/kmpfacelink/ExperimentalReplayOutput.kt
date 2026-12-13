@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import io.github.kmpfacelink.experimental.ExperimentalFacePacket
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.ExperimentalPacketStatus
import io.github.kmpfacelink.model.AppliedTransform
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.CalibrationPhase
import io.github.kmpfacelink.model.CandidateObservation
import io.github.kmpfacelink.model.CandidateSelectionProvenance
import io.github.kmpfacelink.model.FaceObservationProvenance
import io.github.kmpfacelink.model.FacePipelineKind
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.InferenceMaterialization
import io.github.kmpfacelink.model.TrackedFace
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val OUTPUT_SCHEMA_VERSION = "facelink-observation-output/1"
internal const val SUPPORTED_SUBSET = "COEFFICIENT_ESTIMATOR_CALIBRATION_TEMPORAL_V1"
internal const val LANDMARK_SUPPORTED_SUBSET = "LANDMARK_APERTURE_CALIBRATION_TEMPORAL_V1"

internal fun syntheticTrackedFrame(frame: ReplayFrame): FaceTrackingData {
    val epoch = syntheticEpoch(frame.context, frame.estimator)
    val provenance = FaceObservationProvenance(
        contextEpochId = frame.context.epochId,
        faceIndex = 0,
        pipelineKind = FacePipelineKind.PRIMARY,
        appliedTransforms = emptyList<AppliedTransform>(),
        calibrationPhase = CalibrationPhase.DISABLED,
        calibrationStateRevision = 0u,
        processingStateRevision = frame.context.sourceProcessingRevision,
        materialization = InferenceMaterialization.FULL_INFERENCE,
        emittedBlendShapes = frame.blendShapes.keys,
    )
    val head = HeadTransform()
    return FaceTrackingData(
        blendShapes = frame.blendShapes,
        headTransform = head,
        landmarks = frame.landmarks,
        sourceImageWidth = frame.sourceImageWidth,
        sourceImageHeight = frame.sourceImageHeight,
        timestampMs = frame.timestampMs,
        isTracking = true,
        faces = listOf(TrackedFace(0, frame.blendShapes, head, landmarks = frame.landmarks, provenance = provenance)),
        contextEpoch = epoch,
    )
}

/** Runs every frame through one real processor and returns the output rows, header first. */
internal fun runReplay(input: ReplayInput, implementationSourceSha: String, inputSha256: String): List<String> {
    require(SHA1_PATTERN.matches(implementationSourceSha)) { "implementation source SHA must be 40 lowercase hex" }
    require(SHA256_PATTERN.matches(inputSha256)) { "input SHA-256 must be 64 lowercase hex" }
    val processor = ExperimentalFaceProcessor(input.header.config)
    val rows = ArrayList<String>(input.frames.size + 1)
    rows += headerRow(input.header, implementationSourceSha, inputSha256).toString()
    for (frame in input.frames) {
        val packet = processor.process(frame.toFaceTrackingData())
        require(packet.observationSequence == frame.observationSequence) {
            "processor sequence ${packet.observationSequence} differs from input ${frame.observationSequence}"
        }
        rows += frameRow(frame, packet).toString()
    }
    return rows
}

internal val SHA1_PATTERN = Regex("^[0-9a-f]{40}$")
internal val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")

private fun headerRow(header: ReplayHeader, sourceSha: String, inputSha: String) = buildJsonObject {
    put("kind", "header")
    put("schema_version", OUTPUT_SCHEMA_VERSION)
    put("fixture_id", header.fixtureId)
    put("run_id", header.runId)
    put("implementation", "kotlin")
    put("implementation_source_sha", sourceSha)
    put("input_sha256", inputSha)
    put("supported_subset", if (header.estimator == null) SUPPORTED_SUBSET else LANDMARK_SUPPORTED_SUBSET)
}

private fun frameRow(frame: ReplayFrame, packet: ExperimentalFacePacket): JsonObject {
    val accepted = packet.status == ExperimentalPacketStatus.ACCEPTED
    val receipt = packet.candidateReceipt
    val estimator = when (packet.status) {
        ExperimentalPacketStatus.ACCEPTED -> receipt?.estimator.orEmpty()
        ExperimentalPacketStatus.NO_FACE -> emptyMap()
        ExperimentalPacketStatus.REJECTED_INPUT -> frame.blendShapes
    }
    val noFace = packet.status == ExperimentalPacketStatus.NO_FACE
    return buildJsonObject {
        put("kind", "frame")
        put("observation_sequence", frame.observationSequence.toString())
        put("input_context", contextJson(frame.context))
        put("timestamp_ms", frame.timestampMs.toString())
        put("status", packet.status.name)
        put("rejection", packet.rejection?.name?.let(::JsonPrimitive) ?: JsonNull)
        put("estimator", shapesJson(estimator))
        put("alternatives", if (accepted) alternativesJson(receipt?.alternatives.orEmpty()) else JsonNull)
        put("selected", if (accepted) shapesJson(receipt?.selected.orEmpty()) else JsonNull)
        put("selection_provenance", if (accepted) provenanceJson(receipt?.selectionProvenance.orEmpty()) else JsonNull)
        put("trial", planeJson(packet.processedBlendShapes, accepted || noFace))
        put("published", planeJson(packet.publishedBlendShapes, accepted || noFace))
        put("processing", processingJson(packet))
    }
}

private fun planeJson(plane: Map<BlendShape, Float>?, present: Boolean): JsonElement =
    if (present) shapesJson(plane.orEmpty()) else JsonNull

private fun contextJson(context: ReplayContext) = buildJsonObject {
    put("source_session_id", context.sourceSessionId)
    put("epoch_id", context.epochId.toString())
    put("source_processing_revision", context.sourceProcessingRevision.toString())
    put("source_configuration_id", context.sourceConfigurationId)
}

/** Keys are sorted so the output is byte-stable regardless of map iteration order. */
internal fun shapesJson(values: Map<BlendShape, Float>): JsonObject = JsonObject(
    values.entries.sortedBy { it.key.arKitName }.associate { (shape, value) ->
        shape.arKitName to (JsonPrimitive(value) as JsonElement)
    },
)

private fun alternativesJson(alternatives: List<CandidateObservation>): JsonArray =
    JsonArray(alternatives.sortedBy { it.producerId }.map(::alternativeJson))

private fun alternativeJson(alternative: CandidateObservation) = buildJsonObject {
    put("producer_id", alternative.producerId)
    put("implementation_revision", alternative.implementationRevision)
    put("semantic_id", alternative.semanticId)
    put("semantic_intent", alternative.semanticIntent.name)
    put("proposed_target", alternative.proposedTarget?.arKitName?.let(::JsonPrimitive) ?: JsonNull)
    put("value", alternative.value?.let(::JsonPrimitive) ?: JsonNull)
    put("readiness", alternative.readiness.name)
    put("reason", alternative.reason?.let(::JsonPrimitive) ?: JsonNull)
}

private fun provenanceJson(entries: List<CandidateSelectionProvenance>): JsonArray =
    JsonArray(entries.sortedBy { it.target.arKitName }.map(::selectionJson))

private fun selectionJson(entry: CandidateSelectionProvenance) = buildJsonObject {
    put("target", entry.target.arKitName)
    put("source", entry.source.name)
    put("producer_id", entry.producerId?.let(::JsonPrimitive) ?: JsonNull)
    put("mode", entry.mode?.name?.let(::JsonPrimitive) ?: JsonNull)
    put("reason", entry.reason?.let(::JsonPrimitive) ?: JsonNull)
}

private fun processingJson(packet: ExperimentalFacePacket) = buildJsonObject {
    val receipt = packet.processing
    put("configuration_id", receipt.configurationId)
    put("mode", receipt.mode.name)
    put("temporal_algorithm_id", receipt.temporalAlgorithmId)
    put("profile_tag", receipt.profileTag?.let(::JsonPrimitive) ?: JsonNull)
    put("source_processing_revision", receipt.sourceProcessingRevision?.toString()?.let(::JsonPrimitive) ?: JsonNull)
    put("dynamics_reset", receipt.dynamicsReset)
    put("processing_duration_ns", receipt.processingDurationNs?.toString()?.let(::JsonPrimitive) ?: JsonNull)
    put("timing_status", receipt.timingStatus.name)
}
