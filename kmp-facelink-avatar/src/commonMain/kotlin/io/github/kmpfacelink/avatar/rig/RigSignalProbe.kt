package io.github.kmpfacelink.avatar.rig

import io.github.kmpfacelink.model.FaceTrackingData
import kotlin.math.abs

/** Behavioural outcome of probing one [RigSignal] through a mapper onto a rig. */
internal enum class ProbeOutcome {
    /** Every probe pair produced distinguishable values on the signal's rig channels. */
    PRESERVED,

    /** Some probe pairs were distinguishable, others were not (e.g. one head axis lost). */
    PARTIAL,

    /** The rig channels responded, but probe pairs that should differ produced identical values. */
    COLLAPSED,

    /** The rig declares channels for the signal, but the mapper never moved them. */
    NOT_DRIVEN,

    /** The rig declares no channel for the signal. */
    NO_RIG_CHANNEL,
}

/**
 * Result for one signal.
 *
 * @property respondingChannels declared channels of the signal's roles that moved under the probes
 * @property offRoleChannels declared channels of *other* roles that also moved: the mapper drives
 *   them from this signal (e.g. body follow from head pose, blush from cheek puff)
 */
internal data class SignalProbeResult(
    val signal: RigSignal,
    val outcome: ProbeOutcome,
    val respondingChannels: List<String>,
    val offRoleChannels: List<String>,
)

/** A mapper value outside the channel's declared range (or not finite). */
internal data class RangeViolation(
    val channelId: String,
    val value: Float,
    val min: Float,
    val max: Float,
)

/**
 * Conformance of one mapper against one rig profile.
 *
 * @property signals per-signal probe results, in [RigSignal] order
 * @property undeclaredOutputs ids the mapper emits that the rig does not declare (a renderer drops them)
 * @property undrivenChannels declared, semantically meaningful channels the mapper never emits
 * @property rangeViolations emitted values outside the declared channel ranges
 * @property trackingLossOutput what the mapper emits when tracking is lost
 */
internal data class RigConformanceReport(
    val profileName: String,
    val signals: Map<RigSignal, SignalProbeResult>,
    val undeclaredOutputs: Set<String>,
    val undrivenChannels: Set<String>,
    val rangeViolations: List<RangeViolation>,
    val trackingLossOutput: Map<String, Float>,
) {
    fun outcome(signal: RigSignal): ProbeOutcome? = signals[signal]?.outcome
}

/**
 * Probes any blend-shape mapper with fixed semantic input pairs and checks, channel by channel on a
 * declared rig, whether each [RigSignal] survives. Works on the existing Live2D/VRM mappers without
 * changing them, and on [RigRetargeter] via [retargeterMapping].
 */
internal object RigSignalProbe {

    /** Values closer than this are treated as identical. */
    const val PROBE_EPSILON: Float = 1e-3f

    /** Signals whose probe inputs vary another signal; that signal's channels are expected to move. */
    private val PROBE_SOURCE: Map<RigSignal, RigSignal> = mapOf(RigSignal.POSE_CORRECTIVE to RigSignal.HEAD_POSE)

    fun probe(profile: RigCapabilityProfile, mapper: (FaceTrackingData) -> Map<String, Float>): RigConformanceReport {
        val run = { input: SemanticFaceInput -> mapper(input.toFaceTrackingData()) }
        val neutral = run(SemanticFaceInput())
        val signals = linkedMapOf<RigSignal, SignalProbeResult>()
        for ((signal, pairs) in RigProbeInputs.PAIRS) {
            signals[signal] = probeSignal(profile, signal, pairs, neutral, run)
        }
        val outputs = (RigProbeInputs.all() + RigProbeInputs.EXTREMES).map(run)
        val emitted = outputs.flatMapTo(LinkedHashSet()) { it.keys }
        val declared = profile.channels.mapTo(LinkedHashSet()) { it.id }
        return RigConformanceReport(
            profileName = profile.name,
            signals = signals,
            undeclaredOutputs = emitted - declared,
            undrivenChannels = profile.channels
                .filter { it.role != RigChannelRole.OTHER && it.id !in emitted }
                .mapTo(LinkedHashSet()) { it.id },
            rangeViolations = rangeViolations(profile, outputs),
            trackingLossOutput = mapper(FaceTrackingData.notTracking()),
        )
    }

    /** Adapts the common [RigRetargeter] for [probe]: the faithful reference mapping. */
    fun retargeterMapping(profile: RigCapabilityProfile): (FaceTrackingData) -> Map<String, Float> {
        val retargeter = RigRetargeter(profile)
        return { data ->
            val result = retargeter.retarget(data.toSemanticInput())
            if (result.isTracking) result.values else emptyMap()
        }
    }

    /**
     * How far [mapper] departs from the faithful common mapping for [input], per channel the common
     * mapping drives from tracking evidence. A non-zero delta is presentation (artist gain,
     * exaggeration, blending), not a tracking error, and must not be read as measured evidence.
     */
    fun presentationDeltas(
        profile: RigCapabilityProfile,
        mapper: (FaceTrackingData) -> Map<String, Float>,
        input: SemanticFaceInput,
    ): Map<String, Float> {
        val faithful = RigRetargeter(profile).retarget(input)
        val actual = mapper(input.toFaceTrackingData())
        val deltas = LinkedHashMap<String, Float>()
        for ((id, value) in faithful.values) {
            val mapped = actual[id] ?: continue
            if (faithful.provenance[id] != ValueProvenance.REST) deltas[id] = mapped - value
        }
        return deltas
    }

    private fun probeSignal(
        profile: RigCapabilityProfile,
        signal: RigSignal,
        pairs: List<Pair<SemanticFaceInput, SemanticFaceInput>>,
        neutral: Map<String, Float>,
        run: (SemanticFaceInput) -> Map<String, Float>,
    ): SignalProbeResult {
        val roles = RigSignalDiagnostics.RELEVANT_ROLES.getValue(signal)
        val (relevant, others) = profile.channels.partition { it.role in roles }
        val outputs = pairs.map { (a, b) -> run(a) to run(b) }
        val probeOutputs = outputs.flatMap { listOf(it.first, it.second) }
        val responding = relevant.filter { channel -> probeOutputs.any { differs(channel, it, neutral) } }
        val sourceRoles = RigSignalDiagnostics.RELEVANT_ROLES.getValue(PROBE_SOURCE[signal] ?: signal)
        val offRole = others.filter { channel ->
            channel.role !in sourceRoles && outputs.any { (a, b) -> differs(channel, a, b) }
        }
        val distinguishable = outputs.count { (a, b) -> relevant.any { differs(it, a, b) } }
        val outcome = when {
            relevant.isEmpty() -> ProbeOutcome.NO_RIG_CHANNEL
            responding.isEmpty() -> ProbeOutcome.NOT_DRIVEN
            distinguishable == outputs.size -> ProbeOutcome.PRESERVED
            distinguishable > 0 -> ProbeOutcome.PARTIAL
            else -> ProbeOutcome.COLLAPSED
        }
        return SignalProbeResult(signal, outcome, responding.map { it.id }, offRole.map { it.id })
    }

    private fun rangeViolations(
        profile: RigCapabilityProfile,
        outputs: List<Map<String, Float>>,
    ): List<RangeViolation> {
        val violations = LinkedHashMap<String, RangeViolation>()
        for (output in outputs) {
            for (channel in profile.channels) {
                val value = output[channel.id] ?: continue
                val inRange = value.isFinite() && value >= channel.min && value <= channel.max
                if (!inRange && channel.id !in violations) {
                    violations[channel.id] = RangeViolation(channel.id, value, channel.min, channel.max)
                }
            }
        }
        return violations.values.toList()
    }

    private fun differs(channel: RigChannel, a: Map<String, Float>, b: Map<String, Float>): Boolean {
        val va = a[channel.id] ?: channel.rest
        val vb = b[channel.id] ?: channel.rest
        return abs(va - vb) > PROBE_EPSILON
    }
}
