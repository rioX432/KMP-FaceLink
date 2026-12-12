package io.github.kmpfacelink.internal

import io.github.kmpfacelink.api.TrackingState
import io.github.kmpfacelink.model.ThermalPolicy
import io.github.kmpfacelink.model.ThermalState
import io.github.kmpfacelink.util.FrameThrottler
import io.github.kmpfacelink.util.ThermalMonitor
import io.github.kmpfacelink.util.withLock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Virtual-time tests for the live latest-observation contract of tracker `trackingData` (#982 R04 / #985). */
@OptIn(ExperimentalCoroutinesApi::class)
class LatestObservationRelayTest {

    @Test
    fun slowCollectorNeverStallsTheProducerAndEndsOnTheLatestObservation() = runTest {
        val relay = LatestObservationRelay<Int>()
        val received = mutableListOf<Int>()
        backgroundScope.launch {
            relay.observations.collect {
                received += it
                delay(SLOW_COLLECTOR_MS)
            }
        }
        runCurrent()

        val accepted = (0 until FRAMES).map { frame ->
            relay.tryEmit(frame).also { delay(FRAME_INTERVAL_MS) }
        }
        // Background collectors are not awaited by advanceUntilIdle; give them virtual time to drain.
        advanceTimeBy(DRAIN_MS)
        runCurrent()

        assertTrue(accepted.all { it })
        assertEquals(FRAMES - 1, received.last())
        assertEquals(received.sorted(), received)
        assertTrue(received.size < FRAMES)
        assertEquals((FRAMES - received.size).toLong(), relay.stats().droppedForCollectors)
    }

    @Test
    fun withoutCollectorsOnlyTheLatestObservationIsRetained() = runTest {
        val relay = LatestObservationRelay<Int>()

        repeat(FRAMES) { relay.tryEmit(it) }

        assertEquals(FRAMES - 1, relay.observations.first())
        assertEquals(FRAMES.toLong(), relay.stats().emitted)
        assertEquals(0L, relay.stats().rejected)
    }

    @Test
    fun newSubscriptionAfterResetDoesNotReceiveTheOldObservation() = runTest {
        val relay = LatestObservationRelay<Int>()
        relay.tryEmit(OLD_VALUE)

        relay.resetReplayCache()
        val replayed = withTimeoutOrNull(WAIT_MS) { relay.observations.first() }
        relay.tryEmit(NEW_VALUE)

        assertNull(replayed)
        assertEquals(NEW_VALUE, relay.observations.first())
        assertEquals(1L, relay.stats().replayResets)
    }

    @Test
    fun cancelledCollectorDoesNotAffectTheProducerOrLaterSubscribers() = runTest {
        val relay = LatestObservationRelay<Int>()
        val job = backgroundScope.launch { relay.observations.collect { delay(SLOW_COLLECTOR_MS) } }
        runCurrent()
        relay.tryEmit(OLD_VALUE)

        job.cancel()
        val accepted = relay.tryEmit(NEW_VALUE)

        assertTrue(accepted)
        assertEquals(NEW_VALUE, relay.observations.first())
    }

    @Test
    fun fastAndSlowCollectorsAreIndependent() = runTest {
        val relay = LatestObservationRelay<Int>()
        val fast = mutableListOf<Int>()
        val slow = mutableListOf<Int>()
        backgroundScope.launch { relay.observations.collect { fast += it } }
        backgroundScope.launch {
            relay.observations.collect {
                slow += it
                delay(SLOW_COLLECTOR_MS)
            }
        }
        runCurrent()

        repeat(FRAMES) { frame ->
            relay.tryEmit(frame)
            delay(FRAME_INTERVAL_MS)
        }
        // Background collectors are not awaited by advanceUntilIdle; give them virtual time to drain.
        advanceTimeBy(DRAIN_MS)
        runCurrent()

        assertEquals((0 until FRAMES).toList(), fast)
        assertEquals(FRAMES - 1, slow.last())
        assertEquals((FRAMES - slow.size).toLong(), relay.stats().droppedForCollectors)
    }

    @Test
    fun trackerRestartNeverReplaysThePreviousSessionObservation() = runTest {
        val tracker = FakeLiveTracker()
        tracker.start()
        tracker.emit(OLD_VALUE)
        tracker.stop()

        val whileStopped = withTimeoutOrNull(WAIT_MS) { tracker.trackingData.first() }
        tracker.start()
        val afterRestart = withTimeoutOrNull(WAIT_MS) { tracker.trackingData.first() }
        tracker.emit(NEW_VALUE)

        assertNull(whileStopped)
        assertNull(afterRestart)
        assertEquals(NEW_VALUE, tracker.trackingData.first())
        assertEquals(TrackingState.TRACKING, tracker.state.value)
    }

    private companion object {
        const val FRAMES = 20
        const val FRAME_INTERVAL_MS = 10L
        const val SLOW_COLLECTOR_MS = 45L
        const val WAIT_MS = 100L
        const val DRAIN_MS = 1_000L
        const val OLD_VALUE = 1
        const val NEW_VALUE = 2
    }

    private class FakeThermalMonitor : ThermalMonitor {
        override val thermalState: StateFlow<ThermalState> = MutableStateFlow(ThermalState.NOMINAL)
        override fun release() { /* no-op */ }
    }

    /** Minimal tracker using the real [BaseTracker] start guard and stop reset. */
    private class FakeLiveTracker :
        BaseTracker<Int>(FakeThermalMonitor(), FrameThrottler(ThermalPolicy.Disabled)) {

        fun start() {
            pipelineLock.withLock {
                if (!guardStart()) return
                transitionToTracking()
            }
        }

        fun emit(value: Int) {
            mutableTrackingData.tryEmit(value)
        }

        fun stop() {
            pipelineLock.withLock { mutableState.value = TrackingState.STOPPED }
            resetLiveObservations()
        }
    }
}
