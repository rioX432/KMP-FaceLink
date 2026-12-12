# ADR 0001: Implementation language and boundaries of the tracking core

- **Status:** Proposed — not decided. Recording this ADR does not approve any port, migration,
  default change, release or consumer move.
- **Date:** 2026-12-12
- **Issue:** #1016, work item A (baseline audit and ADR)
- **Baseline:** master `28575e947ab85809a1d12000942f9d5899f9b96e`
- **Decider:** repository owner

## Context

#1016 proposes evolving KMP-FaceLink from a Kotlin-centric SDK into a language-independent,
face-first tracking engine, with Rust as the leading candidate for the reusable real-time core. It
asks for an audited baseline and a comparison of Kotlin-only, Kotlin+Rust and Rust-first options
before any implementation is locked. This ADR records the facts at the baseline and the open
decisions. Statements cite the files they come from.

### Baseline facts

| Area | Fact | Source |
| --- | --- | --- |
| Toolchains | Kotlin 2.3.10; Rust 1.99.0 pinned, no third-party crates, `Cargo.lock` committed | `gradle/libs.versions.toml`, `rust/rust-toolchain.toml`, `rust/README.md` |
| Estimators | Android MediaPipe Tasks 0.10.35 + CameraX 1.5.1; iOS ARKit / Vision; JVM OpenSeeFace via ONNX Runtime 1.24.2; wasmJs MediaPipe Tasks Vision JS | `gradle/libs.versions.toml`, `kmp-facelink/src/{androidMain,iosMain,jvmMain,wasmJsMain}` |
| Core targets | `kmp-facelink`: Android, iosArm64, iosSimulatorArm64, JVM, wasmJs | `kmp-facelink/build.gradle.kts` |
| Module scope | 18 Gradle projects, classified in the tracking-scope inventory; five are removal candidates pending an owner decision | `docs/migration/tracking-scope.json`, `docs/migration/tracking-only.md` |
| Native consumers | C bridge polls the latest frame (iOS: Objective-C over the Kotlin/Native framework; Android: Kotlin facade); Unity and React Native build on it | `kmp-facelink-cbridge/README.md` |
| Wire contracts | Legacy `BlendShape.ordinal` `float[52]` and Live Link 52-name order; six-float head transform | `kmp-facelink-cbridge/README.md`, `kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/LiveLinkBlendShapes.kt` |
| Missing vs zero | Sparse maps carry only measured shapes; `DensifiedBlendShapes` records presence when flattening; the C bridge's Live Link getter 0-fills absent channels | `kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/DensifiedBlendShapes.kt`, `kmp-facelink-cbridge/README.md` |
| Rust in CI | `rust-core` job: `cargo fmt`, `clippy -D warnings`, `cargo test --locked`, replay tooling tests, `scripts/kotlin_rust_parity.py` | `.github/workflows/ci.yml` |
| Rust publication | Workspace `publish = false`; crates declare no `license` field; no FFI binding exists, not even as a stub | `rust/Cargo.toml`, `rust/crates/*/Cargo.toml`, `rust/README.md` |
| Distribution | GitHub Packages (Maven) and SwiftPM binary targets built by `publish-github-packages.yml`; the repository is private, so SwiftPM uses authenticated asset URLs | `.github/workflows/publish-github-packages.yml`, `scripts/generate-package-swift.py` |

### Rust parity inventory

`rust/crates/facelink-core` is a pure state machine (no file, network or camera API);
`rust/crates/facelink-replay` reads `facelink-observation-replay/1` JSONL and writes
`facelink-observation-output/1`. Parity is checked by replaying every fixture in
`rust/crates/facelink-replay/tests/parity/` through the Kotlin `experimentalReplay` task
(`kmp-facelink/build.gradle.kts`) and the Rust CLI at the same commit, with a fixed comparator
tolerance (abs 2e-6, rel 1e-5) (`rust/README.md`, `scripts/kotlin_rust_parity.py`).

| Algorithm | Kotlin source | Rust source | Parity status |
| --- | --- | --- | --- |
| 52-channel types, source ordering and latch, raw-input guard (non-finite, out-of-range, image geometry) | `experimental/ExperimentalFaceProcessor.kt`, `experimental/ExperimentalRawInputGuard.kt` | `facelink-core/src/{channel,types,session}.rs` | Ported; replay fixtures |
| Personal calibration, `ESTIMATOR` and `MEDIAPIPE_APERTURE` sources, Face Mesh model contract | `calibration/PersonalFaceCalibration.kt`, `calibration/MediaPipeAperture.kt`, `calibration/MediaPipeFaceMeshContract.kt` | `facelink-core/src/{calibration,aperture}.rs` | Ported; replay fixtures |
| Legacy One Euro and category-aware smoothing (f32) | `util/OneEuroFilter.kt`, `util/CategoryAwareSmoother.kt` | `facelink-core/src/one_euro_legacy.rs` | Ported; replay fixtures |
| Timestamp-driven One Euro (f64 state) | `experimental/TimestampAwareOneEuro.kt` | `facelink-core/src/one_euro_timestamp.rs` | Ported; replay fixtures |
| Explicit REPLACE / MAX / WEIGHTED selection between estimator and alternative | `model/CandidateObservation.kt` and the experimental processor | `facelink-core/src/selection.rs` | Ported; replay fixtures |
| Live Link and legacy six-float pose lowering | `model/LiveLinkBlendShapes.kt` | `facelink-core/src/legacy_adapter.rs` | Ported |
| Geometric blend shape enhancement and solvers | `util/BlendShapeEnhancer.kt`, `util/MouthSolvers.kt`, `util/CheekBrowSolvers.kt`, `util/LandmarkSolvers.kt`, `util/ExpressionCorrelator.kt` | — | Kotlin only |
| Cheek-puff contour detector and research candidates | `util/CheekPuffContourDetector.kt`, `research/` | — | Kotlin only |
| Gaze from blend shapes | `util/GazeEstimator.kt` | — | Kotlin only |
| Kalman and N-euro smoothers | `util/KalmanBlendShapeSmoother.kt`, `util/NeuroPredictorSmoother.kt` | — | Kotlin only |
| Head transform derivation and continuity | `util/TransformUtils.kt`, `util/Quaternion.kt`, `internal/FaceAnchorContinuity.kt` | — | Kotlin only |
| Hand/body smoothing, gesture classification, arm fusion, pose lifting | `util/Hand*`, `util/Body*`, `util/*Gesture*`, `internal/ArmFusionProcessor.kt`, `util/StatisticalPoseLifter.kt` | — | Kotlin only |
| Monocular depth (Android LiteRT) | `kmp-facelink/src/androidMain/.../internal/depth/` | — | Kotlin only |
| Landmark detection itself | Platform estimators | — | Out of scope for the core (`rust/README.md`) |

Kotlin paths are relative to `kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/` unless
shown otherwise. The Rust subset is the experimental temporal/selection path; the default
production face path (enhancer, solvers, legacy smoothers inside the trackers) is only partly
covered by it.

### FFI boundary candidates by call frequency

| Frequency | Crossing | Payload at the baseline | Candidate mechanism (to evaluate) |
| --- | --- | --- | --- |
| Every frame (camera rate) | Observation in → atomic snapshot out | Sparse 52-channel coefficients with presence, optional normalized landmarks (478 points for the aperture readout), image size and one millisecond timestamp (`ObservationFrame` in `facelink-core/src/types.rs`); out: a `FrameOutcome` with selection provenance and a processing receipt. #1016 asks to add separate capture and result clocks | C ABI over caller-owned fixed buffers; JNI with direct buffers or primitive arrays; Swift through the C header; Wasm linear memory. No per-frame JSON and no camera frames (estimators stay in the host) |
| Every frame, consumer side | Latest-snapshot read by Unity / React Native / an external renderer | Today: legacy `float[52]` + `float[6]` polling (`kmp-facelink-cbridge/README.md`) | Same bounded latest-frame model, versioned |
| Per session | Create, configure, reset, release; calibration enrollment and profile freeze | Config objects, enrollment samples | A generated binding (for example UniFFI) or a small hand-written C API; latency-insensitive |
| On state change | Tracking loss, reacquisition, errors | Enums and reasons | Callback or polled status; low frequency |
| Offline | Replay, conformance, evaluation | JSONL files | Existing `facelink-replay` CLI and Python tooling; no FFI needed |

## Options

### A. Kotlin-only

Keep the KMP core as the single implementation; Rust stays a parity oracle and test harness.

- For: no new toolchain inside shipped artifacts; existing Kotlin/Native frameworks, SKIE Swift API
  (`kmp-facelink/build.gradle.kts` applies `libs.plugins.skie`) and Kotlin/Wasm target keep working.
- Against: a native consumer (Unity, React Native, a Rust renderer) keeps depending on the Kotlin
  runtime on every frame, which #1016 wants to avoid; the browser path stays tied to Kotlin/Wasm.
- Cost: lowest; the parity harness keeps its value as a regression oracle.

### B. Kotlin + Rust (staged hybrid)

Rust owns a versioned observation → snapshot core, starting with the subset already ported; Kotlin
keeps platform estimator adapters, camera/lifecycle ownership and the public KMP API, calling Rust
through JNI (Android/JVM), cinterop (iOS) and a Wasm import. Native consumers link the Rust core
directly.

- For: reuses the ported subset and its parity fixtures; lets each stage be compared with the Kotlin
  baseline on identical input before adoption; native consumers can skip Kotlin per frame.
- Against: two implementations during migration; Rust static/shared libraries must be packaged into
  every AAR ABI and XCFramework slice, and the publish workflow has no Rust step today; the default
  face path (enhancer, solvers) still has to be ported or kept in Kotlin.
- Cost: medium, incremental; each stage can be rolled back independently.

### C. Rust-first

Rust becomes the only core implementation; the Kotlin API becomes a binding over it.

- For: one implementation of the numerical core for every language.
- Against: largest port (every "Kotlin only" row above); highest risk to public Kotlin/Swift API
  compatibility and to the wire contracts; no evidence yet that Rust improves latency, quality or
  memory on any target.
- Cost: highest; rollback means keeping the Kotlin core alive anyway.

## Proposal (for owner review)

Option B, staged and gated, with option A as the explicit fallback for any stage that fails its
gates. Order: (1) freeze versioned observation and snapshot contracts and golden conformance
fixtures; (2) expose the already-ported subset through one native binding behind an opt-in flag and
measure it against Kotlin on identical replay input; (3) port further stages only where measurement
shows a benefit or a consumer needs Kotlin-free linking. This is a proposal; the status stays
Proposed until the owner decides.

## Licensing and publication risks

- The repository is MIT-licensed (`LICENSE`); the Rust crates carry no `license` metadata and are
  `publish = false`, so any crate publication needs metadata added first.
- The Rust workspace has no third-party crates today (`rust/README.md`). Any binding generator or FFI
  helper adds dependencies whose licenses must be reviewed before adoption; none is assumed here.
- Model assets: the shipped Face Landmarker task is pinned by SHA-256
  (`scripts/verify_face_landmarker_asset_contract.py`) and the JVM OpenSeeFace models are BSD
  2-Clause (`kmp-facelink/src/jvmMain/resources/META-INF/LICENSES/OpenSeeFace.txt`). A Rust or
  native package that redistributes models must carry their notices the same way.
- `NeuroPredictorWeights.kt` holds weights produced by `tools/train_neuro_weights.py` from sample-app
  recordings; the provenance of the recordings behind the committed weights is not recorded in the
  repository.
- Out-of-core native code fetched by setup scripts (whisper.cpp for voice, llama.cpp sources in the
  LLM module, the proprietary Live2D Cubism Core for samples via `scripts/setup-live2d.sh`) must
  not enter a tracking-core package.
- Publication: Rust artifacts would add per-ABI native libraries to the Maven AAR and to each
  XCFramework slice; the macOS publish jobs would need a pinned Rust toolchain; package size and
  SwiftPM checksum handling for the larger binaries are unmeasured. Existing tags and packages stay
  the rollback point (`published-release-history` in the tracking-scope inventory).

## Consequences

- Nothing changes in code, defaults or distribution because of this ADR.
- Work items B–G of #1016 should cite this ADR and record whether each stage passed, failed, was
  blocked or was not evaluated.

## Open questions for the owner

1. Does Core Value 3 ("KMP unified API") remain a goal for the public API if the numerical core
   moves to Rust, or should the ADR treat KMP as one binding among several?
2. Which consumer must link without a Kotlin runtime first (Unity, React Native, a native Rust
   renderer, the browser)? This decides which binding to build first.
3. Should the default face path (enhancer and geometric solvers) be ported, or kept in Kotlin with
   only the temporal/selection core in Rust?
4. May a Rust-backed artifact ship in the existing Maven coordinates and Swift products, or must it
   use new coordinates until qualified?
5. What license metadata should the Rust crates declare, and is publication beyond GitHub Packages
   (for example crates.io) in scope?
6. Which recordings produced the committed N-euro weights, and may they be used for further training?
