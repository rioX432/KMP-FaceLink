package io.github.kmpfacelink.avatar.rig

import io.github.kmpfacelink.avatar.Live2DParameterMapper
import io.github.kmpfacelink.avatar.ParameterMapping
import io.github.kmpfacelink.avatar.VrmConfig
import io.github.kmpfacelink.avatar.VrmParameterMapper
import io.github.kmpfacelink.avatar.VrmVersion
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.FaceTrackingData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Synthetic rig conformance: the same known semantic input drives the existing (unchanged) Live2D
 * and VRM mappers and the faithful common mapping onto declared 2D and 3D rigs. Lost signals are
 * asserted explicitly, so a regression or a fix both show up as a changed expectation.
 */
class RigConformanceTest {

    private val tolerance = 1e-4f

    private val live2dDefault = Live2DParameterMapper()::map
    private val vrm1Default = VrmParameterMapper(VrmConfig(version = VrmVersion.V1_0))::map
    private val vrm0Default = VrmParameterMapper(VrmConfig(version = VrmVersion.V0_X))::map

    private fun assertOutcomes(report: RigConformanceReport, expected: Map<RigSignal, ProbeOutcome>) {
        assertEquals(RigSignal.entries.toSet(), report.signals.keys)
        expected.forEach { (signal, outcome) ->
            assertEquals(outcome, report.outcome(signal), "${report.profileName} $signal: ${report.signals[signal]}")
        }
    }

    // --- Existing Live2D mapper on the standard 2D rig ---

    @Test
    fun live2dDefaultMapperOnStandardRig() {
        // Arrange
        val profile = SyntheticRigs.live2dStandard()

        // Act
        val report = RigSignalProbe.probe(profile, live2dDefault)

        // Assert
        assertOutcomes(
            report,
            mapOf(
                RigSignal.BILATERAL_EYE_CLOSURE to ProbeOutcome.PRESERVED,
                RigSignal.UNILATERAL_EYE_CLOSURE to ProbeOutcome.PRESERVED,
                RigSignal.SPEECH to ProbeOutcome.PRESERVED,
                RigSignal.LIP_SEAL to ProbeOutcome.PRESERVED,
                RigSignal.SMILE to ProbeOutcome.PRESERVED,
                RigSignal.ASYMMETRIC_SMILE to ProbeOutcome.COLLAPSED,
                RigSignal.SPEECH_WITH_SMILE to ProbeOutcome.PRESERVED,
                RigSignal.CHEEK_PUFF to ProbeOutcome.NO_RIG_CHANNEL,
                RigSignal.GAZE to ProbeOutcome.PRESERVED,
                RigSignal.HEAD_POSE to ProbeOutcome.PRESERVED,
                RigSignal.POSE_CORRECTIVE to ProbeOutcome.PRESERVED,
            ),
        )
        assertTrue(report.undeclaredOutputs.isEmpty(), "${report.undeclaredOutputs}")
        assertTrue(report.undrivenChannels.isEmpty(), "${report.undrivenChannels}")
        assertTrue(report.rangeViolations.isEmpty(), "${report.rangeViolations}")
        assertTrue(report.trackingLossOutput.isEmpty())
    }

    @Test
    fun live2dDefaultMapperDrivesBlushAndBodyFromOtherSignals() {
        // Arrange
        val profile = SyntheticRigs.live2dStandard()

        // Act
        val report = RigSignalProbe.probe(profile, live2dDefault)

        // Assert: cheek puff moves the blush parameter; head pose moves body follow (presentation).
        assertEquals(listOf("ParamCheek"), report.signals.getValue(RigSignal.CHEEK_PUFF).offRoleChannels)
        assertEquals(
            listOf("ParamBodyAngleX", "ParamBodyAngleY", "ParamBodyAngleZ"),
            report.signals.getValue(RigSignal.HEAD_POSE).offRoleChannels,
        )
    }

    @Test
    fun live2dDefaultMapperCollapsesWinkOnMinimalRig() {
        // Arrange: a host that only has a shared eye parameter can only consume a collapsed blink.
        val profile = SyntheticRigs.live2dMinimal()
        val sharedEye: (FaceTrackingData) -> Map<String, Float> = { data ->
            val out = live2dDefault(data)
            val left = out["ParamEyeLOpen"]
            val right = out["ParamEyeROpen"]
            if (left == null || right == null) out else out + ("ParamEyeOpen" to (left + right) / 2f)
        }

        // Act
        val report = RigSignalProbe.probe(profile, sharedEye)

        // Assert
        assertEquals(ProbeOutcome.COLLAPSED, report.outcome(RigSignal.UNILATERAL_EYE_CLOSURE))
        assertEquals(ProbeOutcome.PRESERVED, report.outcome(RigSignal.BILATERAL_EYE_CLOSURE))
        assertEquals(ProbeOutcome.PARTIAL, report.outcome(RigSignal.HEAD_POSE))
        assertTrue("ParamEyeLOpen" in report.undeclaredOutputs)
    }

    // --- Existing VRM mappers on standard 3D rigs ---

    @Test
    fun vrm1DefaultMapperOnStandardRig() {
        // Arrange
        val profile = SyntheticRigs.vrm1Standard()

        // Act
        val report = RigSignalProbe.probe(profile, vrm1Default)

        // Assert
        assertOutcomes(
            report,
            mapOf(
                RigSignal.BILATERAL_EYE_CLOSURE to ProbeOutcome.PRESERVED,
                RigSignal.UNILATERAL_EYE_CLOSURE to ProbeOutcome.PRESERVED,
                RigSignal.SPEECH to ProbeOutcome.PRESERVED,
                RigSignal.LIP_SEAL to ProbeOutcome.COLLAPSED,
                RigSignal.SMILE to ProbeOutcome.PRESERVED,
                RigSignal.ASYMMETRIC_SMILE to ProbeOutcome.COLLAPSED,
                RigSignal.SPEECH_WITH_SMILE to ProbeOutcome.PRESERVED,
                RigSignal.CHEEK_PUFF to ProbeOutcome.NO_RIG_CHANNEL,
                RigSignal.GAZE to ProbeOutcome.PRESERVED,
                RigSignal.HEAD_POSE to ProbeOutcome.PRESERVED,
                RigSignal.POSE_CORRECTIVE to ProbeOutcome.NO_RIG_CHANNEL,
            ),
        )
        assertTrue(report.undeclaredOutputs.isEmpty(), "${report.undeclaredOutputs}")
        assertTrue(report.undrivenChannels.isEmpty(), "${report.undrivenChannels}")
        assertTrue(report.rangeViolations.isEmpty(), "${report.rangeViolations}")
        assertTrue(report.trackingLossOutput.isEmpty())
    }

    @Test
    fun vrm0DefaultMapperIdsDoNotMatchSpecUnilateralBlinkPresets() {
        // Arrange: VRM 0.x presetName enum uses "Blink_L"/"Blink_R" and has no "Surprise" preset.
        val profile = SyntheticRigs.vrm0Standard()

        // Act
        val report = RigSignalProbe.probe(profile, vrm0Default)

        // Assert: characterises the existing V0_BLINK_L/V0_BLINK_R/V0_SURPRISE ids; the wink only
        // reaches the shared Blink preset, so it collapses on a rig using specification names.
        assertEquals(setOf("BlinkL", "BlinkR", "Surprise"), report.undeclaredOutputs)
        assertEquals(setOf("Blink_L", "Blink_R"), report.undrivenChannels)
        assertEquals(ProbeOutcome.COLLAPSED, report.outcome(RigSignal.UNILATERAL_EYE_CLOSURE))
        assertEquals(ProbeOutcome.PRESERVED, report.outcome(RigSignal.BILATERAL_EYE_CLOSURE))
        assertTrue(report.rangeViolations.isEmpty(), "${report.rangeViolations}")
    }

    // --- Extended 3D rig: custom expressions are only driven when mapped explicitly ---

    @Test
    fun vrm1DefaultMapperLeavesExtendedCustomExpressionsUndriven() {
        // Arrange
        val profile = SyntheticRigs.vrm1Extended()

        // Act
        val report = RigSignalProbe.probe(profile, vrm1Default)

        // Assert
        assertEquals(setOf("mouthSmileLeft", "mouthSmileRight", "mouthClose", "cheekPuff"), report.undrivenChannels)
        assertEquals(ProbeOutcome.NOT_DRIVEN, report.outcome(RigSignal.CHEEK_PUFF))
        assertEquals(ProbeOutcome.COLLAPSED, report.outcome(RigSignal.ASYMMETRIC_SMILE))
        assertEquals(ProbeOutcome.COLLAPSED, report.outcome(RigSignal.LIP_SEAL))
    }

    @Test
    fun explicitCustomMappingsDriveExtendedExpressions() {
        // Arrange
        val profile = SyntheticRigs.vrm1Extended()
        val mapper = VrmParameterMapper(
            VrmConfig(
                version = VrmVersion.V1_0,
                customMappings = mapOf(
                    "mouthSmileLeft" to ParameterMapping.Direct(BlendShape.MOUTH_SMILE_LEFT),
                    "mouthSmileRight" to ParameterMapping.Direct(BlendShape.MOUTH_SMILE_RIGHT),
                    "mouthClose" to ParameterMapping.Direct(BlendShape.MOUTH_CLOSE),
                    "cheekPuff" to ParameterMapping.Direct(BlendShape.CHEEK_PUFF),
                ),
            ),
        )

        // Act
        val report = RigSignalProbe.probe(profile, mapper::map)

        // Assert
        assertTrue(report.undrivenChannels.isEmpty(), "${report.undrivenChannels}")
        assertEquals(ProbeOutcome.PRESERVED, report.outcome(RigSignal.CHEEK_PUFF))
        assertEquals(ProbeOutcome.PRESERVED, report.outcome(RigSignal.ASYMMETRIC_SMILE))
        assertEquals(ProbeOutcome.PRESERVED, report.outcome(RigSignal.LIP_SEAL))
        assertTrue(report.rangeViolations.isEmpty(), "${report.rangeViolations}")
    }

    // --- Common (faithful) mapping conforms to its own static capability analysis ---

    @Test
    fun commonMappingOutcomesMatchStaticSupportOnEveryRig() {
        // Arrange
        val expectedOutcome = mapOf(
            SignalSupportLevel.FULL to ProbeOutcome.PRESERVED,
            SignalSupportLevel.ATTENUATED_BY_RIG to ProbeOutcome.PRESERVED,
            SignalSupportLevel.PARTIAL to ProbeOutcome.PARTIAL,
            SignalSupportLevel.COLLAPSED to ProbeOutcome.COLLAPSED,
            SignalSupportLevel.PRESENTATION_ONLY to ProbeOutcome.NOT_DRIVEN,
        )
        val profiles = SyntheticRigs.all() +
            SyntheticRigs.vrm1Standard(mapOf(VrmProceduralGroup.MOUTH to VrmOverrideMode.BLOCK))

        for (profile in profiles) {
            // Act
            val report = RigSignalProbe.probe(profile, RigSignalProbe.retargeterMapping(profile))
            val support = profile.signalSupport()

            // Assert
            for ((signal, result) in report.signals) {
                val level = support.getValue(signal).level
                val expected = expectedOutcome[level] ?: continue
                assertEquals(expected, result.outcome, "${profile.name} $signal ($level)")
            }
            assertTrue(report.undeclaredOutputs.isEmpty(), "${profile.name}: ${report.undeclaredOutputs}")
            assertTrue(report.rangeViolations.isEmpty(), "${profile.name}: ${report.rangeViolations}")
            assertTrue(report.trackingLossOutput.isEmpty())
        }
    }

    @Test
    fun commonMappingDoesNotDriveSemanticLeaks() {
        // Arrange
        val profile = SyntheticRigs.live2dStandard()

        // Act
        val report = RigSignalProbe.probe(profile, RigSignalProbe.retargeterMapping(profile))

        // Assert: unlike the artist-tuned default mapper, no blush or body follow is invented.
        report.signals.values.forEach {
            assertTrue(
                it.offRoleChannels.isEmpty(),
                "${it.signal}: ${it.offRoleChannels}"
            )
        }
    }

    // --- Tracking faithfulness vs presentation ---

    @Test
    fun live2dGainIsReportedAsPresentationDelta() {
        // Arrange
        val profile = SyntheticRigs.live2dStandard()
        val input = SemanticFaceInput(eyeClosureLeft = 1f, jawOpen = 0.5f, headYaw = 10f)

        // Act
        val deltas = RigSignalProbe.presentationDeltas(profile, live2dDefault, input)

        // Assert: the eye is faithful; mouth (x1.4) and head (x1.5) carry artist gain.
        assertEquals(0f, deltas.getValue("ParamEyeLOpen"), tolerance)
        assertEquals(0.2f, deltas.getValue("ParamMouthOpenY"), tolerance)
        assertEquals(5f, deltas.getValue("ParamAngleX"), tolerance)
        assertTrue("ParamBodyAngleX" !in deltas)
    }

    @Test
    fun vrmHeadTransformIsConvertedExactlyOnce() {
        // Arrange
        val profile = SyntheticRigs.vrm1Standard()
        val input = SemanticFaceInput(headYaw = 20f, headPitch = -12f, headRoll = 7f)

        // Act
        val deltas = RigSignalProbe.presentationDeltas(profile, vrm1Default, input)

        // Assert
        listOf("headYaw", "headPitch", "headRoll").forEach { assertEquals(0f, deltas.getValue(it), tolerance, it) }
    }

    @Test
    fun semanticInputRoundTripsThroughTrackingData() {
        // Arrange
        val input = SemanticFaceInput(
            eyeClosureLeft = 0.9f, eyeClosureRight = 0.1f, jawOpen = 0.4f, lipSeal = 0.2f,
            smileLeft = 0.7f, smileRight = 0.3f, cheekPuff = 0.5f, gazeHorizontal = -0.6f, gazeVertical = 0.4f,
            headYaw = 15f, headPitch = -5f, headRoll = 3f,
        )

        // Act
        val roundTrip = input.toFaceTrackingData().toSemanticInput()

        // Assert
        assertEquals(input, roundTrip)
    }
}
