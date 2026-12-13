package io.github.kmpfacelink.internal

import io.github.kmpfacelink.util.PlatformLock
import io.github.kmpfacelink.util.withLock

/**
 * How a [FrameLease] ended. Only [payloadReusable] outcomes may hand the payload back to a buffer pool.
 *
 * A payload is reusable only when ownership provably came back: the detector delivered the result for this exact
 * frame, or the frame was never handed to the detector. Every other ending drops the reference without reuse, so a
 * buffer that native code might still read is never recycled into a newer frame.
 */
internal enum class FrameLeaseOutcome(val payloadReusable: Boolean) {
    /** The result callback for this exact frame arrived. */
    COMPLETED(payloadReusable = true),

    /** The frame was never submitted (no session, non-increasing timestamp, or the caller chose not to submit). */
    SKIPPED(payloadReusable = true),

    /** Submission threw synchronously. Whether native code retained the input is unknown. */
    FAILED(payloadReusable = false),

    /** A newer frame's result arrived first; this frame is presumed dropped by the detector's flow control. */
    SUPERSEDED(payloadReusable = false),

    /** Evicted to keep the outstanding count bounded while its callback was still missing. */
    EVICTED(payloadReusable = false),

    /** The session ended (stop, release or restart) while the frame was outstanding. */
    TERMINATED(payloadReusable = false),
}

/** Submission state of a lease that has not ended yet. */
internal enum class FrameLeaseState {
    /** Handed to the detector; the submit call has not returned yet. */
    SUBMITTED,

    /** The submit call returned normally; the result callback is pending. */
    ACCEPTED,
}

/**
 * Immutable identity of one submitted frame: the session it belongs to, a sequence number that increases
 * monotonically for every frame the registry ever admits, and the detector timestamp used to match callbacks.
 */
internal data class FrameLease(
    val sessionId: Long,
    val sequence: Long,
    val timestampMs: Long,
)

/** Aggregate counters only; never carries image or landmark payloads. */
internal data class FrameLeaseStats(
    val outstanding: Int,
    val completed: Long,
    val skipped: Long,
    val failed: Long,
    val superseded: Long,
    val evicted: Long,
    val terminated: Long,
    val unmatchedCallbacks: Long,
)

/**
 * Identity-keyed ownership of frames submitted to an asynchronous detector (MediaPipe LIVE_STREAM).
 *
 * Contract, verified against the MediaPipe documentation:
 * - Results arrive through a listener "every time it finishes processing an input frame", "with the detection
 *   result and the input image as parameters" (Face Landmarker Android guide,
 *   https://developers.google.com/edge/mediapipe/solutions/vision/face_landmarker/android). The callback therefore
 *   identifies its frame only by the timestamp passed to `detectAsync`, and the task keeps the input image
 *   referenced until that callback.
 * - LIVE_STREAM "automatically drops incoming frames when busy so results stay current with low latency"
 *   (Hand Landmarker guide, https://developers.google.com/edge/mediapipe/solutions/vision/hand_landmarker). A
 *   submitted frame may never get a callback, so ownership cannot wait on one callback per submission.
 * - The documentation does not say whether the input bitmap is copied before `detectAsync` returns, nor whether
 *   native code still reads it after a frame is dropped. Without that guarantee, a payload is handed back for reuse
 *   only after its own callback ([FrameLeaseOutcome.COMPLETED]) or when it was never submitted. Nothing is ever
 *   recycled because time elapsed.
 *
 * Invariants:
 * - A callback ends only the lease whose timestamp it carries; it can never end a newer frame.
 * - [onEnded] runs exactly once per admitted payload. Duplicate, stale or unknown callbacks are counted and ignored.
 * - At most [maxOutstanding] leases are retained. Admitting one more evicts the oldest
 *   ([FrameLeaseOutcome.EVICTED]), which drops the reference without reuse instead of stalling admission.
 * - Timestamps must increase strictly across the registry's lifetime (as MediaPipe requires per task), so a
 *   timestamp maps to one lease even across sessions. A non-increasing timestamp is skipped before submission.
 *
 * Thread-safe. [onEnded] is invoked outside the internal lock.
 */
internal class FrameLeaseRegistry<P : Any>(
    private val maxOutstanding: Int,
    private val onEnded: (payload: P, outcome: FrameLeaseOutcome) -> Unit,
) {
    private class Entry<P>(val lease: FrameLease, val payload: P, var state: FrameLeaseState)

    private val lock = PlatformLock()

    /** Outstanding leases in admission order, which is also sequence and timestamp order. */
    private val outstanding = ArrayList<Entry<P>>()
    private var currentSessionId: Long = NO_SESSION
    private var nextSessionId: Long = FIRST_ID
    private var nextSequence: Long = FIRST_ID
    private var lastTimestampMs: Long = Long.MIN_VALUE

    /** Every timestamp admitted before the current session started is at or below this value. */
    private var sessionFloorMs: Long = Long.MIN_VALUE
    private val counters = FrameLeaseCounters()

    init {
        require(maxOutstanding > 0) { "maxOutstanding must be positive" }
    }

    /** Session currently admitting frames, or null when no session is open. */
    val activeSessionId: Long?
        get() = lock.withLock { currentSessionId.takeIf { it != NO_SESSION } }

    /**
     * Opens a new session and returns its id. Leases still outstanding from an earlier session end as
     * [FrameLeaseOutcome.TERMINATED]; their late callbacks become unmatched.
     */
    fun startSession(): Long {
        val ended = ArrayList<Pair<P, FrameLeaseOutcome>>()
        val id = lock.withLock {
            drainLocked(FrameLeaseOutcome.TERMINATED, ended)
            sessionFloorMs = lastTimestampMs
            nextSessionId++.also { currentSessionId = it }
        }
        dispatch(ended)
        return id
    }

    /**
     * Ends the current session: no further admission, and every outstanding lease ends as
     * [FrameLeaseOutcome.TERMINATED]. Call after the detector was stopped. Idempotent.
     */
    fun terminateSession() {
        val ended = ArrayList<Pair<P, FrameLeaseOutcome>>()
        lock.withLock {
            currentSessionId = NO_SESSION
            drainLocked(FrameLeaseOutcome.TERMINATED, ended)
        }
        dispatch(ended)
    }

    /**
     * Admits [payload] for submission under [timestampMs] and returns its lease, or null when it cannot be
     * admitted (no open session, or [timestampMs] does not increase). A rejected payload ends immediately as
     * [FrameLeaseOutcome.SKIPPED].
     */
    fun submit(payload: P, timestampMs: Long): FrameLease? {
        val ended = ArrayList<Pair<P, FrameLeaseOutcome>>()
        val lease = lock.withLock {
            if (currentSessionId == NO_SESSION || timestampMs <= lastTimestampMs) {
                counters.count(FrameLeaseOutcome.SKIPPED)
                ended += payload to FrameLeaseOutcome.SKIPPED
                return@withLock null
            }
            while (outstanding.size >= maxOutstanding) {
                val evicted = outstanding.removeAt(0)
                counters.count(FrameLeaseOutcome.EVICTED)
                ended += evicted.payload to FrameLeaseOutcome.EVICTED
            }
            lastTimestampMs = timestampMs
            FrameLease(currentSessionId, nextSequence++, timestampMs).also {
                outstanding += Entry(it, payload, FrameLeaseState.SUBMITTED)
            }
        }
        dispatch(ended)
        return lease
    }

    /** Records that the submit call for [lease] returned normally. No-op once the lease has ended. */
    fun accepted(lease: FrameLease) {
        lock.withLock {
            findLocked(lease)?.let { if (it.state == FrameLeaseState.SUBMITTED) it.state = FrameLeaseState.ACCEPTED }
        }
    }

    /** Ends [lease] as [FrameLeaseOutcome.FAILED] after its submit call threw. No-op once the lease has ended. */
    fun failed(lease: FrameLease) {
        val ended = ArrayList<Pair<P, FrameLeaseOutcome>>()
        lock.withLock {
            val entry = findLocked(lease) ?: return@withLock
            outstanding.remove(entry)
            counters.count(FrameLeaseOutcome.FAILED)
            ended += entry.payload to FrameLeaseOutcome.FAILED
        }
        dispatch(ended)
    }

    /**
     * Matches a detector result for [timestampMs] to its own lease and ends it as [FrameLeaseOutcome.COMPLETED].
     * Older outstanding leases of the same session end as [FrameLeaseOutcome.SUPERSEDED].
     *
     * @return true if the callback matched an outstanding lease; false for duplicate, stale or unknown callbacks.
     */
    fun complete(timestampMs: Long): Boolean {
        val ended = ArrayList<Pair<P, FrameLeaseOutcome>>()
        val matched = lock.withLock {
            val index = outstanding.indexOfFirst { it.lease.timestampMs == timestampMs }
            if (index < 0) {
                counters.countUnmatched()
                return@withLock false
            }
            val entry = outstanding.removeAt(index)
            counters.count(FrameLeaseOutcome.COMPLETED)
            ended += entry.payload to FrameLeaseOutcome.COMPLETED
            supersedeOlderLocked(entry.lease, ended)
            true
        }
        dispatch(ended)
        return matched
    }

    /**
     * True if a detector result for [timestampMs] belongs to the open session. Because admitted timestamps increase
     * strictly across sessions, a result from an earlier session (or one arriving after [terminateSession]) is
     * always rejected, whether or not its lease is still outstanding.
     */
    fun isCurrentSession(timestampMs: Long): Boolean = lock.withLock {
        currentSessionId != NO_SESSION && timestampMs > sessionFloorMs
    }

    /** Returns the payload of the outstanding lease for [timestampMs] without ending it, or null. */
    fun peek(timestampMs: Long): P? = lock.withLock {
        outstanding.firstOrNull { it.lease.timestampMs == timestampMs }?.payload
    }

    /** Current state of [lease], or null once it has ended. */
    fun stateOf(lease: FrameLease): FrameLeaseState? = lock.withLock { findLocked(lease)?.state }

    fun stats(): FrameLeaseStats = lock.withLock { counters.snapshot(outstanding.size) }

    private fun supersedeOlderLocked(completed: FrameLease, ended: MutableList<Pair<P, FrameLeaseOutcome>>) {
        val iterator = outstanding.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.lease.sessionId == completed.sessionId && entry.lease.sequence < completed.sequence) {
                iterator.remove()
                counters.count(FrameLeaseOutcome.SUPERSEDED)
                ended += entry.payload to FrameLeaseOutcome.SUPERSEDED
            }
        }
    }

    private fun drainLocked(outcome: FrameLeaseOutcome, ended: MutableList<Pair<P, FrameLeaseOutcome>>) {
        for (entry in outstanding) {
            counters.count(outcome)
            ended += entry.payload to outcome
        }
        outstanding.clear()
    }

    private fun findLocked(lease: FrameLease): Entry<P>? = outstanding.firstOrNull { it.lease == lease }

    private fun dispatch(ended: List<Pair<P, FrameLeaseOutcome>>) {
        for ((payload, outcome) in ended) onEnded(payload, outcome)
    }

    private companion object {
        const val NO_SESSION = 0L
        const val FIRST_ID = 1L
    }
}

/** Lifetime outcome counters; callers synchronize access. */
internal class FrameLeaseCounters {
    private val counts = LongArray(FrameLeaseOutcome.entries.size)
    private var unmatchedCallbacks: Long = 0

    fun count(outcome: FrameLeaseOutcome) {
        counts[outcome.ordinal]++
    }

    fun countUnmatched() {
        unmatchedCallbacks++
    }

    fun snapshot(outstanding: Int): FrameLeaseStats = FrameLeaseStats(
        outstanding = outstanding,
        completed = counts[FrameLeaseOutcome.COMPLETED.ordinal],
        skipped = counts[FrameLeaseOutcome.SKIPPED.ordinal],
        failed = counts[FrameLeaseOutcome.FAILED.ordinal],
        superseded = counts[FrameLeaseOutcome.SUPERSEDED.ordinal],
        evicted = counts[FrameLeaseOutcome.EVICTED.ordinal],
        terminated = counts[FrameLeaseOutcome.TERMINATED.ordinal],
        unmatchedCallbacks = unmatchedCallbacks,
    )
}
