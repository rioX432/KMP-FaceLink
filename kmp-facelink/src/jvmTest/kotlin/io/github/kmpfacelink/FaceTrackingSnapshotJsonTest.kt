package io.github.kmpfacelink

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.DimensionValue
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.LiveLinkBlendShapes
import io.github.kmpfacelink.model.allShapesAtRest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Checks the test-only `facelink-face-tracking-snapshot/1` writer and that the committed cross-language fixture
 * is what the current Kotlin model and writer produce. Floats are compared as `Float` bit patterns, not as text,
 * because `Float.toString` spelling differs between JDK releases while the value it denotes does not.
 */
class FaceTrackingSnapshotJsonTest {

    @Test
    fun committedFixtureMatchesTheCurrentKotlinWriter() {
        val committed = referenceFile().readText().lines().filter { it.isNotEmpty() }
        val fresh = FaceTrackingSnapshotExport.render().lines().filter { it.isNotEmpty() }
        assertEquals(FaceTrackingSnapshotFixtures.cases.size, fresh.size)
        assertEquals(fresh.size, committed.size, "committed fixture row count; regenerate it with $REGENERATE")
        fresh.zip(committed).forEachIndexed { index, (want, got) ->
            val name = FaceTrackingSnapshotFixtures.cases[index].first
            assertSameJson(Json.parseToJsonElement(want), Json.parseToJsonElement(got), "line ${index + 1} ($name)")
        }
    }

    @Test
    fun everyKeyIsWrittenInSchemaOrder() {
        val keys = encode(FaceTrackingData.notTracking()).keys.toList()
        assertEquals(
            listOf(
                "schema_version", "blend_shapes", "head_transform", "gaze_data", "landmarks", "source_image_width",
                "source_image_height", "timestamp_ms", "is_tracking", "faces", "thermal_state", "context_epoch",
            ),
            keys,
        )
    }

    @Test
    fun absentChannelsStayAbsentAndMeasuredZerosStayZero() {
        val data = FaceTrackingData(
            blendShapes = mapOf(BlendShape.JAW_OPEN to 0f),
            headTransform = HeadTransform(),
            timestampMs = 0L,
            isTracking = true,
        )
        val shapes = encode(data).getValue("blend_shapes").jsonObject
        assertEquals(setOf("jawOpen"), shapes.keys)
        assertEquals(0f, shapes.getValue("jawOpen").jsonPrimitive.content.toFloat())
        assertTrue(encode(FaceTrackingData.notTracking()).getValue("blend_shapes").jsonObject.isEmpty())
    }

    @Test
    fun blendShapesAreWrittenInLiveLinkOrderNotEnumOrder() {
        val data = FaceTrackingData(
            blendShapes = allShapesAtRest(),
            headTransform = HeadTransform(),
            timestampMs = 0L,
            isTracking = true,
        )
        assertEquals(LiveLinkBlendShapes.names, encode(data).getValue("blend_shapes").jsonObject.keys.toList())
    }

    @Test
    fun nullAndEmptyLandmarksAreDifferentAnswers() {
        val none = encode(FaceTrackingData.notTracking())
        assertEquals(JsonNull, none.getValue("landmarks"))
        val empty = encode(FaceTrackingData.notTracking().copy(landmarks = emptyList()))
        assertEquals(JsonArray(emptyList()), empty.getValue("landmarks"))
    }

    @Test
    fun integersAreDecimalStringsAndKeepTheirFullRange() {
        val row = encode(FaceTrackingData.notTracking(timestampMs = Long.MIN_VALUE))
        val timestamp = row.getValue("timestamp_ms").jsonPrimitive
        assertTrue(timestamp.isString)
        assertEquals(Long.MIN_VALUE.toString(), timestamp.content)
    }

    @Test
    fun nonFiniteFloatsAreRefused() {
        for (value in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val data = FaceTrackingData.notTracking().copy(headTransform = HeadTransform(yaw = value))
            assertFailsWith<IllegalArgumentException> { FaceTrackingSnapshotJson.encode(data) }
        }
    }

    @Test
    fun unpairedSurrogatesAreRefusedAndPairsAreKept() {
        val epoch = sparseEpochRow().getValue("context_epoch").jsonObject
        assertTrue(epoch.getValue("session_instance_id").jsonPrimitive.content.endsWith("\uD83D\uDE00"))
        val broken = FaceTrackingSnapshotFixtures.cases.first { it.first == "sparse_two_faces" }.second.let { data ->
            val context = requireNotNull(data.contextEpoch)
            data.copy(contextEpoch = context.copy(resolvedDelegate = DimensionValue.Known("\uD83D")))
        }
        assertFailsWith<IllegalArgumentException> { FaceTrackingSnapshotJson.encode(broken) }
    }

    @Test
    fun dimensionValuesCarryTheirState() {
        val platform = sparseEpochRow().getValue("context_epoch").jsonObject.getValue("platform").jsonObject
        assertEquals("""{"state":"KNOWN","value":""}""", platform.getValue("os_version").toString())
        assertEquals("""{"state":"NOT_APPLICABLE"}""", platform.getValue("device_model").toString())
        assertEquals("""{"state":"UNKNOWN"}""", platform.getValue("estimator_configuration_id").toString())
    }

    @Test
    fun derivedPropertiesAreNotWritten() {
        val row = sparseEpochRow()
        val epoch = row.getValue("context_epoch").jsonObject
        assertFalse("configuration_fingerprint" in epoch)
        assertFalse("epoch_fingerprint" in epoch)
        assertNull(row["combined_yaw"])
    }

    /**
     * The Rust mirror of `String.isBlank()` (`facelink_core::face_tracking::is_kotlin_blank`) spells out this
     * set because it differs from Rust's `char::is_whitespace`. Pin it to what this JVM actually does.
     */
    @Test
    fun kotlinWhitespaceSetMatchesTheRustMirror() {
        val actual = (0..Char.MAX_VALUE.code).map { it.toChar() }.filter { it.isWhitespace() }.map { it.code }
        val expected = listOf(0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0xA0, 0x1680) +
            (0x2000..0x200A) + listOf(0x2028, 0x2029, 0x202F, 0x205F, 0x3000)
        assertEquals(expected, actual)
    }

    private fun sparseEpochRow(): JsonObject =
        encode(FaceTrackingSnapshotFixtures.cases.first { it.first == "sparse_two_faces" }.second)

    private fun encode(data: FaceTrackingData): JsonObject =
        Json.parseToJsonElement(FaceTrackingSnapshotJson.encode(data)).jsonObject

    private fun referenceFile(): File {
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.forEach { dir ->
            val candidate = File(dir, REFERENCE_PATH)
            if (candidate.isFile) return candidate
        }
        fail("cannot find $REFERENCE_PATH above ${System.getProperty("user.dir")}")
    }

    private fun assertSameJson(want: JsonElement, got: JsonElement, path: String) {
        when (want) {
            is JsonObject -> {
                val other = got as? JsonObject ?: fail("$path: expected an object")
                assertEquals(want.keys.toList(), other.keys.toList(), "$path: keys")
                want.forEach { (key, value) -> assertSameJson(value, other.getValue(key), "$path.$key") }
            }
            is JsonArray -> {
                val other = got as? JsonArray ?: fail("$path: expected an array")
                assertEquals(want.size, other.size, "$path: length")
                want.forEachIndexed { index, value -> assertSameJson(value, other.jsonArray[index], "$path[$index]") }
            }
            is JsonNull -> assertEquals(JsonNull, got, path)
            is JsonPrimitive -> assertSamePrimitive(
                want,
                got as? JsonPrimitive ?: fail("$path: expected a primitive"),
                path,
            )
        }
    }

    private fun assertSamePrimitive(want: JsonPrimitive, got: JsonPrimitive, path: String) {
        assertEquals(want.isString, got.isString, "$path: string versus literal")
        val isNumber = !want.isString && want.content != "true" && want.content != "false"
        if (isNumber) {
            assertEquals(
                want.content.toFloat().toRawBits(),
                got.content.toFloat().toRawBits(),
                "$path: ${want.content} vs ${got.content}",
            )
        } else {
            assertEquals(want.content, got.content, path)
        }
    }

    private companion object {
        const val REFERENCE_PATH = "rust/crates/facelink-replay/tests/snapshot/face_tracking_snapshots.kotlin.jsonl"
        const val REGENERATE = "./gradlew :kmp-facelink:exportFaceTrackingSnapshots " +
            "-PsnapshotOutput=$REFERENCE_PATH -PsnapshotOverwrite=true"
    }
}
