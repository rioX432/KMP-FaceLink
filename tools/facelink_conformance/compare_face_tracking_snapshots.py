"""Compare two facelink-face-tracking-snapshot/1 JSONL files row by row, exactly.

Each row is one Kotlin `FaceTrackingData` snapshot (see `rust/crates/facelink-replay/src/snapshot.rs`). The
Kotlin writer and the Rust codec spell the same `f32` differently (`1.4E-45` versus `1e-45`), so numbers are
compared as IEEE-754 single-precision bit patterns after narrowing; there is no tolerance, because the codec
must carry every value unchanged. Narrowing goes through Python's double, which can only differ from a direct
decimal-to-`f32` conversion for tokens within a hair of an `f32` rounding midpoint; neither writer produces such
tokens, since both print a shortest round-trip form. Everything else must match exactly: object key sets, array lengths and order,
strings (integers are decimal strings), booleans and nulls. A number never equals a boolean.

Both files must parse strictly (no duplicate keys, no NaN or infinity), every row must be an object declaring
the snapshot schema, and every number must fit a finite `f32`.

Exit status: 0 identical, 1 mismatch, 2 unreadable or invalid file.
"""

from __future__ import annotations

import argparse
import json
import math
import struct
import sys
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Sequence

if __package__:
    from .replay_contract import ReplayContractError, loads_strict
else:  # Executed as a script by the parity runner.
    from replay_contract import ReplayContractError, loads_strict  # type: ignore[no-redef]

SCHEMA_VERSION = "facelink-face-tracking-snapshot/1"
MAX_REPORTED_MISMATCHES = 20


class SnapshotFormatError(ValueError):
    """A file that is not a valid facelink-face-tracking-snapshot/1 JSONL document."""


@dataclass
class ComparisonReport:
    passed: bool = False
    reference_row_count: int = 0
    candidate_row_count: int = 0
    mismatches: list[str] = field(default_factory=list)


def f32_bits(value: float, path: str) -> int:
    """The single-precision bit pattern `value` narrows to (round to nearest even)."""
    try:
        packed = struct.pack("<f", value)
    except OverflowError as error:
        raise SnapshotFormatError(f"{path}: {value!r} does not fit a 32-bit float") from error
    narrowed = struct.unpack("<f", packed)[0]
    if not math.isfinite(narrowed):
        raise SnapshotFormatError(f"{path}: {value!r} does not fit a finite 32-bit float")
    return struct.unpack("<I", packed)[0]


def _check_numbers(value: Any, path: str) -> None:
    if isinstance(value, bool) or value is None or isinstance(value, str):
        return
    if isinstance(value, (int, float)):
        f32_bits(float(value), path)
    elif isinstance(value, list):
        for index, item in enumerate(value):
            _check_numbers(item, f"{path}[{index}]")
    elif isinstance(value, dict):
        for key, item in value.items():
            _check_numbers(item, f"{path}.{key}")


def load_snapshots(path: Path) -> list[dict[str, Any]]:
    try:
        text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as error:
        raise SnapshotFormatError(f"{path}: cannot read: {error}") from error
    body = text[:-1] if text.endswith("\n") else text
    if not body:
        raise SnapshotFormatError(f"{path}: no rows")
    rows = []
    for number, line in enumerate(body.split("\n"), start=1):
        where = f"{path}:{number}"
        try:
            row = loads_strict(line)
        except ReplayContractError as error:
            raise SnapshotFormatError(f"{where}: {error}") from error
        if not isinstance(row, dict):
            raise SnapshotFormatError(f"{where}: expected an object")
        if row.get("schema_version") != SCHEMA_VERSION:
            raise SnapshotFormatError(f"{where}: schema_version must be {SCHEMA_VERSION!r}")
        _check_numbers(row, where)
        rows.append(row)
    return rows


def _kind(value: Any) -> str:
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "boolean"
    if isinstance(value, (int, float)):
        return "number"
    if isinstance(value, str):
        return "string"
    if isinstance(value, list):
        return "array"
    return "object"


def diff_values(reference: Any, candidate: Any, path: str, out: list[str]) -> None:
    """Appends one line per difference between two parsed rows."""
    kind = _kind(reference)
    if kind != _kind(candidate):
        out.append(f"{path}: {kind} versus {_kind(candidate)}")
    elif kind == "number":
        if f32_bits(float(reference), path) != f32_bits(float(candidate), path):
            out.append(f"{path}: {reference!r} versus {candidate!r}")
    elif kind == "array":
        if len(reference) != len(candidate):
            out.append(f"{path}: length {len(reference)} versus {len(candidate)}")
        else:
            for index, (left, right) in enumerate(zip(reference, candidate)):
                diff_values(left, right, f"{path}[{index}]", out)
    elif kind == "object":
        for key in sorted(set(reference) - set(candidate)):
            out.append(f"{path}.{key}: missing from candidate")
        for key in sorted(set(candidate) - set(reference)):
            out.append(f"{path}.{key}: not in reference")
        for key in reference:
            if key in candidate:
                diff_values(reference[key], candidate[key], f"{path}.{key}", out)
    elif reference != candidate:
        out.append(f"{path}: {reference!r} versus {candidate!r}")


def compare_files(reference: Path, candidate: Path) -> ComparisonReport:
    left, right = load_snapshots(reference), load_snapshots(candidate)
    report = ComparisonReport(reference_row_count=len(left), candidate_row_count=len(right))
    mismatches: list[str] = []
    if len(left) != len(right):
        mismatches.append(f"row count {len(left)} versus {len(right)}")
    for number, (want, got) in enumerate(zip(left, right), start=1):
        diff_values(want, got, f"row {number}", mismatches)
    report.mismatches = mismatches[:MAX_REPORTED_MISMATCHES]
    report.passed = not mismatches
    return report


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("reference", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--report-out", type=Path, help="write the comparison report as JSON")
    args = parser.parse_args(argv)
    try:
        report = compare_files(args.reference, args.candidate)
    except SnapshotFormatError as error:
        print(f"compare_face_tracking_snapshots: {error}", file=sys.stderr)
        return 2
    if args.report_out is not None:
        args.report_out.write_text(json.dumps(asdict(report), indent=2) + "\n", encoding="utf-8")
    if report.passed:
        print(f"MATCH {report.reference_row_count} snapshot rows")
        return 0
    for line in report.mismatches:
        print(f"MISMATCH {line}")
    return 1


if __name__ == "__main__":
    sys.exit(main())
