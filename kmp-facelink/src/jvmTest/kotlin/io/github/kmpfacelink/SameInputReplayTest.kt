package io.github.kmpfacelink

import io.github.kmpfacelink.model.SmoothingConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Exercises the FaceLink decoded-RGB adapter on the committed synthetic clip. The pixels come from the one
 * generator (`tools/facelink_conformance/synthetic_face_sequence.py`) and are checked against the committed
 * manifest's hashes, so the arms below run real ONNX inference on byte-identical frames.
 */
class SameInputReplayTest {

    private val clip = parseSameInputManifest(File(repoRoot, MANIFEST_PATH).readBytes())

    @Test
    fun identicalArmsAgreeExactlyOutsideMeasuredTiming() {
        val frames = loadDecodedFrames(clip, frameBytes)
        val first = records(runFaceLinkArm(clip, frames, FaceLinkArmSpec(ARM_ONNX_IMAGE, null), SHA))
        val second = records(runFaceLinkArm(clip, frames, FaceLinkArmSpec(ARM_ONNX_IMAGE_RERUN, null), SHA))

        assertEquals(clip.admitted.size, first.size)
        assertEquals(first.map(::withoutTiming), second.map(::withoutTiming))
        // Not vacuous: the clip has both tracked and untracked frames, and pre-roll is flagged.
        assertTrue(first.any { it.status() == "TRACKED" })
        assertTrue(first.any { it.status() == "UNTRACKED" })
        assertEquals(clip.admitted.count { it.phase == "PRE_ROLL" }, first.count { it.flag("pre_roll") })
    }

    @Test
    fun changedFilterArmKeepsTheRawEstimateAndChangesTheOutput() {
        val frames = loadDecodedFrames(clip, frameBytes)
        val baseline = records(runFaceLinkArm(clip, frames, FaceLinkArmSpec(ARM_ONNX_IMAGE, null), SHA))
        val rows = runFaceLinkArm(clip, frames, FaceLinkArmSpec(ARM_ONNX_IMAGE_EMA, SmoothingConfig.Ema()), SHA)
        val filtered = records(rows)

        assertEquals(baseline.map { it["raw"] }, filtered.map { it["raw"] })
        assertTrue(filtered.zip(baseline).any { (ema, raw) -> ema["output"] != raw["output"] })
        val header = Json.parseToJsonElement(rows.first()).jsonObject
        assertTrue(header.getValue("corrections").toString().contains("TEMPORAL"))
    }

    @Test
    fun untrackedFramesCarryNullCoefficientsNotZeros() {
        val frames = loadDecodedFrames(clip, frameBytes)
        val rows = records(runFaceLinkArm(clip, frames, FaceLinkArmSpec(ARM_ONNX_IMAGE, null), SHA))
        val untracked = rows.filter { it.status() == "UNTRACKED" }

        assertTrue(untracked.isNotEmpty())
        untracked.forEach {
            assertEquals(JsonNull, it["raw"])
            assertEquals(JsonNull, it["output"])
        }
    }

    @Test
    fun changedDecodedPixelsAreRefusedBeforeInference() {
        val changed = frameBytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }

        assertFailsWith<ReplayInputException> { loadDecodedFrames(clip, changed) }
        assertFailsWith<ReplayInputException> { loadDecodedFrames(clip, frameBytes.copyOf(frameBytes.size - 1)) }
    }

    @Test
    fun translucentPixelsAreRefusedRatherThanComposited() {
        val pixel = byteArrayOf(1, 2, 3, 0x7F)

        assertFailsWith<IllegalArgumentException> { rgbaToBgrImage(pixel, 1, 1) }
    }

    @Test
    fun liveStreamLaneIsReportedUnavailableWithNoResults() {
        val rows = liveStreamUnavailableArm(clip, ARM_LIVE_STREAM, SHA)
        val header = Json.parseToJsonElement(rows.single()).jsonObject

        assertEquals("UNAVAILABLE", header.getValue("lane_status").jsonPrimitive.content)
        assertEquals("LIVE_STREAM", header.getValue("running_mode").jsonPrimitive.content)
        assertNotEquals(JsonNull, header.getValue("unavailable_reason"))
    }

    private fun records(rows: List<String>): List<JsonObject> =
        rows.drop(1).map { Json.parseToJsonElement(it).jsonObject }

    private fun withoutTiming(record: JsonObject): JsonObject = JsonObject(record - "timing")

    private fun JsonObject.status(): String = getValue("status").jsonPrimitive.content

    private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.content.toBooleanStrict()

    private companion object {
        const val SHA = "0123456789abcdef0123456789abcdef01234567"
        const val MANIFEST_PATH =
            "tools/facelink_conformance/fixtures/same_input/synthetic_cartoon_face_v1.manifest.json"
        const val GENERATOR_MODULE = "tools.facelink_conformance.synthetic_face_sequence"
        const val GENERATOR_TIMEOUT_SECONDS = 120L

        val repoRoot: File = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, MANIFEST_PATH).isFile }

        /** Rendered once per test run by the single pixel generator, then checked against the manifest. */
        val frameBytes: ByteArray by lazy { generateFrames() }

        fun generateFrames(): ByteArray {
            val directory = Files.createTempDirectory("same-input").toFile()
            try {
                val output = File(directory, "frames.rgba")
                val command = listOf("python3", "-m", GENERATOR_MODULE) +
                    listOf("--frames-out", output.path, "--check", MANIFEST_PATH)
                val process = ProcessBuilder(command).directory(repoRoot).redirectErrorStream(true).start()
                check(process.waitFor(GENERATOR_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "synthetic generator timed out" }
                check(process.exitValue() == 0) { process.inputStream.bufferedReader().readText() }
                return output.readBytes()
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}
