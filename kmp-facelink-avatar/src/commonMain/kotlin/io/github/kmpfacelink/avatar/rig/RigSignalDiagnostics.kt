package io.github.kmpfacelink.avatar.rig

import kotlin.math.abs

/**
 * Per-frame diagnostics: which signals present in a [SemanticFaceInput] the rig could not carry
 * faithfully, and which declared VRM overrides will suppress what was driven.
 */
internal object RigSignalDiagnostics {

    /** A weight above this is treated as a present signal. */
    const val ACTIVE_EPSILON: Float = 0.05f

    /** A left/right difference above this is treated as an asymmetric signal. */
    const val ASYMMETRY_EPSILON: Float = 0.1f

    /** A head angle above this (degrees) is treated as a present rotation. */
    const val ANGLE_EPSILON_DEGREES: Float = 1f

    fun signalOf(role: RigChannelRole): RigSignal =
        checkNotNull(role.signal) { "role $role carries no semantic signal" }

    fun forInput(
        profile: RigCapabilityProfile,
        support: Map<RigSignal, SignalSupport>,
        input: SemanticFaceInput,
    ): List<RigDiagnostic> {
        val present = presentSignals(input)
        val diagnostics = mutableListOf<RigDiagnostic>()
        for (signal in present) {
            val level = support[signal]?.level ?: SignalSupportLevel.UNSUPPORTED
            // A rig without pose correctives loses no tracking information when the head turns.
            if (signal == RigSignal.POSE_CORRECTIVE && level == SignalSupportLevel.UNSUPPORTED) continue
            val kind = KIND_BY_LEVEL[level] ?: continue
            diagnostics += RigDiagnostic(signal, kind, channelsFor(profile, signal), detailFor(signal, level, support))
        }
        diagnostics += missingAxes(profile, input)
        return diagnostics
    }

    fun forOverrides(profile: RigCapabilityProfile, values: Map<String, Float>): List<RigDiagnostic> {
        val active = profile.channels.filter { channel -> isActive(channel, values) }
        val diagnostics = mutableListOf<RigDiagnostic>()
        for (source in active) {
            for ((group, mode) in source.overrides) {
                if (mode == VrmOverrideMode.NONE) continue
                val targets = active.filter { it.proceduralGroup == group && it.id != source.id }
                if (targets.isEmpty()) continue
                diagnostics += RigDiagnostic(
                    signal = SIGNAL_BY_GROUP.getValue(group),
                    kind = RigDiagnosticKind.OVERRIDDEN_BY_RIG,
                    channelIds = listOf(source.id) + targets.map { it.id },
                    detail = "${source.id} applies ${group.overrideProperty}=${mode.name.lowercase()} " +
                        "to ${targets.joinToString(",") { it.id }}",
                )
            }
        }
        return diagnostics
    }

    private fun presentSignals(input: SemanticFaceInput): Set<RigSignal> {
        val present = LinkedHashSet<RigSignal>()
        val eyesAsymmetric = abs(input.eyeClosureLeft - input.eyeClosureRight) > ASYMMETRY_EPSILON
        val smileAsymmetric = abs(input.smileLeft - input.smileRight) > ASYMMETRY_EPSILON
        val speaking = input.jawOpen > ACTIVE_EPSILON
        val smiling = maxOf(input.smileLeft, input.smileRight) > ACTIVE_EPSILON
        if (maxOf(input.eyeClosureLeft, input.eyeClosureRight) > ACTIVE_EPSILON) {
            present += if (eyesAsymmetric) RigSignal.UNILATERAL_EYE_CLOSURE else RigSignal.BILATERAL_EYE_CLOSURE
        }
        if (speaking) present += RigSignal.SPEECH
        if (input.lipSeal > ACTIVE_EPSILON) present += RigSignal.LIP_SEAL
        if (smiling) present += RigSignal.SMILE
        if (smileAsymmetric) present += RigSignal.ASYMMETRIC_SMILE
        if (speaking && smiling) present += RigSignal.SPEECH_WITH_SMILE
        if (input.cheekPuff > ACTIVE_EPSILON) present += RigSignal.CHEEK_PUFF
        if (headRotated(input)) present += RigSignal.POSE_CORRECTIVE
        return present
    }

    /** Gaze and head pose are reported per missing axis by [missingAxes]. */
    private fun missingAxes(profile: RigCapabilityProfile, input: SemanticFaceInput): List<RigDiagnostic> {
        val diagnostics = mutableListOf<RigDiagnostic>()
        val horizontal = profile.has(RigChannelRole.GAZE_X) ||
            (profile.has(RigChannelRole.GAZE_LEFT) && profile.has(RigChannelRole.GAZE_RIGHT))
        val vertical = profile.has(RigChannelRole.GAZE_Y) ||
            (profile.has(RigChannelRole.GAZE_UP) && profile.has(RigChannelRole.GAZE_DOWN))
        if (abs(input.gazeHorizontal) > ACTIVE_EPSILON && !horizontal) {
            diagnostics += unsupportedAxis(RigSignal.GAZE, "horizontal")
        }
        if (abs(input.gazeVertical) > ACTIVE_EPSILON && !vertical) {
            diagnostics += unsupportedAxis(RigSignal.GAZE, "vertical")
        }
        val axes = listOf(
            Triple(RigChannelRole.HEAD_YAW, input.headYaw, "yaw"),
            Triple(RigChannelRole.HEAD_PITCH, input.headPitch, "pitch"),
            Triple(RigChannelRole.HEAD_ROLL, input.headRoll, "roll"),
        )
        for ((role, angle, axis) in axes) {
            if (abs(angle) > ANGLE_EPSILON_DEGREES && !profile.has(role)) {
                diagnostics += unsupportedAxis(RigSignal.HEAD_POSE, axis)
            }
        }
        return diagnostics
    }

    private fun unsupportedAxis(signal: RigSignal, axis: String) =
        RigDiagnostic(signal, RigDiagnosticKind.UNSUPPORTED, emptyList(), "no $axis channel; $axis motion dropped")

    private fun headRotated(input: SemanticFaceInput): Boolean =
        maxOf(abs(input.headYaw), abs(input.headPitch), abs(input.headRoll)) > ANGLE_EPSILON_DEGREES

    private fun channelsFor(profile: RigCapabilityProfile, signal: RigSignal): List<String> {
        val roles = RELEVANT_ROLES[signal] ?: return emptyList()
        return profile.channels.filter { it.role in roles }.map { it.id }
    }

    private fun detailFor(
        signal: RigSignal,
        level: SignalSupportLevel,
        support: Map<RigSignal, SignalSupport>,
    ): String {
        val reason = support[signal]?.detail ?: "no support information"
        return "${signal.name.lowercase()} is ${level.name.lowercase()} on this rig: $reason"
    }

    private fun isActive(channel: RigChannel, values: Map<String, Float>): Boolean {
        val value = values[channel.id] ?: return false
        return abs(value - channel.rest) > ACTIVE_EPSILON
    }

    /**
     * The diagnostic each support level produces when its signal is present. FULL and PARTIAL
     * produce none here (missing gaze/head axes are reported by [missingAxes]); ATTENUATED_BY_RIG
     * is reported by [forOverrides] once the overriding channel is actually active.
     */
    private val KIND_BY_LEVEL: Map<SignalSupportLevel, RigDiagnosticKind> = mapOf(
        SignalSupportLevel.COLLAPSED to RigDiagnosticKind.COLLAPSED,
        SignalSupportLevel.APPROXIMATED to RigDiagnosticKind.APPROXIMATED,
        SignalSupportLevel.UNSUPPORTED to RigDiagnosticKind.UNSUPPORTED,
        SignalSupportLevel.PRESENTATION_ONLY to RigDiagnosticKind.PRESENTATION_NOT_DRIVEN,
    )

    private val SIGNAL_BY_GROUP: Map<VrmProceduralGroup, RigSignal> = mapOf(
        VrmProceduralGroup.MOUTH to RigSignal.SPEECH,
        VrmProceduralGroup.BLINK to RigSignal.BILATERAL_EYE_CLOSURE,
        VrmProceduralGroup.LOOK_AT to RigSignal.GAZE,
    )

    /** Channel roles that carry each signal; used by diagnostics and by [RigSignalProbe]. */
    val RELEVANT_ROLES: Map<RigSignal, Set<RigChannelRole>> = run {
        val smiles = RigSignalSupportAnalyzer.SMILE_ROLES
        val mouth = setOf(RigChannelRole.MOUTH_OPEN, RigChannelRole.LIP_SEAL)
        fun rolesOf(signal: RigSignal) = RigChannelRole.entries.filter { it.signal == signal }.toSet()
        mapOf(
            RigSignal.BILATERAL_EYE_CLOSURE to rolesOf(RigSignal.BILATERAL_EYE_CLOSURE),
            RigSignal.UNILATERAL_EYE_CLOSURE to rolesOf(RigSignal.BILATERAL_EYE_CLOSURE),
            RigSignal.SPEECH to setOf(RigChannelRole.MOUTH_OPEN),
            RigSignal.LIP_SEAL to mouth,
            RigSignal.SMILE to smiles,
            RigSignal.ASYMMETRIC_SMILE to smiles,
            RigSignal.SPEECH_WITH_SMILE to smiles + mouth,
            RigSignal.CHEEK_PUFF to setOf(RigChannelRole.CHEEK_PUFF),
            RigSignal.GAZE to rolesOf(RigSignal.GAZE),
            RigSignal.HEAD_POSE to rolesOf(RigSignal.HEAD_POSE),
            RigSignal.POSE_CORRECTIVE to rolesOf(RigSignal.POSE_CORRECTIVE),
        )
    }
}
