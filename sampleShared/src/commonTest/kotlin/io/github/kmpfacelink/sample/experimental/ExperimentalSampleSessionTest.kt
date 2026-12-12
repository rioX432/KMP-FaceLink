@file:OptIn(ExperimentalFaceLinkApi::class, ExperimentalCoroutinesApi::class)

package io.github.kmpfacelink.sample.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessingConfig
import io.github.kmpfacelink.experimental.ExperimentalFaceProcessor
import io.github.kmpfacelink.experimental.ExperimentalProcessingMode
import io.github.kmpfacelink.experimental.experimentalFacePackets
import io.github.kmpfacelink.model.FaceTrackingData
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExperimentalSampleSessionTest {
    private class Source {
        val cache = MutableStateFlow<FaceTrackingData?>(null)
        var starts = 0
        var stops = 0
        var releases = 0
    }

    // Mimics the Android tracker: a replay cache of one, so a new collector sees the last frame again.
    private fun TestScope.session(source: Source, replay: MutableSharedFlow<FaceTrackingData>): ExperimentalSampleSession =
        ExperimentalSampleSession(
            scope = this,
            frames = replay,
            startSource = { source.starts++ },
            stopSource = { source.stops++ },
            releaseSource = { source.releases++ },
        )

    private fun newReplay() = MutableSharedFlow<FaceTrackingData>(replay = 1, extraBufferCapacity = 16)

    @Test
    fun oneCollectorDrivesRowsAndReadinessFromTheSamePacket() = runTest(StandardTestDispatcher()) {
        val replay = newReplay()
        val session = session(Source(), replay)
        session.start()
        advanceUntilIdle()
        replay.emit(syntheticFrame(1, left = 0.4f, jaw = 0.6f))
        advanceUntilIdle()
        val frame = assertNotNull(session.frame.value)
        assertEquals(0.4f, frame.rows.first { it.channel == EnrollmentChannel.BLINK_LEFT }.raw)
        assertEquals(0.6f, frame.rows.first { it.channel == EnrollmentChannel.JAW_OPEN }.raw)
        assertTrue(frame.sourceSummary.isNotBlank())
        assertEquals(frame.packet.processing.temporalAlgorithmId, frame.algorithmId)
        session.release()
    }

    @Test
    fun reapplyCreatesANewRunWithoutStoppingTheSourceAndSkipsReplayedFrames() = runTest(StandardTestDispatcher()) {
        val replay = newReplay()
        val source = Source()
        val session = session(source, replay)
        session.start()
        advanceUntilIdle()
        repeat(6) { replay.emit(syntheticFrame(it + 1L, left = 0.1f)); advanceUntilIdle() }
        val firstRun = session.runId
        session.beginNeutral()
        repeat(6) { replay.emit(syntheticFrame(10L + it, left = 0.1f)); advanceUntilIdle() }
        session.finishNeutral()
        session.beginActivation(EnrollmentChannel.BLINK_LEFT)
        repeat(6) { replay.emit(syntheticFrame(20L + it, left = 0.9f)); advanceUntilIdle() }
        session.finishActivation()
        session.finishProfile()
        val seqBefore = session.frame.value!!.packet.observationSequence
        session.applyProfile()
        advanceUntilIdle()
        assertEquals(firstRun + 1, session.runId)
        assertEquals(1, source.starts)
        assertEquals(0, source.stops)
        assertEquals(0, source.releases)
        // The replay cache still holds timestamp 25, which the old collector already consumed.
        assertEquals(seqBefore, session.frame.value!!.packet.observationSequence)
        replay.emit(syntheticFrame(30, left = 0.5f))
        advanceUntilIdle()
        val frame = session.frame.value!!
        assertEquals(session.runId, frame.runId)
        assertEquals(EnrollmentState.Applied, frame.enrollment.state)
        session.release()
    }

    @Test
    fun fullStopDiscardsTheProfileAndReleaseHappensOnce() = runTest(StandardTestDispatcher()) {
        val replay = newReplay()
        val source = Source()
        val session = session(source, replay)
        session.start()
        advanceUntilIdle()
        session.beginNeutral()
        repeat(6) { replay.emit(syntheticFrame(it + 1L)); advanceUntilIdle() }
        session.stop()
        assertEquals(1, source.stops)
        assertNull(session.frame.value)
        assertEquals(EnrollmentState.Idle, session.enrollmentSnapshot.state)
        session.release()
        session.release()
        assertEquals(1, source.releases)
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
