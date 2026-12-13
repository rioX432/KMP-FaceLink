"""Validate a replay input and write a canonical snapshot plus a hash receipt.

A header declaring facelink-live-smoother-replay/1 is validated by live_smoother_contract; every other input by
replay_contract (facelink-observation-replay/1).

Exit status: 0 valid, 1 invalid input, 2 usage or I/O error. Nothing is written for invalid input.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import tempfile
from pathlib import Path
from typing import Sequence

if __package__:
    from .live_smoother_contract import declares_live_smoother, parse_live_smoother_bytes
    from .replay_contract import ReplayContractError, ReplayInput, parse_replay_bytes
else:  # Executed as a script by the replay task.
    from live_smoother_contract import declares_live_smoother, parse_live_smoother_bytes
    from replay_contract import ReplayContractError, ReplayInput, parse_replay_bytes

RECEIPT_SCHEMA = "facelink-replay-input-receipt/1"


def parse_input_bytes(data: bytes) -> ReplayInput:
    """Validate either supported replay input, chosen by the schema the first line declares."""
    if declares_live_smoother(data):
        return parse_live_smoother_bytes(data)
    return parse_replay_bytes(data)


def canonical_bytes(replay: ReplayInput) -> bytes:
    """Compact, key-sorted JSONL with the original row order preserved."""
    rows = [replay.header, *replay.frames]
    return b"".join(
        json.dumps(row, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False).encode("utf-8")
        + b"\n"
        for row in rows
    )


def _write_atomic(path: Path, data: bytes) -> None:
    descriptor, temporary = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with os.fdopen(descriptor, "wb") as handle:
            handle.write(data)
        os.chmod(temporary, 0o444)
        os.replace(temporary, path)
    except BaseException:
        os.unlink(temporary)
        raise


def build_receipt(original: bytes, canonical: bytes, replay: ReplayInput, canonical_path: Path) -> dict[str, object]:
    return {
        "schema_version": RECEIPT_SCHEMA,
        "fixture_id": replay.header["fixture_id"],
        "run_id": replay.header["run_id"],
        "original_input_sha256": hashlib.sha256(original).hexdigest(),
        "canonical_input_sha256": hashlib.sha256(canonical).hexdigest(),
        "canonical_input_path": str(canonical_path),
        "frame_count": len(replay.frames),
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("--canonical-out", type=Path, required=True)
    parser.add_argument("--receipt-out", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        original = args.input.read_bytes()
    except OSError as error:
        print(f"cannot read {args.input}: {error}", file=sys.stderr)
        return 2
    try:
        replay = parse_input_bytes(original)
    except ReplayContractError as error:
        print(f"invalid replay input {args.input}: {error}", file=sys.stderr)
        return 1
    canonical = canonical_bytes(replay)
    receipt = build_receipt(original, canonical, replay, args.canonical_out.resolve())
    try:
        _write_atomic(args.canonical_out, canonical)
        _write_atomic(args.receipt_out, (json.dumps(receipt, indent=2, sort_keys=True) + "\n").encode("utf-8"))
    except OSError as error:
        print(f"cannot write snapshot: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
