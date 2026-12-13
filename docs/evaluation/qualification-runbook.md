# Qualification runbook: independent-reference evaluation (#1037)

This runbook orders the steps from pilot to a held-out decision. Every step that needs people,
devices, private data or an owner decision is **NOT_RUN**; this repository only contains the tooling
and synthetic fixtures. A skipped step is never a pass.

## Current status

| Step | Status | Why |
|---|---|---|
| Source inventory (public dataset candidates) | Done, inventory only | [Data-use matrix](data-use-matrix.md); no dataset is cleared for this use |
| Protocol v2 draft and validator | Done | `face-quality-protocol-v2.json` (draft, placeholder thresholds) |
| Synthetic oracle tests | PASS in CI | `tools/facelink_evaluation/tests/test_*continuous*`, `test_protocol_v2`, `test_paired_decision`, `test_import_pilot` |
| Independent human pilot | **NOT_RUN** | Needs owner authorization, consent, a collection plan and independent labels; none exists |
| Freeze (owner approval of thresholds) | **NOT_RUN** | Depends on the pilot |
| Locked qualification run | **NOT_RUN** | Depends on freeze and authorized held-out data |
| Physical tests (`independent_human_pilot`, `device_capture_latency`) | **NOT_RUN** | No receipts exist; reports list them as blockers |

## 1. Authorize before opening anything

1. The owner records authorization and consent references, the consent version, access scope,
   retention date and `local_only` execution (dataset manifest `authorization` block, same as v1).
2. For a public dataset, a signed license must cover the exact use (commercial QA, research,
   training, redistribution) — see the [data-use matrix](data-use-matrix.md). Training on any
   evaluation partition is never allowed.
3. Add the private consent version to a new protocol version; the draft only lists the synthetic one.

## 2. Pilot (`dev` partition)

Plan, for owner approval before recruitment (all numbers below are proposals to be decided, not
decisions):

- Participants recruited for diversity across the protocol's condition keys and modalities; pilot
  participants are never reused in `regression` or `locked_qualification`.
- Takes per participant: every v1 task, one `calibration` take and, if personal adaptation is
  evaluated, `enrollment` takes in their own session.
- Labels per the [annotation handbook](annotation-handbook.md), with at least two annotators for
  annotated signals; estimator outputs from the candidate and the baseline on the same recordings.
- Outputs of the pilot: inter-annotator spread (sets `max_reference_uncertainty`), observed
  variability of paired improvements (sets sample size via the bootstrap interval width), and the
  owner's choice of `meaningful_improvement`, `non_inferiority_margin`, absolute floors, hold and
  staleness limits.

Run locally:

```bash
python3 -m tools.facelink_evaluation.import_pilot --protocol <PROTOCOL_V2> --input <EXPORT_DIR> \
  --output <LOCAL_DATASET_DIR_OUTSIDE_GIT> --annotators <N>
python3 -m tools.facelink_evaluation.evaluate_continuous --protocol <PROTOCOL_V2> \
  --manifest <LOCAL_DATASET_DIR_OUTSIDE_GIT>/manifest.json --partition dev \
  --evaluation-date <DATE> --report-out <LOCAL_REPORT>
```

A `dev` report is never a decision (`decision_eligible: false`).

## 3. Freeze

1. Write the chosen thresholds into a new protocol version, set `status: frozen`, pin
   `evaluator_sha256` (`python3 -c "from tools.facelink_evaluation.evaluate_events import
   evaluator_sha256; print(evaluator_sha256())"`) and `continuous_evaluator_sha256`
   (`... evaluate_continuous import continuous_evaluator_sha256 ...`).
2. The owner writes the v1-format approval record (`facelink-evaluation-protocol-approval/1`) with
   the canonical digest printed by `python3 -m tools.facelink_evaluation.validate_protocol <PROTOCOL>`.
   The approval date must not be later than the locked run.

## 4. Locked qualification run

```bash
python3 -m tools.facelink_evaluation.evaluate_continuous --protocol <FROZEN_PROTOCOL> \
  --approval <APPROVAL> --manifest <LOCKED_MANIFEST> --partition locked_qualification \
  --locked-ledger <LEDGER> --physical-test-receipt <RECEIPT>... \
  --evaluation-date <DATE> --report-out <REPORT>
```

- Keep one ledger per locked partition, under the same access control as the data, and pass it on
  every locked run. A run under changed decision rules or another protocol is refused.
- Outcomes: `better_on_named_targets`, `reject` or `inconclusive`. A reject or inconclusive result
  is a valid negative result and is preserved; do not rerun with new thresholds on the same
  recordings — a new protocol needs a new locked partition.
- Report only safe aggregates. Do not publish per-participant values, keys or samples.

## 5. Hand-off to qualification (#1029)

The continuous report is evidence level `certified_intensity`. It does not qualify anything by
itself: the owner-approved #1029 qualification report decides, and today #1029 keeps
`certified_intensity` `not_evaluated` until it accepts this evidence schema. Fill in a
[qualification receipt](qualification-receipt-template.md) for every run.
