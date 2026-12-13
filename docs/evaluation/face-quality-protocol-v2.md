# Face-quality evaluation protocol v2: independent reference, continuous signals and held-out decisions

**Status: draft.** The machine-readable protocol is
[`tools/facelink_evaluation/protocols/face-quality-protocol-v2.json`](../../tools/facelink_evaluation/protocols/face-quality-protocol-v2.json)
(`"status": "draft"`). It is not frozen and has no owner approval record. Its decision thresholds are
placeholders. No human, device or held-out data has been scored with it; the only runs are
constructed synthetic dry runs.

Issue: #1037. This is an **extension** of the [v1 protocol and event evaluator](face-quality-protocol-v1.md)
(#990, #997, #1023), not a competing protocol. A `facelink-evaluation-protocol/2` document contains
every v1 block with the same validation, so its event definitions, scores, missing-data policy,
statistics, authorization block and freeze rule stay exactly as documented for v1. Existing v1
protocols, manifests, reports and tests are unchanged.

Related documents: [data-use matrix](data-use-matrix.md), [annotation handbook](annotation-handbook.md),
[qualification runbook](qualification-runbook.md), [qualification receipt template](qualification-receipt-template.md).

## Files

| Path | Role |
|---|---|
| `tools/facelink_evaluation/protocol.py` | Authoritative validator for protocol v1 and v2 (v2 blocks in `_validate_v2_extension`). |
| `tools/facelink_evaluation/continuous_dataset.py` | Dataset manifest `/2` and continuous take payload validation. |
| `tools/facelink_evaluation/continuous_metrics.py` | Per-take continuous metrics and eligibility accounting. |
| `tools/facelink_evaluation/paired_decision.py` | Participant aggregation, paired differences, strata, decisions, locked-partition ledger. |
| `tools/facelink_evaluation/evaluate_continuous.py` | Evaluator CLI and aggregate-only report. |
| `tools/facelink_evaluation/import_pilot.py` | Local CSV import for an authorized pilot (not run). |
| `tools/facelink_evaluation/examples/build_synthetic_continuous_dataset.py` | Synthetic generator with injectable failures. |

There is no JSON Schema copy for v2; `protocol.py` is authoritative (the v1 schema copies under
`schemas/` still describe v1 and still reject a v2 document).

## What v2 adds

### Signals and truth

Each continuous signal declares its quantity, unit, side, accepted truth source, reference
comparators, required independent annotators, maximum usable reference uncertainty, the tasks in
which it is scored, its peak definition, a static tolerance (jitter) and a recovery tolerance.

- **Truth sources**: `independent_human_annotation` (at least two annotators) or `calibrated_geometry`.
  ARKit or any other estimator may only be named in `reference_comparators`; declaring one as truth
  is a validation error. `synthetic_simulator_geometry` is not declarable: it is accepted
  automatically, and only, for `synthetic` datasets, and a synthetic payload must use it.
- **Units**: one unit per quantity (aperture `millimeter`, head and gaze pose `degree`, expression
  intensity `annotated_intensity_fraction` as defined in the [annotation handbook](annotation-handbook.md)).
  Every reference and estimate trace restates its unit; any difference is refused. The evaluator
  never converts units or scales; a mapping from an estimator coefficient to a physical unit is
  preprocessing and must be bound in the system identity.
- No emotion label is a truth source.

Draft signals: left/right eye aperture, lip aperture, head yaw (calibrated geometry) and cheek-puff
intensity (independent annotation). Gaze is defined in the vocabulary but has no draft signal.

### Continuous scoring constants

| Key | Draft | Meaning |
|---|---|---|
| `alignment` | `shared_clock_timestamps` (only value) | Estimates are compared at reference timestamps on one clock. Cross-correlation or any fitted shift is refused because it erases latency. |
| `estimate_resampling` | `zero_order_hold_without_gap_crossing` (only value) | The latest estimate sample at or before the reference instant, only if it is itself observed. No interpolation. |
| `max_hold_ms` | 50 | Older last samples are `hold_exceeded` (unsupported). |
| `stale_after_ms` | 200 | A value whose source frame is older is `stale` (unsupported). |
| `latency_match_tolerance_ms` | 10 | Jitter comparisons are refused when the candidate is slower than the baseline by more. |
| `modality_pooling` | `never` (only value) | RGB and RGB-D are separate strata. |
| `unit_conversion` | `refused` (only value) | |

### Eligibility accounting

Every reference sample of a scored take is an eligible input and is counted once:

- **unscorable** (excluded from errors, counted): `reference_invalid`, `reference_uncertain`,
  `reference_occluded`, `reference_uncertainty_above_max`;
- **unsupported** (scorable, estimate unusable, counted in coverage): `missing`, `not_ready`,
  `no_face`, `no_estimate`, `hold_exceeded`, `stale`;
- **observable**: scored.

Reference samples are not independent units. The report gives sample accounting only as accounting;
every `n` is people, and counts are people, sessions, devices, takes and peaks (events).

### Metrics

| Metric | Unit | Better | Decision use | Per-participant value |
|---|---|---|---|---|
| `mean_absolute_error` | signal unit | lower | yes | mean absolute error over observable samples |
| `coverage` | fraction | higher | yes | observable / scorable |
| `peak_attenuation` | fraction | — | descriptive only | mean of `1 - estimate excursion / reference excursion` (negative = overshoot) |
| `peak_amplitude_error` | fraction | lower | yes | mean of the absolute value of the same quantity |
| `jitter_rms` | signal unit | lower | yes, matched latency only | RMS frame change minus reference change in static reference |
| `median_latency_ms` | ms | lower | yes | median of estimate time minus source frame time |
| `recovery_time_ms` | ms | lower | yes | median time from end of occlusion to first estimate within tolerance |

Peaks are reference excursions of at least `peak.min_excursion` from the take's reference median; a
peak touching unscorable reference or a take edge is censored, one with any unsupported estimate
inside it is unsupported; both are counted, neither is scored. Optional avatar rendering fidelity is
not part of this report (`avatar_visible_behavior: not_evaluated`).

### Strata, partitions and grouping

- Sessions carry participant, session and device keys (pseudonymous), a `partition`, a
  `sensor_modality` (`rgb` / `rgbd`) and the protocol's `condition_keys` (draft: `lighting`, `eyewear`).
- Partitions: `train` (never scored), `dev` (pilot), `regression`, `locked_qualification` (decision).
  Participants, sessions and (draft) devices may not appear in two partitions; no payload twice.
- Take roles: `evaluation`, `calibration`, `enrollment`. Calibration and enrollment takes are never
  scored, and a session with enrollment takes cannot hold scored takes, so personal adaptation only
  sees data that is not scored.
- Strata reported per modality: the whole modality, each condition label and each task.

### Paired statistics

For each participant, all takes are summed first; candidate and baseline values come from the same
recordings. The paired improvement (baseline minus candidate for lower-is-better metrics, candidate
minus baseline otherwise) is averaged over participants with equal weight, and its interval uses the
v1 participant-cluster percentile bootstrap (`cluster_bootstrap.percentile_interval`, protocol seed,
replicates and level). Fewer participants than `statistics.minimum_independent_participants` gives
`refused_insufficient_independent_units`; participants with a value for only one system are counted
as `participants_without_pair`. The worst stratum per decision metric and every insufficient stratum
are reported.

### Preregistration and decisions

`preregistration` holds named `targets` (signal, metric, meaningful improvement, non-inferiority
margin), `required` metrics (non-inferiority margin), `absolute_floors` on the candidate,
`require_all_strata_sufficient` and `required_physical_tests`. Rules per modality:

- target met: lower bound of the whole-modality improvement ≥ meaningful improvement, and not worse
  than the margin in any other stratum;
- required met: lower bound > −margin in every stratum; floor met: the candidate interval lies on the
  right side of the floor;
- any interval wholly on the wrong side (below −margin, or beyond a floor) **rejects**;
- otherwise, including too few participants or jitter at unmatched latency, **inconclusive**.

`better_on_named_targets` needs every rule met in every modality present. A modality is never pooled
with another and there is no cross-device ranking. A synthetic dataset, a partition other than
`locked_qualification`, or a draft protocol can never yield `better_on_named_targets`: the rule
outcome is reported, the outcome is downgraded to `inconclusive`. ARKit cannot be a truth source, so
ARKit similarity alone can never pass either.

### Frozen-threshold gate

- The decision-rule digest (`decision_rules_sha256`, canonical digest of `preregistration`) is part
  of the protocol digest, which the v1 owner approval record binds. A frozen v2 protocol must pin both
  `evaluator_sha256` (event evaluator) and `continuous_evaluator_sha256` (this evaluator).
- `locked_qualification` is scored only with a frozen protocol whose approval date is not after the
  evaluation date, and only with `--locked-ledger`. The ledger (`facelink-locked-partition-ledger/1`)
  lists, per locked run, the protocol digest, decision-rule digest, locked payload digests, date and
  report digest. A locked run is refused when any of its payloads was already scored under other
  decision rules or another protocol, so thresholds, margins and floors cannot be adjusted after a
  held-out result exists. The CLI appends the entry after writing the report.

### Report and #1029 compatibility

`facelink-evaluation-continuous-report/1` reuses the v1 report fields that the #1029 qualification
assembler reads (`evidence_label`, `protocol{status, sha256, approval_sha256}`,
`dataset{data_class, reference_semantics, identity, manifest_sha256}`, `evaluator.sha256`,
`counts`, and `scores[]` with `id`, `metric`, `status`, `estimate`, `confidence_interval{low, high,
level}`, `independent_participants_with_denominator`). It declares `evidence_level:
certified_intensity` (#1029's claim name) and lists the other levels separately: candidate detection
stays in `facelink-evaluation-report/1`, avatar-visible behavior is not evaluated. `dataset.identity`
is the candidate identity with every #1029 evidence identity field; `binding` adds baseline identity,
decision-rule, label-set, authorization, manifest and evaluator digests. `certification` lists every
blocker (synthetic data, non-locked partition, draft protocol, outcome, unestimated decision metric,
physical tests without a matching PASS receipt). Even without blockers, qualification is decided by
the owner-approved #1029 report; `human_qualification` is always `false`.

Shared names that need agreement with #1029 when it merges: this report schema name;
`reference_semantics` value `calibrated_geometric_reference` (#1029 currently accepts only
`independent_annotation` for recorded evidence); and acceptance of `certified_intensity` evidence,
which #1029 keeps `not_evaluated` until it accepts an evidence schema.

## Commands

```bash
# Synthetic dry run (draft protocol, dev partition; never a decision).
python3 -m tools.facelink_evaluation.examples.build_synthetic_continuous_dataset build/synthetic-continuous
python3 -m tools.facelink_evaluation.evaluate_continuous \
  --protocol tools/facelink_evaluation/protocols/face-quality-protocol-v2.json \
  --manifest build/synthetic-continuous/manifest.json --partition dev \
  --evaluation-date 2026-12-13 --report-out build/synthetic-continuous-report.json

# Same with an injected candidate failure (stale, left_right_swap, wink_leak, peak_attenuation, missing, delay).
python3 -m tools.facelink_evaluation.examples.build_synthetic_continuous_dataset build/synthetic-stale stale

# Tests (also run by CI).
python3 -m unittest tools.facelink_evaluation.tests.test_protocol_v2 \
  tools.facelink_evaluation.tests.test_continuous_metrics tools.facelink_evaluation.tests.test_paired_decision \
  tools.facelink_evaluation.tests.test_evaluate_continuous tools.facelink_evaluation.tests.test_import_pilot
```

## Not covered here

- No independent human pilot, held-out or device data has been scored (NOT_RUN). See the
  [runbook](qualification-runbook.md).
- Signed onset/apex/offset event errors are not added; v1 still reports absolute onset and offset
  error, and apex labels have no evaluator yet.
- Draft thresholds, margins, floors, sample size and tolerances are placeholders until a pilot sets
  them and the owner freezes the protocol.
