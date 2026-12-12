package io.github.kmpfacelink.internal

import io.github.kmpfacelink.api.TrackingState
import io.github.kmpfacelink.util.FrameThrottler
import io.github.kmpfacelink.util.PlatformLock
import io.github.kmpfacelink.util.ThermalMonitor
import io.github.kmpfacelink.util.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Base class that holds the common infrastructure shared by all tracker implementations.
 *
 * Provides:
 * - Tracking data flow ([trackingData] / [mutableTrackingData]) with latest-observation live semantics
 * - State flow ([state] / [mutableState])
 * - Error message flow ([errorMessage] / [mutableErrorMessage])
 * - Thread-safety primitives ([pipelineLock] / [released])
 * - Thermal monitoring ([thermalMonitor] / [frameThrottler])
 * - Common lifecycle guard helpers ([checkNotReleased] / [guardStart])
 *
 * @param T The tracking data type (e.g., FaceTrackingData, HandTrackingData, BodyTrackingData)
 */
@OptIn(ExperimentalAtomicApi::class)
internal abstract class BaseTracker<T>(
    internal val thermalMonitor: ThermalMonitor,
    internal val frameThrottler: FrameThrottler,
) {

    // -- Flows --

    /**
     * Producer side of [trackingData]. `tryEmit` never suspends: a slow collector loses the oldest buffered
     * observation instead of stalling inference. See [LatestObservationRelay] for the full live contract.
     */
    protected val mutableTrackingData: LatestObservationRelay<T> = LatestObservationRelay()

    /**
     * Live, bounded latest-observation stream. A new collector first receives the latest observation of the current
     * session; the replayed value is cleared when a session starts ([guardStart]) and when subclasses stop
     * ([resetLiveObservations]), so a previous session's observation is never replayed as if just observed. It is
     * not a lossless capture stream.
     */
    public open val trackingData: Flow<T> = mutableTrackingData.observations

    protected val mutableState: MutableStateFlow<TrackingState> = MutableStateFlow(TrackingState.IDLE)
    public open val state: StateFlow<TrackingState> = mutableState.asStateFlow()

    protected val mutableErrorMessage: MutableStateFlow<String?> = MutableStateFlow(null)
    public open val errorMessage: StateFlow<String?> = mutableErrorMessage.asStateFlow()

    // -- Thread-safety primitives --

    internal val pipelineLock: PlatformLock = PlatformLock()
    internal val released: AtomicInt = AtomicInt(0)

    // -- Lifecycle guard helpers --

    /**
     * Checks that the tracker has not been released.
     *
     * @param action Description of the action being attempted, used in the error message
     * @throws IllegalStateException if the tracker has been released
     */
    protected fun checkNotReleased(action: String) {
        check(released.load() == 0) { "Cannot $action on a released tracker" }
    }

    /**
     * Guards the beginning of [start]: checks not released, returns false if already
     * started/starting, and transitions to [TrackingState.STARTING].
     *
     * Must be called inside [pipelineLock].
     *
     * @return true if [start] should proceed, false if it should return early (already started)
     */
    protected fun guardStart(): Boolean {
        checkNotReleased("start")
        if (mutableState.value == TrackingState.TRACKING ||
            mutableState.value == TrackingState.STARTING
        ) {
            return false
        }
        mutableState.value = TrackingState.STARTING
        // A new session must not replay the previous session's latest observation.
        mutableTrackingData.resetReplayCache()
        return true
    }

    /**
     * Clears the replayed latest observation. Call at the end of stop, after late results of the stopped session
     * can no longer be emitted, so a collector that subscribes while stopped does not receive stale data.
     */
    protected fun resetLiveObservations() {
        mutableTrackingData.resetReplayCache()
    }

    /** Aggregate live-delivery counters (emitted, collector-side drops, replay resets); diagnostics and tests only. */
    internal fun liveDeliveryStats(): LatestObservationStats = mutableTrackingData.stats()

    /**
     * Transitions to [TrackingState.TRACKING] if the tracker has not been released.
     *
     * Must be called inside [pipelineLock].
     */
    protected fun transitionToTracking() {
        if (released.load() == 0) {
            mutableState.value = TrackingState.TRACKING
        }
    }

    /**
     * Rolls back a [start] that was cancelled after [guardStart] moved the tracker to [TrackingState.STARTING].
     *
     * A cancelled start never reaches [transitionToTracking]. Without this rollback the tracker would stay
     * STARTING, and every later start on the same instance would return early from [guardStart] and do nothing.
     *
     * When the tracker is still STARTING and not released, [rollback] runs in [NonCancellable] so it can free
     * what the partial start acquired (it may suspend, for example to drain in-flight frames). The tracker then
     * ends in [TrackingState.STOPPED], even if [rollback] throws. A tracker that was released, stopped or failed
     * while the start was pending is left as it is and [rollback] does not run.
     *
     * Call it from the `CancellationException` branch of start, then rethrow the cancellation.
     */
    protected suspend fun abandonCancelledStart(rollback: suspend () -> Unit) {
        if (!isStillStarting()) return
        withContext(NonCancellable) {
            try {
                rollback()
            } finally {
                pipelineLock.withLock {
                    if (!isReleased() && mutableState.value == TrackingState.STARTING) {
                        mutableState.value = TrackingState.STOPPED
                    }
                }
            }
        }
    }

    private fun isStillStarting(): Boolean = pipelineLock.withLock {
        !isReleased() && mutableState.value == TrackingState.STARTING
    }

    /**
     * Sets error state and error message. Called when [start] or other operations fail.
     */
    protected fun setError(message: String?) {
        mutableErrorMessage.value = message
        mutableState.value = TrackingState.ERROR
    }

    /**
     * Returns true if the tracker is currently released.
     */
    internal fun isReleased(): Boolean = released.load() != 0
}
