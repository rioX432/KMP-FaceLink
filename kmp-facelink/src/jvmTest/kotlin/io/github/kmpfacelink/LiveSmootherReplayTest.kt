package io.github.kmpfacelink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val SOURCE_SHA = "0123456789abcdef0123456789abcdef01234567"
private const val INPUT_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
private const val KALMAN = """{"type":"KALMAN","process_noise":0.001,"measurement_noise":0.1,"prediction_frames":"0"}"""
private val LIVE_FIXTURES = listOf(
    "live_ema",
    "live_kalman",
    "live_kalman_prediction",
    "live_one_euro_prediction",
    "live_category_aware",
)

/** `facelink-live-smoother-replay/1` drives the real `createFaceSmoother()` smoother, one operation per row. */
class LiveSmootherReplayTest {

    @Test
    fun committedLiveReferencesAreReproducedExactly() {
        for (name in LIVE_FIXTURES) {
            val input = File(parityDir(), "$name.input.jsonl").readBytes()
            val reference = File(parityDir(), "$name.kotlin.jsonl").readLines()
            val head = Json.parseToJsonElement(reference.first()).jsonObject
            val rows = runLiveSmootherReplay(
                parseLiveSmootherReplay(input),
                head.getValue("implementation_source_sha").jsonPrimitive.content,
                head.getValue("input_sha256").jsonPrimitive.content,
            )
            assertEquals(reference, rows, name)
        }
    }

    @Test
    fun resetRowsResetTheSmootherAndFramesFollowTheEmaFormula() {
        val rows = run(
            """{"type":"EMA","alpha":0.5}""",
            frame(1, 0, """{"jawOpen":0.5}"""),
            frame(2, 33, """{"jawOpen":0.0}"""),
            """{"kind":"reset","sequence":"3"}""",
            frame(4, 66, """{"jawOpen":1.0}"""),
        )
        assertTrue(rows[0].contains(""""smoother_id":"kotlin-live-ema""""))
        assertEquals("""{"kind":"frame","sequence":"2","timestamp_ms":"33","smoothed":{"jawOpen":0.25}}""", rows[2])
        assertEquals("""{"kind":"reset","sequence":"3"}""", rows[3])
        assertEquals("""{"kind":"frame","sequence":"4","timestamp_ms":"66","smoothed":{"jawOpen":1.0}}""", rows[4])
    }

    @Test
    fun smoothingConfigConstructorsRejectOutOfRangeValues() {
        // Positive as a decimal, zero once narrowed to Float.
        assertFailsWith<IllegalArgumentException> {
            run(KALMAN.replace("0.001", "1e-50"), frame(1, 0, """{"jawOpen":0.5}"""))
        }
        assertFailsWith<IllegalArgumentException> {
            run("""{"type":"EMA","alpha":1.5}""", frame(1, 0, """{"jawOpen":0.5}"""))
        }
        assertFailsWith<ReplayInputException> {
            run("""{"type":"NEURO_PREDICTIVE"}""", frame(1, 0, """{"jawOpen":0.5}"""))
        }
    }

    @Test
    fun onlyTheLiveSchemaSelectsTheLiveRunner() {
        assertTrue(declaresLiveSmootherSchema(lines(header(KALMAN))))
        assertFalse(declaresLiveSmootherSchema("""{"schema_version":"facelink-observation-replay/1"}""".toByteArray()))
        assertFalse(declaresLiveSmootherSchema("not json".toByteArray()))
    }

    private fun run(smoothing: String, vararg records: String): List<String> =
        runLiveSmootherReplay(parseLiveSmootherReplay(lines(header(smoothing), *records)), SOURCE_SHA, INPUT_SHA)

    private fun header(smoothing: String) =
        """{"kind":"header","schema_version":"$LIVE_SMOOTHER_SCHEMA_VERSION","fixture_id":"f","run_id":"r",""" +
            """"synthetic":true,"smoothing":$smoothing}"""

    private fun frame(sequence: Int, timestamp: Int, shapes: String) =
        """{"kind":"frame","sequence":"$sequence","timestamp_ms":"$timestamp","blend_shapes":$shapes}"""

    private fun lines(vararg rows: String): ByteArray = rows.joinToString("\n", postfix = "\n").toByteArray()

    private fun parityDir(): File {
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.forEach { dir ->
            val candidate = File(dir, "rust/crates/facelink-replay/tests/parity")
            if (candidate.isDirectory) return candidate
        }
        error("parity fixture directory not found above ${System.getProperty("user.dir")}")
    }
}
