@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val SOURCE_SHA = "0123456789abcdef0123456789abcdef01234567"
private const val INPUT_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
private const val CONTEXT = """{"source_session_id":"s1","epoch_id":"1","source_processing_revision":"0",""" +
    """"source_configuration_id":"c1"}"""
private const val PARAMS = """{"min_cutoff_hz":1.0,"beta":0.0,"d_cutoff_hz":1.0,"prediction_ms":0.0}"""
private const val CATEGORIES = """{"mouth":$PARAMS,"eye":$PARAMS,"brow":$PARAMS,"cheek":$PARAMS,"jaw":$PARAMS,""" +
    """"other":$PARAMS}"""

class ExperimentalReplayContractTest {

    @Test
    fun missingTongueAndObservedZeroTongueStayDistinct() {
        val frames = run(
            header(),
            frame(1, 0, """{"jawOpen":0.2}"""),
            frame(2, 100, """{"jawOpen":0.2,"tongueOut":0.0}"""),
            frame(3, 200, """{"jawOpen":0.2}"""),
        )
        assertTrue("tongueOut" !in frames[0].obj("estimator"))
        assertEquals(0.0, frames[1].obj("estimator").getValue("tongueOut").jsonPrimitive.content.toDouble())
        assertTrue("tongueOut" !in frames[2].obj("estimator"))
        assertTrue("tongueOut" !in frames[2].obj("published"), "a missing channel must not be filled with 0")
    }

    @Test
    fun outputDerivesFromInputThroughTheRealProcessor() {
        val low = run(header(), frame(1, 0, """{"jawOpen":0.2}"""))
        val high = run(header(), frame(1, 0, """{"jawOpen":0.7}"""))
        assertNotEquals(low[0].obj("published"), high[0].obj("published"))
        assertEquals("ACCEPTED", low[0].str("status"))
        assertEquals("timestamp-category-one-euro/v1", low[0].obj("processing").str("temporal_algorithm_id"))
    }

    @Test
    fun rejectedContextsAreReportedAndTheNextValidFrameIsAccepted() {
        val frames = run(
            header(),
            frame(1, 100, """{"jawOpen":0.2}"""),
            frame(2, 100, """{"jawOpen":0.3}"""),
            frame(3, 50, """{"jawOpen":0.4}"""),
            frame(4, 200, """{"jawOpen":0.5}"""),
        )
        assertEquals(listOf("ACCEPTED", "REJECTED_INPUT", "REJECTED_INPUT", "ACCEPTED"), frames.map { it.str("status") })
        assertEquals("DUPLICATE_INPUT", frames[1].str("rejection"))
        assertEquals("OUT_OF_ORDER_INPUT", frames[2].str("rejection"))
        assertEquals(JsonNull, frames[1]["trial"])
        assertEquals(JsonNull, frames[2]["alternatives"])
        assertEquals(JsonNull, frames[3]["rejection"])
    }

    @Test
    fun staleEpochIsRejectedWithoutDroppingTheRow() {
        val stale = CONTEXT.replace("\"epoch_id\":\"1\"", "\"epoch_id\":\"0\"")
        val frames = run(
            header(),
            frame(1, 0, """{"jawOpen":0.2}"""),
            frame(2, 100, """{"jawOpen":0.2}""", context = stale),
            frame(3, 200, """{"jawOpen":0.2}"""),
        )
        assertEquals("REJECTED_INPUT", frames[1].str("status"))
        assertEquals("STALE_CONTEXT", frames[1].str("rejection"))
        assertEquals("0", frames[1].obj("input_context").str("epoch_id"))
        assertEquals("ACCEPTED", frames[2].str("status"))
    }

    @Test
    fun noFaceFrameHasEmptyPlanesAndNullCandidatePlanes() {
        val frames = run(header(), frame(1, 0, "{}", tracking = false))
        assertEquals("NO_FACE", frames[0].str("status"))
        assertEquals(JsonNull, frames[0]["alternatives"])
        assertEquals(JsonNull, frames[0]["selected"])
        assertEquals(JsonObject(emptyMap()), frames[0]["trial"])
        assertEquals(JsonObject(emptyMap()), frames[0]["published"])
    }

    @Test
    fun valuesOnAnUntrackedFrameReachTheRealMalformedGuard() {
        val frames = run(header(), frame(1, 0, """{"jawOpen":0.4}""", tracking = false))
        assertEquals("REJECTED_INPUT", frames[0].str("status"))
        assertEquals("MALFORMED_NO_FACE", frames[0].str("rejection"))
        assertEquals(0.4, frames[0].obj("estimator").getValue("jawOpen").jsonPrimitive.content.toDouble(), 1e-6)
    }

    @Test
    fun calibrationIsFittedByTheRealFitterAndRoutedByTheProcessor() {
        val neutral = (0 until 5).joinToString(",") { """{"timestamp_ms":"${it * 10}","values":{"jawOpen":0.1}}""" }
        val active = (0 until 5).joinToString(",") { """{"timestamp_ms":"${100 + it * 10}","values":{"jawOpen":0.6}}""" }
        val calibration = """{"profile_tag":"p1","binding":$CONTEXT,"enrollment_binding":"enroll-1",""" +
            """"preprocessing_id":"pre-1","expires_at_ms":"100000","neutral_take":[$neutral],""" +
            """"activation_takes":{"jawOpen":[$active]}}"""
        val route = """{"jawOpen":{"producer_id":"personal-calibration:estimator-neutral:jawOpen",""" +
            """"mode":"REPLACE","alternative_weight":1.0}}"""
        val frames = run(
            header(calibration = calibration, routes = route),
            frame(1, 1000, """{"jawOpen":0.35}"""),
        )
        val alternative = frames[0]["alternatives"]!!.jsonArray.single().jsonObject
        assertEquals("READY", alternative.str("readiness"))
        assertEquals(0.5, alternative.getValue("value").jsonPrimitive.content.toDouble(), 1e-5)
        val provenance = frames[0]["selection_provenance"]!!.jsonArray.single().jsonObject
        assertEquals("ALTERNATIVE", provenance.str("source"))
        assertEquals("p1", frames[0].obj("processing").str("profile_tag"))
    }

    @Test
    fun calibrationWithNoUsableChannelFailsBeforeAnyFrame() {
        val flat = (0 until 5).joinToString(",") { """{"timestamp_ms":"${it * 10}","values":{"jawOpen":0.1}}""" }
        val flatLater = (0 until 5).joinToString(",") { """{"timestamp_ms":"${100 + it * 10}","values":{"jawOpen":0.1}}""" }
        val calibration = """{"profile_tag":"p1","binding":$CONTEXT,"enrollment_binding":"enroll-1",""" +
            """"preprocessing_id":"pre-1","expires_at_ms":"100000","neutral_take":[$flat],""" +
            """"activation_takes":{"jawOpen":[$flatLater]}}"""
        assertFailsWith<ReplayInputException> {
            parseReplay(lines(header(calibration = calibration), frame(1, 0, """{"jawOpen":0.2}""")))
        }
    }

    @Test
    fun malformedRowsAreRejectedNotSkipped() {
        assertFailsWith<ReplayInputException> { parseReplay(lines(header(), "{not json")) }
        assertFailsWith<ReplayInputException> { parseReplay(lines(header(), frame(1, 0, """{"notAChannel":0.2}"""))) }
        assertFailsWith<ReplayInputException> { parseReplay("".toByteArray()) }
        assertFailsWith<IllegalArgumentException> {
            runReplay(parseReplay(lines(header(), frame(1, 0, "{}"))), "short", INPUT_SHA)
        }
    }

    @Test
    fun failingBatchReturnsNonzeroAndWritesNothing() {
        val dir = createTempDirectory()
        val bad = File(dir, "bad.jsonl").apply { writeBytes(lines(header(), "{not json")) }
        val out = File(dir, "out.jsonl")
        assertEquals(1, replayMain(arrayOf(bad.path, out.path, SOURCE_SHA, INPUT_SHA)))
        assertTrue(!out.exists())
        assertEquals(2, replayMain(arrayOf(bad.path)))
    }

    @Test
    fun sameInputAndOutputPathIsRejectedAndTheInputSurvives() {
        val dir = createTempDirectory()
        val good = lines(header(), frame(1, 0, "{}"))
        val same = File(dir, "same.jsonl").apply { writeBytes(good) }
        assertEquals(1, replayMain(arrayOf(same.path, same.path, SOURCE_SHA, INPUT_SHA, "--overwrite")))
        assertEquals(good.toList(), same.readBytes().toList())
        val alias = File(File(dir, "."), "same.jsonl")
        assertEquals(1, replayMain(arrayOf(same.path, alias.path, SOURCE_SHA, INPUT_SHA, "--overwrite")))
        assertEquals(good.toList(), same.readBytes().toList())
    }

    @Test
    fun existingOutputIsKeptUnlessOverwriteIsExplicitAndFailureNeverTruncatesIt() {
        val dir = createTempDirectory()
        val good = File(dir, "good.jsonl").apply { writeBytes(lines(header(), frame(1, 0, "{}"))) }
        val bad = File(dir, "bad.jsonl").apply { writeBytes(lines(header(), "{not json")) }
        val out = File(dir, "out.jsonl").apply { writeText("KEEP") }
        assertEquals(1, replayMain(arrayOf(good.path, out.path, SOURCE_SHA, INPUT_SHA)))
        assertEquals("KEEP", out.readText())
        assertEquals(1, replayMain(arrayOf(bad.path, out.path, SOURCE_SHA, INPUT_SHA, "--overwrite")))
        assertEquals("KEEP", out.readText())
        assertEquals(0, replayMain(arrayOf(good.path, out.path, SOURCE_SHA, INPUT_SHA, "--overwrite")))
        assertTrue(out.readText().startsWith("{"))
        assertEquals(listOf("bad.jsonl", "good.jsonl", "out.jsonl"), dir.list().orEmpty().sorted())
    }

    @Test
    fun headerDeclaresTheSupportedSubsetAndImplementation() {
        val rows = runReplay(parseReplay(lines(header(), frame(1, 0, "{}"))), SOURCE_SHA, INPUT_SHA)
        val head = Json.parseToJsonElement(rows.first()).jsonObject
        assertEquals("COEFFICIENT_ESTIMATOR_CALIBRATION_TEMPORAL_V1", head.str("supported_subset"))
        assertEquals("kotlin", head.str("implementation"))
        assertEquals(SOURCE_SHA, head.str("implementation_source_sha"))
    }

    @Test
    fun replayClockIsDisabledSoTimingIsNotMeasured() {
        val frames = run(header(), frame(1, 0, """{"jawOpen":0.2}"""))
        assertEquals("NOT_MEASURED", frames[0].obj("processing").str("timing_status"))
        assertEquals(JsonNull, frames[0].obj("processing")["processing_duration_ns"])
    }

    private fun createTempDirectory(): File = kotlin.io.path.createTempDirectory("replay").toFile()

    private fun run(vararg rows: String): List<JsonObject> {
        val output = runReplay(parseReplay(lines(*rows)), SOURCE_SHA, INPUT_SHA)
        return output.drop(1).map { Json.parseToJsonElement(it).jsonObject }
    }

    private fun lines(vararg rows: String): ByteArray = rows.joinToString("\n", postfix = "\n").toByteArray()

    private fun header(calibration: String = "null", routes: String = "{}"): String =
        """{"kind":"header","schema_version":"facelink-observation-replay/1","fixture_id":"f","run_id":"r",""" +
            """"synthetic":true,"input_kind":"COEFFICIENT_ONLY_SYNTHETIC","source_clock_id":"clock",""" +
            """"processing":{"configuration_id":"cfg","mode":"SELECTED","temporal":{"algorithm":"TIMESTAMP_CATEGORY_V1",""" +
            """"one_euro":$PARAMS,"categories":$CATEGORIES,"reset_gap_ms":"300"},"selection_routes":$routes,""" +
            """"calibration":$calibration}}"""

    private fun frame(sequence: Int, timestampMs: Long, shapes: String, tracking: Boolean = true, context: String = CONTEXT) =
        """{"kind":"frame","observation_sequence":"$sequence","context":$context,"timestamp_ms":"$timestampMs",""" +
            """"is_tracking":$tracking,"blend_shapes":$shapes}"""

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}
