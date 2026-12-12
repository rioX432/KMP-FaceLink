package io.github.kmpfacelink.internal

import io.github.kmpfacelink.util.PlatformLock
import io.github.kmpfacelink.util.withLock

/**
 * Input geometry captured when a frame is submitted (#986). Result callbacks must read this snapshot instead of mutable
 * "latest frame" fields, which may already describe a newer frame after a resolution or camera change.
 *
 * @property mirrored whether pixels were horizontally mirrored before inference, or null when not known
 * @property rotationDegrees clockwise rotation still to be applied to the pixels, or null when not known
 */
internal data class SubmittedInputGeometry(
    val width: Int,
    val height: Int,
    val mirrored: Boolean?,
    val rotationDegrees: Int? = null,
) {
    init {
        require(width > 0 && height > 0) { "input must be non-empty, was ${width}x$height" }
        require(rotationDegrees == null || rotationDegrees in VALID_ROTATIONS) {
            "rotationDegrees must be one of $VALID_ROTATIONS, was $rotationDegrees"
        }
    }
}

/**
 * Identity of one submitted frame. [sessionGeneration] changes on every restart; [sequence] increases strictly within a
 * generation even when two frames share the same millisecond (or nanosecond) timestamp.
 */
internal data class FrameIdentity(
    val sessionGeneration: ULong,
    val sequence: ULong,
)

/**
 * Immutable timing and input context recorded at submission.
 *
 * @property capture platform capture time, or null when the platform did not report one. Never filled in from
 *   [submission] or a processing-time clock.
 * @property submission when the SDK handed the frame to the estimator
 */
internal data class SubmittedFrameTiming(
    val identity: FrameIdentity,
    val capture: ClockInstant?,
    val submission: ClockInstant,
    val input: SubmittedInputGeometry,
) {
    init {
        val captureToSubmission = capture?.let { submission.nanosSince(it) }
        val monotonic = submission.domain.kind.monotonic
        require(captureToSubmission == null || !monotonic || captureToSubmission >= 0) {
            "submission precedes capture on ${submission.domain}"
        }
    }
}

/**
 * The full timing of one result. Each later time is optional because a caller may not read that clock; every pair of
 * non-null instants on the same monotonic clock must be ordered capture <= submission <= inferenceResult <= emission.
 */
internal data class FrameTimingRecord(
    val submitted: SubmittedFrameTiming,
    val inferenceResult: ClockInstant?,
    val emission: ClockInstant?,
) {
    init {
        val ordered = listOfNotNull(submitted.capture, submitted.submission, inferenceResult, emission)
        for (i in ordered.indices) {
            for (j in i + 1 until ordered.size) {
                val gap = ordered[j].nanosSince(ordered[i])
                require(gap == null || !ordered[i].domain.kind.monotonic || gap >= 0) {
                    "timing goes backwards on ${ordered[i].domain}: $ordered"
                }
            }
        }
    }
}

/** Result of matching a callback against the [FrameTimingSequencer]. */
internal sealed interface FrameResultOutcome {
    /** The result belongs to the current session and is newer than every result accepted before it. */
    data class Accepted(val record: FrameTimingRecord) : FrameResultOutcome

    /** The result belongs to an earlier (or ended) session and must not be emitted. */
    data object StaleSession : FrameResultOutcome

    /** A newer frame of the same session was already accepted; emitting this one would reorder the output. */
    data class OutOfOrder(val latestAccepted: FrameIdentity) : FrameResultOutcome
}

/**
 * Assigns [FrameIdentity] values at submission and validates result ordering per session (#986).
 *
 * Submission instants must not go backwards on a monotonic clock; equal instants are allowed and still receive distinct
 * sequences. Thread-safe. Holds O(1) state: per-frame data lives in the caller's bounded store.
 */
internal class FrameTimingSequencer {
    private val lock = PlatformLock()
    private var generation: ULong = 0u
    private var active = false
    private var nextSequence: ULong = 0u
    private var lastSubmission: ClockInstant? = null
    private var latestAccepted: FrameIdentity? = null

    /** Starts a new session generation and returns it. Results of every earlier generation become stale. */
    fun startSession(): ULong = lock.withLock {
        generation += 1u
        active = true
        nextSequence = 0u
        lastSubmission = null
        latestAccepted = null
        generation
    }

    /** Ends the current session. Later submissions are refused and in-flight results become stale. */
    fun endSession() = lock.withLock {
        active = false
    }

    /**
     * Records a submission. Returns null without consuming a sequence when no session is active or when [submission]
     * goes backwards on a monotonic clock that the previous submission used.
     */
    fun submit(
        capture: ClockInstant?,
        submission: ClockInstant,
        input: SubmittedInputGeometry,
    ): SubmittedFrameTiming? = lock.withLock {
        if (!active) return@withLock null
        val previous = lastSubmission
        val step = previous?.let { submission.nanosSince(it) }
        if (step != null && submission.domain.kind.monotonic && step < 0) return@withLock null
        lastSubmission = submission
        nextSequence += 1u
        SubmittedFrameTiming(FrameIdentity(generation, nextSequence), capture, submission, input)
    }

    /** Matches one result to its submission, rejecting stale-session and reordered callbacks. */
    fun resolve(
        submitted: SubmittedFrameTiming,
        inferenceResult: ClockInstant?,
        emission: ClockInstant? = null,
    ): FrameResultOutcome = lock.withLock {
        val identity = submitted.identity
        if (!active || identity.sessionGeneration != generation) return@withLock FrameResultOutcome.StaleSession
        val latest = latestAccepted
        if (latest != null && identity.sequence <= latest.sequence) {
            return@withLock FrameResultOutcome.OutOfOrder(latest)
        }
        latestAccepted = identity
        FrameResultOutcome.Accepted(FrameTimingRecord(submitted, inferenceResult, emission))
    }
}

/**
 * Bounded correlation from an estimator key (MediaPipe's millisecond timestamp) to the [SubmittedFrameTiming] recorded
 * when that frame was submitted. When full, the oldest entry is evicted so a detector that drops callbacks cannot grow
 * memory; an evicted frame's late result then resolves to null (unknown), never to another frame's context.
 */
internal class SubmittedFrameTimingStore(private val capacity: Int) {
    private val lock = PlatformLock()
    private val entries = LinkedHashMap<Long, SubmittedFrameTiming>()

    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    /** Records [timing] under [key]. A duplicate key is refused so the first frame's context is never replaced. */
    fun record(key: Long, timing: SubmittedFrameTiming): Boolean = lock.withLock {
        if (entries.containsKey(key)) return@withLock false
        if (entries.size >= capacity) entries.remove(entries.keys.first())
        entries[key] = timing
        true
    }

    /** Removes and returns the timing recorded under [key], or null when unknown or evicted. */
    fun take(key: Long): SubmittedFrameTiming? = lock.withLock { entries.remove(key) }

    /** Forgets every entry, e.g. when the detector session ends. */
    fun clear() = lock.withLock { entries.clear() }

    fun size(): Int = lock.withLock { entries.size }
}

private val VALID_ROTATIONS: Set<Int> = setOf(0, 90, 180, 270)
