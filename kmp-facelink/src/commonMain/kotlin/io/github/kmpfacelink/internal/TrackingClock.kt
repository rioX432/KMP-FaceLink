package io.github.kmpfacelink.internal

/**
 * The physical clock a tracking timestamp was read from (#986).
 *
 * Two instants can only be subtracted or ordered when they share the same [TrackingClockDomain]. The kinds below are
 * mapped from platform documentation; see `docs/timing-contract.md` for the full contract.
 *
 * @property monotonic whether readings never go backwards within one domain. Ordering checks are only enforced for
 *   monotonic kinds; a wall clock may be adjusted by the user or by network time.
 */
internal enum class TrackingClockKind(val monotonic: Boolean) {
    /**
     * Android `SystemClock.elapsedRealtime()` / `elapsedRealtimeNanos()`: time since boot, including deep sleep.
     * Also the timebase of camera sensor timestamps when `SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME`.
     * https://developer.android.com/reference/android/os/SystemClock
     * https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics#SENSOR_INFO_TIMESTAMP_SOURCE
     */
    ANDROID_ELAPSED_REALTIME(monotonic = true),

    /**
     * Camera2 `SENSOR_TIMESTAMP` when `SENSOR_INFO_TIMESTAMP_SOURCE == UNKNOWN`: monotonic nanoseconds comparable only
     * with other captures from the same camera device, not with any other time source. Scope it by camera id.
     * https://developer.android.com/reference/android/hardware/camera2/CaptureResult#SENSOR_TIMESTAMP
     */
    ANDROID_CAMERA_SENSOR_UNKNOWN_TIMEBASE(monotonic = true),

    /**
     * Presentation timestamps of AVCapture output sample buffers, which are on the owning session's
     * `AVCaptureSession.synchronizationClock` timebase (`masterClock` before iOS 15.4). Scope it by session instance.
     * https://developer.apple.com/documentation/avfoundation/avcapturesession/synchronizationclock
     */
    APPLE_CAPTURE_SESSION_SYNC(monotonic = true),

    /**
     * `ARFrame.timestamp` ("The time at which the frame was captured", a `TimeInterval` in seconds). Apple does not
     * document which host clock it uses, so it is never compared with any other kind. Scope it by ARSession instance.
     * https://developer.apple.com/documentation/arkit/arframe/timestamp
     */
    APPLE_ARKIT_FRAME(monotonic = true),

    /** Unix wall-clock time (`CLOCK_REALTIME`). Not monotonic: it can step when the system time is changed. */
    UNIX_WALL_CLOCK(monotonic = false),
}

/**
 * One concrete clock. [scope] distinguishes clocks of the same kind that are not mutually comparable, for example two
 * capture sessions' synchronization clocks or two cameras with an unknown sensor timebase. Instants compare only when
 * their domains are equal, scope included.
 */
internal data class TrackingClockDomain(
    val kind: TrackingClockKind,
    val scope: String? = null,
)

/** What a timestamp measured, independently of which clock read it. */
internal enum class TimestampRole {
    /** Sensor exposure / frame capture time reported by the platform. */
    CAPTURE,

    /** The time the SDK handed (or fanned out) the frame to an estimator. Never relabelled as capture time. */
    SUBMISSION,

    /** A clock read on the SDK's processing thread after the frame arrived. Never relabelled as capture time. */
    PROCESSING,

    /** The value may come from more than one clock or role (e.g. a capture time with a processing-time fallback). */
    MIXED,
}

/**
 * A point in time on one [TrackingClockDomain], stored as integer nanoseconds so millisecond collisions do not lose
 * ordering. Unknown times are represented by a null `ClockInstant?`, never by zero or a substituted clock reading.
 */
internal data class ClockInstant(
    val domain: TrackingClockDomain,
    val nanos: Long,
) {
    /** True when [other] was read from the same clock, so subtraction and ordering are meaningful. */
    fun isComparableTo(other: ClockInstant): Boolean = domain == other.domain

    /** Nanoseconds from [earlier] to this instant, or null when the two instants are on different clocks. */
    fun nanosSince(earlier: ClockInstant): Long? = if (isComparableTo(earlier)) nanos - earlier.nanos else null

    /** Whole milliseconds, rounded toward negative infinity so pre-epoch values are not shifted forward. */
    fun toMillisFloor(): Long = nanos.floorDiv(CLOCK_NANOS_PER_MILLI)

    companion object {
        /** Converts whole milliseconds. Rejects values whose nanosecond form would overflow [Long]. */
        fun fromMillis(domain: TrackingClockDomain, millis: Long): ClockInstant {
            require(millis in MIN_MILLIS..MAX_MILLIS) { "millis out of nanosecond range: $millis" }
            return ClockInstant(domain, millis * CLOCK_NANOS_PER_MILLI)
        }

        /** Converts whole microseconds. Rejects values whose nanosecond form would overflow [Long]. */
        fun fromMicros(domain: TrackingClockDomain, micros: Long): ClockInstant {
            require(micros in MIN_MICROS..MAX_MICROS) { "micros out of nanosecond range: $micros" }
            return ClockInstant(domain, micros * CLOCK_NANOS_PER_MICRO)
        }

        /**
         * Converts a seconds value such as `ARFrame.timestamp` or `CMTimeGetSeconds`, rounding to the nearest
         * nanosecond. Rejects non-finite or out-of-range values instead of clamping them.
         */
        fun fromSeconds(domain: TrackingClockDomain, seconds: Double): ClockInstant {
            require(seconds.isFinite()) { "seconds must be finite: $seconds" }
            val nanos = seconds * CLOCK_NANOS_PER_SECOND
            require(nanos >= Long.MIN_VALUE.toDouble() && nanos < Long.MAX_VALUE.toDouble()) {
                "seconds out of nanosecond range: $seconds"
            }
            return ClockInstant(domain, kotlin.math.round(nanos).toLong())
        }

        /**
         * Converts a rational media time (`CMTime.value / CMTime.timescale`) exactly when possible. Returns null for a
         * non-positive timescale, which CoreMedia uses for invalid times, so an invalid time stays unknown.
         */
        fun fromRational(domain: TrackingClockDomain, value: Long, timescale: Int): ClockInstant? {
            if (timescale <= 0) return null
            val whole = value / timescale
            val remainder = value % timescale
            require(whole in MIN_SECONDS..MAX_SECONDS) { "media time out of nanosecond range: $value/$timescale" }
            return ClockInstant(domain, whole * CLOCK_NANOS_PER_SECOND + remainder * CLOCK_NANOS_PER_SECOND / timescale)
        }
    }
}

internal const val CLOCK_NANOS_PER_MICRO: Long = 1_000L
internal const val CLOCK_NANOS_PER_MILLI: Long = 1_000_000L
internal const val CLOCK_NANOS_PER_SECOND: Long = 1_000_000_000L
private const val MAX_MILLIS: Long = Long.MAX_VALUE / CLOCK_NANOS_PER_MILLI
private const val MIN_MILLIS: Long = Long.MIN_VALUE / CLOCK_NANOS_PER_MILLI
private const val MAX_MICROS: Long = Long.MAX_VALUE / CLOCK_NANOS_PER_MICRO
private const val MIN_MICROS: Long = Long.MIN_VALUE / CLOCK_NANOS_PER_MICRO

// One second of headroom keeps `whole * 1e9 + fraction` inside Long for any fraction below one second.
private const val MAX_SECONDS: Long = Long.MAX_VALUE / CLOCK_NANOS_PER_SECOND - 1
private const val MIN_SECONDS: Long = Long.MIN_VALUE / CLOCK_NANOS_PER_SECOND + 1
