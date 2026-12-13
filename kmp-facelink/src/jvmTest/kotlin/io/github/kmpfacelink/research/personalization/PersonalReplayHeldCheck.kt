package io.github.kmpfacelink.research.personalization

import io.github.kmpfacelink.calibration.PersonalFaceCalibrationArm
import io.github.kmpfacelink.calibration.PersonalProfileChannelRefusal
import io.github.kmpfacelink.calibration.PersonalProfileHeldExpressionStatus
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.Arm
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.EnrollmentResult
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.Report
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Cohort
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.Protocol

/**
 * Counts the pre-registered held-expression check's cases (#1042; rule and PASS criterion in
 * `docs/evaluation/personal-profile-lifecycle.md`) from what the production lifecycle's commits reported. It
 * re-implements no part of the check: every outcome is read from a commit result. Synthetic, not human
 * qualification.
 */
internal object PersonalReplayHeldCheck {
    /** What happened to one enrolled channel at commit. */
    enum class Outcome {
        /** The channel is in the committed profile (a held case here is a miss). */
        COMMITTED,
        REFUSED_AS_HELD,
        REFUSED_INSUFFICIENT_RANGE,

        /** The commit was refused before any channel was checked (no activation take for an activation arm). */
        NO_PROFILE,
    }

    /** How an arm and protocol pair can see a held expression. */
    enum class Family(val label: String) {
        PERSON_RELATIVE("neutral+activation arms, P30s and P90s"),
        NO_ACTIVATION_TAKE("neutral+activation arms, P1s (no activation take)"),
        NEUTRAL_ONLY("neutral-only arms, all protocols"),
    }

    class Case(
        val group: String,
        val heldTruth: Double?,
        val protocol: Protocol,
        val arm: Arm,
        val outcome: Outcome,
        val status: PersonalProfileHeldExpressionStatus?,
    ) {
        val held: Boolean get() = heldTruth != null
        val family: Family
            get() {
                val activationArm = arm.calibration?.enrollment ==
                    PersonalFaceCalibrationArm.Enrollment.NEUTRAL_AND_ACTIVATION
                return when {
                    !activationArm -> Family.NEUTRAL_ONLY
                    protocol.activationMs > 0L -> Family.PERSON_RELATIVE
                    else -> Family.NO_ACTIVATION_TAKE
                }
            }
    }

    class Verdict(val heldCases: Int, val misses: Int, val honestCases: Int, val wronglyRefused: Int) {
        val pass: Boolean get() = misses == 0 && wronglyRefused == 0
        val label: String get() = if (pass) "PASS" else "FAIL"
    }

    /** Every enrolled channel of every calibration run, existing cohorts first, then the panel. */
    fun cases(report: Report): List<Case> {
        val existing = report.runs.filter { it.arm.calibration != null }.flatMap { run ->
            val result = EnrollmentResult(
                null,
                run.commitRefusal,
                run.committedChannels,
                run.refusedChannels,
                run.heldExpression,
            )
            PersonalReplayScenario.CHANNELS.map { shape ->
                val held = run.person.cohort == Cohort.HELD_NEUTRAL && shape == BlendShape.JAW_OPEN
                val group = if (held) "held-neutral cohort jawOpen" else "${run.person.cohort.name.lowercase()} cohort"
                val truth = if (held) PersonalReplayScenario.HELD_NEUTRAL_JAW else null
                case(group, truth, run.protocol, run.arm, result, shape)
            }
        }
        val panel = report.panelRuns.flatMap { run ->
            run.person.spec.channels.map { shape ->
                val truth = run.person.spec.held[shape]
                val spec = run.person.spec.id
                val group = if (truth != null) "panel $spec ${shape.arKitName}" else "panel $spec"
                case(group, truth, run.protocol, run.arm, run.result, shape)
            }
        }
        return existing + panel
    }

    /** The pre-registered verdict: no held miss in the person-relative family, no honest refusal as held anywhere. */
    fun verdict(cases: List<Case>): Verdict {
        val held = cases.filter { it.held && it.family == Family.PERSON_RELATIVE }
        val honest = cases.filter { !it.held }
        return Verdict(
            heldCases = held.size,
            misses = held.count { it.outcome == Outcome.COMMITTED },
            honestCases = honest.size,
            wronglyRefused = honest.count { it.outcome == Outcome.REFUSED_AS_HELD },
        )
    }

    private fun case(
        group: String,
        heldTruth: Double?,
        protocol: Protocol,
        arm: Arm,
        result: EnrollmentResult,
        shape: BlendShape,
    ): Case {
        val outcome = when {
            shape in result.committedChannels -> Outcome.COMMITTED
            result.refusedChannels[shape] == PersonalProfileChannelRefusal.HELD_EXPRESSION_AS_NEUTRAL ->
                Outcome.REFUSED_AS_HELD
            result.refusedChannels[shape] == PersonalProfileChannelRefusal.INSUFFICIENT_RANGE ->
                Outcome.REFUSED_INSUFFICIENT_RANGE
            else -> Outcome.NO_PROFILE
        }
        return Case(group, heldTruth, protocol, arm, outcome, result.heldExpression[shape])
    }
}
