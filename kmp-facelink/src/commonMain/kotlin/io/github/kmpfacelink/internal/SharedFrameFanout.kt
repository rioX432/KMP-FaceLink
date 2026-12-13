package io.github.kmpfacelink.internal

import io.github.kmpfacelink.util.FaceLinkLogger
import io.github.kmpfacelink.util.PlatformLock
import io.github.kmpfacelink.util.withLock

/** Receives frames from a [SharedFrameFanout]. Must report its lease through its [SharedFrameRegistration]. */
internal fun interface SharedFrameConsumer<P : Any> {
    fun onFrame(payload: P, timestampMs: Long)
}

/**
 * Token returned by [SharedFrameFanout.register]. Every report names a frame by the detector timestamp it was
 * delivered with, which the fanout keeps unique among outstanding frames; each report affects only this consumer's
 * lease on that frame. Duplicate, stale and unknown reports are ignored.
 */
internal interface SharedFrameRegistration<out P : Any> {
    /** The consumer's own result callback for the frame arrived. Older pending leases of this consumer supersede. */
    fun complete(timestampMs: Long)

    /** The consumer decided not to submit the frame (not ready, not tracking, throttled). */
    fun skip(timestampMs: Long)

    /** Submission of the frame threw. The frame will not be reused once every consumer reported. */
    fun fail(timestampMs: Long)

    /**
     * True while this consumer is registered and [timestampMs] was delivered after it registered. A result from an
     * earlier registration of the same tracker (a previous session) is therefore rejected.
     */
    fun isCurrent(timestampMs: Long): Boolean

    /** Returns the frame payload while this consumer's lease is pending, or null. Never ends the lease. */
    fun peek(timestampMs: Long): P?

    /**
     * Removes the consumer. Its pending leases end as [FrameLeaseOutcome.TERMINATED] and it receives no further
     * frames. Idempotent.
     */
    fun unregister()
}

/** Aggregate counters only; never carries image or landmark payloads. */
internal data class SharedFrameStats(
    val consumers: Int,
    val outstandingFrames: Int,
    val framesDelivered: Long,
    val framesReused: Long,
    val framesDropped: Long,
    val framesSkippedBeforeDelivery: Long,
    val consumerOutcomes: FrameLeaseStats,
)

/**
 * Distributes one payload per camera frame to several consumers with a per-consumer lease on each frame
 * (#982 R02, shared-camera path).
 *
 * - A frame's identity is a monotonically increasing sequence. Delivery timestamps must increase strictly (as each
 *   consumer's MediaPipe LIVE_STREAM task requires), so a frame whose timestamp does not increase is not delivered
 *   and equal-millisecond frames can never collide.
 * - Each consumer lease ends exactly once: [FrameLeaseOutcome.COMPLETED] (own callback), [FrameLeaseOutcome.SKIPPED]
 *   (never submitted), [FrameLeaseOutcome.FAILED] (submission or the handler threw),
 *   [FrameLeaseOutcome.SUPERSEDED] (a newer frame of that consumer completed first, so the detector dropped this
 *   one), [FrameLeaseOutcome.EVICTED] (capacity) or [FrameLeaseOutcome.TERMINATED] (unregister or shutdown).
 * - A frame ends once every lease ended, and [onFrameEnded] runs exactly once per delivered payload. The payload is
 *   reusable only if every lease ended with a reusable outcome; otherwise some detector may still reference it and
 *   it is dropped without reuse. Nothing is recycled because a timeout elapsed.
 * - At most [maxOutstandingFrames] frames are retained. Delivering one more evicts the oldest (dropped without reuse),
 *   so a consumer whose callbacks go missing cannot grow memory or stall the camera.
 * - A throwing consumer is isolated: its lease fails and the remaining consumers still receive the frame.
 *
 * See [FrameLeaseRegistry] for the MediaPipe documentation this contract is based on. Thread-safe; consumers and
 * [onFrameEnded] are invoked outside the internal lock.
 */
internal class SharedFrameFanout<P : Any>(
    private val maxOutstandingFrames: Int,
    private val onFrameEnded: (payload: P, reusable: Boolean) -> Unit,
) {
    private class Frame<P>(val sequence: Long, val timestampMs: Long, val payload: P, consumerIds: Collection<Long>) {
        val pending: MutableSet<Long> = consumerIds.toMutableSet()
        var reusable: Boolean = true
    }

    private class EndedFrame<P>(val payload: P, val reusable: Boolean)

    private val lock = PlatformLock()
    private val consumers = LinkedHashMap<Long, SharedFrameConsumer<P>>()
    private val frames = ArrayList<Frame<P>>()
    private val counters = FrameLeaseCounters()
    private var nextConsumerId: Long = FIRST_ID
    private var nextSequence: Long = FIRST_ID
    private var lastTimestampMs: Long = Long.MIN_VALUE
    private var framesDelivered: Long = 0
    private var framesReused: Long = 0
    private var framesDropped: Long = 0
    private var framesSkippedBeforeDelivery: Long = 0
    private var shutDown = false

    init {
        require(maxOutstandingFrames > 0) { "maxOutstandingFrames must be positive" }
    }

    /** Adds [consumer] for frames delivered from now on. Fails after [shutdown]. */
    fun register(consumer: SharedFrameConsumer<P>): SharedFrameRegistration<P> = lock.withLock {
        check(!shutDown) { "Cannot register a consumer on a shut-down shared frame source" }
        Registration(nextConsumerId++, floorMs = lastTimestampMs).also { consumers[it.id] = consumer }
    }

    /**
     * Delivers [payload] to every registered consumer under [timestampMs].
     *
     * @return false when the frame was not delivered (no consumers, non-increasing timestamp or shut down); the
     *   payload is then ended as reusable before returning. True when consumers now hold leases on it.
     */
    fun deliver(payload: P, timestampMs: Long): Boolean {
        val ended = ArrayList<EndedFrame<P>>()
        val targets = lock.withLock {
            if (shutDown || consumers.isEmpty() || timestampMs <= lastTimestampMs) {
                framesSkippedBeforeDelivery++
                ended += EndedFrame(payload, reusable = true)
                return@withLock null
            }
            while (frames.size >= maxOutstandingFrames) dropOldestLocked(FrameLeaseOutcome.EVICTED, ended)
            lastTimestampMs = timestampMs
            framesDelivered++
            frames += Frame(nextSequence++, timestampMs, payload, consumers.keys)
            consumers.entries.map { it.key to it.value }
        }
        dispatch(ended)
        targets?.forEach { (id, consumer) -> deliverTo(id, consumer, payload, timestampMs) }
        return targets != null
    }

    /** Ends every outstanding frame without reuse and refuses further consumers and frames. Idempotent. */
    fun shutdown() {
        val ended = ArrayList<EndedFrame<P>>()
        lock.withLock {
            shutDown = true
            consumers.clear()
            while (frames.isNotEmpty()) dropOldestLocked(FrameLeaseOutcome.TERMINATED, ended)
        }
        dispatch(ended)
    }

    fun stats(): SharedFrameStats = lock.withLock {
        SharedFrameStats(
            consumers = consumers.size,
            outstandingFrames = frames.size,
            framesDelivered = framesDelivered,
            framesReused = framesReused,
            framesDropped = framesDropped,
            framesSkippedBeforeDelivery = framesSkippedBeforeDelivery,
            consumerOutcomes = counters.snapshot(frames.sumOf { it.pending.size }),
        )
    }

    private fun deliverTo(id: Long, consumer: SharedFrameConsumer<P>, payload: P, timestampMs: Long) {
        if (!isPending(id, timestampMs)) return
        try {
            consumer.onFrame(payload, timestampMs)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception, // Isolate any consumer failure from the others
        ) {
            FaceLinkLogger.w(TAG, "Shared frame consumer failed", e)
            report(id, timestampMs, FrameLeaseOutcome.FAILED)
        }
    }

    private fun isPending(id: Long, timestampMs: Long): Boolean = lock.withLock {
        frames.firstOrNull { it.timestampMs == timestampMs }?.pending?.contains(id) == true
    }

    private fun report(consumerId: Long, timestampMs: Long, outcome: FrameLeaseOutcome) {
        val ended = ArrayList<EndedFrame<P>>()
        lock.withLock {
            val frame = frames.firstOrNull { it.timestampMs == timestampMs }
            if (frame == null || !frame.pending.contains(consumerId)) {
                counters.countUnmatched()
                return@withLock
            }
            endLeaseLocked(frame, consumerId, outcome, ended)
            if (outcome == FrameLeaseOutcome.COMPLETED) {
                frames.filter { it.sequence < frame.sequence && it.pending.contains(consumerId) }
                    .forEach { endLeaseLocked(it, consumerId, FrameLeaseOutcome.SUPERSEDED, ended) }
            }
        }
        dispatch(ended)
    }

    private fun unregister(consumerId: Long) {
        val ended = ArrayList<EndedFrame<P>>()
        lock.withLock {
            if (consumers.remove(consumerId) == null) return@withLock
            frames.filter { it.pending.contains(consumerId) }
                .forEach { endLeaseLocked(it, consumerId, FrameLeaseOutcome.TERMINATED, ended) }
        }
        dispatch(ended)
    }

    private fun peek(consumerId: Long, timestampMs: Long): P? = lock.withLock {
        frames.firstOrNull { it.timestampMs == timestampMs && it.pending.contains(consumerId) }?.payload
    }

    private fun endLeaseLocked(
        frame: Frame<P>,
        consumerId: Long,
        outcome: FrameLeaseOutcome,
        ended: MutableList<EndedFrame<P>>,
    ) {
        frame.pending.remove(consumerId)
        counters.count(outcome)
        if (!outcome.payloadReusable) frame.reusable = false
        if (frame.pending.isEmpty()) endFrameLocked(frame, ended)
    }

    private fun dropOldestLocked(outcome: FrameLeaseOutcome, ended: MutableList<EndedFrame<P>>) {
        val frame = frames.first()
        repeat(frame.pending.size) { counters.count(outcome) }
        frame.pending.clear()
        frame.reusable = false
        endFrameLocked(frame, ended)
    }

    private fun endFrameLocked(frame: Frame<P>, ended: MutableList<EndedFrame<P>>) {
        frames.remove(frame)
        if (frame.reusable) framesReused++ else framesDropped++
        ended += EndedFrame(frame.payload, frame.reusable)
    }

    private fun dispatch(ended: List<EndedFrame<P>>) {
        for (frame in ended) onFrameEnded(frame.payload, frame.reusable)
    }

    private fun isRegistered(consumerId: Long): Boolean = lock.withLock { consumers.containsKey(consumerId) }

    private inner class Registration(val id: Long, private val floorMs: Long) : SharedFrameRegistration<P> {
        override fun complete(timestampMs: Long) = report(id, timestampMs, FrameLeaseOutcome.COMPLETED)
        override fun skip(timestampMs: Long) = report(id, timestampMs, FrameLeaseOutcome.SKIPPED)
        override fun fail(timestampMs: Long) = report(id, timestampMs, FrameLeaseOutcome.FAILED)
        override fun isCurrent(timestampMs: Long): Boolean = timestampMs > floorMs && isRegistered(id)
        override fun peek(timestampMs: Long): P? = peek(id, timestampMs)
        override fun unregister() = unregister(id)
    }

    private companion object {
        const val TAG = "SharedFrameFanout"
        const val FIRST_ID = 1L
    }
}

/**
 * Converts one camera [source] frame and delivers it under [timestampMs], which is read after conversion as before.
 * [source] closes exactly once whether conversion returns null, conversion throws, or a consumer throws. The
 * converted payload is a copy independent of [source], so the source can close as soon as delivery returns.
 */
internal fun <S, P : Any> SharedFrameFanout<P>.deliverFromSource(
    source: S,
    convert: (S) -> P?,
    timestampMs: () -> Long,
    close: (S) -> Unit,
) {
    try {
        val payload = convert(source) ?: return
        deliver(payload, timestampMs())
    } finally {
        close(source)
    }
}
