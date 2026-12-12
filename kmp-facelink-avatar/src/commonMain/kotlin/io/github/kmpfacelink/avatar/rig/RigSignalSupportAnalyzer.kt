package io.github.kmpfacelink.avatar.rig

import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_CLOSE_BOTH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_CLOSE_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_CLOSE_RIGHT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_OPEN_BOTH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_OPEN_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.EYE_OPEN_RIGHT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.LIP_SEAL
import io.github.kmpfacelink.avatar.rig.RigChannelRole.MOUTH_FORM
import io.github.kmpfacelink.avatar.rig.RigChannelRole.MOUTH_OPEN
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_BOTH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_RIGHT
import io.github.kmpfacelink.avatar.rig.SignalSupport.Companion.full
import io.github.kmpfacelink.avatar.rig.SignalSupport.Companion.unsupported

/**
 * Static capability analysis of a [RigCapabilityProfile]: which semantic signals the declared
 * channels can carry, and how. This looks only at declarations, not at any mapper's behaviour.
 */
internal object RigSignalSupportAnalyzer {

    internal val SMILE_ROLES: Set<RigChannelRole> = setOf(SMILE_BOTH, SMILE_LEFT, SMILE_RIGHT, MOUTH_FORM)

    fun analyze(profile: RigCapabilityProfile): Map<RigSignal, SignalSupport> = linkedMapOf(
        RigSignal.BILATERAL_EYE_CLOSURE to bilateralEye(profile),
        RigSignal.UNILATERAL_EYE_CLOSURE to unilateralEye(profile),
        RigSignal.SPEECH to speech(profile),
        RigSignal.LIP_SEAL to lipSeal(profile),
        RigSignal.SMILE to smile(profile),
        RigSignal.ASYMMETRIC_SMILE to asymmetricSmile(profile),
        RigSignal.SPEECH_WITH_SMILE to speechWithSmile(profile),
        RigSignal.CHEEK_PUFF to RigPoseSupportAnalyzer.cheekPuff(profile),
        RigSignal.GAZE to RigPoseSupportAnalyzer.gaze(profile),
        RigSignal.HEAD_POSE to RigPoseSupportAnalyzer.headPose(profile),
        RigSignal.POSE_CORRECTIVE to RigPoseSupportAnalyzer.poseCorrective(profile),
    )

    /** Whether the rig has an independent eye channel for each side. */
    fun hasPerEyeChannels(profile: RigCapabilityProfile): Boolean =
        profile.hasAny(EYE_CLOSE_LEFT, EYE_OPEN_LEFT) && profile.hasAny(EYE_CLOSE_RIGHT, EYE_OPEN_RIGHT)

    /** Whether the rig has an independent smile channel for each side. */
    fun hasPerSideSmile(profile: RigCapabilityProfile): Boolean =
        profile.has(SMILE_LEFT) && profile.has(SMILE_RIGHT)

    private fun bilateralEye(profile: RigCapabilityProfile): SignalSupport = when {
        hasPerEyeChannels(profile) -> full("per-eye channels")
        profile.hasAny(EYE_CLOSE_BOTH, EYE_OPEN_BOTH) -> full("shared eye channel")
        else -> unsupported("no eye channel declared")
    }

    private fun unilateralEye(profile: RigCapabilityProfile): SignalSupport = when {
        hasPerEyeChannels(profile) -> full("per-eye channels")
        profile.hasAny(EYE_CLOSE_BOTH, EYE_OPEN_BOTH) ->
            SignalSupport(SignalSupportLevel.COLLAPSED, "only a shared eye channel; a wink is averaged across eyes")
        else -> unsupported("no eye channel declared")
    }

    private fun speech(profile: RigCapabilityProfile): SignalSupport =
        if (profile.has(MOUTH_OPEN)) full("mouth-open channel") else unsupported("no mouth-open channel declared")

    private fun smile(profile: RigCapabilityProfile): SignalSupport =
        if (SMILE_ROLES.any { profile.has(it) }) full("smile channel") else unsupported("no smile channel declared")

    private fun lipSeal(profile: RigCapabilityProfile): SignalSupport = when {
        profile.has(LIP_SEAL) -> full("dedicated lip-seal channel")
        profile.has(MOUTH_OPEN) ->
            SignalSupport(SignalSupportLevel.APPROXIMATED, "no lip-seal channel; reduced mouth opening stands in")
        else -> unsupported("no mouth channel declared")
    }

    private fun asymmetricSmile(profile: RigCapabilityProfile): SignalSupport = when {
        hasPerSideSmile(profile) -> full("per-side smile channels")
        SMILE_ROLES.any { profile.has(it) } ->
            SignalSupport(SignalSupportLevel.COLLAPSED, "only a shared smile channel; corners are averaged")
        else -> unsupported("no smile channel declared")
    }

    private fun speechWithSmile(profile: RigCapabilityProfile): SignalSupport {
        val mouth = profile.channel(MOUTH_OPEN)
        val smiles = profile.channels.filter { it.role in SMILE_ROLES }
        if (mouth == null || smiles.isEmpty()) {
            return unsupported("needs both a mouth-open and a smile channel")
        }
        val blocking = smiles.filter { it.overridesGroup(VrmProceduralGroup.MOUTH) }
        return if (mouth.proceduralGroup == VrmProceduralGroup.MOUTH && blocking.isNotEmpty()) {
            SignalSupport(
                SignalSupportLevel.ATTENUATED_BY_RIG,
                "${blocking.joinToString(",") { it.id }} overrides the mouth group that ${mouth.id} belongs to",
            )
        } else {
            full("independent mouth-open and smile channels")
        }
    }
}
