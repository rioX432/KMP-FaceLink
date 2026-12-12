@file:OptIn(ExperimentalFaceLinkApi::class, ExperimentalCoroutinesApi::class)

package io.github.kmpfacelink.sample.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessingConfig
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.ExperimentalPacketStatus
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.experimental.ExperimentalTemporalAlgorithm
import io.github.kmpfacelink.experimental.experimentalFacePackets
import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.FaceTrackingData
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExperimentalSampleSessionTest {
    /** Counts lifecycle calls and creates a fresh replaying flow per source, like a new tracker would. */
    private class Sources {
        val created = mutableListOf<MutableSharedFlow<FaceTrackingData>>()
        var starts = 0
        var stops = 0
        var releases = 0
        val latest get() = created.last()

        fun create(frames: Flow<FaceTrackingData>? = null) = DiagnosticSource(
            tracker = null,
            frames = frames ?: MutableSharedFlow<FaceTrackingData>(replay = 1, extraBufferCapacity = 16)
                .also { created += it },
            start = { starts++ },
            stop = { stops++ },
            release = { releases++ },
        )
    }

    private fun session(scope: CoroutineScope, sources: Sources, frames: Flow<FaceTrackingData>? = null) =
        ExperimentalSampleSession(scope = scope, createSource = { sources.create(frames) })

    private suspend fun TestScope.enrollAndApply(session: ExperimentalSampleSession, sources: Sources) {
        val replay = sources.latest
        repeat(6) { replay.emit(syntheticFrame(it + 1L, left = 0.1f)); advanceUntilIdle() }
        session.beginNeutral()
        repeat(6) { replay.emit(syntheticFrame(10L + it, left = 0.1f)); advanceUntilIdle() }
        session.finishNeutral()
        session.beginActivation(EnrollmentChannel.BLINK_LEFT)
        repeat(6) { replay.emit(syntheticFrame(20L + it, left = 0.9f)); advanceUntilIdle() }
        session.finishActivation()
        session.finishProfile()
        session.applyProfile()
        advanceUntilIdle()
    }

    @Test
    fun oneCollectorDrivesRowsAndReadinessFromTheSamePacket() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.start()
        advanceUntilIdle()
        sources.latest.emit(syntheticFrame(1, left = 0.4f, jaw = 0.6f))
        advanceUntilIdle()
        val frame = assertNotNull(session.frame.value)
        assertEquals(0.4f, frame.rows.first { it.channel == EnrollmentChannel.BLINK_LEFT }.raw)
        assertEquals(0.6f, frame.rows.first { it.channel == EnrollmentChannel.JAW_OPEN }.raw)
        assertTrue(frame.sourceSummary.isNotBlank())
        assertEquals(frame.packet.processing.temporalAlgorithmId, frame.algorithmId)
        session.release()
    }

    @Test
    fun shadowTrialShowsTheTimestampSmoothedValueWithoutCalibration() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.configure(SessionSettings(temporal = ExperimentalTemporalAlgorithm.TIMESTAMP_CATEGORY_V1))
        session.start()
        advanceUntilIdle()
        sources.latest.emit(syntheticFrame(1_000, jaw = 0.0f))
        advanceUntilIdle()
        sources.latest.emit(syntheticFrame(1_100, jaw = 1.0f))
        advanceUntilIdle()
        val frame = assertNotNull(session.frame.value)
        assertEquals(ExperimentalProcessingMode.SHADOW, frame.packet.processing.mode)
        val jaw = frame.rows.first { it.channel == EnrollmentChannel.JAW_OPEN }
        val processed = assertNotNull(frame.packet.processedBlendShapes)[BlendShape.JAW_OPEN]
        assertEquals(processed, jaw.trial, "trial must be the packet's final processed value")
        val trial = assertNotNull(jaw.trial)
        assertTrue(trial > 0f && trial < 1f, "timestamp smoothing should move the trial between 0 and 1, was $trial")
        assertEquals(1.0f, jaw.raw)
        assertEquals(1.0f, jaw.published, "SHADOW publishes raw")
        assertNull(jaw.candidate, "no calibration profile means no candidate")
        assertNull(jaw.candidateReadiness)
        assertNull(jaw.candidateProducerId)
        session.release()
    }

    @Test
    fun trialAndCandidateStayDistinctAfterAProfileIsApplied() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.configure(SessionSettings(temporal = ExperimentalTemporalAlgorithm.TIMESTAMP_CATEGORY_V1))
        session.start()
        advanceUntilIdle()
        enrollAndApply(session, sources)
        assertEquals(EnrollmentState.Applied, session.enrollmentSnapshot.state)
        sources.latest.emit(syntheticFrame(100, left = 0.1f))
        advanceUntilIdle()
        sources.latest.emit(syntheticFrame(200, left = 0.9f))
        advanceUntilIdle()
        val frame = assertNotNull(session.frame.value)
        val blink = frame.rows.first { it.channel == EnrollmentChannel.BLINK_LEFT }
        val alternative = assertNotNull(
            frame.packet.candidateReceipt?.alternatives?.firstOrNull { it.proposedTarget == BlendShape.EYE_BLINK_LEFT },
        )
        assertEquals(alternative.value, blink.candidate)
        assertEquals(alternative.readiness, blink.candidateReadiness)
        assertEquals(alternative.producerId, blink.candidateProducerId)
        assertEquals(frame.packet.processedBlendShapes?.get(BlendShape.EYE_BLINK_LEFT), blink.trial)
        assertEquals(0.9f, blink.published, "SHADOW publishes raw even with a profile")
        session.release()
    }

    @Test
    fun rowsAreEmptyForPacketsThatWereNotAccepted() {
        val processor = ExperimentalFaceProcessor(
            ExperimentalFaceProcessingConfig("rows", ExperimentalProcessingMode.SHADOW),
        )
        processor.process(syntheticFrame(10))
        val duplicate = processor.process(syntheticFrame(10))
        assertEquals(ExperimentalPacketStatus.REJECTED_INPUT, duplicate.status)
        diagnosticRows(duplicate).forEach { row ->
            assertNull(row.raw)
            assertNull(row.trial)
            assertNull(row.candidate)
            assertNull(row.published)
        }
    }

    @Test
    fun reapplyCreatesANewRunWithoutStoppingTheSourceAndSkipsReplayedFrames() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.start()
        advanceUntilIdle()
        val firstRun = session.runId
        enrollAndApply(session, sources)
        assertEquals(firstRun + 1, session.runId)
        assertEquals(1, sources.starts)
        assertEquals(0, sources.stops)
        assertEquals(0, sources.releases)
        val seqBefore = session.frame.value!!.packet.observationSequence
        // The replay cache still holds the last frame, which the old collector already consumed.
        advanceUntilIdle()
        assertEquals(seqBefore, session.frame.value!!.packet.observationSequence)
        sources.latest.emit(syntheticFrame(30, left = 0.5f))
        advanceUntilIdle()
        val frame = session.frame.value!!
        assertEquals(session.runId, frame.runId)
        assertEquals(EnrollmentState.Applied, frame.enrollment.state)
        session.release()
    }

    @Test
    fun fullStopReleasesTheSourceDiscardsTheProfileAndReleaseHappensOnce() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.start()
        advanceUntilIdle()
        session.beginNeutral()
        repeat(6) { sources.latest.emit(syntheticFrame(it + 1L)); advanceUntilIdle() }
        session.stop()
        assertEquals(1, sources.stops)
        assertEquals(1, sources.releases)
        assertNull(session.frame.value)
        assertEquals(EnrollmentState.Idle, session.enrollmentSnapshot.state)
        session.release()
        session.release()
        assertEquals(1, sources.releases)
    }

    @Test
    fun startAfterStopCreatesANewSourceAndNeverReprocessesAReplayedFrame() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.start()
        advanceUntilIdle()
        sources.latest.emit(syntheticFrame(5))
        advanceUntilIdle()
        session.stop()
        session.start()
        advanceUntilIdle()
        assertEquals(2, sources.created.size)
        assertEquals(2, sources.starts)
        assertNull(session.frame.value, "a stale frame was processed by the new run")
        session.release()
    }

    @Test
    fun concurrentConfigureAndStopLeaveNoCollector() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.start()
        advanceUntilIdle()
        sources.latest.emit(syntheticFrame(1))
        advanceUntilIdle()
        launch { session.configure(SessionSettings(temporal = ExperimentalTemporalAlgorithm.TIMESTAMP_CATEGORY_V1)) }
        launch { session.stop() }
        advanceUntilIdle()
        assertNull(session.frame.value)
        sources.latest.emit(syntheticFrame(50))
        advanceUntilIdle()
        assertNull(session.frame.value, "a collector survived Stop")
        session.release()
    }

    @Test
    fun collectorExceptionDoesNotEscapeAndStopsTheSourceUntilAnExplicitStart() = runTest(StandardTestDispatcher()) {
        val escaped = mutableListOf<Throwable>()
        val host = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, e -> escaped += e },
        )
        val sources = Sources()
        val failing = flow<FaceTrackingData> {
            emit(syntheticFrame(1))
            throw IllegalStateException("producer failure stand-in")
        }
        val session = session(host, sources, failing)
        session.start()
        advanceUntilIdle()
        assertTrue(escaped.isEmpty(), "exception reached the host scope's uncaught handler")
        assertEquals("producer failure stand-in", session.error.value)
        assertFalse(session.running.value)
        assertEquals(1, sources.stops)
        assertEquals(1, sources.releases)
        session.start()
        assertNull(session.error.value)
        advanceUntilIdle()
        session.release()
    }

    @Test
    fun epochChangeAfterApplyDropsTheProfileAndRecovers() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.start()
        advanceUntilIdle()
        enrollAndApply(session, sources)
        assertEquals(EnrollmentState.Applied, session.enrollmentSnapshot.state)
        val epoch2 = syntheticEpoch(epochId = 2u)
        repeat(3) { sources.latest.emit(syntheticFrame(40L + it, epoch = epoch2)); advanceUntilIdle() }
        assertFalse(session.enrollmentSnapshot.profileActive, "profile should be dropped after an epoch change")
        assertEquals(ExperimentalPacketStatus.ACCEPTED, session.frame.value!!.packet.status)
        session.release()
    }

    @Test
    fun closeIsSynchronousAndReleasesTheSourceOnce() = runTest(StandardTestDispatcher()) {
        val sources = Sources()
        val session = session(this, sources)
        session.start()
        advanceUntilIdle()
        session.close()
        assertEquals(1, sources.releases)
        assertFalse(session.running.value)
        session.close()
        assertEquals(1, sources.releases)
    }

    @Test
    fun twoIndependentCollectionsKeepSeparateProcessorState() = runTest {
        val frames = flowOf(syntheticFrame(1), syntheticFrame(2), syntheticFrame(3))
        val factory = {
            ExperimentalFaceProcessor(ExperimentalFaceProcessingConfig("c", ExperimentalProcessingMode.BASELINE))
        }
        val a = frames.experimentalFacePackets(factory).first()
        val second = frames.experimentalFacePackets(factory).first()
        assertEquals(a.observationSequence, second.observationSequence)
    }
}
