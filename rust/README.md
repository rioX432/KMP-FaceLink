# facelink-rust

Rust parity implementation of the temporal/selection core (design item R04), for coefficient-only input and for
landmark input with the verified MediaPipe aperture calibration, plus ports of the live `SmoothingConfig` smoothers.
Toolchain is pinned in `rust-toolchain.toml` (1.99.0); there are no third-party crates, and `Cargo.lock` is committed.

| Crate | Role |
|---|---|
| `facelink-core` | Pure state machine: 52-channel types, source ordering and latch, image-geometry guard, ESTIMATOR and MEDIAPIPE_APERTURE scalar fitting with the Face Mesh model contract, legacy One-Euro/category filters (f32), timestamp category filter (f64 state), live EMA and Kalman smoothers (f32), selection, Live Link lowering, and `face_tracking`: field-for-field mirror types of Kotlin `FaceTrackingData`. No file, network or camera APIs. |
| `facelink-replay` | JSONL readers/writers (`facelink-observation-replay/1` in, `facelink-observation-output/1` out; `facelink-live-smoother-replay/1` in, `facelink-live-smoother-output/1` out), the `facelink-face-tracking-snapshot/1` codec, strict duplicate-key-rejecting JSON parser, SHA-256, and the `facelink-replay` CLI. |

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

CI runs these three checks with the pinned toolchain in the `rust-core` job of `.github/workflows/ci.yml`.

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

## Not supported

Landmark detection itself (the core only reads landmarks it is given), native camera capture, and any FFI binding (JNI,
Swift). None of these exist as stubs. `SmoothingConfig.NeuroPredictive` (placeholder weights) has no port.
