"""External-adapter reference fixture for the same-input replay harness: the observation lane (#1034).

`build-input` turns one stage of a decoded-RGB arm stream into an existing `facelink-observation-replay/1`
input with a named processing preset, so another real implementation (the Rust `facelink-replay` binary or
the Kotlin `experimentalReplay` task) can consume exactly those observations.

`convert` consumes that implementation's actual `facelink-observation-output/1` stream and re-expresses it as
a `facelink-arm-stream/1` arm. It never computes values itself: `raw` is the processor's `estimator` echo and
`output` its `published` plane. The input is recomputed from the named source arm and must match byte for
byte, so an arm cannot silently be fed corrected observations (double correction) or another clip.

Exit status: 0 written, 1 refused input, 2 usage or I/O error.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path
from typing import Any, Mapping, Sequence

if not __package__:  # Executed as a file; make the repository root importable.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_conformance.compare_core_outputs import OutputFormatError, load_output  # noqa: E402
from tools.facelink_conformance.replay_contract import (  # noqa: E402
    INPUT_KIND,
    SCHEMA_VERSION as OBSERVATION_SCHEMA,
    ReplayContractError,
    parse_replay_bytes,
)
from tools.facelink_conformance.same_input_contract import (  # noqa: E402
    ARM_SCHEMA,
    SameInputContractError,
    admitted_frames,
    load_manifest_bytes,
    parse_arm_stream_bytes,
    validate_arm_header,
    validate_arm_record,
)

STAGES = ("raw", "output")
SOURCE_PROCESSING_REVISION = "0"
# Defaults of the production SmoothingConfig.OneEuro and ExperimentalTemporalConfig.resetGapMs.
ONE_EURO_DEFAULTS = {"min_cutoff_hz": 1.0, "beta": 0.007, "d_cutoff_hz": 1.0, "prediction_ms": 0.0}
DEFAULT_RESET_GAP_MS = "250"
CATEGORIES = ("mouth", "eye", "brow", "cheek", "jaw", "other")
STATUS_BY_OUTPUT = {"ACCEPTED": "TRACKED", "NO_FACE": "UNTRACKED", "REJECTED_INPUT": "ERROR"}
IMPLEMENTATION_NAMES = {"kotlin": "kotlin-experimental-face-processor", "rust": "rust-facelink-replay"}


class AdapterError(ValueError):
    """Input the adapter refuses to translate."""


def _temporal(algorithm: str) -> dict[str, Any]:
    return {
        "algorithm": algorithm,
        "one_euro": dict(ONE_EURO_DEFAULTS),
        "categories": {name: dict(ONE_EURO_DEFAULTS) for name in CATEGORIES},
        "reset_gap_ms": DEFAULT_RESET_GAP_MS,
    }


PRESETS: Mapping[str, Mapping[str, Any]] = {
    "baseline": {"mode": "BASELINE", "temporal": _temporal("NONE")},
    "legacy-one-euro": {"mode": "SELECTED", "temporal": _temporal("LEGACY_ONE_EURO")},
}


def canonical_sha256(value: Any) -> str:
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest()


def _frame_lines(source: Any, stage: str) -> list[str]:
    configuration = source.header["implementation"]["configuration_id"]
    lines = []
    for sequence, record in enumerate(source.records, start=1):
        values = record[stage]
        lines.append(json.dumps({
            "kind": "frame",
            "observation_sequence": str(sequence),
            "context": {
                "source_session_id": record["session_id"],
                "epoch_id": record["epoch_id"],
                "source_processing_revision": SOURCE_PROCESSING_REVISION,
                "source_configuration_id": configuration,
            },
            "timestamp_ms": record["source_timestamp_ms"],
            "is_tracking": record["status"] == "TRACKED",
            "blend_shapes": {} if values is None else dict(sorted(values.items())),
        }, separators=(",", ":")))
    return lines


def build_input(manifest: Mapping[str, Any], source_bytes: bytes, stage: str, preset: str) -> bytes:
    """A facelink-observation-replay/1 input carrying one stage of a decoded-RGB arm."""
    if not manifest["synthetic"]:
        raise AdapterError("facelink-observation-replay/1 only admits synthetic observations")
    source = parse_arm_stream_bytes(source_bytes)
    if source.header["lane"] != "DECODED_RGB" or source.header["lane_status"] != "AVAILABLE":
        raise AdapterError("the source arm must be an AVAILABLE decoded-RGB arm")
    header = {
        "kind": "header",
        "schema_version": OBSERVATION_SCHEMA,
        "fixture_id": manifest["fixture_id"],
        "run_id": f"{source.header['arm_id']}:{stage}",
        "synthetic": True,
        "input_kind": INPUT_KIND,
        "source_clock_id": manifest["source_clock_id"],
        "processing": {
            "configuration_id": f"same-input-{preset}",
            "mode": PRESETS[preset]["mode"],
            "temporal": PRESETS[preset]["temporal"],
            "selection_routes": {},
            "calibration": None,
        },
    }
    data = ("\n".join([json.dumps(header, separators=(",", ":"))] + _frame_lines(source, stage)) + "\n").encode()
    try:
        parse_replay_bytes(data)
    except ReplayContractError as error:
        raise AdapterError(f"built observation input is invalid: {error}") from error
    return data


def _corrections(processing: Mapping[str, Any]) -> list[dict[str, str]]:
    if processing["mode"] != "SELECTED":
        return []  # BASELINE and SHADOW publish the estimator unchanged.
    found = []
    if processing["temporal"]["algorithm"] != "NONE":
        found.append({"id": f"observation-processor:{processing['temporal']['algorithm']}", "kind": "TEMPORAL"})
    if processing["calibration"] is not None:
        found.append({"id": "observation-processor:calibration", "kind": "CALIBRATION"})
    if processing["selection_routes"]:
        found.append({"id": "observation-processor:selection", "kind": "SELECTION"})
    return found


def convert(
    manifest_bytes: bytes, source_bytes: bytes, stage: str, input_bytes: bytes, output_path: Path, arm_id: str,
) -> bytes:
    """Re-express a real processor's observation output as a facelink-arm-stream/1 arm."""
    manifest = load_manifest_bytes(manifest_bytes)
    source = parse_arm_stream_bytes(source_bytes)
    replay = parse_replay_bytes(input_bytes)
    lines = input_bytes.decode("utf-8").rstrip("\n").split("\n")
    if lines[1:] != _frame_lines(source, stage):
        raise AdapterError(f"observation input was not derived from the {stage!r} stage of the named source arm")
    try:
        output = load_output(output_path)
    except OutputFormatError as error:
        raise AdapterError(str(error)) from error
    if output.header["input_sha256"] != hashlib.sha256(input_bytes).hexdigest():
        raise AdapterError("the processor output names another input")
    upstream = list(source.header["upstream_corrections"])
    if stage == "output":
        upstream += source.header["corrections"]
    processing = replay.header["processing"]
    header = {
        "kind": "header", "schema_version": ARM_SCHEMA, "synthetic": manifest["synthetic"], "arm_id": arm_id,
        "implementation": {
            "name": IMPLEMENTATION_NAMES[output.header["implementation"]],
            "source_sha": output.header["implementation_source_sha"],
            "configuration_id": processing["configuration_id"],
            "configuration_sha256": canonical_sha256(processing),
        },
        "lane": "OBSERVATION", "running_mode": "NOT_APPLICABLE", "execution": "NOT_APPLICABLE",
        "lane_status": "AVAILABLE", "unavailable_reason": None,
        "input_manifest_sha256": hashlib.sha256(manifest_bytes).hexdigest(),
        "lane_input_sha256": hashlib.sha256(("\n".join(lines[1:]) + "\n").encode("utf-8")).hexdigest(),
        "source_session_id": manifest["session_id"],
        "mirrored_before_inference": source.header["mirrored_before_inference"],
        "upstream_corrections": upstream, "corrections": _corrections(processing), "timing_clock_id": None,
    }
    try:
        validate_arm_header(header)
    except SameInputContractError as error:
        raise AdapterError(f"refused: {error}") from error
    rows = [header] + _records(manifest, lines, output.frames, header)
    return ("\n".join(json.dumps(row, separators=(",", ":")) for row in rows) + "\n").encode("utf-8")


def _records(manifest: Mapping[str, Any], lines: list[str], frames: Sequence[Mapping[str, Any]], header: Any):
    admitted = admitted_frames(manifest)
    records = []
    for frame in frames:
        sequence = int(frame["observation_sequence"])
        if not 1 <= sequence <= len(admitted) or sequence >= len(lines):
            raise AdapterError(f"processor output sequence {sequence} has no input frame")
        status = STATUS_BY_OUTPUT[frame["status"]]
        record = {
            "kind": "result",
            "frame_id": admitted[sequence - 1]["frame_id"],
            "session_id": frame["input_context"]["source_session_id"],
            "epoch_id": frame["input_context"]["epoch_id"],
            "source_timestamp_ms": frame["timestamp_ms"],
            "input_sha256": hashlib.sha256(lines[sequence].encode("utf-8")).hexdigest(),
            "status": status,
            "pre_roll": admitted[sequence - 1]["phase"] == "PRE_ROLL",
            "timing": None,
            "raw": dict(frame["estimator"]) if status == "TRACKED" else None,
            "output": dict(frame["published"]) if status == "TRACKED" else None,
        }
        try:
            records.append(validate_arm_record(record, header))
        except SameInputContractError as error:
            raise AdapterError(f"refused sequence {sequence}: {error}") from error
    return records


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    build = commands.add_parser("build-input", help="write a facelink-observation-replay/1 input from an arm stage")
    convert_cmd = commands.add_parser("convert", help="turn a facelink-observation-output/1 file into an arm stream")
    for command in (build, convert_cmd):
        command.add_argument("--manifest", type=Path, required=True)
        command.add_argument("--source-arm", type=Path, required=True)
        command.add_argument("--stage", choices=STAGES, required=True)
        command.add_argument("--out", type=Path, required=True)
    build.add_argument("--preset", choices=sorted(PRESETS), required=True)
    convert_cmd.add_argument("--observation-input", type=Path, required=True)
    convert_cmd.add_argument("--processor-output", type=Path, required=True)
    convert_cmd.add_argument("--arm-id", required=True)
    args = parser.parse_args(argv)
    try:
        manifest_bytes = args.manifest.read_bytes()
        source_bytes = args.source_arm.read_bytes()
        if args.command == "build-input":
            data = build_input(load_manifest_bytes(manifest_bytes), source_bytes, args.stage, args.preset)
        else:
            data = convert(
                manifest_bytes, source_bytes, args.stage, args.observation_input.read_bytes(),
                args.processor_output, args.arm_id,
            )
    except (AdapterError, SameInputContractError, ReplayContractError) as error:
        print(f"refused: {error}", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"cannot read input: {error}", file=sys.stderr)
        return 2
    try:
        args.out.write_bytes(data)
    except OSError as error:
        print(f"cannot write output: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
