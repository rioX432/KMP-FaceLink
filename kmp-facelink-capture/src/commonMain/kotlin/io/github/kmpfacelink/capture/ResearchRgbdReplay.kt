package io.github.kmpfacelink.capture

import io.github.kmpfacelink.model.BlendShape
import kotlin.math.abs

/**
 * The three things a research take can be replayed into. They are reported separately and never
 * pooled: [STORED_ARKIT_OBSERVATION] re-reads what ARKit emitted during capture (ARKit is not
 * re-executed), [NEW_RGB_INFERENCE] runs a caller-supplied RGB estimator on the stored pixels, and
 * [RGBD_CANDIDATE] runs a caller-supplied candidate on registered, clock-matched RGB-D pairs.
 */
internal enum class ResearchReplayStream { STORED_ARKIT_OBSERVATION, NEW_RGB_INFERENCE, RGBD_CANDIDATE }

internal enum class ResearchStreamStatus { RUN, NOT_RUN }

/** Why an RGB frame has no usable depth partner; depth is never interpolated to fill the gap. */
internal enum class ResearchPairExclusion {
    NO_DEPTH_WITHIN_TOLERANCE,
    REGISTRATION_UNREGISTERED,
    MIRROR_MISMATCH,
    ORIENTATION_MISMATCH,
}

/**
 * Explicit pairing tolerance. [fromMeasuredClocks] derives it from the take's own stored clocks:
 * half of the shorter median inter-frame period, so one depth frame cannot sit within tolerance of
 * two consecutive frames of the faster stream.
 */
internal data class ResearchAlignmentPolicy(val toleranceNs: Long, val derivation: String) {
    init {
        require(toleranceNs >= 0) { "alignment tolerance must be non-negative" }
        require(derivation.isNotBlank()) { "alignment tolerance must state how it was derived" }
    }

    companion object {
        const val MEASURED_HALF_PERIOD: String = "HALF_SHORTER_MEDIAN_MEASURED_PERIOD"

        /** Null when either stream has fewer than two frames: no period was measured, so none is assumed. */
        fun fromMeasuredClocks(take: ResearchRgbdTake): ResearchAlignmentPolicy? {
            val rgb = medianPeriodNs(take.rgbFrames.map { it.record.captureNs }) ?: return null
            val depth = medianPeriodNs(take.depthFrames.map { it.record.captureNs }) ?: return null
            return ResearchAlignmentPolicy(minOf(rgb, depth) / 2, MEASURED_HALF_PERIOD)
        }
    }
}

internal class ResearchAlignedFrame(
    val rgb: ResearchDecodedRgbFrame,
    val depth: ResearchDecodedDepthFrame?,
    val exclusion: ResearchPairExclusion?,
)

/** Pairs each RGB frame with at most one depth frame and each depth frame with at most one RGB frame. */
internal object ResearchRgbdAlignment {
    fun align(take: ResearchRgbdTake, policy: ResearchAlignmentPolicy): List<ResearchAlignedFrame> {
        val rgb = take.rgbFrames
        val depth = take.depthFrames
        val candidates = mutableListOf<Triple<Long, Int, Int>>()
        var start = 0
        rgb.forEachIndexed { rgbIndex, frame ->
            val capture = frame.record.captureNs
            while (start < depth.size && depth[start].record.captureNs < capture - policy.toleranceNs) start++
            var index = start
            while (index < depth.size && depth[index].record.captureNs <= capture + policy.toleranceNs) {
                candidates += Triple(abs(depth[index].record.captureNs - capture), rgbIndex, index)
                index++
            }
        }
        candidates.sortWith(compareBy<Triple<Long, Int, Int>>({ it.first }, { it.second }, { it.third }))
        val rgbToDepth = arrayOfNulls<Int>(rgb.size)
        val depthUsed = BooleanArray(depth.size)
        for ((_, rgbIndex, depthIndex) in candidates) {
            if (rgbToDepth[rgbIndex] == null && !depthUsed[depthIndex]) {
                rgbToDepth[rgbIndex] = depthIndex
                depthUsed[depthIndex] = true
            }
        }
        return rgb.mapIndexed { index, frame ->
            val partner = rgbToDepth[index]?.let { depth[it] }
            ResearchAlignedFrame(frame, partner, exclusion(frame, partner))
        }
    }

    private fun exclusion(rgb: ResearchDecodedRgbFrame, depth: ResearchDecodedDepthFrame?): ResearchPairExclusion? {
        val geometry = rgb.record.geometry
        return when {
            depth == null -> ResearchPairExclusion.NO_DEPTH_WITHIN_TOLERANCE
            depth.record.registration != ResearchDepthRegistration.REGISTERED_TO_RGB ->
                ResearchPairExclusion.REGISTRATION_UNREGISTERED
            depth.record.mirrored != geometry.mirrored -> ResearchPairExclusion.MIRROR_MISMATCH
            depth.record.orientation != geometry.orientation -> ResearchPairExclusion.ORIENTATION_MISMATCH
            else -> null
        }
    }
}

internal fun interface ResearchRgbInference {
    fun infer(frame: ResearchDecodedRgbFrame): Map<BlendShape, Float>?
}

internal fun interface ResearchRgbdCandidate {
    fun infer(frame: ResearchDecodedRgbFrame, depth: ResearchDecodedDepthFrame): Map<BlendShape, Float>?
}

internal data class ResearchStreamSummary(
    val status: ResearchStreamStatus,
    val framesOffered: Int,
    val framesWithOutput: Int,
    val framesWithoutOutput: Int,
)

/**
 * Aggregate, public-safe replay accounting. It carries counts and clock statistics only: no pixels,
 * depth values, coefficients or identities, so it may be logged. There is no accuracy field because
 * a research take has no independent ground truth.
 */
internal data class ResearchReplayReport(
    val toleranceNs: Long,
    val toleranceDerivation: String,
    val rgbMedianPeriodNs: Long?,
    val depthMedianPeriodNs: Long?,
    val rgbFrames: Int,
    val depthFrames: Int,
    val matchedPairs: Int,
    val rgbWithoutDepth: Int,
    val depthUnmatched: Int,
    val exclusions: Map<ResearchPairExclusion, Int>,
    val anchorAbsent: Int,
    val anchorUntracked: Int,
    val anchorTracked: Int,
    val medianSubmissionOverheadNs: Long?,
    val maxSubmissionOverheadNs: Long?,
    val lateEpochRejected: Int,
    val streams: Map<ResearchReplayStream, ResearchStreamSummary>,
)

/** Per-frame outputs for an in-process comparison harness; never logged or exported by this module. */
internal data class ResearchReplayFrame(
    val frameSeq: Long,
    val depthSeq: Long?,
    val exclusion: ResearchPairExclusion?,
    val anchorPresent: Boolean,
    val isTracked: Boolean?,
    val storedArkit: Map<BlendShape, Float>,
    val rgbInference: Map<BlendShape, Float>?,
    val rgbdCandidate: Map<BlendShape, Float>?,
)

internal class ResearchReplayResult(val report: ResearchReplayReport, val frames: List<ResearchReplayFrame>)

/** Replays one verified take. A stream whose producer is absent is reported NOT_RUN, never as empty success. */
internal class ResearchRgbdReplay(
    private val rgbInference: ResearchRgbInference? = null,
    private val rgbdCandidate: ResearchRgbdCandidate? = null,
) {
    fun replay(take: ResearchRgbdTake, policy: ResearchAlignmentPolicy): ResearchReplayResult {
        val aligned = ResearchRgbdAlignment.align(take, policy)
        val frames = aligned.map { pair ->
            val observation = pair.rgb.record.observation
            ResearchReplayFrame(
                frameSeq = pair.rgb.record.frameSeq,
                depthSeq = pair.depth?.record?.depthSeq,
                exclusion = pair.exclusion,
                anchorPresent = observation.anchorPresent,
                isTracked = observation.isTracked,
                storedArkit = observation.coefficients.mapNotNull { (name, value) ->
                    BlendShape.fromArKitName(name)?.let { it to value }
                }.toMap(),
                rgbInference = rgbInference?.infer(pair.rgb),
                rgbdCandidate = pair.depth?.takeIf { pair.exclusion == null }?.let {
                    rgbdCandidate?.infer(
                        pair.rgb,
                        it
                    )
                },
            )
        }
        return ResearchReplayResult(report(take, policy, frames), frames)
    }

    private fun report(
        take: ResearchRgbdTake,
        policy: ResearchAlignmentPolicy,
        frames: List<ResearchReplayFrame>,
    ): ResearchReplayReport {
        val overheads = take.rgbFrames.map { it.record.submissionNs - it.record.captureNs }.sorted()
        val matched = frames.count { it.exclusion == null }
        val pairedDepth = frames.count { it.depthSeq != null }
        val admission = take.manifest.admission
        return ResearchReplayReport(
            toleranceNs = policy.toleranceNs,
            toleranceDerivation = policy.derivation,
            rgbMedianPeriodNs = medianPeriodNs(take.rgbFrames.map { it.record.captureNs }),
            depthMedianPeriodNs = medianPeriodNs(take.depthFrames.map { it.record.captureNs }),
            rgbFrames = frames.size,
            depthFrames = take.depthFrames.size,
            matchedPairs = matched,
            rgbWithoutDepth = frames.count { it.depthSeq == null },
            depthUnmatched = take.depthFrames.size - pairedDepth,
            exclusions = frames.mapNotNull { it.exclusion }.groupingBy { it }.eachCount(),
            anchorAbsent = frames.count { !it.anchorPresent },
            anchorUntracked = frames.count { it.isTracked == false },
            anchorTracked = frames.count { it.isTracked == true },
            medianSubmissionOverheadNs = overheads.getOrNull(overheads.size / 2),
            maxSubmissionOverheadNs = overheads.lastOrNull(),
            lateEpochRejected = admission.lateEpochRgbRejected + admission.lateEpochDepthRejected,
            streams = mapOf(
                ResearchReplayStream.STORED_ARKIT_OBSERVATION to summary(true, frames) {
                    it.storedArkit.takeIf { map -> map.isNotEmpty() }
                },
                ResearchReplayStream.NEW_RGB_INFERENCE to summary(rgbInference != null, frames) { it.rgbInference },
                ResearchReplayStream.RGBD_CANDIDATE to
                    summary(rgbdCandidate != null, frames.filter { it.exclusion == null }) { it.rgbdCandidate },
            ),
        )
    }

    private fun summary(
        run: Boolean,
        offered: List<ResearchReplayFrame>,
        output: (ResearchReplayFrame) -> Map<BlendShape, Float>?,
    ): ResearchStreamSummary {
        if (!run) return ResearchStreamSummary(ResearchStreamStatus.NOT_RUN, offered.size, 0, 0)
        val withOutput = offered.count { output(it) != null }
        return ResearchStreamSummary(ResearchStreamStatus.RUN, offered.size, withOutput, offered.size - withOutput)
    }
}

/** Median of consecutive differences of an increasing clock, or null with fewer than two samples. */
internal fun medianPeriodNs(clock: List<Long>): Long? {
    if (clock.size < 2) return null
    val periods = clock.zipWithNext { previous, next -> next - previous }.sorted()
    return periods[periods.size / 2]
}
