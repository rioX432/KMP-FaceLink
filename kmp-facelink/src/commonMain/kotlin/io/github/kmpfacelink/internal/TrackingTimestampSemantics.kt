package io.github.kmpfacelink.internal

import io.github.kmpfacelink.model.TrackingModality

/**
 * What the public `timestampMs` of one modality's tracking data actually measures (#986).
 *
 * Public `timestampMs` fields keep their existing values for compatibility. Internal consumers (the holistic join, a
 * latency harness) must interpret them through this descriptor instead of assuming that every modality's value is a
 * capture time on a shared clock.
 */
internal data class TrackingTimestampSemantics(
    val domain: TrackingClockDomain,
    val role: TimestampRole,
) {
    /** The instant a `timestampMs` value denotes on [domain]. */
    fun instantOfMillis(timestampMs: Long): ClockInstant = ClockInstant.fromMillis(domain, timestampMs)

    /**
     * True when values described by this and [other] may be subtracted to measure skew. Requires the same clock and
     * a role that does not mix clocks; a [TimestampRole.MIXED] value is never compared, not even with itself.
     */
    fun isJoinableWith(other: TrackingTimestampSemantics): Boolean =
        domain == other.domain && role != TimestampRole.MIXED && other.role != TimestampRole.MIXED

    companion object {
        /**
         * Android MediaPipe face/hand/body trackers in a shared camera session: `SharedCameraSession` stamps each frame
         * with `SystemClock.elapsedRealtime()` after RGBA conversion and fans the same value out to every consumer,
         * which passes it to MediaPipe and receives it back in the result. It is a submission (delivery) time, not
         * the sensor capture time, but every modality's result for one frame carries the identical value.
         */
        val ANDROID_MEDIAPIPE_SHARED_DELIVERY: TrackingTimestampSemantics = TrackingTimestampSemantics(
            domain = TrackingClockDomain(TrackingClockKind.ANDROID_ELAPSED_REALTIME),
            role = TimestampRole.SUBMISSION,
        )

        /**
         * iOS Vision hand/body trackers: each reads `CLOCK_REALTIME` on its processing thread when the sample buffer
         * arrives. Wall-clock processing time, read independently per tracker, so the same frame gets different values
         * in different modalities.
         */
        val IOS_VISION_PROCESSING_WALL_CLOCK: TrackingTimestampSemantics = TrackingTimestampSemantics(
            domain = TrackingClockDomain(TrackingClockKind.UNIX_WALL_CLOCK),
            role = TimestampRole.PROCESSING,
        )

        /**
         * iOS ARKit face tracker: `ARSession.currentFrame.timestamp` read when the anchor update arrives, falling back
         * to `NSProcessInfo.systemUptime` when no frame is available. Apple does not document which clock
         * `ARFrame.timestamp` uses, and the value can come from a newer frame or from the fallback clock, so it is [TimestampRole.MIXED] and never joined with other modalities.
         */
        fun iosArkitFace(sessionScope: String?): TrackingTimestampSemantics = TrackingTimestampSemantics(
            domain = TrackingClockDomain(TrackingClockKind.APPLE_ARKIT_FRAME, sessionScope),
            role = TimestampRole.MIXED,
        )

        /** Per-modality semantics of the Android holistic composite (all modalities share one camera session). */
        val ANDROID_HOLISTIC: Map<TrackingModality, TrackingTimestampSemantics> =
            TrackingModality.entries.associateWith { ANDROID_MEDIAPIPE_SHARED_DELIVERY }

        /** Per-modality semantics of the iOS holistic composite (ARKit face, Vision hand and body). */
        val IOS_HOLISTIC: Map<TrackingModality, TrackingTimestampSemantics> = mapOf(
            TrackingModality.FACE to iosArkitFace(sessionScope = null),
            TrackingModality.HAND to IOS_VISION_PROCESSING_WALL_CLOCK,
            TrackingModality.BODY to IOS_VISION_PROCESSING_WALL_CLOCK,
        )
    }
}
