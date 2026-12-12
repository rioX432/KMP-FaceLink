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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Exercises [BaseTracker.abandonCancelledStart] through a tracker whose start mirrors the MediaPipe face tracker:
 * guard to STARTING, acquire a resource, suspend on a fake frame source, then move to TRACKING.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CancelledStartRollbackTest {

    @Test
    fun cancelledStartReturnsToStoppedSoTheNextStartProceeds() = runTest {
        val tracker = FakeSourceTracker()
        val pending = CompletableDeferred<Unit>()
        val first = launch { tracker.start { pending.await() } }
        runCurrent()
        assertEquals(TrackingState.STARTING, tracker.state.value)
        assertTrue(tracker.resourceHeld)

        first.cancel()
        first.join()

        assertEquals(TrackingState.STOPPED, tracker.state.value)
        assertEquals(1, tracker.rollbacks)
        assertFalse(tracker.resourceHeld)

        tracker.start { }

        assertEquals(TrackingState.TRACKING, tracker.state.value)
        assertEquals(2, tracker.sourceCalls)
    }

    @Test
    fun startWhileStillStartingReturnsWithoutTouchingTheSource() = runTest {
        val tracker = FakeSourceTracker()
        val first = launch { tracker.start { CompletableDeferred<Unit>().await() } }
        runCurrent()

        tracker.start { }

        assertEquals(TrackingState.STARTING, tracker.state.value)
        assertEquals(1, tracker.sourceCalls)
        first.cancel()
    }

    @Test
    fun rollbackMaySuspendAfterCancellation() = runTest {
        val tracker = FakeSourceTracker(rollbackDrainMs = DRAIN_MS)
        val first = launch { tracker.start { CompletableDeferred<Unit>().await() } }
        runCurrent()

        first.cancel()
        first.join()

        assertTrue(tracker.drained)
        assertEquals(TrackingState.STOPPED, tracker.state.value)
    }

    @Test
    fun releaseDuringPendingStartIsNotRolledBack() = runTest {
        val tracker = FakeSourceTracker()
        val first = launch { tracker.start { CompletableDeferred<Unit>().await() } }
        runCurrent()

        tracker.release()
        first.cancel()
        first.join()

        assertEquals(TrackingState.RELEASED, tracker.state.value)
        assertEquals(0, tracker.rollbacks)
    }

    @Test
    fun stopDuringPendingStartIsNotRolledBackAgain() = runTest {
        val tracker = FakeSourceTracker()
        val first = launch { tracker.start { CompletableDeferred<Unit>().await() } }
        runCurrent()

        tracker.stop()
        first.cancel()
        first.join()

        assertEquals(TrackingState.STOPPED, tracker.state.value)
        assertEquals(0, tracker.rollbacks)
        assertEquals(1, tracker.stops)
    }

    @Test
    fun failingRollbackStillLeavesTheTrackerStopped() = runTest {
        val tracker = FakeSourceTracker(rollbackFails = true)
        var failure: Throwable? = null
        val first = launch {
            try {
                tracker.start { CompletableDeferred<Unit>().await() }
            } catch (expected: IllegalStateException) {
                failure = expected
            }
        }
        runCurrent()

        first.cancel()
        first.join()

        assertEquals(ROLLBACK_FAILURE, failure?.message)
        assertEquals(TrackingState.STOPPED, tracker.state.value)
    }

    private companion object {
        const val DRAIN_MS = 50L
        const val ROLLBACK_FAILURE = "rollback failed"
    }

    private class FakeThermalMonitor : ThermalMonitor {
        override val thermalState: StateFlow<ThermalState> = MutableStateFlow(ThermalState.NOMINAL)
        override fun release() { /* no-op */ }
    }

    @OptIn(ExperimentalAtomicApi::class)
    private class FakeSourceTracker(
        private val rollbackDrainMs: Long = 0L,
        private val rollbackFails: Boolean = false,
    ) : BaseTracker<Unit>(FakeThermalMonitor(), FrameThrottler(ThermalPolicy.Disabled)) {
        var sourceCalls = 0
        var rollbacks = 0
        var stops = 0
        var resourceHeld = false
        var drained = false

        suspend fun start(source: suspend () -> Unit) {
            pipelineLock.withLock { if (!guardStart()) return }
            try {
                resourceHeld = true
                sourceCalls++
                source()
                pipelineLock.withLock { transitionToTracking() }
            } catch (e: CancellationException) {
                abandonCancelledStart { rollback() }
                throw e
            }
        }

        fun stop() {
            stops++
            pipelineLock.withLock { mutableState.value = TrackingState.STOPPED }
            resourceHeld = false
        }

        fun release() {
            pipelineLock.withLock {
                released.store(1)
                mutableState.value = TrackingState.RELEASED
            }
        }

        private suspend fun rollback() {
            rollbacks++
            if (rollbackDrainMs > 0L) {
                delay(rollbackDrainMs)
                drained = true
            }
            check(!rollbackFails) { ROLLBACK_FAILURE }
            resourceHeld = false
        }
    }
}
