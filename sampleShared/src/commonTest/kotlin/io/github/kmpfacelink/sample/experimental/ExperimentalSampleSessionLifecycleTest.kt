@file:OptIn(ExperimentalFaceLinkApi::class)

package io.github.kmpfacelink.sample.experimental

import io.github.kmpfacelink.ExperimentalFaceLinkApi
import io.github.kmpfacelink.model.FaceTrackingData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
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

/**
 * Start/Stop/release/close races against a source whose `start()` stays suspended until the test opens its gate.
 * The fake models an unguarded tracker: when `start()` resumes it turns the camera on even if it was released in the
 * meantime, which is the N1 hazard the session must contain.
 */
class ExperimentalSampleSessionLifecycleTest {
    private class FakeSource(
        private val failStart: Throwable? = null,
        private val failStop: Exception? = null,
        frames: Flow<FaceTrackingData>? = null,
    ) {
        val gate = CompletableDeferred<Unit>()
        val shared = MutableSharedFlow<FaceTrackingData>(replay = 1, extraBufferCapacity = 16)
        var starts = 0
        var stops = 0
        var releases = 0
        var cameraActive = false
        var cameraStartedAfterRelease = false

        val diagnostic = DiagnosticSource(
            tracker = null,
            frames = frames ?: shared,
            start = {
                starts++
                gate.await()
                failStart?.let { throw it }
                cameraActive = true
                if (releases > 0) cameraStartedAfterRelease = true
            },
            stop = {
                stops++
                cameraActive = false
                failStop?.let { throw it }
            },
            release = {
                releases++
                cameraActive = false
            },
        )
    }

    private class Factory(private val make: () -> FakeSource = { FakeSource() }) {
        val sources = mutableListOf<FakeSource>()
        val latest: FakeSource get() = sources.last()

        fun create(): DiagnosticSource = make().also { sources += it }.diagnostic
    }

    private fun TestScope.session(factory: Factory, scope: CoroutineScope = this) =
        ExperimentalSampleSession(scope = scope, createSource = factory::create)

    private fun FakeSource.assertTornDown() {
        assertEquals(1, releases, "released exactly once")
        assertFalse(cameraActive, "camera must not keep running")
        assertEquals(0, shared.subscriptionCount.value, "no collector may stay subscribed")
    }

    @Test
    fun cancelledStartStopsAndReleasesItsSourceAndLeavesTheSessionStopped() = runTest(StandardTestDispatcher()) {
        val factory = Factory()
        val session = session(factory)
        val starting = launch { session.start() }
        advanceUntilIdle()
        assertTrue(session.running.value, "Start is suspended in source.start()")
        starting.cancel()
        advanceUntilIdle()
        val first = factory.latest
        assertFalse(session.running.value)
        assertNull(session.tracker.value)
        assertEquals(1, first.stops)
        first.assertTornDown()

        // The session is usable again: a new Start creates a new source.
        val restarting = launch { session.start() }
        advanceUntilIdle()
        factory.latest.gate.complete(Unit)
        restarting.join()
        assertEquals(2, factory.sources.size)
        assertTrue(session.running.value)
        session.release()
        factory.latest.assertTornDown()
    }

    @Test
    fun closeDuringStartReleasesOnceAndStopsACameraThatCameUpLate() = runTest(StandardTestDispatcher()) {
        val factory = Factory()
        val session = session(factory)
        val starting = launch { session.start() }
        advanceUntilIdle()
        session.close()
        val source = factory.latest
        assertEquals(1, source.releases, "close releases immediately")
        assertFalse(session.running.value)

        source.gate.complete(Unit)
        starting.join()
        advanceUntilIdle()
        assertTrue(source.cameraStartedAfterRelease, "the fake really did start after release")
        assertEquals(1, source.stops, "the late camera was stopped")
        source.assertTornDown()
        assertFalse(session.running.value)
        assertNull(session.frame.value)

        session.start()
        advanceUntilIdle()
        assertEquals(1, factory.sources.size, "no source may be created after close")
    }

    @Test
    fun leavingTheScreenDuringStartCleansUpOnce() = runTest(StandardTestDispatcher()) {
        val factory = Factory()
        val screen = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val session = session(factory, screen)
        screen.launch { session.start() }
        advanceUntilIdle()
        // A Compose screen leaving does both: its scope is cancelled and its DisposableEffect calls close().
        screen.cancel()
        session.close()
        advanceUntilIdle()
        val source = factory.latest
        source.gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(source.cameraStartedAfterRelease, "the cancelled start never reached the camera")
        source.assertTornDown()
        assertFalse(session.running.value)
    }

    @Test
    fun stopRequestedDuringStartRunsAfterItAndTearsDown() = runTest(StandardTestDispatcher()) {
        val factory = Factory()
        val session = session(factory)
        launch { session.start() }
        advanceUntilIdle()
        val stopping = launch { session.stop() }
        advanceUntilIdle()
        assertFalse(stopping.isCompleted, "Stop waits for the Start that holds the lock")
        factory.latest.gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(stopping.isCompleted)
        assertEquals(1, factory.latest.stops)
        factory.latest.assertTornDown()
        assertFalse(session.running.value)
        session.release()
        assertEquals(1, factory.latest.releases)
    }

    @Test
    fun releaseRequestedDuringStartBlocksEveryLaterStart() = runTest(StandardTestDispatcher()) {
        val factory = Factory()
        val session = session(factory)
        launch { session.start() }
        advanceUntilIdle()
        launch { session.release() }
        advanceUntilIdle()
        factory.latest.gate.complete(Unit)
        advanceUntilIdle()
        factory.latest.assertTornDown()
        session.start()
        advanceUntilIdle()
        assertEquals(1, factory.sources.size)
        assertFalse(session.running.value)
    }

    @Test
    fun startThatFailsAfterCloseStillReleasesOnlyOnce() = runTest(StandardTestDispatcher()) {
        val factory = Factory { FakeSource(failStart = IllegalStateException("camera busy")) }
        val session = session(factory)
        launch { session.start() }
        advanceUntilIdle()
        session.close()
        factory.latest.gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("camera busy", session.error.value)
        factory.latest.assertTornDown()
        assertFalse(session.running.value)
    }

    @Test
    fun stopFailureStillReleasesTheSource() = runTest(StandardTestDispatcher()) {
        val factory = Factory { FakeSource(failStop = IllegalStateException("stop failed")) }
        val session = session(factory)
        val starting = launch { session.start() }
        advanceUntilIdle()
        factory.latest.gate.complete(Unit)
        starting.join()
        session.stop()
        assertEquals("stop failed", session.error.value)
        factory.latest.assertTornDown()
        session.release()
        assertEquals(1, factory.latest.releases)
    }

    @Test
    fun collectorErrorStopsTheSourceWithoutEscaping() = runTest(StandardTestDispatcher()) {
        val escaped = mutableListOf<Throwable>()
        val handler = CoroutineExceptionHandler { _, e -> escaped += e }
        val host = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + handler)
        val failing = flow<FaceTrackingData> {
            emit(syntheticFrame(1))
            throw NotImplementedError("stub producer")
        }
        val factory = Factory { FakeSource(frames = failing).also { it.gate.complete(Unit) } }
        val session = session(factory, host)
        session.start()
        advanceUntilIdle()
        assertTrue(escaped.isEmpty(), "an Error reached the host scope: $escaped")
        assertEquals("stub producer", session.error.value)
        assertFalse(session.running.value, "N3: running must be reset")
        val source = factory.latest
        assertEquals(1, source.stops)
        assertEquals(1, source.releases)
        assertFalse(source.cameraActive)
        session.start()
        advanceUntilIdle()
        assertEquals(2, factory.sources.size, "an explicit Start is accepted after the failure")
        session.release()
        assertNotNull(session.error.value)
    }
}
