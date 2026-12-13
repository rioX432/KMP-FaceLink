package io.github.kmpfacelink.avatar.rig

/**
 * A consumer-declared description of what a target rig can express.
 *
 * The SDK never discovers rig capabilities by itself: a host builds this from its renderer or model
 * metadata (Live2D parameter list, VRM expression table). The profile describes the *target* rig;
 * it says nothing about what the tracker measured. Missing channels are reported, never invented.
 *
 * @property name human-readable rig name used in diagnostics
 * @property family target rig family
 * @property channels declared channels, in declaration order
 */
internal data class RigCapabilityProfile(
    val name: String,
    val family: RigFamily,
    val channels: List<RigChannel>,
) {
    /** Every validation problem with this profile; empty when the profile is usable. */
    fun validate(): List<RigProfileIssue> = RigProfileValidator.validate(this)

    /** How completely this rig can carry each [RigSignal]. */
    fun signalSupport(): Map<RigSignal, SignalSupport> = RigSignalSupportAnalyzer.analyze(this)

    /** The first declared channel with [role], or `null`. */
    fun channel(role: RigChannelRole): RigChannel? = channels.firstOrNull { it.role == role }

    /** Whether at least one channel declares [role]. */
    fun has(role: RigChannelRole): Boolean = channels.any { it.role == role }

    /** Whether at least one channel declares any of [roles]. */
    fun hasAny(vararg roles: RigChannelRole): Boolean = roles.any { has(it) }
}

/** Why a [RigCapabilityProfile] cannot be used as declared. */
internal enum class RigProfileIssueKind {
    BLANK_NAME,
    EMPTY_PROFILE,
    BLANK_ID,
    DUPLICATE_ID,
    DUPLICATE_ROLE,
    INVALID_RANGE,
    REST_OUT_OF_RANGE,
    UNIT_MISMATCH,
    INVALID_AXIS_INVERSION,
    VRM_EXPRESSION_RANGE,
    OVERRIDE_NOT_SUPPORTED,
    SELF_OVERRIDE,
}

/** One validation problem, optionally tied to a channel. */
internal data class RigProfileIssue(
    val kind: RigProfileIssueKind,
    val channelId: String?,
    val detail: String,
)

internal object RigProfileValidator {

    fun validate(profile: RigCapabilityProfile): List<RigProfileIssue> {
        val issues = mutableListOf<RigProfileIssue>()
        if (profile.name.isBlank()) {
            issues += RigProfileIssue(RigProfileIssueKind.BLANK_NAME, null, "profile name is blank")
        }
        if (profile.channels.isEmpty()) {
            issues += RigProfileIssue(RigProfileIssueKind.EMPTY_PROFILE, null, "profile declares no channels")
        }
        issues += duplicateIssues(profile)
        profile.channels.forEach { channel ->
            issues += rangeIssues(channel)
            issues += unitIssues(channel, profile.family)
            issues += overrideIssues(channel, profile.family)
        }
        return issues
    }

    private fun duplicateIssues(profile: RigCapabilityProfile): List<RigProfileIssue> {
        val issues = mutableListOf<RigProfileIssue>()
        profile.channels.groupBy { it.id }.filter { it.value.size > 1 }.keys.forEach { id ->
            issues += RigProfileIssue(RigProfileIssueKind.DUPLICATE_ID, id, "channel id declared more than once")
        }
        profile.channels.filter { it.role != RigChannelRole.OTHER }
            .groupBy { it.role }
            .filter { it.value.size > 1 }
            .forEach { (role, channels) ->
                issues += RigProfileIssue(
                    RigProfileIssueKind.DUPLICATE_ROLE,
                    channels.joinToString(",") { it.id },
                    "role $role is declared by more than one channel; the mapping would be ambiguous",
                )
            }
        return issues
    }

    private fun rangeIssues(channel: RigChannel): List<RigProfileIssue> {
        val issues = mutableListOf<RigProfileIssue>()
        if (channel.id.isBlank()) {
            issues += RigProfileIssue(RigProfileIssueKind.BLANK_ID, channel.id, "channel id is blank")
        }
        val finite = channel.min.isFinite() && channel.max.isFinite() && channel.rest.isFinite()
        if (!finite || channel.min >= channel.max) {
            issues += RigProfileIssue(
                RigProfileIssueKind.INVALID_RANGE,
                channel.id,
                "range [${channel.min}, ${channel.max}] with rest ${channel.rest} is not a finite increasing range",
            )
        } else if (channel.rest !in channel.min..channel.max) {
            issues += RigProfileIssue(
                RigProfileIssueKind.REST_OUT_OF_RANGE,
                channel.id,
                "rest ${channel.rest} is outside [${channel.min}, ${channel.max}]",
            )
        }
        return issues
    }

    private fun unitIssues(channel: RigChannel, family: RigFamily): List<RigProfileIssue> {
        val issues = mutableListOf<RigProfileIssue>()
        val required = channel.role.unit
        if (required != null && required != channel.unit) {
            issues += RigProfileIssue(
                RigProfileIssueKind.UNIT_MISMATCH,
                channel.id,
                "role ${channel.role} requires unit $required but channel declares ${channel.unit}",
            )
        }
        if (channel.invertAxis && channel.unit == RigChannelUnit.WEIGHT) {
            issues += RigProfileIssue(
                RigProfileIssueKind.INVALID_AXIS_INVERSION,
                channel.id,
                "an unsigned weight has no axis to invert",
            )
        }
        // VRM 1.0 expression weights live in [0, 1] (VRMC_vrm 1.0 "Expression control"). The VRM 0.x
        // specification text states no proxy value range; [0, 1] there follows the existing
        // VrmParameterMapper clamp. Degree channels are host-driven bone transforms, kept distinct
        // from expression identifiers.
        val isExpression = channel.unit != RigChannelUnit.DEGREES
        if (family.isVrm && isExpression && !channel.isUnitWeight()) {
            issues += RigProfileIssue(
                RigProfileIssueKind.VRM_EXPRESSION_RANGE,
                channel.id,
                "VRM expression channels must be unsigned weights in [0, 1] resting at 0",
            )
        }
        return issues
    }

    private fun overrideIssues(channel: RigChannel, family: RigFamily): List<RigProfileIssue> {
        val issues = mutableListOf<RigProfileIssue>()
        val declaresVrmSemantics = channel.proceduralGroup != null ||
            channel.overrides.values.any { it != VrmOverrideMode.NONE }
        if (!family.supportsOverrides && declaresVrmSemantics) {
            issues += RigProfileIssue(
                RigProfileIssueKind.OVERRIDE_NOT_SUPPORTED,
                channel.id,
                "procedural groups and overrides are VRM 1.0 expression semantics; $family has none",
            )
        }
        val group = channel.proceduralGroup
        if (group != null && channel.overridesGroup(group)) {
            // VRMC_vrm 1.0: "settings for the same kind are treated as invalid".
            issues += RigProfileIssue(
                RigProfileIssueKind.SELF_OVERRIDE,
                channel.id,
                "a $group expression cannot override its own procedural group",
            )
        }
        return issues
    }

    private fun RigChannel.isUnitWeight(): Boolean =
        unit == RigChannelUnit.WEIGHT && min == 0f && max == 1f && rest == 0f
}
