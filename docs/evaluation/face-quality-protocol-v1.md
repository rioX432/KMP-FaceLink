# Face-quality evaluation protocol v1 (E01) and event evaluator (Q07)

**Status: draft.** The machine-readable protocol is
[`tools/facelink_evaluation/protocols/face-quality-protocol-v1.json`](../../tools/facelink_evaluation/protocols/face-quality-protocol-v1.json)
(`"status": "draft"`). It is not frozen and has no owner approval record. Nothing produced with it
is evidence about people, devices or product quality. The only data in Git is a constructed
synthetic square-wave fixture (Tier 1 in [quality gates](../quality-gates.md)).

Issues: #990 (E01 protocol, parent), #997 (Q07 evaluator). Research input #1018 is a specification
proposal; this protocol reuses its statistics defaults (participant cluster, 10000 replicates, seed
20261211, 95% level, 50 ms eye-event tolerance) but does not adopt its benchmark schema.

## Files

| Path | Role |
|---|---|
| `tools/facelink_evaluation/protocol.py` | Authoritative strict validator for the protocol, freeze record and dataset manifest (standard library only). |
| `tools/facelink_evaluation/schemas/*.schema.json` | JSON Schema (2020-12) documentation copies; a test checks they agree with the validator on core cases when `jsonschema` is installed. |
| `tools/facelink_evaluation/validate_protocol.py` | CLI: prints the canonical digest and resolved status; optionally checks manifests (never opens payloads). |
| `tools/facelink_evaluation/evaluate_events.py` | Protocol-bound event evaluator; writes an aggregate-only report. |
| `tools/facelink_evaluation/cluster_bootstrap.py` | Aggregate statistics and the participant-cluster percentile bootstrap. |
| `tools/facelink_evaluation/examples/` | Synthetic dataset and its generator. |

## Tasks and events

Tasks are performance scripts: `neutral`, `cheek_puff`, `blink`, `wink_left`, `wink_right`,
`speaking`, `smiling`, `puckering`, `blowing`, `jaw_motion`, `head_turn`, `occlusion_recovery`.

Events are what is scored. Each event names one output channel, an activation threshold, an onset
matching tolerance, the tasks in which reference events are expected (`positive_tasks`) and the
named-negative tasks that contribute negative exposure (`negative_tasks`). Draft events:

| Event | Channel | Threshold | Tolerance | Positive tasks | Named negatives |
|---|---|---|---|---|---|
| `deliberate_cheek_puff` | `cheekPuff` | 0.5 | 100 ms | `cheek_puff` | neutral, speaking, smiling, puckering, blowing, jaw motion, head turn, occlusion |
| `blink_left` | `eyeBlinkLeft` | 0.5 | 50 ms | blink, wink left | neutral, wink right, speaking, smiling, head turn |
| `blink_right` | `eyeBlinkRight` | 0.5 | 50 ms | blink, wink right | neutral, wink left, speaking, smiling, head turn |

Thresholds and the puff tolerance are draft placeholders to be chosen on pilot data only, then
frozen. Deliberate puff **detection** is scored here; continuous puff **intensity** accuracy is a
separate score family that v1 does not define, and an event score must not be read as intensity
accuracy.

Event semantics come from `tools/facelink_conformance/event_metrics.py`: an event is a complete
excursion at or above the threshold bounded by observed below-threshold samples; excursions cut by
unobservable samples or the trace edge are censored and counted, not scored. Matching is one-to-one
and chronological, maximizes the number of pairs whose onset difference is within the tolerance
(inclusive), then minimizes total onset error. An unmatched estimated onset that falls in
reference-negative, reference-observable time is a false activation; any other unmatched onset (a
duplicate inside a reference event, or one in reference-unobservable time) is counted under
`unmatched_estimates_outside_negative_exposure`.

## Scores

Every score restates its unit, numerator and denominator; the validator rejects a score whose
fields differ from this table, or that lacks an aggregation or confidence-interval method.

| Metric | Unit | Numerator | Denominator | Aggregations |
|---|---|---|---|---|
| `event_recall` | fraction | matched reference events | scored reference events | `pooled_ratio`, `participant_mean` |
| `false_activations_per_hour` | activations per hour | false activations | negative-exposure hours | `pooled_ratio`, `participant_mean` |
| `onset_error_ms` / `offset_error_ms` | ms | absolute (estimate − reference) error | matched event pairs | `pooled_median_absolute`, `participant_mean_of_median_absolute` |
| `availability` | fraction | estimate-available ms | reference-eligible ms | `pooled_ratio`, `participant_mean` |

`pooled_ratio` sums numerators and denominators over participants (event- or exposure-weighted);
`participant_mean` averages per-participant ratios with equal participant weight. The draft uses
`participant_mean` for recall and `pooled_ratio` for rates and availability. Scores may be broken
down by task (per-condition reports) with the same rules.

Each score in the report has a status:

- `estimated`: estimate and interval are reported.
- `undefined_zero_denominator`: no denominator anywhere (for example zero negative exposure). The
  estimate is `null`, never `0`.
- `refused_insufficient_independent_units`: fewer participants with a positive denominator than
  `statistics.minimum_independent_participants` (draft: 12). Totals are reported; no estimate or
  interval is.

## Missing and not-ready data

| Policy key | Draft value | Meaning |
|---|---|---|
| `estimate_unavailable_during_reference_event` | `count_as_miss` | A reference event with no matching estimate because the estimate was missing/not ready stays in the denominator (alternative: `exclude_and_count`, which removes it and reports the count). |
| `negative_exposure` | `estimate_observed` | False-activation denominator is reference-negative time in which the estimate was observed (alternative: `reference_eligible`). |
| `reference_unobservable` | `exclude_and_report` | Time the reference cannot label is excluded from every denominator and reported. |
| `not_ready` | `unavailable_reported_separately` | Not-ready is unavailable like missing, but integrated separately. |
| `censored_reference_events` | `exclude_and_report` | Reference events cut by unobservable time or trace edges are counted, not scored. |

Payload samples are `[timestamp_ms, value, state]` with state `observed`, `missing` or `not_ready`;
unavailable samples carry `null`, never a zero fill. Time after a trace's declared end is missing.

## Statistics

Confidence intervals use a percentile bootstrap that resamples **participants** with replacement
(all their sessions and takes together), only among participants with a positive denominator for the
score, with `random.Random(seed)` so reruns are identical. Quantiles use Hyndman and Fan (1996)
type 7 interpolation. Limits, stated rather than corrected:

- With few clusters, cluster-bootstrap intervals tend to be too narrow
  ([Cameron, Gelbach and Miller 2008](https://www.nber.org/papers/t0344));
  see also [Field and Welsh 2007](https://ideas.repec.org/a/bla/jorssb/v69y2007i3p369-390.html) on
  bootstrapping clustered data. The minimum-participant refusal is the guard; it is not a coverage
  guarantee.
- The bootstrap cannot show variation the sample lacks: if every participant scores 1.0 the interval
  is [1, 1].
- Device or site variation is not modelled unless nested in participants. Platforms and named
  device profiles are never pooled into one ranking.

## Splits and freeze

- Sessions belong to `pilot` or `evaluation`. Participants, sessions and (in the draft) devices must
  not appear in more than one split, and no payload digest may appear twice. Only `evaluation`
  takes with role `evaluation` are scored; calibration takes and pilot takes are counted, never
  scored. No frame-level random split exists.
- The pilot chooses measurement procedure, costs, thresholds and sample size. The protocol is then
  versioned and frozen before any evaluation take is scored.

`status: "frozen"` is valid only together with a separate owner record
(`facelink-evaluation-protocol-approval/1`) whose `protocol_sha256` equals the protocol's canonical
digest (key-sorted compact UTF-8 JSON; floats use Python's shortest repr, which is not RFC 8785 for
every value). A frozen protocol must also pin `evaluator_sha256`, the digest the evaluator reports
for its own scoring sources. Any change to the protocol after approval breaks the digest. A record
cannot upgrade a draft, and the evaluator has no code path that writes a record; it refuses report
paths ending in `.approval.json` or equal to an input.

**Conservative default (owner decision pending):** the record is a plain file written by the
repository owner (`approver_role: "repository_owner"`) outside the tooling, conventionally next to
the protocol as `face-quality-protocol-v1.approval.json`. Digest binding proves which protocol was
approved, not who approved it; it is not a signature. If authenticated approval is required, reuse
the reviewed P-256 issuer pattern from `captureApp/REVIEW-AUTHORIZATION.md`.

## Authorization, identity and privacy

A dataset manifest (`facelink-evaluation-dataset/1`) carries an `authorization` block
(authorization and consent references, consent version, access scope, retention date, `local_only`
execution), identity fields required by the protocol (SDK commit, model, configuration,
preprocessing, candidate), sessions with pseudonymous participant/device keys, and takes with
relative payload paths and SHA-256 digests. Before any payload is opened the evaluator checks:
protocol digest binding, purpose (same-recording parity is refused and belongs to
`compare_core_outputs.py`), data class, accepted reference source, consent version, execution mode,
retention (not expired, within the protocol limit), that `authorized_private` data has a frozen
protocol, that synthetic data uses `synthetic:` references (and private data does not), and the split
rules. Then each payload's bytes must match the manifest digest before strict parsing (shared clock
id, synthetic flag, exact channel set, no extra fields such as frames or landmarks).

The draft lists only the synthetic consent version, so no private data can pass it. Physical
participant work needs a separate owner authorization in any case; a frozen protocol is not that
authorization.

Reports are aggregate-only: no participant/session/device/take keys, payload paths, dataset id,
authorization references or samples. They carry protocol, approval, manifest, authorization-block
and evaluator digests, the interpreter version and a reproduce command with placeholder paths.
Synthetic runs are labelled `SYNTHETIC_DRY_RUN`; every report has `human_qualification: false`.
An ARKit reference is labelled as comparator agreement, never ground truth.

## Goals and stop criteria

The draft records the initial goals from #990 (deliberate puff recall ≥ 0.95, ≤ 0.1 false
activations per hour) as `binding: false`, with no named device profile yet. The evaluator never
compares results to goals. Insufficient evidence, a refused run or a skipped private lane is not a
pass.

## Commands

```bash
# Validate the protocol (prints digest and status) and the synthetic manifest.
python3 -m tools.facelink_evaluation.validate_protocol \
  tools/facelink_evaluation/protocols/face-quality-protocol-v1.json \
  --manifest tools/facelink_evaluation/examples/synthetic_dataset/manifest.json \
  --evaluation-date 2026-12-12

# Synthetic dry run (the fixture's retention date is fixed, so pass the evaluation date).
python3 -m tools.facelink_evaluation.evaluate_events \
  --protocol tools/facelink_evaluation/protocols/face-quality-protocol-v1.json \
  --manifest tools/facelink_evaluation/examples/synthetic_dataset/manifest.json \
  --evaluation-date 2026-12-12 --report-out build/synthetic-evaluation-report.json

# Regenerate the synthetic fixture after a protocol change (a test fails until you do).
python3 -m tools.facelink_evaluation.examples.build_synthetic_dataset

# Tests (also run by CI).
python3 -m unittest tools.facelink_evaluation.tests.test_protocol \
  tools.facelink_evaluation.tests.test_cluster_bootstrap tools.facelink_evaluation.tests.test_evaluate_events
```

## Not covered here

- No authorized replay or held-out data has been scored (that is E03 and needs separate
  authorization). Capture-app export into the take payload format is not implemented.
- Sample size, thresholds, the puff tolerance and named device profiles must come from a pilot.
- Sustained-load and latency measurement (#998) and conformance regressions (#996) are separate.
- Continuous signals against an independent reference, paired candidate-vs-baseline decisions and
  held-out partitions are the v2 extension: see [face-quality-protocol-v2.md](face-quality-protocol-v2.md) (#1037).
