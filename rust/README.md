# facelink-rust

Rust parity implementation of the coefficient-only temporal/selection core (design item R04).
Toolchain is pinned in `rust-toolchain.toml` (1.99.0); there are no third-party crates, and `Cargo.lock` is committed.

| Crate | Role |
|---|---|
| `facelink-core` | Pure state machine: 52-channel types, source ordering and latch, ESTIMATOR scalar fitting, legacy One-Euro/category filters (f32), timestamp category filter (f64 state), selection, Live Link lowering. No file, network or camera APIs. |
| `facelink-replay` | JSONL reader/writer (`facelink-observation-replay/1` in, `facelink-observation-output/1` out), strict duplicate-key-rejecting JSON parser, SHA-256, and the `facelink-replay` CLI. |

## CLI

```
facelink-replay [--overwrite] <input.jsonl> <output.jsonl> <40-hex-source-sha>
```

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

## Supported subset

`COEFFICIENT_ESTIMATOR_CALIBRATION_TEMPORAL_V1`: coefficient-only synthetic input, sparse presence, estimator-neutral
calibration fitting, explicit REPLACE / MAX / WEIGHTED selection, and the NONE, legacy One-Euro, legacy category-aware and
`timestamp-category-one-euro/v1` temporal algorithms.

The candidate session's own duplicate/out-of-order check is not implemented: the processor rejects those frames earlier, so it is unreachable.
The JSON reader also rejects lone surrogate escapes, which is stricter than the Python validator.

## Not supported

Aperture, landmark extraction, native camera capture, and any FFI binding (JNI, Swift). None of these exist as stubs.
