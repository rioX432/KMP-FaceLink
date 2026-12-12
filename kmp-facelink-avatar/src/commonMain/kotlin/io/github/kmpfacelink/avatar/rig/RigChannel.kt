package io.github.kmpfacelink.avatar.rig

/**
 * The kind of target rig a [RigCapabilityProfile] describes.
 *
 * @property isVrm expression channels are VRM expressions with weights in [0, 1]
 * @property supportsOverrides the format defines expression override properties (VRM 1.0 only;
 *   the VRM 0.x BlendShapeProxy specification has none)
 */
internal enum class RigFamily(val isVrm: Boolean, val supportsOverrides: Boolean) {
    /** Live2D Cubism-style named parameters with model-defined ranges. */
    LIVE2D_PARAMETERS(isVrm = false, supportsOverrides = false),

    /** VRM 0.x BlendShapeProxy expressions (weights in [0, 1]). */
    VRM0_BLEND_SHAPE_PROXY(isVrm = true, supportsOverrides = false),

    /** VRM 1.0 ExpressionManager expressions (weights in [0, 1]). */
    VRM1_EXPRESSIONS(isVrm = true, supportsOverrides = true),
}

/** The value space of one rig channel. */
internal enum class RigChannelUnit {
    /** An unsigned weight; `min` is the "absent" end of the declared range. */
    WEIGHT,

    /** A signed weight; `rest` is the neutral point between `min` and `max`. */
    SIGNED_WEIGHT,

    /** A rotation in degrees, passed through and clamped to the declared range. */
    DEGREES,
}

/**
 * The VRM procedural expression group a channel belongs to, as used by VRM 1.0 override properties.
 *
 * VRM 1.0 (`VRMC_vrm` expressions, "Procedural override"): `overrideMouth` targets `aa`/`ih`/`ou`/
 * `ee`/`oh`, `overrideBlink` targets `blink`/`blinkLeft`/`blinkRight`, `overrideLookAt` targets
 * `lookUp`/`lookDown`/`lookLeft`/`lookRight`. The specification leaves custom expressions undefined,
 * so membership is declared by the rig, never inferred from a name.
 */
internal enum class VrmProceduralGroup(val overrideProperty: String) {
    MOUTH("overrideMouth"),
    BLINK("overrideBlink"),
    LOOK_AT("overrideLookAt"),
}

/** VRM 1.0 override mode: `none`, `block` (target weight set to 0) or `blend` (target attenuated). */
internal enum class VrmOverrideMode {
    NONE,
    BLOCK,
    BLEND,
}

/**
 * What a rig channel means, in terms of the semantic signals it can carry.
 *
 * [unit] is the value space a channel with this role must use; `null` means any unit is allowed
 * (used by [OTHER], a declared channel the common mapping does not drive). [signal] is the semantic
 * signal the channel primarily carries, or `null` for [OTHER].
 */
internal enum class RigChannelRole(val unit: RigChannelUnit?, val signal: RigSignal?) {
    EYE_CLOSE_BOTH(RigChannelUnit.WEIGHT, RigSignal.BILATERAL_EYE_CLOSURE),
    EYE_CLOSE_LEFT(RigChannelUnit.WEIGHT, RigSignal.BILATERAL_EYE_CLOSURE),
    EYE_CLOSE_RIGHT(RigChannelUnit.WEIGHT, RigSignal.BILATERAL_EYE_CLOSURE),
    EYE_OPEN_BOTH(RigChannelUnit.WEIGHT, RigSignal.BILATERAL_EYE_CLOSURE),
    EYE_OPEN_LEFT(RigChannelUnit.WEIGHT, RigSignal.BILATERAL_EYE_CLOSURE),
    EYE_OPEN_RIGHT(RigChannelUnit.WEIGHT, RigSignal.BILATERAL_EYE_CLOSURE),
    MOUTH_OPEN(RigChannelUnit.WEIGHT, RigSignal.SPEECH),
    LIP_SEAL(RigChannelUnit.WEIGHT, RigSignal.LIP_SEAL),
    SMILE_BOTH(RigChannelUnit.WEIGHT, RigSignal.SMILE),
    SMILE_LEFT(RigChannelUnit.WEIGHT, RigSignal.SMILE),
    SMILE_RIGHT(RigChannelUnit.WEIGHT, RigSignal.SMILE),

    /** Signed smile (+) / frown (-) deformation, e.g. Live2D `ParamMouthForm`. */
    MOUTH_FORM(RigChannelUnit.SIGNED_WEIGHT, RigSignal.SMILE),
    CHEEK_PUFF(RigChannelUnit.WEIGHT, RigSignal.CHEEK_PUFF),

    /** Signed horizontal gaze; positive is toward the performer's left (ARKit look-out-left). */
    GAZE_X(RigChannelUnit.SIGNED_WEIGHT, RigSignal.GAZE),

    /** Signed vertical gaze; positive is up. */
    GAZE_Y(RigChannelUnit.SIGNED_WEIGHT, RigSignal.GAZE),
    GAZE_LEFT(RigChannelUnit.WEIGHT, RigSignal.GAZE),
    GAZE_RIGHT(RigChannelUnit.WEIGHT, RigSignal.GAZE),
    GAZE_UP(RigChannelUnit.WEIGHT, RigSignal.GAZE),
    GAZE_DOWN(RigChannelUnit.WEIGHT, RigSignal.GAZE),
    HEAD_YAW(RigChannelUnit.DEGREES, RigSignal.HEAD_POSE),
    HEAD_PITCH(RigChannelUnit.DEGREES, RigSignal.HEAD_POSE),
    HEAD_ROLL(RigChannelUnit.DEGREES, RigSignal.HEAD_POSE),
    POSE_CORRECTIVE_YAW(RigChannelUnit.DEGREES, RigSignal.POSE_CORRECTIVE),
    POSE_CORRECTIVE_PITCH(RigChannelUnit.DEGREES, RigSignal.POSE_CORRECTIVE),
    POSE_CORRECTIVE_ROLL(RigChannelUnit.DEGREES, RigSignal.POSE_CORRECTIVE),

    /** Declared by the rig but not driven by the common mapping (emotion presets, blush, brows...). */
    OTHER(unit = null, signal = null),
}

/**
 * One channel a target rig declares.
 *
 * @property id renderer-facing identifier (Live2D parameter ID or VRM expression name)
 * @property role what the channel means; drives both capability analysis and the common mapping
 * @property unit value space of the channel
 * @property min lowest value the rig accepts
 * @property max highest value the rig accepts
 * @property rest value that leaves the rig at its rest pose
 * @property invertAxis whether the rig's positive direction is opposite to the semantic convention
 *   (only meaningful for [RigChannelUnit.SIGNED_WEIGHT] and [RigChannelUnit.DEGREES])
 * @property proceduralGroup VRM procedural group the channel belongs to, or `null`
 * @property overrides VRM override properties this channel applies while its weight is non-zero
 */
internal data class RigChannel(
    val id: String,
    val role: RigChannelRole,
    val unit: RigChannelUnit,
    val min: Float,
    val max: Float,
    val rest: Float,
    val invertAxis: Boolean = false,
    val proceduralGroup: VrmProceduralGroup? = null,
    val overrides: Map<VrmProceduralGroup, VrmOverrideMode> = emptyMap(),
) {
    /** Whether this channel suppresses or attenuates [group] while it is active. */
    fun overridesGroup(group: VrmProceduralGroup): Boolean =
        (overrides[group] ?: VrmOverrideMode.NONE) != VrmOverrideMode.NONE

    companion object {
        /** A [0, 1] weight channel resting at 0 (VRM expressions, most Live2D weights). */
        fun weight(
            id: String,
            role: RigChannelRole,
            proceduralGroup: VrmProceduralGroup? = null,
            overrides: Map<VrmProceduralGroup, VrmOverrideMode> = emptyMap(),
        ): RigChannel = RigChannel(
            id = id,
            role = role,
            unit = RigChannelUnit.WEIGHT,
            min = 0f,
            max = 1f,
            rest = 0f,
            proceduralGroup = proceduralGroup,
            overrides = overrides,
        )

        /** A symmetric degree channel resting at 0. */
        fun degrees(id: String, role: RigChannelRole, limit: Float, invertAxis: Boolean = false): RigChannel =
            RigChannel(
                id = id,
                role = role,
                unit = RigChannelUnit.DEGREES,
                min = -limit,
                max = limit,
                rest = 0f,
                invertAxis = invertAxis,
            )
    }
}
