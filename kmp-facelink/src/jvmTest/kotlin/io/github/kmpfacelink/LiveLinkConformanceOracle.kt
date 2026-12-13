package io.github.kmpfacelink

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.model.HeadTransform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.math.abs

/**
 * The checks `live_link_conformance.json` imposes, written once so that the fixture test and the
 * mutation test judge an encoder by exactly the same rules.
 *
 * Each check takes the encoder under test as a function and returns one message per violated
 * expectation; an empty list means the encoder conforms. [LiveLinkConformanceFixtureTest] asserts
 * that the production encoders return an empty list. [LiveLinkConformanceMutationTest] feeds the
 * same checks deliberately broken encoders and asserts the list is not empty, which is what shows
 * the checks would catch that class of regression rather than merely passing today.
 */
internal object LiveLinkConformanceOracle {

    /** One fixture case decoded into SDK types. */
    class Case(
        val name: String,
        val blendShapes: BlendShapeData,
        val head: HeadTransform,
        val expectedLiveLink: List<Float>,
        val expectedHead: List<Double>,
        val expectedHeadRadians: List<Double>,
    )

    val fixture: JsonObject by lazy {
        val path = checkNotNull(System.getProperty(FIXTURE_PATH_PROPERTY)) {
            "System property '$FIXTURE_PATH_PROPERTY' must point to the conformance fixture"
        }
        val file = File(path)
        check(file.isFile) { "Conformance fixture not found at $path" }
        Json.parseToJsonElement(file.readText()).jsonObject
    }

    val channelOrder: List<String> by lazy {
        fixture.getValue("blendShapeChannelOrder").jsonArray.map { it.jsonPrimitive.content }
    }

    val degToRadFactor: Double by lazy { fixture.getValue("degToRadFactor").jsonPrimitive.double }

    val cases: List<Case> by lazy { fixture.getValue("cases").jsonArray.map { decode(it.jsonObject) } }

    /** The channel-name table must equal the fixture's wire order, position by position. */
    fun channelOrderFailures(names: List<String>): List<String> {
        if (names.size != channelOrder.size) return listOf("channel count ${names.size} != ${channelOrder.size}")
        return names.indices.filter { names[it] != channelOrder[it] }
            .map { "channel $it is '${names[it]}', fixture wire order says '${channelOrder[it]}'" }
    }

    /** Every case's lowered array must equal `expected.blendShapesLiveLink` exactly. */
    fun loweringFailures(lower: (BlendShapeData) -> FloatArray): List<String> = cases.flatMap { case ->
        val lowered = lower(case.blendShapes)
        if (lowered.size != case.expectedLiveLink.size) {
            return@flatMap listOf("case '${case.name}': lowered ${lowered.size} channels")
        }
        lowered.indices.filter { lowered[it] != case.expectedLiveLink[it] }.map { index ->
            "case '${case.name}': channel $index (${channelOrder[index]}) = ${lowered[index]}, " +
                "expected ${case.expectedLiveLink[index]}"
        }
    }

    /**
     * Bit `i` of the present mask must be set exactly when channel `i` had a key in the case input.
     *
     * The fixture states that absent keys are zero-filled on the wire; the mask is what keeps that
     * zero apart from a measured one, so the expected mask is derived from the input keys.
     */
    fun presentMaskFailures(mask: (BlendShapeData) -> Long): List<String> = cases.flatMap { case ->
        val expected = expectedPresentMask(case.blendShapes)
        val actual = mask(case.blendShapes)
        maskDifferences(case.name, expected, actual)
    }

    /** Mask expected for [blendShapes]: one bit per Live Link channel that has a key in the input. */
    fun expectedPresentMask(blendShapes: BlendShapeData): Long =
        channelOrder.indices.fold(0L) { mask, index ->
            val shape = BlendShape.fromArKitName(channelOrder[index])
            if (shape != null && shape in blendShapes) mask or (1L shl index) else mask
        }

    /** Lists the channels on which [actual] disagrees with [expected]. */
    fun maskDifferences(caseName: String, expected: Long, actual: Long): List<String> =
        channelOrder.indices.filter { (expected xor actual) and (1L shl it) != 0L }.map { index ->
            val claimed = actual and (1L shl index) != 0L
            "case '$caseName': channel $index (${channelOrder[index]}) present=$claimed, expected ${!claimed}"
        }

    /**
     * The bridge emits the head as `[pitch, yaw, roll, x, y, z]` in degrees and meters, unchanged from
     * the SDK's [HeadTransform]; every case's `expected.head` must be reproduced.
     */
    fun headFailures(encode: (HeadTransform) -> DoubleArray): List<String> = cases.flatMap { case ->
        val emitted = encode(case.head)
        HEAD_FIELDS.indices.filter { abs(emitted[it] - case.expectedHead[it]) > HEAD_TOLERANCE }.map { index ->
            "case '${case.name}': head.${HEAD_FIELDS[index]} = ${emitted[index]}, expected ${case.expectedHead[index]}"
        }
    }

    /** The consumer's degrees-to-radians step must reproduce every case's `expected.headRadians`. */
    fun headRadiansFailures(toRadians: (Double) -> Double): List<String> = cases.flatMap { case ->
        ROTATION_FIELDS.indices.filter {
            abs(toRadians(case.expectedHead[it]) - case.expectedHeadRadians[it]) > RADIANS_TOLERANCE
        }.map { index ->
            "case '${case.name}': headRadians.${ROTATION_FIELDS[index]} = " +
                "${toRadians(case.expectedHead[index])}, expected ${case.expectedHeadRadians[index]}"
        }
    }

    private fun decode(case: JsonObject): Case {
        val name = case.getValue("name").jsonPrimitive.content
        val input = case.getValue("input").jsonObject
        val expected = case.getValue("expected").jsonObject
        val head = input.getValue("head").jsonObject
        val headValues = HEAD_FIELDS.map { head.getValue(it).jsonPrimitive.double }
        return Case(
            name = name,
            blendShapes = input.getValue("blendShapes").jsonObject.decodeBlendShapes(name),
            head = HeadTransform(
                pitch = headValues[PITCH].toFloat(),
                yaw = headValues[YAW].toFloat(),
                roll = headValues[ROLL].toFloat(),
                positionX = headValues[POSITION_X].toFloat(),
                positionY = headValues[POSITION_Y].toFloat(),
                positionZ = headValues[POSITION_Z].toFloat(),
            ),
            expectedLiveLink = expected.getValue("blendShapesLiveLink").jsonArray.map { it.jsonPrimitive.float },
            expectedHead = expected.getValue("head").jsonObject.let { output ->
                HEAD_FIELDS.map { output.getValue(it).jsonPrimitive.double }
            },
            expectedHeadRadians = expected.getValue("headRadians").jsonObject.let { radians ->
                ROTATION_FIELDS.map { radians.getValue(it).jsonPrimitive.double }
            },
        )
    }

    private fun JsonObject.decodeBlendShapes(caseName: String): BlendShapeData =
        map { (arKitName: String, value: JsonElement) ->
            val shape = checkNotNull(BlendShape.fromArKitName(arKitName)) {
                "case '$caseName' uses unknown ARKit blendshape name '$arKitName'"
            }
            shape to value.jsonPrimitive.float
        }.toMap()

    const val FIXTURE_PATH_PROPERTY: String = "kmpfacelink.conformance.fixture"
    val HEAD_FIELDS: List<String> = listOf("pitch", "yaw", "roll", "positionX", "positionY", "positionZ")
    val ROTATION_FIELDS: List<String> = listOf("pitch", "yaw", "roll")

    private const val PITCH = 0
    private const val YAW = 1
    private const val ROLL = 2
    private const val POSITION_X = 3
    private const val POSITION_Y = 4
    private const val POSITION_Z = 5

    // Fixture head values are short decimals; float storage in HeadTransform rounds them at ~1e-7 relative.
    private const val HEAD_TOLERANCE = 1e-6
    private const val RADIANS_TOLERANCE = 1e-6
}

/**
 * Reference bridge head encoding: the SDK's degrees and meters, in `headTransformLayout` order.
 *
 * Mirrors the one-line passthrough in `FaceLinkUnityFacade` / `kmp-facelink-cbridge`, which live in
 * source sets this JVM test cannot compile.
 */
internal fun bridgeHeadLayout(head: HeadTransform): DoubleArray = doubleArrayOf(
    head.pitch.toDouble(),
    head.yaw.toDouble(),
    head.roll.toDouble(),
    head.positionX.toDouble(),
    head.positionY.toDouble(),
    head.positionZ.toDouble(),
)
