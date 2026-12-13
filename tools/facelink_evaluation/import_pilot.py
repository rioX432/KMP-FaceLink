"""Local import of an authorized pilot export into a dataset /2 manifest and continuous payloads.

The human pilot of #1037 has NOT been run. This importer is the runnable local path for when an owner
authorizes one: it converts plain CSV exports (estimator outputs plus independent labels) into the
strict formats `evaluate_continuous` scores, validates them with the same production validators,
and writes them next to each other on local storage. It never downloads, uploads or opens a
network connection, and it refuses to write authorized private data inside this Git working tree.

Input folder:

* `import.json`: `{"data_class", "dataset_id", "authorization": {...}, "systems": {"candidate": {...},
  "baseline": {...}}, "clock_id"}` (authorization and identity blocks exactly as in dataset /2);
* `sessions.csv`: `session_key,participant_key,device_key,partition,sensor_modality` plus one column
  per protocol condition key;
* `takes.csv`: `take_key,session_key,task_id,role,samples_file`;
* each samples file: `timestamp_ms,signal,stream,value,state,extra`, where `stream` is `reference`,
  `candidate` or `baseline`; `extra` is the reference uncertainty or the estimate's source frame
  timestamp; empty cells are null. The protocol's unit, truth source and annotator count are written
  for each signal, so a label export in another unit must be converted and recorded upstream (the
  conversion is preprocessing and must be hash-bound in the identity), never here.

Usage:
    python3 -m tools.facelink_evaluation.import_pilot --protocol P --input DIR --output DIR --annotators N
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
from pathlib import Path
from typing import Any, Mapping, Sequence

from tools.facelink_evaluation.continuous_dataset import (
    CONTINUOUS_TAKE_SCHEMA,
    DATASET_SCHEMA_V2,
    SYSTEMS,
    DatasetError,
    parse_continuous_take,
    validate_manifest_v2,
)
from tools.facelink_evaluation.protocol import (
    SYNTHETIC_TRUTH,
    ProtocolError,
    canonical_sha256,
    load_json_bytes,
    validate_protocol,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
SAMPLE_COLUMNS = ("timestamp_ms", "signal", "stream", "value", "state", "extra")
SESSION_COLUMNS = ("session_key", "participant_key", "device_key", "partition", "sensor_modality")
TAKE_COLUMNS = ("take_key", "session_key", "task_id", "role", "samples_file")
STREAMS = ("reference",) + SYSTEMS


class PilotImportError(ValueError):
    """An export that cannot be imported."""


def _rows(path: Path, columns: Sequence[str]) -> list[dict[str, str]]:
    with path.open(newline="", encoding="utf-8") as handle:
        reader = csv.DictReader(handle)
        if reader.fieldnames is None or tuple(reader.fieldnames[:len(columns)]) != tuple(columns):
            raise PilotImportError(f"{path.name}: expected leading columns {list(columns)}")
        return list(reader)


def _number(text: str, cast, where: str):
    if text == "":
        return None
    try:
        return cast(text)
    except ValueError as error:
        raise PilotImportError(f"{where}: {text!r} is not a number") from error


def _payload(rows: Sequence[Mapping[str, str]], signals: Sequence[Mapping[str, Any]], synthetic: bool,
             clock: str, annotators: int, where: str) -> dict[str, Any]:
    traces = {signal["id"]: {stream: [] for stream in STREAMS} for signal in signals}
    for index, row in enumerate(rows):
        here = f"{where}:{index + 2}"
        if row["signal"] not in traces or row["stream"] not in STREAMS:
            raise PilotImportError(f"{here}: unknown signal or stream for this task")
        extra_cast = float if row["stream"] == "reference" else int
        traces[row["signal"]][row["stream"]].append([
            _number(row["timestamp_ms"], int, here), _number(row["value"], float, here), row["state"],
            _number(row["extra"], extra_cast, here),
        ])
    payload_signals = {}
    for signal in signals:
        trace = traces[signal["id"]]
        payload_signals[signal["id"]] = {
            "reference": {"unit": signal["unit"], "truth_source": SYNTHETIC_TRUTH if synthetic
                          else signal["truth_source"], "annotators": 0 if synthetic else annotators,
                          "samples": sorted(trace["reference"], key=lambda item: item[0])},
            "systems": {system: {"unit": signal["unit"], "samples": sorted(trace[system], key=lambda item: item[0])}
                        for system in SYSTEMS},
        }
    return {"schema_version": CONTINUOUS_TAKE_SCHEMA, "synthetic": synthetic, "reference_clock_id": clock,
            "estimate_clock_id": clock, "signals": payload_signals}


def build_import(protocol: Mapping[str, Any], folder: Path, annotators: int) -> dict[str, bytes]:
    """Return {relative path: bytes} for the manifest and payloads, after strict validation."""
    config = load_json_bytes((folder / "import.json").read_bytes(), "import.json")
    if not isinstance(config, dict) or set(config) != {"data_class", "dataset_id", "authorization", "systems",
                                                        "clock_id"}:
        raise PilotImportError("import.json: expected data_class, dataset_id, authorization, systems, clock_id")
    synthetic = config["data_class"] == "synthetic"
    condition_keys = protocol["strata"]["condition_keys"]
    sessions = [
        {**{key: row[key] for key in SESSION_COLUMNS}, "conditions": {key: row[key] for key in condition_keys}}
        for row in _rows(folder / "sessions.csv", SESSION_COLUMNS)
    ]
    files: dict[str, bytes] = {}
    takes, labels = [], []
    for row in _rows(folder / "takes.csv", TAKE_COLUMNS):
        signals = [signal for signal in protocol["signals"] if row["task_id"] in signal["tasks"]]
        source = Path(row["samples_file"])
        if source.is_absolute() or ".." in source.parts:
            raise PilotImportError(f"takes.csv: samples_file {row['samples_file']!r} must be relative to the input")
        payload = _payload(_rows(folder / source, SAMPLE_COLUMNS), signals, synthetic, config["clock_id"],
                           annotators, source.name)
        data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        try:
            parse_continuous_take(data, signals, synthetic)
        except DatasetError as error:
            raise PilotImportError(f"{source.name}: {error}") from error
        name = f"payloads/{row['take_key']}.json"
        files[name] = data
        labels.append([payload["signals"][signal["id"]]["reference"] for signal in signals])
        takes.append({"take_key": row["take_key"], "session_key": row["session_key"], "task_id": row["task_id"],
                      "role": row["role"], "payload": name, "payload_sha256": hashlib.sha256(data).hexdigest()})
    manifest = {
        "schema_version": DATASET_SCHEMA_V2, "dataset_id": config["dataset_id"], "data_class": config["data_class"],
        "purpose": "independent_quality_evaluation", "protocol_sha256": canonical_sha256(protocol),
        "label_set_sha256": canonical_sha256(labels), "authorization": config["authorization"],
        "systems": config["systems"], "sessions": sessions, "takes": takes,
    }
    validate_manifest_v2(manifest, protocol)
    files["manifest.json"] = (json.dumps(manifest, indent=2) + "\n").encode("utf-8")
    return files


def _inside_repository(path: Path) -> bool:
    try:
        path.resolve().relative_to(REPO_ROOT)
    except ValueError:
        return False
    return True


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--protocol", type=Path, required=True)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--annotators", type=int, required=True, help="Independent annotators behind the labels")
    args = parser.parse_args(argv)
    try:
        protocol = validate_protocol(load_json_bytes(args.protocol.read_bytes(), "protocol"))
        if "signals" not in protocol:
            raise PilotImportError("protocol: a facelink-evaluation-protocol/2 protocol is required")
        files = build_import(protocol, args.input, args.annotators)
        manifest = json.loads(files["manifest.json"])
        if manifest["data_class"] != "synthetic" and _inside_repository(args.output):
            raise PilotImportError("--output: authorized private data is never written inside the Git working tree")
        if args.output.exists() and any(args.output.iterdir()):
            raise PilotImportError("--output: must be a new or empty folder")
    except (PilotImportError, ProtocolError, DatasetError) as error:
        print(f"refused: {error}", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"cannot read input: {error}", file=sys.stderr)
        return 2
    for relative, data in files.items():
        target = args.output / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    print(args.output / "manifest.json")
    return 0


if __name__ == "__main__":
    sys.exit(main())
