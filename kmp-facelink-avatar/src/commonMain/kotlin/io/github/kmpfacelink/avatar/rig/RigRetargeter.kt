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
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_BOTH
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_LEFT
import io.github.kmpfacelink.avatar.rig.RigChannelRole.SMILE_RIGHT
import kotlin.math.abs

/** Where a retargeted channel value came from. */
internal enum class ValueProvenance {
    /** One semantic quantity, linearly mapped onto the channel range. Tracking-faithful. */
    MEASURED,

    /** Combined from several semantic quantities because the rig lacks a dedicated channel. */
    DERIVED,

    /** Held at the declared rest value: not driven by tracking evidence. */
    REST,
}

/** What happened to a semantic signal on the way to the rig. */
internal enum class RigDiagnosticKind {
    /** Left/right information was averaged into a shared channel. */
    COLLAPSED,

    /** A neighbouring channel approximates the visible result of the signal. */
    APPROXIMATED,

    /** The signal was present in the input but the rig has no channel for it; it was dropped. */
    UNSUPPORTED,

    /** The value exceeded the channel's declared range and was clamped. */
    CLAMPED,

    /** A declared VRM override will suppress or attenuate this signal in the renderer. */
    OVERRIDDEN_BY_RIG,

    /** The rig declares presentation channels for this signal; tracking does not drive them. */
    PRESENTATION_NOT_DRIVEN,

    /** The input value was not finite; the channel was held at rest. */
    INVALID_INPUT,
}

/** One explicit report about a signal that could not be carried faithfully. */
internal data class RigDiagnostic(
    val signal: RigSignal,
    val kind: RigDiagnosticKind,
    val channelIds: List<String>,
    val detail: String,
)

/**
 * Output of [RigRetargeter.retarget].
 *
 * @property values channel id to value, one entry per declared channel, in declaration order
 * @property provenance channel id to the origin of its value
 * @property diagnostics every signal that was collapsed, approximated, dropped, clamped or overridden
 * @property isTracking whether the input was tracked; when `false` every channel is at rest
 */
internal data class RigRetargetResult(
    val values: Map<String, Float>,
    val provenance: Map<String, ValueProvenance>,
    val diagnostics: List<RigDiagnostic>,
    val isTracking: Boolean,
) {
    /** Diagnostics about [signal]. */
    fun diagnosticsFor(signal: RigSignal): List<RigDiagnostic> = diagnostics.filter { it.signal == signal }
}

/**
 * The common, rig-capability-driven mapping: maps one [SemanticFaceInput] onto any valid
 * [RigCapabilityProfile] without artist gain, idle motion or exaggeration.
 *
 * Every declared channel gets a value. Channels with a dedicated semantic meaning are driven
 * linearly from the input ([ValueProvenance.MEASURED]); shared channels used in place of missing
 * dedicated ones are [ValueProvenance.DERIVED] and reported; everything else stays at rest. A signal
 * the rig cannot carry is reported as a [RigDiagnostic] instead of being silently dropped or averaged.
 *
 * This does not replace the existing Live2D/VRM mappers; it is the faithful reference they can be
 * compared against.
 */
internal class RigRetargeter(private val profile: RigCapabilityProfile) {

    private val support: Map<RigSignal, SignalSupport>
    private val perEye: Boolean
    private val perSideSmile: Boolean

    init {
        val issues = profile.validate()
        require(issues.isEmpty()) { "Invalid rig profile '${profile.name}': ${issues.joinToString { it.detail }}" }
        support = profile.signalSupport()
        perEye = RigSignalSupportAnalyzer.hasPerEyeChannels(profile)
        perSideSmile = RigSignalSupportAnalyzer.hasPerSideSmile(profile)
    }

    fun retarget(input: SemanticFaceInput): RigRetargetResult {
        if (!input.isTracking) return restResult()
        val values = LinkedHashMap<String, Float>(profile.channels.size)
        val provenance = LinkedHashMap<String, ValueProvenance>(profile.channels.size)
        val diagnostics = mutableListOf<RigDiagnostic>()
        for (channel in profile.channels) {
            val (semantic, origin) = semanticValue(channel.role, input)
            if (semantic == null) {
                values[channel.id] = channel.rest
                provenance[channel.id] = ValueProvenance.REST
            } else if (!semantic.isFinite()) {
                values[channel.id] = channel.rest
                provenance[channel.id] = ValueProvenance.REST
                diagnostics += RigDiagnostic(
                    signalOf(channel.role),
                    RigDiagnosticKind.INVALID_INPUT,
                    listOf(channel.id),
                    "non-finite input $semantic",
                )
            } else {
                values[channel.id] = denormalize(channel, semantic, diagnostics)
                provenance[channel.id] = origin
            }
        }
        diagnostics += RigSignalDiagnostics.forInput(profile, support, input)
        diagnostics += RigSignalDiagnostics.forOverrides(profile, values)
        return RigRetargetResult(values, provenance, diagnostics, isTracking = true)
    }

    private fun restResult(): RigRetargetResult = RigRetargetResult(
        values = profile.channels.associateTo(LinkedHashMap()) { it.id to it.rest },
        provenance = profile.channels.associateTo(LinkedHashMap()) { it.id to ValueProvenance.REST },
        diagnostics = emptyList(),
        isTracking = false,
    )

    /** The semantic value for [role] and its provenance, or `null` value when the channel stays at rest. */
    private fun semanticValue(role: RigChannelRole, input: SemanticFaceInput): Pair<Float?, ValueProvenance> {
        MEASURED_ROLES[role]?.let { return it(input) to ValueProvenance.MEASURED }
        return when (role) {
            EYE_CLOSE_BOTH -> sharedEye(input, closed = true)
            EYE_OPEN_BOTH -> sharedEye(input, closed = false)
            SMILE_BOTH, MOUTH_FORM -> sharedSmile(input)
            MOUTH_OPEN -> mouthOpen(input)
            else -> null to ValueProvenance.REST
        }
    }

    private fun sharedEye(input: SemanticFaceInput, closed: Boolean): Pair<Float?, ValueProvenance> {
        // With per-eye channels the shared channel stays at rest, so the eyelid is not closed twice.
        if (perEye) return null to ValueProvenance.REST
        val closure = input.eyeClosureMean
        val value = if (closed) closure else 1f - closure
        return value to provenanceFor(isAsymmetric(input.eyeClosureLeft, input.eyeClosureRight))
    }

    private fun sharedSmile(input: SemanticFaceInput): Pair<Float?, ValueProvenance> {
        if (perSideSmile) return null to ValueProvenance.REST
        return input.smileMean to provenanceFor(isAsymmetric(input.smileLeft, input.smileRight))
    }

    private fun mouthOpen(input: SemanticFaceInput): Pair<Float?, ValueProvenance> {
        if (profile.has(LIP_SEAL)) return input.jawOpen to ValueProvenance.MEASURED
        // No lip-seal channel: the visible aperture is what the jaw opens minus what the lips seal.
        val aperture = (input.jawOpen - input.lipSeal).coerceAtLeast(0f)
        return aperture to provenanceFor(input.lipSeal > RigSignalDiagnostics.ACTIVE_EPSILON)
    }

    private fun denormalize(channel: RigChannel, semantic: Float, diagnostics: MutableList<RigDiagnostic>): Float {
        val signed = if (channel.invertAxis) -semantic else semantic
        return when (channel.unit) {
            RigChannelUnit.WEIGHT -> channel.min + signed.coerceIn(0f, 1f) * (channel.max - channel.min)
            RigChannelUnit.SIGNED_WEIGHT -> {
                val s = signed.coerceIn(-1f, 1f)
                val span = if (s >= 0f) channel.max - channel.rest else channel.rest - channel.min
                channel.rest + s * span
            }
            RigChannelUnit.DEGREES -> {
                val clamped = signed.coerceIn(channel.min, channel.max)
                if (clamped != signed) {
                    diagnostics += RigDiagnostic(
                        signalOf(channel.role),
                        RigDiagnosticKind.CLAMPED,
                        listOf(channel.id),
                        "$signed degrees exceeds [${channel.min}, ${channel.max}]",
                    )
                }
                clamped
            }
        }
    }

    private fun provenanceFor(derived: Boolean): ValueProvenance =
        if (derived) ValueProvenance.DERIVED else ValueProvenance.MEASURED

    private fun isAsymmetric(left: Float, right: Float): Boolean =
        abs(left - right) > RigSignalDiagnostics.ASYMMETRY_EPSILON

    private companion object {
        val MEASURED_ROLES: Map<RigChannelRole, (SemanticFaceInput) -> Float> = mapOf(
            EYE_CLOSE_LEFT to { it.eyeClosureLeft },
            EYE_CLOSE_RIGHT to { it.eyeClosureRight },
            EYE_OPEN_LEFT to { 1f - it.eyeClosureLeft },
            EYE_OPEN_RIGHT to { 1f - it.eyeClosureRight },
            LIP_SEAL to { it.lipSeal },
            SMILE_LEFT to { it.smileLeft },
            SMILE_RIGHT to { it.smileRight },
            CHEEK_PUFF to { it.cheekPuff },
            GAZE_X to { it.gazeHorizontal },
            GAZE_Y to { it.gazeVertical },
            GAZE_LEFT to { it.gazeHorizontal.coerceAtLeast(0f) },
            GAZE_RIGHT to { (-it.gazeHorizontal).coerceAtLeast(0f) },
            GAZE_UP to { it.gazeVertical.coerceAtLeast(0f) },
            GAZE_DOWN to { (-it.gazeVertical).coerceAtLeast(0f) },
            HEAD_YAW to { it.headYaw },
            HEAD_PITCH to { it.headPitch },
            HEAD_ROLL to { it.headRoll },
        )

        fun signalOf(role: RigChannelRole): RigSignal = RigSignalDiagnostics.signalOf(role)
    }
}
