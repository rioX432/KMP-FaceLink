# FaceLink Next: RGB face tracking research integration

Date: 2026-12-12 (JST)
Research window: 2026-09-11 through 2026-12-11
Reviewed baseline: `f6c4d0842f9aad58dbd5eb30e3f4337150d2df13`
Status: **research and implementation proposal; no new model execution, device qualification or production adoption claimed.**

Canonical roadmap: [#1016](https://github.com/rioX432/KMP-FaceLink/issues/1016).
This is an implementation-oriented research addendum to that roadmap, not a second roadmap. Use the existing eight workstreams and retain their acceptance conditions. The [source catalog](rgb-face-tracking-sources-2026-12.json) and [benchmark proposal](rgb-face-tracking-benchmark-2026-12.json) are supporting inputs to the existing evaluation and artifact contracts, not replacements for them.

## 1. Objective and scope

Build a language-independent, face-first tracking engine that transfers expressive, subtle human facial motion to avatars using one ordinary RGB camera at low latency, including low-end mobile and sustained streaming workloads. Evaluate Android, iOS, Windows and macOS separately. Preserve browser/Wasm and existing protocol/hand/body compatibility as appropriate to the current roadmap; do not make expanded body features a prerequisite for face quality.

Compare against the current SDK (MediaPipe, ARKit, OpenSeeFace), competing RGB estimators and, separately, complete products (VTube Studio and Warudo with the actual backend and rig settings recorded). Do not require depth, IR, microphone, a proprietary estimator or a cloud service for the primary mode. Audio is an optional, separately evaluated prior for the mouth, not a measurement of hidden anatomy. Do not revive general voice, LLM, emotion-classification or stream-event orchestration. Facial action and observable expression are the target, not the inference of a person's internal emotional state.

Rust remains the leading candidate for shared real-time numerical logic, not an end in itself. Compare language-port parity and algorithmic improvements independently; keep a better baseline when a candidate fails. No requirement for a universal inference runtime, shared UI, universal avatar representation or separate repository per estimator.

## 2. Reuse the present SDK

| Existing asset or state | Integration treatment |
| --- | --- |
| `CandidateObservationSession`, `CandidateObservationReplaySession` | Keep estimator, alternative and selected outputs separately inspectable. Reuse producer and receipt semantics, identity, readiness, fallback and default-off routing. |
| `CapabilityContract`, `ParticipantCalibrationContract`, `TrackingContextEpoch` | Extend existing context, artifact, profile and authorization semantics to a language-neutral contract; do not introduce a parallel enrollment or evidence system. |
| `FaceTrackingData` and `GazeEstimator` | Preserve missing vs valid zero, image-coordinate landmarks vs native face-local geometry. The current gaze estimate is derived from eight eye-look coefficients scaled by a fixed 30 degrees, not independently measured iris or pupil motion. |
| `Calibrator` | Retain baseline for parity. Its low-variance neutral detection is not evidence of a genuinely neutral pose; sustained smiles and held expressions are mandatory negative controls. |
| `NeuroPredictorSmoother` / `NeuroPredictorWeights` | Default weights implement an EWA, not a validated learned predictor. The existing window is sample-based and the smooth method does not use timestampMs. Test irregular intervals and equivalent elapsed-time windows. |
| [#1015](https://github.com/rioX432/KMP-FaceLink/pull/1015), merged 2026-12-03 | Preserve reacquisition/reset and jaw-opening regressions. Synthetic/emulator results are not human tracking or thermal qualification. |
| [#1014](https://github.com/rioX432/KMP-FaceLink/pull/1014), open at review | Reconcile frozen neutral/activation and MediaPipe aperture replay candidates, Web/JVM samples and migration inventory before reimplementing. Its reported smoke tests do not establish independent face quality. |
| [#1013](https://github.com/rioX432/KMP-FaceLink/pull/1013), draft at review | Reconcile old planning references with #1016; do not assume merged or overwrite its branch. |
| Existing C bridge, [raw tracking seam](../raw-tracking-seam.md), [golden fixture](../../kmp-facelink-cbridge/conformance/live_link_conformance.json) | Preserve both 52-channel orders and 6-float pose layout. Existing downstream adapters remain optional. |
| [Quality Gates](../quality-gates.md), capture apps, `tools/calibration` | Preserve Tier 1/2/3, private replay authorization and exact-artifact qualification. Extend, do not replace. |
| iOS ARKit path; desktop OpenSeeFace FP32 | Retain as comparator and rollback. iOS independent RGB input and desktop real-camera qualification remain research work. |

Source links: [baseline README](https://github.com/rioX432/KMP-FaceLink/blob/f6c4d0842f9aad58dbd5eb30e3f4337150d2df13/README.md), [FaceTrackingData](https://github.com/rioX432/KMP-FaceLink/blob/f6c4d0842f9aad58dbd5eb30e3f4337150d2df13/kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/model/FaceTrackingData.kt), [GazeEstimator](https://github.com/rioX432/KMP-FaceLink/blob/f6c4d0842f9aad58dbd5eb30e3f4337150d2df13/kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/util/GazeEstimator.kt), [Calibrator](https://github.com/rioX432/KMP-FaceLink/blob/f6c4d0842f9aad58dbd5eb30e3f4337150d2df13/kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/util/Calibrator.kt), [NeuroPredictorSmoother](https://github.com/rioX432/KMP-FaceLink/blob/f6c4d0842f9aad58dbd5eb30e3f4337150d2df13/kmp-facelink/src/commonMain/kotlin/io/github/kmpfacelink/util/NeuroPredictorSmoother.kt).

## 3. Shared engine candidate

```mermaid
flowchart TD
    CAM["Platform or external RGB frames"] --> E["Replaceable estimator adapter"]
    E --> O["Versioned observation: geometry, appearance signals, time, visibility"]
    O --> S["Shared core: identity, pose, expression, eye and mouth"]
    P["Explicit personal calibration"] --> S
    S --> T["Causal temporal state and loss recovery"]
    T --> F["Atomic tracking frame"]
    F --> L["Legacy KMP / C bridge / tracking transports"]
    F --> N["Rust / Swift / Kotlin / TypeScript / C# consumers"]
    F --> R["Optional rig-specific mapping and presentation"]
    O --> V["Authorized replay / evaluation"]
    F --> V
```

Proposed logical crates (names and paths are candidates, not existing implementation): `facelink-types` for shared observation/output semantics; `facelink-core` for calibration, geometry, pose, gaze, expression, uncertainty, selection, temporal state and loss recovery; backend adapters for capture/preprocessing/inference and resource ownership; native/Wasm bindings for C ABI, JNI, Swift and TypeScript. Use an external/native camera seam as well as estimator-observation input. Keep host lifecycle and camera permission, renderer, artist tuning and presentation outside core. Use Python where appropriate for model training/export and evaluation.

### Observation and output contract

Extend the current context/receipt semantics rather than breaking public types or inventing unrelated schemas. Define versioned observation and atomic output snapshots, containing:

- Session/track/sequence identity, capture time or explicit unknown, submission/result/emit timestamps, clock domain, original source timestamp/age, calibration and processing revisions. Do not use submission time as sensor time.
- Image size, crop/rotation/mirroring, camera intrinsics and scale validity when known, coordinate frame, estimator/model/preprocessing/config identifiers and digest.
- Separate raw estimator, geometric/learned derived values, selected values, temporal predictions/held values and optional audio-prior values; per-signal availability, visibility, uncertainty and origin. An uncalibrated score is not a calibrated probability.
- Head quaternion, coordinate/translation/scale validity; gaze directions and reference frames; jaw and visible lip aperture/seal/width/protrusion/corners separately; eyelid aperture, blink/wink, brows, cheek activity, visible oral geometry. Keep pre-clamp values in authorized diagnostics. No fixed 68-channel ABI or invented observations; extend by versioned semantic identifiers.
- Track continuity and explicit reset reasons. Normal frame interval variation is handled by elapsed time; reset on verified discontinuity, large gaps, loss or actor/session replacement according to documented policy.

Keep the two legacy C bridge arrays (anatomical ordinal and name-keyed Live Link order, each 52 floats) and the 6-float Euler-degree/metre pose contract unchanged. Lower missing channels to zero only where the old wire format requires it; never manufacture measured zero internally. New snapshots are atomic, so expressions and pose cannot be mixed across frames. Reuse the existing conformance fixture and add mutation tests for order, units, axes, mirroring, stale context, missing/zero, NaN and mismatched artifacts. External application-specific vectors and sensitivity curves belong in consumer adapters; avoid double application of calibration, smoothing or artistic corrections.

A native consumer must not need a Kotlin runtime per frame. Benchmark the C ABI/JNI/Swift/Wasm boundaries. Use fixed-size or caller-owned buffers, bounded latest-frame admission, explicit release/ownership, and no per-frame JSON on native hot paths. Image handle sharing and small coefficient-copy reduction are different optimizations. Current CPU feature planes are not GPU-native handles.

### Platform paths (candidate, not qualified)

| Target | Initial baseline / independent RGB route | Candidate optimization |
| --- | --- | --- |
| Android | Existing CameraX / MediaPipe, including IMAGE, VIDEO and LIVE_STREAM as separately identified arms | LiteRT CPU/GPU/NPU where supported, optional alternate runtime; AHardwareBuffer/Camera2 or CameraX integration only when lifetime/format proven |
| iOS | Existing ARKit reference lane; separate AVFoundation RGB-only input and independent estimator | Core ML CPU/GPU/ANE as verified on named devices; CVPixelBuffer/Metal texture sharing where compatible |
| Windows | Existing JVM/OpenSeeFace reference; native camera/external frames plus pinned ONNX CPU reference | Media Foundation D3D surface, ONNX/WinML or other supported accelerator; optional TensorRT for compatible NVIDIA profile |
| macOS | Existing JVM/OpenSeeFace reference; AVFoundation independent RGB path | Core ML on supported Apple Silicon; CPU baseline and distinct Intel profile |
| Web (retained optional) | Existing MediaPipe JS/Wasm | TypeScript host and Rust/Wasm in worker; measure transfer and scheduling overhead |

NNAPI is deprecated ([Android migration guide](https://developer.android.com/ndk/guides/neuralnetworks/migration-guide)); DirectML new-feature direction is WinML ([ORT documentation](https://onnxruntime.ai/docs/execution-providers/DirectML-ExecutionProvider.html)). Verify exact runtime versions, supported operators, delegate fallbacks and license before implementation. Never infer actual accelerator placement from a configured label. Compare CPU reference vs accelerated precision/latency/memory/power; measure conversion, copies, fences, GPU/NPU movement, contention and warm-up. No universal zero-copy guarantee.

## 4. Competing research arms

Run the Kotlin baseline and Rust parity candidate with identical observations, algorithm, config and hardware first. Then change one research factor at a time; compare Pareto trade-offs, not a headline FPS or a subjective star rating.

| Arm | Design | Decision |
| --- | --- | --- |
| A: modular geometric hybrid | One landmark frontend, frozen neutral shape, robust pose from stable upper-face points, basic expression solve, high-resolution eye/mouth ROI observation and optional small residual head | First quality candidate. Compare geometry-only, direct local-image head, geometry + residual. |
| B: independent causal multi-task student | Small shared image backbone, regional features, elapsed-time state, pose/eye/mouth/AU/visibility/uncertainty heads | Separate #1016 experiment after baseline and residual failure characterization. Independent supervision plus approved data/teacher provenance; do not expand the existing cheek-only conditional training task without explicit revised scope. |
| C: personalization | Zero/short-neutral/activation calibration, robust ranges, fixed identity model, small regression/adapter; separately test bounded online adaptation with rollback | Ablation of A/B. No test-time access to held-out future frames; held expressions must not become neutral. |
| D: optional causal audiovisual mouth residual | Separate audio clock, own-speaker/VAD/SNR/visibility gating, explicit source labels; video-only remains usable | Separate RGB+audio track; no general ASR/TTS module resurrection, no hidden-lip or tongue ground truth inferred from sound. |

### Implementation hypotheses by region

**Geometry and pose:** parameterize a personal neutral shape and expression deformation separately, for example X = X_neutral(identity) + B(identity) * expression. Fit a robust, visibility-weighted reprojection objective with pose/shape priors and joint constraints. Start with a simple solvePnP/robust fitting baseline; compare a learned 6D rotation head (Zhou et al., [paper](https://arxiv.org/abs/1812.07035), [code](https://github.com/papagina/RotationContinuity), first preprint 2018-12-17, MIT code) and convert to SO(3)/quaternion at the boundary. Orthogonality alone does not establish semantic disentanglement; monocular absolute scale and self-occlusion remain ambiguous.

**Eyes and brows:** compare estimator eye-look/blink values, calibrated eyelid/iris geometry, and localized RGB features. Distinguish independently tracked left/right eyes, pupil/iris boundary, gaze vs lid aperture, wink vs bilateral blink, brow raise/frown and squint. Measure short blinks, false peaks, phase delay, held gaze, asymmetry and combined gaze/head rotation. Eye pixel count and independent annotation determine pupil eligibility, not the candidate's confidence. Optional generated saccade/idle motion is presentation only.

**Mouth and cheeks:** distinguish jaw angle from inner-lip gap, seal, width, lip protrusion, asymmetric corners and cheek motion. Compare pre-clamp aperture and personal pose-corrected geometry vs learned image residual. Start visible teeth/tongue segmentation/direction only where resolution and visibility permit; hidden oral anatomy is unavailable, not zero. Cheek-puff detection and continuous intensity have separate semantics and gates; retain frozen historical contour evidence. Test silent mouthing, speech/singing, bilabial closure, sustained smile, puff/blowing, occlusion and visible failure cases.

**Time:** compare None, EMA, One Euro, existing Neuro/EWA, confidence-aware state estimation, elapsed-time GRU and small causal SSM. Use region evidence to distinguish abrupt true motion from noise. Keep capture-time estimates separate from bounded display-time prediction. Record filter response delay separately from computation time; no future frames, no post-hoc best lag in primary metrics. Reset after real loss/replacement, not ordinary cadence variation.

**Occlusion/low light:** visibility-gated robust estimation, calibrated uncertainty, recovery, no-face vs skipped-frame distinction. Compare exposure-aware preprocessing and local enhancement only if it preserves details; no claim that symmetry, inpainting or prediction reveals hidden anatomy. Record missing evidence, confidence, age and prediction horizon.

**Rig transfer:** explicit target capability/profile (units, ranges, rest pose, supported signals). Preserve asymmetric blinks, full eye/lip closure, smile-eye-cheek coupling, gaze and speech under combined pose. Compare renderer-neutral mapping and target-specific corrective/curves with equal tuning budget; generated emotion/idle and artist exaggeration stay outside observation. Use optional Live2D/VRM adapters and external rigs through existing seams; no renderer SDK in core.

### Prior negative results must survive the migration

- [#1004, 2026-12-03](https://github.com/rioX432/KMP-FaceLink/issues/1004#issuecomment-7367083212): a simple innovation bypass preserved fast blink peaks but amplified a synthetic isolated outlier from 0.451 to 0.900 at 24 fps; rejected. Test both outcomes at matched lag/jitter.
- [#960, 2026-12-03](https://github.com/rioX432/KMP-FaceLink/issues/960#issuecomment-7366840856): closed-mouth bias improved by correcting inner-lip points, but half and full opening still clipped to 1.0. Pre-clamp aperture calibration helped some synthetic cases but missed visible faces at an oblique pose; rejected by the declared all-conditions criterion. Do not tune already-clipped scores or omit missed detections.
- #1015 reset regressions remain part of all temporal candidates; no merge or new default is implied by its synthetic replay.

## 5. Research shortlist and evidence audit

The companion source catalog contains 57 records (papers, artifacts, releases, documentation, products and foundational techniques; not 57 new papers in the window). All are literature/artifact checks, not FaceLink measurements. Verify exact bytes and code/weight/data/derivative rights at acquisition and before redistribution, training or commercial distillation. The following are starting points, not mandatory dependencies.

| Source / date | Role and limits |
| --- | --- |
| [QLOT](https://arxiv.org/abs/2612.04692), [repository](https://github.com/N3xed/qlot-face-landmark-tracking), 2026-12-02 | Apache-2.0 code and weights reported; PTH/ONNX and train/eval/export present. 98-point temporal landmark frontend, not full blendshape/gaze/inner-mouth engine. Compare against MP/OSF common semantic points. Author desktop timings are not mobile results. |
| [likeness](https://github.com/raincrash/likeness), earliest observed commit 2026-11-27 | MIT code, ICT-derived asset MIT per README; verify dependencies. Neutral scan, upper-face pose, jaw/lip constraints. Browser benchmark on its own synthetic face is a regression reference, not human GT. |
| [RealDenseFace](https://github.com/LinzhouLi/RealDenseFace), paper 2026-08-10, weights/data 2026-10-27, demo 2026-11-03 | MIT code/weight statements; Ava256 CC-BY-NC-4.0 and FLAME separate. Offline geometry/identity investigation; no automatic mobile adoption or permission to distill for commercial deployment. |
| [FLAME2023 Open](https://flame.is.tue.mpg.de/), 2025-11 | CC-BY-4.0 Open variant; distinguish legacy noncommercial FLAME and dependent assets. |
| [SaccadeJS](https://github.com/jspsych/saccadejs), SDK 1.0 2026-11-06, eye model 2026-09-09 | MIT SDK, model-specific grant and separate training-repository permission unresolved, data-use agreement. Calibration and exact preprocessing/timing useful; screen-space gaze is not a 3D gaze vector. |
| [SeetaPsych](https://arxiv.org/abs/2609.19719), 2026-09-17; [MultiNet](https://www.mdpi.com/1424-8220/26/19/6265), 2026-10-02 | AU/gaze comparators and multi-region/pose features; wrapper/paper licenses do not clear external model/data or establish mobile performance. |
| [SeeingSpeech](https://arxiv.org/abs/2609.30517), 2026-09-24; [The Shape of Speech](https://arxiv.org/abs/2610.03436), 2026-10-02 | Lip trajectories, coarticulation and velocity metrics. SeeingSpeech code Apache-2.0 but weights/data unavailable, future context in paper; metric research, not a ready causal tracker. |
| [DDC](https://link.springer.com/article/10.1007/s44443-026-01450-7), 2026-11-24; [Glossography](https://pmc.ncbi.nlm.nih.gov/articles/PMC13046557/), 2026-03-20 | Local deformation/visible tongue measurement ideas from CV/medicine. DDC evaluation uses annotated intervals; clinical study not a general live tracker. Study-specific code/weights not verified. |
| [PDB](https://github.com/chacorp/PDB), weights 2026-10-25; [anime face rig research](https://arxiv.org/html/2610.35076v1), 2026-10-26; [OmniFaceRig](https://github.com/facebookresearch/omnifacerig), initial paper 2026-06-06 | Retargeting/rig authoring inspiration, not RGB observation. PDB code/weights permission not established; OmniFaceRig research-only. |
| [ROSE](https://arxiv.org/abs/2611.20950), 2026-11-16; [VividFace](https://github.com/lipzh5/VividFace), paper 2026-02-07 | Cross-embodiment representation and robotics constraints. ROSE primarily audio/text generation with no confirmed runnable artifacts; VividFace MIT code, separate weight/data terms. |
| [Mamba](https://github.com/state-spaces/mamba), [paper](https://arxiv.org/abs/2312.00752), 2023-12-01 | Apache-2.0 reference SSM implementation, not a ready face smoother. Compare a small causal SSM against simpler baselines; not mandatory. |

### Exclude unsupported citations and guarantees

The additional survey contained two arXiv identifiers that point to unrelated research: [2610.08942](https://arxiv.org/abs/2610.08942) (matter-wave bistability), not DecoupleFace; [2611.19451](https://arxiv.org/abs/2611.19451) (training data attribution), not OralPerception-V2. The supplied [Mamba-FaceTrack](https://github.com/mamba-facetrack/mamba-track) and [SyncLip-Zero](https://github.com/synclip/synclip-zero) repository URLs returned 404 during the prior audit; their asserted papers, code/weights and licenses were not verified. This is not proof of nonexistence; none is a usable dependency or performance claim.

Keep their potentially useful design hypotheses (identity/expression separation, local neural residuals, causal SSM, optional AV gating) as independent experiments, not attributed results. MediaPipe Blendshape V2 is a learned landmark-input model ([official model card](https://storage.googleapis.com/mediapipe-assets/Model%20Card%20Blendshape%20V2.pdf)), not simply hand-written distance rules. OpenSeeFace's documented MobileNetV3 and solvePnP pipeline, actual MediaPipe task bundle channel capabilities, ARKit's device/sensor support and VTube Studio/Warudo backend must be recorded accurately. ARKit frame period is not inference timing or physical GT. Do not promise complete disentanglement, subpixel-to-mm resolution without calibration, full hidden-mouth reconstruction, zero failures or uniform 3.2 ms across platforms.

## 6. Measurement and evidence

Use the proposed benchmark file as input to #990, retaining current three tiers. Tier 1 is public source/API/synthetic mechanics. Tier 2 is explicitly authorized same-recording replay (not independent accuracy). Tier 3 is independent, named-device qualification. Distinguish four tracks:

- Same RGB replay: equal decoded frames, timestamps, calibration budget, initial state; record preprocessing and common semantics. Closed camera-only estimators cannot participate in this track without a supported input route.
- Same observation replay: Kotlin vs Rust parity and post-processing ablations. Does not measure image estimator accuracy.
- Native live product: camera-to-display/renderer path including capture, processing, rendering/encoder contention, fresh FPS, dropped/stale/duplicate frames. Sensor paths need not see identical pixels; report them.
- Retarget-only: known semantic motion into fixed, permitted rigs; compare tracking fidelity separately from visual quality.

Record model/runtime/source SHA, artifact and preprocessing hashes, configuration, device/OS, capture/resolution/frame rate/exposure, timestamps and clock mappings, calibration, test split, ground-truth method, renderer/lighting, power and thermal settings. Preserve independent calibration, pilot, train, validation and held-out partitions by participant/session/device; no frame-random splits. Evaluate confidence/coverage, failure denominators, false activations and onset/offset/peak errors with participant-cluster uncertainty. ARKit is a comparator; independent RGB annotation/synchronized multi-view or calibrated reference instruments are evaluation-only. Screen targets measure target-following unless actual gaze is independently measured.

Initial planning targets (not measurements or guaranteed gates): p95 local camera-to-avatar display <=80 ms at actual 60 fps, <=120 ms at actual 30 fps; <=38 ms is a stretch target for a specifically qualified fast profile, not every device. Incremental tracker working memory <=150 MiB is a pilot target, not total app memory. Freeze product-relevant per-profile limits after pilot before held-out scoring. Preserve #990/#998's **60-minute sustained workload**, not a shortened 20-minute check; measure thermal stabilization and extend/mark inconclusive when necessary. Report p50/p95/p99, worst stalls, recovery, source age, fresh rate, whole-system W/Wh and energy per fresh output where measurable. Sum of stage p95 values is not end-to-end p95. Software timestamps alone do not establish optical glass-to-glass latency.

Use side-by-side synchronized input/rig/candidate videos only when consent and asset rights permit; private images, facial coefficients, participant IDs, recordings and identifying filenames remain outside Git/hosted CI. Public output aggregate-only. No private capture, upload or training is authorized by this document. Use existing signed authorization and no-write preview rules.

## 7. Existing workstream routing and deliverables

| Issue | Research integration |
| --- | --- |
| [#1016](https://github.com/rioX432/KMP-FaceLink/issues/1016) | ADR, language-neutral frame contract, Rust parity vertical slice, independent RGB estimator seam including iOS, A/B/C/D comparison decisions and consumer examples. |
| [#973](https://github.com/rioX432/KMP-FaceLink/issues/973) | Reconcile #1013/#1014 and module inventory; extract recording before removals; optional AV research is not a revival of retired orchestration. |
| [#982](https://github.com/rioX432/KMP-FaceLink/issues/982) | Immutable per-frame identity and clocks, latest admission, bounded leases and native handle ownership; measure copy bytes/fence wait without unsafe recycling. |
| [#990](https://github.com/rioX432/KMP-FaceLink/issues/990) | Incorporate proposed four tracks and metric/event definitions into existing evaluator, independent truth, calibration splits, availability, optical timing, 60-minute qualification. |
| [#999](https://github.com/rioX432/KMP-FaceLink/issues/999) | Frozen neutral/activation, eye and lip aperture, individual range and geometry/pose, ROI residuals and visible oral signals as scoped comparisons; keep cheek-specific evidence gates. |
| [#1004](https://github.com/rioX432/KMP-FaceLink/issues/1004) | Elapsed-time causal filters and prediction; compare blink vs outlier jointly; preserve #1015 and rejected candidates. |
| [#960](https://github.com/rioX432/KMP-FaceLink/issues/960) | OSF FP32 and QLOT/other eligible frontends, pre-clamp diagnostics, common landmarks and failure coverage; quantization after qualification. Desktop production gate remains deferred; isolated experiments can proceed. |
| [#991](https://github.com/rioX432/KMP-FaceLink/issues/991) | Exact model/config/preprocessing/binary/ABI and license/source manifest, reproducible staged consumer tests, report-based promotion. |
| [#1009](https://github.com/rioX432/KMP-FaceLink/issues/1009) | Optional rig capability and blink/lip-seal/asymmetry compatibility; no early body expansion or renderer ownership change. |

### First implementation slices

1. Reconcile current master and #1014/#1015; freeze baseline and candidate artifact identities. Add language-neutral conformance fixtures and a replay plan under #1016/#990. Fix applicable frame-ownership/clock gaps in #982; keep release safety independent under #991.
2. Add a small Rust workspace and vertical slice for common observation, calibration/pose/expression and temporal state, with native CLI and one real packaged binding. Run existing Kotlin and Rust on identical observations with numeric tolerances, FFI allocations, loss and legacy wire conformance. No accuracy claim from port parity.
3. Make a real RGB replay/estimator adapter slice with pinned MP/OSF reference and one eligible QLOT experiment, plus independent iOS RGB prototype. Compare common semantic points and failure coverage; retain ARKit separately.
4. Reuse #1014's frozen calibration/aperture logic as appropriate; test geometry/pose and eye/mouth residuals, then causal filter alternatives. Use negative controls and report improvements and rejected arms, not new defaults. Do not access private takes or train without existing authorization.
5. Integrate staged artifacts into SDK reference consumers on Android/iOS/Windows/macOS, measure actual 60-minute workload, rendering/encoding contention, thermal/power and optical latency where authorized. Compare target rigs separately and produce rollback/migration notes. External app migration is a separate owner-reviewed task.

Execute isolated research, backend probes and synthetic tooling in parallel when contracts permit. Serialize shared API/workspace/release files, avoid rewriting existing open PRs, keep PRs focused and buildable, and continue independent work when one hardware/data path is blocked. Do not auto-merge, release, change defaults, transfer biometric data or modify other repositories. Record exact commands, hashes, measured scope, negative results and unavailable conditions.

The first decision gate is a reproducible improvement on at least one material eye, mouth or head-pose failure under the same input and resource budget with independent validation and no agreed regression. It is not a claim of world-best accuracy. Port parity, one qualified improvement, 4-OS qualification and external product adoption remain different milestones.
