# Same-input replay harness (QA-01, #1034)

**Status: first milestone, synthetic only.** One invocation runs real implementations on byte-identical
inputs and writes a machine-readable difference report plus a short Markdown report. Agreement between arms
on identical observations is **parity, not accuracy**. Nothing here is evidence about people, devices or
product quality, and the human-clip lane is **NOT_RUN**.

## Run it

```bash
./scripts/setup-openseeface-models.sh   # pinned JVM models (once)
python3 scripts/same_input_replay.py     # writes build/same-input-replay/
```

The script fails closed at each step and exits 0 only when every comparison has its expected outcome. Its
pieces can be run alone:

| Step | Command |
|---|---|
| Render the clip and check the committed manifest | `python3 -m tools.facelink_conformance.synthetic_face_sequence --frames-out <frames.rgba> --check tools/facelink_conformance/fixtures/same_input/synthetic_cartoon_face_v1.manifest.json` |
| FaceLink decoded-RGB arms | `./gradlew :kmp-facelink:sameInputReplay -PsameInputManifest=<manifest> -PsameInputFrames=<frames.rgba> -PsameInputOut=<dir> [-PsameInputSourceSha=<sha>] [-PsameInputOverwrite=true]` |
| Observation input from an arm stage | `python3 -m tools.facelink_conformance.observation_arm_adapter build-input --manifest <m> --source-arm <arm> --stage raw --preset baseline\|legacy-one-euro --out <obs.jsonl>` |
| External processors | `rust/target/release/facelink-replay <obs.jsonl> <out.jsonl> <sha>`; `./gradlew :kmp-facelink:experimentalReplay -PreplayInput=<obs.jsonl> -PreplayOutput=<out.jsonl>` |
| Their output as an arm | `python3 -m tools.facelink_conformance.observation_arm_adapter convert --manifest <m> --source-arm <arm> --stage raw --observation-input <obs.jsonl> --processor-output <out.jsonl> --arm-id <id> --out <arm.jsonl>` |
| Compare two arms | `python3 -m tools.facelink_conformance.compare_arms --manifest <m> --baseline <arm> --candidate <arm> [--protocol tools/facelink_evaluation/protocols/face-quality-protocol-v1.json] --expect parity\|difference\|refused --report-out <r.json> [--markdown-out <r.md>]` |

## What runs

| Comparison | Lane | Expected | Meaning |
|---|---|---|---|
| `facelink-onnx-image` vs `facelink-onnx-image-rerun` | decoded RGB | `PARITY_PASS` | Two independent instances of the production desktop estimator (JVM ONNX, IMAGE mode) agree. |
| `facelink-onnx-image` vs `facelink-onnx-image-ema` | decoded RGB | `DIFFERENCES_ATTRIBUTED` (`CORRECTION`) | The production live EMA smoother at its default config changes the corrected stage only. |
| `kotlin-baseline` vs `rust-baseline` | observation | `PARITY_PASS` | The Kotlin experimental processor and the Rust `facelink-replay` binary consume the same observations. |
| `rust-baseline` vs `rust-legacy-one-euro` | observation | `DIFFERENCES_ATTRIBUTED` (`CORRECTION`) | A real changed temporal filter in the external implementation. |
| `facelink-onnx-image` vs `facelink-live-stream` | decoded RGB | `REFUSED` | LIVE_STREAM is UNAVAILABLE (NOT_RUN): no device, and the JVM tracker has no paced asynchronous path. IMAGE results are never reported as LIVE_STREAM. |

## Contracts

- `facelink-same-input-replay/1` (`tools/facelink_conformance/same_input_contract.py`): one clip. Stable
  session, epoch and frame ids; camera size, pixel format (`RGBA_8888`, as the capture module's
  `RawFrameFormat`), orientation, mirroring and transform; a strictly increasing source clock; the arrival
  timeline including frames dropped at the source; phases with pre-roll first; per-frame decoded SHA-256; and,
  as a separate lane, the known semantic motion.
- `facelink-arm-stream/1` (same module): the generic adapter output. The header pins the implementation,
  source SHA, configuration id and digest, lane, running mode, execution path, lane status, input digests,
  mirroring, and the upstream and applied corrections (more than one temporal correction is refused). One
  record per admitted frame carries its identity, source timestamp, consumed input hash, status (`TRACKED`,
  `UNTRACKED`, `DROPPED`, `BUSY`, `ERROR`, `STALE`), pre-roll flag, the arm's own submit/result/emit clock, and
  sparse `raw` and corrected `output` maps. Non-tracked results carry `null`, never zeros.
- The observation lane reuses `facelink-observation-replay/1` and `facelink-observation-output/1` unchanged.
- `facelink-arm-difference-report/1` extends the #1023 `facelink-evaluation-report/1` blocks (evidence label,
  protocol, dataset identity, evaluator digests, counts, availability accounting, reproduce) with arm
  identities, per-stage per-channel delta distributions, presence mismatches, event delays from the #1023
  protocol's event definitions, measured timing (never used for joins or scoring), exclusions and refusals.

Values are compared under the frozen tolerances of `compare_core_outputs.py` (absolute 2e-6, relative 1e-5).
Events are scored on the source clock with no alignment, so a lagging arm appears as event delay.

## Adding an external implementation

Write a `facelink-arm-stream/1` file from the implementation's own output, keeping its native types inside the
adapter, as `observation_arm_adapter.py` does for the Rust and Kotlin processors. Never fill the stream with
values this harness computed. Then run `compare_arms.py` against a FaceLink arm in the same lane and mode.

## Not covered here

- **Human clip: NOT_RUN.** No authorized clip is available to this runner. The manifest reserves source kind
  `AUTHORIZED_CAPTURE`, but the validator refuses any non-synthetic clip until the #1023 authorization binding
  is checked before payloads are opened. Such a clip must only ever run in an authorized isolated runner,
  never in hosted CI. The observation lane additionally needs `facelink-observation-replay/1` to admit
  non-synthetic input.
- **Paced LIVE_STREAM arm: NOT_RUN.** It needs the Android asynchronous path on a device.
- Consumer application integration and release qualification are separate tasks.
