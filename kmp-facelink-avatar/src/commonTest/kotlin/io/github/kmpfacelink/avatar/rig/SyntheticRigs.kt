package io.github.kmpfacelink.avatar.rig

import io.github.kmpfacelink.avatar.rig.RigChannelRole.CHEEK_PUFF
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_CLOSE_BOTH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_CLOSE_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_CLOSE_RIGHT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_OPEN_BOTH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_OPEN_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_OPEN_RIGHT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_DOWN
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_RIGHT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_UP
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_X
import io.github.kmpfacelink.avatar.rig.RigChannelRole.GAZE_Y
import io.github.kmpfacelink.avatar.rig.RigChannelRole.HEAD_PITCH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.HEAD_ROLL
import io.github.kmpfacelink.avatar.rig.RigChannelRole.HEAD_YAW
import io.github.kmpfacelink.avatar.rig.RigChannelRole.LIP_SEAL
import io.github.kmpfacelink.avatar.rig.RigChannelRole.MOUTH_FORM
import io.github.kmpfacelink.avatar.rig.RigChannelRole.MOUTH_OPEN
import io.github.kmpfacelink.avatar.rig.RigChannelRole.OTHER
import io.github.kmpfacelink.avatar.rig.RigChannelRole.POSE_CORRECTIVE_PITCH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.POSE_CORRECTIVE_ROLL
import io.github.kmpfacelink.avatar.rig.RigChannelRole.POSE_CORRECTIVE_YAW
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_BOTH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_RIGHT
import io.github.kmpfacelink.avatar.rig.VrmProceduralGroup.BLINK
import io.github.kmpfacelink.avatar.rig.VrmProceduralGroup.LOOK_AT
import io.github.kmpfacelink.avatar.rig.VrmProceduralGroup.MOUTH

/**
 * Synthetic reference rigs. No real model, asset or renderer is involved: each profile is only the
 * declaration a host would build from its model metadata.
 *
 * Live2D ranges follow the Cubism Editor "Standard Parameter List"
 * (https://docs.live2d.com/en/cubism-editor-manual/standard-parameter-list/), where `ParamCheek` is
 * a blush parameter, not cheek deformation. VRM names follow the VRM 0.x `presetName` enum and the
 * VRM 1.0 `VRMC_vrm` expression presets (https://github.com/vrm-c/vrm-specification). Head channels
 * on VRM rigs are host-driven bone transforms, declared separately from expressions.
 */
internal object SyntheticRigs {

    private const val LIVE2D_HEAD_LIMIT = 30f
    private const val LIVE2D_BODY_LIMIT = 10f
    private const val VRM_HEAD_LIMIT = 90f

    private fun live2dWeight(id: String, role: RigChannelRole, rest: Float = 0f) =
        RigChannel(id, role, RigChannelUnit.WEIGHT, min = 0f, max = 1f, rest = rest)

    private fun live2dSigned(id: String, role: RigChannelRole) =
        RigChannel(id, role, RigChannelUnit.SIGNED_WEIGHT, min = -1f, max = 1f, rest = 0f)

    /** The 19 standard Cubism parameters the default Live2D mapper emits. */
    fun live2dStandard(): RigCapabilityProfile = RigCapabilityProfile(
        name = "live2d-standard",
        family = RigFamily.LIVE2D_PARAMETERS,
        channels = listOf(
            live2dWeight("ParamEyeLOpen", EYE_OPEN_LEFT, rest = 1f),
            live2dWeight("ParamEyeROpen", EYE_OPEN_RIGHT, rest = 1f),
            live2dWeight("ParamEyeLSmile", OTHER),
            live2dWeight("ParamEyeRSmile", OTHER),
            live2dSigned("ParamEyeBallX", GAZE_X),
            live2dSigned("ParamEyeBallY", GAZE_Y),
            live2dSigned("ParamBrowLY", OTHER),
            live2dSigned("ParamBrowRY", OTHER),
            live2dSigned("ParamBrowLAngle", OTHER),
            live2dSigned("ParamBrowRAngle", OTHER),
            live2dWeight("ParamMouthOpenY", MOUTH_OPEN),
            live2dSigned("ParamMouthForm", MOUTH_FORM),
            live2dWeight("ParamCheek", OTHER),
            RigChannel.degrees("ParamAngleX", HEAD_YAW, LIVE2D_HEAD_LIMIT),
            RigChannel.degrees("ParamAngleY", HEAD_PITCH, LIVE2D_HEAD_LIMIT),
            RigChannel.degrees("ParamAngleZ", HEAD_ROLL, LIVE2D_HEAD_LIMIT),
            RigChannel.degrees("ParamBodyAngleX", POSE_CORRECTIVE_YAW, LIVE2D_BODY_LIMIT),
            RigChannel.degrees("ParamBodyAngleY", POSE_CORRECTIVE_PITCH, LIVE2D_BODY_LIMIT),
            RigChannel.degrees("ParamBodyAngleZ", POSE_CORRECTIVE_ROLL, LIVE2D_BODY_LIMIT),
        ),
    )

    /** A minimal Live2D-like rig: one shared eye parameter, mouth opening and yaw only. */
    fun live2dMinimal(): RigCapabilityProfile = RigCapabilityProfile(
        name = "live2d-minimal",
        family = RigFamily.LIVE2D_PARAMETERS,
        channels = listOf(
            live2dWeight("ParamEyeOpen", EYE_OPEN_BOTH, rest = 1f),
            live2dWeight("ParamMouthOpenY", MOUTH_OPEN),
            RigChannel.degrees("ParamAngleX", HEAD_YAW, LIVE2D_HEAD_LIMIT),
        ),
    )

    /** VRM 0.x presets with their specification names (`Blink_L`, `Blink_R`; no `Surprise`). */
    fun vrm0Standard(): RigCapabilityProfile = RigCapabilityProfile(
        name = "vrm0-standard",
        family = RigFamily.VRM0_BLEND_SHAPE_PROXY,
        channels = listOf(
            RigChannel.weight("Neutral", OTHER),
            RigChannel.weight("A", MOUTH_OPEN),
            RigChannel.weight("I", OTHER),
            RigChannel.weight("U", OTHER),
            RigChannel.weight("E", OTHER),
            RigChannel.weight("O", OTHER),
            RigChannel.weight("Blink", EYE_CLOSE_BOTH),
            RigChannel.weight("Blink_L", EYE_CLOSE_LEFT),
            RigChannel.weight("Blink_R", EYE_CLOSE_RIGHT),
            RigChannel.weight("Joy", SMILE_BOTH),
            RigChannel.weight("Angry", OTHER),
            RigChannel.weight("Sorrow", OTHER),
            RigChannel.weight("Fun", OTHER),
            RigChannel.weight("LookUp", GAZE_UP),
            RigChannel.weight("LookDown", GAZE_DOWN),
            RigChannel.weight("LookLeft", GAZE_LEFT),
            RigChannel.weight("LookRight", GAZE_RIGHT),
            RigChannel.degrees("HeadYaw", HEAD_YAW, VRM_HEAD_LIMIT),
            RigChannel.degrees("HeadPitch", HEAD_PITCH, VRM_HEAD_LIMIT),
            RigChannel.degrees("HeadRoll", HEAD_ROLL, VRM_HEAD_LIMIT),
        ),
    )

    /** VRM 1.0 preset expressions only. `happy` stands in for a symmetric smile. */
    fun vrm1Standard(happyOverrides: Map<VrmProceduralGroup, VrmOverrideMode> = emptyMap()): RigCapabilityProfile =
        RigCapabilityProfile(
            name = "vrm1-standard",
            family = RigFamily.VRM1_EXPRESSIONS,
            channels = vrm1PresetChannels(happyOverrides),
        )

    /**
     * VRM 1.0 presets plus ARKit-like custom expressions. A custom expression exists only because
     * this rig declares it; nothing assumes every VRM carries them.
     */
    fun vrm1Extended(): RigCapabilityProfile = RigCapabilityProfile(
        name = "vrm1-extended",
        family = RigFamily.VRM1_EXPRESSIONS,
        channels = vrm1PresetChannels(emptyMap()) + listOf(
            RigChannel.weight("mouthSmileLeft", SMILE_LEFT),
            RigChannel.weight("mouthSmileRight", SMILE_RIGHT),
            RigChannel.weight("mouthClose", LIP_SEAL),
            RigChannel.weight("cheekPuff", CHEEK_PUFF),
        ),
    )

    fun all(): List<RigCapabilityProfile> =
        listOf(live2dStandard(), live2dMinimal(), vrm0Standard(), vrm1Standard(), vrm1Extended())

    private fun vrm1PresetChannels(happyOverrides: Map<VrmProceduralGroup, VrmOverrideMode>): List<RigChannel> = listOf(
        RigChannel.weight("happy", SMILE_BOTH, overrides = happyOverrides),
        RigChannel.weight("angry", OTHER),
        RigChannel.weight("sad", OTHER),
        RigChannel.weight("relaxed", OTHER),
        RigChannel.weight("surprised", OTHER),
        RigChannel.weight("aa", MOUTH_OPEN, proceduralGroup = MOUTH),
        RigChannel.weight("ih", OTHER, proceduralGroup = MOUTH),
        RigChannel.weight("ou", OTHER, proceduralGroup = MOUTH),
        RigChannel.weight("ee", OTHER, proceduralGroup = MOUTH),
        RigChannel.weight("oh", OTHER, proceduralGroup = MOUTH),
        RigChannel.weight("blink", EYE_CLOSE_BOTH, proceduralGroup = BLINK),
        RigChannel.weight("blinkLeft", EYE_CLOSE_LEFT, proceduralGroup = BLINK),
        RigChannel.weight("blinkRight", EYE_CLOSE_RIGHT, proceduralGroup = BLINK),
        RigChannel.weight("lookUp", GAZE_UP, proceduralGroup = LOOK_AT),
        RigChannel.weight("lookDown", GAZE_DOWN, proceduralGroup = LOOK_AT),
        RigChannel.weight("lookLeft", GAZE_LEFT, proceduralGroup = LOOK_AT),
        RigChannel.weight("lookRight", GAZE_RIGHT, proceduralGroup = LOOK_AT),
        RigChannel.weight("neutral", OTHER),
        RigChannel.degrees("headYaw", HEAD_YAW, VRM_HEAD_LIMIT),
        RigChannel.degrees("headPitch", HEAD_PITCH, VRM_HEAD_LIMIT),
        RigChannel.degrees("headRoll", HEAD_ROLL, VRM_HEAD_LIMIT),
    )
}
