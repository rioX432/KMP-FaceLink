package io.github.kmpfacelink.internal

import io.github.kmpfacelink.api.TrackingState
import io.github.kmpfacelink.model.ThermalPolicy
import io.github.kmpfacelink.model.ThermalState
import io.github.kmpfacelink.util.FrameThrottler
import io.github.kmpfacelink.util.ThermalMonitor
import io.github.kmpfacelink.util.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Stop/restart, registration and late-result contract for MediaPipe trackers (#982 R03 / #984).
 *
 * [FakePipelineTracker] mirrors the lifecycle of the Android `BaseMediaPipeTracker` and `CameraPipelineHelper`
 * (which cannot run on the JVM): start registers a shared-session consumer or opens an independent-path session and
 * then suspends on camera binding; stop and failed or cancelled starts unregister/terminate; release is idempotent;
 * result callbacks end their frame and are emitted only for the current session. Frame ownership uses the real
 * [SharedFrameFanout] and [FrameLeaseRegistry].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrackerLifecycleOwnershipTest {

    @Test
    fun repeatedStartStopCyclesDoNotAccumulateSharedConsumers() = runTest {
        val shared = SharedFrameFanout<Any>(MAX_OUTSTANDING) { _, _ -> }
        val tracker = FakePipelineTracker(shared)

        repeat(CYCLES) {
            tracker.start()
            assertEquals(1, shared.stats().consumers)
            tracker.stop()
        }

        assertEquals(0, shared.stats().consumers)
        assertEquals(TrackingState.STOPPED, tracker.state.value)
    }

    @Test
    fun cancelledStartUnregistersTheConsumerAndAllowsTheNextStart() = runTest {
        val shared = SharedFrameFanout<Any>(MAX_OUTSTANDING) { _, _ -> }
        val tracker = FakePipelineTracker(shared)
        val binding = CompletableDeferred<Unit>()
        val first = launch { tracker.start(cameraBind = { binding.await() }) }
        runCurrent()
        assertEquals(1, shared.stats().consumers)

        first.cancel()
        first.join()

        assertEquals(TrackingState.STOPPED, tracker.state.value)
        assertEquals(0, shared.stats().consumers)
        tracker.start()
        assertEquals(TrackingState.TRACKING, tracker.state.value)
        assertEquals(1, shared.stats().consumers)
    }

    @Test
    fun failedStartUnregistersTheConsumer() = runTest {
        val shared = SharedFrameFanout<Any>(MAX_OUTSTANDING) { _, _ -> }
        val tracker = FakePipelineTracker(shared)

        assertFailsWith<IllegalStateException> { tracker.start(cameraBind = { error("camera unavailable") }) }

        assertEquals(TrackingState.ERROR, tracker.state.value)
        assertEquals(0, shared.stats().consumers)
    }

    @Test
    fun lateIndependentResultFromThePreviousSessionIsNotEmitted() = runTest {
        val tracker = FakePipelineTracker(shared = null)
        tracker.start()
        tracker.submitIndependent(timestampMs = 10)
        tracker.stop()
        tracker.start()
        tracker.submitIndependent(timestampMs = 20)

        tracker.onResult(timestampMs = 10)
        tracker.onResult(timestampMs = 20)

        assertEquals(listOf(20L), tracker.emitted)
    }

    @Test
    fun lateSharedResultFromThePreviousRegistrationIsNotEmitted() = runTest {
        val shared = SharedFrameFanout<Any>(MAX_OUTSTANDING) { _, _ -> }
        val tracker = FakePipelineTracker(shared)
        tracker.start()
        shared.deliver(Any(), timestampMs = 10)
        tracker.stop()
        tracker.start()
        shared.deliver(Any(), timestampMs = 20)

        tracker.onResult(timestampMs = 10)
        tracker.onResult(timestampMs = 20)

        assertEquals(listOf(20L), tracker.emitted)
    }

    @Test
    fun releaseIsIdempotent() = runTest {
        val tracker = FakePipelineTracker(shared = null)
        tracker.start()

        tracker.release()
        tracker.release()

        assertEquals(1, tracker.teardowns)
        assertEquals(TrackingState.RELEASED, tracker.state.value)
    }

    @Test
    fun startAfterReleaseFailsWithAClearError() = runTest {
        val tracker = FakePipelineTracker(shared = null)
        tracker.release()

        val error = assertFailsWith<IllegalStateException> { tracker.start() }

        assertEquals("Cannot start on a released tracker", error.message)
    }

    @Test
    fun stopAfterReleaseKeepsTheTrackerReleased() = runTest {
        val tracker = FakePipelineTracker(shared = null)
        tracker.start()
        tracker.release()

        tracker.stop()

        assertEquals(TrackingState.RELEASED, tracker.state.value)
        assertFalse(tracker.isCurrentResult(timestampMs = 10))
    }

    @Test
    fun resultsDuringTheStopDrainStillReleaseTheirFrames() = runTest {
        val returned = mutableListOf<Any>()
        val tracker = FakePipelineTracker(shared = null, onReusable = { returned += it })
        tracker.start()
        val frame = tracker.submitIndependent(timestampMs = 10)

        tracker.onResult(timestampMs = 10)
        tracker.stop()

        assertEquals(listOf(frame), returned)
        assertTrue(tracker.emitted.contains(10L))
    }

    private companion object {
        const val MAX_OUTSTANDING = 4
        const val CYCLES = 5
    }

    private class FakeThermalMonitor : ThermalMonitor {
        override val thermalState: StateFlow<ThermalState> = MutableStateFlow(ThermalState.NOMINAL)
        override fun release() { /* no-op */ }
    }

    @OptIn(ExperimentalAtomicApi::class)
    private class FakePipelineTracker(
        private val shared: SharedFrameFanout<Any>?,
        onReusable: (Any) -> Unit = {},
    ) : BaseTracker<Long>(FakeThermalMonitor(), FrameThrottler(ThermalPolicy.Disabled)) {
        private val independent = FrameLeaseRegistry<Any>(MAX_OUTSTANDING) { payload, outcome ->
            if (outcome.payloadReusable) onReusable(payload)
        }
        private var registration: SharedFrameRegistration<Any>? = null
        val emitted = mutableListOf<Long>()
        var teardowns = 0

        suspend fun start(cameraBind: suspend () -> Unit = {}) {
            pipelineLock.withLock { if (!guardStart()) return }
            try {
                startCamera()
                cameraBind()
                pipelineLock.withLock { transitionToTracking() }
            } catch (e: CancellationException) {
                abandonCancelledStart { stop() }
                throw e
            } catch (e: IllegalStateException) {
                terminateOutstandingFrames()
                setError(e.message)
                throw e
            }
        }

        fun stop() {
            pipelineLock.withLock {
                if (isReleased()) return
                mutableState.value = TrackingState.STOPPED
            }
            terminateOutstandingFrames()
        }

        fun release() {
            pipelineLock.withLock {
                if (isReleased()) return
                released.store(1)
                terminateOutstandingFrames()
                teardowns++
                mutableState.value = TrackingState.RELEASED
            }
        }

        fun submitIndependent(timestampMs: Long): Any {
            val frame = Any()
            val lease = checkNotNull(independent.submit(frame, timestampMs))
            independent.accepted(lease)
            return frame
        }

        /** Mirrors the hand/body result callback: end the frame, then emit only current-session results. */
        fun onResult(timestampMs: Long) {
            if (shared != null) registration?.complete(timestampMs) else independent.complete(timestampMs)
            if (isCurrentResult(timestampMs)) emitted += timestampMs
        }

        fun isCurrentResult(timestampMs: Long): Boolean =
            if (shared != null) {
                registration?.isCurrent(timestampMs) == true
            } else {
                independent.isCurrentSession(timestampMs)
            }

        private fun startCamera() {
            if (shared != null) {
                registration?.unregister()
                registration = shared.register { _, _ -> }
            } else {
                independent.startSession()
            }
        }

        private fun terminateOutstandingFrames() {
            registration?.unregister()
            registration = null
            independent.terminateSession()
        }
    }
}
