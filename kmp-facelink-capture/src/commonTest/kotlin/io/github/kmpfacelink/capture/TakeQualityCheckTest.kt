package io.github.kmpfacelink.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TakeQualityCheckTest {
    private val policy = TakeQualityPolicy.CALIBRATION_V1

    @Test
    fun steadyFrontalTakeIsAccepted() {
        val report = evaluateTakeQuality(CaptureScenario.NEUTRAL, take(CaptureScenario.NEUTRAL), policy)

        assertEquals(TakeQualityVerdict.ACCEPT, report.verdict)
        assertEquals(emptyList(), report.reasons)
        assertEquals(scoredMs(CaptureScenario.NEUTRAL), report.expectedScoredDurationMs)
        assertEquals(30.0, requireNotNull(report.measuredFps), 0.01)
        assertEquals(FRAME_NS.toDouble() / NS_PER_MS, requireNotNull(report.meanFrameIntervalMs), 0.001)
        assertEquals(0.0, requireNotNull(report.frameIntervalSdMs), 0.001)
        assertEquals(1.0, report.facePresentFraction)
        assertEquals(1.0, report.frontalFraction)
        assertEquals(0, report.faceLossRuns)
        assertNull(report.longestFaceLossMs)
    }

    @Test
    fun preRollFramesAreNotScored() {
        val samples = take(CaptureScenario.NEUTRAL)
        val preRoll = samples.count { it.phase == CapturePhase.PRE_ROLL }

        val report = evaluateTakeQuality(CaptureScenario.NEUTRAL, samples, policy)

        assertTrue(preRoll > 0)
        assertEquals(samples.size - preRoll, report.scoredRecords)
    }

    @Test
    fun throttledStreamIsSentBack() {
        val report = evaluateTakeQuality(
            CaptureScenario.NEUTRAL,
            take(CaptureScenario.NEUTRAL, frameNs = SLOW_FRAME_NS),
            policy,
        )

        assertEquals(TakeQualityVerdict.RETAKE, report.verdict)
        assertEquals(listOf(TakeQualityReason.LOW_FRAME_RATE.code), report.reasons)
    }

    @Test
    fun singleLongGapIsSentBack() {
        val samples = take(CaptureScenario.SMILE).filterNot { it.captureTimestampNs in GAP_START_NS..GAP_END_NS }

        val report = evaluateTakeQuality(CaptureScenario.SMILE, samples, policy)

        assertEquals(listOf(TakeQualityReason.FRAME_GAP_TOO_LONG.code), report.reasons)
        assertTrue(requireNotNull(report.longestFrameGapMs) > policy.maxFrameGapMs)
    }

    @Test
    fun takeThatEndsEarlyIsTruncated() {
        val cutNs = (PRE_ROLL_MS + scoredMs(CaptureScenario.JAW_OPEN) / 2) * NS_PER_MS
        val samples = take(CaptureScenario.JAW_OPEN).filter { it.captureTimestampNs < cutNs }

        val report = evaluateTakeQuality(CaptureScenario.JAW_OPEN, samples, policy)

        assertEquals(listOf(TakeQualityReason.SCORED_WINDOW_TRUNCATED.code), report.reasons)
    }

    @Test
    fun sustainedFaceLossIsReportedAsTheOcclusionProxy() {
        val lostNs = GAP_START_NS..GAP_END_NS
        val samples = take(CaptureScenario.CHEEK_PUFF).map {
            if (it.captureTimestampNs in lostNs) it.copy(hasFace = false, yawSin = null, pitchSin = null) else it
        }

        val report = evaluateTakeQuality(CaptureScenario.CHEEK_PUFF, samples, policy)

        assertEquals(listOf(TakeQualityReason.FACE_LOST_OCCLUSION_PROXY.code), report.reasons)
        assertEquals(1, report.faceLossRuns)
        assertTrue(requireNotNull(report.longestFaceLossMs) > policy.maxFaceLossMs)
    }

    @Test
    fun scatteredSingleFrameLossLowersPresenceWithoutTheProxy() {
        val samples = take(CaptureScenario.NEUTRAL).mapIndexed { index, sample ->
            if (sample.phase != CapturePhase.PRE_ROLL && index % EVERY_TENTH == 0) {
                sample.copy(hasFace = false, yawSin = null, pitchSin = null)
            } else {
                sample
            }
        }

        val report = evaluateTakeQuality(CaptureScenario.NEUTRAL, samples, policy)

        assertEquals(listOf(TakeQualityReason.FACE_PRESENT_FRACTION_LOW.code), report.reasons)
        assertTrue(report.faceLossRuns > 1)
        assertTrue(requireNotNull(report.longestFaceLossMs) <= policy.maxFaceLossMs)
    }

    @Test
    fun turnedAwayFaceIsSentBackUnlessTheScenarioAsksForIt() {
        fun turned(scenario: CaptureScenario) = take(scenario).mapIndexed { index, sample ->
            if (index % EVERY_FOURTH == 0) sample.copy(yawSin = TURNED_YAW_SIN) else sample
        }

        val smile = evaluateTakeQuality(CaptureScenario.SMILE, turned(CaptureScenario.SMILE), policy)
        val headTurn = evaluateTakeQuality(CaptureScenario.HEAD_TURN, turned(CaptureScenario.HEAD_TURN), policy)

        assertEquals(listOf(TakeQualityReason.FRONTAL_FRACTION_LOW.code), smile.reasons)
        assertEquals(TakeQualityVerdict.ACCEPT, headTurn.verdict)
        assertNull(headTurn.frontalFraction)
    }

    @Test
    fun unreadablePoseCountsAsNotFrontal() {
        val samples = take(CaptureScenario.NEUTRAL).map { it.copy(yawSin = null) }

        val report = evaluateTakeQuality(CaptureScenario.NEUTRAL, samples, policy)

        assertEquals(0.0, report.frontalFraction)
        assertEquals(listOf(TakeQualityReason.FRONTAL_FRACTION_LOW.code), report.reasons)
    }

    @Test
    fun goalDrivenTakeHasNoExpectedLength() {
        val samples = take(CaptureScenario.BLINK).filter { it.captureTimestampNs < BLINK_END_NS }

        val report = evaluateTakeQuality(CaptureScenario.BLINK, samples, policy)

        assertNull(report.expectedScoredDurationMs)
        assertEquals(TakeQualityVerdict.ACCEPT, report.verdict)
    }

    @Test
    fun takeWithoutScoredFramesIsSentBack() {
        val preRollOnly = take(CaptureScenario.NEUTRAL).filter { it.phase == CapturePhase.PRE_ROLL }

        val empty = evaluateTakeQuality(CaptureScenario.NEUTRAL, emptyList(), policy)
        val onlyPreRoll = evaluateTakeQuality(CaptureScenario.NEUTRAL, preRollOnly, policy)

        listOf(empty, onlyPreRoll).forEach { report ->
            assertEquals(TakeQualityVerdict.RETAKE, report.verdict)
            assertEquals(listOf(TakeQualityReason.NO_SCORED_FRAMES.code), report.reasons)
            assertEquals(0, report.scoredRecords)
            assertNull(report.measuredFps)
            assertNull(report.facePresentFraction)
        }
    }

    @Test
    fun repeatedTimestampIsRefusedInsteadOfTimed() {
        val samples = take(CaptureScenario.NEUTRAL).toMutableList()
        val middle = samples.size / 2
        samples[middle] = samples[middle].copy(captureTimestampNs = samples[middle - 1].captureTimestampNs)

        val report = evaluateTakeQuality(CaptureScenario.NEUTRAL, samples, policy)

        assertTrue(TakeQualityReason.NON_INCREASING_TIMESTAMPS.code in report.reasons)
        assertNull(report.measuredFps)
        assertNull(report.longestFrameGapMs)
    }

    @Test
    fun retakeOutcomeTakesTheExistingRetryPath() {
        val report = evaluateTakeQuality(
            CaptureScenario.NEUTRAL,
            take(CaptureScenario.NEUTRAL, frameNs = SLOW_FRAME_NS),
            policy,
        )

        val outcome = report.retakeOutcome(CaptureScenario.NEUTRAL)
        val receipt = assertNotNull(outcome.failure)

        assertEquals(CaptureFailureCategory.QUALITY_RETAKE.code, receipt.code)
        assertEquals(CaptureFailurePrimaryAction.RETRY_TAKE, receipt.toPresentation().primaryAction)
        assertEquals("quality_retake:low_frame_rate", outcome.reason)
        assertFailsWith<IllegalArgumentException> {
            evaluateTakeQuality(CaptureScenario.NEUTRAL, take(CaptureScenario.NEUTRAL), policy)
                .retakeOutcome(CaptureScenario.NEUTRAL)
        }
    }

    @Test
    fun collectorFeedsTheSameCheckAndKeepsOnlyScoredLuma() {
        val collector = TakeQualityCollector()
        val samples = take(CaptureScenario.NEUTRAL)
        samples.forEach { sample ->
            val transform = if (sample.hasFace) transform(requireNotNull(sample.yawSin)) else null
            collector.onResult(sample.captureTimestampNs, sample.phase, sample.hasFace, transform)
            collector.onFrameLuma(sample.phase, if (sample.phase == CapturePhase.PRE_ROLL) 10f else 120f)
        }

        assertEquals(
            evaluateTakeQuality(CaptureScenario.NEUTRAL, samples, policy),
            collector.report(CaptureScenario.NEUTRAL, policy),
        )
        assertTrue(collector.scoredLuma().all { it == 120f })
        assertEquals(samples.count { it.phase != CapturePhase.PRE_ROLL }, collector.scoredLuma().size)
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
        const val FRAME_NS = 33_333_333L
        const val SLOW_FRAME_NS = 66_666_666L
        const val PRE_ROLL_MS = 2_000L
        const val GAP_START_NS = 8_000_000_000L
        const val GAP_END_NS = 8_400_000_000L
        const val BLINK_END_NS = 9_000_000_000L
        const val EVERY_TENTH = 10
        const val EVERY_FOURTH = 4
        const val TURNED_YAW_SIN = 0.6f

        fun scoredMs(scenario: CaptureScenario): Long =
            TakeScript(scenario).spans.filter { it.phase != CapturePhase.PRE_ROLL }.sumOf { it.durationMs }

        /** A frontal face at a steady rate over the whole script, phases from the production timeline. */
        fun take(scenario: CaptureScenario, frameNs: Long = FRAME_NS): List<TakeFrameSample> {
            val script = TakeScript(scenario)
            val endNs = script.totalMs * NS_PER_MS
            return generateSequence(0L) { it + frameNs }.takeWhile { it < endNs }.map { ns ->
                TakeFrameSample(
                    captureTimestampNs = ns,
                    phase = requireNotNull(script.phaseAt(ns / NS_PER_MS)),
                    hasFace = true,
                    yawSin = 0f,
                    pitchSin = 0f,
                )
            }.toList()
        }

        fun transform(yawSin: Float): FloatArray =
            floatArrayOf(1f, 0f, yawSin, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
    }
}
