package io.github.kmpfacelink.research.temporal

import io.github.kmpfacelink.model.BlendShape
import java.util.Locale
import kotlin.math.abs

/**
 * Synthetic comparison of the live face smoothers (#1004). Synthetic, not human qualification.
 *
 * Every candidate runs causally, frame by frame, over the same deterministic scenarios from
 * [SyntheticTemporalSignals]; [SmoothingMetrics] scores each output against its known truth. The
 * candidates are compared three ways: at their shipped defaults, at matched static jitter, and at
 * matched step onset delay, because comparing a heavy filter with a light one at defaults says
 * only that they are configured differently.
 *
 * Nothing here measures a face, a device, an estimator or a person's perception. The scenarios
 * are idealised shapes and the noise is Gaussian; real authorized sequences are a separate lane.
 */
internal object SmoothingBenchmark {

    /** Scores for one candidate across every scenario. Null means the quantity does not exist. */
    class Result(
        val candidate: LiveSmootherCandidate,
        val jitterRatio: Double?,
        val stepOnsetMs: Double?,
        val irregularStepOnsetMs: Double?,
        val rampDelayMs: Double?,
        val stepSettlingMs: Double?,
        val stepOvershoot: Double,
        val blinkAttenuation: Double?,
        val blinkOnsetMs: Double?,
        val blinkOffsetMs: Double?,
        val outlierPeak: Double?,
        val mouthAmplitudeRatio: Double?,
        val recoveryAfterResetMs: Double?,
        val recoveryGapOnlyMs: Double?,
    )

    /** A matched comparison: the candidate per family whose [metric] lands closest to [target]. */
    class Matched(val title: String, val target: Double, val unit: String, val rows: List<Result>)

    class Report(val defaults: List<Result>, val matchedJitter: Matched, val matchedLag: Matched)

    fun run(): Report {
        val scenarios = Scenarios()
        val all = LiveSmootherCandidates.sweeps().map { evaluate(it, scenarios) }
        val defaults = LiveSmootherCandidates.defaults().map { evaluate(it, scenarios) }
        return Report(
            defaults = defaults,
            matchedJitter = match("Matched static jitter", all, MATCHED_JITTER_RATIO, "x input std") { it.jitterRatio },
            matchedLag = match("Matched step onset delay", all, MATCHED_ONSET_MS, "ms") { it.stepOnsetMs },
        )
    }

    fun evaluate(candidate: LiveSmootherCandidate, scenarios: Scenarios = Scenarios()): Result = with(scenarios) {
        val stepOut = drive(candidate, step)
        val blinkOut = drive(candidate, blink)
        Result(
            candidate = candidate,
            jitterRatio = jitterRatio(drive(candidate, static)),
            stepOnsetMs = SmoothingMetrics.onsetDelayMs(step.truth, stepOut, searchFromMs, STEP_LOW, STEP_HIGH),
            irregularStepOnsetMs = onset(candidate, irregularStep, STEP_LOW, STEP_HIGH),
            rampDelayMs = onset(candidate, ramp, STEP_LOW, STEP_HIGH),
            stepSettlingMs = SmoothingMetrics.settlingTimeMs(stepOut, stepSampleMs, STEP_HIGH, settleBand),
            stepOvershoot = SmoothingMetrics.overshoot(stepOut, stepSampleMs, STEP_LOW, STEP_HIGH),
            blinkAttenuation = SmoothingMetrics.peakAttenuation(blink.truth, blinkOut, EVENT_MS, eventEndMs, EYE_LOW),
            blinkOnsetMs = SmoothingMetrics.onsetDelayMs(blink.truth, blinkOut, searchFromMs, EYE_LOW, EYE_HIGH),
            blinkOffsetMs = SmoothingMetrics.offsetDelayMs(blink.truth, blinkOut, searchFromMs, EYE_LOW, EYE_HIGH),
            outlierPeak = SmoothingMetrics.falseOutlierPeak(
                drive(candidate, outlier),
                EVENT_MS,
                eventEndMs,
                EYE_LOW,
                EYE_HIGH,
            ),
            mouthAmplitudeRatio = SmoothingMetrics.amplitudeRatio(
                mouth.truth,
                drive(candidate, mouth),
                WARMUP_MS,
                Long.MAX_VALUE,
            ),
            recoveryAfterResetMs = recovery(candidate, dropoutWithReset),
            recoveryGapOnlyMs = recovery(candidate, dropoutGapOnly),
        )
    }

    private fun Scenarios.onset(candidate: LiveSmootherCandidate, scenario: Scenario, low: Double, high: Double) =
        SmoothingMetrics.onsetDelayMs(scenario.truth, drive(candidate, scenario), searchFromMs, low, high)

    private fun Scenarios.jitterRatio(output: TimedSignal): Double? {
        val outputJitter = SmoothingMetrics.staticJitter(output, WARMUP_MS, Long.MAX_VALUE) ?: return null
        val inputJitter = SmoothingMetrics.staticJitter(static.observed, WARMUP_MS, Long.MAX_VALUE) ?: return null
        return outputJitter / inputJitter
    }

    // Recovery is timed from the first frame delivered after the loss, not from the nominal loss end.
    private fun recovery(candidate: LiveSmootherCandidate, scenario: Scenario): Double? =
        SmoothingMetrics.recoveryAfterDropoutMs(
            drive(candidate, scenario),
            checkNotNull(scenario.observed.firstTimestampAtOrAfter(DROPOUT_END_MS)),
            DROPOUT_HIGH,
            SETTLE_FRACTION * abs(DROPOUT_HIGH - DROPOUT_LOW),
        )

    /** Feeds [scenario]'s delivered frames to a fresh lane, resetting where the scenario says. */
    fun drive(candidate: LiveSmootherCandidate, scenario: Scenario): TimedSignal {
        val lane = candidate.create(scenario.channel)
        var resetPending = scenario.resetBeforeMs != null
        val observed = scenario.observed
        val output = DoubleArray(observed.size) { index ->
            val timestamp = observed.timestampsMs[index]
            if (resetPending && timestamp >= checkNotNull(scenario.resetBeforeMs)) {
                lane.reset()
                resetPending = false
            }
            lane.step(observed.values[index], timestamp)
        }
        return TimedSignal(observed.timestampsMs, output)
    }

    private fun match(
        title: String,
        results: List<Result>,
        target: Double,
        unit: String,
        metric: (Result) -> Double?,
    ): Matched {
        val rows = results.groupBy { it.candidate.family }
            .filterKeys { it != LiveSmootherCandidates.NONE }
            .mapNotNull { (_, family) ->
                family.mapNotNull { result -> metric(result)?.let { result to abs(it - target) } }
                    .minByOrNull { (_, distance) -> distance }?.first
            }
        return Matched(title, target, unit, rows)
    }

    /** One synthetic stimulus: [observed] is what the smoother receives, [truth] what it should track. */
    class Scenario(
        val name: String,
        val channel: BlendShape,
        val truth: TimedSignal,
        val observed: TimedSignal = truth,
        val resetBeforeMs: Long? = null,
    )

    /** The fixed scenario set; every value is a constant below, so a report is reproducible. */
    class Scenarios {
        private val uniform = SyntheticTemporalSignals.uniformTimestamps(FRAMES, PERIOD_MS)
        private val irregular = SyntheticTemporalSignals.irregularTimestamps(
            FRAMES,
            PERIOD_MS,
            IRREGULAR_JITTER_MS,
            SEED,
        )

        val searchFromMs: Long = EVENT_MS - SEARCH_LEAD_MS
        val stepSampleMs: Long = checkNotNull(uniform.firstOrNull { it >= EVENT_MS })
        val settleBand: Double = SETTLE_FRACTION * (STEP_HIGH - STEP_LOW)
        val eventEndMs: Long = EVENT_MS + EVENT_WINDOW_MS

        val static = Scenario(
            "static eye with noise",
            BlendShape.EYE_BLINK_LEFT,
            truth = SyntheticTemporalSignals.step(uniform, 0L, STATIC_LEVEL, STATIC_LEVEL),
            observed = SyntheticTemporalSignals.withNoise(
                SyntheticTemporalSignals.step(uniform, 0L, STATIC_LEVEL, STATIC_LEVEL),
                NOISE_STD,
                SEED,
            ),
        )
        val step = Scenario(
            "jaw step",
            BlendShape.JAW_OPEN,
            SyntheticTemporalSignals.step(uniform, EVENT_MS, STEP_LOW, STEP_HIGH),
        )
        val irregularStep = Scenario(
            "jaw step, irregular timestamps",
            BlendShape.JAW_OPEN,
            SyntheticTemporalSignals.step(irregular, EVENT_MS, STEP_LOW, STEP_HIGH),
        )
        val ramp = Scenario(
            "jaw ramp",
            BlendShape.JAW_OPEN,
            SyntheticTemporalSignals.ramp(uniform, EVENT_MS, EVENT_MS + RAMP_MS, STEP_LOW, STEP_HIGH),
        )
        val blink = Scenario(
            "fast blink",
            BlendShape.EYE_BLINK_LEFT,
            SyntheticTemporalSignals.blinkPeak(uniform, EVENT_MS, BLINK_MS, EYE_LOW, EYE_HIGH),
        )
        val outlier = Scenario(
            "isolated outlier",
            BlendShape.EYE_BLINK_LEFT,
            SyntheticTemporalSignals.impulseOutlier(uniform, EVENT_MS, EYE_LOW, EYE_HIGH),
        )
        val mouth = Scenario(
            "speech-rate mouth oscillation",
            BlendShape.MOUTH_FUNNEL,
            SyntheticTemporalSignals.oscillation(uniform, MOUTH_HZ, MOUTH_OFFSET, MOUTH_AMPLITUDE),
        )
        private val dropoutTruth = SyntheticTemporalSignals.step(uniform, EVENT_MS, DROPOUT_LOW, DROPOUT_HIGH)
        private val dropoutObserved = SyntheticTemporalSignals.withDropout(dropoutTruth, EVENT_MS, DROPOUT_END_MS)
        val dropoutWithReset = Scenario(
            "loss and reacquisition, state reset",
            BlendShape.JAW_OPEN,
            dropoutTruth,
            dropoutObserved,
            resetBeforeMs = DROPOUT_END_MS,
        )
        val dropoutGapOnly = Scenario("frame gap without reset", BlendShape.JAW_OPEN, dropoutTruth, dropoutObserved)

        val all: List<Scenario> =
            listOf(static, step, irregularStep, ramp, blink, outlier, mouth, dropoutWithReset, dropoutGapOnly)
    }

    /** Renders [report] as Markdown. The title and every section carry the synthetic label. */
    fun render(report: Report, sourceRevision: String): String = buildString {
        appendLine("# Causal smoothing benchmark ($LABEL)")
        appendLine()
        appendLine("- Label: **$LABEL**. These numbers come from idealised synthetic signals only.")
        appendLine("- Source revision: `$sourceRevision`")
        appendLine("- Defaults are unchanged by this report; a default change needs separate evidence (#990, #1004).")
        appendLine(
            "- Times are signal phase delay in sample time at a nominal ${PERIOD_MS} ms frame period; " +
                "compute time is not measured.",
        )
        appendLine()
        appendScenarioTable()
        appendResults("Shipped defaults", report.defaults)
        appendMatched(report.matchedJitter) { it.jitterRatio }
        appendMatched(report.matchedLag) { it.stepOnsetMs }
        appendMetricNotes()
    }

    private fun StringBuilder.appendScenarioTable() {
        appendLine("## Scenarios")
        appendLine()
        appendLine("| Scenario | Channel | Frames delivered |")
        appendLine("|---|---|---|")
        for (scenario in Scenarios().all) {
            appendLine("| ${scenario.name} | ${scenario.channel.arKitName} | ${scenario.observed.size} |")
        }
        appendLine()
    }

    private fun StringBuilder.appendMatched(matched: Matched, metric: (Result) -> Double?) {
        val target = "${format(matched.target)} ${matched.unit}"
        val unreached = matched.rows.filter { row ->
            val achieved = metric(row) ?: return@filter true
            abs(achieved - matched.target) > MATCH_TOLERANCE * matched.target
        }
        val notes = buildList {
            add("Target $target; each row is the swept setting of that family closest to it.")
            if (unreached.isNotEmpty()) {
                val names = unreached.joinToString { "${it.candidate.family} (${it.candidate.setting})" }
                val tolerance = (MATCH_TOLERANCE * PERCENT).toInt()
                add("Not within $tolerance% of the target on its sweep, so not matched: $names.")
            }
        }
        appendResults(matched.title, matched.rows, notes)
    }

    private fun StringBuilder.appendResults(title: String, rows: List<Result>, notes: List<String> = emptyList()) {
        appendLine("## $title ($LABEL)")
        appendLine()
        notes.forEach { appendLine(it) }
        if (notes.isNotEmpty()) appendLine()
        appendLine(
            "| Family | Setting | Jitter ratio | Step onset ms | Irregular onset ms | Ramp delay ms | Settle ms | " +
                "Overshoot | Blink attenuation | Blink onset ms | Blink offset ms | Outlier peak | Mouth amplitude | " +
                "Recovery (reset) ms | Recovery (gap only) ms |",
        )
        appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
        for (row in rows) {
            val cells = listOf(
                row.candidate.family,
                row.candidate.setting,
                format(row.jitterRatio),
                format(row.stepOnsetMs, MISSED),
                format(row.irregularStepOnsetMs, MISSED),
                format(row.rampDelayMs, MISSED),
                format(row.stepSettlingMs, NOT_SETTLED),
                format(row.stepOvershoot),
                format(row.blinkAttenuation),
                format(row.blinkOnsetMs, MISSED),
                format(row.blinkOffsetMs, MISSED),
                format(row.outlierPeak),
                format(row.mouthAmplitudeRatio),
                format(row.recoveryAfterResetMs, NOT_SETTLED),
                format(row.recoveryGapOnlyMs, NOT_SETTLED),
            )
            appendLine(cells.joinToString(separator = " | ", prefix = "| ", postfix = " |"))
        }
        appendLine()
    }

    private fun StringBuilder.appendMetricNotes() {
        appendLine("## Metric definitions and limits")
        appendLine()
        METRIC_NOTES.forEach { appendLine("- $it") }
    }

    private fun format(value: Double?, absent: String = NOT_AVAILABLE): String =
        value?.let { String.format(Locale.ROOT, "%.3f", it) } ?: absent

    const val LABEL: String = "synthetic, not human qualification"
    const val MATCHED_JITTER_RATIO: Double = 0.5
    const val MATCHED_ONSET_MS: Double = 50.0

    private const val FRAMES = 120
    private const val PERIOD_MS = 33L
    private const val IRREGULAR_JITTER_MS = 15L
    private const val SEED = 1004
    private const val EVENT_MS = 2000L
    private const val WARMUP_MS = 1000L
    private const val SEARCH_LEAD_MS = 100L
    private const val EVENT_WINDOW_MS = 600L
    private const val STEP_LOW = 0.1
    private const val STEP_HIGH = 0.8
    private const val RAMP_MS = 300L
    private const val EYE_LOW = 0.05
    private const val EYE_HIGH = 0.95
    private const val BLINK_MS = 133L
    private const val STATIC_LEVEL = 0.3
    private const val NOISE_STD = 0.02
    private const val MOUTH_HZ = 4.0
    private const val MOUTH_OFFSET = 0.4
    private const val MOUTH_AMPLITUDE = 0.3
    private const val DROPOUT_LOW = 0.2
    private const val DROPOUT_HIGH = 0.7
    private const val DROPOUT_END_MS = 2500L
    private const val SETTLE_FRACTION = 0.05
    private const val MATCH_TOLERANCE = 0.2
    private const val PERCENT = 100
    private const val MISSED = "missed"
    private const val NOT_SETTLED = "not settled"
    private const val NOT_AVAILABLE = "n/a"

    private val METRIC_NOTES = listOf(
        "Jitter ratio: output standard deviation over input standard deviation on a static noisy eye " +
            "(Gaussian, sigma $NOISE_STD), after $WARMUP_MS ms. Lower is smoother.",
        "Onset/offset delay: interpolated 50% level crossing of the output minus that of the truth. " +
            "'missed' means the output never crossed, i.e. the event was erased.",
        "Settle: time from the step sample until the output stays within ${(SETTLE_FRACTION * PERCENT).toInt()}% " +
            "of the step size of the final level. Overshoot: excursion past the final level over the step size.",
        "Blink attenuation: 1 - output excursion / truth excursion for a ${BLINK_MS} ms raised-cosine blink; " +
            "0 keeps the peak, 1 erases it.",
        "Outlier peak: fraction of a single-frame outlier of the same height passed through. A causal " +
            "filter cannot tell a one-frame outlier from the leading edge of a fast blink from this channel " +
            "alone; independent evidence is needed to separate them.",
        "Mouth amplitude: output over truth peak-to-peak for a $MOUTH_HZ Hz oscillation.",
        "Recovery: time after reacquisition to settle within band of the new level after a " +
            "${DROPOUT_END_MS - EVENT_MS} ms loss during which the level changed, with and without a state reset.",
        "Neuro default (EWA): the per-sample decay is fixed at 0.6, so the window length only truncates the " +
            "average; long windows converge on EMA with alpha 0.4. Windows above 31 samples are not swept: the " +
            "default weight builder cannot construct them.",
        "Not covered: real faces, estimators or devices; human perception; compute time; display-time " +
            "prediction; trained candidates (GRU, SSM). Physical evaluation remains an open gap.",
    )
}
