package io.github.kmpfacelink.avatar.rig

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RigCapabilityProfileTest {

    private fun live2d(vararg channels: RigChannel) =
        RigCapabilityProfile("test", RigFamily.LIVE2D_PARAMETERS, channels.toList())

    private fun vrm1(vararg channels: RigChannel) =
        RigCapabilityProfile("test", RigFamily.VRM1_EXPRESSIONS, channels.toList())

    private fun RigCapabilityProfile.issueKinds() = validate().map { it.kind }.toSet()

    private fun RigCapabilityProfile.level(signal: RigSignal) = signalSupport().getValue(signal).level

    // --- Validation ---

    @Test
    fun syntheticReferenceRigsAreValid() {
        // Arrange
        val profiles = SyntheticRigs.all() + SyntheticRigs.vrm1Standard(
            mapOf(VrmProceduralGroup.MOUTH to VrmOverrideMode.BLOCK),
        )

        // Act
        val issues = profiles.associate { it.name to it.validate() }

        // Assert
        issues.forEach { (name, list) -> assertTrue(list.isEmpty(), "$name: $list") }
    }

    @Test
    fun emptyProfileAndBlankNameAreRejected() {
        // Arrange
        val profile = RigCapabilityProfile(" ", RigFamily.LIVE2D_PARAMETERS, emptyList())

        // Act
        val kinds = profile.issueKinds()

        // Assert
        assertEquals(setOf(RigProfileIssueKind.BLANK_NAME, RigProfileIssueKind.EMPTY_PROFILE), kinds)
    }

    @Test
    fun duplicateAndBlankIdsAreRejected() {
        // Arrange
        val profile = live2d(
            RigChannel.weight("ParamMouthOpenY", RigChannelRole.MOUTH_OPEN),
            RigChannel.weight("ParamMouthOpenY", RigChannelRole.OTHER),
            RigChannel.weight("", RigChannelRole.OTHER),
        )

        // Act
        val kinds = profile.issueKinds()

        // Assert
        assertEquals(setOf(RigProfileIssueKind.DUPLICATE_ID, RigProfileIssueKind.BLANK_ID), kinds)
    }

    @Test
    fun duplicateSemanticRoleIsRejectedButOtherMayRepeat() {
        // Arrange
        val profile = live2d(
            RigChannel.weight("MouthA", RigChannelRole.MOUTH_OPEN),
            RigChannel.weight("MouthB", RigChannelRole.MOUTH_OPEN),
            RigChannel.weight("BrowA", RigChannelRole.OTHER),
            RigChannel.weight("BrowB", RigChannelRole.OTHER),
        )

        // Act
        val issues = profile.validate()

        // Assert
        assertEquals(listOf(RigProfileIssueKind.DUPLICATE_ROLE), issues.map { it.kind })
        assertEquals("MouthA,MouthB", issues.single().channelId)
    }

    @Test
    fun invalidRangesAreRejected() {
        // Arrange
        val profile = live2d(
            RigChannel("Inverted", RigChannelRole.OTHER, RigChannelUnit.WEIGHT, min = 1f, max = 0f, rest = 0f),
            RigChannel("NaN", RigChannelRole.OTHER, RigChannelUnit.WEIGHT, min = 0f, max = Float.NaN, rest = 0f),
            RigChannel("Rest", RigChannelRole.OTHER, RigChannelUnit.WEIGHT, min = 0f, max = 1f, rest = 2f),
        )

        // Act
        val byChannel = profile.validate().associate { it.channelId to it.kind }

        // Assert
        assertEquals(RigProfileIssueKind.INVALID_RANGE, byChannel["Inverted"])
        assertEquals(RigProfileIssueKind.INVALID_RANGE, byChannel["NaN"])
        assertEquals(RigProfileIssueKind.REST_OUT_OF_RANGE, byChannel["Rest"])
    }

    @Test
    fun headRoleDeclaredAsWeightIsAUnitMismatch() {
        // Arrange
        val profile = live2d(RigChannel.weight("ParamAngleX", RigChannelRole.HEAD_YAW))

        // Act
        val kinds = profile.issueKinds()

        // Assert
        assertEquals(setOf(RigProfileIssueKind.UNIT_MISMATCH), kinds)
    }

    @Test
    fun axisInversionOnUnsignedWeightIsRejected() {
        // Arrange
        val channel = RigChannel.weight("ParamMouthOpenY", RigChannelRole.MOUTH_OPEN).copy(invertAxis = true)

        // Act
        val kinds = live2d(channel).issueKinds()

        // Assert
        assertEquals(setOf(RigProfileIssueKind.INVALID_AXIS_INVERSION), kinds)
    }

    @Test
    fun vrmExpressionOutsideUnitWeightRangeIsRejected() {
        // Arrange
        val signed = RigChannel("lookX", RigChannelRole.GAZE_X, RigChannelUnit.SIGNED_WEIGHT, -1f, 1f, 0f)
        val wide = RigChannel("aa", RigChannelRole.MOUTH_OPEN, RigChannelUnit.WEIGHT, 0f, 2f, 0f)

        // Act
        val issues = vrm1(signed, wide).validate()

        // Assert
        assertEquals(
            setOf("lookX", "aa"),
            issues.filter {
                it.kind == RigProfileIssueKind.VRM_EXPRESSION_RANGE
            }.map { it.channelId }.toSet()
        )
    }

    @Test
    fun vrmHeadDegreesAreTransformsNotExpressions() {
        // Arrange
        val profile = vrm1(RigChannel.degrees("headYaw", RigChannelRole.HEAD_YAW, 90f))

        // Act
        val issues = profile.validate()

        // Assert
        assertTrue(issues.isEmpty(), "$issues")
    }

    @Test
    fun vrmOverridesOnLive2DAreRejected() {
        // Arrange
        val channel = RigChannel.weight(
            "ParamMouthForm",
            RigChannelRole.OTHER,
            overrides = mapOf(VrmProceduralGroup.MOUTH to VrmOverrideMode.BLOCK),
        )

        // Act
        val kinds = live2d(channel).issueKinds()

        // Assert
        assertEquals(setOf(RigProfileIssueKind.OVERRIDE_NOT_SUPPORTED), kinds)
    }

    @Test
    fun vrm0HasNoOverrideProperties() {
        // Arrange
        val channel = RigChannel.weight(
            "Joy",
            RigChannelRole.SMILE_BOTH,
            overrides = mapOf(VrmProceduralGroup.MOUTH to VrmOverrideMode.BLOCK),
        )
        val profile = RigCapabilityProfile("vrm0", RigFamily.VRM0_BLEND_SHAPE_PROXY, listOf(channel))

        // Act
        val kinds = profile.issueKinds()

        // Assert
        assertEquals(setOf(RigProfileIssueKind.OVERRIDE_NOT_SUPPORTED), kinds)
    }

    @Test
    fun expressionOverridingItsOwnProceduralGroupIsRejected() {
        // Arrange
        val channel = RigChannel.weight(
            "blink",
            RigChannelRole.EYE_CLOSE_BOTH,
            proceduralGroup = VrmProceduralGroup.BLINK,
            overrides = mapOf(VrmProceduralGroup.BLINK to VrmOverrideMode.BLEND),
        )

        // Act
        val kinds = vrm1(channel).issueKinds()

        // Assert
        assertEquals(setOf(RigProfileIssueKind.SELF_OVERRIDE), kinds)
    }

    // --- Static signal support ---

    @Test
    fun live2dStandardSupport() {
        // Arrange
        val profile = SyntheticRigs.live2dStandard()

        // Act / Assert
        assertEquals(SignalSupportLevel.FULL, profile.level(RigSignal.UNILATERAL_EYE_CLOSURE))
        assertEquals(SignalSupportLevel.APPROXIMATED, profile.level(RigSignal.LIP_SEAL))
        assertEquals(SignalSupportLevel.COLLAPSED, profile.level(RigSignal.ASYMMETRIC_SMILE))
        assertEquals(SignalSupportLevel.FULL, profile.level(RigSignal.SPEECH_WITH_SMILE))
        assertEquals(SignalSupportLevel.FULL, profile.level(RigSignal.GAZE))
        assertEquals(SignalSupportLevel.FULL, profile.level(RigSignal.HEAD_POSE))
        assertEquals(SignalSupportLevel.PRESENTATION_ONLY, profile.level(RigSignal.POSE_CORRECTIVE))
    }

    @Test
    fun live2dBlushParameterDoesNotClaimCheekPuff() {
        // Arrange
        val profile = SyntheticRigs.live2dStandard()

        // Act
        val level = profile.level(RigSignal.CHEEK_PUFF)

        // Assert: ParamCheek is "blush when +" in the Cubism standard list, not cheek deformation.
        assertEquals(SignalSupportLevel.UNSUPPORTED, level)
    }

    @Test
    fun live2dMinimalSupport() {
        // Arrange
        val profile = SyntheticRigs.live2dMinimal()

        // Act / Assert
        assertEquals(SignalSupportLevel.FULL, profile.level(RigSignal.BILATERAL_EYE_CLOSURE))
        assertEquals(SignalSupportLevel.COLLAPSED, profile.level(RigSignal.UNILATERAL_EYE_CLOSURE))
        assertEquals(SignalSupportLevel.UNSUPPORTED, profile.level(RigSignal.SMILE))
        assertEquals(SignalSupportLevel.UNSUPPORTED, profile.level(RigSignal.SPEECH_WITH_SMILE))
        assertEquals(SignalSupportLevel.UNSUPPORTED, profile.level(RigSignal.GAZE))
        assertEquals(SignalSupportLevel.PARTIAL, profile.level(RigSignal.HEAD_POSE))
    }

    @Test
    fun vrmStandardAndExtendedSupport() {
        // Arrange
        val standard = SyntheticRigs.vrm1Standard()
        val extended = SyntheticRigs.vrm1Extended()

        // Act / Assert
        assertEquals(SignalSupportLevel.FULL, standard.level(RigSignal.UNILATERAL_EYE_CLOSURE))
        assertEquals(SignalSupportLevel.APPROXIMATED, standard.level(RigSignal.LIP_SEAL))
        assertEquals(SignalSupportLevel.COLLAPSED, standard.level(RigSignal.ASYMMETRIC_SMILE))
        assertEquals(SignalSupportLevel.UNSUPPORTED, standard.level(RigSignal.CHEEK_PUFF))
        assertEquals(SignalSupportLevel.UNSUPPORTED, standard.level(RigSignal.POSE_CORRECTIVE))
        assertEquals(SignalSupportLevel.FULL, extended.level(RigSignal.LIP_SEAL))
        assertEquals(SignalSupportLevel.FULL, extended.level(RigSignal.ASYMMETRIC_SMILE))
        assertEquals(SignalSupportLevel.FULL, extended.level(RigSignal.CHEEK_PUFF))
    }

    @Test
    fun happyThatOverridesMouthAttenuatesSpeechWithSmile() {
        // Arrange
        val blocking = SyntheticRigs.vrm1Standard(mapOf(VrmProceduralGroup.MOUTH to VrmOverrideMode.BLOCK))
        val blending = SyntheticRigs.vrm1Standard(mapOf(VrmProceduralGroup.MOUTH to VrmOverrideMode.BLEND))
        val none = SyntheticRigs.vrm1Standard(mapOf(VrmProceduralGroup.MOUTH to VrmOverrideMode.NONE))

        // Act / Assert
        assertEquals(SignalSupportLevel.ATTENUATED_BY_RIG, blocking.level(RigSignal.SPEECH_WITH_SMILE))
        assertEquals(SignalSupportLevel.ATTENUATED_BY_RIG, blending.level(RigSignal.SPEECH_WITH_SMILE))
        assertEquals(SignalSupportLevel.FULL, none.level(RigSignal.SPEECH_WITH_SMILE))
    }

    @Test
    fun supportCoversEverySignal() {
        // Arrange
        val profile = SyntheticRigs.live2dMinimal()

        // Act
        val support = profile.signalSupport()

        // Assert
        assertEquals(RigSignal.entries.toSet(), support.keys)
    }
}
