"""Event-level evaluator bound to a face-quality evaluation protocol (Q07 / #997).

Order of operations, each step failing closed before the next:

1. Validate the protocol and resolve its freeze state (a `frozen` protocol needs the separate owner
   record; nothing here writes that record).
2. Check the interpreter against the protocol runtime and, for a frozen protocol, this evaluator's
   own source digest against the pinned `evaluator_sha256`.
3. Validate the dataset manifest, then its authorization metadata (protocol digest binding, purpose,
   data class, consent version, execution mode, retention, freeze requirement) and its split rules.
   No payload is opened before all of these pass.
4. Read each scored payload, verify its SHA-256 against the manifest, then parse it strictly
   (shared clock, synthetic flag, exact channel set).
5. Score every (take, event) pair with `tools.facelink_conformance.event_metrics`, aggregate by
   participant cluster and attach a seeded cluster-bootstrap interval.

The report is aggregate-only: no participant, session, device or take keys, no payload paths, no
samples. Synthetic inputs are labelled as a dry run, and no output is a human or device
qualification. Same-recording parity belongs to `tools/facelink_conformance/compare_core_outputs.py`
and is refused here.

Exit status: 0 report written, 1 invalid or refused input, 2 usage or I/O error.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import os
import sys
import tempfile
from dataclasses import dataclass
from itertools import pairwise
from math import isfinite
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

if not __package__:  # Executed as a file; make the repository root importable.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_conformance.event_metrics import (  # noqa: E402
    Event,
    TimedSample,
    evaluate_paired_traces,
    extract_events,
    match_events,
)
from tools.facelink_evaluation import cluster_bootstrap  # noqa: E402
from tools.facelink_evaluation.cluster_bootstrap import RatioCluster  # noqa: E402
from tools.facelink_evaluation.protocol import (  # noqa: E402
    FreezeState,
    ProtocolError,
    canonical_sha256,
    check_authorization,
    check_splits,
    load_json_bytes,
    resolve_freeze_state,
    validate_manifest,
    validate_protocol,
)

REPORT_SCHEMA = "facelink-evaluation-report/1"
TAKE_SCHEMA = "facelink-evaluation-take/1"
SAMPLE_STATES = ("observed", "missing", "not_ready")
MS_PER_HOUR = 3_600_000
APPROVAL_SUFFIX = ".approval.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
# Every source file whose behaviour determines a score. Their digests form the evaluator identity.
EVALUATOR_SOURCES = (
    "tools/facelink_conformance/event_metrics.py",
    "tools/facelink_conformance/replay_contract.py",
    "tools/facelink_evaluation/cluster_bootstrap.py",
    "tools/facelink_evaluation/evaluate_events.py",
    "tools/facelink_evaluation/protocol.py",
)
REPRODUCE_COMMAND = (
    "python3 -m tools.facelink_evaluation.evaluate_events --protocol <PROTOCOL> --manifest <MANIFEST> "
    "[--approval <APPROVAL>] --evaluation-date <DATE> --report-out <REPORT>"
)


class EvaluationError(ValueError):
    """Input that the evaluator refuses: unauthorized, leaking, drifting or malformed."""


@dataclass(frozen=True)
class TakeEventResult:
    """Counts and durations for one event definition on one scored take."""

    matched: int
    scored_reference_events: int
    excluded_reference_events: int
    reference_censored_events: int
    estimate_censored_events: int
    unmatched_estimates: int
    false_activations: int
    negative_exposure_ms: int
    reference_eligible_ms: int
    estimate_missing_ms: int
    estimate_not_ready_ms: int
    onset_errors_ms: tuple[int, ...]
    offset_errors_ms: tuple[int, ...]

    @property
    def estimate_available_ms(self) -> int:
        return self.reference_eligible_ms - self.estimate_missing_ms - self.estimate_not_ready_ms


@dataclass(frozen=True)
class Trace:
    samples: tuple[TimedSample, ...]
    states: tuple[str, ...]


@dataclass(frozen=True)
class TakePayload:
    reference_end_ms: int
    estimate_end_ms: int
    channels: Mapping[str, tuple[Trace, Trace]]


@dataclass
class ScoredRow:
    participant: str
    task: str
    event: str
    result: TakeEventResult


@dataclass
class _Accounting:
    reference_eligible_ms: int = 0
    estimate_missing_ms: int = 0
    estimate_not_ready_ms: int = 0
    reference_censored_events: int = 0
    estimate_censored_events: int = 0
    excluded_reference_events: int = 0
    unmatched_estimates_outside_negative_exposure: int = 0
    scored_takes: int = 0


# ---------------------------------------------------------------------------------------------
# Identity and runtime


def evaluator_sha256(root: Path = REPO_ROOT, sources: Sequence[str] = EVALUATOR_SOURCES) -> str:
    """Digest over (relative path, file SHA-256) of every scoring source, in fixed order."""
    digest = hashlib.sha256()
    for relative in sources:
        file_digest = hashlib.sha256((root / relative).read_bytes()).hexdigest()
        digest.update(f"{relative}\0{file_digest}\n".encode("utf-8"))
    return digest.hexdigest()


def check_runtime(protocol: Mapping[str, Any], freeze: FreezeState, version: Sequence[int]) -> str:
    major, minor = (int(part) for part in protocol["runtime"]["minimum_python"].split("."))
    if tuple(version[:2]) < (major, minor):
        raise EvaluationError(f"runtime: Python {major}.{minor}+ is required by the protocol")
    identity = evaluator_sha256()
    if freeze.status == "frozen" and protocol["evaluator_sha256"] != identity:
        raise EvaluationError("evaluator_sha256: this evaluator is not the one pinned by the frozen protocol")
    return identity


# ---------------------------------------------------------------------------------------------
# Payload parsing


def _read_payload(path: Path) -> bytes:
    """The only place payload bytes are read; tests patch it to prove ordering."""
    return path.read_bytes()


def _object(value: Any, path: str, keys: Sequence[str]) -> Mapping[str, Any]:
    if not isinstance(value, dict) or set(value) != set(keys):
        raise EvaluationError(f"{path}: expected an object with exactly {sorted(keys)}")
    return value


def _nonnegative_int(value: Any, path: str) -> int:
    if type(value) is not int or value < 0:
        raise EvaluationError(f"{path}: expected a nonnegative integer")
    return value


def _trace(value: Any, path: str) -> Trace:
    if not isinstance(value, list):
        raise EvaluationError(f"{path}: expected an array of [timestamp_ms, value, state] samples")
    samples, states = [], []
    for index, item in enumerate(value):
        here = f"{path}[{index}]"
        if not isinstance(item, list) or len(item) != 3:
            raise EvaluationError(f"{here}: expected [timestamp_ms, value, state]")
        timestamp, number, state = item
        _nonnegative_int(timestamp, f"{here}.timestamp_ms")
        if state not in SAMPLE_STATES:
            raise EvaluationError(f"{here}.state: must be one of {list(SAMPLE_STATES)}")
        if state == "observed":
            if type(number) not in (int, float) or not isfinite(number) or not 0 <= number <= 1:
                raise EvaluationError(f"{here}.value: observed values must be finite numbers in [0, 1]")
            samples.append(TimedSample(timestamp, float(number), True))
        else:
            if number is not None:
                raise EvaluationError(f"{here}.value: unavailable samples must carry null")
            samples.append(TimedSample(timestamp, None, False))
        states.append(state)
        if index and timestamp <= samples[-2].timestamp_ms:
            raise EvaluationError(f"{here}.timestamp_ms: timestamps must be strictly increasing")
    return Trace(tuple(samples), tuple(states))


def parse_take_payload(data: bytes, channels: frozenset[str], synthetic: bool) -> TakePayload:
    try:
        value = load_json_bytes(data, "payload")
    except ProtocolError as error:
        raise EvaluationError(str(error)) from error
    keys = (
        "schema_version", "synthetic", "reference_clock_id", "estimate_clock_id", "reference_end_ms",
        "estimate_end_ms", "channels",
    )
    obj = _object(value, "payload", keys)
    if obj["schema_version"] != TAKE_SCHEMA:
        raise EvaluationError(f"payload.schema_version: expected {TAKE_SCHEMA!r}")
    if obj["synthetic"] is not synthetic:
        raise EvaluationError("payload.synthetic: does not match the manifest data class")
    for key in ("reference_clock_id", "estimate_clock_id"):
        if not isinstance(obj[key], str) or not obj[key]:
            raise EvaluationError(f"payload.{key}: expected a non-empty string")
    if obj["reference_clock_id"] != obj["estimate_clock_id"]:
        raise EvaluationError("payload: reference and estimate use incompatible clocks")
    reference_end = _nonnegative_int(obj["reference_end_ms"], "payload.reference_end_ms")
    estimate_end = _nonnegative_int(obj["estimate_end_ms"], "payload.estimate_end_ms")
    traces = _object(obj["channels"], "payload.channels", tuple(sorted(channels)))
    parsed = {}
    for name, pair in traces.items():
        item = _object(pair, f"payload.channels.{name}", ("reference", "estimate"))
        reference = _trace(item["reference"], f"payload.channels.{name}.reference")
        estimate = _trace(item["estimate"], f"payload.channels.{name}.estimate")
        for trace, end, label in ((reference, reference_end, "reference"), (estimate, estimate_end, "estimate")):
            if trace.samples and end <= trace.samples[-1].timestamp_ms:
                raise EvaluationError(f"payload.{label}_end_ms: must be after the final {label} sample")
        parsed[name] = (reference, estimate)
    return TakePayload(reference_end, estimate_end, parsed)


# ---------------------------------------------------------------------------------------------
# Per-take scoring


def _availability(reference: Trace, estimate: Trace, reference_end: int, estimate_end: int):
    """Integrate estimate states over reference-eligible time; also return unavailable spans."""
    reference_changes = {s.timestamp_ms: s.observable for s in reference.samples}
    reference_changes[reference_end] = False
    estimate_changes = {s.timestamp_ms: state for s, state in zip(estimate.samples, estimate.states)}
    estimate_changes[estimate_end] = "missing"  # No estimate exists after its own end.
    reference_state, estimate_state = False, "missing"
    eligible = missing = not_ready = 0
    unavailable: list[tuple[int, int]] = []
    for start, end in pairwise(sorted(reference_changes.keys() | estimate_changes.keys())):
        reference_state = reference_changes.get(start, reference_state)
        estimate_state = estimate_changes.get(start, estimate_state)
        if estimate_state != "observed":
            unavailable.append((start, end))
        if not reference_state:
            continue
        eligible += end - start
        if estimate_state == "missing":
            missing += end - start
        elif estimate_state == "not_ready":
            not_ready += end - start
    return eligible, missing, not_ready, tuple(unavailable)


def _overlaps(event: Event, spans: Sequence[tuple[int, int]]) -> bool:
    return any(start < event.offset_ms and event.onset_ms < end for start, end in spans)


def score_take_event(
    payload: TakePayload, event: Mapping[str, Any], missing_policy: Mapping[str, str],
) -> TakeEventResult:
    reference, estimate = payload.channels[event["channel"]]
    threshold, tolerance = event["activation_threshold"], event["match_tolerance_ms"]
    try:
        metrics = evaluate_paired_traces(
            {"trace": reference.samples}, {"trace": estimate.samples},
            payload.reference_end_ms, payload.estimate_end_ms, threshold, tolerance,
        )["trace"]
        reference_extracted = extract_events(reference.samples, payload.reference_end_ms, threshold)
        estimate_extracted = extract_events(estimate.samples, payload.estimate_end_ms, threshold)
        matches = match_events(reference_extracted.complete, estimate_extracted.complete, tolerance)
    except ValueError as error:
        raise EvaluationError(f"payload: {error}") from error
    if len(matches) != metrics.matched_count:  # Both come from the same deterministic matcher.
        raise AssertionError("event matching is not deterministic")
    eligible, missing, not_ready, unavailable = _availability(
        reference, estimate, payload.reference_end_ms, payload.estimate_end_ms,
    )
    reference_events = reference_extracted.complete
    excluded: set[int] = set()
    if missing_policy["estimate_unavailable_during_reference_event"] == "exclude_and_count":
        excluded = {i for i, item in enumerate(reference_events) if _overlaps(item, unavailable)}
    pairs = [(i, j) for i, j in matches if i not in excluded]
    estimates = estimate_extracted.complete
    negative_ms = (
        metrics.observed_negative_ms if missing_policy["negative_exposure"] == "estimate_observed"
        else metrics.eligible_negative_ms
    )
    return TakeEventResult(
        matched=len(pairs),
        scored_reference_events=len(reference_events) - len(excluded),
        excluded_reference_events=len(excluded),
        reference_censored_events=reference_extracted.censored_count,
        estimate_censored_events=estimate_extracted.censored_count,
        unmatched_estimates=metrics.unmatched_estimates,
        false_activations=metrics.false_activation_count,
        negative_exposure_ms=negative_ms,
        reference_eligible_ms=eligible,
        estimate_missing_ms=missing,
        estimate_not_ready_ms=not_ready,
        onset_errors_ms=tuple(estimates[j].onset_ms - reference_events[i].onset_ms for i, j in pairs),
        offset_errors_ms=tuple(estimates[j].offset_ms - reference_events[i].offset_ms for i, j in pairs),
    )


# ---------------------------------------------------------------------------------------------
# Aggregation


_RATIO_FIELDS: Mapping[str, tuple[Callable[[TakeEventResult], float], Callable[[TakeEventResult], float], float]] = {
    "event_recall": (lambda r: r.matched, lambda r: r.scored_reference_events, 1.0),
    "false_activations_per_hour": (lambda r: r.false_activations, lambda r: r.negative_exposure_ms, MS_PER_HOUR),
    "availability": (lambda r: r.estimate_available_ms, lambda r: r.reference_eligible_ms, 1.0),
}
_ERROR_FIELDS: Mapping[str, Callable[[TakeEventResult], tuple[int, ...]]] = {
    "onset_error_ms": lambda r: r.onset_errors_ms,
    "offset_error_ms": lambda r: r.offset_errors_ms,
}


def _clusters(
    score: Mapping[str, Any], rows: Sequence[ScoredRow],
) -> tuple[list[Any], float | None, float, int]:
    """Per-participant clusters (sorted by key), numerator and denominator totals, participant count.

    Timing scores have no additive numerator, so their numerator total is None."""
    by_participant: dict[str, list[TakeEventResult]] = {}
    for row in rows:
        by_participant.setdefault(row.participant, []).append(row.result)
    metric = score["metric"]
    clusters: list[Any] = []
    if metric in _RATIO_FIELDS:
        numerator, denominator, _ = _RATIO_FIELDS[metric]
        numerator_total = denominator_total = 0.0
        for key in sorted(by_participant):
            num = sum(numerator(result) for result in by_participant[key])
            den = sum(denominator(result) for result in by_participant[key])
            numerator_total += num
            denominator_total += den
            if den > 0:
                clusters.append(RatioCluster(num, den))
        if metric == "false_activations_per_hour":
            denominator_total /= MS_PER_HOUR
        return clusters, numerator_total, denominator_total, len(by_participant)
    errors = _ERROR_FIELDS[metric]
    pairs = 0
    for key in sorted(by_participant):
        values = tuple(error for result in by_participant[key] for error in errors(result))
        pairs += len(values)
        if values:
            clusters.append(values)
    return clusters, None, pairs, len(by_participant)


def _statistic(score: Mapping[str, Any]) -> Callable[[Sequence[Any]], float]:
    aggregation = score["aggregation"]
    if score["metric"] in _RATIO_FIELDS:
        scale = _RATIO_FIELDS[score["metric"]][2]
        function = getattr(cluster_bootstrap, aggregation)
        return lambda clusters: function(clusters, scale)
    return getattr(cluster_bootstrap, aggregation)


def compute_score(
    score: Mapping[str, Any], rows: Sequence[ScoredRow], statistics: Mapping[str, Any],
) -> dict[str, Any]:
    clusters, numerator_total, denominator_total, participants = _clusters(score, rows)
    result: dict[str, Any] = {
        "numerator": score["numerator"],
        "numerator_total": numerator_total,
        "denominator": score["denominator"],
        "denominator_total": denominator_total,
        "participants_scored": participants,
        "independent_participants_with_denominator": len(clusters),
        "estimate": None,
        "confidence_interval": None,
    }
    if denominator_total <= 0 or not clusters:
        result["status"] = "undefined_zero_denominator"
    elif len(clusters) < statistics["minimum_independent_participants"]:
        result["status"] = "refused_insufficient_independent_units"
    else:
        statistic = _statistic(score)
        low, high = cluster_bootstrap.percentile_interval(
            clusters, statistic, statistics["replicates"], statistics["seed"], statistics["confidence_level"],
        )
        result["status"] = "estimated"
        result["estimate"] = statistic(clusters)
        result["confidence_interval"] = {
            "method": score["confidence_interval"]["method"],
            "level": statistics["confidence_level"],
            "replicates": statistics["replicates"],
            "seed": statistics["seed"],
            "quantile_method": statistics["quantile_method"],
            "low": low,
            "high": high,
        }
    return result


# ---------------------------------------------------------------------------------------------
# Whole evaluation


def _channels_by_task(protocol: Mapping[str, Any]) -> dict[str, frozenset[str]]:
    channels: dict[str, set[str]] = {task["id"]: set() for task in protocol["tasks"]}
    for event in protocol["events"]:
        for task in event["positive_tasks"] + event["negative_tasks"]:
            channels[task].add(event["channel"])
    return {task: frozenset(names) for task, names in channels.items()}


def _reference_semantics(source: str) -> str:
    return {
        "synthetic_construction": "constructed_synthetic_truth",
        "independent_human_annotation": "independent_annotation",
        "arkit_comparator": "agreement_with_comparator_not_ground_truth",
    }[source]


def evaluate(
    protocol_bytes: bytes,
    manifest_path: Path,
    approval_bytes: bytes | None,
    today: _dt.date,
    python_version: Sequence[int] = tuple(sys.version_info[:3]),
) -> dict[str, Any]:
    try:
        protocol = validate_protocol(load_json_bytes(protocol_bytes, "protocol"))
        approval = None if approval_bytes is None else load_json_bytes(approval_bytes, "approval")
        freeze = resolve_freeze_state(protocol, approval)
        identity = check_runtime(protocol, freeze, python_version)
        manifest_bytes = manifest_path.read_bytes()
        manifest = validate_manifest(load_json_bytes(manifest_bytes, "manifest"), protocol)
        check_authorization(protocol, freeze, manifest, today)
        check_splits(protocol, manifest)
    except ProtocolError as error:
        raise EvaluationError(str(error)) from error
    return _score_manifest(protocol, freeze, manifest, manifest_bytes, manifest_path.parent, identity,
                           python_version, today)


def _score_manifest(
    protocol: Mapping[str, Any], freeze: FreezeState, manifest: Mapping[str, Any], manifest_bytes: bytes,
    folder: Path, identity: str, python_version: Sequence[int], today: _dt.date,
) -> dict[str, Any]:
    sessions = {session["session_key"]: session for session in manifest["sessions"]}
    channels = _channels_by_task(protocol)
    synthetic = manifest["data_class"] == "synthetic"
    events = protocol["events"]
    rows: list[ScoredRow] = []
    counts = {"calibration_takes_not_scored": 0, "pilot_takes_not_scored": 0, "takes_without_events": 0}
    scored_sessions, scored_devices = set(), set()
    scored_takes = 0
    accounting = {event["id"]: _Accounting() for event in events}
    for take in manifest["takes"]:
        session = sessions[take["session_key"]]
        if session["split"] != protocol["splits"]["scored_split"]:
            counts["pilot_takes_not_scored"] += 1
            continue
        if take["role"] != "evaluation":
            counts["calibration_takes_not_scored"] += 1
            continue
        if not channels[take["task_id"]]:
            counts["takes_without_events"] += 1
            continue
        data = _read_payload(folder / take["payload"])
        if hashlib.sha256(data).hexdigest() != take["payload_sha256"]:
            raise EvaluationError("payload: SHA-256 does not match the manifest")
        payload = parse_take_payload(data, channels[take["task_id"]], synthetic)
        scored_takes += 1
        scored_sessions.add(session["session_key"])
        scored_devices.add(session["device_key"])
        for event in events:
            if take["task_id"] not in event["positive_tasks"] + event["negative_tasks"]:
                continue
            result = score_take_event(payload, event, protocol["missing_data"])
            rows.append(ScoredRow(session["participant_key"], take["task_id"], event["id"], result))
            _account(accounting[event["id"]], result)

    scores = []
    for score in protocol["scores"]:
        event_rows = [row for row in rows if row.event == score["event"]]
        entry = {
            "id": score["id"], "event": score["event"], "metric": score["metric"], "unit": score["unit"],
            "aggregation": score["aggregation"],
            **compute_score(score, event_rows, protocol["statistics"]),
        }
        if "task" in score["breakdown"]:
            entry["by_task"] = {
                task: compute_score(score, [row for row in event_rows if row.task == task], protocol["statistics"])
                for task in sorted({row.task for row in event_rows})
            }
        scores.append(entry)

    participants = {row.participant for row in rows}
    return {
        "schema_version": REPORT_SCHEMA,
        "evidence_label": "SYNTHETIC_DRY_RUN" if synthetic else "AUTHORIZED_PRIVATE_ESTIMATE",
        "human_qualification": False,
        "claim": (
            "None. Synthetic dry run of the evaluator mechanics; not evidence about people, devices or "
            "product quality." if synthetic else
            "Aggregate estimates under the frozen protocol only. Qualification and adoption decisions are "
            "outside this evaluator."
        ),
        "evaluation_date": today.isoformat(),
        "protocol": {
            "id": protocol["protocol_id"], "version": protocol["protocol_version"], "status": freeze.status,
            "sha256": freeze.protocol_sha256, "approval_sha256": freeze.approval_sha256,
        },
        "dataset": {
            "manifest_sha256": hashlib.sha256(manifest_bytes).hexdigest(),
            "data_class": manifest["data_class"],
            "reference_semantics": _reference_semantics(manifest["reference_source"]),
            "authorization_sha256": canonical_sha256(manifest["authorization"]),
            "identity": dict(manifest["identity"]),
        },
        "evaluator": {
            "sha256": identity,
            "python": ".".join(str(part) for part in python_version),
            "third_party_dependencies": [],
        },
        "missing_data_policy": dict(protocol["missing_data"]),
        "counts": {
            "participants": len(participants), "sessions": len(scored_sessions), "devices": len(scored_devices),
            "scored_takes": scored_takes,
            **counts,
        },
        "availability_accounting": {
            event_id: _accounting_json(item) for event_id, item in sorted(accounting.items())
        },
        "scores": scores,
        "reproduce": {
            "command": REPRODUCE_COMMAND,
            "protocol_sha256": freeze.protocol_sha256,
            "approval_sha256": freeze.approval_sha256,
            "manifest_sha256": hashlib.sha256(manifest_bytes).hexdigest(),
            "evaluator_sha256": identity,
        },
    }


def _account(item: _Accounting, result: TakeEventResult) -> None:
    item.scored_takes += 1
    item.reference_eligible_ms += result.reference_eligible_ms
    item.estimate_missing_ms += result.estimate_missing_ms
    item.estimate_not_ready_ms += result.estimate_not_ready_ms
    item.reference_censored_events += result.reference_censored_events
    item.estimate_censored_events += result.estimate_censored_events
    item.excluded_reference_events += result.excluded_reference_events
    item.unmatched_estimates_outside_negative_exposure += result.unmatched_estimates - result.false_activations


def _accounting_json(item: _Accounting) -> dict[str, int]:
    return {
        "scored_takes": item.scored_takes,
        "reference_eligible_ms": item.reference_eligible_ms,
        "estimate_missing_ms": item.estimate_missing_ms,
        "estimate_not_ready_ms": item.estimate_not_ready_ms,
        "reference_censored_events": item.reference_censored_events,
        "estimate_censored_events": item.estimate_censored_events,
        "reference_events_excluded_for_unavailable_estimate": item.excluded_reference_events,
        "unmatched_estimates_outside_negative_exposure": item.unmatched_estimates_outside_negative_exposure,
    }


# ---------------------------------------------------------------------------------------------
# CLI


def _write_atomic(path: Path, data: bytes) -> None:
    descriptor, temporary = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with os.fdopen(descriptor, "wb") as handle:
            handle.write(data)
        os.replace(temporary, path)
    except BaseException:
        os.unlink(temporary)
        raise


def _refuse_report_path(report: Path, protected: Sequence[Path | None]) -> None:
    """The evaluator writes only its report; it never writes over inputs or a freeze record."""
    if report.name.endswith(APPROVAL_SUFFIX):
        raise EvaluationError("--report-out: the evaluator never writes approval records")
    resolved = report.resolve()
    if any(path is not None and path.resolve() == resolved for path in protected):
        raise EvaluationError("--report-out: must not overwrite an input file")


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--approval", type=Path)
    parser.add_argument("--report-out", type=Path, required=True)
    parser.add_argument("--evaluation-date", help="YYYY-MM-DD used for the retention check (default: today, UTC)")
    args = parser.parse_args(argv)
    try:
        today = (
            _dt.date.fromisoformat(args.evaluation_date) if args.evaluation_date
            else _dt.datetime.now(_dt.timezone.utc).date()
        )
    except ValueError:
        print("--evaluation-date: expected YYYY-MM-DD", file=sys.stderr)
        return 2
    try:
        _refuse_report_path(args.report_out, (args.protocol, args.manifest, args.approval))
        protocol_bytes = args.protocol.read_bytes()
        approval_bytes = args.approval.read_bytes() if args.approval else None
        report = evaluate(protocol_bytes, args.manifest, approval_bytes, today)
    except EvaluationError as error:
        print(f"refused: {error}", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"cannot read input: {error}", file=sys.stderr)
        return 2
    try:
        _write_atomic(args.report_out, (json.dumps(report, indent=2, sort_keys=True) + "\n").encode("utf-8"))
    except OSError as error:
        print(f"cannot write report: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
