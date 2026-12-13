"""Strict validators for the same-input replay harness (#1034).

Two versioned documents:

* `facelink-same-input-replay/1` (JSON): one fixed clip. It names the decoded RGBA frames every arm
  must consume (with pre-roll, phases, a stable session/epoch/frame identity, the monotonic source
  clock, and the actual arrival/drop timeline), the camera geometry, and separately the known semantic
  motion. Pixels live in a sibling file whose SHA-256 the manifest pins, frame by frame.
* `facelink-arm-stream/1` (JSONL): what one adapter produced for that clip. Any implementation can
  write it, so it is also the generic external-adapter output contract. Vendor-native types stay inside
  adapters; only sparse ARKit-named coefficient maps cross this boundary.

The three input lanes are kept distinct: `DECODED_RGB` (pixels), `OBSERVATION` (already-extracted
coefficients, in the existing `facelink-observation-replay/1` format) and `SEMANTIC_MOTION`. A missing
coefficient is an absent key or a null map, never 0. Source time (`source_timestamp_ms`) and an arm's own
submit/result/emit clock are separate fields and are never mixed.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any, Mapping, Sequence

from tools.facelink_conformance.replay_contract import (
    CHANNEL_SET,
    INT64_MAX,
    UINT64_MAX,
    ReplayContractError,
    loads_strict,
)

MANIFEST_SCHEMA = "facelink-same-input-replay/1"
ARM_SCHEMA = "facelink-arm-stream/1"
PIXEL_FORMAT = "RGBA_8888"
BYTES_PER_PIXEL = 4
MAX_SIDE = 4096
MAX_FRAMES = 100_000
ORIENTATIONS = (0, 90, 180, 270)
CAMERA_TRANSFORMS = ("IDENTITY",)
PHASES = ("PRE_ROLL", "NEUTRAL", "ACTED")
ARRIVALS = ("ADMITTED", "DROPPED_AT_SOURCE")
SOURCE_KINDS = ("SYNTHETIC_GENERATOR", "AUTHORIZED_CAPTURE")
LANES = ("DECODED_RGB", "OBSERVATION", "SEMANTIC_MOTION")
RUNNING_MODES = ("IMAGE", "VIDEO", "LIVE_STREAM", "NOT_APPLICABLE")
EXECUTIONS = ("OFFLINE_SYNCHRONOUS", "PACED_ASYNC", "NOT_APPLICABLE")
LANE_STATUSES = ("AVAILABLE", "UNAVAILABLE")
CORRECTION_KINDS = ("TEMPORAL", "CALIBRATION", "SELECTION")
RESULT_STATUSES = ("TRACKED", "UNTRACKED", "DROPPED", "BUSY", "ERROR", "STALE")
MOTION_KEYS = ("frame_id", "eye_open_left_px", "eye_open_right_px", "mouth_open_px")

_SHA256 = re.compile(r"^[0-9a-f]{64}$")
_SHA1 = re.compile(r"^[0-9a-f]{40}$")
_DECIMAL = re.compile(r"^(0|[1-9][0-9]*)$")


class SameInputContractError(ValueError):
    """A manifest or arm stream that violates its versioned contract."""


@dataclass(frozen=True)
class ArmStream:
    header: Mapping[str, Any]
    records: tuple[Mapping[str, Any], ...]


def _exact(value: Any, path: str, keys: Sequence[str]) -> Mapping[str, Any]:
    if not isinstance(value, dict):
        raise SameInputContractError(f"{path}: expected an object")
    if set(value) != set(keys):
        problem = sorted(set(keys) ^ set(value))[0]
        raise SameInputContractError(f"{path}: key set mismatch at {problem!r}")
    return value


def _text(value: Any, path: str) -> str:
    if not isinstance(value, str) or not value:
        raise SameInputContractError(f"{path}: expected a non-empty string")
    return value


def _choice(value: Any, path: str, allowed: Sequence[Any]) -> Any:
    if value not in allowed or isinstance(value, bool):
        raise SameInputContractError(f"{path}: {value!r} is not one of {list(allowed)}")
    return value


def _flag(value: Any, path: str) -> bool:
    if not isinstance(value, bool):
        raise SameInputContractError(f"{path}: expected a boolean")
    return value


def _decimal(value: Any, path: str, maximum: int = INT64_MAX) -> int:
    if not isinstance(value, str) or len(value) > 20 or not _DECIMAL.match(value) or int(value) > maximum:
        raise SameInputContractError(f"{path}: expected a canonical nonnegative decimal string")
    return int(value)


def _sha256(value: Any, path: str) -> str:
    if not isinstance(value, str) or not _SHA256.match(value):
        raise SameInputContractError(f"{path}: expected 64 lowercase hex digits")
    return value


def _side(value: Any, path: str) -> int:
    if type(value) is not int or not 0 < value <= MAX_SIDE:
        raise SameInputContractError(f"{path}: expected an integer in 1..{MAX_SIDE}")
    return value


def _camera(value: Any) -> Mapping[str, Any]:
    keys = ("width", "height", "pixel_format", "orientation_degrees", "mirrored", "transform")
    camera = _exact(value, "camera", keys)
    _side(camera["width"], "camera.width")
    _side(camera["height"], "camera.height")
    _choice(camera["pixel_format"], "camera.pixel_format", (PIXEL_FORMAT,))
    _choice(camera["orientation_degrees"], "camera.orientation_degrees", ORIENTATIONS)
    _flag(camera["mirrored"], "camera.mirrored")
    _choice(camera["transform"], "camera.transform", CAMERA_TRANSFORMS)
    return camera


def _frames(value: Any) -> tuple[Mapping[str, Any], ...]:
    if not isinstance(value, list) or not value or len(value) > MAX_FRAMES:
        raise SameInputContractError(f"frames: expected 1..{MAX_FRAMES} frames")
    keys = ("frame_id", "epoch_id", "phase", "source_timestamp_ms", "arrival", "decoded_sha256")
    previous_time = previous_epoch = -1
    scoring_started = False
    for index, item in enumerate(value):
        path = f"frames[{index}]"
        frame = _exact(item, path, keys)
        if _decimal(frame["frame_id"], f"{path}.frame_id", UINT64_MAX) != index:
            raise SameInputContractError(f"{path}.frame_id: frame ids must count 0, 1, 2, ... in order")
        epoch = _decimal(frame["epoch_id"], f"{path}.epoch_id", UINT64_MAX)
        if epoch < previous_epoch:
            raise SameInputContractError(f"{path}.epoch_id: epochs must not go backwards")
        timestamp = _decimal(frame["source_timestamp_ms"], f"{path}.source_timestamp_ms")
        if timestamp <= previous_time:
            raise SameInputContractError(f"{path}.source_timestamp_ms: the source clock must strictly increase")
        phase = _choice(frame["phase"], f"{path}.phase", PHASES)
        if phase == "PRE_ROLL" and scoring_started:
            raise SameInputContractError(f"{path}.phase: pre-roll must precede every scored frame")
        scoring_started = scoring_started or phase != "PRE_ROLL"
        arrival = _choice(frame["arrival"], f"{path}.arrival", ARRIVALS)
        if arrival == "ADMITTED":
            _sha256(frame["decoded_sha256"], f"{path}.decoded_sha256")
        elif frame["decoded_sha256"] is not None:
            raise SameInputContractError(f"{path}.decoded_sha256: a frame dropped at the source has no pixels")
        previous_time, previous_epoch = timestamp, epoch
    if not any(f["arrival"] == "ADMITTED" and f["phase"] != "PRE_ROLL" for f in value):
        raise SameInputContractError("frames: at least one admitted frame must be scored (not pre-roll)")
    return tuple(value)


def _motion(value: Any, frame_count: int) -> None:
    if not isinstance(value, list) or len(value) != frame_count:
        raise SameInputContractError("semantic_motion: expected one entry per manifest frame")
    for index, item in enumerate(value):
        entry = _exact(item, f"semantic_motion[{index}]", MOTION_KEYS)
        if _decimal(entry["frame_id"], f"semantic_motion[{index}].frame_id", UINT64_MAX) != index:
            raise SameInputContractError(f"semantic_motion[{index}].frame_id: must match frame order")
        for key in MOTION_KEYS[1:]:
            if type(entry[key]) is not int or entry[key] < 0:
                raise SameInputContractError(f"semantic_motion[{index}].{key}: expected a nonnegative integer")


def validate_manifest(value: Any) -> Mapping[str, Any]:
    keys = (
        "schema_version", "fixture_id", "synthetic", "human_data", "source", "session_id", "source_clock_id",
        "camera", "frames_sha256", "frames", "semantic_motion",
    )
    manifest = _exact(value, "manifest", keys)
    if manifest["schema_version"] != MANIFEST_SCHEMA:
        raise SameInputContractError(f"manifest.schema_version: expected {MANIFEST_SCHEMA!r}")
    for key in ("fixture_id", "session_id", "source_clock_id"):
        _text(manifest[key], f"manifest.{key}")
    synthetic = _flag(manifest["synthetic"], "manifest.synthetic")
    if _flag(manifest["human_data"], "manifest.human_data") == synthetic:
        raise SameInputContractError("manifest: exactly one of synthetic and human_data must be true")
    source = _exact(manifest["source"], "source", ("kind", "generator_id"))
    kind = _choice(source["kind"], "source.kind", SOURCE_KINDS)
    if (kind == "SYNTHETIC_GENERATOR") != synthetic:
        raise SameInputContractError("source.kind: synthetic manifests come from a generator, and only they do")
    _text(source["generator_id"], "source.generator_id")
    if not synthetic:
        # A human clip needs the #1023 authorization binding checked before any payload is opened; this
        # milestone has no such binding, so it refuses rather than opening the data.
        raise SameInputContractError("manifest: non-synthetic clips are refused until authorization binding exists")
    _camera(manifest["camera"])
    _sha256(manifest["frames_sha256"], "manifest.frames_sha256")
    frames = _frames(manifest["frames"])
    _motion(manifest["semantic_motion"], len(frames))
    return manifest


def load_manifest_bytes(data: bytes) -> Mapping[str, Any]:
    try:
        return validate_manifest(loads_strict(data.decode("utf-8")))
    except (ReplayContractError, UnicodeDecodeError) as error:
        raise SameInputContractError(f"manifest: {error}") from error


def admitted_frames(manifest: Mapping[str, Any]) -> list[Mapping[str, Any]]:
    return [frame for frame in manifest["frames"] if frame["arrival"] == "ADMITTED"]


def frame_byte_count(manifest: Mapping[str, Any]) -> int:
    return manifest["camera"]["width"] * manifest["camera"]["height"] * BYTES_PER_PIXEL


def check_frames_file(manifest: Mapping[str, Any], data: bytes, digest: Any) -> None:
    """The decoded frames file must hold exactly the admitted frames, each matching its pinned hash."""
    size = frame_byte_count(manifest)
    admitted = admitted_frames(manifest)
    if len(data) != size * len(admitted):
        raise SameInputContractError(f"frames file: expected {size * len(admitted)} bytes, found {len(data)}")
    if digest(data) != manifest["frames_sha256"]:
        raise SameInputContractError("frames file: SHA-256 does not match manifest.frames_sha256")
    for index, frame in enumerate(admitted):
        if digest(data[index * size:(index + 1) * size]) != frame["decoded_sha256"]:
            raise SameInputContractError(f"frames file: decoded pixels of frame {frame['frame_id']} changed")


# ---------------------------------------------------------------------------------------------
# Arm streams


def _corrections(value: Any, path: str) -> tuple[Mapping[str, Any], ...]:
    if not isinstance(value, list):
        raise SameInputContractError(f"{path}: expected an array")
    for index, item in enumerate(value):
        entry = _exact(item, f"{path}[{index}]", ("id", "kind"))
        _text(entry["id"], f"{path}[{index}].id")
        _choice(entry["kind"], f"{path}[{index}].kind", CORRECTION_KINDS)
    return tuple(value)


def _implementation(value: Any) -> None:
    impl = _exact(value, "header.implementation", ("name", "source_sha", "configuration_id", "configuration_sha256"))
    _text(impl["name"], "header.implementation.name")
    if not isinstance(impl["source_sha"], str) or not _SHA1.match(impl["source_sha"]):
        raise SameInputContractError("header.implementation.source_sha: expected 40 lowercase hex digits")
    _text(impl["configuration_id"], "header.implementation.configuration_id")
    _sha256(impl["configuration_sha256"], "header.implementation.configuration_sha256")


def validate_arm_header(value: Any) -> Mapping[str, Any]:
    keys = (
        "kind", "schema_version", "synthetic", "arm_id", "implementation", "lane", "running_mode", "execution",
        "lane_status", "unavailable_reason", "input_manifest_sha256", "lane_input_sha256", "source_session_id",
        "mirrored_before_inference", "upstream_corrections", "corrections", "timing_clock_id",
    )
    header = _exact(value, "header", keys)
    if header["kind"] != "header" or header["schema_version"] != ARM_SCHEMA:
        raise SameInputContractError(f"header: expected kind 'header' and schema_version {ARM_SCHEMA!r}")
    _flag(header["synthetic"], "header.synthetic")
    _text(header["arm_id"], "header.arm_id")
    _implementation(header["implementation"])
    lane = _choice(header["lane"], "header.lane", LANES)
    mode = _choice(header["running_mode"], "header.running_mode", RUNNING_MODES)
    execution = _choice(header["execution"], "header.execution", EXECUTIONS)
    if mode == "LIVE_STREAM" and execution != "PACED_ASYNC":
        raise SameInputContractError("header.execution: LIVE_STREAM results must come from the paced async path")
    if mode in ("IMAGE", "VIDEO") and execution != "OFFLINE_SYNCHRONOUS":
        raise SameInputContractError("header.execution: IMAGE and VIDEO run offline and synchronously")
    if (lane == "DECODED_RGB") == (mode == "NOT_APPLICABLE"):
        raise SameInputContractError("header.running_mode: only the decoded-RGB lane has an estimator running mode")
    status = _choice(header["lane_status"], "header.lane_status", LANE_STATUSES)
    if (status == "UNAVAILABLE") != isinstance(header["unavailable_reason"], str):
        raise SameInputContractError("header.unavailable_reason: required exactly when the lane is UNAVAILABLE")
    if header["unavailable_reason"] is not None:
        _text(header["unavailable_reason"], "header.unavailable_reason")
    _sha256(header["input_manifest_sha256"], "header.input_manifest_sha256")
    _sha256(header["lane_input_sha256"], "header.lane_input_sha256")
    _text(header["source_session_id"], "header.source_session_id")
    _flag(header["mirrored_before_inference"], "header.mirrored_before_inference")
    upstream = _corrections(header["upstream_corrections"], "header.upstream_corrections")
    applied = _corrections(header["corrections"], "header.corrections")
    temporal = [entry for entry in upstream + applied if entry["kind"] == "TEMPORAL"]
    if len(temporal) > 1:
        raise SameInputContractError("header.corrections: double temporal correction (" +
                                     ", ".join(entry["id"] for entry in temporal) + ")")
    if header["timing_clock_id"] is not None:
        _text(header["timing_clock_id"], "header.timing_clock_id")
    return header


def _channel_map(value: Any, path: str) -> Mapping[str, float]:
    if not isinstance(value, dict):
        raise SameInputContractError(f"{path}: expected an object")
    for name, coefficient in value.items():
        if name not in CHANNEL_SET:
            raise SameInputContractError(f"{path}: unknown channel {name!r}")
        if isinstance(coefficient, bool) or not isinstance(coefficient, (int, float)) or not 0 <= coefficient <= 1:
            raise SameInputContractError(f"{path}.{name}: expected a finite number in [0, 1]")
    return value


def _timing(value: Any, path: str, clock: Any) -> None:
    if value is None:
        return
    if clock is None:
        raise SameInputContractError(f"{path}: measured timing needs header.timing_clock_id")
    timing = _exact(value, path, ("submit_ns", "result_ns", "emit_ns"))
    submit = _decimal(timing["submit_ns"], f"{path}.submit_ns")
    result = _decimal(timing["result_ns"], f"{path}.result_ns")
    emit = _decimal(timing["emit_ns"], f"{path}.emit_ns")
    if not submit <= result <= emit:
        raise SameInputContractError(f"{path}: submit <= result <= emit must hold on the arm clock")


def validate_arm_record(value: Any, header: Mapping[str, Any]) -> Mapping[str, Any]:
    keys = (
        "kind", "frame_id", "session_id", "epoch_id", "source_timestamp_ms", "input_sha256", "status", "pre_roll",
        "timing", "raw", "output",
    )
    record = _exact(value, "record", keys)
    if record["kind"] != "result":
        raise SameInputContractError("record.kind: every row after the header must be a result")
    _decimal(record["frame_id"], "record.frame_id", UINT64_MAX)
    _text(record["session_id"], "record.session_id")
    _decimal(record["epoch_id"], "record.epoch_id", UINT64_MAX)
    _decimal(record["source_timestamp_ms"], "record.source_timestamp_ms")
    _sha256(record["input_sha256"], "record.input_sha256")
    status = _choice(record["status"], "record.status", RESULT_STATUSES)
    _flag(record["pre_roll"], "record.pre_roll")
    _timing(record["timing"], "record.timing", header["timing_clock_id"])
    if status != "TRACKED":
        if record["raw"] is not None or record["output"] is not None:
            raise SameInputContractError(f"record: a {status} result carries null coefficients, never zeros")
        return record
    raw = _channel_map(record["raw"], "record.raw")
    output = _channel_map(record["output"], "record.output")
    if not header["corrections"] and raw != output:
        raise SameInputContractError("record.output: an arm without corrections must output its raw estimate")
    return record


def parse_arm_stream_bytes(data: bytes) -> ArmStream:
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as error:
        raise SameInputContractError(f"arm stream is not UTF-8: {error}") from error
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    if not lines:
        raise SameInputContractError("arm stream is empty")
    header: Mapping[str, Any] | None = None
    records: list[Mapping[str, Any]] = []
    for number, line in enumerate(lines, start=1):
        try:
            row = loads_strict(line)
            if header is None:
                header = validate_arm_header(row)
            else:
                records.append(validate_arm_record(row, header))
        except (ReplayContractError, SameInputContractError) as error:
            raise SameInputContractError(f"line {number}: {error}") from error
    assert header is not None
    if header["lane_status"] == "UNAVAILABLE" and records:
        raise SameInputContractError("an UNAVAILABLE lane must not carry results")
    return ArmStream(header, tuple(records))
