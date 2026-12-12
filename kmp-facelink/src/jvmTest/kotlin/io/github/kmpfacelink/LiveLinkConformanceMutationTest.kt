// sparse-contract-exempt: these mutation tests zero-fill on purpose. Each one injects the dense-fill
// mistake a consumer could make, so the conformance oracle has to catch it. The dense map never
// leaves the test.
package io.github.kmpfacelink

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.BlendShapeData
import io.github.kmpfacelink.model.HeadTransform
import io.github.kmpfacelink.model.LiveLinkBlendShapes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Mutation regressions for the Live Link wire contract (#996).
 *
 * Each test builds a deliberately broken encoder around the production one and runs it through the
 * same [LiveLinkConformanceOracle] checks [LiveLinkConformanceFixtureTest] applies to production.
 * A check that keeps passing on the broken encoder would be a check that cannot catch the bug, so
 * every mutation here must produce at least one failure. The unmutated control runs first so a
 * failure can be told apart from an oracle that rejects everything.
 */
class LiveLinkConformanceMutationTest {

    private val oracle = LiveLinkConformanceOracle

    @Test
    fun unmutatedProductionEncodersPassEveryCheck() {
        assertEquals(emptyList(), oracle.channelOrderFailures(LiveLinkBlendShapes.names))
        assertEquals(emptyList(), oracle.loweringFailures(LiveLinkBlendShapes::lower))
        assertEquals(emptyList(), oracle.presentMaskFailures(LiveLinkBlendShapes::presentMask))
        assertEquals(emptyList(), oracle.headFailures(::bridgeHeadLayout))
        assertEquals(emptyList(), oracle.headRadiansFailures(::toRadians))
    }

    @Test
    fun everyOneChannelOrderingSwapInTheLoweredArrayIsCaught() {
        for (index in 0 until LiveLinkBlendShapes.COUNT - 1) {
            val failures = oracle.loweringFailures { input ->
                LiveLinkBlendShapes.lower(input).swapped(index, index + 1)
            }

            assertTrue(failures.isNotEmpty(), "swapping channels $index and ${index + 1} went unnoticed")
            assertTrue(failures.any { "'full_face'" in it }, "full_face must expose the $index/${index + 1} swap")
        }
    }

    @Test
    fun everyOneNameSwapInTheChannelTableIsCaught() {
        val names = LiveLinkBlendShapes.names
        for (index in 0 until names.size - 1) {
            val mutated = names.toMutableList().apply { add(index + 1, removeAt(index)) }

            val failures = oracle.channelOrderFailures(mutated)

            assertEquals(2, failures.size, "swapping names $index and ${index + 1}: $failures")
        }
    }

    @Test
    fun aSecondMirrorOnTheBlendShapePathIsCaught() {
        // The estimator saw a mirrored preview, so its "left" is the anatomical right. Exactly one
        // left/right correction restores anatomical meaning; a second one returns to preview space.
        val previewSpace: (BlendShapeData) -> BlendShapeData = ::mirrorLeftRight

        val corrected = oracle.loweringFailures { LiveLinkBlendShapes.lower(mirrorLeftRight(previewSpace(it))) }
        val doubleMirrored = oracle.loweringFailures {
            LiveLinkBlendShapes.lower(mirrorLeftRight(mirrorLeftRight(previewSpace(it))))
        }

        assertEquals(emptyList(), corrected, "a single correction must restore the anatomical golden")
        assertTrue(doubleMirrored.any { "'full_face'" in it }, "double mirror went unnoticed")
        assertTrue(doubleMirrored.any { "eyeBlinkLeft" in it }, "the eye pair must be among the caught channels")
    }

    @Test
    fun aSecondMirrorOnTheHeadPathIsCaught() {
        val previewSpace: (HeadTransform) -> HeadTransform = ::mirrorHead

        val corrected = oracle.headFailures { bridgeHeadLayout(mirrorHead(previewSpace(it))) }
        val doubleMirrored = oracle.headFailures { bridgeHeadLayout(mirrorHead(mirrorHead(previewSpace(it)))) }

        assertEquals(emptyList(), corrected, "a single correction must restore the anatomical golden")
        assertTrue(doubleMirrored.any { "'head_yaw_10deg'" in it && "head.yaw" in it }, "yaw sign flip")
        assertTrue(doubleMirrored.any { "'head_roll_neg5deg'" in it && "head.roll" in it }, "roll sign flip")
        assertTrue(doubleMirrored.any { "'head_translate_x_0p1m'" in it && "head.positionX" in it }, "x flip")
        assertTrue(doubleMirrored.none { "head.pitch" in it }, "a horizontal mirror must not alter pitch")
    }

    @Test
    fun convertingRotationsToRadiansInsideTheBridgeIsCaught() {
        val factor = oracle.degToRadFactor

        val failures = oracle.headFailures { head ->
            bridgeHeadLayout(head).also { emitted ->
                for (axis in oracle.ROTATION_FIELDS.indices) emitted[axis] *= factor
            }
        }

        assertTrue(failures.any { "'head_yaw_10deg'" in it }, "radians at a degrees seam went unnoticed")
        assertTrue(failures.any { "'head_pitch_neg5deg'" in it }, "negative pitch must be checked too")
        assertTrue(failures.none { "position" in it }, "the mutation only touched rotations")
    }

    @Test
    fun convertingDegreesToRadiansTwiceAtTheConsumerIsCaught() {
        val failures = oracle.headRadiansFailures { degrees -> toRadians(toRadians(degrees)) }

        assertTrue(failures.any { "'head_yaw_10deg'" in it && "headRadians.yaw" in it })
        assertTrue(failures.any { "'head_roll_neg5deg'" in it && "headRadians.roll" in it })
    }

    @Test
    fun zeroFillingSparseInputBeforeTheMaskIsCaught() {
        val failures = oracle.presentMaskFailures { input -> LiveLinkBlendShapes.presentMask(zeroFilled(input)) }

        assertTrue(failures.any { "'identity'" in it }, "an empty observation must not claim 52 channels")
        assertTrue(
            failures.any { "'mediapipe_no_tongue'" in it && "tongueOut" in it },
            "an absent MediaPipe tongue channel must not be reported as measured",
        )
    }

    @Test
    fun theWireArrayCannotTellSparseFromZeroSoOnlyTheMaskCarriesAvailability() {
        val sparse = mapOf(BlendShape.JAW_OPEN to 0.5f)

        val loweredSparse = LiveLinkBlendShapes.lower(sparse)
        val loweredZeroFilled = LiveLinkBlendShapes.lower(zeroFilled(sparse))

        assertContentEquals(loweredZeroFilled, loweredSparse, "the legacy wire zero-fills by contract")
        assertNotEquals(
            LiveLinkBlendShapes.presentMask(zeroFilled(sparse)),
            LiveLinkBlendShapes.presentMask(sparse),
            "the mask must keep a missing channel distinct from a measured zero",
        )
    }

    @Test
    fun inferringPresenceFromNonZeroValuesLosesAMeasuredZero() {
        // The shared fixture has no present-but-zero channel, so this case is synthetic and local:
        // the fixture alone would not catch a mask that guesses presence from the value.
        val measured = mapOf(BlendShape.CHEEK_PUFF to 0f, BlendShape.JAW_OPEN to 0.5f)
        val expected = oracle.expectedPresentMask(measured)

        val production = oracle.maskDifferences("measured_zero", expected, LiveLinkBlendShapes.presentMask(measured))
        val inferred = oracle.maskDifferences("measured_zero", expected, maskFromNonZero(measured))

        assertEquals(emptyList(), production)
        assertEquals(1, inferred.size, "only the measured zero is lost: $inferred")
        assertTrue("cheekPuff" in inferred.single())
    }

    private fun FloatArray.swapped(first: Int, second: Int): FloatArray = copyOf().also {
        it[first] = this[second]
        it[second] = this[first]
    }

    private fun mirrorLeftRight(blendShapes: BlendShapeData): BlendShapeData =
        blendShapes.mapKeys { (shape, _) -> mirrorPartner(shape) }

    private fun mirrorPartner(shape: BlendShape): BlendShape {
        val name = shape.arKitName
        val mirrored = when {
            name.endsWith(LEFT) -> name.removeSuffix(LEFT) + RIGHT
            name.endsWith(RIGHT) -> name.removeSuffix(RIGHT) + LEFT
            else -> return shape
        }
        return checkNotNull(BlendShape.fromArKitName(mirrored)) { "$name has no mirror partner" }
    }

    // A reflection across the camera's vertical plane negates x, and with it rotations about y and z.
    private fun mirrorHead(head: HeadTransform): HeadTransform =
        head.copy(yaw = -head.yaw, roll = -head.roll, positionX = -head.positionX)

    private fun zeroFilled(blendShapes: BlendShapeData): BlendShapeData =
        BlendShape.entries.associateWith { shape -> blendShapes[shape] ?: 0f }

    private fun maskFromNonZero(blendShapes: BlendShapeData): Long {
        val lowered = LiveLinkBlendShapes.lower(blendShapes)
        return lowered.indices.fold(0L) { mask, index -> if (lowered[index] != 0f) mask or (1L shl index) else mask }
    }

    private fun toRadians(degrees: Double): Double = degrees * oracle.degToRadFactor

    private companion object {
        const val LEFT = "Left"
        const val RIGHT = "Right"
    }
}
