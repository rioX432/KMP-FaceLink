"""Independent-reference continuous evaluator with paired held-out decisions (#1037).

Extends the #1023 protocol and event evaluator; it does not replace them. Order, each step failing
closed before the next:

1. Validate a `facelink-evaluation-protocol/2` protocol, resolve its freeze state with the same owner
   record as `/1`, check the interpreter and, for a frozen protocol, this evaluator's own source
   digest against `continuous_evaluator_sha256`.
2. Validate the dataset `/2` manifest, its authorization metadata (shared with `/1`), partition
   disjointness, the enrollment rule and the requested partition. Training data is never scored; the
   locked qualification partition needs a frozen protocol approved on or before the evaluation date
   and the locked-partition ledger, which refuses any locked recording already scored under other
   decision rules or another protocol.
3. Read each scored payload, verify its digest, parse it strictly (units, truth source, annotators,
   shared clock) and score every signal for both systems with `continuous_metrics`.
4. Aggregate by participant, compare candidate with baseline per participant, evaluate the
   preregistered rules per modality and stratum, and write an aggregate-only report. The CLI appends
   a ledger entry after a locked-partition report is written.

The report uses the #1023 report fields that the #1029 qualification assembler reads (evidence label,
protocol, dataset identity, evaluator, counts, scores with status and interval) under its own schema
`facelink-evaluation-continuous-report/1`, at evidence level `certified_intensity`. It never sets
`human_qualification`; certification stays with the owner-approved qualification report.

Exit status: 0 report written, 1 invalid or refused input, 2 usage or I/O error.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import sys
from pathlib import Path
from typing import Any, Mapping, Sequence

if not __package__:  # Executed as a file; make the repository root importable.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_evaluation import paired_decision as pd  # noqa: E402
from tools.facelink_evaluation.continuous_dataset import (  # noqa: E402
    SYSTEMS,
    DatasetError,
    check_dataset_v2,
    digest_of_digests,
    parse_continuous_take,
    partition_payload_digests,
    validate_manifest_v2,
)
from tools.facelink_evaluation.continuous_metrics import (  # noqa: E402
    UNSCORABLE_REASONS,
    UNSUPPORTED_REASONS,
    SignalTakeResult,
    score_signal_take,
)
from tools.facelink_evaluation.evaluate_events import (  # noqa: E402
    EvaluationError,
    _refuse_report_path,
    _write_atomic,
    evaluator_sha256,
)
from tools.facelink_evaluation.protocol import (  # noqa: E402
    CONTINUOUS_METRICS,
    DECISION_PARTITION,
    PROTOCOL_SCHEMA_V2,
    FreezeState,
    ProtocolError,
    canonical_sha256,
    decision_rules_sha256,
    load_json_bytes,
    resolve_freeze_state,
    validate_protocol,
)

REPORT_SCHEMA = "facelink-evaluation-continuous-report/1"
RECEIPT_SCHEMA = "facelink-physical-test-receipt/1"
RECEIPT_STATUSES = ("PASS", "FAIL", "NOT_RUN", "BLOCKED", "NOT_APPLICABLE")
EVIDENCE_LEVEL = "certified_intensity"
CONTINUOUS_EVALUATOR_SOURCES = (
    "tools/facelink_conformance/replay_contract.py",
    "tools/facelink_evaluation/cluster_bootstrap.py",
    "tools/facelink_evaluation/continuous_dataset.py",
    "tools/facelink_evaluation/continuous_metrics.py",
    "tools/facelink_evaluation/evaluate_continuous.py",
    "tools/facelink_evaluation/evaluate_events.py",
    "tools/facelink_evaluation/paired_decision.py",
    "tools/facelink_evaluation/protocol.py",
)
REFERENCE_SEMANTICS = {
    "independent_human_annotation": "independent_annotation",
    "calibrated_geometry": "calibrated_geometric_reference",
}
REPRODUCE_COMMAND = (
    "python3 -m tools.facelink_evaluation.evaluate_continuous --protocol <PROTOCOL> --manifest <MANIFEST> "
    "--partition <PARTITION> [--approval <APPROVAL>] [--locked-ledger <LEDGER>] "
    "[--physical-test-receipt <RECEIPT>...] --evaluation-date <DATE> --report-out <REPORT>"
)


def continuous_evaluator_sha256() -> str:
    return evaluator_sha256(sources=CONTINUOUS_EVALUATOR_SOURCES)


# ---------------------------------------------------------------------------------------------
# Inputs


def _check_runtime(protocol: Mapping[str, Any], freeze: FreezeState, version: Sequence[int]) -> str:
    major, minor = (int(part) for part in protocol["runtime"]["minimum_python"].split("."))
    if tuple(version[:2]) < (major, minor):
        raise EvaluationError(f"runtime: Python {major}.{minor}+ is required by the protocol")
    identity = continuous_evaluator_sha256()
    if freeze.status == "frozen" and protocol["continuous_evaluator_sha256"] != identity:
        raise EvaluationError(
            "continuous_evaluator_sha256: this evaluator is not the one pinned by the frozen protocol"
        )
    return identity


def _physical_tests(
    protocol: Mapping[str, Any], receipts: Sequence[bytes], candidate_identity_sha256: str,
) -> list[dict[str, Any]]:
    """Status of every preregistered physical test; a test without a matching receipt is NOT_RUN."""
    found: dict[str, dict[str, Any]] = {}
    for index, data in enumerate(receipts):
        receipt = load_json_bytes(data, f"physical test receipt {index}")
        keys = {"schema_version", "test_id", "status", "candidate_identity_sha256", "receipt_date", "summary"}
        if not isinstance(receipt, dict) or set(receipt) != keys or receipt["schema_version"] != RECEIPT_SCHEMA:
            raise EvaluationError(f"physical test receipt {index}: expected {RECEIPT_SCHEMA!r} with {sorted(keys)}")
        if receipt["status"] not in RECEIPT_STATUSES:
            raise EvaluationError(f"physical test receipt {index}: status must be one of {list(RECEIPT_STATUSES)}")
        if receipt["test_id"] in found:
            raise EvaluationError(f"physical test receipt {index}: duplicate receipt for {receipt['test_id']!r}")
        found[receipt["test_id"]] = {
            "status": receipt["status"],
            "receipt_sha256": hashlib.sha256(data).hexdigest(),
            "identity_matches": receipt["candidate_identity_sha256"] == candidate_identity_sha256,
        }
    tests = []
    for test_id in protocol["preregistration"]["required_physical_tests"]:
        item = found.get(test_id)
        if item is None:
            tests.append({"id": test_id, "status": "NOT_RUN", "receipt_sha256": None})
        elif not item["identity_matches"]:
            tests.append({"id": test_id, "status": "NOT_RUN", "receipt_sha256": item["receipt_sha256"],
                          "note": "receipt is bound to another candidate identity"})
        else:
            tests.append({"id": test_id, "status": item["status"], "receipt_sha256": item["receipt_sha256"]})
    return tests


def _load_inputs(protocol_bytes: bytes, manifest_bytes: bytes, approval_bytes: bytes | None, today: _dt.date,
                 partition: str, python_version: Sequence[int]):
    try:
        protocol = validate_protocol(load_json_bytes(protocol_bytes, "protocol"))
        if protocol["schema_version"] != PROTOCOL_SCHEMA_V2:
            raise EvaluationError(f"protocol: continuous evaluation needs a {PROTOCOL_SCHEMA_V2!r} protocol")
        approval = None if approval_bytes is None else load_json_bytes(approval_bytes, "approval")
        freeze = resolve_freeze_state(protocol, approval)
        identity = _check_runtime(protocol, freeze, python_version)
        manifest = validate_manifest_v2(load_json_bytes(manifest_bytes, "manifest"), protocol)
        if manifest["protocol_sha256"] != freeze.protocol_sha256:
            raise ProtocolError("manifest.protocol_sha256: the manifest is not bound to this protocol")
        check_dataset_v2(protocol, freeze, manifest, today, partition)
        if partition == DECISION_PARTITION and _dt.date.fromisoformat(approval["approved_on"]) > today:
            raise EvaluationError("approval: the protocol must be approved before the locked partition is scored")
    except (ProtocolError, DatasetError) as error:
        raise EvaluationError(str(error)) from error
    return protocol, freeze, identity, manifest


# ---------------------------------------------------------------------------------------------
# Scoring


def _read_payload(path: Path) -> bytes:
    """The only place payload bytes are read; tests patch it to prove ordering."""
    return path.read_bytes()


def _score_takes(protocol: Mapping[str, Any], manifest: Mapping[str, Any], folder: Path,
                 partition: str) -> tuple[list[pd.Row], dict[str, int], set[str], set[str], int]:
    sessions = {session["session_key"]: session for session in manifest["sessions"]}
    synthetic = manifest["data_class"] == "synthetic"
    counts = dict.fromkeys(("calibration_takes_not_scored", "enrollment_takes_not_scored",
                            "other_partition_takes_not_scored", "takes_without_signals"), 0)
    rows: list[pd.Row] = []
    scored_sessions: set[str] = set()
    devices: set[str] = set()
    scored_takes = 0
    for take in manifest["takes"]:
        session = sessions[take["session_key"]]
        if session["partition"] != partition:
            counts["other_partition_takes_not_scored"] += 1
            continue
        if take["role"] != "evaluation":
            counts[f"{take['role']}_takes_not_scored"] += 1
            continue
        signals = [signal for signal in protocol["signals"] if take["task_id"] in signal["tasks"]]
        if not signals:
            counts["takes_without_signals"] += 1
            continue
        data = _read_payload(folder / take["payload"])
        if hashlib.sha256(data).hexdigest() != take["payload_sha256"]:
            raise EvaluationError("payload: SHA-256 does not match the manifest")
        try:
            traces = parse_continuous_take(data, signals, synthetic)
        except DatasetError as error:
            raise EvaluationError(str(error)) from error
        scored_takes += 1
        scored_sessions.add(session["session_key"])
        devices.add(session["device_key"])
        for signal in signals:
            for system in SYSTEMS:
                result = score_signal_take(traces[signal["id"]].reference, traces[signal["id"]].systems[system],
                                           signal, protocol["continuous_scoring"])
                rows.append(pd.Row(session["participant_key"], session["sensor_modality"],
                                   dict(session["conditions"]), take["task_id"], signal["id"], system, result))
    return rows, counts, scored_sessions, devices, scored_takes


def _metric_unit(signal: Mapping[str, Any], metric: str) -> str:
    unit = CONTINUOUS_METRICS[metric]["unit"]
    return signal["unit"] if unit == "signal" else unit


def _scores(protocol: Mapping[str, Any], rows: Sequence[pd.Row], modality: str) -> list[dict[str, Any]]:
    statistics = protocol["statistics"]
    tolerance = protocol["continuous_scoring"]["latency_match_tolerance_ms"]
    entries = []
    for signal in protocol["signals"]:
        signal_rows = [row for row in rows if row.signal == signal["id"]]
        if not signal_rows:
            continue
        for metric, definition in CONTINUOUS_METRICS.items():
            base = {"modality": modality, "signal": signal["id"], "metric": metric,
                    "unit": _metric_unit(signal, metric)}
            for system in SYSTEMS:
                values = pd.participant_values([row for row in signal_rows if row.system == system], metric)
                entries.append({"id": f"{modality}.{signal['id']}.{metric}.{system}", **base, "system": system,
                                **pd.summarize(list(values.values()), statistics)})
            if definition["direction"] is not None:
                entries.append({"id": f"{modality}.{signal['id']}.{metric}.paired_improvement", **base,
                                "system": "candidate_minus_baseline_improvement",
                                **pd.paired_improvement(signal_rows, signal["id"], metric, statistics, tolerance)})
    return entries


def _eligibility(rows: Sequence[pd.Row]) -> dict[str, Any]:
    totals: dict[str, dict[str, dict[str, SignalTakeResult]]] = {}
    for row in rows:
        bucket = totals.setdefault(row.modality, {}).setdefault(row.signal, {})
        bucket.setdefault(row.system, SignalTakeResult()).add(row.result)
    report: dict[str, Any] = {}
    for modality, signals in sorted(totals.items()):
        for signal, systems in sorted(signals.items()):
            for system, item in sorted(systems.items()):
                report.setdefault(modality, {}).setdefault(signal, {})[system] = {
                    "eligible_reference_samples": item.eligible,
                    "unscorable": {reason: item.unscorable[reason] for reason in UNSCORABLE_REASONS},
                    "scorable": item.scorable,
                    "observable": item.observable,
                    "unsupported": {reason: item.unsupported[reason] for reason in UNSUPPORTED_REASONS},
                    "errors_within_reference_uncertainty": item.errors_within_reference_uncertainty,
                    "mean_reference_uncertainty": (
                        item.reference_uncertainty_sum / item.observable if item.observable else None
                    ),
                    "peaks": {"scored": len(item.peak_ratios), "unsupported": item.peaks_unsupported,
                              "censored": item.peaks_censored},
                    "recovery": {"recovered": len(item.recovery_ms), "unrecovered": item.unrecovered},
                }
    report["note"] = "Reference samples are eligible inputs, not independent units; n is participants."
    return report


def _reference_semantics(protocol: Mapping[str, Any], synthetic: bool, rows: Sequence[pd.Row]) -> tuple[str, dict]:
    scored = sorted({row.signal for row in rows})
    by_signal = {
        signal["id"]: "constructed_synthetic_truth" if synthetic else REFERENCE_SEMANTICS[signal["truth_source"]]
        for signal in protocol["signals"] if signal["id"] in scored
    }
    values = set(by_signal.values())
    return (values.pop() if len(values) == 1 else "mixed_independent_reference"), by_signal


def _decision(protocol: Mapping[str, Any], rows: Sequence[pd.Row], eligible: bool,
              reasons: Sequence[str]) -> dict[str, Any]:
    rules = protocol["preregistration"]
    by_modality = {}
    for modality in protocol["strata"]["modalities"]:
        modality_rows = [row for row in rows if row.modality == modality]
        if modality_rows:
            by_modality[modality] = pd.evaluate_modality(
                modality_rows, rules, protocol["strata"]["condition_keys"], protocol["statistics"],
                protocol["continuous_scoring"]["latency_match_tolerance_ms"],
            )
    combined = pd.combine_outcomes({m: item["rule_outcome"] for m, item in by_modality.items()}, eligible, reasons)
    return {**combined, "scope_modalities": sorted(by_modality),
            "modalities_without_data": sorted(set(protocol["strata"]["modalities"]) - set(by_modality)),
            "by_modality": by_modality}


def _certification(decision: Mapping[str, Any], physical: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    blockers = list(decision["ineligibility_reasons"])
    if decision["outcome"] != pd.BETTER:
        blockers.append(f"decision outcome is {decision['outcome']!r}")
    for modality, item in decision["by_modality"].items():
        for entry in item["strata"]:
            if entry["stratum"] == pd.ALL_STRATUM and entry["improvement"]["status"] != pd.ESTIMATED:
                blockers.append(f"{modality} {entry['signal']} {entry['metric']}: {entry['improvement']['status']}")
    for test in physical:
        if test["status"] != "PASS":
            blockers.append(f"physical test {test['id']}: {test['status']}")
    if not decision["by_modality"]:
        blockers.append("no metric was scored")
    return {"certifiable_by_this_report": not blockers, "evidence_level": EVIDENCE_LEVEL, "blockers": blockers,
            "required_physical_tests": list(physical),
            "note": "Even without blockers, qualification needs the owner-approved #1029 qualification report."}


# ---------------------------------------------------------------------------------------------
# Whole evaluation


def evaluate(
    protocol_bytes: bytes, manifest_path: Path, approval_bytes: bytes | None, today: _dt.date, partition: str,
    ledger_entries: Sequence[Mapping[str, Any]] | None = None, receipts: Sequence[bytes] = (),
    python_version: Sequence[int] = tuple(sys.version_info[:3]),
) -> dict[str, Any]:
    """Score one partition. `ledger_entries` is required (possibly empty) for the locked partition."""
    manifest_bytes = manifest_path.read_bytes()
    protocol, freeze, identity, manifest = _load_inputs(
        protocol_bytes, manifest_bytes, approval_bytes, today, partition, python_version,
    )
    rules_sha256 = decision_rules_sha256(protocol)
    partition_digests = partition_payload_digests(manifest, partition)
    if partition == DECISION_PARTITION:
        if ledger_entries is None:
            raise EvaluationError("--locked-ledger: the locked partition is scored only with its ledger")
        try:
            pd.check_ledger(ledger_entries, freeze.protocol_sha256, rules_sha256, partition_digests)
        except pd.GateError as error:
            raise EvaluationError(str(error)) from error
    rows, counts, sessions, devices, scored_takes = _score_takes(protocol, manifest, manifest_path.parent, partition)
    synthetic = manifest["data_class"] == "synthetic"
    reasons = []
    if synthetic:
        reasons.append("synthetic data: simulator truth and synthetic success never qualify a candidate")
    if partition != DECISION_PARTITION:
        reasons.append(f"partition {partition!r} is not the locked qualification partition")
    if freeze.status != "frozen":
        reasons.append("protocol is not frozen with an owner approval record")
    candidate_identity = dict(manifest["systems"]["candidate"])
    candidate_identity_sha256 = canonical_sha256(candidate_identity)
    physical = _physical_tests(protocol, receipts, candidate_identity_sha256)
    decision = _decision(protocol, rows, not reasons, reasons)
    semantics, semantics_by_signal = _reference_semantics(protocol, synthetic, rows)
    manifest_sha256 = hashlib.sha256(manifest_bytes).hexdigest()
    by_modality = {}
    for row in rows:
        by_modality.setdefault(row.modality, []).append(row)
    return {
        "schema_version": REPORT_SCHEMA,
        "evidence_label": "SYNTHETIC_DRY_RUN" if synthetic else "AUTHORIZED_PRIVATE_ESTIMATE",
        "evidence_level": EVIDENCE_LEVEL,
        "evidence_levels": {
            "candidate_detection": "not_in_this_report; see facelink-evaluation-report/1 (evaluate_events)",
            "certified_intensity": "this_report",
            "avatar_visible_behavior": "not_evaluated",
        },
        "human_qualification": False,
        "claim": (
            "None. Synthetic dry run of the continuous evaluator mechanics; not evidence about people, devices "
            "or product quality." if synthetic else
            "Aggregate estimates under the protocol for the stated partition only. Qualification and adoption "
            "decisions are outside this evaluator."
        ),
        "evaluation_date": today.isoformat(),
        "partition": partition,
        "protocol": {
            "id": protocol["protocol_id"], "version": protocol["protocol_version"], "status": freeze.status,
            "sha256": freeze.protocol_sha256, "approval_sha256": freeze.approval_sha256,
            "decision_rules_sha256": rules_sha256,
        },
        "dataset": {
            "manifest_sha256": manifest_sha256, "data_class": manifest["data_class"],
            "reference_semantics": semantics, "reference_semantics_by_signal": semantics_by_signal,
            "authorization_sha256": canonical_sha256(manifest["authorization"]),
            "label_set_sha256": manifest["label_set_sha256"],
            "partition_payload_set_sha256": digest_of_digests(partition_digests),
            "identity": candidate_identity,
            "baseline_identity": dict(manifest["systems"]["baseline"]),
        },
        "evaluator": {
            "sha256": identity, "python": ".".join(str(part) for part in python_version),
            "third_party_dependencies": [],
        },
        "binding": {
            "candidate_identity_sha256": candidate_identity_sha256,
            "baseline_identity_sha256": canonical_sha256(manifest["systems"]["baseline"]),
            "protocol_sha256": freeze.protocol_sha256, "protocol_approval_sha256": freeze.approval_sha256,
            "decision_rules_sha256": rules_sha256, "evaluator_sha256": identity,
            "dataset_manifest_sha256": manifest_sha256, "label_set_sha256": manifest["label_set_sha256"],
            "authorization_sha256": canonical_sha256(manifest["authorization"]),
        },
        "counts": {
            "participants": len({row.participant for row in rows}), "sessions": len(sessions),
            "devices": len(devices), "scored_takes": scored_takes, **counts,
        },
        "eligibility": _eligibility(rows),
        "scores": [entry for modality in sorted(by_modality) for entry in _scores(protocol, by_modality[modality],
                                                                                 modality)],
        "decision": decision,
        "certification": _certification(decision, physical),
        "reproduce": {
            "command": REPRODUCE_COMMAND, "protocol_sha256": freeze.protocol_sha256,
            "approval_sha256": freeze.approval_sha256, "manifest_sha256": manifest_sha256,
            "evaluator_sha256": identity,
        },
        "_locked_payload_sha256s": list(partition_digests) if partition == DECISION_PARTITION else None,
    }


# ---------------------------------------------------------------------------------------------
# CLI


def _read_ledger(path: Path) -> list[Mapping[str, Any]]:
    if not path.exists():
        return []
    try:
        return pd.validate_ledger(load_json_bytes(path.read_bytes(), "ledger"))
    except (ProtocolError, pd.GateError) as error:
        raise EvaluationError(str(error)) from error


def _report_bytes(report: dict[str, Any]) -> bytes:
    public = {key: value for key, value in report.items() if not key.startswith("_")}
    return (json.dumps(public, indent=2, sort_keys=True) + "\n").encode("utf-8")


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--partition", required=True)
    parser.add_argument("--approval", type=Path)
    parser.add_argument("--locked-ledger", type=Path, help="Locked-partition ledger (read, then appended)")
    parser.add_argument("--physical-test-receipt", type=Path, action="append", default=[])
    parser.add_argument("--report-out", type=Path, required=True)
    parser.add_argument("--evaluation-date", help="YYYY-MM-DD used for retention and approval checks")
    args = parser.parse_args(argv)
    try:
        today = (_dt.date.fromisoformat(args.evaluation_date) if args.evaluation_date
                 else _dt.datetime.now(_dt.timezone.utc).date())
    except ValueError:
        print("--evaluation-date: expected YYYY-MM-DD", file=sys.stderr)
        return 2
    try:
        _refuse_report_path(args.report_out, (args.protocol, args.manifest, args.approval, args.locked_ledger,
                                              *args.physical_test_receipt))
        ledger = _read_ledger(args.locked_ledger) if args.locked_ledger else None
        report = evaluate(
            args.protocol.read_bytes(), args.manifest, args.approval.read_bytes() if args.approval else None,
            today, args.partition, ledger, [path.read_bytes() for path in args.physical_test_receipt],
        )
    except EvaluationError as error:
        print(f"refused: {error}", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"cannot read input: {error}", file=sys.stderr)
        return 2
    data = _report_bytes(report)
    try:
        _write_atomic(args.report_out, data)
        if report["_locked_payload_sha256s"] is not None:
            entry = pd.ledger_entry(
                {"protocol_id": report["protocol"]["id"], "protocol_version": report["protocol"]["version"]},
                report["protocol"]["sha256"], report["protocol"]["decision_rules_sha256"],
                report["_locked_payload_sha256s"], today, hashlib.sha256(data).hexdigest(),
            )
            ledger_document = {"schema_version": pd.LEDGER_SCHEMA, "entries": [*ledger, entry]}
            _write_atomic(args.locked_ledger, (json.dumps(ledger_document, indent=2) + "\n").encode("utf-8"))
    except OSError as error:
        print(f"cannot write report or ledger: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
