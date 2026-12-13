package io.github.kmpfacelink.research.personalization

import io.github.kmpfacelink.calibration.PersonalProfileChannelRefusal
import io.github.kmpfacelink.calibration.PersonalProfileFitter
import io.github.kmpfacelink.calibration.PersonalProfileHeldExpressionStatus
import io.github.kmpfacelink.calibration.PersonalProfileLifecycle
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.sha256Hex
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.ARMS
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.Arm
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.LABEL
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.MEANINGFUL_IMPROVEMENT
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.NON_INFERIORITY_MARGIN
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.Report
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Cohort
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.PROTOCOLS
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Protocol
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Stratum
import java.util.Locale

/** Summaries and Markdown rendering for [PersonalReplayComparison]. Synthetic, not human qualification. */
internal object PersonalReplayReport {
    /** Scored strata: no-face frames carry no value for any arm and are checked separately. */
    val SCORED_STRATA: List<Stratum> = Stratum.entries - Stratum.NO_FACE

    class Summary(
        val protocol: Protocol,
        val arm: Arm,
        val committedVaried: Int,
        val meanImprovement: Double,
        val interval: Pair<Double, Double>,
        val worst: Map<Cohort, Double>,
        val worstStratum: Pair<Stratum, Double>,
        val strataMae: Map<Stratum, Double>,
        val calibratedFraction: Double,
        val meanProfileBytes: Double?,
        val decision: String,
    )

    fun summaries(report: Report): List<Summary> = PROTOCOLS.flatMap { protocol ->
        ARMS.map { arm -> summary(report, protocol, arm) }
    }

    fun summary(report: Report, protocol: Protocol, arm: Arm): Summary {
        val varied = PersonalReplayComparison.improvements(report, protocol, arm, Cohort.VARIED)
        val seed = report.seed + PROTOCOLS.indexOf(protocol) * SEED_STRIDE + ARMS.indexOf(arm)
        val worst = Cohort.entries.associateWith { cohort ->
            PersonalReplayComparison.improvements(report, protocol, arm, cohort).min()
        }
        val worstStratum = SCORED_STRATA.map { stratum ->
            stratum to PersonalReplayComparison.improvements(report, protocol, arm, Cohort.VARIED, stratum).min()
        }.minBy { it.second }
        val runs = report.runs.filter { it.protocol === protocol && it.arm === arm }
        val variedRuns = runs.filter { it.person.cohort == Cohort.VARIED }
        val committed = variedRuns.count { it.committed }
        val bytes = runs.mapNotNull { it.storageBytes }
        val mean = varied.average()
        val interval = PersonalReplayComparison.bootstrapInterval(varied, seed)
        return Summary(
            protocol = protocol,
            arm = arm,
            committedVaried = committed,
            meanImprovement = mean,
            interval = interval,
            worst = worst,
            worstStratum = worstStratum,
            strataMae = SCORED_STRATA.associateWith { stratum ->
                variedRuns.map { it.maeByStratum.getValue(stratum) }.average()
            },
            calibratedFraction = runs.map { it.calibratedFraction }.average(),
            meanProfileBytes = bytes.takeIf { it.isNotEmpty() }?.average(),
            decision = decision(arm, committed, mean, interval, worst, worstStratum),
        )
    }

    private fun decision(
        arm: Arm,
        committed: Int,
        mean: Double,
        interval: Pair<Double, Double>,
        worst: Map<Cohort, Double>,
        worstStratum: Pair<Stratum, Double>,
    ): String {
        val regression = worst.entries.firstOrNull { it.value < -NON_INFERIORITY_MARGIN }
        return when {
            arm.calibration == null -> "reference"
            committed == 0 -> "NO_PROFILE (abstains; output is the baseline)"
            regression != null -> "NO_GO (worst ${regression.key.name.lowercase()} person ${fmt(regression.value)})"
            worstStratum.second < -NON_INFERIORITY_MARGIN ->
                "NO_GO (worst ${worstStratum.first.name.lowercase()} stratum person ${fmt(worstStratum.second)})"
            mean < MEANINGFUL_IMPROVEMENT -> "NO_GO (mean below ${fmt(MEANINGFUL_IMPROVEMENT)})"
            interval.first <= 0.0 -> "NO_GO (CI includes 0)"
            else -> "PASS_SYNTHETIC_SCREEN (no default promotion)"
        }
    }

    fun render(report: Report, sourceRevision: String): String = buildString {
        val summaries = summaries(report)
        appendLine("# Personal profile matched replay (#1042): $LABEL")
        appendLine()
        appendLine("- Source revision: `$sourceRevision`")
        appendLine("- Seed: `${report.seed}`")
        val configuration = PersonalReplayScenario.configuration(report.seed) + ";" +
            PersonalReplayHeldPanel.configuration()
        appendLine("- Generator configuration SHA-256: `${sha256Hex(configuration.encodeToByteArray())}`")
        appendLine("- Generator configuration: `$configuration`")
        val persons = Cohort.entries.joinToString { cohort ->
            "${report.persons.count { it.cohort == cohort }} ${cohort.name.lowercase()} (${cohort.description})"
        }
        appendLine("- Persons: $persons")
        appendLine(
            "- Lifecycle: `PersonalProfileLifecycle` (bound ${PersonalProfileLifecycle.MAX_ENROLLMENT_SAMPLES} " +
                "samples, neutral ceiling ${PersonalProfileFitter.NEUTRAL_BASELINE_CEILING}, held-expression ratio " +
                "${PersonalProfileFitter.HELD_EXPRESSION_RATIO_THRESHOLD}), profile TTL " +
                "${PersonalReplayComparison.PROFILE_TTL_MS / DAY_MS} days; later session +1 day.",
        )
        appendLine()
        appendIntro()
        for (protocol in PROTOCOLS) appendProtocol(protocol, summaries.filter { it.protocol === protocol })
        appendFailureModes(report)
        appendHeldCheck(report)
        appendNotRun()
    }

    private fun StringBuilder.appendIntro() {
        appendLine(
            "All numbers come from deterministic synthetic persons whose estimator response has a per-side rest " +
                "offset, gain and curvature. An arm that removes offset and gain error is favored by construction, " +
                "so a pass here says the lifecycle and arms behave as designed on this generator, not that they help " +
                "a real person. Human later-session comparison: NOT_RUN.",
        )
        appendLine()
        appendLine("## Predeclared decision rule ($LABEL)")
        appendLine()
        appendLine(
            "dMAE = baseline MAE - arm MAE per person on the later session (positive is better). A candidate passes " +
                "the synthetic screen only if, for its protocol: mean dMAE over the varied cohort >= " +
                "${fmt(MEANINGFUL_IMPROVEMENT)} with the 95% percentile-bootstrap CI " +
                "(${PersonalReplayComparison.BOOTSTRAP_RESAMPLES} resamples) above 0; and the worst person in every " +
                "cohort and in every scored stratum of the varied cohort is >= -${fmt(NON_INFERIORITY_MARGIN)}. " +
                "Fixed before the first run; protocols and cohorts are never pooled.",
        )
        appendLine()
    }

    private fun StringBuilder.appendProtocol(protocol: Protocol, rows: List<Summary>) {
        appendLine("## ${protocol.id}: ${protocol.enrollmentSeconds} s enrollment ($LABEL)")
        appendLine()
        appendLine(
            "| Arm | Profiles (varied) | Mean dMAE varied [95% CI] | Worst d varied | Worst d accurate | " +
                "Worst d held-neutral | Worst stratum d (varied) | Calibrated frames | Profile bytes | Screen |",
        )
        appendLine("|---|---|---|---|---|---|---|---|---|---|")
        for (row in rows) {
            val worst = row.worst
            appendLine(
                "| ${row.arm.id} | ${row.committedVaried}/${PersonalReplayScenario.VARIED_PERSONS} | " +
                    "${fmt(row.meanImprovement)} [${fmt(row.interval.first)}, ${fmt(row.interval.second)}] | " +
                    "${fmt(worst.getValue(Cohort.VARIED))} | ${fmt(worst.getValue(Cohort.ACCURATE))} | " +
                    "${fmt(worst.getValue(Cohort.HELD_NEUTRAL))} | " +
                    "${row.worstStratum.first.name.lowercase()} ${fmt(row.worstStratum.second)} | " +
                    "${percent(row.calibratedFraction)} | ${row.meanProfileBytes?.let { fmt(it, 0) } ?: "-"} | " +
                    "${row.decision} |",
            )
        }
        appendLine()
        appendLine("Mean MAE by stratum, varied cohort:")
        appendLine()
        appendLine("| Arm | " + SCORED_STRATA.joinToString(" | ") { it.name.lowercase() } + " |")
        appendLine("|---|" + SCORED_STRATA.joinToString("") { "---|" })
        for (row in rows) {
            val cells = SCORED_STRATA.joinToString(" | ") { fmt(row.strataMae.getValue(it)) }
            appendLine("| ${row.arm.id} | $cells |")
        }
        appendLine()
    }

    private fun StringBuilder.appendFailureModes(report: Report) {
        appendLine("## Failure modes and fallback ($LABEL)")
        appendLine()
        val calibrated = report.runs.filter { it.committed }
        val camera = calibrated.groupingBy { it.cameraChangeRefusal?.name ?: "applied" }.eachCount()
        val expired = calibrated.groupingBy { it.expiredRefusal?.name ?: "applied" }.eachCount()
        val candidateRuns = report.runs.count { it.arm.calibration != null }
        val baselineExact = report.runs.all { it.refusedSessionsMatchBaseline }
        appendLine("- Committed profiles: ${calibrated.size} of $candidateRuns runs.")
        appendLine("- Later session with a changed camera resolution: $camera; output is the baseline: $baselineExact.")
        appendLine("- Later session after the profile TTL: $expired.")
        appendLine("- No-face frames produced no value in every run: ${report.runs.all { it.noFaceOutputsEmpty }}.")
        val commitRefusals = report.runs.mapNotNull { it.commitRefusal }.groupingBy { it.name }.eachCount()
        appendLine("- Refused commits: $commitRefusals.")
        for (cohort in Cohort.entries) {
            val runs = calibrated.filter { it.person.cohort == cohort }
            val heldJaw = runs.count {
                it.refusedChannels[BlendShape.JAW_OPEN] == PersonalProfileChannelRefusal.HELD_EXPRESSION_AS_NEUTRAL
            }
            appendLine(
                "- ${cohort.name.lowercase()}: jaw refused as held-expression neutral in $heldJaw of ${runs.size} " +
                    "committed profiles.",
            )
        }
        appendLine()
    }

    private fun StringBuilder.appendHeldCheck(report: Report) {
        val cases = PersonalReplayHeldCheck.cases(report)
        val verdict = PersonalReplayHeldCheck.verdict(cases)
        appendLine("## Held-expression check, pre-registered ($LABEL)")
        appendLine()
        appendLine(
            "Rule fixed before this run (docs/evaluation/personal-profile-lifecycle.md): an estimator channel is " +
                "refused when its neutral baseline is at or above ${PersonalProfileFitter.NEUTRAL_BASELINE_CEILING}, " +
                "or, for neutral+activation arms, at or above " +
                "${PersonalProfileFitter.HELD_EXPRESSION_RATIO_THRESHOLD} " +
                "of the person's own activation anchor. Every outcome below is what the production commit reported.",
        )
        appendLine()
        appendLine(
            "- Verdict for seed ${report.seed}: **${verdict.label}**. Held cases missed (committed) in " +
                "${PersonalReplayHeldCheck.Family.PERSON_RELATIVE.label}: ${verdict.misses} of ${verdict.heldCases}. " +
                "Honest cases refused as held (all arms and protocols): ${verdict.wronglyRefused} of " +
                "${verdict.honestCases}.",
        )
        appendLine()
        appendCaseTable(
            "Held cases",
            cases.filter { it.held },
            "Refused as held | Refused (insufficient range) | No profile | Missed: NOT_DETECTED | NOT_DETECTABLE",
        ) { group ->
            listOf(
                group.count { it.outcome == PersonalReplayHeldCheck.Outcome.REFUSED_AS_HELD },
                group.count { it.outcome == PersonalReplayHeldCheck.Outcome.REFUSED_INSUFFICIENT_RANGE },
                group.count { it.outcome == PersonalReplayHeldCheck.Outcome.NO_PROFILE },
                group.count { it.status == PersonalProfileHeldExpressionStatus.NOT_DETECTED && it.committed },
                group.count { it.status == PersonalProfileHeldExpressionStatus.NOT_DETECTABLE && it.committed },
            )
        }
        appendCaseTable(
            "Honest cases",
            cases.filter { !it.held },
            "Wrongly refused as held | Refused (insufficient range) | No profile | Committed",
        ) { group ->
            listOf(
                group.count { it.outcome == PersonalReplayHeldCheck.Outcome.REFUSED_AS_HELD },
                group.count { it.outcome == PersonalReplayHeldCheck.Outcome.REFUSED_INSUFFICIENT_RANGE },
                group.count { it.outcome == PersonalReplayHeldCheck.Outcome.NO_PROFILE },
                group.count { it.committed },
            )
        }
    }

    private fun StringBuilder.appendCaseTable(
        title: String,
        cases: List<PersonalReplayHeldCheck.Case>,
        header: String,
        cells: (List<PersonalReplayHeldCheck.Case>) -> List<Int>,
    ) {
        appendLine("$title:")
        appendLine()
        appendLine("| Group | Arm family | Cases | $header |")
        appendLine("|---|---|---|" + "---|".repeat(header.split("|").size))
        val groups = cases.groupBy { it.group to it.family }
        for ((key, group) in groups) {
            appendLine("| ${key.first} | ${key.second.label} | ${group.size} | ${cells(group).joinToString(" | ")} |")
        }
        appendLine()
    }

    private val PersonalReplayHeldCheck.Case.committed: Boolean
        get() = outcome == PersonalReplayHeldCheck.Outcome.COMMITTED

    private fun StringBuilder.appendNotRun() {
        appendLine("## Not run")
        appendLine()
        appendLine(
            "- Constrained geometry-enrollment arm (MediaPipe aperture neutral eye/lip shape): NOT_RUN. A synthetic " +
                "landmark generator would decide the geometry-versus-coefficient outcome by its own construction; " +
                "it needs authorized real landmark sequences.",
        )
        appendLine(
            "- Tiny personal residual/neural adapter: NOT_RUN, no-go here. No training is authorized and a mock " +
                "adapter would prove nothing.",
        )
        appendLine(
            "- Independent later-session human comparison (sessions/days, lighting, camera, eyeglasses): NOT_RUN.",
        )
        appendLine(
            "- Device latency, thermal and storage on a phone: NOT_RUN. Measured here only: enrollment duration per " +
                "protocol, profile text bytes, and one existing producer call per profiled channel per frame.",
        )
    }

    private fun fmt(value: Double, decimals: Int = 4): String = String.format(Locale.ROOT, "%.${decimals}f", value)

    private fun percent(value: Double): String = String.format(Locale.ROOT, "%.1f%%", value * PERCENT)

    private const val SEED_STRIDE = 100
    private const val PERCENT = 100.0
    private const val DAY_MS = 86_400_000L
}
