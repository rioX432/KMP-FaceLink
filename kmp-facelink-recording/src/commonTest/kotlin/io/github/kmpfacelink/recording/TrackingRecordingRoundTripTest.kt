package io.github.kmpfacelink.recording

import io.github.kmpfacelink.model.BlendShape
import io.github.kmpfacelink.model.FaceTrackingData
import io.github.kmpfacelink.model.HeadTransform
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Record -> session -> replay contract of the extracted recording module.
 *
 * The recording format is the in-memory [TrackingSession]: an ordered list of the original
 * [FaceTrackingData] values. Playback timing is the difference between consecutive frame
 * timestamps divided by the speed, with a 1 ms floor for positive intervals and no delay for
 * zero or negative intervals. These tests pin that behavior on virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrackingRecordingRoundTripTest {

    // --- Golden roundtrip ---

    @Test
    fun recordThenReplayReproducesFramesAndIntervals() = runTest {
        val recorder = TrackingRecorder()
        recorder.start()
        GOLDEN_FRAMES.asFlow().record(recorder).toList()
        val session = recorder.stop()

        val played = session.play().timed(this)

        assertEquals(GOLDEN_FRAMES, session.frames)
        assertEquals(GOLDEN_FRAMES, played.map { it.second })
        assertEquals(listOf(0L, 33L, 66L, 100L), played.map { it.first })
        assertEquals(100L, session.durationMs)
        assertEquals(GOLDEN_FRAMES.first().timestampMs, session.startTimestampMs)
        assertEquals(GOLDEN_FRAMES.last().timestampMs, session.endTimestampMs)
    }

    @Test
    fun missingTrackingDataStaysMissingAfterReplay() = runTest {
        val sparse = trackedFrame(10L, mapOf(BlendShape.JAW_OPEN to 0.4f))
        val withoutLandmarks = trackedFrame(20L, emptyMap())
        val session = TrackingSession(listOf(sparse, withoutLandmarks))

        val played = session.play().toList()

        assertEquals(setOf(BlendShape.JAW_OPEN), played[0].blendShapes.keys)
        assertFalse(BlendShape.EYE_BLINK_LEFT in played[0].blendShapes)
        assertTrue(played[1].blendShapes.isEmpty())
        assertEquals(null, played[1].landmarks)
        assertEquals(null, played[1].gazeData)
    }

    // --- Timing semantics ---

    @Test
    fun speedScalesIntervalsWithOneMillisecondFloor() = runTest {
        val session = TrackingSession(listOf(trackedFrame(0L), trackedFrame(100L), trackedFrame(101L)))

        val played = session.play(speed = 2f).timed(this)

        // 100 ms / 2 = 50 ms; 1 ms / 2 = 0.5 ms, truncated to 0 and raised to the 1 ms floor.
        assertEquals(listOf(0L, 50L, 51L), played.map { it.first })
    }

    @Test
    fun nonIncreasingTimestampsReplayWithoutDelayAndInRecordedOrder() = runTest {
        val frames = listOf(trackedFrame(50L), trackedFrame(50L), trackedFrame(20L), trackedFrame(70L))
        val session = TrackingSession(frames)

        val played = session.play().timed(this)

        assertEquals(frames, played.map { it.second })
        assertEquals(listOf(0L, 0L, 0L, 50L), played.map { it.first })
        assertEquals(20L, session.durationMs)
    }

    @Test
    fun loopRestartsWithoutDelayAfterTheLastFrame() = runTest {
        val session = TrackingSession(listOf(trackedFrame(0L), trackedFrame(40L)))

        val played = session.play(loop = true).take(LOOPED_EMISSIONS).timed(this)

        assertEquals(listOf(0L, 40L, 0L, 40L, 0L), played.map { it.second.timestampMs })
        assertEquals(listOf(0L, 40L, 40L, 80L, 80L), played.map { it.first })
    }

    // --- Empty sessions ---

    @Test
    fun emptySessionReplaysNothingEvenWhenLooping() = runTest {
        val session = TrackingRecorder().stop()

        assertTrue(session.isEmpty)
        assertTrue(session.play(loop = true).toList().isEmpty())
        assertEquals(0L, session.startTimestampMs)
        assertEquals(0L, session.endTimestampMs)
    }

    // --- Start / stop / reset ---

    @Test
    fun startDiscardsThePreviousRecording() = runTest {
        val recorder = TrackingRecorder()
        recorder.start()
        recorder.record(trackedFrame(0L))
        val first = recorder.stop()

        recorder.start()
        recorder.record(trackedFrame(500L))
        val second = recorder.stop()

        assertEquals(listOf(0L), first.frames.map { it.timestampMs })
        assertEquals(listOf(500L), second.frames.map { it.timestampMs })
    }

    @Test
    fun framesAfterStopAreIgnoredAndTheSessionIsASnapshot() = runTest {
        val recorder = TrackingRecorder()
        recorder.start()
        recorder.record(trackedFrame(0L))
        val session = recorder.stop()

        recorder.record(trackedFrame(10L))

        assertFalse(recorder.isRecording)
        assertEquals(1, recorder.currentFrameCount)
        assertEquals(1, session.frameCount)
    }

    @Test
    fun clearKeepsRecordingAndOnlyDropsEarlierFrames() = runTest {
        val recorder = TrackingRecorder()
        recorder.start()
        recorder.record(trackedFrame(0L))
        recorder.clear()
        recorder.record(trackedFrame(10L))

        assertTrue(recorder.isRecording)
        assertEquals(listOf(10L), recorder.stop().frames.map { it.timestampMs })
    }

    // --- Capacity limits ---

    @Test
    fun capacityCountsOnlyAcceptedFrames() = runTest {
        val recorder = TrackingRecorder(maxFrames = 2)
        recorder.start()
        recorder.record(FaceTrackingData.notTracking(0L))
        recorder.record(trackedFrame(10L))
        recorder.record(FaceTrackingData.notTracking(20L))
        recorder.record(trackedFrame(30L))
        recorder.record(trackedFrame(40L))

        assertEquals(listOf(10L, 30L), recorder.stop().frames.map { it.timestampMs })
    }

    @Test
    fun zeroCapacityMeansUnlimited() = runTest {
        val recorder = TrackingRecorder(maxFrames = 0)
        recorder.start()
        repeat(UNLIMITED_FRAMES) { recorder.record(trackedFrame(it.toLong())) }

        assertEquals(UNLIMITED_FRAMES, recorder.stop().frameCount)
    }

    // --- Invalid payloads ---

    @Test
    fun notTrackingFramesAreNeverRecorded() = runTest {
        val recorder = TrackingRecorder()
        recorder.start()
        recorder.record(FaceTrackingData.notTracking(0L))
        recorder.record(FaceTrackingData.notTracking(10L))

        val session = recorder.stop()

        assertTrue(session.isEmpty)
        assertEquals(0f, session.averageFps)
    }

    // --- Cancellation ---

    @Test
    fun cancellingPlaybackStopsFurtherEmissions() = runTest {
        val session = TrackingSession(listOf(trackedFrame(0L), trackedFrame(100L), trackedFrame(200L)))
        val emitted = mutableListOf<Long>()

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            session.play().collect { emitted += it.timestampMs }
        }
        advanceTimeBy(CANCEL_AFTER_MS)
        runCurrent()
        job.cancel()
        advanceTimeBy(AFTER_CANCEL_MS)

        assertEquals(listOf(0L, 100L), emitted)
    }

    @Test
    fun cancellingARecordedFlowKeepsFramesSeenSoFarAndLeavesTheRecorderRunning() = runTest {
        val recorder = TrackingRecorder()
        recorder.start()
        val source = TrackingSession(listOf(trackedFrame(0L), trackedFrame(100L), trackedFrame(200L)))

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            source.play().record(recorder).collect { }
        }
        advanceTimeBy(CANCEL_AFTER_MS)
        runCurrent()
        job.cancel()
        advanceTimeBy(AFTER_CANCEL_MS)

        assertTrue(recorder.isRecording)
        assertEquals(listOf(0L, 100L), recorder.stop().frames.map { it.timestampMs })
    }

    // --- Helpers ---

    private suspend fun Flow<FaceTrackingData>.timed(
        scope: TestScope,
    ): List<Pair<Long, FaceTrackingData>> {
        val start = scope.testScheduler.currentTime
        val out = mutableListOf<Pair<Long, FaceTrackingData>>()
        collect { out += (scope.testScheduler.currentTime - start) to it }
        return out
    }

    private companion object {
        const val LOOPED_EMISSIONS = 5
        const val UNLIMITED_FRAMES = 1_000
        const val CANCEL_AFTER_MS = 150L
        const val AFTER_CANCEL_MS = 1_000L

        val GOLDEN_FRAMES = listOf(
            trackedFrame(1_000L, mapOf(BlendShape.JAW_OPEN to 0.25f, BlendShape.EYE_BLINK_LEFT to 0f)),
            trackedFrame(1_033L, mapOf(BlendShape.JAW_OPEN to 0.5f)),
            trackedFrame(1_066L, emptyMap(), HeadTransform(pitch = 5f, yaw = -10f, roll = 2f)),
            trackedFrame(1_100L, mapOf(BlendShape.MOUTH_SMILE_LEFT to 1f)),
        )

        fun trackedFrame(
            timestampMs: Long,
            blendShapes: Map<BlendShape, Float> = mapOf(BlendShape.JAW_OPEN to 0f),
            headTransform: HeadTransform = HeadTransform(),
        ): FaceTrackingData = FaceTrackingData(
            blendShapes = blendShapes,
            headTransform = headTransform,
            timestampMs = timestampMs,
            isTracking = true,
        )
    }
}
