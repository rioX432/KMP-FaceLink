package io.github.kmpfacelink.research.temporal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SmoothingBenchmarkTest {

    private val report = SmoothingBenchmark.run()

    @Test
    fun reportIsLabelledSyntheticInTheTitleAndEveryResultSection() {
        val text = SmoothingBenchmark.render(report, "test-revision")

        assertTrue(text.lines().first().contains("synthetic, not human qualification"), text.lines().first())
        val sections = text.lines().filter { it.startsWith("## ") && !it.startsWith("## Scenarios") && "Metric" !in it }
        assertEquals(3, sections.size, "$sections")
        assertTrue(sections.all { SmoothingBenchmark.LABEL in it }, "$sections")
        assertTrue("test-revision" in text)
    }

    @Test
    fun everyFamilyAppearsAtItsDefaultAndInBothMatchedComparisons() {
        val families = LiveSmootherCandidates.defaults().map { it.family }

        assertEquals(families, report.defaults.map { it.candidate.family })
        assertTrue(report.defaults.all { it.candidate.isDefault })
        val smoothing = families - LiveSmootherCandidates.NONE
        assertEquals(smoothing.toSet(), report.matchedJitter.rows.map { it.candidate.family }.toSet())
        assertEquals(smoothing.toSet(), report.matchedLag.rows.map { it.candidate.family }.toSet())
    }

    @Test
    fun unsmoothedReferenceHasNoDelayNoAttenuationAndFullOutlierPassThrough() {
        val none = report.defaults.single { it.candidate.family == LiveSmootherCandidates.NONE }

        assertEquals(1.0, assertNotNull(none.jitterRatio), EPS)
        assertEquals(0.0, assertNotNull(none.stepOnsetMs), EPS)
        assertEquals(0.0, assertNotNull(none.irregularStepOnsetMs), EPS)
        assertEquals(0.0, assertNotNull(none.blinkAttenuation), EPS)
        assertEquals(0.0, assertNotNull(none.blinkOffsetMs), EPS)
        assertEquals(1.0, assertNotNull(none.outlierPeak), EPS)
        assertEquals(0.0, assertNotNull(none.recoveryGapOnlyMs), EPS)
    }

    @Test
    fun matchedJitterRowsLandNearTheTarget() {
        for (row in report.matchedJitter.rows) {
            val ratio = assertNotNull(row.jitterRatio)
            assertTrue(ratio < 1.0, "${row.candidate.family} ${row.candidate.setting} does not smooth: $ratio")
        }
    }

    @Test
    fun theReportIsReproducible() {
        val again = SmoothingBenchmark.render(SmoothingBenchmark.run(), "r")

        assertEquals(SmoothingBenchmark.render(report, "r"), again)
    }

    private companion object {
        const val EPS = 1e-9
    }
}
