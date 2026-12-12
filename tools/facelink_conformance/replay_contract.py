"""Strict loader and validator for the synthetic facelink-observation-replay/1 format.

Source-timestamp duplicates, regressions and context changes are well-formed input that the
processor must see, so they are never rejected here. Only structurally invalid records are.

Two input kinds exist. COEFFICIENT_ONLY_SYNTHETIC is the original subset and its key sets are
unchanged. LANDMARK_SYNTHETIC adds, and requires, exactly these keys so the MediaPipe aperture
calibration can be replayed: `header.estimator` (MediaPipe model hash, mirroring and input size),
`header.processing.calibration.source`, `landmarks` on every fit sample, and `landmarks`,
`source_image_width` and `source_image_height` on every frame. The JSON schema copy under
kmp-facelink-cbridge/conformance/experimental/schema describes the coefficient-only kind only.
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from math import isfinite
from typing import Any, Mapping

SCHEMA_VERSION = "facelink-observation-replay/1"
INPUT_KIND = "COEFFICIENT_ONLY_SYNTHETIC"
LANDMARK_INPUT_KIND = "LANDMARK_SYNTHETIC"
INPUT_KINDS = (INPUT_KIND, LANDMARK_INPUT_KIND)
ESTIMATOR_FAMILIES = ("MEDIAPIPE",)
CALIBRATION_SOURCES = ("ESTIMATOR", "MEDIAPIPE_APERTURE")
INT32_MAX = 2**31 - 1
MAX_LANDMARKS = 1000
# Landmark coordinates are normalized image positions; values outside [0, 1] are legal input (the
# aperture reader abstains on them), but anything outside this bound is not a plausible landmark.
LANDMARK_COORDINATE_BOUND = 1000.0
UINT64_MAX = 2**64 - 1
INT64_MAX = 2**63 - 1
MAX_DECIMAL_LENGTH = 20

CHANNELS: tuple[str, ...] = (
    "eyeBlinkLeft", "eyeLookDownLeft", "eyeLookInLeft", "eyeLookOutLeft", "eyeLookUpLeft",
    "eyeSquintLeft", "eyeWideLeft", "eyeBlinkRight", "eyeLookDownRight", "eyeLookInRight",
    "eyeLookOutRight", "eyeLookUpRight", "eyeSquintRight", "eyeWideRight", "jawForward",
    "jawLeft", "jawRight", "jawOpen", "mouthClose", "mouthFunnel", "mouthPucker", "mouthLeft",
    "mouthRight", "mouthSmileLeft", "mouthSmileRight", "mouthFrownLeft", "mouthFrownRight",
    "mouthDimpleLeft", "mouthDimpleRight", "mouthStretchLeft", "mouthStretchRight",
    "mouthRollLower", "mouthRollUpper", "mouthShrugLower", "mouthShrugUpper", "mouthPressLeft",
    "mouthPressRight", "mouthLowerDownLeft", "mouthLowerDownRight", "mouthUpperUpLeft",
    "mouthUpperUpRight", "browDownLeft", "browDownRight", "browInnerUp", "browOuterUpLeft",
    "browOuterUpRight", "cheekPuff", "cheekSquintLeft", "cheekSquintRight", "noseSneerLeft",
    "noseSneerRight", "tongueOut",
)
CHANNEL_SET = frozenset(CHANNELS)
MODES = ("BASELINE", "SHADOW", "SELECTED")
ALGORITHMS = ("NONE", "LEGACY_ONE_EURO", "LEGACY_CATEGORY_AWARE", "TIMESTAMP_CATEGORY_V1")
ROUTE_MODES = ("REPLACE", "MAX_WITH_ESTIMATOR", "WEIGHTED_WITH_ESTIMATOR")
CATEGORIES = ("mouth", "eye", "brow", "cheek", "jaw", "other")

_DECIMAL = re.compile(r"^(0|[1-9][0-9]*)$")
_SHA256 = re.compile(r"^[0-9a-f]{64}$")


class ReplayContractError(ValueError):
    """A contract violation with the 1-based JSONL line it was found on, when known."""

    def __init__(self, message: str, line: int | None = None) -> None:
        super().__init__(message if line is None else f"line {line}: {message}")
        self.reason = message
        self.line = line


@dataclass(frozen=True)
class ReplayInput:
    header: Mapping[str, Any]
    frames: tuple[Mapping[str, Any], ...]


def _reject_duplicate_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise ReplayContractError(f"duplicate object key {key!r}")
        result[key] = value
    return result


def _reject_non_finite_constant(token: str) -> Any:
    raise ReplayContractError(f"non-finite number token {token}")


def _parse_finite_float(token: str) -> float:
    value = float(token)
    if not isfinite(value):
        raise ReplayContractError(f"number {token} overflows to a non-finite value")
    return value


def loads_strict(text: str) -> Any:
    """Parse one JSON document, rejecting duplicate keys and non-finite numbers."""
    try:
        return json.loads(
            text,
            object_pairs_hook=_reject_duplicate_keys,
            parse_constant=_reject_non_finite_constant,
            parse_float=_parse_finite_float,
        )
    except ReplayContractError:
        raise
    except ValueError as error:
        raise ReplayContractError(f"invalid JSON: {error}") from error


def _object(value: Any, path: str, required: tuple[str, ...]) -> Mapping[str, Any]:
    if not isinstance(value, dict):
        raise ReplayContractError(f"{path}: expected an object")
    missing = [key for key in required if key not in value]
    if missing:
        raise ReplayContractError(f"{path}: missing key {missing[0]!r}")
    unknown = [key for key in value if key not in required]
    if unknown:
        raise ReplayContractError(f"{path}: unknown key {unknown[0]!r}")
    return value


def _string(value: Any, path: str) -> str:
    if not isinstance(value, str) or not value:
        raise ReplayContractError(f"{path}: expected a non-empty string")
    return value


def _choice(value: Any, path: str, allowed: tuple[str, ...]) -> str:
    if not isinstance(value, str) or value not in allowed:
        raise ReplayContractError(f"{path}: {value!r} is not one of {list(allowed)}")
    return value


def _number(value: Any, path: str, low: float, high: float | None, low_exclusive: bool = False) -> float:
    # bool is an int subclass, so it must be excluded explicitly.
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ReplayContractError(f"{path}: expected a number")
    try:
        number = float(value)
    except OverflowError as error:
        raise ReplayContractError(f"{path}: number is not representable") from error
    if not isfinite(number):
        raise ReplayContractError(f"{path}: number is not finite")
    if number < low or (low_exclusive and number == low):
        raise ReplayContractError(f"{path}: {value!r} is below the allowed minimum")
    if high is not None and number > high:
        raise ReplayContractError(f"{path}: {value!r} is above the allowed maximum")
    return number


def _decimal(value: Any, path: str, maximum: int) -> int:
    if not isinstance(value, str):
        raise ReplayContractError(f"{path}: expected a decimal string")
    if len(value) > MAX_DECIMAL_LENGTH or not _DECIMAL.match(value):
        raise ReplayContractError(f"{path}: {value[:24]!r} is not a canonical nonnegative decimal")
    number = int(value)
    if number > maximum:
        raise ReplayContractError(f"{path}: {value} exceeds {maximum}")
    return number


def _shapes(value: Any, path: str) -> None:
    if not isinstance(value, dict):
        raise ReplayContractError(f"{path}: expected an object")
    for name, coefficient in value.items():
        if name not in CHANNEL_SET:
            raise ReplayContractError(f"{path}: unknown channel {name!r}")
        _number(coefficient, f"{path}.{name}", 0.0, 1.0)


def _context(value: Any, path: str) -> None:
    obj = _object(
        value, path, ("source_session_id", "epoch_id", "source_processing_revision", "source_configuration_id")
    )
    _string(obj["source_session_id"], f"{path}.source_session_id")
    _decimal(obj["epoch_id"], f"{path}.epoch_id", UINT64_MAX)
    _decimal(obj["source_processing_revision"], f"{path}.source_processing_revision", UINT64_MAX)
    _string(obj["source_configuration_id"], f"{path}.source_configuration_id")


def _params(value: Any, path: str) -> float:
    obj = _object(value, path, ("min_cutoff_hz", "beta", "d_cutoff_hz", "prediction_ms"))
    _number(obj["min_cutoff_hz"], f"{path}.min_cutoff_hz", 0.0, None, low_exclusive=True)
    _number(obj["beta"], f"{path}.beta", 0.0, None)
    _number(obj["d_cutoff_hz"], f"{path}.d_cutoff_hz", 0.0, None, low_exclusive=True)
    return _number(obj["prediction_ms"], f"{path}.prediction_ms", 0.0, None)


def _temporal(value: Any, path: str) -> str:
    obj = _object(value, path, ("algorithm", "one_euro", "categories", "reset_gap_ms"))
    algorithm = _choice(obj["algorithm"], f"{path}.algorithm", ALGORITHMS)
    _params(obj["one_euro"], f"{path}.one_euro")
    categories = _object(obj["categories"], f"{path}.categories", CATEGORIES)
    predictions = [_params(categories[name], f"{path}.categories.{name}") for name in CATEGORIES]
    if _decimal(obj["reset_gap_ms"], f"{path}.reset_gap_ms", INT64_MAX) <= 0:
        raise ReplayContractError(f"{path}.reset_gap_ms: must be positive")
    if algorithm == "TIMESTAMP_CATEGORY_V1" and any(prediction != 0.0 for prediction in predictions):
        raise ReplayContractError(f"{path}.categories: TIMESTAMP_CATEGORY_V1 requires prediction_ms 0 in every category")
    return algorithm


def _landmarks(value: Any, path: str) -> None:
    if not isinstance(value, list) or len(value) > MAX_LANDMARKS:
        raise ReplayContractError(f"{path}: expected an array of at most {MAX_LANDMARKS} points")
    for index, point in enumerate(value):
        if not isinstance(point, list) or len(point) != 2:
            raise ReplayContractError(f"{path}[{index}]: expected an [x, y] pair")
        for axis, coordinate in zip("xy", point):
            _number(coordinate, f"{path}[{index}].{axis}", -LANDMARK_COORDINATE_BOUND, LANDMARK_COORDINATE_BOUND)


def _image_side(value: Any, path: str) -> int:
    side = _decimal(value, path, INT32_MAX)
    if side <= 0:
        raise ReplayContractError(f"{path}: must be positive")
    return side


def _fit_samples(value: Any, path: str, landmarks: bool) -> None:
    if not isinstance(value, list) or not value:
        raise ReplayContractError(f"{path}: expected a non-empty array")
    keys = ("timestamp_ms", "values", "landmarks") if landmarks else ("timestamp_ms", "values")
    for index, sample in enumerate(value):
        item = _object(sample, f"{path}[{index}]", keys)
        _decimal(item["timestamp_ms"], f"{path}[{index}].timestamp_ms", INT64_MAX)
        _shapes(item["values"], f"{path}[{index}].values")
        if landmarks:
            _landmarks(item["landmarks"], f"{path}[{index}].landmarks")


def _estimator(value: Any, path: str) -> None:
    obj = _object(
        value, path, ("family", "model_sha256", "mirrored_before_inference", "input_width", "input_height")
    )
    _choice(obj["family"], f"{path}.family", ESTIMATOR_FAMILIES)
    digest = obj["model_sha256"]
    if digest is not None and (not isinstance(digest, str) or not _SHA256.match(digest)):
        raise ReplayContractError(f"{path}.model_sha256: expected null or 64 lowercase hex digits")
    if obj["mirrored_before_inference"] is not None and not isinstance(obj["mirrored_before_inference"], bool):
        raise ReplayContractError(f"{path}.mirrored_before_inference: expected null or a boolean")
    _image_side(obj["input_width"], f"{path}.input_width")
    _image_side(obj["input_height"], f"{path}.input_height")


def _calibration(value: Any, path: str, landmarks: bool) -> frozenset[str]:
    keys = (
        "profile_tag", "binding", "enrollment_binding", "preprocessing_id", "expires_at_ms",
        "neutral_take", "activation_takes",
    )
    obj = _object(value, path, keys + ("source",) if landmarks else keys)
    if landmarks:
        _choice(obj["source"], f"{path}.source", CALIBRATION_SOURCES)
    for key in ("profile_tag", "enrollment_binding", "preprocessing_id"):
        _string(obj[key], f"{path}.{key}")
    _context(obj["binding"], f"{path}.binding")
    _decimal(obj["expires_at_ms"], f"{path}.expires_at_ms", INT64_MAX)
    _fit_samples(obj["neutral_take"], f"{path}.neutral_take", landmarks)
    takes = obj["activation_takes"]
    if not isinstance(takes, dict) or not takes:
        raise ReplayContractError(f"{path}.activation_takes: expected a non-empty object")
    for name, samples in takes.items():
        if name not in CHANNEL_SET:
            raise ReplayContractError(f"{path}.activation_takes: unknown channel {name!r}")
        _fit_samples(samples, f"{path}.activation_takes.{name}", landmarks)
    return frozenset(takes)


def _routes(value: Any, path: str) -> frozenset[str]:
    if not isinstance(value, dict):
        raise ReplayContractError(f"{path}: expected an object")
    for target, route in value.items():
        if target not in CHANNEL_SET:
            raise ReplayContractError(f"{path}: unknown channel {target!r}")
        item = _object(route, f"{path}.{target}", ("producer_id", "mode", "alternative_weight"))
        _string(item["producer_id"], f"{path}.{target}.producer_id")
        _choice(item["mode"], f"{path}.{target}.mode", ROUTE_MODES)
        _number(item["alternative_weight"], f"{path}.{target}.alternative_weight", 0.0, 1.0)
    return frozenset(value)


def _processing(value: Any, path: str, landmarks: bool) -> None:
    obj = _object(value, path, ("configuration_id", "mode", "temporal", "selection_routes", "calibration"))
    _string(obj["configuration_id"], f"{path}.configuration_id")
    mode = _choice(obj["mode"], f"{path}.mode", MODES)
    algorithm = _temporal(obj["temporal"], f"{path}.temporal")
    routed = _routes(obj["selection_routes"], f"{path}.selection_routes")
    calibrated: frozenset[str] | None = None
    if obj["calibration"] is not None:
        calibrated = _calibration(obj["calibration"], f"{path}.calibration", landmarks)
    if mode == "BASELINE" and (algorithm != "NONE" or calibrated is not None or routed):
        raise ReplayContractError(f"{path}: BASELINE requires temporal NONE, null calibration and no routes")
    if routed and calibrated is None:
        raise ReplayContractError(f"{path}.selection_routes: routes require a calibration header")
    unavailable = sorted(routed - (calibrated or frozenset()))
    if unavailable:
        raise ReplayContractError(f"{path}.selection_routes: {unavailable[0]!r} has no activation take to fit")


def validate_header(value: Any) -> Mapping[str, Any]:
    keys = ("kind", "schema_version", "fixture_id", "run_id", "synthetic", "input_kind", "source_clock_id", "processing")
    kind = value.get("input_kind") if isinstance(value, dict) else None
    landmarks = kind == LANDMARK_INPUT_KIND
    obj = _object(value, "header", keys + ("estimator",) if landmarks else keys)
    if obj["kind"] != "header":
        raise ReplayContractError("header.kind: the first record must be the header")
    if obj["schema_version"] != SCHEMA_VERSION:
        raise ReplayContractError(f"header.schema_version: unsupported {obj['schema_version']!r}")
    if obj["synthetic"] is not True:
        raise ReplayContractError("header.synthetic: must be true")
    if obj["input_kind"] not in INPUT_KINDS:
        raise ReplayContractError(f"header.input_kind: must be one of {list(INPUT_KINDS)}")
    for key in ("fixture_id", "run_id", "source_clock_id"):
        _string(obj[key], f"header.{key}")
    if landmarks:
        _estimator(obj["estimator"], "header.estimator")
    _processing(obj["processing"], "header.processing", landmarks)
    return obj


def validate_frame(value: Any, expected_sequence: int, landmarks: bool = False) -> Mapping[str, Any]:
    keys = ("kind", "observation_sequence", "context", "timestamp_ms", "is_tracking", "blend_shapes")
    if landmarks:
        keys += ("landmarks", "source_image_width", "source_image_height")
    obj = _object(value, "frame", keys)
    if obj["kind"] != "frame":
        raise ReplayContractError("frame.kind: every record after the header must be a frame")
    sequence = _decimal(obj["observation_sequence"], "frame.observation_sequence", UINT64_MAX)
    if sequence != expected_sequence:
        raise ReplayContractError(
            f"frame.observation_sequence: expected {expected_sequence}, found {sequence}"
        )
    _context(obj["context"], "frame.context")
    _decimal(obj["timestamp_ms"], "frame.timestamp_ms", INT64_MAX)
    if not isinstance(obj["is_tracking"], bool):
        raise ReplayContractError("frame.is_tracking: expected a boolean")
    _shapes(obj["blend_shapes"], "frame.blend_shapes")
    if landmarks:
        _landmarks(obj["landmarks"], "frame.landmarks")
        _image_side(obj["source_image_width"], "frame.source_image_width")
        _image_side(obj["source_image_height"], "frame.source_image_height")
    return obj


def parse_replay_bytes(data: bytes) -> ReplayInput:
    """Validate a whole replay file. Rows are never sorted, merged or dropped."""
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as error:
        raise ReplayContractError(f"input is not valid UTF-8: {error}") from error
    if not text.strip():
        raise ReplayContractError("input is empty")
    lines = text.split("\n")
    if lines[-1] == "":
        lines.pop()
    header: Mapping[str, Any] | None = None
    frames: list[Mapping[str, Any]] = []
    for number, line in enumerate(lines, start=1):
        try:
            if not line.strip():
                raise ReplayContractError("blank line")
            record = loads_strict(line)
            if header is None:
                header = validate_header(record)
            else:
                frames.append(
                    validate_frame(record, len(frames) + 1, header["input_kind"] == LANDMARK_INPUT_KIND)
                )
        except ReplayContractError as error:
            if error.line is not None:
                raise
            raise ReplayContractError(error.reason, number) from error
    if header is None or not frames:
        raise ReplayContractError("input needs a header followed by at least one frame")
    return ReplayInput(header, tuple(frames))
