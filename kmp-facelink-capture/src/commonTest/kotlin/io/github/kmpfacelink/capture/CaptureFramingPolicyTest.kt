package io.github.kmpfacelink.capture

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptureFramingPolicyTest {

    @Test
    fun flatPlaneHasNoLaplacianVariance() {
        val plane = FloatArray(5 * 4) { 128f }

        assertEquals(0f, ImageSharpness.laplacianVariance(plane, 5, 4))
    }

    @Test
    fun checkerboardVarianceMatchesTheFourNeighbourKernel() {
        // Interior of a 4 x 4 checkerboard of 0 and 10: two pixels see +40, two see -40.
        val plane = FloatArray(16) { index -> if ((index % 4 + index / 4) % 2 == 0) 0f else 10f }

        assertEquals(1_600f, ImageSharpness.laplacianVariance(plane, 4, 4))
    }

    @Test
    fun sharperEdgeScoresHigherThanTheSameEdgeBlurred() {
        val width = 8
        val hard = FloatArray(width * width) { index -> if (index % width < width / 2) 0f else 200f }
        val ramp = floatArrayOf(0f, 0f, 40f, 80f, 120f, 160f, 200f, 200f)
        val soft = FloatArray(width * width) { index -> ramp[index % width] }

        val hardVariance = requireNotNull(ImageSharpness.laplacianVariance(hard, width, width))
        val softVariance = requireNotNull(ImageSharpness.laplacianVariance(soft, width, width))

        assertTrue(hardVariance > softVariance)
    }

    @Test
    fun planeWithoutInteriorPixelsIsNotMeasured() {
        assertNull(ImageSharpness.laplacianVariance(FloatArray(2 * 9), 2, 9))
        assertNull(ImageSharpness.laplacianVariance(FloatArray(0), 0, 0))
    }

    @Test
    fun planeSizeMismatchIsRefused() {
        assertFailsWith<IllegalArgumentException> { ImageSharpness.laplacianVariance(FloatArray(8), 3, 3) }
    }

    @Test
    fun argbLumaUsesBt601Weights() {
        val luma = ImageSharpness.lumaOfArgb(
            intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFFFF0000.toInt(), 0x00000000),
        )

        assertEquals(0f, luma[0])
        assertEquals(255f, luma[1], 0.01f)
        assertEquals(0.299f * 255f, luma[2], 0.01f)
        assertEquals(0f, luma[3])
    }

    @Test
    fun faceCropIsCentredClampedAndCapped() {
        val inside = HardGate.FaceBox(centerX = 0.5f, centerY = 0.5f, width = 0.25f, height = 0.25f)
        val large = HardGate.FaceBox(centerX = 0.5f, centerY = 0.5f, width = 0.9f, height = 0.9f)
        val atEdge = HardGate.FaceBox(centerX = 0.02f, centerY = 0.5f, width = 0.2f, height = 0.2f)
        val tiny = HardGate.FaceBox(centerX = 0.5f, centerY = 0.5f, width = 0.001f, height = 0.001f)

        assertEquals(PixelRect(90, 120, 60, 80), ImageSharpness.faceCrop(inside, 240, 320, 128))
        assertEquals(PixelRect(56, 96, 128, 128), ImageSharpness.faceCrop(large, 240, 320, 128))
        assertEquals(PixelRect(0, 128, 48, 64), ImageSharpness.faceCrop(atEdge, 240, 320, 128))
        assertNull(ImageSharpness.faceCrop(tiny, 240, 320, 128))
    }

    @Test
    fun legacyPolicyAddsNoCheck() {
        val result = evaluateCaptureFraming(CaptureFramingPolicy.LEGACY, transform(yawDegrees = 60.0), 0f)

        assertEquals(CaptureFramingResult(frontal = null, sharp = null, laplacianVariance = null), result)
    }

    @Test
    fun calibrationFrontalityUsesTheSineProxies() {
        val policy = CaptureFramingPolicy.CALIBRATION_V1

        assertEquals(true, evaluateCaptureFraming(policy, transform(), null).frontal)
        assertEquals(true, evaluateCaptureFraming(policy, transform(yawDegrees = 14.0), null).frontal)
        assertEquals(false, evaluateCaptureFraming(policy, transform(yawDegrees = 16.0), null).frontal)
        assertEquals(false, evaluateCaptureFraming(policy, transform(yawDegrees = -16.0), null).frontal)
        assertEquals(false, evaluateCaptureFraming(policy, transform(pitchDegrees = 16.0), null).frontal)
    }

    @Test
    fun unreadablePoseIsNotFrontal() {
        val policy = CaptureFramingPolicy.CALIBRATION_V1

        assertEquals(false, evaluateCaptureFraming(policy, null, null).frontal)
        assertEquals(false, evaluateCaptureFraming(policy, FloatArray(16), null).frontal)
    }

    @Test
    fun unmeasuredSharpnessIsNeitherPassNorFailure() {
        val policy = CaptureFramingPolicy.CALIBRATION_V1
        val floor = CaptureFramingPolicy.CALIBRATION_MIN_LAPLACIAN_VARIANCE

        assertNull(evaluateCaptureFraming(policy, transform(), null).sharp)
        assertEquals(true, evaluateCaptureFraming(policy, transform(), floor).sharp)
        assertEquals(false, evaluateCaptureFraming(policy, transform(), floor - 1f).sharp)
        assertEquals(floor - 1f, evaluateCaptureFraming(policy, transform(), floor - 1f).laplacianVariance)
    }

    @Test
    fun readinessWithoutAddedChecksIsExactlyTheHardGate() {
        for (bits in 0 until 32) {
            val gate = gate(bits)
            val state = CaptureUiState(gate = gate)

            assertEquals(gate.passed, state.readyToRecord, "gate bits $bits")
        }
    }

    @Test
    fun addedChecksBlockOnlyWhenTheyFail() {
        val passing = CaptureUiState(gate = gate(ALL_GATE_BITS))

        assertTrue(passing.copy(frontalGate = true, sharpnessGate = true).readyToRecord)
        assertTrue(passing.copy(frontalGate = true, sharpnessGate = null).readyToRecord)
        assertFalse(passing.copy(frontalGate = false, sharpnessGate = true).readyToRecord)
        assertFalse(passing.copy(frontalGate = true, sharpnessGate = false).readyToRecord)
        assertFalse(CaptureUiState(gate = gate(0), frontalGate = true, sharpnessGate = true).readyToRecord)
    }

    @Test
    fun hintNamesOnlyTheFirstUnmetConditionInTheExistingOrder() {
        val none = CaptureUiState(gate = gate(0), frontalGate = false, sharpnessGate = false)
        assertEquals(CaptureGuidanceHint.FACE_NOT_FOUND, captureGuidanceHint(none))

        val faceOnly = none.copy(gate = HardGate.Result(true, false, false, false, false))
        assertEquals(CaptureGuidanceHint.NOT_CENTERED, captureGuidanceHint(faceOnly))

        val centered = none.copy(gate = HardGate.Result(true, true, false, false, false))
        assertEquals(
            CaptureGuidanceHint.MOVE_CLOSER,
            captureGuidanceHint(centered.copy(distanceHint = HardGate.DistanceHint.MOVE_CLOSER)),
        )
        assertEquals(
            CaptureGuidanceHint.MOVE_BACK,
            captureGuidanceHint(centered.copy(distanceHint = HardGate.DistanceHint.MOVE_BACK)),
        )
        assertEquals(CaptureGuidanceHint.ADJUST_SIZE, captureGuidanceHint(centered))

        val sized = none.copy(gate = HardGate.Result(true, true, true, false, true))
        assertEquals(CaptureGuidanceHint.ADJUST_LIGHTING, captureGuidanceHint(sized))

        val gatePassed = none.copy(gate = gate(ALL_GATE_BITS))
        assertEquals(CaptureGuidanceHint.FACE_THE_CAMERA, captureGuidanceHint(gatePassed))
        assertEquals(
            CaptureGuidanceHint.HOLD_STILL_FOR_FOCUS,
            captureGuidanceHint(gatePassed.copy(frontalGate = true)),
        )
        assertEquals(
            CaptureGuidanceHint.READY,
            captureGuidanceHint(gatePassed.copy(frontalGate = true, sharpnessGate = true)),
        )
    }

    @Test
    fun legacyStateNeverAsksForTheAddedConditions() {
        for (bits in 0 until 32) {
            val hint = captureGuidanceHint(CaptureUiState(gate = gate(bits)))

            assertTrue(hint != CaptureGuidanceHint.FACE_THE_CAMERA && hint != CaptureGuidanceHint.HOLD_STILL_FOR_FOCUS)
            assertEquals(bits == ALL_GATE_BITS, hint == CaptureGuidanceHint.READY, "gate bits $bits")
        }
    }

    @Test
    fun startGateRecordSaysWhetherSharpnessWasObserved() {
        val state = CaptureUiState(gate = gate(ALL_GATE_BITS), frontalGate = true, sharpnessGate = null)

        val unobserved = startGateRecord(CaptureFramingPolicy.CALIBRATION_V1, state, null)
        val observed = startGateRecord(CaptureFramingPolicy.CALIBRATION_V1, state.copy(sharpnessGate = true), 42f)
        val legacy = startGateRecord(CaptureFramingPolicy.LEGACY, CaptureUiState(gate = gate(ALL_GATE_BITS)), 42f)

        assertFalse(unobserved.sharpnessObserved)
        assertNull(unobserved.laplacianVariance)
        assertTrue(observed.sharpnessObserved)
        assertEquals(42f, observed.laplacianVariance)
        assertEquals(CaptureFramingPolicy.LEGACY.id, legacy.framingPolicyId)
        assertFalse(legacy.sharpnessObserved)
        assertNull(legacy.laplacianVariance)
    }

    private fun gate(bits: Int): HardGate.Result = HardGate.Result(
        hasFace = bits and 1 != 0,
        centered = bits and 2 != 0,
        sized = bits and 4 != 0,
        bright = bits and 8 != 0,
        distanced = bits and 16 != 0,
    )

    private companion object {
        const val ALL_GATE_BITS = 31

        /** Identity rotation with the two sine proxies set; column-major like MediaPipe's matrix. */
        fun transform(yawDegrees: Double = 0.0, pitchDegrees: Double = 0.0): FloatArray =
            floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f).also {
                it[2] = -sin(yawDegrees * DEGREES_TO_RADIANS).toFloat()
                it[9] = -sin(pitchDegrees * DEGREES_TO_RADIANS).toFloat()
            }

        const val DEGREES_TO_RADIANS = PI / 180.0
    }
}
