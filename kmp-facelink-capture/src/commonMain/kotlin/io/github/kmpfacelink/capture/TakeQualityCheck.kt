package io.github.kmpfacelink.capture

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.sqrt

/** The per-result facts the post-take check needs; no coefficient, landmark or pixel. */
internal data class TakeFrameSample(
    val captureTimestampNs: Long,
    val phase: CapturePhase,
    val hasFace: Boolean,
    val yawSin: Float?,
    val pitchSin: Float?,
)

/**
 * Thresholds of the post-take check. Every value is provisional and needs owner confirmation; the
 * check exists so that each take of a calibration run is held to the same written bar.
 */
internal data class TakeQualityPolicy(
    val id: String,
    val minMeasuredFps: Double,
    val maxFrameGapMs: Double,
    val minFacePresentFraction: Double,
    val minFrontalFraction: Double,
    val maxAbsYawSin: Float,
    val maxAbsPitchSin: Float,
    val maxFaceLossMs: Double,
) {
    companion object {
        /** A front camera in LIVE_STREAM delivers about 30 results per second; 20 means throttling. */
        const val CALIBRATION_MIN_FPS: Double = 20.0

        /**
         * The draft evaluation protocol v2 treats an estimate whose source frame is older than
         * 200 ms (`stale_after_ms`) as unsupported, so a longer gap leaves a hole in what is scored.
         */
        const val CALIBRATION_MAX_FRAME_GAP_MS: Double = 200.0
        const val CALIBRATION_MIN_FACE_PRESENT_FRACTION: Double = 0.95
        const val CALIBRATION_MIN_FRONTAL_FRACTION: Double = 0.90

        /** The same ~25 degree bound as [HeadPose.isFrontal]'s default; looser than the start gate. */
        const val CALIBRATION_MAX_ABS_POSE_SIN: Float = 0.42f

        val CALIBRATION_V1: TakeQualityPolicy = TakeQualityPolicy(
            id = "threshold-calibration-take-quality/1",
            minMeasuredFps = CALIBRATION_MIN_FPS,
            maxFrameGapMs = CALIBRATION_MAX_FRAME_GAP_MS,
            minFacePresentFraction = CALIBRATION_MIN_FACE_PRESENT_FRACTION,
            minFrontalFraction = CALIBRATION_MIN_FRONTAL_FRACTION,
            maxAbsYawSin = CALIBRATION_MAX_ABS_POSE_SIN,
            maxAbsPitchSin = CALIBRATION_MAX_ABS_POSE_SIN,
            maxFaceLossMs = CALIBRATION_MAX_FRAME_GAP_MS,
        )
    }
}

@Serializable
internal enum class TakeQualityVerdict { ACCEPT, RETAKE }

/** Machine-readable retake reasons; [code] is the stable value written to the sidecar. */
internal enum class TakeQualityReason(val code: String) {
    NO_SCORED_FRAMES("no_scored_frames"),
    NON_INCREASING_TIMESTAMPS("non_increasing_timestamps"),
    LOW_FRAME_RATE("low_frame_rate"),
    FRAME_GAP_TOO_LONG("frame_gap_too_long"),
    SCORED_WINDOW_TRUNCATED("scored_window_truncated"),
    FACE_PRESENT_FRACTION_LOW("face_present_fraction_low"),

    /**
     * Face Landmarker gives no occlusion signal, so a hand over the face is not observable. Loss of
     * the face for longer than the policy allows is used as a proxy and is named as one.
     */
    FACE_LOST_OCCLUSION_PROXY("face_lost_occlusion_proxy"),
    FRONTAL_FRACTION_LOW("frontal_fraction_low"),
}

/**
 * What the post-take check measured inside the scored spans (every span after the pre-roll).
 *
 * Timing uses only the camera capture clock of the results, never the take's elapsed-time clock,
 * because the two are different clock domains. Null means "not computable from these records".
 */
@Serializable
internal data class TakeQualityReport(
    val policyId: String,
    val verdict: TakeQualityVerdict,
    val reasons: List<String>,
    val scoredRecords: Int,
    val measuredFps: Double?,
    val meanFrameIntervalMs: Double?,
    val frameIntervalSdMs: Double?,
    val longestFrameGapMs: Double?,
    val observedScoredDurationMs: Double?,
    val expectedScoredDurationMs: Long?,
    val facePresentFraction: Double?,
    val frontalFraction: Double?,
    val faceLossRuns: Int,
    val longestFaceLossMs: Double?,
)

/**
 * The outcome a platform session returns after discarding a take the check sent back.
 *
 * [TakeOutcome.error] carries the stable failure code, so the shared screen maps it to the
 * participant message and RETRY_TAKE exactly as it does any other retryable failure; [reason] lists
 * the machine-readable retake reasons without any coefficient, path or device identity.
 */
internal fun TakeQualityReport.retakeOutcome(scenario: CaptureScenario): TakeOutcome {
    require(verdict == TakeQualityVerdict.RETAKE) { "only a retake verdict discards a take" }
    val code = CaptureFailureCategory.QUALITY_RETAKE.code
    return TakeOutcome(
        scenario = scenario,
        recordCount = scoredRecords,
        softValidationPassed = false,
        reason = "$code:${reasons.joinToString(",")}",
        error = code,
    )
}

/** Scenarios whose instruction is to turn the head; frontality is not asked of them. */
private val HEAD_TURNING_SCENARIOS = setOf(
    CaptureScenario.HEAD_TURN,
    CaptureScenario.CHEEK_PUFF_YAW_LEFT,
    CaptureScenario.CHEEK_PUFF_YAW_RIGHT,
)

private const val NS_PER_MS = 1_000_000.0
private const val MS_PER_SECOND = 1_000.0

private class FrameTiming(
    val fps: Double,
    val meanIntervalMs: Double,
    val intervalSdMs: Double,
    val longestGapMs: Double,
    val observedDurationMs: Double,
)

private class FaceLoss(val runs: Int, val longestMs: Double?)

/** Evaluates one finished take's per-result records. Pure: same records, same report. */
internal fun evaluateTakeQuality(
    scenario: CaptureScenario,
    samples: List<TakeFrameSample>,
    policy: TakeQualityPolicy,
): TakeQualityReport {
    val scored = samples.filter { it.phase != CapturePhase.PRE_ROLL }
    val increasing = scored.zipWithNext().all { (a, b) -> b.captureTimestampNs > a.captureTimestampNs }
    val timing = if (scored.size >= 2 && increasing) frameTiming(scored) else null
    val faceFraction = if (scored.isEmpty()) null else scored.count { it.hasFace }.toDouble() / scored.size
    val loss = if (increasing) faceLoss(scored) else FaceLoss(countLossRuns(scored), null)
    val frontal = if (scenario in HEAD_TURNING_SCENARIOS) null else frontalFraction(scored, policy)
    val expected = expectedScoredDurationMs(scenario)
    val reasons = buildList {
        if (scored.size < 2) add(TakeQualityReason.NO_SCORED_FRAMES)
        if (!increasing) add(TakeQualityReason.NON_INCREASING_TIMESTAMPS)
        addAll(timingReasons(timing, expected, policy))
        addAll(faceReasons(faceFraction, loss, frontal, policy))
    }
    return TakeQualityReport(
        policyId = policy.id,
        verdict = if (reasons.isEmpty()) TakeQualityVerdict.ACCEPT else TakeQualityVerdict.RETAKE,
        reasons = reasons.map(TakeQualityReason::code),
        scoredRecords = scored.size,
        measuredFps = timing?.fps,
        meanFrameIntervalMs = timing?.meanIntervalMs,
        frameIntervalSdMs = timing?.intervalSdMs,
        longestFrameGapMs = timing?.longestGapMs,
        observedScoredDurationMs = timing?.observedDurationMs,
        expectedScoredDurationMs = expected,
        facePresentFraction = faceFraction,
        frontalFraction = frontal,
        faceLossRuns = loss.runs,
        longestFaceLossMs = loss.longestMs,
    )
}

/** Goal-driven takes may end early by design, so they have no expected length. */
private fun expectedScoredDurationMs(scenario: CaptureScenario): Long? =
    if (scenario.goalDriven) {
        null
    } else {
        TakeScript(scenario).spans.filter { it.phase != CapturePhase.PRE_ROLL }.sumOf { it.durationMs }
    }

private fun timingReasons(
    timing: FrameTiming?,
    expectedMs: Long?,
    policy: TakeQualityPolicy,
): List<TakeQualityReason> {
    timing ?: return emptyList()
    return buildList {
        if (timing.fps < policy.minMeasuredFps) add(TakeQualityReason.LOW_FRAME_RATE)
        if (timing.longestGapMs > policy.maxFrameGapMs) add(TakeQualityReason.FRAME_GAP_TOO_LONG)
        if (expectedMs != null && expectedMs - timing.observedDurationMs > policy.maxFrameGapMs) {
            add(TakeQualityReason.SCORED_WINDOW_TRUNCATED)
        }
    }
}

private fun faceReasons(
    faceFraction: Double?,
    loss: FaceLoss,
    frontal: Double?,
    policy: TakeQualityPolicy,
): List<TakeQualityReason> = buildList {
    if (faceFraction != null && faceFraction < policy.minFacePresentFraction) {
        add(TakeQualityReason.FACE_PRESENT_FRACTION_LOW)
    }
    if ((loss.longestMs ?: 0.0) > policy.maxFaceLossMs) add(TakeQualityReason.FACE_LOST_OCCLUSION_PROXY)
    if (frontal != null && frontal < policy.minFrontalFraction) add(TakeQualityReason.FRONTAL_FRACTION_LOW)
}

private fun frameTiming(scored: List<TakeFrameSample>): FrameTiming {
    val intervals = scored.zipWithNext { a, b -> (b.captureTimestampNs - a.captureTimestampNs) / NS_PER_MS }
    val duration = (scored.last().captureTimestampNs - scored.first().captureTimestampNs) / NS_PER_MS
    val mean = intervals.average()
    val variance = intervals.sumOf { (it - mean) * (it - mean) } / intervals.size
    return FrameTiming(
        fps = intervals.size / (duration / MS_PER_SECOND),
        meanIntervalMs = mean,
        intervalSdMs = sqrt(variance),
        longestGapMs = intervals.max(),
        observedDurationMs = duration,
    )
}

private fun countLossRuns(scored: List<TakeFrameSample>): Int =
    scored.indices.count { index -> !scored[index].hasFace && (index == 0 || scored[index - 1].hasFace) }

/**
 * Face-loss runs and the longest time without a face: from the last result with a face before a
 * run (or the run's first result at the window edge) to the first result with a face after it (or
 * the run's last result at the window edge).
 */
private fun faceLoss(scored: List<TakeFrameSample>): FaceLoss {
    var runs = 0
    var longest: Double? = null
    var index = 0
    while (index < scored.size) {
        if (scored[index].hasFace) {
            index++
            continue
        }
        val first = index
        while (index < scored.size && !scored[index].hasFace) index++
        val last = index - 1
        val startNs = if (first > 0) scored[first - 1].captureTimestampNs else scored[first].captureTimestampNs
        val endNs = if (index < scored.size) scored[index].captureTimestampNs else scored[last].captureTimestampNs
        val durationMs = (endNs - startNs) / NS_PER_MS
        runs++
        longest = maxOf(longest ?: durationMs, durationMs)
    }
    return FaceLoss(runs, longest)
}

/** Fraction of face-present results whose yaw and pitch are readable and within the policy. */
private fun frontalFraction(scored: List<TakeFrameSample>, policy: TakeQualityPolicy): Double? {
    val withFace = scored.filter { it.hasFace }
    if (withFace.isEmpty()) return null
    val frontal = withFace.count { sample ->
        val yaw = sample.yawSin
        val pitch = sample.pitchSin
        yaw != null && pitch != null && abs(yaw) <= policy.maxAbsYawSin && abs(pitch) <= policy.maxAbsPitchSin
    }
    return frontal.toDouble() / withFace.size
}

/**
 * Accumulates the post-take check's inputs during a take. Not thread-safe: the platform session
 * feeds it under the same lock it counts the take's results under.
 */
internal class TakeQualityCollector {
    private val samples = ArrayList<TakeFrameSample>()
    private val scoredLuma = ArrayList<Float>()

    fun onResult(captureTimestampNs: Long, phase: CapturePhase, hasFace: Boolean, transform: FloatArray?) {
        samples += TakeFrameSample(
            captureTimestampNs = captureTimestampNs,
            phase = phase,
            hasFace = hasFace,
            yawSin = if (hasFace) HeadPose.yawSin(transform) else null,
            pitchSin = if (hasFace) HeadPose.pitchSin(transform) else null,
        )
    }

    /** Frame brightness on the 0..255 scale, kept only for scored spans. */
    fun onFrameLuma(phase: CapturePhase, luma: Float) {
        if (phase != CapturePhase.PRE_ROLL) scoredLuma += luma
    }

    fun report(scenario: CaptureScenario, policy: TakeQualityPolicy): TakeQualityReport =
        evaluateTakeQuality(scenario, samples.toList(), policy)

    fun scoredLuma(): List<Float> = scoredLuma.toList()
}

/** The added checks' state on the frame a take started from, for the condition sidecar. */
internal fun startGateRecord(
    policy: CaptureFramingPolicy,
    state: CaptureUiState,
    laplacianVariance: Float?,
): StartGateRecord = StartGateRecord(
    framingPolicyId = policy.id,
    frontal = state.frontalGate,
    sharp = state.sharpnessGate,
    laplacianVariance = if (policy.requireSharpness) laplacianVariance else null,
    sharpnessObserved = policy.requireSharpness && laplacianVariance != null,
)
