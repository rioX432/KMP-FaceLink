package io.github.kmpfacelink.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Synthetic submission/callback sequences for the frame timing provenance contract (#986). */
class FrameTimingTest {

    private val elapsed = TrackingClockDomain(TrackingClockKind.ANDROID_ELAPSED_REALTIME)
    private val wall = TrackingClockDomain(TrackingClockKind.UNIX_WALL_CLOCK)
    private val vga = SubmittedInputGeometry(width = 640, height = 480, mirrored = true)
    private val hd = SubmittedInputGeometry(width = 1280, height = 720, mirrored = false)

    private fun ms(value: Long) = ClockInstant.fromMillis(elapsed, value)

    private fun FrameTimingSequencer.submitAt(
        submissionMs: Long,
        input: SubmittedInputGeometry = vga,
        capture: ClockInstant? = null,
    ): SubmittedFrameTiming = assertNotNull(submit(capture, ms(submissionMs), input))

    @Test
    fun equalMillisecondSubmissionsReceiveDistinctFrameIdentities() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }

        val a = sequencer.submitAt(100)
        val b = sequencer.submitAt(100)

        assertEquals(a.submission, b.submission)
        assertNotEquals(a.identity, b.identity)
        assertTrue(b.identity.sequence > a.identity.sequence)
    }

    @Test
    fun delayedCallbackStillResolvesToItsOwnSubmissionContext() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val store = SubmittedFrameTimingStore(capacity = 4)
        val a = sequencer.submitAt(100, input = vga).also { store.record(100, it) }
        sequencer.submitAt(133, input = hd).also { store.record(133, it) }

        // A's callback arrives after B was submitted with a different resolution.
        val resolvedA = assertNotNull(store.take(100))
        val outcome = sequencer.resolve(resolvedA, inferenceResult = ms(150))

        val record = assertIs<FrameResultOutcome.Accepted>(outcome).record
        assertEquals(a.identity, record.submitted.identity)
        assertEquals(vga, record.submitted.input)
    }

    @Test
    fun reorderedCallbackIsReportedOutOfOrderAndNotAccepted() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val a = sequencer.submitAt(100)
        val b = sequencer.submitAt(133)

        val first = sequencer.resolve(b, inferenceResult = ms(160))
        val late = sequencer.resolve(a, inferenceResult = ms(170))

        assertIs<FrameResultOutcome.Accepted>(first)
        assertEquals(FrameResultOutcome.OutOfOrder(b.identity), late)
    }

    @Test
    fun acceptedResultsAreMonotonicWithinTheDeclaredClockDomain() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val frames = (0 until 5).map { sequencer.submitAt(100L + it * 33) }

        val accepted = frames.map { sequencer.resolve(it, inferenceResult = ms(it.submission.toMillisFloor() + 20)) }
            .filterIsInstance<FrameResultOutcome.Accepted>()

        assertEquals(frames.size, accepted.size)
        accepted.zipWithNext().forEach { (earlier, later) ->
            val gap = assertNotNull(later.record.submitted.submission.nanosSince(earlier.record.submitted.submission))
            assertTrue(gap > 0)
        }
    }

    @Test
    fun restartMakesPreviousSessionResultsStaleEvenWithRepeatedTimestamps() {
        val sequencer = FrameTimingSequencer()
        sequencer.startSession()
        val old = sequencer.submitAt(100)
        sequencer.endSession()
        sequencer.startSession()
        val fresh = sequencer.submitAt(100)

        assertEquals(FrameResultOutcome.StaleSession, sequencer.resolve(old, inferenceResult = ms(120)))
        assertIs<FrameResultOutcome.Accepted>(sequencer.resolve(fresh, inferenceResult = ms(120)))
        assertNotEquals(old.identity, fresh.identity)
    }

    @Test
    fun endedSessionRefusesSubmissionsAndStalesInFlightResults() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val inFlight = sequencer.submitAt(100)

        sequencer.endSession()

        assertNull(sequencer.submit(capture = null, submission = ms(200), input = vga))
        assertEquals(FrameResultOutcome.StaleSession, sequencer.resolve(inFlight, inferenceResult = null))
    }

    @Test
    fun backwardsSubmissionOnMonotonicClockIsRefusedWithoutConsumingASequence() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val a = sequencer.submitAt(200)

        val backwards = sequencer.submit(capture = null, submission = ms(150), input = vga)
        val next = sequencer.submitAt(233)

        assertNull(backwards)
        assertEquals(a.identity.sequence + 1u, next.identity.sequence)
    }

    @Test
    fun wallClockStepBackIsAcceptedBecauseThatClockIsNotMonotonic() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        sequencer.submit(capture = null, submission = ClockInstant.fromMillis(wall, 200), input = vga)

        val stepped = sequencer.submit(capture = null, submission = ClockInstant.fromMillis(wall, 150), input = vga)

        assertNotNull(stepped)
    }

    @Test
    fun missingCaptureTimeStaysUnknownThroughResolution() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val frame = sequencer.submitAt(100, capture = null)

        val record = assertIs<FrameResultOutcome.Accepted>(sequencer.resolve(frame, inferenceResult = null)).record

        assertNull(record.submitted.capture)
        assertNull(record.inferenceResult)
        assertEquals(ms(100), record.submitted.submission)
    }

    @Test
    fun captureOnAnotherClockIsKeptButNotOrderedAgainstSubmission() {
        val sensor = TrackingClockDomain(TrackingClockKind.ANDROID_CAMERA_SENSOR_UNKNOWN_TIMEBASE, scope = "0")
        // A sensor timebase value larger than the submission value is legal: the clocks are unrelated.
        val capture = ClockInstant.fromMillis(sensor, 9_999_999)
        val sequencer = FrameTimingSequencer().also { it.startSession() }

        val frame = sequencer.submitAt(100, capture = capture)

        assertEquals(capture, frame.capture)
        assertNull(frame.submission.nanosSince(capture))
    }

    @Test
    fun captureAfterSubmissionOnTheSameMonotonicClockIsRejected() {
        val identity = FrameIdentity(sessionGeneration = 1u, sequence = 1u)

        assertFailsWith<IllegalArgumentException> {
            SubmittedFrameTiming(identity, capture = ms(200), submission = ms(100), input = vga)
        }
    }

    @Test
    fun resultBeforeSubmissionOnTheSameClockIsRejected() {
        val submitted = SubmittedFrameTiming(FrameIdentity(1u, 1u), capture = ms(90), submission = ms(100), input = vga)

        assertFailsWith<IllegalArgumentException> {
            FrameTimingRecord(submitted, inferenceResult = ms(95), emission = null)
        }
        assertFailsWith<IllegalArgumentException> {
            FrameTimingRecord(submitted, inferenceResult = ms(120), emission = ms(110))
        }
    }

    @Test
    fun inputGeometryRejectsEmptyFramesAndInvalidRotations() {
        assertFailsWith<IllegalArgumentException> { SubmittedInputGeometry(0, 480, mirrored = null) }
        assertFailsWith<IllegalArgumentException> {
            SubmittedInputGeometry(640, 480, mirrored = null, rotationDegrees = 45)
        }
    }

    @Test
    fun storeIsBoundedAndEvictsTheOldestEntry() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val store = SubmittedFrameTimingStore(capacity = 2)

        store.record(100, sequencer.submitAt(100))
        store.record(133, sequencer.submitAt(133))
        store.record(166, sequencer.submitAt(166))

        assertEquals(2, store.size())
        assertNull(store.take(100))
        assertNotNull(store.take(133))
    }

    @Test
    fun storeRefusesADuplicateKeyAndKeepsTheFirstContext() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val store = SubmittedFrameTimingStore(capacity = 4)
        val first = sequencer.submitAt(100, input = vga)

        store.record(100, first)
        val replaced = store.record(100, sequencer.submitAt(100, input = hd))

        assertEquals(false, replaced)
        assertEquals(first, store.take(100))
    }

    @Test
    fun cameraChangeKeepsEachFramesOwnGeometryAndMirrorFlag() {
        val sequencer = FrameTimingSequencer().also { it.startSession() }
        val store = SubmittedFrameTimingStore(capacity = 4)
        store.record(100, sequencer.submitAt(100, input = vga))
        store.record(133, sequencer.submitAt(133, input = hd))

        assertEquals(hd, store.take(133)?.input)
        assertEquals(vga, store.take(100)?.input)
    }
}
