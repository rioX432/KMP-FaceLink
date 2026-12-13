# Sustained camera-to-display performance qualification (QA-06)

**Status: tooling only. No device run exists.** Issue #1039. Everything in Git is exercised with
constructed synthetic traces and one synthetic aggregate serialized by the production Kotlin
classes. No physical device, camera, renderer, encoder, RTC stack or energy meter was used, and no
profile is qualified. Every device-dependent item below is `NOT_RUN`.

This extends the existing measurement machinery instead of adding a parallel benchmark:
`AndroidPerformanceBenchmark` (kmp-facelink-capture, `androidMain`) keeps producing its aggregate
`PerformanceRunManifest` (schema 2) for the offline IMAGE replay lane; a converter maps that output
into the report schema below. The per-frame trace adds what the offline aggregate cannot express:
capture, consumer, render and display stages, live vs replay lanes, clock domains, lifecycle and
resource trends.

## Files

| Path | Role |
|---|---|
| `tools/facelink_evaluation/performance_trace.py` | Strict validator for `facelink-performance-run-manifest/1` and the JSONL `facelink-performance-trace/1`. |
| `tools/facelink_evaluation/performance_analysis.py` | Analyzer: one manifest + trace -> aggregate-only `facelink-performance-report/1`. |
| `tools/facelink_evaluation/performance_compare.py` | Paired same-device baseline/candidate comparison under hash-bound owner limits -> `facelink-performance-comparison/1`; `plan-order` prints the seeded run order. |
| `tools/facelink_evaluation/performance_import.py` | Converter from the Android schema-2 aggregate (+ `.sha256` sidecar) to the report schema. |
| `tools/facelink_evaluation/examples/performance/limits-example.unapproved.json` | Example limits. `status: draft`; every number is a placeholder, not a target. |
| `tools/facelink_evaluation/examples/performance/android-performance-run-v2.synthetic.json` | Synthetic schema-2 aggregate written by the production serializer. |
| `tools/facelink_evaluation/tests/test_performance_*.py` | Synthetic schema, fault-injection, comparison and converter controls (Tier 1 CI). |

All tools use the Python standard library only and never open private payloads.

## Run manifest

One JSON object; unknown or missing keys are refused. It pins:

- `identity`: `sdk_source_commit`, `artifact_sha256`, `model_sha256`, `configuration_sha256`,
  `preprocessing_id`, `candidate_id`, `device_profile` (the identity field names used by the
  qualification report assembler proposed in #1029).
- `device` (platform, manufacturer, model, OS version, SoC, build fingerprint hash), `runtime`
  (name, version, precision, running mode), `capture` (camera mode, delivered resolution, target
  rate, mirroring) and `delegate` (requested, expected resolved, fallback policy).
- `environment`: thermal scale and initial level, battery fraction, charging, and free-text
  ambient/brightness/network notes (null when not recorded).
- `workload`: description, 1 or 2 actors, renderer (`none`, `generic_representative`,
  `measured_consuming_host`), scene resolution, effects and encoder.
- `lane`: `live_camera`, `paced_replay` or `offline_unpaced_replay`, with `replay` (source manifest
  hash, pacing rate) required for replay lanes and forbidden for live runs. Replay lanes must use
  camera mode `stored_frames` and live runs must not.
- `transport`: `none`, `streaming_like` or `real_rtc`; it must agree with the workload encoder, so a
  streaming-like encoder can never be reported as real RTC.
- `clock_domains`: every clock used in the trace. A domain may be declared `equivalent_to` another
  only with a written `equivalence_basis`; chains are refused and nothing is inferred.
- `detection`: `queue_stall_threshold_ms` and `max_in_flight`, chosen explicitly per run and copied
  into the report. A comparison refuses runs whose stall threshold differs.
- `telemetry.required_resource_fields` and `warmup_frames`.

Thermal scales: Android `PowerManager.getCurrentThermalStatus()` values `0`..`6`
(`THERMAL_STATUS_NONE`..`THERMAL_STATUS_SHUTDOWN`, as in AOSP `PowerManager.h`); Apple
`ProcessInfo.ThermalState` `nominal`, `fair`, `serious`, `critical`.

## Trace (JSON Lines)

1. `header`: schema, run ID, the manifest's canonical SHA-256, artifact and model SHA-256 and lane.
   Any mismatch with the manifest is refused.
2. `stage`: `seq` (frame sequence, contiguous from 0; a gap is an integrity fault), `stage`, `clock`, `epoch`, `t_ns`, `uncertainty_ns`. Stages: `capture` (with
   `source`: `camera` or `stored_frame`, which must match the lane), `submit`, `inference_complete`,
   `postprocess_emit`, `consumer_receipt`, `pose_evaluation`, `render_submit`, `render_present`
   (with `present_source`: `presentation_feedback`, `frame_metrics` or `external_capture`), and
   `external_stimulus`/`external_display` for an external camera-to-display measurement in its own
   clock domain.
3. `outcome`: one per captured frame: `delivered`, `dropped_before_submit`, `dropped_in_queue`,
   `superseded`, `untracked` or `failed`, with the resolved delegate.
4. `resource`: PSS/RSS KiB, CPU/GPU percent, thermal level and headroom, battery, charging.
5. `lifecycle`: start/stop, background/foreground, interruptions, permission denied/revoked,
   rotation, delegate fallback, resource error, invalid model, recovery, hotplug, concurrent load.
   `detail` is a short identifier, never free text.
6. `footer`: platform counters (captured, submitted, inference completions, emitted outputs,
   consumer receipts, platform-dropped frames).

No record type can carry landmarks, blend shapes, transforms, pixels or images.

## Analyzer rules

- An interval is `end - start` of one frame, only within one canonical clock domain and epoch.
  Incomparable pairs are counted, never subtracted.
- End-to-end values (`input_age_at_consumer_receipt`, `capture_to_render_present`,
  `external_camera_to_display`) are measured per frame. Per-stage p95 values are never summed.
- `callback_result_rate_hz`, `render_submit_rate_hz` and `display_present_rate_hz` are separate. A
  display rate exists only from `render_present` events.
- Percentiles use the same rank rule as the Kotlin `PerformanceLatencyAggregator`.
- Warm-up frames are excluded from steady-state latency, rates and denominators.
- Denominators: delivered, dropped (before submit, in queue, superseded), untracked, failed,
  unaccounted, stale (out-of-order) deliveries. Startup, resume and recovery durations are measured
  from the lifecycle event to the next consumer receipt on the same clock.
- Sustained trends: PSS/RSS least-squares slope per minute and at most 12 windowed medians, thermal
  initial/peak/last level and first escalation, thermal headroom, and result rate per window.
- **Integrity faults** make a run untrustworthy: missing footer or counter, counter contradiction,
  sequence gap, unaccounted frame, missing stage event, outcome contradiction, stale clock epoch,
  clock regression, missing required telemetry, and stall/stale checks that cannot be evaluated
  because clocks are incomparable. A missing counter is always a fault.
- **Detected conditions** are pipeline behaviour: frame drop, processing failure, queue stall
  (a steady capture with no output within the stall threshold), queue depth above `max_in_flight`,
  delegate fallback, resource error and stale delivery. Limits must tolerate them explicitly.
- The analyzer never qualifies a run.

## Converter for the existing Android aggregate

`performance_import.py` reads an `AndroidPerformanceBenchmark` output (and optionally its
`.sha256` sidecar) and writes a report with `origin: imported_android_performance_run_v2`, lane
`offline_unpaced_replay` and only the STEADY phase:

| Schema-2 boundary | Report interval |
|---|---|
| `ESTIMATOR_CALL_ONLY` | `submit_to_inference_complete` |
| `SDK_PROCESS_TO_OUTPUT_READY` | `inference_complete_to_postprocess_emit` |
| `ESTIMATOR_TO_SDK_OUTPUT_READY` | `submit_to_postprocess_emit` (summed per invocation by the benchmark) |
| `RAW_OUTPUT_MATERIALIZATION` | `raw_output_materialization` |

Capture, consumer, render and display stages, rates and memory are `not_recorded_by_source`.
`preprocessing_id`, `candidate_id` and `device_profile` are null and listed in
`unbound_identity_fields`. Imported reports are refused by the paired comparison.

## Limits and paired comparison

1. Freeze limits from a baseline pilot and product/use-case costs **before** qualification:
   absolute usability limit and non-inferiority margin per metric, `min_repeats` (>= 2), warm-up,
   smoke duration, sustained duration target, required lane and tolerated conditions.
2. The repository owner approves them in a separate `facelink-performance-limits-approval/1`
   record bound to the limits' canonical SHA-256. Draft limits never produce a decision; the
   shipped example is draft and unapproved.
3. Print the run order with `python3 -m tools.facelink_evaluation.performance_compare plan-order
   --seed <SEED> --repeats <N>` and run baseline and candidate in that order on the same device.
   The pairing record must reproduce this order.
4. `compare` refuses cross-device, cross-lane, cross-workload or cross-capture comparisons and
   reports, per metric, each arm's mean and standard deviation across repeats and the paired
   difference (mean, standard deviation, min, max). Non-inferiority uses the worst paired worsening.
5. `PASS` requires approved limits, zero integrity faults, no untolerated condition, enough
   repeats, enough warm-up, the sustained duration target in every run and every criterion met.
   `qualification_eligible` additionally stays false for synthetic data, replay lanes, runs without
   a renderer workload and runs without a measured display present.
6. A model conversion, quantization or backend change is a new candidate: re-run the accuracy
   evaluation (#1037) as well as this comparison.

## Sustained-run runbook (manual, device-owned)

Preparation, recorded in the run manifest:

1. Inventory the actual device, OS build, SoC and supported delegates. Profile CPU/GPU/NPU only
   where the runtime supports them, and record the resolved delegate and any fallback.
2. Install the exact candidate binary; record its SHA-256, the model and configuration hashes and
   the source commit. Source-only estimates are not accepted.
3. Record initial thermal level, battery fraction, charging state, ambient temperature, screen
   brightness and network. Let the device cool to its initial state between paired runs.
4. Fix the workload: renderer (generic representative workload or measured consuming host in an
   isolated runner), 1 or 2 actors, scene resolution, effects, encoder and transport.
5. Choose `warmup_frames`, `queue_stall_threshold_ms` and `max_in_flight`, identical for baseline
   and candidate.

Runs, each producing a manifest, a trace and a report:

1. **Smoke**: `smoke_duration_ms` from the limits, live lane, no scenarios. Any integrity fault
   stops the session.
2. **Sustained**: the 60-minute target (or the owner-approved, profile-specific duration in
   `min_sustained_duration_ms`), continuous, under the declared workload. If it is not completed
   the profile stays unqualified.
3. **Scenario runs**, each recorded with its lifecycle events: permission denied and revoked,
   interrupted acquisition, background/foreground, screen rotation, stop/restart, camera hotplug
   (desktop/external cameras), invalid model and invalid delegate, concurrent load, and delegate
   fallback. Each must show detection in the report and a resolved recovery where recovery is
   expected.
4. **Paired comparison**: at least `min_repeats` baseline/candidate pairs in the seeded order.
5. Paced replay runs may be recorded for diagnosis. They are reported as `paced_replay` and are
   never equated with live measurements.

Logs stay bounded: traces carry timings and counters only, reports carry aggregates only, and no
raw face data is logged. Traces from authorized private sessions stay on the authorized runner.

External owners (app, renderer, device lab) follow the same steps and hand back the manifest,
trace, report and the pairing record, each with its SHA-256.

## Ingestion into qualification and release tooling

Reports and comparisons carry the seven identity fields, an evidence label (`SYNTHETIC_DRY_RUN` or
`DEVICE_MEASUREMENT`), a date and aggregate values only. A test checks that they contain none of the
keys the #1029 assembler rejects as non-aggregate. That assembler (unmerged) currently accepts only
`candidate_detection` evidence, so performance evidence needs a new claim level there; that is an
owner decision and is not implemented here.

## Evidence status

| Item | Status |
|---|---|
| Trace/manifest schema, analyzer, converter, comparison, limits binding | Implemented; synthetic tests only |
| Fault detection (queue stall, frame drop, stale clock/epoch, fallback, resource error, missing counters, artifact hash mismatch, lane mislabel) | Synthetic controls pass |
| Trace emitters in the Android/iOS/desktop production paths | NOT_RUN (no emitter in this change; needs device work) |
| Physical device runs (Android low/mid/high SoCs, iOS TrueDepth/RGB, desktop, browser) | NOT_RUN |
| Real renderer/encoder workload, real RTC | NOT_RUN |
| Energy/power measurement | NOT_RUN (no method implemented) |
| Owner-approved limits | Not present; the example is unapproved |
| Profile qualification | None |
