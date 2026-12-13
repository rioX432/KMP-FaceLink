package io.github.kmpfacelink.research.personalization

import io.github.kmpfacelink.calibration.PersonalProfileRefusal
import io.github.kmpfacelink.research.personalization.PersonalReplayComparison.ARMS
import io.github.kmpfacelink.research.personalization.PersonalReplayScenario.PROTOCOLS
import kotlin.test.Test
import kotlin.test.assertEquals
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
        assertEquals(PROTOCOLS.size + 2, sections.size, "$sections")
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
}
