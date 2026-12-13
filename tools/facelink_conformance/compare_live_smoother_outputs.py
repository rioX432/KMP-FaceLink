"""Compare two facelink-live-smoother-output/1 files record by record.

Uses the core-output tolerance (abs 2e-6, rel 1e-5), never widened. Header identity (fixture, run, input hash,
smoother id) must match exactly; only the implementation name and its source SHA may differ. Every record must
appear in both files with the same kind, sequence and timestamp, the same smoothed channel set, and values within
tolerance.

Exit status: 0 identical within tolerance, 1 mismatch, 2 unreadable or schema-invalid file.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import tempfile
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Mapping, Sequence

if __package__:
    from .compare_core_outputs import ABSOLUTE_TOLERANCE, MAX_REPORTED_RECORDS, RELATIVE_TOLERANCE, within_tolerance
    from .live_smoother_contract import OUTPUT_SCHEMA, SMOOTHER_IDS
    from .replay_contract import CHANNEL_SET, INT64_MAX, UINT64_MAX, ReplayContractError, loads_strict
else:  # Executed as a script by the parity runner.
    from compare_core_outputs import ABSOLUTE_TOLERANCE, MAX_REPORTED_RECORDS, RELATIVE_TOLERANCE, within_tolerance
    from live_smoother_contract import OUTPUT_SCHEMA, SMOOTHER_IDS
    from replay_contract import CHANNEL_SET, INT64_MAX, UINT64_MAX, ReplayContractError, loads_strict

_SHA256 = re.compile(r"^[0-9a-f]{64}$")
_SHA1 = re.compile(r"^[0-9a-f]{40}$")
_DECIMAL = re.compile(r"^(0|[1-9][0-9]*)$")
_HEADER_KEYS = (
    "kind", "schema_version", "fixture_id", "run_id", "implementation", "implementation_source_sha",
    "input_sha256", "smoother_id",
)
_IDENTITY_KEYS = ("fixture_id", "run_id", "input_sha256", "smoother_id")
_FRAME_KEYS = ("kind", "sequence", "timestamp_ms", "smoothed")
_RESET_KEYS = ("kind", "sequence")


class OutputFormatError(ValueError):
    """A result file that is not a valid facelink-live-smoother-output/1 document."""


@dataclass(frozen=True)
class OutputFile:
    header: Mapping[str, Any]
    records: tuple[Mapping[str, Any], ...]


@dataclass
class ComparisonReport:
    passed: bool = False
    compared_record_count: int = 0
    reference_record_count: int = 0
    candidate_record_count: int = 0
    header_mismatches: list[str] = field(default_factory=list)
    mismatched_records: list[dict[str, str]] = field(default_factory=list)
    mismatched_record_count: int = 0
    max_abs_coefficient_difference: float = 0.0
    absolute_tolerance: float = ABSOLUTE_TOLERANCE
    relative_tolerance: float = RELATIVE_TOLERANCE
    reference_implementation: str = ""
    reference_source_sha: str = ""
    candidate_implementation: str = ""
    candidate_source_sha: str = ""


def _keys(value: Any, path: str, required: Sequence[str]) -> Mapping[str, Any]:
    if not isinstance(value, dict):
        raise OutputFormatError(f"{path}: expected an object")
    if set(value) != set(required):
        problem = sorted(set(required) ^ set(value))[0]
        raise OutputFormatError(f"{path}: key set mismatch at {problem!r}")
    return value


def _decimal(value: Any, path: str, maximum: int) -> int:
    if not isinstance(value, str) or len(value) > 20 or not _DECIMAL.match(value) or int(value) > maximum:
        raise OutputFormatError(f"{path}: not a canonical bounded decimal string")
    return int(value)


def _validate_header(value: Any) -> Mapping[str, Any]:
    header = _keys(value, "header", _HEADER_KEYS)
    if header["kind"] != "header" or header["schema_version"] != OUTPUT_SCHEMA:
        raise OutputFormatError("header: wrong kind or schema_version")
    for key in ("fixture_id", "run_id"):
        if not isinstance(header[key], str) or not header[key]:
            raise OutputFormatError(f"header.{key}: expected a non-empty string")
    if header["implementation"] not in ("kotlin", "rust"):
        raise OutputFormatError("header.implementation: invalid")
    if not isinstance(header["implementation_source_sha"], str) or not _SHA1.match(header["implementation_source_sha"]):
        raise OutputFormatError("header.implementation_source_sha: expected 40 lowercase hex digits")
    if not isinstance(header["input_sha256"], str) or not _SHA256.match(header["input_sha256"]):
        raise OutputFormatError("header.input_sha256: expected 64 lowercase hex digits")
    if header["smoother_id"] not in SMOOTHER_IDS.values():
        raise OutputFormatError("header.smoother_id: unknown smoother")
    return header


def _validate_record(value: Any, expected_sequence: int) -> Mapping[str, Any]:
    kind = value.get("kind") if isinstance(value, dict) else None
    if kind not in ("frame", "reset"):
        raise OutputFormatError("record.kind: expected frame or reset")
    record = _keys(value, kind, _FRAME_KEYS if kind == "frame" else _RESET_KEYS)
    if _decimal(record["sequence"], f"{kind}.sequence", UINT64_MAX) != expected_sequence:
        raise OutputFormatError(f"{kind}.sequence: expected {expected_sequence}")
    if kind == "frame":
        _decimal(record["timestamp_ms"], "frame.timestamp_ms", INT64_MAX)
        smoothed = record["smoothed"]
        if not isinstance(smoothed, dict):
            raise OutputFormatError("frame.smoothed: expected an object")
        for name, coefficient in smoothed.items():
            if name not in CHANNEL_SET:
                raise OutputFormatError(f"frame.smoothed: unknown channel {name!r}")
            if isinstance(coefficient, bool) or not isinstance(coefficient, (int, float)):
                raise OutputFormatError(f"frame.smoothed.{name}: expected a number")
            # Unclamped outputs (EMA, One Euro without prediction, category-aware) are convex blends of [0, 1]
            # inputs; f32 rounding may land a hair outside, so only that margin is allowed.
            if not -ABSOLUTE_TOLERANCE <= float(coefficient) <= 1.0 + ABSOLUTE_TOLERANCE:
                raise OutputFormatError(f"frame.smoothed.{name}: outside [0,1]")
    return record


def load_output(path: Path) -> OutputFile:
    try:
        data = path.read_bytes().decode("utf-8")
    except (OSError, UnicodeDecodeError) as error:
        raise OutputFormatError(f"{path}: cannot read: {error}") from error
    lines = data.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    header: Mapping[str, Any] | None = None
    records: list[Mapping[str, Any]] = []
    for number, line in enumerate(lines, start=1):
        try:
            row = loads_strict(line)
            if header is None:
                header = _validate_header(row)
            else:
                records.append(_validate_record(row, len(records) + 1))
        except (ReplayContractError, OutputFormatError) as error:
            raise OutputFormatError(f"{path}: line {number}: {error}") from error
    if header is None or not any(record["kind"] == "frame" for record in records):
        raise OutputFormatError(f"{path}: needs a header and at least one frame")
    return OutputFile(header, tuple(records))


def _compare_record(reference: Mapping[str, Any], candidate: Mapping[str, Any], report: ComparisonReport) -> list[str]:
    if reference["kind"] != candidate["kind"]:
        return ["kind differs"]
    if reference["kind"] == "reset":
        return []
    problems: list[str] = []
    if reference["timestamp_ms"] != candidate["timestamp_ms"]:
        problems.append("timestamp_ms differs")
    a, b = reference["smoothed"], candidate["smoothed"]
    if set(a) != set(b):
        problems.append(f"smoothed: key set differs at {sorted(set(a) ^ set(b))[0]}")
        return problems
    for key in sorted(a):
        left, right = float(a[key]), float(b[key])
        report.max_abs_coefficient_difference = max(report.max_abs_coefficient_difference, abs(left - right))
        if not within_tolerance(left, right):
            problems.append(f"smoothed.{key}: {a[key]} != {b[key]}")
    return problems


def compare_outputs(reference_path: Path, candidate_path: Path) -> ComparisonReport:
    reference = load_output(reference_path)
    candidate = load_output(candidate_path)
    report = ComparisonReport(
        reference_record_count=len(reference.records),
        candidate_record_count=len(candidate.records),
        reference_implementation=reference.header["implementation"],
        reference_source_sha=reference.header["implementation_source_sha"],
        candidate_implementation=candidate.header["implementation"],
        candidate_source_sha=candidate.header["implementation_source_sha"],
    )
    report.header_mismatches = [key for key in _IDENTITY_KEYS if reference.header[key] != candidate.header[key]]
    for left, right in zip(reference.records, candidate.records):
        report.compared_record_count += 1
        problems = _compare_record(left, right, report)
        if problems:
            report.mismatched_record_count += 1
            if len(report.mismatched_records) < MAX_REPORTED_RECORDS:
                report.mismatched_records.append({"sequence": left["sequence"], "first_problem": problems[0]})
    report.passed = not (
        report.header_mismatches
        or report.mismatched_record_count
        or len(reference.records) != len(candidate.records)
    )
    return report


def _write_report(path: Path, report: ComparisonReport) -> None:
    payload = (json.dumps(asdict(report), indent=2, sort_keys=True) + "\n").encode("utf-8")
    descriptor, temporary = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with os.fdopen(descriptor, "wb") as handle:
            handle.write(payload)
        os.replace(temporary, path)
    except BaseException:
        os.unlink(temporary)
        raise


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--report-out", type=Path)
    args = parser.parse_args(argv)
    try:
        report = compare_outputs(args.reference, args.candidate)
    except OutputFormatError as error:
        print(f"invalid result file: {error}", file=sys.stderr)
        return 2
    summary = asdict(report)
    if args.report_out is not None:
        _write_report(args.report_out, report)
    print(json.dumps({k: summary[k] for k in sorted(summary) if k != "mismatched_records"}, sort_keys=True))
    for record in report.mismatched_records:
        print(f"mismatch #{record['sequence']}: {record['first_problem']}", file=sys.stderr)
    return 0 if report.passed else 1


if __name__ == "__main__":
    sys.exit(main())
