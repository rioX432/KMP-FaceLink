"""Validate an evaluation protocol, its optional owner freeze record and optional dataset manifests.

Prints the protocol's canonical SHA-256 digest and resolved status. A manifest is checked for
structure, protocol binding, authorization metadata and split rules only; payloads are never opened.
This tool only reads: it cannot create, change or approve a freeze record.

Exit status: 0 valid, 1 invalid, 2 usage or I/O error.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import json
import sys
from pathlib import Path
from typing import Sequence

if not __package__:  # Executed as a file; make the repository root importable.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_evaluation.protocol import (  # noqa: E402
    ProtocolError,
    check_authorization,
    check_splits,
    load_json_bytes,
    resolve_freeze_state,
    validate_manifest,
    validate_protocol,
)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("protocol", type=Path)
    parser.add_argument("--approval", type=Path, help="owner freeze record bound to the protocol digest")
    parser.add_argument("--manifest", type=Path, action="append", default=[], help="dataset manifest (repeatable)")
    parser.add_argument("--evaluation-date", help="YYYY-MM-DD for the retention check (default: today, UTC)")
    args = parser.parse_args(argv)
    try:
        today = (
            _dt.date.fromisoformat(args.evaluation_date) if args.evaluation_date
            else _dt.datetime.now(_dt.timezone.utc).date()
        )
        protocol_bytes = args.protocol.read_bytes()
        approval_bytes = args.approval.read_bytes() if args.approval else None
        manifests = [(path, path.read_bytes()) for path in args.manifest]
    except ValueError:
        print("--evaluation-date: expected YYYY-MM-DD", file=sys.stderr)
        return 2
    except OSError as error:
        print(f"cannot read input: {error}", file=sys.stderr)
        return 2
    try:
        protocol = validate_protocol(load_json_bytes(protocol_bytes, "protocol"))
        approval = None if approval_bytes is None else load_json_bytes(approval_bytes, "approval")
        freeze = resolve_freeze_state(protocol, approval)
        for path, data in manifests:
            manifest = validate_manifest(load_json_bytes(data, f"manifest {path.name}"), protocol)
            check_authorization(protocol, freeze, manifest, today)
            check_splits(protocol, manifest)
    except ProtocolError as error:
        print(f"invalid: {error}", file=sys.stderr)
        return 1
    print(json.dumps({
        "protocol_id": protocol["protocol_id"],
        "protocol_version": protocol["protocol_version"],
        "status": freeze.status,
        "protocol_sha256": freeze.protocol_sha256,
        "approval_sha256": freeze.approval_sha256,
        "manifests_checked": len(manifests),
    }, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
