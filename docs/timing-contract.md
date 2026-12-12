# Tracking timing contract (clock domains and units)

Internal contract for frame timing provenance (#986). The holistic temporal join (#988) and any latency harness
consume it. It describes what the SDK records; it is not a latency measurement.

## Types (`kmp-facelink/src/commonMain/.../internal`)

| Type | Meaning |
|---|---|
| `TrackingClockKind` | Which physical clock a value was read from, and whether that clock is monotonic. |
| `TrackingClockDomain` | A kind plus an optional scope (camera id, capture-session instance). Values compare only when domains are equal, scope included. |
| `ClockInstant` | Integer nanoseconds on one domain. Unknown times are `null`, never `0` and never a reading from another clock. |
| `TimestampRole` | What was measured: `CAPTURE`, `SUBMISSION`, `PROCESSING`, or `MIXED` (more than one clock or role). |
| `SubmittedFrameTiming` | Frame identity (session generation + sequence), capture time (nullable), submission time and input geometry (size, mirror, rotation), all fixed at submission. |
| `FrameTimingRecord` | A submitted frame plus optional inference-result and emission times. |
| `TrackingTimestampSemantics` | Domain and role of each modality's public `timestampMs` value. |

## Rules

1. **Units.** Store nanoseconds. Convert with `ClockInstant.fromMillis`, `fromMicros`, `fromSeconds` (rounded to the
   nearest ns) or `fromRational` (CoreMedia `CMTime` value/timescale; a non-positive timescale stays unknown).
   Conversions reject overflow and non-finite input instead of clamping.
2. **No cross-clock arithmetic.** `nanosSince` returns `null` for different domains. Do not subtract a capture time from
   a processing time unless both are on the same domain.
3. **Roles are not interchangeable.** A submission or processing time is never stored in a capture field. A `MIXED`
   value is never joined, not even with values of the same kind.
4. **Ordering.** On a monotonic clock, capture <= submission <= inference result <= emission. Wall clocks are not
   checked because they can step.
5. **Identity.** Equal millisecond (or nanosecond) values still get distinct frame identities. A restart starts a new
   session generation; results of an earlier generation are stale. A result older than an already accepted result of
   the same session is out of order.
6. **Bounded memory.** Submission snapshots are kept in a fixed-capacity store; the oldest is evicted, and an evicted
   frame's late result is unknown, never matched to another frame.

## Platform mapping (current code)

| Source | Clock kind | Role | Notes |
|---|---|---|---|
| Android MediaPipe face/hand/body (shared or independent camera) | `ANDROID_ELAPSED_REALTIME`, ms | `SUBMISSION` | Read with `SystemClock.elapsedRealtime()` after RGBA conversion. In a shared session every modality's result for one frame carries the same value. |
| Android camera sensor timestamp (`ImageInfo.getTimestamp`, ns) | `ANDROID_ELAPSED_REALTIME` when `SENSOR_INFO_TIMESTAMP_SOURCE == REALTIME`, otherwise `ANDROID_CAMERA_SENSOR_UNKNOWN_TIMEBASE` scoped by camera | `CAPTURE` | Not recorded yet: capture time is `null` on Android. |
| iOS Vision hand/body | `UNIX_WALL_CLOCK`, ms | `PROCESSING` | `CLOCK_REALTIME` read separately by each tracker on its processing thread. |
| iOS AVCapture sample buffers (`CMSampleBufferGetPresentationTimeStamp`) | `APPLE_CAPTURE_SESSION_SYNC` scoped by session | `CAPTURE` | Not recorded yet. |
| iOS ARKit face | `APPLE_ARKIT_FRAME` | `MIXED` | `ARSession.currentFrame.timestamp` (seconds) read at anchor-update time with a `systemUptime` fallback. |

Sources:

- Android `SystemClock`: https://developer.android.com/reference/android/os/SystemClock
- Camera2 `SENSOR_TIMESTAMP` and `SENSOR_INFO_TIMESTAMP_SOURCE`:
  https://developer.android.com/reference/android/hardware/camera2/CaptureResult#SENSOR_TIMESTAMP,
  https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics#SENSOR_INFO_TIMESTAMP_SOURCE
- `AVCaptureSession.synchronizationClock` ("All capture output sample buffer timestamps are on the synchronization
  clock's timebase"): https://developer.apple.com/documentation/avfoundation/avcapturesession/synchronizationclock
- `ARFrame.timestamp` ("The time at which the frame was captured"; clock not documented):
  https://developer.apple.com/documentation/arkit/arframe/timestamp

## Holistic temporal join (#988)

`HolisticAssembler` (both `CompositeHolisticTracker`s) attaches modalities through `HolisticTemporalJoin` instead of
combining latest values. Each arriving result drives one aggregate immediately; nothing waits for other modalities.

| Situation | Behavior | Default (policy, not measured accuracy) |
|---|---|---|
| Other modality on the same clock, non-mixed role (Android: all; iOS: hand vs body) | Nearest buffered result by observation time; included only if within max skew | `maxSkewNanos` = 50 ms (~1.5 frames at 30 fps) |
| Other modality on an incomparable clock or `MIXED` role (iOS: ARKit face vs Vision) | Nearest buffered result by composite arrival time | within `maxArrivalAgeNanos` |
| Any candidate that arrived long before the driver | Excluded as `STALE`, even if its timestamp matches | `maxArrivalAgeNanos` = 150 ms |
| No result in this session | Excluded as `MISSING`; the driver is still emitted | - |
| Modality not active (failed, stalled, starting) | Excluded as `INACTIVE` | see availability policy (#987) |
| Equal timestamps for one modality | Second value is a duplicate and dropped | - |
| Equal skew to two candidates | The earlier observation wins (independent of arrival order) | - |
| Queue pressure | Oldest buffered result per modality evicted; drops counted | 4 results per modality |
| Restart | Buffers cleared; results stamped with an earlier session are refused | - |
| Body/hand arm fusion | Fused only if both are on a comparable clock and within max skew of each other; otherwise the fresher source (driver, else later arrival) is used alone and the reason is recorded (`ArmPairOutcome`) | `maxSkewNanos` |
| Aggregate `timestampMs` | Latest timestamp among included results; each modality keeps its own | - |

Availability (#987): stall timeout 2 s (twice the interval of the slowest configurable 1 fps thermal throttle) and
first-observation timeout 5 s, measured on the composite's monotonic arrival clock.

## Known gaps

- Public `timestampMs` values keep their existing meaning for compatibility; only internal code reads the domain and
  role from `TrackingTimestampSemantics`.
- Android does not yet read the sensor timestamp, and iOS Vision does not yet read the sample-buffer presentation time,
  so capture time is unknown on both. Recording them needs device verification of the timestamp source.
- iOS ARKit face reads the latest frame's timestamp at callback time instead of the anchor's own frame.
