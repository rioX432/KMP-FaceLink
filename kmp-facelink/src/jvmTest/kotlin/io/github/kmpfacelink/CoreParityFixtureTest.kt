@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val SOURCE_SHA = "0123456789abcdef0123456789abcdef01234567"
private const val INPUT_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

/**
 * Runs the shipped synthetic inputs under `kmp-facelink-cbridge/conformance/experimental/inputs` through the real
 * processor and checks them against independently derived expectations. The expectations are written as literals
 * from scalar equations, never read back from a Kotlin run, so a processor regression cannot rewrite its own oracle.
 */
class CoreParityFixtureTest {

    @Test
    fun timestampOracleMatchesTheIndependentLowPassEquation() {
        val frames = replay("timestamp_oracle.jsonl")
        // One Euro with beta 0, cutoff 1 Hz, derivative cutoff 1 Hz over dt 0/100/200 ms (reset gap 300).
        val expected = listOf(0.0, 0.385869545095038, 0.727855903193318)
        val actual = frames.map { it.obj("published").getValue("jawOpen").jsonPrimitive.content.toDouble() }
        expected.zip(actual).forEachIndexed { index, (want, got) ->
            assertEquals(want, got, 1e-6, "frame ${index + 1}")
        }
    }

    @Test
    fun normalizationOracleMatchesTheScalarContract() {
        val frames = replay("normalization_oracle.jsonl")
        // Neutral median 0.2 (robust to the 0.95 outlier), activation lower-quintile 0.7, span 0.5.
        val expected = listOf(0.0, 0.5, 1.0)
        expected.forEachIndexed { index, want ->
            val value = frames[index].alternativeValue()
            assertEquals(want, value, 1e-6, "frame ${index + 1}")
            assertEquals("ALTERNATIVE", frames[index].provenanceSource())
        }
    }

    @Test
    fun sequenceEdgeCasesFollowTheOrderingRules() {
        val frames = replay("sequence_edge_cases.jsonl")
        val outcome = frames.map { frame ->
            frame.getValue("status").jsonPrimitive.content to (frame["rejection"]?.takeIf { it !is JsonNull } as? JsonPrimitive)?.content
        }
        // Equal and regressed timestamps and a valued no-face frame reach the guards; the newer epoch resumes.
        assertEquals(
            listOf(
                "ACCEPTED" to null,
                "REJECTED_INPUT" to "DUPLICATE_INPUT",
                "ACCEPTED" to null,
                "REJECTED_INPUT" to "OUT_OF_ORDER_INPUT",
                "REJECTED_INPUT" to "MALFORMED_NO_FACE",
                "ACCEPTED" to null,
                "ACCEPTED" to null,
            ),
            outcome,
        )
    }

    @Test
    fun tongueAbsenceIsNotObservedZero() {
        val frames = replay("tongue_presence.jsonl")
        val estimators = frames.map { it.obj("estimator") }
        assertEquals(listOf(false, true, true, false), estimators.map { "tongueOut" in it })
        assertEquals(0.0, estimators[1].getValue("tongueOut").jsonPrimitive.content.toDouble())
        assertEquals(0.6, estimators[2].getValue("tongueOut").jsonPrimitive.content.toDouble(), 1e-6)
    }

    @Test
    fun shippedFixturesMatchTheirManifestHashes() {
        val manifest = Json.parseToJsonElement(File(fixtureDir(), "manifest.json").readText()).jsonObject
        val files = manifest.getValue("files").jsonObject
        assertTrue(files.isNotEmpty())
        for ((path, hash) in files) {
            val bytes = File(fixtureDir(), path).readBytes()
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            assertEquals(hash.jsonPrimitive.content, digest.joinToString("") { "%02x".format(it) }, path)
        }
    }

    @Test
    fun replayMainWritesOneOutputPerShippedInput() {
        val outDir = File(System.getProperty("user.dir"), "build/experimental-replay").apply { mkdirs() }
        File(fixtureDir(), "inputs").listFiles { file -> file.extension == "jsonl" }.orEmpty().forEach { input ->
            val out = File(outDir, "${input.nameWithoutExtension}.kotlin.jsonl")
            // The header must carry the real digest of the input bytes, not a placeholder, so the comparator accepts it.
            val digest = MessageDigest.getInstance("SHA-256").digest(input.readBytes())
                .joinToString("") { "%02x".format(it) }
            val args = arrayOf(input.path, out.path, SOURCE_SHA, digest, "--overwrite")
            assertEquals(0, replayMain(args), input.name)
            assertEquals(input.readLines().size, out.readLines().size, input.name)
            val header = Json.parseToJsonElement(out.readLines().first()).jsonObject
            assertEquals(digest, header.getValue("input_sha256").jsonPrimitive.content, input.name)
        }
    }

    private fun replay(name: String): List<JsonObject> {
        val input = parseReplay(File(fixtureDir(), "inputs/$name").readBytes())
        return runReplay(input, SOURCE_SHA, INPUT_SHA).drop(1).map { Json.parseToJsonElement(it).jsonObject }
    }

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.alternativeValue(): Double =
        (getValue("alternatives") as JsonArray).single().jsonObject
            .getValue("value").jsonPrimitive.content.toDouble()

    private fun JsonObject.provenanceSource(): String =
        (getValue("selection_provenance") as JsonArray).single().jsonObject
            .getValue("source").jsonPrimitive.content

    private fun fixtureDir(): File {
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.forEach { dir ->
            val candidate = File(dir, "kmp-facelink-cbridge/conformance/experimental")
            if (candidate.isDirectory) return candidate
        }
        error("experimental conformance directory not found above ${System.getProperty("user.dir")}")
    }
}
