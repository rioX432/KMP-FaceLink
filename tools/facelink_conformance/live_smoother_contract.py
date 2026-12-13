"""Strict loader and validator for the synthetic facelink-live-smoother-replay/1 format.

This contract exercises one live blend-shape smoother (`SmoothingConfig.createFaceSmoother()`) on its
own: the header names a `SmoothingConfig`, and every following record is either a `frame` passed to
`smooth(data, timestampMs)` or a `reset` that calls `reset()`. There is no context, calibration,
selection or tracking-loss policy; when a live tracker resets is platform policy and is not modelled.

Record sequences start at 1 and are contiguous. Timestamps may repeat or move backwards, because the
smoothers define behaviour for both, so they are never rejected here. At least one frame is required.
Supported `smoothing.type` values and their keys:

- EMA: `alpha` in [0, 1]
- ONE_EURO: `min_cutoff_hz`, `beta`, `d_cutoff_hz`, `prediction_ms` (as `processing.temporal.one_euro`)
- CATEGORY_AWARE: `categories` with the six category parameter objects
- KALMAN: `process_noise` > 0, `measurement_noise` > 0, `prediction_frames` (decimal string, Int32)

`SmoothingConfig.NeuroPredictive` has no Rust port and is not part of this contract.
"""

from __future__ import annotations

from typing import Any, Mapping

if __package__:
    from .replay_contract import (
        CATEGORIES,
        INT32_MAX,
        INT64_MAX,
        UINT64_MAX,
        ReplayContractError,
        ReplayInput,
        _choice,
        _decimal,
        _number,
        _object,
        _params,
        _shapes,
        _string,
        loads_strict,
    )
else:  # Executed as a script by the replay task.
    from replay_contract import (  # type: ignore[no-redef]
        CATEGORIES,
        INT32_MAX,
        INT64_MAX,
        UINT64_MAX,
        ReplayContractError,
        ReplayInput,
        _choice,
        _decimal,
        _number,
        _object,
        _params,
        _shapes,
        _string,
        loads_strict,
    )

SCHEMA_VERSION = "facelink-live-smoother-replay/1"
OUTPUT_SCHEMA = "facelink-live-smoother-output/1"
SMOOTHER_IDS: Mapping[str, str] = {
    "EMA": "kotlin-live-ema",
    "ONE_EURO": "kotlin-live-one-euro",
    "CATEGORY_AWARE": "kotlin-live-category-aware",
    "KALMAN": "kotlin-live-kalman",
}
SMOOTHER_TYPES = tuple(SMOOTHER_IDS)
_PARAMETER_KEYS = ("min_cutoff_hz", "beta", "d_cutoff_hz", "prediction_ms")


def declares_live_smoother(data: bytes) -> bool:
    """Whether the first line is a header naming this schema. Unreadable input is never live input."""
    first = data.split(b"\n", 1)[0]
    try:
        record = loads_strict(first.decode("utf-8"))
    except (UnicodeDecodeError, ReplayContractError):
        return False
    return isinstance(record, dict) and record.get("schema_version") == SCHEMA_VERSION


def _smoothing(value: Any, path: str) -> str:
    if not isinstance(value, dict) or "type" not in value:
        raise ReplayContractError(f"{path}: expected an object with a 'type'")
    kind = _choice(value["type"], f"{path}.type", SMOOTHER_TYPES)
    if kind == "EMA":
        obj = _object(value, path, ("type", "alpha"))
        _number(obj["alpha"], f"{path}.alpha", 0.0, 1.0)
    elif kind == "ONE_EURO":
        obj = _object(value, path, ("type",) + _PARAMETER_KEYS)
        _params({key: obj[key] for key in _PARAMETER_KEYS}, path)
    elif kind == "CATEGORY_AWARE":
        obj = _object(value, path, ("type", "categories"))
        categories = _object(obj["categories"], f"{path}.categories", CATEGORIES)
        for name in CATEGORIES:
            _params(categories[name], f"{path}.categories.{name}")
    else:
        obj = _object(value, path, ("type", "process_noise", "measurement_noise", "prediction_frames"))
        _number(obj["process_noise"], f"{path}.process_noise", 0.0, None, low_exclusive=True)
        _number(obj["measurement_noise"], f"{path}.measurement_noise", 0.0, None, low_exclusive=True)
        _decimal(obj["prediction_frames"], f"{path}.prediction_frames", INT32_MAX)
    return kind


def validate_header(value: Any) -> Mapping[str, Any]:
    obj = _object(value, "header", ("kind", "schema_version", "fixture_id", "run_id", "synthetic", "smoothing"))
    if obj["kind"] != "header":
        raise ReplayContractError("header.kind: the first record must be the header")
    if obj["schema_version"] != SCHEMA_VERSION:
        raise ReplayContractError(f"header.schema_version: unsupported {obj['schema_version']!r}")
    if obj["synthetic"] is not True:
        raise ReplayContractError("header.synthetic: must be true")
    for key in ("fixture_id", "run_id"):
        _string(obj[key], f"header.{key}")
    _smoothing(obj["smoothing"], "header.smoothing")
    return obj


def validate_record(value: Any, expected_sequence: int) -> Mapping[str, Any]:
    if not isinstance(value, dict) or "kind" not in value:
        raise ReplayContractError("record: expected an object with a 'kind'")
    kind = _choice(value["kind"], "record.kind", ("frame", "reset"))
    keys = ("kind", "sequence", "timestamp_ms", "blend_shapes") if kind == "frame" else ("kind", "sequence")
    obj = _object(value, kind, keys)
    sequence = _decimal(obj["sequence"], f"{kind}.sequence", UINT64_MAX)
    if sequence != expected_sequence:
        raise ReplayContractError(f"{kind}.sequence: expected {expected_sequence}, found {sequence}")
    if kind == "frame":
        _decimal(obj["timestamp_ms"], "frame.timestamp_ms", INT64_MAX)
        _shapes(obj["blend_shapes"], "frame.blend_shapes")
    return obj


def parse_live_smoother_bytes(data: bytes) -> ReplayInput:
    """Validate a whole live-smoother replay. `frames` holds every record, resets included, in order."""
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as error:
        raise ReplayContractError(f"input is not valid UTF-8: {error}") from error
    lines = text.split("\n")
    if lines[-1] == "":
        lines.pop()
    header: Mapping[str, Any] | None = None
    records: list[Mapping[str, Any]] = []
    for number, line in enumerate(lines, start=1):
        try:
            if not line.strip():
                raise ReplayContractError("blank line")
            record = loads_strict(line)
            if header is None:
                header = validate_header(record)
            else:
                records.append(validate_record(record, len(records) + 1))
        except ReplayContractError as error:
            if error.line is not None:
                raise
            raise ReplayContractError(error.reason, number) from error
    if header is None or not any(record["kind"] == "frame" for record in records):
        raise ReplayContractError("input needs a header followed by at least one frame")
    return ReplayInput(header, tuple(records))
