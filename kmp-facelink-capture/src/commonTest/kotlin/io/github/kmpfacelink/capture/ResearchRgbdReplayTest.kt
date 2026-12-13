package io.github.kmpfacelink.capture

import io.github.kmpfacelink.capture.ResearchRgbdFixtures.DEPTH_PERIOD_NS
import io.github.kmpfacelink.capture.ResearchRgbdFixtures.RGB_PERIOD_NS
import io.github.kmpfacelink.model.BlendShape
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResearchRgbdReplayTest {

    @Test
    fun `mismatched cadence pairs each depth frame once and reports the rest as missing`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store, rgbCount = 6, depthCount = 3)
        val take = ResearchRgbdFixtures.openTake(store)
        val policy = assertNotNull(ResearchAlignmentPolicy.fromMeasuredClocks(take))
        assertEquals(RGB_PERIOD_NS / 2, policy.toleranceNs)

        val result = ResearchRgbdReplay().replay(take, policy)
        val report = result.report
        assertEquals(RGB_PERIOD_NS, report.rgbMedianPeriodNs)
        assertEquals(DEPTH_PERIOD_NS, report.depthMedianPeriodNs)
        assertEquals(3, report.matchedPairs)
        assertEquals(3, report.rgbWithoutDepth)
        assertEquals(0, report.depthUnmatched)
        assertEquals(listOf(0L, null, 1L, null, 2L, null), result.frames.map { it.depthSeq })
        // Missing depth stays missing: no frame gains a depth partner it was not captured with.
        assertEquals(3, report.exclusions[ResearchPairExclusion.NO_DEPTH_WITHIN_TOLERANCE])
    }

    @Test
    fun `absent depth yields no measured tolerance and an explicit policy reports every frame missing`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store, depthCount = 0)
        val take = ResearchRgbdFixtures.openTake(store)
        assertNull(ResearchAlignmentPolicy.fromMeasuredClocks(take))

        var candidateCalls = 0
        val replay = ResearchRgbdReplay(rgbdCandidate = { _, _ ->
            candidateCalls++
            emptyMap()
        })
        val report = replay.replay(take, ResearchAlignmentPolicy(1_000_000L, "EXPLICIT_TEST_POLICY")).report
        assertEquals(6, report.rgbWithoutDepth)
        assertEquals(0, report.matchedPairs)
        assertEquals(0, candidateCalls)
        assertEquals(0, report.streams.getValue(ResearchReplayStream.RGBD_CANDIDATE).framesOffered)
    }

    @Test
    fun `timestamp shift beyond tolerance matches nothing while a small shift still matches`() {
        val beyond = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(beyond, depthShiftNs = 20_000_000L)
        val shiftedTake = ResearchRgbdFixtures.openTake(beyond)
        val policy = ResearchAlignmentPolicy(RGB_PERIOD_NS / 2, ResearchAlignmentPolicy.MEASURED_HALF_PERIOD)
        val shifted = ResearchRgbdReplay().replay(shiftedTake, policy).report
        // 20 ms after frame 2k is 13.3 ms before frame 2k+1: within tolerance of the next RGB frame.
        assertEquals(3, shifted.matchedPairs)
        assertEquals(
            listOf(null, 0L, null, 1L, null, 2L),
            ResearchRgbdReplay().replay(shiftedTake, policy).frames.map { it.depthSeq }
        )

        val strict = ResearchRgbdReplay().replay(
            shiftedTake,
            ResearchAlignmentPolicy(5_000_000L, "EXPLICIT_TEST_POLICY")
        ).report
        assertEquals(0, strict.matchedPairs)
        assertEquals(3, strict.depthUnmatched)
        assertEquals(6, strict.rgbWithoutDepth)

        val small = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(small, depthShiftNs = 4_000_000L)
        val smallReport = ResearchRgbdReplay().replay(
            ResearchRgbdFixtures.openTake(small),
            ResearchAlignmentPolicy(5_000_000L, "EXPLICIT_TEST_POLICY")
        ).report
        assertEquals(3, smallReport.matchedPairs)
    }

    @Test
    fun `mirror mismatch and unregistered depth are excluded from the RGB-D candidate`() {
        val mirrored = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(mirrored, depthMirrored = true)
        var calls = 0
        val replay = ResearchRgbdReplay(rgbdCandidate = { _, _ ->
            calls++
            mapOf(BlendShape.JAW_OPEN to 0.5f)
        })
        val policy = ResearchAlignmentPolicy(RGB_PERIOD_NS / 2, ResearchAlignmentPolicy.MEASURED_HALF_PERIOD)
        val mirrorReport = replay.replay(ResearchRgbdFixtures.openTake(mirrored), policy).report
        assertEquals(3, mirrorReport.exclusions[ResearchPairExclusion.MIRROR_MISMATCH])
        assertEquals(0, mirrorReport.matchedPairs)

        val unregistered = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(
            unregistered,
            registration = ResearchDepthRegistration.UNREGISTERED_WITH_EXTRINSICS
        )
        val unregisteredReport = replay.replay(ResearchRgbdFixtures.openTake(unregistered), policy).report
        assertEquals(3, unregisteredReport.exclusions[ResearchPairExclusion.REGISTRATION_UNREGISTERED])
        assertEquals(0, calls)
    }

    @Test
    fun `stored ARKit output and new RGB inference and RGB-D candidate are reported separately`() {
        val store = InMemoryResearchTakeStore()
        ResearchRgbdFixtures.publishTake(store) { seq ->
            when (seq) {
                0 -> ResearchArkitObservation(anchorPresent = false, isTracked = null, coefficients = emptyMap())
                1 -> ResearchArkitObservation(
                    anchorPresent = true,
                    isTracked = false,
                    coefficients = mapOf("jawOpen" to 0.1f)
                )
                else -> ResearchRgbdFixtures.trackedObservation(seq)
            }
        }
        val take = ResearchRgbdFixtures.openTake(store)
        val policy = assertNotNull(ResearchAlignmentPolicy.fromMeasuredClocks(take))

        val storedOnly = ResearchRgbdReplay().replay(take, policy).report
        assertEquals(
            ResearchStreamStatus.RUN,
            storedOnly.streams.getValue(ResearchReplayStream.STORED_ARKIT_OBSERVATION).status
        )
        assertEquals(
            ResearchStreamStatus.NOT_RUN,
            storedOnly.streams.getValue(ResearchReplayStream.NEW_RGB_INFERENCE).status
        )
        assertEquals(
            ResearchStreamStatus.NOT_RUN,
            storedOnly.streams.getValue(ResearchReplayStream.RGBD_CANDIDATE).status
        )
        assertEquals(1, storedOnly.anchorAbsent)
        assertEquals(1, storedOnly.anchorUntracked)
        assertEquals(4, storedOnly.anchorTracked)

        val rgbSeen = mutableListOf<Long>()
        val rgbdSeen = mutableListOf<Long>()
        val replay = ResearchRgbdReplay(
            rgbInference = { frame ->
                rgbSeen += frame.record.frameSeq
                if (frame.record.frameSeq == 3L) {
                    null
                } else {
                    mapOf(
                        BlendShape.JAW_OPEN to 0.2f
                    )
                }
            },
            rgbdCandidate = { frame, depth ->
                rgbdSeen += frame.record.frameSeq
                assertTrue(
                    depth.record.validPixelCount > 0
                )
                emptyMap()
            },
        )
        val result = replay.replay(take, policy)
        val streams = result.report.streams
        assertEquals(
            ResearchStreamSummary(ResearchStreamStatus.RUN, 6, 5, 1),
            streams.getValue(ResearchReplayStream.STORED_ARKIT_OBSERVATION)
        )
        assertEquals(
            ResearchStreamSummary(ResearchStreamStatus.RUN, 6, 5, 1),
            streams.getValue(ResearchReplayStream.NEW_RGB_INFERENCE)
        )
        assertEquals(
            ResearchStreamSummary(ResearchStreamStatus.RUN, 3, 3, 0),
            streams.getValue(ResearchReplayStream.RGBD_CANDIDATE)
        )
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L), rgbSeen)
        assertEquals(listOf(0L, 2L, 4L), rgbdSeen)
        val untracked = result.frames[1]
        assertEquals(false, untracked.isTracked)
        assertEquals(mapOf(BlendShape.JAW_OPEN to 0.1f), untracked.storedArkit)
        assertTrue(result.frames[0].storedArkit.isEmpty())
    }

    @Test
    fun `report carries measured submission overhead and late epoch counts`() {
        val store = InMemoryResearchTakeStore()
        val recorder = ResearchRgbdFixtures.recorder(store)
        recorder.acceptRgb(ResearchRgbdFixtures.EPOCH - 1, ResearchRgbdFixtures.rgbFrame(0))
        repeat(3) { recorder.acceptRgb(ResearchRgbdFixtures.EPOCH, ResearchRgbdFixtures.rgbFrame(it)) }
        recorder.finish(ResearchRgbdFixtures.COEFFICIENT_TAKE_SHA)
        val report = ResearchRgbdReplay().replay(
            ResearchRgbdFixtures.openTake(store),
            ResearchAlignmentPolicy(0L, "EXPLICIT_TEST_POLICY"),
        ).report
        assertEquals(1, report.lateEpochRejected)
        assertEquals(2_001_000L, report.medianSubmissionOverheadNs)
        assertEquals(2_002_000L, report.maxSubmissionOverheadNs)
    }
}
