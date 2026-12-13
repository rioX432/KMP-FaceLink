"""Paired same-device baseline/candidate comparison under owner-approved limits (QA-06 / #1039).

Inputs, each validated strictly before any metric is read:

* `facelink-performance-limits/1`: acceptance limits for one profile (absolute usability limit and
  non-inferiority margin per metric, minimum repeats, warm-up and sustained duration, required lane,
  tolerated detected conditions). `status` is `draft` until a separate
  `facelink-performance-limits-approval/1` record from the repository owner binds the limits'
  canonical SHA-256. Nothing here writes or defaults limits or approvals.
* `facelink-performance-pairing/1`: the randomized run order. Each repeat records whether baseline
  or candidate ran first; the order must equal the seeded sequence from `planned_orders`, so it
  cannot be rearranged after the fact. Each pair names both reports by file SHA-256.
* `facelink-performance-report/1` files from `performance_analysis` (trace origin only).

Refusals: cross-device or cross-lane/workload/capture comparisons (no ranking across unrelated
devices), mismatched report hashes, imported aggregates, a candidate identical to its baseline.

Per metric the comparison reports both arms' mean and sample standard deviation across repeats and
the paired difference (candidate - baseline) with its mean, standard deviation, minimum and maximum.
Non-inferiority holds when the worst paired worsening is within the margin; absolute usability holds
when every candidate repeat meets the absolute limit. `PASS` needs frozen, approved limits, zero
integrity faults, no untolerated condition, enough repeats, warm-up and sustained duration in every
run, and every criterion met. Synthetic data, replay lanes and renderer-free workloads additionally
keep `qualification_eligible` false.

Exit status: 0 comparison written, 1 refused input, 2 usage or I/O error.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import math
import random
import statistics
import sys
from pathlib import Path
from typing import Any, Mapping, Sequence

if not __package__:  # Executed as a file; make the repository root importable.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_evaluation.performance_analysis import (  # noqa: E402
    DETECTED_CONDITIONS,
    REPORT_SCHEMA,
    report_bytes,
    write_atomic,
)
from tools.facelink_evaluation.performance_trace import LANES  # noqa: E402
from tools.facelink_evaluation.protocol import (  # noqa: E402
    ProtocolError,
    _choice,
    _constant,
    _date,
    _integer,
    _list,
    _object,
    _sha256,
    _string,
    canonical_sha256,
    load_json_bytes,
)

LIMITS_SCHEMA = "facelink-performance-limits/1"
LIMITS_APPROVAL_SCHEMA = "facelink-performance-limits-approval/1"
PAIRING_SCHEMA = "facelink-performance-pairing/1"
COMPARISON_SCHEMA = "facelink-performance-comparison/1"
LIMIT_STATUSES = ("draft", "frozen")
DIRECTIONS = ("lower_is_better", "higher_is_better")
APPROVAL_DECISION = "FREEZE_APPROVED"
APPROVER_ROLE = "repository_owner"
PAIRING_METHOD = "python_random_seeded"
ORDERS = (["baseline", "candidate"], ["candidate", "baseline"])
MIN_REPEATS_FLOOR = 2  # a variance across repeats needs at least two pairs
BASELINE_FIRST_PROBABILITY = 0.5
SAME_RUN_CONDITIONS = ("lane", "transport", "warmup_frames")
DEVICE_FIELDS = ("platform", "manufacturer", "model", "os_version", "soc", "build_fingerprint_sha256")

LIMITS_KEYS = (
    "schema_version", "limits_id", "limits_version", "status", "profile_id", "required_lane", "min_repeats",
    "min_warmup_frames", "min_sustained_duration_ms", "smoke_duration_ms", "tolerated_conditions", "criteria",
    "rationale",
)
CRITERION_KEYS = ("metric", "direction", "absolute_limit", "non_inferiority_margin")
APPROVAL_KEYS = (
    "schema_version", "limits_id", "limits_version", "limits_sha256", "decision", "approver_role", "approver",
    "approved_on",
)
PAIRING_KEYS = ("schema_version", "profile_id", "method", "seed", "pairs")
PAIR_KEYS = ("repeat", "order", "baseline_report_sha256", "candidate_report_sha256")


class ComparisonError(ProtocolError):
    """Refused comparison input."""


def _finite(value: Any, path: str, low: float | None = None) -> float:
    if type(value) not in (int, float) or not math.isfinite(value):
        raise ComparisonError(f"{path}: expected a finite number")
    if low is not None and value < low:
        raise ComparisonError(f"{path}: {value} is outside the allowed range")
    return float(value)


# ---------------------------------------------------------------------------------------------
# Limits and approval


def validate_limits(value: Any) -> Mapping[str, Any]:
    obj = _object(value, "limits", LIMITS_KEYS)
    _constant(obj["schema_version"], "limits.schema_version", LIMITS_SCHEMA)
    for key in ("limits_id", "limits_version", "profile_id", "rationale"):
        _string(obj[key], f"limits.{key}")
    _choice(obj["status"], "limits.status", LIMIT_STATUSES)
    _choice(obj["required_lane"], "limits.required_lane", LANES)
    _integer(obj["min_repeats"], "limits.min_repeats", MIN_REPEATS_FLOOR)
    _integer(obj["min_warmup_frames"], "limits.min_warmup_frames", 1)
    sustained = _integer(obj["min_sustained_duration_ms"], "limits.min_sustained_duration_ms", 1)
    smoke = _integer(obj["smoke_duration_ms"], "limits.smoke_duration_ms", 1)
    if smoke >= sustained:
        raise ComparisonError("limits.smoke_duration_ms: the smoke run must be shorter than the sustained target")
    tolerated = _list(obj["tolerated_conditions"], "limits.tolerated_conditions", allow_empty=True)
    for index, name in enumerate(tolerated):
        _choice(name, f"limits.tolerated_conditions[{index}]", tuple(sorted(DETECTED_CONDITIONS)))
    metrics = set()
    for index, item in enumerate(_list(obj["criteria"], "limits.criteria")):
        path = f"limits.criteria[{index}]"
        criterion = _object(item, path, CRITERION_KEYS)
        metric = _string(criterion["metric"], f"{path}.metric")
        if metric in metrics:
            raise ComparisonError(f"{path}.metric: duplicate criterion for {metric!r}")
        metrics.add(metric)
        _choice(criterion["direction"], f"{path}.direction", DIRECTIONS)
        _finite(criterion["absolute_limit"], f"{path}.absolute_limit")
        _finite(criterion["non_inferiority_margin"], f"{path}.non_inferiority_margin", 0.0)
    return obj


def validate_limits_approval(value: Any) -> Mapping[str, Any]:
    obj = _object(value, "approval", APPROVAL_KEYS)
    _constant(obj["schema_version"], "approval.schema_version", LIMITS_APPROVAL_SCHEMA)
    _string(obj["limits_id"], "approval.limits_id")
    _string(obj["limits_version"], "approval.limits_version")
    _sha256(obj["limits_sha256"], "approval.limits_sha256")
    _constant(obj["decision"], "approval.decision", APPROVAL_DECISION)
    _constant(obj["approver_role"], "approval.approver_role", APPROVER_ROLE)
    _string(obj["approver"], "approval.approver")
    _date(obj["approved_on"], "approval.approved_on")
    return obj


def resolve_limits_state(limits: Mapping[str, Any], approval: Mapping[str, Any] | None) -> dict[str, Any]:
    """`frozen` holds only with a matching owner record; a record never upgrades a draft."""
    digest = canonical_sha256(limits)
    if limits["status"] == "draft":
        if approval is not None:
            raise ComparisonError("approval: draft limits cannot carry a freeze record")
        return {"status": "draft", "sha256": digest, "approval_sha256": None}
    if approval is None:
        raise ComparisonError("limits.status: 'frozen' requires the separate owner approval record")
    validate_limits_approval(approval)
    if approval["limits_sha256"] != digest:
        raise ComparisonError("approval.limits_sha256: does not match the limits' canonical digest")
    if (approval["limits_id"], approval["limits_version"]) != (limits["limits_id"], limits["limits_version"]):
        raise ComparisonError("approval: limits_id/limits_version do not match the limits")
    return {"status": "frozen", "sha256": digest, "approval_sha256": canonical_sha256(approval)}


# ---------------------------------------------------------------------------------------------
# Pairing


def planned_orders(seed: int, repeats: int) -> list[list[str]]:
    """The run order for repeats 1..n. Python's seeded Mersenne Twister is stable across versions."""
    generator = random.Random(seed)
    return [list(ORDERS[0] if generator.random() < BASELINE_FIRST_PROBABILITY else ORDERS[1])
            for _ in range(repeats)]


def validate_pairing(value: Any, profile_id: str) -> Mapping[str, Any]:
    obj = _object(value, "pairing", PAIRING_KEYS)
    _constant(obj["schema_version"], "pairing.schema_version", PAIRING_SCHEMA)
    if obj["profile_id"] != profile_id:
        raise ComparisonError("pairing.profile_id: does not match the limits profile")
    _constant(obj["method"], "pairing.method", PAIRING_METHOD)
    seed = _integer(obj["seed"], "pairing.seed", 0)
    pairs = _list(obj["pairs"], "pairing.pairs")
    expected = planned_orders(seed, len(pairs))
    seen: set[str] = set()
    for index, item in enumerate(pairs):
        path = f"pairing.pairs[{index}]"
        pair = _object(item, path, PAIR_KEYS)
        _constant(pair["repeat"], f"{path}.repeat", index + 1)
        if pair["order"] != expected[index]:
            raise ComparisonError(f"{path}.order: does not match the seeded randomized order")
        for key in ("baseline_report_sha256", "candidate_report_sha256"):
            digest = _sha256(pair[key], f"{path}.{key}")
            if digest in seen:
                raise ComparisonError(f"{path}.{key}: a report may appear in only one pair")
            seen.add(digest)
    return obj


# ---------------------------------------------------------------------------------------------
# Comparison


def _metric(report: Mapping[str, Any], dotted: str) -> float | None:
    value: Any = report
    for part in dotted.split("."):
        if not isinstance(value, dict) or part not in value:
            return None
        value = value[part]
    return float(value) if type(value) in (int, float) else None


def _spread(values: Sequence[float]) -> dict[str, float | None]:
    return {
        "mean": statistics.fmean(values),
        "stdev": statistics.stdev(values) if len(values) >= MIN_REPEATS_FLOOR else None,
        "min": min(values), "max": max(values),
    }


def _check_report(report: Any, digest: str) -> Mapping[str, Any]:
    if not isinstance(report, dict) or report.get("schema_version") != REPORT_SCHEMA:
        raise ComparisonError(f"report {digest[:12]}: expected schema_version {REPORT_SCHEMA!r}")
    if report.get("origin") != "trace":
        raise ComparisonError(f"report {digest[:12]}: imported aggregates cannot enter a paired comparison")
    return report


def _consistency(baselines: Sequence[Mapping[str, Any]], candidates: Sequence[Mapping[str, Any]]) -> None:
    everything = list(baselines) + list(candidates)
    first = everything[0]
    for report in everything[1:]:
        if [report["device"][k] for k in DEVICE_FIELDS] != [first["device"][k] for k in DEVICE_FIELDS] or \
                report["identity"]["device_profile"] != first["identity"]["device_profile"]:
            raise ComparisonError("cross-device comparison refused: rankings across devices are not produced")
        for key in SAME_RUN_CONDITIONS:
            if report["run"][key] != first["run"][key]:
                raise ComparisonError(f"run.{key} differs between compared reports")
        for key in ("workload", "capture"):
            if report[key] != first[key]:
                raise ComparisonError(f"{key} differs between compared reports; the workload must be identical")
        if report["queue"]["queue_stall_threshold_ms"] != first["queue"]["queue_stall_threshold_ms"]:
            raise ComparisonError("queue stall detection threshold differs between compared reports")
        if report["analyzer"]["sha256"] != first["analyzer"]["sha256"]:
            raise ComparisonError("reports were produced by different analyzer sources")
    for arm, reports in (("baseline", baselines), ("candidate", candidates)):
        if any(report["identity"] != reports[0]["identity"] for report in reports):
            raise ComparisonError(f"{arm} reports do not share one identity")
    if baselines[0]["identity"]["candidate_id"] == candidates[0]["identity"]["candidate_id"]:
        raise ComparisonError("candidate_id is the same for baseline and candidate")


def _run_blockers(arm: str, report: Mapping[str, Any], limits: Mapping[str, Any]) -> tuple[list[str], list[str]]:
    """(blockers that make the comparison not evaluable, failures of the run itself)."""
    prefix = f"{arm} {report['run']['run_id']}"
    blockers, failures = [], []
    if not report["verdict"]["integrity_ok"]:
        names = ", ".join(item["fault"] for item in report["integrity_faults"])
        blockers.append(f"{prefix}: integrity faults ({names})")
    untolerated = [item["condition"] for item in report["detected_conditions"]
                   if item["condition"] not in limits["tolerated_conditions"]]
    if untolerated:
        # A faulty candidate fails; a faulty baseline leaves nothing valid to compare against.
        (failures if arm == "candidate" else blockers).append(
            f"{prefix}: untolerated conditions ({', '.join(untolerated)})")
    if report["run"]["warmup_frames"] < limits["min_warmup_frames"]:
        blockers.append(f"{prefix}: warm-up shorter than {limits['min_warmup_frames']} frames")
    duration = report["sustained"]["steady_duration_ms"]
    if duration is None or duration < limits["min_sustained_duration_ms"]:
        blockers.append(f"{prefix}: sustained duration {duration} ms is below the target; profile stays unqualified")
    return blockers, failures


def _criterion(criterion: Mapping[str, Any], baselines: Sequence[Mapping[str, Any]],
               candidates: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    metric = criterion["metric"]
    base = [_metric(report, metric) for report in baselines]
    cand = [_metric(report, metric) for report in candidates]
    entry: dict[str, Any] = {key: criterion[key] for key in CRITERION_KEYS}
    if any(value is None for value in base + cand):
        return {**entry, "status": "NOT_EVALUABLE", "reason": "metric missing or non-numeric in a report"}
    lower = criterion["direction"] == "lower_is_better"
    diffs = [c - b for b, c in zip(base, cand)]
    worsening = [d if lower else -d for d in diffs]
    absolute_ok = all(c <= criterion["absolute_limit"] if lower else c >= criterion["absolute_limit"] for c in cand)
    non_inferior = max(worsening) <= criterion["non_inferiority_margin"]
    return {
        **entry,
        "status": "MET" if absolute_ok and non_inferior else "NOT_MET",
        "absolute_usability_met": absolute_ok,
        "non_inferiority_met": non_inferior,
        "worst_paired_worsening": max(worsening),
        "baseline": _spread(base), "candidate": _spread(cand), "paired_difference": _spread(diffs),
    }


def _qualification_blockers(reports: Sequence[Mapping[str, Any]]) -> list[str]:
    blockers = set()
    for report in reports:
        if report["run"]["data_class"] == "synthetic":
            blockers.add("synthetic data is never qualification evidence")
        if report["run"]["lane"] != "live_camera":
            blockers.add("replay lanes cannot qualify live camera-to-display performance")
        if report["workload"]["renderer"] == "none":
            blockers.add("no renderer workload; a benchmark-only run cannot certify a profile")
        if report["rates"]["display_present_rate_hz"] is None:
            blockers.add("display present was not measured")
    return sorted(blockers)


def compare(limits_value: Any, approval_value: Any | None, pairing_value: Any, reports_by_sha: Mapping[str, Any],
            comparison_date: _dt.date, allow_unapproved_limits: bool = False) -> dict[str, Any]:
    limits = validate_limits(limits_value)
    state = resolve_limits_state(limits, approval_value)
    if state["status"] == "draft" and not allow_unapproved_limits:
        raise ComparisonError("limits are draft (unapproved); pass --allow-unapproved-limits for a non-decision")
    pairing = validate_pairing(pairing_value, limits["profile_id"])
    baselines, candidates = [], []
    for pair in pairing["pairs"]:
        for digest, arm in ((pair["baseline_report_sha256"], baselines), (pair["candidate_report_sha256"], candidates)):
            if digest not in reports_by_sha:
                raise ComparisonError(f"report {digest[:12]}: named by the pairing but not supplied")
            arm.append(_check_report(reports_by_sha[digest], digest))
    try:
        _consistency(baselines, candidates)
        return _decide(limits, state, pairing, baselines, candidates, comparison_date)
    except (KeyError, TypeError, IndexError) as error:
        raise ComparisonError(f"malformed performance report: missing or invalid field {error}") from error


def _decide(limits: Mapping[str, Any], state: Mapping[str, Any], pairing: Mapping[str, Any],
            baselines: Sequence[Mapping[str, Any]], candidates: Sequence[Mapping[str, Any]],
            comparison_date: _dt.date) -> dict[str, Any]:
    blockers, failures = [], []
    if baselines[0]["run"]["lane"] != limits["required_lane"]:
        raise ComparisonError(f"lane {baselines[0]['run']['lane']!r} is not the limits' {limits['required_lane']!r}")
    if len(pairing["pairs"]) < limits["min_repeats"]:
        blockers.append(f"{len(pairing['pairs'])} repeats is below the required {limits['min_repeats']}")
    for arm, reports in (("baseline", baselines), ("candidate", candidates)):
        for report in reports:
            run_blockers, run_failures = _run_blockers(arm, report, limits)
            blockers += run_blockers
            failures += run_failures
    criteria = [_criterion(criterion, baselines, candidates) for criterion in limits["criteria"]]
    if any(item["status"] == "NOT_EVALUABLE" for item in criteria):
        blockers.append("a criterion metric is not evaluable")
    if state["status"] == "draft":
        decision = "NOT_EVALUATED_UNAPPROVED_LIMITS"
    elif blockers:
        decision = "NOT_EVALUABLE"
    else:
        met = not failures and all(item["status"] == "MET" for item in criteria)
        decision = "PASS" if met else "FAIL"
    qualification = _qualification_blockers(baselines + candidates)
    synthetic = any(report["run"]["data_class"] == "synthetic" for report in baselines + candidates)
    return {
        "schema_version": COMPARISON_SCHEMA,
        "evidence_label": "SYNTHETIC_DRY_RUN" if synthetic else "DEVICE_MEASUREMENT",
        "comparison_date": comparison_date.isoformat(),
        "profile_id": limits["profile_id"],
        "identity": dict(candidates[0]["identity"]),
        "baseline_identity": dict(baselines[0]["identity"]),
        "device": dict(candidates[0]["device"]),
        "lane": limits["required_lane"],
        "limits": dict(state),
        "pairing": {
            "sha256": canonical_sha256(pairing), "method": pairing["method"], "seed": pairing["seed"],
            "repeats": len(pairing["pairs"]),
            "baseline_first": sum(1 for pair in pairing["pairs"] if pair["order"] == ORDERS[0]),
        },
        "criteria": criteria,
        "blockers": blockers,
        "failures": failures,
        "decision": decision,
        "qualification_eligible": decision == "PASS" and not qualification,
        "qualification_blockers": qualification,
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    plan = sub.add_parser("plan-order", help="print the seeded run order for a pairing record")
    plan.add_argument("--seed", type=int, required=True)
    plan.add_argument("--repeats", type=int, required=True)
    run = sub.add_parser("compare", help="write a paired comparison")
    run.add_argument("--limits", type=Path, required=True)
    run.add_argument("--approval", type=Path)
    run.add_argument("--pairing", type=Path, required=True)
    run.add_argument("--report", type=Path, action="append", required=True)
    run.add_argument("--comparison-out", type=Path, required=True)
    run.add_argument("--comparison-date", help="YYYY-MM-DD (default: today, UTC)")
    run.add_argument("--allow-unapproved-limits", action="store_true")
    args = parser.parse_args(argv)
    if args.command == "plan-order":
        if args.seed < 0 or args.repeats < 1:
            print("--seed must be >= 0 and --repeats >= 1", file=sys.stderr)
            return 2
        for repeat, order in enumerate(planned_orders(args.seed, args.repeats), start=1):
            print(f"{repeat}: {' then '.join(order)}")
        return 0
    try:
        today = (_dt.date.fromisoformat(args.comparison_date) if args.comparison_date
                 else _dt.datetime.now(_dt.timezone.utc).date())
    except ValueError:
        print("--comparison-date: expected YYYY-MM-DD", file=sys.stderr)
        return 2
    inputs = [args.limits, args.pairing, *args.report] + ([args.approval] if args.approval else [])
    if args.comparison_out.resolve() in {path.resolve() for path in inputs}:
        print("refused: --comparison-out must not overwrite an input", file=sys.stderr)
        return 1
    try:
        reports = {}
        for path in args.report:
            data = path.read_bytes()
            reports[hashlib.sha256(data).hexdigest()] = load_json_bytes(data, str(path.name))
        approval = load_json_bytes(args.approval.read_bytes(), "approval") if args.approval else None
        result = compare(load_json_bytes(args.limits.read_bytes(), "limits"), approval,
                         load_json_bytes(args.pairing.read_bytes(), "pairing"), reports, today,
                         args.allow_unapproved_limits)
    except ProtocolError as error:
        print(f"refused: {error}", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"cannot read input: {error}", file=sys.stderr)
        return 2
    try:
        write_atomic(args.comparison_out, report_bytes(result))
    except OSError as error:
        print(f"cannot write comparison: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
