package io.github.kmpfacelink.internal

import io.github.kmpfacelink.util.PlatformLock
import io.github.kmpfacelink.util.withLock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow

/** Aggregate live-delivery counters; never carries observation payloads. */
internal data class LatestObservationStats(
    /** Observations accepted from the tracker since creation. */
    val emitted: Long,
    /** Emissions the buffer refused; stays 0 with the drop-oldest policy and is kept as a safety signal. */
    val rejected: Long,
    /** Observations that collectors skipped because a newer one replaced them, summed over all collectors. */
    val droppedForCollectors: Long,
    /** Number of times the latest observation was cleared at a session boundary. */
    val replayResets: Long,
)

/**
 * Bounded latest-observation stream behind a tracker's live `trackingData` (#982 R04 / #985).
 *
 * Live semantics, which are not a lossless capture contract:
 * - [tryEmit] never suspends and never fails: when a collector is slower than the producer, the oldest buffered
 *   observation is dropped ([BufferOverflow.DROP_OLDEST]), so inference is never stalled and no collector is handed
 *   arbitrarily old data. At most [REPLAY] + [EXTRA_BUFFER] observations are retained per stream.
 * - A new collector first receives the latest observation of the current session, if any. [resetReplayCache] clears
 *   it at session boundaries (start and stop), so an old valid face is never replayed as if just observed.
 * - Every observation carries an internal sequence number. A collector that sees a gap counts the skipped
 *   observations in [LatestObservationStats.droppedForCollectors], making live drops observable without logging any
 *   payload.
 *
 * Authorized capture/recording keeps its own persistence and backpressure contract and must not rely on this stream
 * to see every frame.
 */
internal class LatestObservationRelay<T> {
    private class Sequenced<T>(val sequence: Long, val value: T)

    private val buffer = MutableSharedFlow<Sequenced<T>>(
        replay = REPLAY,
        extraBufferCapacity = EXTRA_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val lock = PlatformLock()
    private var nextSequence: Long = FIRST_SEQUENCE
    private var emitted: Long = 0
    private var rejected: Long = 0
    private var droppedForCollectors: Long = 0
    private var replayResets: Long = 0

    /** Public view: each collector receives values in order and records gaps in its own sequence. */
    val observations: Flow<T> = flow {
        var lastSequence = NO_SEQUENCE
        buffer.collect { item ->
            if (lastSequence != NO_SEQUENCE && item.sequence > lastSequence + 1) {
                val skipped = item.sequence - lastSequence - 1
                lock.withLock { droppedForCollectors += skipped }
            }
            lastSequence = item.sequence
            emit(item.value)
        }
    }

    /**
     * Publishes [value] as the latest observation. Returns whether the buffer accepted it, which is always true with
     * the drop-oldest policy; the name and result match [MutableSharedFlow.tryEmit] so trackers keep their call sites.
     */
    fun tryEmit(value: T): Boolean = lock.withLock {
        val accepted = buffer.tryEmit(Sequenced(nextSequence++, value))
        if (accepted) emitted++ else rejected++
        accepted
    }

    /** Clears the latest observation so collectors that subscribe next receive only newer values. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun resetReplayCache() {
        lock.withLock {
            buffer.resetReplayCache()
            replayResets++
        }
    }

    fun stats(): LatestObservationStats = lock.withLock {
        LatestObservationStats(
            emitted = emitted,
            rejected = rejected,
            droppedForCollectors = droppedForCollectors,
            replayResets = replayResets,
        )
    }

    private companion object {
        const val REPLAY = 1
        const val EXTRA_BUFFER = 1
        const val FIRST_SEQUENCE = 0L
        const val NO_SEQUENCE = -1L
    }
}
