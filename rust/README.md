# facelink-rust

Rust parity implementation of the temporal/selection core (design item R04), for coefficient-only input and for
landmark input with the verified MediaPipe aperture calibration, plus ports of the live `SmoothingConfig` smoothers.
Toolchain is pinned in `rust-toolchain.toml` (1.99.0); there are no third-party crates, and `Cargo.lock` is committed.

| Crate | Role |
|---|---|
| `facelink-core` | Pure state machine: 52-channel types, source ordering and latch, image-geometry guard, ESTIMATOR and MEDIAPIPE_APERTURE scalar fitting with the Face Mesh model contract, legacy One-Euro/category filters (f32), timestamp category filter (f64 state), live EMA and Kalman smoothers (f32), selection, Live Link lowering, and `face_tracking`: field-for-field mirror types of Kotlin `FaceTrackingData`. No file, network or camera APIs. |
| `facelink-replay` | JSONL readers/writers (`facelink-observation-replay/1` in, `facelink-observation-output/1` out; `facelink-live-smoother-replay/1` in, `facelink-live-smoother-output/1` out), the `facelink-face-tracking-snapshot/1` codec, strict duplicate-key-rejecting JSON parser, SHA-256, and the `facelink-replay` CLI. |
| `facelink-native` | Native session boundary: the safe Rust `NativeSession` API and the versioned C ABI declared in `crates/facelink-native/include/facelink_native.h` (`cdylib` + `staticlib`). One observation in, one atomic snapshot out, over the real `TrackingSession`. |

## CLI

```
facelink-replay [--overwrite] <input.jsonl> <output.jsonl> <40-hex-source-sha>
```

The input header's `schema_version` selects the reader: `facelink-live-smoother-replay/1` runs the live-smoother
contract below, a first line declaring `facelink-face-tracking-snapshot/1` decodes and re-encodes every snapshot row
(the source SHA is checked but not written), and anything else is read as `facelink-observation-replay/1`.
Exit 0 on success, 1 for rejected input, configuration or output path (nothing is written), 2 for a usage error.
An output that is the same file as the input is always refused; an existing output is refused unless `--overwrite` is given.
The result is written to an exclusively created sibling temporary file and then moved into place, so a failed run never truncates an existing report.

## Checks

```
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
```

CI runs these three checks with the pinned toolchain in the `rust-core` job of `.github/workflows/ci.yml`, then
`cargo run -p facelink-native --example native_host` and `crates/facelink-native/c/run_c_consumer.sh` (below).

`python3 scripts/kotlin_rust_parity.py` (also run by that job) replays every parity fixture through the Kotlin
`experimentalReplay` task and this crate at the current checkout, compares the two fresh outputs, and compares the
committed Kotlin reference with the fresh Kotlin output, so a Kotlin change that was not regenerated here fails CI.
It writes `build/kotlin-rust-parity/summary.json` with the source SHA, toolchain and one row per fixture.

`crates/facelink-replay/tests/parity/*.kotlin.jsonl` are outputs of the Kotlin `experimentalReplay` task, not of this crate.
Regenerate them only with Kotlin, and never widen the comparator tolerance (abs 2e-6, rel 1e-5).

## Supported subsets

`COEFFICIENT_ESTIMATOR_CALIBRATION_TEMPORAL_V1`: coefficient-only synthetic input, sparse presence, estimator-neutral
calibration fitting, explicit REPLACE / MAX / WEIGHTED selection, and the NONE, legacy One-Euro, legacy category-aware and
`timestamp-category-one-euro/v1` temporal algorithms.

`LANDMARK_APERTURE_CALIBRATION_TEMPORAL_V1`: everything above, for `LANDMARK_SYNTHETIC` input. The header declares one
MediaPipe estimator (model SHA-256, mirroring, input size; null means unknown), fit samples and frames carry normalized
`[x, y]` landmarks, and frames carry the source image size. Added behaviour, mirrored from Kotlin operation for operation:

- `INVALID_GEOMETRY` when a tracked frame's image size differs from the estimator input size, checked after the range check;
  an untracked frame with landmarks is `MALFORMED_NO_FACE`.
- `calibration.source` `ESTIMATOR` or `MEDIAPIPE_APERTURE`. The aperture source fits only for a model on the verified list
  (`face_landmarker.task` float16 v1) with input known not to be mirrored; anything else produces no profile, so the replay
  is refused. Producer ids use `personal-calibration:mediapipe-aperture:` for that source.
- Eyelid (`eyeBlinkLeft`, `eyeBlinkRight`) and inner-lip (`jawOpen`) apertures in pixels, abstaining on a landmark count
  other than 478, an endpoint outside the image, or a width under 1 px.

`scripts/generate_landmark_parity_inputs.py` writes the landmark fixtures; their `.kotlin.jsonl` references still come
from Kotlin. `*.reject.input.jsonl` fixtures must be refused by both implementations with no output.

`LIVE_SMOOTHER_V1` (`facelink-live-smoother-replay/1`, fixtures `tests/parity/live_*`): one live blend-shape smoother
on its own, as `SmoothingConfig.createFaceSmoother()` builds it. The header names the config (`EMA`, `ONE_EURO`,
`CATEGORY_AWARE` or `KALMAN`); each following record is a `frame` (sparse coefficients and timestamp, passed to
`smooth`) or a `reset`. Output rows repeat each record with the smoothed coefficients. Mirrored from Kotlin operation
for operation, in f32:

- `ExponentialMovingAverage`: first frame after construction or reset passes through; a channel seen for the first
  time blends with itself; absent channels keep their state; timestamps are ignored.
- `KalmanBlendShapeSmoother`: constant-velocity model per channel with one global timestamp; the first frame and any
  non-advancing timestamp re-seed every present channel (the stored timestamp follows the frame backwards); the
  look-ahead is output-only and clamped to [0, 1], and the non-predicted output is clamped too.
- `OneEuroFilter` and `CategoryAwareSmoother`: the legacy filters above.
- The Kotlin constructor checks (`alpha` in [0, 1], positive noise and cutoffs, non-negative `predictionFrames`,
  `beta`, `predictionMs`) run on the parsed f32 values, so a value that is positive only before narrowing is refused.

When a tracker resets its smoother (start, stop, tracking loss) is platform policy and is not part of this contract.
`scripts/generate_live_smoother_parity_inputs.py` writes the live inputs; their `.kotlin.jsonl` references still come
from Kotlin, and `tools/facelink_conformance/compare_live_smoother_outputs.py` compares them with the same tolerance.

`FACE_TRACKING_SNAPSHOT_V1` (`facelink-face-tracking-snapshot/1`): one Kotlin `FaceTrackingData` frame as one JSON
object, decoded into `facelink_core::face_tracking::FaceTrackingData` and encoded back by
`facelink-replay/src/snapshot.rs`, with no serde or other crate. The Rust types carry exactly the Kotlin constructor
properties of `FaceTrackingData`, `HeadTransform`, `GazeData`, `FaceLandmark`, `TrackedFace`, `ThermalState`,
`TrackingContextEpoch` (with `EstimatorArtifact`, `PlatformIdentity`, `DimensionValue`, `TransformSpec`) and
`FaceObservationProvenance` (with `AppliedTransform`), in the Kotlin widths (`Float` f32, `Int` i32, `Long` i64,
`ULong` u64).

- Blend shape maps are stored and written in Live Link order, keyed by ARKit name; an absent channel stays absent and
  a measured `0.0` stays present. Blend shape sets are arrays of names without duplicates. `HeadTransform` keeps the
  six-float pose (`legacy_pose()`) and the optional matrix; `null` and `[]` landmarks stay distinct.
- Every key is required (nullable properties are written as `null`), unknown keys and versions are refused, integers
  are canonical decimal strings, floats must be finite `f32`, and the strict reader refuses duplicate keys and
  NaN/infinity. The Kotlin `init` checks are enforced, including Kotlin's own notion of a blank string.
- Gaps, because Kotlin does not carry them: there is one clock (`timestamp_ms`), with no separate capture, result or
  emit time and no prediction age; there is no per-channel confidence or validity beyond presence; `faces[0]` is not
  checked against the top-level fields and the matrix length is not checked. Derived Kotlin properties (combined gaze,
  epoch fingerprints) are not written. NaN and infinity, which Kotlin floats can hold, are not representable.

`tests/snapshot/face_tracking_snapshots.kotlin.jsonl` is written by the Kotlin jvmTest `FaceTrackingSnapshotExport`
(`./gradlew :kmp-facelink:exportFaceTrackingSnapshots -PsnapshotOutput=<path>`) from synthetic `FaceTrackingData`
instances built with the public constructors; `FaceTrackingSnapshotJsonTest` fails when it is stale. `cargo test`
decodes and re-encodes it, and `kotlin_rust_parity.py` repeats that on a fresh export and compares with
`tools/facelink_conformance/compare_face_tracking_snapshots.py` exactly, numbers as `f32` bit patterns (the JDK and
Rust spell some floats differently). This is a conformance format, not a per-frame transport.

The candidate session's own duplicate/out-of-order check is not implemented: the processor rejects those frames earlier, so it is unreachable.
The JSON reader also rejects lone surrogate escapes, which is stricter than the Python validator.

`NATIVE_SESSION_C_ABI_V1` (`facelink-native`, `FLN_ABI_VERSION 1`): a host that runs its own camera and estimator
submits one observation per estimator result and reads the latest snapshot, with no Kotlin runtime and no per-frame
JSON. The header documents every rule; in short:

- Observation (`FlnObservation`, schema 1): 52 floats in Live Link order with a `present_mask` (a clear bit is absent,
  the float is ignored; a set bit with `0.0` is a measured rest value), source session / configuration id, epoch and
  processing revision (the core's `SourceContext`), `timestamp_ms` on the host monotonic clock, an optional
  `result_timestamp_ms` on the same clock (source age = result - capture; minimal optional extension, the library
  reads no clock), and an optional head pose in the legacy six-float contract (degrees, metres) with an optional
  column-major 4x4 matrix. Unknown schema, clock, head space, matrix layout or flag bits are refused before the core.
- Session: `fln_session_create` / `configure` / `submit` / `read_latest` / `reset` / `release`, plus
  `fln_get_capabilities`, `fln_channel_name` and `fln_last_error` (per thread). Handles come from a bounded registry
  (`FLN_MAX_SESSIONS`) and are never reused, so a released handle is `FLN_STATUS_STALE_HANDLE`, not a use-after-free.
  Every caller struct carries `struct_size`; the config carries `abi_version`. Panics are caught at the boundary.
- `submit` runs the core synchronously on the calling thread. Accepted and no-face outcomes replace the single
  snapshot slot (latest wins, `unread_replaced` counts snapshots nobody read); a core rejection is returned to the
  submitter and leaves the snapshot. `reset` and `configure` start a new `session_generation` with a fresh core and no
  snapshot. One mutex per session serializes calls, so a reader never sees a torn snapshot.
- Snapshot (`FlnSnapshot`, schema 1): `raw` (estimator), `processed` (core `trial`, `processed_applied` names the
  temporal filter) and `published` (`published_plane` says RAW for BASELINE/SHADOW, PROCESSED for SELECTED, so a
  renderer does not filter twice), each with its present mask; head pose passed through unprocessed.
- Not in v1, reported as unsupported by `fln_get_capabilities` and never faked: landmarks, calibration profiles,
  selection routes, gaze, multiple faces, per-channel confidence, head pose processing.

Tests: `tests/header_sync.rs` parses the hand-written header and compares every constant, prototype, struct field,
offset and size with the Rust side; `tests/abi_replay_parity.rs` feeds every committed replay trace the ABI can
express (no profile, routes or landmarks) through the C functions and compares status, rejection, estimator, trial and
published with the Kotlin `experimentalReplay` references at the parity tolerance; `tests/abi_golden.rs` covers the
shared Live Link fixture, sides, units, matrix layout, absent vs zero, schema/length/ABI refusals, ordering, reset and
stale handles, and runs its oracle against single-stage mutations; `tests/lifecycle.rs`, `tests/capacity.rs` and
`tests/allocation.rs` cover restart, calls racing a release, concurrent readers, backpressure, the registry bound and
zero net heap growth while streaming.

`crates/facelink-native/c/run_c_consumer.sh [--bench]` builds the crate in release, stages the header and the static
and dynamic libraries out of tree, compiles `c/consumer_smoke.c` with the system C compiler against the staged copies,
runs both binaries and prints a receipt (git SHA, toolchains, SHA-256 of header, source and libraries).
`cargo bench -p facelink-native --bench ffi_copy` measures the core alone, the Rust session, a C submit and a C read
on prebuilt inputs (no inference).

## Not supported

Landmark detection itself (the core only reads landmarks it is given), native camera capture, and JNI or Swift
bindings and packaged Android (AAR) or iOS (XCFramework) artifacts of `facelink-native`. None of these exist as stubs. `SmoothingConfig.NeuroPredictive` (placeholder weights) has no port.
