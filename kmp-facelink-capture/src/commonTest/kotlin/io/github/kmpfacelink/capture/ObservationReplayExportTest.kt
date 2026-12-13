@file:Suppress("MaxLineLength") // The golden replay lines are compared verbatim, one JSON object per line.

package io.github.kmpfacelink.capture

import io.github.kmpfacelink.model.LiveLinkBlendShapes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ObservationReplayExportTest {

    @Test
    fun syntheticTakeMatchesTheGoldenReplayInput() {
        val exported = export()

        val actual = exported.lines().filter(String::isNotEmpty).map(::normalized)
        val expected = GOLDEN_JSONL.lines().filter(String::isNotEmpty).map(::normalized)

        assertEquals(expected, actual)
        assertTrue(exported.endsWith("\n"))
    }

    @Test
    fun headerDeclaresASyntheticBaselineWithoutRoutesOrCalibration() {
        val header = lines(export()).first()

        assertEquals("header", header.string("kind"))
        assertEquals(ObservationReplayExport.SCHEMA_VERSION, header.string("schema_version"))
        assertEquals(ObservationReplayExport.INPUT_KIND, header.string("input_kind"))
        assertEquals(TakeFixtures.RUN_ID, header.string("run_id"))
        assertTrue(header.getValue("synthetic").jsonPrimitive.boolean)
        val processing = header.getValue("processing").jsonObject
        assertEquals("BASELINE", processing.string("mode"))
        assertEquals("NONE", processing.getValue("temporal").jsonObject.string("algorithm"))
        assertEquals(JsonObject(emptyMap()), processing.getValue("selection_routes"))
        assertEquals(JsonNull, processing.getValue("calibration"))
    }

    @Test
    fun framesKeepStreamOrderSparseShapesAndCaptureClock() {
        val frames = lines(export()).drop(1)

        assertEquals(listOf("1", "2", "3", "4"), frames.map { it.string("observation_sequence") })
        assertEquals(listOf("1000", "1033", "1066", "1099"), frames.map { it.string("timestamp_ms") })
        assertEquals(
            listOf(true, false, false, true),
            frames.map { it.getValue("is_tracking").jsonPrimitive.boolean },
        )
        val first = frames[0].getValue("blend_shapes").jsonObject
        assertEquals(LiveLinkBlendShapes.names.size - 1, first.size)
        assertFalse(ObservationReplayExport.MEDIAPIPE_NEUTRAL_CATEGORY in first)
        assertFalse("tongueOut" in first, "a channel the estimator does not produce must stay absent")
        assertEquals(0.5, first.getValue("jawOpen").jsonPrimitive.doubleOrNull)
        assertEquals(0.25, first.getValue("eyeBlinkLeft").jsonPrimitive.doubleOrNull)
        assertEquals(JsonObject(emptyMap()), frames[1].getValue("blend_shapes"))
        assertEquals(JsonObject(emptyMap()), frames[2].getValue("blend_shapes"))
        val context = frames[3].getValue("context").jsonObject
        assertEquals(TakeFixtures.TAKE_ID, context.string("source_session_id"))
        assertEquals("1", context.string("epoch_id"))
    }

    @Test
    fun exportRefusesWhatTheContractOrTheTakeDoesNotSupport() {
        val records = records()
        val manifest = TakeFixtures.manifest(records = records.size)
        val pixels = TakeFixtures.manifest(
            records.size,
            receipt = CaptureStorageReceipt(
                CaptureStorageProfile.CANONICAL_RGBA_240X320_V1,
                CapturePixelSemantics.EXACT_ANDROID_INFERENCE_INPUT,
                CaptureStorageReceipt.CANONICAL_WIDTH,
                CaptureStorageReceipt.CANONICAL_HEIGHT,
                CaptureStorageReceipt.CANONICAL_WIDTH,
                CaptureStorageReceipt.CANONICAL_HEIGHT,
                "UPRIGHT",
                "MIRRORED",
                "synthetic",
            ),
        )
        val empty = TakeFixtures.manifest(0)
        val miscounted = TakeFixtures.manifest(records.size + 1)

        assertFailsWith<IllegalArgumentException> {
            ObservationReplayExport.export(manifest, records, declaredSynthetic = false)
        }
        assertFailsWith<IllegalArgumentException> {
            ObservationReplayExport.export(pixels, records, declaredSynthetic = true)
        }
        assertFailsWith<IllegalArgumentException> {
            ObservationReplayExport.export(empty, emptyList(), declaredSynthetic = true)
        }
        assertFailsWith<IllegalArgumentException> {
            ObservationReplayExport.export(miscounted, records, declaredSynthetic = true)
        }
    }

    @Test
    fun unknownDuplicateOrOutOfRangeCoefficientsAreRefusedNotRepaired() {
        val records = records()
        val names = TakeFixtures.mediaPipeNames()
        val unknown = names.toMutableList().also { it[1] = "notAChannel" }
        val duplicate = names.toMutableList().also { it[1] = it[2] }
        val tooLarge = records.toMutableList().also { list ->
            list[0] = record(0, CapturePhase.PRE_ROLL, values = mapOf("jawOpen" to OUT_OF_RANGE))
        }
        val manifest = TakeFixtures.manifest(records.size)

        listOf(unknown, duplicate).map { TakeFixtures.manifest(records.size, names = it) }.forEach { badNames ->
            assertFailsWith<IllegalArgumentException> {
                ObservationReplayExport.export(badNames, records, declaredSynthetic = true)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            ObservationReplayExport.export(manifest, tooLarge, declaredSynthetic = true)
        }
    }

    private fun export(): String {
        val records = records()
        return ObservationReplayExport.export(
            TakeFixtures.manifest(records = records.size),
            records,
            declaredSynthetic = true,
        )
    }

    private fun lines(text: String): List<JsonObject> =
        text.lines().filter(String::isNotEmpty).map { Json.parseToJsonElement(it).jsonObject }

    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content

    private companion object {
        const val START_NS = 1_000_000_000L
        const val FRAME_NS = 33_333_333L
        const val OUT_OF_RANGE = 1.5f

        fun records(): List<InferenceRecord> = listOf(
            record(
                0,
                CapturePhase.PRE_ROLL,
                values = mapOf("_neutral" to 0.75f, "jawOpen" to 0.5f, "eyeBlinkLeft" to 0.25f),
            ),
            record(1, CapturePhase.NEUTRAL, hasFace = false),
            record(2, CapturePhase.NEUTRAL, inferenceFailed = true),
            record(3, CapturePhase.ACTED, values = mapOf("jawOpen" to 1f, "cheekPuff" to 0.125f)),
        )

        fun record(
            index: Int,
            phase: CapturePhase,
            hasFace: Boolean = true,
            inferenceFailed: Boolean = false,
            values: Map<String, Float>? = null,
        ): InferenceRecord {
            val names = TakeFixtures.mediaPipeNames()
            val coefficients = values?.let { byName ->
                FloatArray(InferenceRecordFormat.BLENDSHAPE_COUNT) { slot -> byName[names[slot]] ?: 0f }
            }
            return InferenceRecord(
                analysisFrameSeq = index,
                captureTimestampNs = START_NS + index * FRAME_NS,
                resultElapsedNs = START_NS + index * FRAME_NS,
                phase = phase,
                hasFace = hasFace,
                inferenceFailed = inferenceFailed,
                landmarks = null,
                blendshapes = coefficients,
                transform = null,
            )
        }

        /** Numbers compared by value, so the platform's float formatting cannot fail the golden. */
        fun normalized(line: String): JsonElement = normalize(Json.parseToJsonElement(line))

        fun normalize(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapValues { normalize(it.value) })
            is JsonArray -> JsonArray(element.map(::normalize))
            is JsonPrimitive -> if (element.isString) element else element.doubleOrNull?.let(::JsonPrimitive) ?: element
        }

        // tools/facelink_conformance/tests/test_calibration_take_export.py reads this block verbatim
        // and validates it with the replay contract parser; keep the markers and one object per line.
        // GOLDEN-BEGIN
        const val GOLDEN_JSONL = """
{"kind":"header","schema_version":"facelink-observation-replay/1","fixture_id":"calibration-take:synthetic-calibration-take","run_id":"synthetic-run","synthetic":true,"input_kind":"COEFFICIENT_ONLY_SYNTHETIC","source_clock_id":"camera-capture-timestamp-ms","processing":{"configuration_id":"calibration-take-export-baseline","mode":"BASELINE","temporal":{"algorithm":"NONE","one_euro":{"min_cutoff_hz":1.0,"beta":0.007,"d_cutoff_hz":1.0,"prediction_ms":0.0},"categories":{"mouth":{"min_cutoff_hz":3.0,"beta":0.01,"d_cutoff_hz":1.0,"prediction_ms":0.0},"eye":{"min_cutoff_hz":2.0,"beta":0.008,"d_cutoff_hz":1.0,"prediction_ms":0.0},"brow":{"min_cutoff_hz":1.0,"beta":0.005,"d_cutoff_hz":1.0,"prediction_ms":0.0},"cheek":{"min_cutoff_hz":0.8,"beta":0.005,"d_cutoff_hz":1.0,"prediction_ms":0.0},"jaw":{"min_cutoff_hz":1.5,"beta":0.007,"d_cutoff_hz":1.0,"prediction_ms":0.0},"other":{"min_cutoff_hz":1.0,"beta":0.007,"d_cutoff_hz":1.0,"prediction_ms":0.0}},"reset_gap_ms":"250"},"selection_routes":{},"calibration":null}}
{"kind":"frame","observation_sequence":"1","context":{"source_session_id":"synthetic-calibration-take","epoch_id":"1","source_processing_revision":"0","source_configuration_id":"LIVE_STREAM:CPU:synthetic-model"},"timestamp_ms":"1000","is_tracking":true,"blend_shapes":{"eyeBlinkLeft":0.25,"eyeLookDownLeft":0.0,"eyeLookInLeft":0.0,"eyeLookOutLeft":0.0,"eyeLookUpLeft":0.0,"eyeSquintLeft":0.0,"eyeWideLeft":0.0,"eyeBlinkRight":0.0,"eyeLookDownRight":0.0,"eyeLookInRight":0.0,"eyeLookOutRight":0.0,"eyeLookUpRight":0.0,"eyeSquintRight":0.0,"eyeWideRight":0.0,"jawForward":0.0,"jawLeft":0.0,"jawRight":0.0,"jawOpen":0.5,"mouthClose":0.0,"mouthFunnel":0.0,"mouthPucker":0.0,"mouthLeft":0.0,"mouthRight":0.0,"mouthSmileLeft":0.0,"mouthSmileRight":0.0,"mouthFrownLeft":0.0,"mouthFrownRight":0.0,"mouthDimpleLeft":0.0,"mouthDimpleRight":0.0,"mouthStretchLeft":0.0,"mouthStretchRight":0.0,"mouthRollLower":0.0,"mouthRollUpper":0.0,"mouthShrugLower":0.0,"mouthShrugUpper":0.0,"mouthPressLeft":0.0,"mouthPressRight":0.0,"mouthLowerDownLeft":0.0,"mouthLowerDownRight":0.0,"mouthUpperUpLeft":0.0,"mouthUpperUpRight":0.0,"browDownLeft":0.0,"browDownRight":0.0,"browInnerUp":0.0,"browOuterUpLeft":0.0,"browOuterUpRight":0.0,"cheekPuff":0.0,"cheekSquintLeft":0.0,"cheekSquintRight":0.0,"noseSneerLeft":0.0,"noseSneerRight":0.0}}
{"kind":"frame","observation_sequence":"2","context":{"source_session_id":"synthetic-calibration-take","epoch_id":"1","source_processing_revision":"0","source_configuration_id":"LIVE_STREAM:CPU:synthetic-model"},"timestamp_ms":"1033","is_tracking":false,"blend_shapes":{}}
{"kind":"frame","observation_sequence":"3","context":{"source_session_id":"synthetic-calibration-take","epoch_id":"1","source_processing_revision":"0","source_configuration_id":"LIVE_STREAM:CPU:synthetic-model"},"timestamp_ms":"1066","is_tracking":false,"blend_shapes":{}}
{"kind":"frame","observation_sequence":"4","context":{"source_session_id":"synthetic-calibration-take","epoch_id":"1","source_processing_revision":"0","source_configuration_id":"LIVE_STREAM:CPU:synthetic-model"},"timestamp_ms":"1099","is_tracking":true,"blend_shapes":{"eyeBlinkLeft":0.0,"eyeLookDownLeft":0.0,"eyeLookInLeft":0.0,"eyeLookOutLeft":0.0,"eyeLookUpLeft":0.0,"eyeSquintLeft":0.0,"eyeWideLeft":0.0,"eyeBlinkRight":0.0,"eyeLookDownRight":0.0,"eyeLookInRight":0.0,"eyeLookOutRight":0.0,"eyeLookUpRight":0.0,"eyeSquintRight":0.0,"eyeWideRight":0.0,"jawForward":0.0,"jawLeft":0.0,"jawRight":0.0,"jawOpen":1.0,"mouthClose":0.0,"mouthFunnel":0.0,"mouthPucker":0.0,"mouthLeft":0.0,"mouthRight":0.0,"mouthSmileLeft":0.0,"mouthSmileRight":0.0,"mouthFrownLeft":0.0,"mouthFrownRight":0.0,"mouthDimpleLeft":0.0,"mouthDimpleRight":0.0,"mouthStretchLeft":0.0,"mouthStretchRight":0.0,"mouthRollLower":0.0,"mouthRollUpper":0.0,"mouthShrugLower":0.0,"mouthShrugUpper":0.0,"mouthPressLeft":0.0,"mouthPressRight":0.0,"mouthLowerDownLeft":0.0,"mouthLowerDownRight":0.0,"mouthUpperUpLeft":0.0,"mouthUpperUpRight":0.0,"browDownLeft":0.0,"browDownRight":0.0,"browInnerUp":0.0,"browOuterUpLeft":0.0,"browOuterUpRight":0.0,"cheekPuff":0.125,"cheekSquintLeft":0.0,"cheekSquintRight":0.0,"noseSneerLeft":0.0,"noseSneerRight":0.0}}
"""
        // GOLDEN-END
    }
}
