package io.github.kmpfacelink.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Fake-detector sequences for the independent-camera frame ownership contract (#982 R01).
 *
 * [FakeBuffer] models an MPImage-backed bitmap whose native ownership is tracked: the fake detector holds it from
 * submission until it delivers (or drops) the frame. [OwnershipAwarePool] fails the test if a buffer that native code
 * still owns is returned for reuse, or if any buffer is ended twice.
 */
class FrameLeaseRegistryTest {

    @Test
    fun lateResultForOlderFrameReleasesOnlyItsOwnBuffer() {
        val harness = Harness()
        val a = harness.submit(id = 1, timestampMs = 10)
        val b = harness.submit(id = 2, timestampMs = 20)

        harness.detector.deliver(a.timestampMs)

        assertEquals(listOf(1 to FrameLeaseOutcome.COMPLETED), harness.pool.endings)
        assertSame(harness.buffer(2), harness.registry.peek(b.timestampMs))
        assertEquals(1, harness.registry.stats().outstanding)
    }

    @Test
    fun legacySingleReferenceRecyclesTheNewerFrameOnALateResult() {
        val legacy = LegacySingleReferenceHelper()
        val a = FakeBuffer(1)
        val b = FakeBuffer(2)
        legacy.dispatch(a)
        legacy.dispatch(b)

        val returned = legacy.returnAfterResult()

        // The old helper hands B back to the pool while B is still in flight: the bug the registry removes.
        assertSame(b, returned)
    }

    @Test
    fun duplicateCallbackIsIgnoredAndReleasesOnce() {
        val harness = Harness()
        val a = harness.submit(id = 1, timestampMs = 10)

        harness.detector.deliver(a.timestampMs)
        val duplicate = harness.registry.complete(a.timestampMs)

        assertFalse(duplicate)
        assertEquals(listOf(1 to FrameLeaseOutcome.COMPLETED), harness.pool.endings)
        assertEquals(1L, harness.registry.stats().unmatchedCallbacks)
    }

    @Test
    fun synchronousSubmitExceptionEndsTheLeaseWithoutReuse() {
        val harness = Harness()
        harness.detector.throwOnNextSubmit = true

        val lease = harness.submit(id = 1, timestampMs = 10)
        val lateCallback = harness.registry.complete(lease.timestampMs)

        assertEquals(listOf(1 to FrameLeaseOutcome.FAILED), harness.pool.endings)
        assertTrue(harness.pool.reused.isEmpty())
        assertFalse(lateCallback)
    }

    @Test
    fun nonIncreasingTimestampIsSkippedBeforeSubmission() {
        val harness = Harness()
        harness.submit(id = 1, timestampMs = 10)

        val collision = harness.registry.submit(harness.buffer(2), timestampMs = 10)

        assertNull(collision)
        assertEquals(listOf(2 to FrameLeaseOutcome.SKIPPED), harness.pool.endings)
        assertEquals(listOf(2), harness.pool.reused.map { it.id })
    }

    @Test
    fun submissionWithoutSessionIsSkipped() {
        val pool = OwnershipAwarePool()
        val registry = FrameLeaseRegistry<FakeBuffer>(MAX_OUTSTANDING, pool::onEnded)

        val lease = registry.submit(FakeBuffer(1), timestampMs = 10)

        assertNull(lease)
        assertEquals(listOf(1 to FrameLeaseOutcome.SKIPPED), pool.endings)
    }

    @Test
    fun staleCallbackAfterStopAndRestartCannotReleaseTheNewSessionFrame() {
        val harness = Harness()
        val old = harness.submit(id = 1, timestampMs = 10)
        harness.detector.stop()
        harness.registry.terminateSession()
        val newSession = harness.registry.startSession()
        val fresh = harness.submit(id = 2, timestampMs = 20)

        val stale = harness.registry.complete(old.timestampMs)

        assertFalse(stale)
        assertNotEquals(old.sessionId, fresh.sessionId)
        assertEquals(newSession, fresh.sessionId)
        assertEquals(listOf(1 to FrameLeaseOutcome.TERMINATED), harness.pool.endings)
        assertSame(harness.buffer(2), harness.registry.peek(fresh.timestampMs))
    }

    @Test
    fun teardownWithOutstandingNativeOwnershipNeverRecyclesTheBuffer() {
        val harness = Harness()
        harness.submit(id = 1, timestampMs = 10)
        harness.submit(id = 2, timestampMs = 20)

        harness.registry.terminateSession()
        harness.registry.terminateSession()

        assertEquals(
            listOf(1 to FrameLeaseOutcome.TERMINATED, 2 to FrameLeaseOutcome.TERMINATED),
            harness.pool.endings,
        )
        assertTrue(harness.pool.reused.isEmpty())
        assertEquals(0, harness.registry.stats().outstanding)
        assertNull(harness.registry.activeSessionId)
    }

    @Test
    fun newerResultSupersedesOlderFramesDroppedByFlowControl() {
        val harness = Harness()
        harness.submit(id = 1, timestampMs = 10)
        val b = harness.submit(id = 2, timestampMs = 20)

        harness.detector.deliver(b.timestampMs)

        assertEquals(
            listOf(2 to FrameLeaseOutcome.COMPLETED, 1 to FrameLeaseOutcome.SUPERSEDED),
            harness.pool.endings,
        )
        assertEquals(listOf(2), harness.pool.reused.map { it.id })
    }

    @Test
    fun sustainedMissingCallbacksKeepRetainedBuffersBounded() {
        val harness = Harness()

        repeat(OVERLOAD_FRAMES) { index -> harness.submit(id = index, timestampMs = index + 1L) }

        val stats = harness.registry.stats()
        assertEquals(MAX_OUTSTANDING, stats.outstanding)
        assertEquals((OVERLOAD_FRAMES - MAX_OUTSTANDING).toLong(), stats.evicted)
        assertEquals(OVERLOAD_FRAMES - MAX_OUTSTANDING, harness.pool.endings.size)
        assertTrue(harness.pool.reused.isEmpty())
    }

    @Test
    fun callbackBeforeSubmitReturnsStillReleasesExactlyOnce() {
        val harness = Harness()
        harness.detector.deliverSynchronously = true

        val lease = harness.submit(id = 1, timestampMs = 10)

        assertNull(harness.registry.stateOf(lease))
        assertEquals(listOf(1 to FrameLeaseOutcome.COMPLETED), harness.pool.endings)
    }

    @Test
    fun acceptedLeaseStaysOutstandingUntilItsCallback() {
        val harness = Harness()

        val lease = harness.submit(id = 1, timestampMs = 10)

        assertEquals(FrameLeaseState.ACCEPTED, harness.registry.stateOf(lease))
        assertTrue(harness.pool.endings.isEmpty())
    }

    @Test
    fun sequencesIncreaseAcrossSessions() {
        val harness = Harness()
        val first = harness.submit(id = 1, timestampMs = 10)
        harness.registry.startSession()

        val second = harness.submit(id = 2, timestampMs = 20)

        assertTrue(second.sequence > first.sequence)
        assertTrue(second.sessionId > first.sessionId)
    }

    @Test
    fun onlyTimestampsAdmittedInTheOpenSessionAreCurrent() {
        val harness = Harness()
        val old = harness.submit(id = 1, timestampMs = 10)
        harness.registry.startSession()
        val fresh = harness.submit(id = 2, timestampMs = 20)

        val oldIsCurrent = harness.registry.isCurrentSession(old.timestampMs)
        val freshIsCurrent = harness.registry.isCurrentSession(fresh.timestampMs)
        harness.registry.terminateSession()

        assertFalse(oldIsCurrent)
        assertTrue(freshIsCurrent)
        assertFalse(harness.registry.isCurrentSession(fresh.timestampMs))
    }

    private companion object {
        const val MAX_OUTSTANDING = 3
        const val OVERLOAD_FRAMES = 50
    }

    /** Stand-in for an MPImage-backed bitmap; [nativeOwned] is true while the fake detector may still read it. */
    private class FakeBuffer(val id: Int) {
        var nativeOwned = false
    }

    private class OwnershipAwarePool {
        val endings = mutableListOf<Pair<Int, FrameLeaseOutcome>>()
        val reused = mutableListOf<FakeBuffer>()
        private val ended = mutableSetOf<FakeBuffer>()

        fun onEnded(buffer: FakeBuffer, outcome: FrameLeaseOutcome) {
            check(ended.add(buffer)) { "buffer ${buffer.id} ended twice" }
            endings += buffer.id to outcome
            if (outcome.payloadReusable) {
                check(!buffer.nativeOwned) { "buffer ${buffer.id} reused while native code still owns it" }
                reused += buffer
            }
        }
    }

    /** Detector fake: holds buffers from submission until delivery and can throw or deliver synchronously. */
    private class FakeDetector(private val registry: FrameLeaseRegistry<FakeBuffer>) {
        var throwOnNextSubmit = false
        var deliverSynchronously = false
        private val inFlight = mutableMapOf<Long, FakeBuffer>()

        fun detectAsync(buffer: FakeBuffer, timestampMs: Long) {
            if (throwOnNextSubmit) {
                throwOnNextSubmit = false
                error("submit failed")
            }
            buffer.nativeOwned = true
            inFlight[timestampMs] = buffer
            if (deliverSynchronously) deliver(timestampMs)
        }

        fun deliver(timestampMs: Long) {
            inFlight.remove(timestampMs)?.nativeOwned = false
            // Frames older than the delivered one were dropped by flow control and are no longer referenced.
            inFlight.keys.filter { it < timestampMs }.forEach { inFlight.remove(it)?.nativeOwned = false }
            registry.complete(timestampMs)
        }

        fun stop() {
            inFlight.values.forEach { it.nativeOwned = false }
            inFlight.clear()
        }
    }

    private class Harness {
        val pool = OwnershipAwarePool()
        val registry = FrameLeaseRegistry<FakeBuffer>(MAX_OUTSTANDING, pool::onEnded)
        val detector = FakeDetector(registry)
        private val buffers = mutableMapOf<Int, FakeBuffer>()

        init {
            registry.startSession()
        }

        fun buffer(id: Int): FakeBuffer = buffers.getOrPut(id) { FakeBuffer(id) }

        /** Mirrors CameraPipelineHelper.dispatchDetection: admit, submit, then accept or fail. */
        fun submit(id: Int, timestampMs: Long): FrameLease {
            val lease = assertNotNull(registry.submit(buffer(id), timestampMs))
            try {
                detector.detectAsync(buffer(id), timestampMs)
                registry.accepted(lease)
            } catch (_: IllegalStateException) {
                registry.failed(lease)
            }
            return lease
        }
    }

    /** Model of the pre-fix independent path: one reference, cleared by any result without an identity check. */
    private class LegacySingleReferenceHelper {
        private var inFlight: FakeBuffer? = null

        fun dispatch(buffer: FakeBuffer) {
            inFlight = buffer
        }

        fun returnAfterResult(): FakeBuffer? = inFlight.also { inFlight = null }
    }
}
