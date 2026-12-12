package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.TrackingContextEpoch

/** Immutable runtime objects captured for one MediaPipe LIVE_STREAM submission. */
internal data class SubmittedFrameContext(
    val epoch: TrackingContextEpoch,
    val resultProcessor: FaceResultProcessor,
)

/** Atomic timestamp-to-submission-context correlation for MediaPipe LIVE_STREAM callbacks. */
internal class SubmittedFrameContextStore {
    private val contexts = mutableMapOf<Long, SubmittedFrameContext>()

    @Synchronized
    fun record(timestampMs: Long, context: SubmittedFrameContext) {
        // put() would replace the original context before the check could reject the duplicate.
        check(!contexts.containsKey(timestampMs)) { "Duplicate in-flight timestamp: $timestampMs" }
        contexts[timestampMs] = context
    }

    @Synchronized
    fun take(timestampMs: Long): SubmittedFrameContext? = contexts.remove(timestampMs)

    @Synchronized
    fun discard(timestampMs: Long) {
        contexts.remove(timestampMs)
    }

    @Synchronized
    fun clear() {
        contexts.clear()
    }

    @Synchronized
    fun size(): Int = contexts.size
}
