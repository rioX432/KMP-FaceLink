package io.github.kmpfacelink.capture

/**
 * Platform storage seam for research takes, with the same publication rule as guided capture.
 *
 * A take is written into an incomplete location and becomes visible only through [publish], which
 * must be atomic (a same-volume rename on both platforms). Nothing incomplete is ever listed by
 * [publishedTakeIds]. Implementations stay inside the capture-owned root and never log payloads.
 */
internal interface ResearchTakeStore {
    /** Creates an empty incomplete location for [takeId] and returns its opaque handle. */
    fun createIncomplete(takeId: String): String

    /** Appends [bytes] to [file] inside an incomplete location. */
    fun append(handle: String, file: String, bytes: ByteArray)

    /** Atomically makes every file of [handle] visible as [takeId], or throws and publishes nothing. */
    fun publish(handle: String, takeId: String)

    /** Removes an incomplete location and everything in it. */
    fun discard(handle: String)

    fun publishedTakeIds(): List<String>

    /** Whole published file, or null when absent. */
    fun readPublished(takeId: String, file: String): ByteArray?
}

/** Stable reasons a research take was not published; no payload content is ever included. */
internal enum class ResearchCaptureFailure(val category: CaptureFailureCategory) {
    AUTHORIZATION(CaptureFailureCategory.CONFIGURATION),
    INVALID_FORMAT(CaptureFailureCategory.INTEGRITY),
    NON_MONOTONIC_CLOCK(CaptureFailureCategory.INTEGRITY),
    STORAGE_CAP(CaptureFailureCategory.CAPACITY),
    RECORD_CAP(CaptureFailureCategory.CAPACITY),
    WRITE(CaptureFailureCategory.STREAM_WRITE),
    CANCELLED(CaptureFailureCategory.STREAM_WRITE),
}

internal class ResearchCaptureException(
    val failure: ResearchCaptureFailure,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
