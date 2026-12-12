@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private const val SOURCE_SHA = "0123456789abcdef0123456789abcdef01234567"
private const val INPUT_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
private const val VERIFIED_HASH = "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff"
private const val CONTEXT = """{"source_session_id":"s1","epoch_id":"1","source_processing_revision":"0",""" +
    """"source_configuration_id":"c1"}"""
private const val PARAMS = """{"min_cutoff_hz":1.0,"beta":0.0,"d_cutoff_hz":1.0,"prediction_ms":0.0}"""
private const val CATEGORIES = """{"mouth":$PARAMS,"eye":$PARAMS,"brow":$PARAMS,"cheek":$PARAMS,"jaw":$PARAMS,""" +
    """"other":$PARAMS}"""
private const val LANDMARK_COUNT = 478
private const val WIDTH = 640
private const val HEIGHT = 480
private const val LIP_WIDTH_PX = 64f
private const val NEUTRAL_GAP_PX = 6f
private const val ACTIVE_GAP_PX = 40f
private const val MIDDLE_GAP_PX = 23f
private const val TOLERANCE = 1e-5

/** LANDMARK_SYNTHETIC replay rows reach the real aperture fitter, producers and geometry guard. */
class ExperimentalLandmarkReplayTest {

    @Test
    fun apertureCalibrationNormalizesTheLipGapAndDeclaresTheLandmarkSubset() {
        val input = parseReplay(lines(header(VERIFIED_HASH), frame(1, 200, MIDDLE_GAP_PX)))
        val rows = runReplay(input, SOURCE_SHA, INPUT_SHA)
        val head = Json.parseToJsonElement(rows.first()).jsonObject
        assertEquals("LANDMARK_APERTURE_CALIBRATION_TEMPORAL_V1", head.str("supported_subset"))
        val alternative = frames(rows).single().getValue("alternatives").jsonArray.single().jsonObject
        assertEquals("personal-calibration:mediapipe-aperture:jawOpen", alternative.str("producer_id"))
        assertEquals("READY", alternative.str("readiness"))
        assertTrue(kotlin.math.abs(alternative.str("value").toDouble() - 0.5) < TOLERANCE)
    }

    @Test
    fun frameWithAnotherImageSizeIsRejectedAsInvalidGeometry() {
        val rows = runReplay(
            parseReplay(lines(header(VERIFIED_HASH), frame(1, 200, MIDDLE_GAP_PX, width = WIDTH / 2))),
            SOURCE_SHA,
            INPUT_SHA,
        )
        val only = frames(rows).single()
        assertEquals("REJECTED_INPUT", only.str("status"))
        assertEquals("INVALID_GEOMETRY", only.str("rejection"))
    }

    @Test
    fun apertureCalibrationForAnUnverifiedModelFailsBeforeAnyFrame() {
        assertFailsWith<ReplayInputException> {
            parseReplay(lines(header("0".repeat(VERIFIED_HASH.length)), frame(1, 200, MIDDLE_GAP_PX)))
        }
        assertFailsWith<ReplayInputException> {
            parseReplay(lines(header(VERIFIED_HASH, mirrored = "true"), frame(1, 200, MIDDLE_GAP_PX)))
        }
    }

    private fun frames(rows: List<String>): List<JsonObject> =
        rows.drop(1).map { Json.parseToJsonElement(it).jsonObject }

    private fun lines(vararg rows: String): ByteArray = rows.joinToString("\n", postfix = "\n").toByteArray()

    /** 478 points at the image centre except the lip corners and inner-lip pair, which set the aperture. */
    private fun landmarks(gapPx: Float): String {
        val points = MutableList(LANDMARK_COUNT) { 0.5f to 0.5f }
        val halfWidth = LIP_WIDTH_PX / WIDTH / 2
        points[LIP_LEFT] = (0.5f - halfWidth) to 0.6f
        points[LIP_RIGHT] = (0.5f + halfWidth) to 0.6f
        points[LIP_UPPER] = 0.5f to 0.6f
        points[LIP_LOWER] = 0.5f to (0.6f + gapPx / HEIGHT)
        return points.joinToString(",", "[", "]") { (x, y) -> "[$x,$y]" }
    }

    private fun take(startMs: Int, gapPx: Float): String = (0 until SAMPLES).joinToString(",", "[", "]") {
        """{"timestamp_ms":"${startMs + it}","values":{},"landmarks":${landmarks(gapPx)}}"""
    }

    private fun header(hash: String, mirrored: String = "false"): String {
        val calibration = """{"profile_tag":"p1","binding":$CONTEXT,"enrollment_binding":"enroll-1",""" +
            """"preprocessing_id":"pre-1","expires_at_ms":"100000","source":"MEDIAPIPE_APERTURE",""" +
            """"neutral_take":${take(0, NEUTRAL_GAP_PX)},""" +
            """"activation_takes":{"jawOpen":${take(SAMPLES, ACTIVE_GAP_PX)}}}"""
        val estimator = """{"family":"MEDIAPIPE","model_sha256":"$hash","mirrored_before_inference":$mirrored,""" +
            """"input_width":"$WIDTH","input_height":"$HEIGHT"}"""
        return """{"kind":"header","schema_version":"facelink-observation-replay/1","fixture_id":"f","run_id":"r",""" +
            """"synthetic":true,"input_kind":"LANDMARK_SYNTHETIC","source_clock_id":"clock","estimator":$estimator,""" +
            """"processing":{"configuration_id":"cfg","mode":"SHADOW","temporal":{"algorithm":"NONE",""" +
            """"one_euro":$PARAMS,"categories":$CATEGORIES,"reset_gap_ms":"300"},"selection_routes":{},""" +
            """"calibration":$calibration}}"""
    }

    private fun frame(sequence: Int, timestampMs: Long, gapPx: Float, width: Int = WIDTH) =
        """{"kind":"frame","observation_sequence":"$sequence","context":$CONTEXT,"timestamp_ms":"$timestampMs",""" +
            """"is_tracking":true,"blend_shapes":{"jawOpen":0.3},"landmarks":${landmarks(gapPx)},""" +
            """"source_image_width":"$width","source_image_height":"$HEIGHT"}"""

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private companion object {
        const val SAMPLES = 5
        const val LIP_LEFT = 61
        const val LIP_RIGHT = 291
        const val LIP_UPPER = 13
        const val LIP_LOWER = 14
    }
}
