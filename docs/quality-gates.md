# Quality Gates

KMP-FaceLink separates deterministic source checks from measurement-based tracking quality. A
green source build is necessary, but it cannot establish expression accuracy, device performance,
capture usability, or production readiness.

## Tier 1 — Pull-request source contract

Run:

```bash
./gradlew sdkQualityCheck
```

This gate covers public API dumps, static analysis, core JVM/Android-host/iOS-Simulator tests,
capture Android-host/iOS-Simulator tests, Android and iOS compilation, Android debug packaging,
Android instrumentation-test compilation (not execution), unsigned capture and sample iOS
Simulator builds, pinned generated-project drift, sample UI source-state controls,
module/document dependency agreement, authorization logic, synthetic solver wiring, tracked-path
name/suffix privacy checks, and the pinned OpenSeeFace FP32 supply/runtime contract. The JVM
synthetic zero-input contract tests load
both real public model files, verify their SHA-256 and ONNX metadata, and execute zero tensors through detection and landmark
decoders. This proves model/decoder mechanics, not tracking quality or sustained performance.

The take-manifest contract decodes schema 3 as a legacy diagnostic, schema 4 as a supported
transitional form, and schema 5 as the current run-bound form. It rejects newer schema versions
rather than treating fields from a later writer as understood.

The paired-calibration contract runs five dependency-free parser/scalar/paired-difference controls
in this lane. It uses only the Python standard library, installs nothing, and opens no measurement
data. The NumPy-based evaluator and three Kotlin-golden parity controls remain in the explicitly
authorized Tier 2 lane. A green Tier 1 run therefore does not claim evaluator execution or
golden-vector parity.

The synthetic cheek-puff fixture has one intended signal and two negative controls. It catches
decision-wiring regressions only; it is not a face dataset and yields no accuracy, sensitivity, or
false-positive claim.

## Tier 2 — Authorized same-recording replay

The private replay task is deliberately excluded from ordinary CI:

```bash
CHEEKPUFF_TESTDATA=/authorized/local/session \
CHEEKPUFF_FROZEN_RULE=/authorized/local/frozen_rule.json \
  ./gradlew :kmp-facelink:privateCheekPuffQualityCheck --rerun-tasks
```

It must run only on an authorized local or isolated runner. Raw frames, landmarks, transforms, and
per-frame coefficients must not enter Git or hosted CI logs. Passing this task establishes parity
with the frozen implementation on the same recording; it does not establish quality on an
independent session, participant, device, or live product path.

The optional paired-evaluator parity lane follows the same boundary:

```bash
FACELINK_CALIBRATION_GOLDENS=/authorized/local/golden-vectors \
  /authorized/calibration-venv/bin/python -m unittest \
    tools/calibration/tests/test_evaluate_cheekpuff_geometry.py
```

Create the isolated interpreter from `tools/calibration/requirements.txt` and record its Python and
dependency versions with the private run artifact. Without the explicit golden path, the three
biometric golden-vector cases skip before opening bytes. Tier 1 does not depend on this environment.

## Tier 3 — Independent and physical qualification

Before product adoption, use data that was not used to design the solver or choose its threshold.
The protocol must preregister the exact source/binary/model/runtime context, take-level labels,
positive and named-negative scenarios, missing/readiness accounting, and product acceptance costs.
Frames are repeated observations within a take, not independent samples. ARKit may be a reference
signal but is not physical ground truth.

The draft machine-readable protocol, its owner freeze rule and the protocol-bound event evaluator
are described in [evaluation/face-quality-protocol-v1.md](evaluation/face-quality-protocol-v1.md).
They are exercised only with a synthetic fixture; no Tier 3 result exists yet.

Physical qualification is platform-specific and must cover exact-binary launch, camera permission,
preview/mesh visibility, callback continuity and tail behavior, lifecycle, no-write preview mode,
sustained load/thermal behavior, and guided-capture accessibility. Android and iOS results are not
pooled into a cross-platform accuracy or speed ranking.

The current internal apps are:

- `captureApp`: Android guided capture and explicit developer preview-check route.
- `captureIosApp`: iOS guided capture, `--preview-check`, and separately signed
  `--performance-diagnostic` route.
- `kmp-facelink-capture`: shared workflow, manifest, gate, evaluator, and storage contract.

Normal guided takes save private measurement payloads. Preview-check source paths do not call the
recording API, but physical no-write behavior remains a device qualification until verified on the
exact binary. Performance diagnostics require an exact-binary signed run authorization and write
aggregate-only output by design.

## Qualification reports

`scripts/qualification_report.py assemble` joins one exact release candidate's evidence into a
canonical report. Inputs: the `release-manifest.json`, a qualification declaration bound to that
manifest's digest, check results (the release gate's `--json-out` decision for the source commit and
`kmp-facelink.check-results` files for lanes such as packaged-consumer smoke tests), aggregate
evaluation reports (`facelink-evaluation-report/1`) and owner qualification approvals. For each
declared profile it reports **API stability**, **implementation availability** and **physical
qualification** separately, each as `qualified`, `experimental`, `unavailable` or `not_evaluated`,
with the blockers, evidence scope, device profile (platform, model, OS), configuration and known
limitations.

A profile never comes out `qualified` when any of these hold:

- the evidence identity differs from the release manifest (source commit, XCFramework SHA-256) or
  from the pinned model, configuration, preprocessing, candidate, device profile, protocol, protocol
  freeze approval or evaluator digest, or does not record one of them;
- the qualification approval is missing, duplicated, expired, dated before the evidence, bound to
  another release manifest, another profile declaration or another evidence set;
- a required source or consumer check is missing, failed or skipped, or ran for another source
  commit or release candidate;
- a score is refused for too few independent participants or undefined, the profile's participant
  minimum is not met, the reference is not independent annotation (an ARKit comparator is not), or
  two evidence reports share a dataset;
- the device profile is unknown, there is no evidence, or the artifact is a Maven module (the release
  manifest records no AAR/JAR digest, so exact-binary evidence cannot be bound yet).

Approvals bind the release manifest digest and the canonical digest of the profile declaration, so
a rebuilt binary or a changed model, configuration or acceptance criterion does not inherit an
earlier qualification. Acceptance criteria are judged on the conservative confidence-interval bound
(the low end for `>=`, the high end for `<=`) and must bound both event recall and false activations
per hour. Unmet criteria or an approval with decision `NO_GO` (a documented no-go, with its
rationale) give `experimental`, never `qualified`.

Only `candidate_detection` has an accepted evidence schema. Detection-event scores are not
certified continuous intensity and not avatar-visible behavior; profiles that claim either stay
`not_evaluated` until a separate evidence schema exists. The draft v1 evaluation protocol does not
record `artifact_sha256` or `device_profile` as identity fields, so its reports cannot qualify a
profile until a protocol revision adds them.

Reports are aggregate-only: evidence with participant, session, device or take keys, payloads,
samples, frames or landmarks is rejected, and the report carries digests, aggregate counts and
scores but not the approver's name. Digest binding proves which inputs were used, not who wrote
them; it is not a signature.

Every input in `scripts/fixtures/qualification/` is synthetic (`evidence_origin:
synthetic_fixture`, evidence labelled `SYNTHETIC_DRY_RUN`, approval role `synthetic_fixture`).
Reports built from them are labelled `SYNTHETIC_FIXTURE_NOT_EVIDENCE`, and `check-release` refuses
them for every channel. No real qualification report exists yet.

```bash
python3 -m unittest scripts/test_qualification_report.py

# Dry run with the synthetic fixtures: the certified claim is refused.
F=scripts/fixtures/qualification
INPUTS="--manifest scripts/fixtures/release_manifest/golden-manifest.json --declaration $F/declaration.json \
  --release-gate-json $F/release-gate.json --checks $F/checks-candidate.json \
  --evidence $F/evidence-ios.json --approval $F/approval-ios.json"
python3 scripts/qualification_report.py assemble $INPUTS --evaluation-date 2026-12-12 --out build/qualification.json
python3 scripts/qualification_report.py check-release $INPUTS --report build/qualification.json \
  --channel certified --profile ios-cheek-puff-detection --release-date 2026-12-12
```

## Current evidence boundary

Existing recordings are useful for regression and implementation-parity checks. They cannot fully
qualify a solver tuned on the same material. Independent participant/session data and a defined
product acceptance threshold remain required before enabling geometric correction by default.
