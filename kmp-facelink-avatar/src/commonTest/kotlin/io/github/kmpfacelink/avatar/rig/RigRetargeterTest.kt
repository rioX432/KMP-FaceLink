package io.github.kmpfacelink.avatar.rig

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RigRetargeterTest {

    private val tolerance = 1e-4f

    private fun RigRetargetResult.value(id: String): Float = values.getValue(id)

    private fun RigRetargetResult.kinds(signal: RigSignal) = diagnosticsFor(signal).map { it.kind }

    private val leftWink = SemanticFaceInput(eyeClosureLeft = 1f)

    // --- Construction ---

    @Test
    fun invalidProfileIsRejectedAtConstruction() {
        // Arrange
        val profile = RigCapabilityProfile("bad", RigFamily.LIVE2D_PARAMETERS, emptyList())

        // Act / Assert
        assertFailsWith<IllegalArgumentException> { RigRetargeter(profile) }
    }

    // --- Neutral and tracking loss ---

    @Test
    fun neutralInputLeavesEveryChannelAtRestWithoutDiagnostics() {
        // Arrange
        val profile = SyntheticRigs.live2dStandard()

        // Act
        val result = RigRetargeter(profile).retarget(SemanticFaceInput())

        // Assert
        profile.channels.forEach { assertEquals(it.rest, result.value(it.id), tolerance, it.id) }
        assertTrue(result.diagnostics.isEmpty(), "${result.diagnostics}")
    }

    @Test
    fun trackingLossHoldsRestAndRecoveryIsStateless() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.vrm1Standard())
        val tracked = SemanticFaceInput(jawOpen = 0.5f, headYaw = 12f)

        // Act
        val before = retargeter.retarget(tracked)
        val lost = retargeter.retarget(SemanticFaceInput(isTracking = false))
        val after = retargeter.retarget(tracked)

        // Assert
        assertFalse(lost.isTracking)
        assertTrue(lost.values.values.all { it == 0f })
        assertTrue(lost.provenance.values.all { it == ValueProvenance.REST })
        assertTrue(lost.diagnostics.isEmpty())
        assertEquals(before, after)
    }

    @Test
    fun nonFiniteInputHoldsRestAndIsReported() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dStandard())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(gazeHorizontal = Float.NaN))

        // Assert
        assertEquals(0f, result.value("ParamEyeBallX"), tolerance)
        assertEquals(listOf(RigDiagnosticKind.INVALID_INPUT), result.kinds(RigSignal.GAZE))
    }

    // --- Eye closure ---

    @Test
    fun winkStaysUnilateralOnPerEyeLive2DRig() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dStandard())

        // Act
        val result = retargeter.retarget(leftWink)

        // Assert
        assertEquals(0f, result.value("ParamEyeLOpen"), tolerance)
        assertEquals(1f, result.value("ParamEyeROpen"), tolerance)
        assertTrue(result.diagnostics.isEmpty(), "${result.diagnostics}")
    }

    @Test
    fun winkOnSharedEyeRigIsCollapsedAndReported() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dMinimal())

        // Act
        val result = retargeter.retarget(leftWink)

        // Assert
        assertEquals(0.5f, result.value("ParamEyeOpen"), tolerance)
        assertEquals(ValueProvenance.DERIVED, result.provenance["ParamEyeOpen"])
        val diagnostic = result.diagnosticsFor(RigSignal.UNILATERAL_EYE_CLOSURE).single()
        assertEquals(RigDiagnosticKind.COLLAPSED, diagnostic.kind)
        assertEquals(listOf("ParamEyeOpen"), diagnostic.channelIds)
    }

    @Test
    fun bilateralBlinkOnSharedEyeRigIsMeasured() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dMinimal())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(eyeClosureLeft = 1f, eyeClosureRight = 1f))

        // Assert
        assertEquals(0f, result.value("ParamEyeOpen"), tolerance)
        assertEquals(ValueProvenance.MEASURED, result.provenance["ParamEyeOpen"])
        assertTrue(result.diagnostics.isEmpty(), "${result.diagnostics}")
    }

    @Test
    fun vrmWinkDrivesSideExpressionAndLeavesSharedBlinkAtRest() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.vrm1Standard())

        // Act
        val result = retargeter.retarget(leftWink)

        // Assert
        assertEquals(1f, result.value("blinkLeft"), tolerance)
        assertEquals(0f, result.value("blinkRight"), tolerance)
        assertEquals(0f, result.value("blink"), tolerance)
        assertEquals(ValueProvenance.REST, result.provenance["blink"])
    }

    // --- Mouth ---

    @Test
    fun lipSealWithoutChannelIsApproximatedThroughMouthOpening() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.vrm1Standard())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(jawOpen = 0.4f, lipSeal = 0.3f))

        // Assert
        assertEquals(0.1f, result.value("aa"), tolerance)
        assertEquals(ValueProvenance.DERIVED, result.provenance["aa"])
        assertEquals(listOf(RigDiagnosticKind.APPROXIMATED), result.kinds(RigSignal.LIP_SEAL))
    }

    @Test
    fun lipSealWithDedicatedChannelIsMeasured() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.vrm1Extended())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(jawOpen = 0.4f, lipSeal = 0.3f))

        // Assert
        assertEquals(0.4f, result.value("aa"), tolerance)
        assertEquals(0.3f, result.value("mouthClose"), tolerance)
        assertTrue(result.diagnosticsFor(RigSignal.LIP_SEAL).isEmpty())
    }

    @Test
    fun asymmetricSmileOnSharedMouthFormIsCollapsed() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dStandard())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(smileLeft = 0.8f))

        // Assert
        assertEquals(0.4f, result.value("ParamMouthForm"), tolerance)
        assertEquals(listOf(RigDiagnosticKind.COLLAPSED), result.kinds(RigSignal.ASYMMETRIC_SMILE))
    }

    @Test
    fun asymmetricSmileOnPerSideRigIsPreservedAndSharedSmileRests() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.vrm1Extended())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(smileLeft = 0.8f))

        // Assert
        assertEquals(0.8f, result.value("mouthSmileLeft"), tolerance)
        assertEquals(0f, result.value("mouthSmileRight"), tolerance)
        assertEquals(0f, result.value("happy"), tolerance)
        assertTrue(result.diagnosticsFor(RigSignal.ASYMMETRIC_SMILE).isEmpty())
    }

    @Test
    fun smileOnRigWithoutSmileChannelIsReportedUnsupported() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dMinimal())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(jawOpen = 0.5f, smileLeft = 0.6f, smileRight = 0.6f))

        // Assert
        assertEquals(0.5f, result.value("ParamMouthOpenY"), tolerance)
        assertEquals(listOf(RigDiagnosticKind.UNSUPPORTED), result.kinds(RigSignal.SMILE))
        assertEquals(listOf(RigDiagnosticKind.UNSUPPORTED), result.kinds(RigSignal.SPEECH_WITH_SMILE))
    }

    @Test
    fun happyBlockingMouthReportsSpeechOverriddenByRig() {
        // Arrange
        val profile = SyntheticRigs.vrm1Standard(mapOf(VrmProceduralGroup.MOUTH to VrmOverrideMode.BLOCK))
        val retargeter = RigRetargeter(profile)

        // Act
        val result = retargeter.retarget(SemanticFaceInput(jawOpen = 0.5f, smileLeft = 0.6f, smileRight = 0.6f))

        // Assert: values are pre-override; the renderer applies the block, so it is reported, not hidden.
        assertEquals(0.5f, result.value("aa"), tolerance)
        assertEquals(0.6f, result.value("happy"), tolerance)
        val diagnostic = result.diagnosticsFor(RigSignal.SPEECH).single()
        assertEquals(RigDiagnosticKind.OVERRIDDEN_BY_RIG, diagnostic.kind)
        assertEquals(listOf("happy", "aa"), diagnostic.channelIds)
    }

    @Test
    fun happyBlendingBlinkReportsEyeClosureOverriddenOnlyWhileBothAreActive() {
        // Arrange
        val profile = SyntheticRigs.vrm1Standard(mapOf(VrmProceduralGroup.BLINK to VrmOverrideMode.BLEND))
        val retargeter = RigRetargeter(profile)

        // Act
        val smilingBlink = retargeter.retarget(
            SemanticFaceInput(eyeClosureLeft = 1f, eyeClosureRight = 1f, smileLeft = 0.6f, smileRight = 0.6f)
        )
        val plainBlink = retargeter.retarget(SemanticFaceInput(eyeClosureLeft = 1f, eyeClosureRight = 1f))

        // Assert
        assertEquals(listOf(RigDiagnosticKind.OVERRIDDEN_BY_RIG), smilingBlink.kinds(RigSignal.BILATERAL_EYE_CLOSURE))
        assertTrue(plainBlink.diagnostics.isEmpty(), "${plainBlink.diagnostics}")
    }

    // --- Cheek ---

    @Test
    fun cheekPuffOnRigWithoutCheekChannelIsReportedUnavailable() {
        // Arrange
        val standard = RigRetargeter(SyntheticRigs.vrm1Standard())
        val extended = RigRetargeter(SyntheticRigs.vrm1Extended())
        val puff = SemanticFaceInput(cheekPuff = 0.8f)

        // Act
        val withoutChannel = standard.retarget(puff)
        val withChannel = extended.retarget(puff)

        // Assert
        assertEquals(listOf(RigDiagnosticKind.UNSUPPORTED), withoutChannel.kinds(RigSignal.CHEEK_PUFF))
        assertEquals(0.8f, withChannel.value("cheekPuff"), tolerance)
        assertTrue(withChannel.diagnostics.isEmpty(), "${withChannel.diagnostics}")
    }

    @Test
    fun live2dBlushIsNotDrivenByCheekPuff() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dStandard())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(cheekPuff = 0.8f))

        // Assert
        assertEquals(0f, result.value("ParamCheek"), tolerance)
        assertEquals(listOf(RigDiagnosticKind.UNSUPPORTED), result.kinds(RigSignal.CHEEK_PUFF))
    }

    // --- Gaze ---

    @Test
    fun gazeMapsToSignedAndDirectionalChannels() {
        // Arrange
        val live2d = RigRetargeter(SyntheticRigs.live2dStandard())
        val vrm = RigRetargeter(SyntheticRigs.vrm1Standard())
        val input = SemanticFaceInput(gazeHorizontal = 0.8f, gazeVertical = -0.5f)

        // Act
        val l = live2d.retarget(input)
        val v = vrm.retarget(input)

        // Assert
        assertEquals(0.8f, l.value("ParamEyeBallX"), tolerance)
        assertEquals(-0.5f, l.value("ParamEyeBallY"), tolerance)
        assertEquals(0.8f, v.value("lookLeft"), tolerance)
        assertEquals(0f, v.value("lookRight"), tolerance)
        assertEquals(0.5f, v.value("lookDown"), tolerance)
        assertEquals(0f, v.value("lookUp"), tolerance)
    }

    @Test
    fun gazeOnRigWithoutGazeIsReportedPerAxis() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dMinimal())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(gazeHorizontal = 0.5f, gazeVertical = 0.5f))

        // Assert
        assertEquals(listOf(RigDiagnosticKind.UNSUPPORTED, RigDiagnosticKind.UNSUPPORTED), result.kinds(RigSignal.GAZE))
    }

    // --- Head and pose correctives ---

    @Test
    fun headBeyondDeclaredRangeIsClampedAndReported() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dStandard())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(headYaw = 45f))

        // Assert
        assertEquals(30f, result.value("ParamAngleX"), tolerance)
        assertTrue(RigDiagnosticKind.CLAMPED in result.kinds(RigSignal.HEAD_POSE))
    }

    @Test
    fun headAxisMissingFromRigIsReported() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dMinimal())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(headYaw = 10f, headPitch = 10f))

        // Assert
        assertEquals(10f, result.value("ParamAngleX"), tolerance)
        val diagnostic = result.diagnosticsFor(RigSignal.HEAD_POSE).single()
        assertEquals(RigDiagnosticKind.UNSUPPORTED, diagnostic.kind)
        assertTrue("pitch" in diagnostic.detail)
    }

    @Test
    fun invertedAxisIsAppliedOnce() {
        // Arrange
        val profile = RigCapabilityProfile(
            "mirrored",
            RigFamily.LIVE2D_PARAMETERS,
            listOf(RigChannel.degrees("ParamAngleX", RigChannelRole.HEAD_YAW, 30f, invertAxis = true)),
        )

        // Act
        val result = RigRetargeter(profile).retarget(SemanticFaceInput(headYaw = 10f))

        // Assert
        assertEquals(-10f, result.value("ParamAngleX"), tolerance)
    }

    @Test
    fun poseCorrectivesArePresentationAndStayAtRest() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.live2dStandard())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(headYaw = 20f))

        // Assert
        assertEquals(20f, result.value("ParamAngleX"), tolerance)
        assertEquals(0f, result.value("ParamBodyAngleX"), tolerance)
        assertEquals(ValueProvenance.REST, result.provenance["ParamBodyAngleX"])
        assertEquals(listOf(RigDiagnosticKind.PRESENTATION_NOT_DRIVEN), result.kinds(RigSignal.POSE_CORRECTIVE))
    }

    @Test
    fun headTurnOnRigWithoutCorrectivesProducesNoCorrectiveDiagnostic() {
        // Arrange
        val retargeter = RigRetargeter(SyntheticRigs.vrm1Standard())

        // Act
        val result = retargeter.retarget(SemanticFaceInput(headYaw = 20f))

        // Assert
        assertEquals(20f, result.value("headYaw"), tolerance)
        assertTrue(result.diagnostics.isEmpty(), "${result.diagnostics}")
    }

    // --- Custom ranges ---

    @Test
    fun customParameterRangeIsRespectedWithoutChangingSemantics() {
        // Arrange
        val profile = RigCapabilityProfile(
            "custom-range",
            RigFamily.LIVE2D_PARAMETERS,
            listOf(
                RigChannel(
                    "MouthOpen",
                    RigChannelRole.MOUTH_OPEN,
                    RigChannelUnit.WEIGHT,
                    min = 0f,
                    max = 2f,
                    rest = 0f
                ),
                RigChannel(
                    "Form",
                    RigChannelRole.MOUTH_FORM,
                    RigChannelUnit.SIGNED_WEIGHT,
                    min = -1f,
                    max = 3f,
                    rest = 1f
                ),
            ),
        )

        // Act
        val result = RigRetargeter(
            profile
        ).retarget(SemanticFaceInput(jawOpen = 0.5f, smileLeft = 0.5f, smileRight = 0.5f))

        // Assert
        assertEquals(1f, result.value("MouthOpen"), tolerance)
        assertEquals(2f, result.value("Form"), tolerance)
    }
}
