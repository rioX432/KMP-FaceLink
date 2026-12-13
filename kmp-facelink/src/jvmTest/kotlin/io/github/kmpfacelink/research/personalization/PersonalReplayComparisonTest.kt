package io.github.kmpfacelink.research.personalization

import io.github.kmpfacelink.calibration.PersonalProfileHeldExpressionStatus
import io.github.kmpfacelink.calibration.PersonalProfileLifecycle
import io.github.kmpfacelink.calibration.PersonalProfileRefusal
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.sha256Hex
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.ARMS
import io.github.kmpfacelink.research.personalization.PersonalReplayHeldCheck.Family
import io.github.kmpfacelink.research.personalization.PersonalReplayHeldCheck.Outcome
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.PROTOCOLS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private val REPORT: PersonalReplayComparison.Report by lazy { PersonalReplayComparison.run() }

class PersonalReplayComparisonTest {
    private val none = ARMS.first()

    @Test
    fun reportIsLabelledSyntheticInTheTitleAndEveryResultSection() {
        // Act
        val text = PersonalReplayReport.render(REPORT, "test-revision")

        // Assert
        assertTrue(PersonalReplayComparison.LABEL in text.lines().first(), text.lines().first())
        val sections = text.lines().filter { it.startsWith("## ") && it != "## Not run" }
        assertEquals(PROTOCOLS.size + 3, sections.size, "$sections")
        assertTrue(sections.all { PersonalReplayComparison.LABEL in it }, "$sections")
        assertTrue("test-revision" in text)
        assertTrue("Human later-session comparison: NOT_RUN" in text)
        assertTrue("neural adapter: NOT_RUN" in text)
    }

    @Test
    fun theReplayIsReproducibleBitForBit() {
        // Act
        val again = PersonalReplayReport.render(PersonalReplayComparison.run(), "r")

        // Assert
        assertEquals(PersonalReplayReport.render(REPORT, "r"), again)
    }

    @Test
    fun everyArmIsScoredOnTheSameFramesAndAnArmWithoutAProfileIsExactlyTheBaseline() {
        for (run in REPORT.runs) {
            // Assert: the no-calibration reference does not depend on the protocol or arm being compared.
            val baseline = REPORT.run(run.person, PROTOCOLS.first(), none).mae
            val label = "${run.person.id} ${run.protocol.id} ${run.arm.id}"
            assertEquals(baseline, REPORT.run(run.person, run.protocol, none).mae, label)
            if (!run.committed) assertEquals(baseline, run.mae, label)
            assertTrue(run.noFaceOutputsEmpty, label)
        }
    }

    @Test
    fun activationArmsAbstainWithoutActivationTakesAndNeutralOnlyArmsCommitFromTheShortWindow() {
        val p1 = PROTOCOLS.first()

        for (arm in ARMS.drop(1)) {
            val runs = REPORT.runs.filter { it.protocol === p1 && it.arm === arm }
            val neutralOnly = arm.id.startsWith("neutral-only")

            // Assert
            if (neutralOnly) {
                assertTrue(runs.any { it.committed }, arm.id)
            } else {
                assertTrue(runs.none { it.committed }, arm.id)
                assertTrue(runs.all { it.commitRefusal == PersonalProfileRefusal.NO_USABLE_CHANNEL }, arm.id)
            }
        }
    }

    @Test
    fun laterSessionsWithAnotherCameraOrAfterExpiryFallBackToTheExactBaseline() {
        for (run in REPORT.runs) {
            // Assert
            assertTrue(run.refusedSessionsMatchBaseline, "${run.person.id} ${run.arm.id}")
            if (run.committed) {
                assertEquals(PersonalProfileRefusal.CONTEXT_MISMATCH, run.cameraChangeRefusal)
                assertEquals(PersonalProfileRefusal.EXPIRED, run.expiredRefusal)
                assertTrue(run.calibratedFraction > 0.0)
            } else {
                assertEquals(PersonalProfileRefusal.NO_PROFILE, run.cameraChangeRefusal)
                assertEquals(0.0, run.calibratedFraction)
            }
        }
    }

    @Test
    fun existingCohortFramesAreUnchangedForTheOriginalSeed() {
        // Arrange: every model and frame of the existing cohorts, in a fixed spelling. Values are
        // rounded to 1e-6 first: kotlin.math on the JVM may differ by an ulp between CPU
        // architectures (x86_64 and arm64 runners), and the check is about the generator's
        // logic, not about bit-exact floating-point results.
        val text = buildString { appendExistingCohorts() }

        // Assert: the SHA-256 recorded before the held-expression panel was added.
        assertEquals(EXISTING_COHORTS_SHA256, sha256Hex(text.encodeToByteArray()))
    }

    private fun StringBuilder.appendExistingCohorts() {
        for (person in PersonalReplayScenario.persons()) {
            append(person.id).append('|').append(person.cohort).append('|').append(person.seed).append('|')
            for (models in listOf(person.enrollmentSession, person.laterSession)) {
                for ((shape, model) in models) {
                    append(shape).append('|')
                    appendQuantized(model.rest)
                    appendQuantized(model.gain)
                    appendQuantized(model.gamma)
                }
            }
            for (protocol in PROTOCOLS) {
                val takes = PersonalReplayScenario.enrollment(person, protocol)
                for (frame in takes.neutral + takes.activation.values.flatten()) {
                    appendFrame(frame)
                }
            }
            for (frame in PersonalReplayScenario.evaluation(person)) {
                appendFrame(frame)
                append(frame.stratum).append('|')
            }
        }
    }

    private fun StringBuilder.appendFrame(frame: PersonalReplayScenario.Frame) {
        append(frame.timestampMs).append('|')
        for ((shape, value) in frame.truth) {
            append(shape).append('=')
            appendQuantized(value)
        }
        val observed = frame.observed
        if (observed == null) {
            append("null|")
        } else {
            for ((shape, value) in observed) {
                append(shape).append('=')
                appendQuantized(value.toDouble())
            }
        }
    }

    private fun StringBuilder.appendQuantized(value: Double) {
        append(kotlin.math.round(value * QUANTUM_PER_UNIT).toLong()).append('|')
    }

    @Test
    fun theHeldPanelCoversEyesSmilesAndCheekWithHeldTruthsBelowHalfWithinTheSampleBound() {
        // Arrange
        val held = PersonalReplayHeldPanel.SPECS.flatMap { it.held.entries }
        val longest = PROTOCOLS.maxBy { it.neutralMs + it.activationMs * PersonalReplayScenario.CHANNELS.size }

        // Assert
        val heldShapes = held.map { it.key }.toSet()
        assertTrue(BlendShape.EYE_BLINK_LEFT in heldShapes && BlendShape.EYE_BLINK_RIGHT in heldShapes, "$heldShapes")
        assertTrue(BlendShape.MOUTH_SMILE_LEFT in heldShapes && BlendShape.CHEEK_PUFF in heldShapes, "$heldShapes")
        assertTrue(held.any { it.value < HALF }, "$held")
        for (person in PersonalReplayHeldPanel.persons(PersonalReplayScenario.SEED)) {
            assertEquals(PersonalReplayScenario.CHANNELS.size, person.spec.channels.size, person.id)
            assertTrue(person.spec.channels.containsAll(person.spec.held.keys), person.id)
            val takes = PersonalReplayHeldPanel.enrollment(person, longest)
            val samples = takes.neutral.size + takes.activation.values.sumOf { it.size }
            assertTrue(samples <= PersonalProfileLifecycle.MAX_ENROLLMENT_SAMPLES, "${person.id}: $samples")
        }
    }

    @Test
    fun personsFollowTheSeedAndThePanelUsesItsOwnStream() {
        // Act
        val original = PersonalReplayScenario.persons()
        val other = PersonalReplayScenario.persons(PersonalReplayScenario.SEED + 1)

        // Assert
        val firstRest = original.first().enrollmentSession.values.first().rest
        assertNotEquals(firstRest, other.first().enrollmentSession.values.first().rest)
        val panel = PersonalReplayHeldPanel.persons(PersonalReplayScenario.SEED)
        assertNotEquals(firstRest, panel.first().models.values.first().rest)
    }

    @Test
    fun heldCheckOutcomesComeFromTheCommitsAndNeutralOnlyArmsNeverClaimADetectionCheck() {
        // Act
        val cases = PersonalReplayHeldCheck.cases(REPORT)

        // Assert
        val panelRuns = PROTOCOLS.size * PersonalReplayHeldPanel.persons(REPORT.seed).size * (ARMS.size - 1)
        assertEquals(panelRuns, REPORT.panelRuns.size)
        for (case in cases) {
            val label = "${case.group} ${case.protocol.id} ${case.arm.id} ${case.outcome} ${case.status}"
            when (case.outcome) {
                Outcome.REFUSED_AS_HELD ->
                    assertEquals(PersonalProfileHeldExpressionStatus.DETECTED, case.status, label)
                Outcome.NO_PROFILE -> assertEquals(Family.NO_ACTIVATION_TAKE, case.family, label)
                Outcome.COMMITTED -> {
                    val expected = if (case.family == Family.NEUTRAL_ONLY) {
                        PersonalProfileHeldExpressionStatus.NOT_DETECTABLE
                    } else {
                        PersonalProfileHeldExpressionStatus.NOT_DETECTED
                    }
                    assertEquals(expected, case.status, label)
                }
                Outcome.REFUSED_INSUFFICIENT_RANGE -> assertEquals(null, case.status, label)
            }
        }
    }

    @Test
    fun bootstrapIntervalBracketsTheMeanAndIsSeeded() {
        // Arrange
        val values = listOf(0.01, 0.02, 0.03, 0.05, 0.08)

        // Act
        val first = PersonalReplayComparison.bootstrapInterval(values, seed = 1)
        val second = PersonalReplayComparison.bootstrapInterval(values, seed = 1)

        // Assert
        assertEquals(first, second)
        assertTrue(first.first <= values.average() && values.average() <= first.second, "$first")
        assertTrue(first.first >= values.min() && first.second <= values.max(), "$first")
    }

    private companion object {
        const val HALF = 0.5
        const val QUANTUM_PER_UNIT = 1_000_000.0
        const val EXISTING_COHORTS_SHA256 = "972faeb700c1a1c5e816fbd565f5645660dfd863e1f5ee6ab87ef7575581e48f"
    }
}
