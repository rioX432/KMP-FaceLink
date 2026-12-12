"""Compare two facelink-observation-output/1 files row by row.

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
    from .replay_contract import CHANNEL_SET, INT64_MAX, UINT64_MAX, ReplayContractError, loads_strict
else:  # Executed as a script by the replay task.
    from replay_contract import CHANNEL_SET, INT64_MAX, UINT64_MAX, ReplayContractError, loads_strict

OUTPUT_SCHEMA = "facelink-observation-output/1"
SUPPORTED_SUBSET = "COEFFICIENT_ESTIMATOR_CALIBRATION_TEMPORAL_V1"
LANDMARK_SUPPORTED_SUBSET = "LANDMARK_APERTURE_CALIBRATION_TEMPORAL_V1"
SUPPORTED_SUBSETS = (SUPPORTED_SUBSET, LANDMARK_SUPPORTED_SUBSET)
ABSOLUTE_TOLERANCE = 2e-6
RELATIVE_TOLERANCE = 1e-5
MAX_REPORTED_RECORDS = 20

STATUSES = ("ACCEPTED", "NO_FACE", "REJECTED_INPUT")
TIMING_STATUSES = ("NOT_MEASURED", "MEASURED", "CLOCK_REGRESSED")
_SHA256 = re.compile(r"^[0-9a-f]{64}$")
_SHA1 = re.compile(r"^[0-9a-f]{40}$")
_DECIMAL = re.compile(r"^(0|[1-9][0-9]*)$")

_HEADER_KEYS = (
    "kind", "schema_version", "fixture_id", "run_id", "implementation", "implementation_source_sha",
    "input_sha256", "supported_subset",
)
_FRAME_KEYS = (
    "kind", "observation_sequence", "input_context", "timestamp_ms", "status", "rejection", "estimator",
    "alternatives", "selected", "selection_provenance", "trial", "published", "processing",
)
_CONTEXT_KEYS = ("source_session_id", "epoch_id", "source_processing_revision", "source_configuration_id")
_ALTERNATIVE_KEYS = (
    "producer_id", "implementation_revision", "semantic_id", "semantic_intent", "proposed_target", "value",
    "readiness", "reason",
)
_SELECTION_KEYS = ("target", "source", "producer_id", "mode", "reason")
_RECEIPT_KEYS = (
    "configuration_id", "mode", "temporal_algorithm_id", "profile_tag", "source_processing_revision",
    "dynamics_reset", "processing_duration_ns", "timing_status",
)
# Timing is measured separately and is not part of deterministic parity.
_TIMING_RECEIPT_KEYS = ("processing_duration_ns", "timing_status")
_NUMERIC_MAPS = ("estimator", "selected", "trial", "published")


class OutputFormatError(ValueError):
    """A result file that is not a valid facelink-observation-output/1 document."""


@dataclass(frozen=True)
class OutputFile:
    header: Mapping[str, Any]
    frames: tuple[Mapping[str, Any], ...]


@dataclass
class ComparisonReport:
    passed: bool = False
    compared_frame_count: int = 0
    reference_frame_count: int = 0
    candidate_frame_count: int = 0
    rejected_frame_count: int = 0
    missing_sequences: list[str] = field(default_factory=list)
    extra_sequences: list[str] = field(default_factory=list)
    duplicate_sequences: list[str] = field(default_factory=list)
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


def within_tolerance(a: float, b: float) -> bool:
    return abs(a - b) <= ABSOLUTE_TOLERANCE + RELATIVE_TOLERANCE * max(abs(a), abs(b))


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


def _text(value: Any, path: str, nullable: bool = False) -> None:
    if value is None and nullable:
        return
    if not isinstance(value, str) or (not nullable and not value):
        raise OutputFormatError(f"{path}: expected a string")


def _coefficient(value: Any, path: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not 0.0 <= float(value) <= 1.0:
        raise OutputFormatError(f"{path}: expected a finite number in [0,1]")
    return float(value)


def _numeric_map(value: Any, path: str, nullable: bool) -> None:
    if value is None and nullable:
        return
    if not isinstance(value, dict):
        raise OutputFormatError(f"{path}: expected an object")
    for name, coefficient in value.items():
        if name not in CHANNEL_SET:
            raise OutputFormatError(f"{path}: unknown channel {name!r}")
        _coefficient(coefficient, f"{path}.{name}")


def _context(value: Any, path: str) -> None:
    obj = _keys(value, path, _CONTEXT_KEYS)
    _text(obj["source_session_id"], f"{path}.source_session_id")
    _decimal(obj["epoch_id"], f"{path}.epoch_id", UINT64_MAX)
    _decimal(obj["source_processing_revision"], f"{path}.source_processing_revision", UINT64_MAX)
    _text(obj["source_configuration_id"], f"{path}.source_configuration_id")


def _alternatives(value: Any, path: str) -> None:
    if not isinstance(value, list):
        raise OutputFormatError(f"{path}: expected an array")
    for index, item in enumerate(value):
        alt = _keys(item, f"{path}[{index}]", _ALTERNATIVE_KEYS)
        if alt["value"] is not None:
            _coefficient(alt["value"], f"{path}[{index}].value")
        if alt["proposed_target"] is not None and alt["proposed_target"] not in CHANNEL_SET:
            raise OutputFormatError(f"{path}[{index}].proposed_target: unknown channel")


def _provenance(value: Any, path: str) -> None:
    if not isinstance(value, list):
        raise OutputFormatError(f"{path}: expected an array")
    for index, item in enumerate(value):
        entry = _keys(item, f"{path}[{index}]", _SELECTION_KEYS)
        if entry["target"] not in CHANNEL_SET:
            raise OutputFormatError(f"{path}[{index}].target: unknown channel")
        if entry["source"] not in ("ESTIMATOR", "ALTERNATIVE", "ABSENT"):
            raise OutputFormatError(f"{path}[{index}].source: invalid")


def _receipt(value: Any, path: str) -> None:
    receipt = _keys(value, path, _RECEIPT_KEYS)
    if receipt["timing_status"] not in TIMING_STATUSES:
        raise OutputFormatError(f"{path}.timing_status: invalid")
    duration = receipt["processing_duration_ns"]
    if duration is not None:
        _decimal(duration, f"{path}.processing_duration_ns", INT64_MAX)
    if (receipt["timing_status"] == "MEASURED") != (duration is not None):
        raise OutputFormatError(f"{path}: processing_duration_ns must be set exactly when MEASURED")
    if not isinstance(receipt["dynamics_reset"], bool):
        raise OutputFormatError(f"{path}.dynamics_reset: expected a boolean")


def _frame_semantics(frame: Mapping[str, Any], path: str) -> None:
    status = frame["status"]
    nullable_planes = ("alternatives", "selected", "selection_provenance", "trial", "published")
    if status == "ACCEPTED":
        if frame["rejection"] is not None or any(frame[key] is None for key in nullable_planes):
            raise OutputFormatError(f"{path}: ACCEPTED needs every plane and no rejection")
    elif status == "NO_FACE":
        if frame["rejection"] is not None or frame["estimator"] or frame["trial"] != {} or frame["published"] != {}:
            raise OutputFormatError(f"{path}: NO_FACE needs empty estimator/trial/published and no rejection")
        if any(frame[key] is not None for key in ("alternatives", "selected", "selection_provenance")):
            raise OutputFormatError(f"{path}: NO_FACE carries null alternatives/selected/selection_provenance")
    else:
        if frame["rejection"] is None or any(frame[key] is not None for key in nullable_planes):
            raise OutputFormatError(f"{path}: REJECTED_INPUT needs a rejection and null planes")


def _validate_header(value: Any) -> Mapping[str, Any]:
    header = _keys(value, "header", _HEADER_KEYS)
    if header["kind"] != "header" or header["schema_version"] != OUTPUT_SCHEMA:
        raise OutputFormatError("header: wrong kind or schema_version")
    _text(header["fixture_id"], "header.fixture_id")
    _text(header["run_id"], "header.run_id")
    if header["implementation"] not in ("kotlin", "rust"):
        raise OutputFormatError("header.implementation: invalid")
    if not isinstance(header["implementation_source_sha"], str) or not _SHA1.match(header["implementation_source_sha"]):
        raise OutputFormatError("header.implementation_source_sha: expected 40 lowercase hex digits")
    if not isinstance(header["input_sha256"], str) or not _SHA256.match(header["input_sha256"]):
        raise OutputFormatError("header.input_sha256: expected 64 lowercase hex digits")
    if header["supported_subset"] not in SUPPORTED_SUBSETS:
        raise OutputFormatError("header.supported_subset: unsupported subset")
    return header


def _validate_frame(value: Any) -> Mapping[str, Any]:
    frame = _keys(value, "frame", _FRAME_KEYS)
    if frame["kind"] != "frame":
        raise OutputFormatError("frame.kind: expected frame")
    _decimal(frame["observation_sequence"], "frame.observation_sequence", UINT64_MAX)
    _decimal(frame["timestamp_ms"], "frame.timestamp_ms", INT64_MAX)
    _context(frame["input_context"], "frame.input_context")
    if frame["status"] not in STATUSES:
        raise OutputFormatError("frame.status: invalid")
    _text(frame["rejection"], "frame.rejection", nullable=True)
    _numeric_map(frame["estimator"], "frame.estimator", nullable=False)
    for name in ("selected", "trial", "published"):
        _numeric_map(frame[name], f"frame.{name}", nullable=True)
    if frame["alternatives"] is not None:
        _alternatives(frame["alternatives"], "frame.alternatives")
    if frame["selection_provenance"] is not None:
        _provenance(frame["selection_provenance"], "frame.selection_provenance")
    _receipt(frame["processing"], "frame.processing")
    _frame_semantics(frame, "frame")
    return frame


def load_output(path: Path) -> OutputFile:
    """Strictly load one result file. Duplicate sequences are kept so the comparison can report them."""
    try:
        data = path.read_bytes().decode("utf-8")
    except (OSError, UnicodeDecodeError) as error:
        raise OutputFormatError(f"{path}: cannot read: {error}") from error
    lines = data.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    header: Mapping[str, Any] | None = None
    frames: list[Mapping[str, Any]] = []
    for number, line in enumerate(lines, start=1):
        try:
            record = loads_strict(line)
            if header is None:
                header = _validate_header(record)
            else:
                frames.append(_validate_frame(record))
        except (ReplayContractError, OutputFormatError) as error:
            raise OutputFormatError(f"{path}: line {number}: {error}") from error
    if header is None or not frames:
        raise OutputFormatError(f"{path}: needs a header and at least one frame")
    return OutputFile(header, tuple(frames))


def _index(frames: Sequence[Mapping[str, Any]]) -> tuple[dict[str, Mapping[str, Any]], list[str]]:
    by_sequence: dict[str, Mapping[str, Any]] = {}
    duplicates: list[str] = []
    for frame in frames:
        key = frame["observation_sequence"]
        if key in by_sequence:
            duplicates.append(key)
        else:
            by_sequence[key] = frame
    return by_sequence, duplicates


def _compare_maps(name: str, a: Any, b: Any, problems: list[str], report: ComparisonReport) -> None:
    if a is None or b is None:
        if a is not b:
            problems.append(f"{name}: presence differs")
        return
    if set(a) != set(b):
        only = sorted(set(a) ^ set(b))
        problems.append(f"{name}: key set differs at {only[0]}")
        return
    for key in a:
        gap = abs(float(a[key]) - float(b[key]))
        report.max_abs_coefficient_difference = max(report.max_abs_coefficient_difference, gap)
        if not within_tolerance(float(a[key]), float(b[key])):
            problems.append(f"{name}.{key}: {a[key]} != {b[key]}")


def _compare_alternatives(a: Any, b: Any, problems: list[str], report: ComparisonReport) -> None:
    if a is None or b is None:
        if a is not b:
            problems.append("alternatives: presence differs")
        return
    if len(a) != len(b):
        problems.append("alternatives: count differs")
        return
    for index, (left, right) in enumerate(zip(a, b)):
        if {k: v for k, v in left.items() if k != "value"} != {k: v for k, v in right.items() if k != "value"}:
            problems.append(f"alternatives[{index}]: metadata differs")
        elif (left["value"] is None) != (right["value"] is None):
            problems.append(f"alternatives[{index}].value: presence differs")
        elif left["value"] is not None:
            report.max_abs_coefficient_difference = max(
                report.max_abs_coefficient_difference, abs(float(left["value"]) - float(right["value"]))
            )
            if not within_tolerance(float(left["value"]), float(right["value"])):
                problems.append(f"alternatives[{index}].value: {left['value']} != {right['value']}")


def _compare_frame(reference: Mapping[str, Any], candidate: Mapping[str, Any], report: ComparisonReport) -> list[str]:
    problems: list[str] = []
    for key in ("input_context", "timestamp_ms", "status", "rejection", "selection_provenance"):
        if reference[key] != candidate[key]:
            problems.append(f"{key} differs")
    for key in _RECEIPT_KEYS:
        if key not in _TIMING_RECEIPT_KEYS and reference["processing"][key] != candidate["processing"][key]:
            problems.append(f"processing.{key} differs")
    for name in _NUMERIC_MAPS:
        _compare_maps(name, reference[name], candidate[name], problems, report)
    _compare_alternatives(reference["alternatives"], candidate["alternatives"], problems, report)
    return problems


def compare_outputs(reference_path: Path, candidate_path: Path) -> ComparisonReport:
    reference = load_output(reference_path)
    candidate = load_output(candidate_path)
    report = ComparisonReport(
        reference_frame_count=len(reference.frames),
        candidate_frame_count=len(candidate.frames),
        reference_implementation=reference.header["implementation"],
        reference_source_sha=reference.header["implementation_source_sha"],
        candidate_implementation=candidate.header["implementation"],
        candidate_source_sha=candidate.header["implementation_source_sha"],
    )
    for key in ("fixture_id", "run_id", "input_sha256", "supported_subset"):
        if reference.header[key] != candidate.header[key]:
            report.header_mismatches.append(key)
    ref_rows, ref_duplicates = _index(reference.frames)
    cand_rows, cand_duplicates = _index(candidate.frames)
    report.duplicate_sequences = sorted(set(ref_duplicates) | set(cand_duplicates), key=int)
    report.missing_sequences = sorted(ref_rows.keys() - cand_rows.keys(), key=int)
    report.extra_sequences = sorted(cand_rows.keys() - ref_rows.keys(), key=int)
    for sequence in sorted(ref_rows.keys() & cand_rows.keys(), key=int):
        report.compared_frame_count += 1
        if ref_rows[sequence]["status"] == "REJECTED_INPUT":
            report.rejected_frame_count += 1
        problems = _compare_frame(ref_rows[sequence], cand_rows[sequence], report)
        if problems:
            report.mismatched_record_count += 1
            if len(report.mismatched_records) < MAX_REPORTED_RECORDS:
                report.mismatched_records.append({"observation_sequence": sequence, "first_problem": problems[0]})
    report.passed = not (
        report.header_mismatches
        or report.missing_sequences
        or report.extra_sequences
        or report.duplicate_sequences
        or report.mismatched_record_count
    )
    return report


def _bounded(report: ComparisonReport) -> dict[str, Any]:
    data = asdict(report)
    for key in ("missing_sequences", "extra_sequences", "duplicate_sequences"):
        data[f"{key}_total"] = len(data[key])
        data[key] = data[key][:MAX_REPORTED_RECORDS]
    return data


def _write_report(path: Path, report: ComparisonReport) -> None:
    payload = (json.dumps(_bounded(report), indent=2, sort_keys=True) + "\n").encode("utf-8")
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
    if args.report_out is not None:
        _write_report(args.report_out, report)
    summary = _bounded(report)
    print(json.dumps({k: summary[k] for k in sorted(summary) if k != "mismatched_records"}, sort_keys=True))
    for record in report.mismatched_records:
        print(f"mismatch #{record['observation_sequence']}: {record['first_problem']}", file=sys.stderr)
    return 0 if report.passed else 1


if __name__ == "__main__":
    sys.exit(main())
