"""Dataset manifest /2 and continuous take payloads for the independent-reference extension (#1037).

`facelink-evaluation-dataset/2` keeps the `/1` authorization block, purpose, data class and protocol
binding, and adds what held-out continuous evaluation needs:

* `label_set_sha256`: digest of the exported reference labels, so a report binds the exact labels;
* `systems`: the full identity of the `candidate` and the `baseline` scored on the same recordings;
* sessions with a `partition` (train/dev/regression/locked_qualification), a `sensor_modality`
  (rgb or rgbd, never pooled) and the protocol's condition labels;
* takes whose role is `evaluation`, `calibration` or `enrollment`. Calibration and enrollment takes
  are never scored, and a session that holds enrollment takes cannot also hold scored takes, so
  personal adaptation only ever sees data that is not scored.

`facelink-evaluation-continuous-take/1` payloads carry, per signal, the independent reference
(`[timestamp_ms, value, label_state, uncertainty]`) and one estimate trace per system
(`[timestamp_ms, value, state, source_timestamp_ms]`). Units are declared per trace and must equal
the signal's unit; nothing is converted. Validating a manifest never opens a payload.
"""

from __future__ import annotations

import datetime as _dt
import hashlib
from dataclasses import dataclass
from math import isfinite
from typing import Any, Mapping, Sequence

from tools.facelink_evaluation.protocol import (
    _KEY,
    DATA_CLASSES,
    DECISION_PARTITION,
    PARTITIONS,
    PROTOCOL_SCHEMA_V2,
    PURPOSES,
    SYNTHETIC_TRUTH,
    FreezeState,
    ProtocolError,
    _choice,
    _list,
    _manifest_authorization,
    _object,
    _pattern,
    _relative_payload,
    _sha256,
    _string,
    check_authorization_common,
    check_unit_disjointness,
    load_json_bytes,
)

DATASET_SCHEMA_V2 = "facelink-evaluation-dataset/2"
CONTINUOUS_TAKE_SCHEMA = "facelink-evaluation-continuous-take/1"
SYSTEMS = ("candidate", "baseline")
TAKE_ROLES_V2 = ("evaluation", "calibration", "enrollment")
REFERENCE_STATES = ("valid", "uncertain", "invalid", "occluded")
ESTIMATE_STATES = ("observed", "missing", "not_ready", "no_face")
REFERENCE_VALUE_STATES = frozenset(("valid", "uncertain"))

DATASET_V2_KEYS = (
    "schema_version", "dataset_id", "data_class", "purpose", "protocol_sha256", "label_set_sha256",
    "authorization", "systems", "sessions", "takes",
)
SESSION_V2_KEYS = ("session_key", "participant_key", "device_key", "partition", "sensor_modality", "conditions")
TAKE_V2_KEYS = ("take_key", "session_key", "task_id", "role", "payload", "payload_sha256")


class DatasetError(ValueError):
    """A dataset /2 manifest or continuous payload violation."""


@dataclass(frozen=True)
class ReferenceSample:
    timestamp_ms: int
    value: float | None
    state: str
    uncertainty: float | None


@dataclass(frozen=True)
class EstimateSample:
    timestamp_ms: int
    value: float | None
    state: str
    source_timestamp_ms: int | None


@dataclass(frozen=True)
class SignalTraces:
    reference: tuple[ReferenceSample, ...]
    systems: Mapping[str, tuple[EstimateSample, ...]]


# ---------------------------------------------------------------------------------------------
# Manifest


def _require_v2_protocol(protocol: Mapping[str, Any]) -> None:
    if protocol["schema_version"] != PROTOCOL_SCHEMA_V2:
        raise DatasetError(f"protocol: continuous evaluation needs a {PROTOCOL_SCHEMA_V2!r} protocol")


def _systems(value: Any, identity_fields: Sequence[str]) -> None:
    systems = _object(value, "manifest.systems", SYSTEMS)
    for system in SYSTEMS:
        identity = _object(systems[system], f"manifest.systems.{system}", tuple(identity_fields))
        for key, item in identity.items():
            _string(item, f"manifest.systems.{system}.{key}")
    if systems["candidate"]["candidate_id"] == systems["baseline"]["candidate_id"]:
        raise ProtocolError("manifest.systems: candidate and baseline must be different systems")


def _sessions(value: Any, protocol: Mapping[str, Any]) -> dict[str, Mapping[str, Any]]:
    modalities = protocol["strata"]["modalities"]
    condition_keys = tuple(protocol["strata"]["condition_keys"])
    sessions: dict[str, Mapping[str, Any]] = {}
    for index, session in enumerate(_list(value, "manifest.sessions")):
        path = f"manifest.sessions[{index}]"
        item = _object(session, path, SESSION_V2_KEYS)
        key = _pattern(item["session_key"], f"{path}.session_key", _KEY, "a pseudonymous key")
        _pattern(item["participant_key"], f"{path}.participant_key", _KEY, "a pseudonymous key")
        _pattern(item["device_key"], f"{path}.device_key", _KEY, "a pseudonymous key")
        _choice(item["partition"], f"{path}.partition", PARTITIONS)
        _choice(item["sensor_modality"], f"{path}.sensor_modality", modalities)
        conditions = _object(item["conditions"], f"{path}.conditions", condition_keys)
        for name, label in conditions.items():
            _pattern(label, f"{path}.conditions.{name}", _KEY, "a condition label")
        if key in sessions:
            raise ProtocolError(f"{path}.session_key: duplicate session {key!r}")
        sessions[key] = item
    return sessions


def validate_manifest_v2(value: Any, protocol: Mapping[str, Any]) -> Mapping[str, Any]:
    """Validate a dataset /2 manifest against a /2 protocol without opening any payload."""
    _require_v2_protocol(protocol)
    obj = _object(value, "manifest", DATASET_V2_KEYS)
    if obj["schema_version"] != DATASET_SCHEMA_V2:
        raise ProtocolError(f"manifest.schema_version: must be {DATASET_SCHEMA_V2!r}")
    _pattern(obj["dataset_id"], "manifest.dataset_id", _KEY, "a dataset identifier")
    _choice(obj["data_class"], "manifest.data_class", DATA_CLASSES)
    _choice(obj["purpose"], "manifest.purpose", PURPOSES)
    _sha256(obj["protocol_sha256"], "manifest.protocol_sha256")
    _sha256(obj["label_set_sha256"], "manifest.label_set_sha256")
    _manifest_authorization(obj["authorization"])
    _systems(obj["systems"], protocol["identity_fields"])
    sessions = _sessions(obj["sessions"], protocol)
    tasks = {task["id"] for task in protocol["tasks"]}
    take_keys: set[str] = set()
    for index, take in enumerate(_list(obj["takes"], "manifest.takes")):
        path = f"manifest.takes[{index}]"
        item = _object(take, path, TAKE_V2_KEYS)
        key = _pattern(item["take_key"], f"{path}.take_key", _KEY, "a pseudonymous key")
        if key in take_keys:
            raise ProtocolError(f"{path}.take_key: duplicate take {key!r}")
        take_keys.add(key)
        if item["session_key"] not in sessions:
            raise ProtocolError(f"{path}.session_key: unknown session {item['session_key']!r}")
        if item["task_id"] not in tasks:
            raise ProtocolError(f"{path}.task_id: unknown task {item['task_id']!r}")
        _choice(item["role"], f"{path}.role", TAKE_ROLES_V2)
        _relative_payload(item["payload"], f"{path}.payload")
        _sha256(item["payload_sha256"], f"{path}.payload_sha256")
    return obj


def check_dataset_v2(
    protocol: Mapping[str, Any], freeze: FreezeState, manifest: Mapping[str, Any], today: _dt.date,
    partition: str,
) -> None:
    """Authorization, partition and adaptation rules for one scoring run; no payload is opened."""
    check_authorization_common(protocol, freeze, manifest, today)
    rules = protocol["partitions"]
    check_unit_disjointness(manifest, rules["disjoint_units"], "partition")
    _choice(partition, "partition", PARTITIONS)
    if partition == "train":
        raise ProtocolError("partition: training data is never scored as evaluation evidence")
    if partition == DECISION_PARTITION and freeze.status != "frozen":
        raise ProtocolError("partition: the locked qualification partition is scored only under a frozen protocol")
    sessions = {session["session_key"]: session for session in manifest["sessions"]}
    enrollment_sessions = {take["session_key"] for take in manifest["takes"] if take["role"] == "enrollment"}
    for take in manifest["takes"]:
        if take["role"] == "evaluation" and take["session_key"] in enrollment_sessions:
            raise ProtocolError(
                "manifest.takes: a session with enrollment takes cannot hold scored takes; personal adaptation "
                "must be scored on other sessions"
            )
    if not any(
        take["role"] == "evaluation" and sessions[take["session_key"]]["partition"] == partition
        for take in manifest["takes"]
    ):
        raise ProtocolError(f"manifest.takes: no evaluation take in partition {partition!r}")


def partition_payload_digests(manifest: Mapping[str, Any], partition: str) -> tuple[str, ...]:
    """Sorted payload digests of every take (any role) in one partition."""
    sessions = {session["session_key"]: session for session in manifest["sessions"]}
    return tuple(sorted(
        take["payload_sha256"] for take in manifest["takes"] if sessions[take["session_key"]]["partition"] == partition
    ))


def digest_of_digests(digests: Sequence[str]) -> str:
    return hashlib.sha256("\n".join(digests).encode("utf-8")).hexdigest()


# ---------------------------------------------------------------------------------------------
# Payload


def _exact(value: Any, path: str, keys: Sequence[str]) -> Mapping[str, Any]:
    if not isinstance(value, dict) or set(value) != set(keys):
        raise DatasetError(f"{path}: expected an object with exactly {sorted(keys)}")
    return value


def _timestamp(value: Any, path: str) -> int:
    if type(value) is not int or value < 0:
        raise DatasetError(f"{path}: expected a nonnegative integer timestamp")
    return value


def _finite(value: Any, path: str) -> float:
    if type(value) not in (int, float) or not isfinite(value):
        raise DatasetError(f"{path}: expected a finite number")
    return float(value)


def _increasing(timestamps: Sequence[int], path: str) -> None:
    for index in range(1, len(timestamps)):
        if timestamps[index] <= timestamps[index - 1]:
            raise DatasetError(f"{path}[{index}].timestamp_ms: timestamps must be strictly increasing")


def _reference(value: Any, path: str, unit: str, truth: str, annotators: int) -> tuple[ReferenceSample, ...]:
    obj = _exact(value, path, ("unit", "truth_source", "annotators", "samples"))
    if obj["unit"] != unit:
        raise DatasetError(f"{path}.unit: {obj['unit']!r} is not the signal unit {unit!r}; conversion is refused")
    if obj["truth_source"] != truth:
        raise DatasetError(f"{path}.truth_source: {obj['truth_source']!r} is not the accepted truth source {truth!r}")
    if type(obj["annotators"]) is not int or obj["annotators"] < annotators:
        raise DatasetError(f"{path}.annotators: at least {annotators} independent annotators are required")
    samples = []
    for index, item in enumerate(obj["samples"] if isinstance(obj["samples"], list) else [None]):
        here = f"{path}.samples[{index}]"
        if not isinstance(item, list) or len(item) != 4:
            raise DatasetError(f"{here}: expected [timestamp_ms, value, label_state, uncertainty]")
        timestamp, number, state, uncertainty = item
        _timestamp(timestamp, here)
        if state not in REFERENCE_STATES:
            raise DatasetError(f"{here}.label_state: must be one of {list(REFERENCE_STATES)}")
        if state in REFERENCE_VALUE_STATES:
            number = _finite(number, f"{here}.value")
            uncertainty = _finite(uncertainty, f"{here}.uncertainty")
            if uncertainty < 0:
                raise DatasetError(f"{here}.uncertainty: must be nonnegative")
        elif number is not None or uncertainty is not None:
            raise DatasetError(f"{here}: invalid and occluded labels carry null value and uncertainty")
        samples.append(ReferenceSample(timestamp, number, state, uncertainty))
    _increasing([sample.timestamp_ms for sample in samples], f"{path}.samples")
    return tuple(samples)


def _estimate(value: Any, path: str, unit: str) -> tuple[EstimateSample, ...]:
    obj = _exact(value, path, ("unit", "samples"))
    if obj["unit"] != unit:
        raise DatasetError(f"{path}.unit: {obj['unit']!r} is not the signal unit {unit!r}; conversion is refused")
    samples = []
    for index, item in enumerate(obj["samples"] if isinstance(obj["samples"], list) else [None]):
        here = f"{path}.samples[{index}]"
        if not isinstance(item, list) or len(item) != 4:
            raise DatasetError(f"{here}: expected [timestamp_ms, value, state, source_timestamp_ms]")
        timestamp, number, state, source = item
        _timestamp(timestamp, here)
        if state not in ESTIMATE_STATES:
            raise DatasetError(f"{here}.state: must be one of {list(ESTIMATE_STATES)}")
        if state == "observed":
            number = _finite(number, f"{here}.value")
            if _timestamp(source, f"{here}.source_timestamp_ms") > timestamp:
                raise DatasetError(f"{here}.source_timestamp_ms: an estimate cannot precede its source frame")
        elif number is not None or source is not None:
            raise DatasetError(f"{here}: unavailable samples carry null value and source timestamp")
        samples.append(EstimateSample(timestamp, number, state, source))
    _increasing([sample.timestamp_ms for sample in samples], f"{path}.samples")
    return tuple(samples)


def parse_continuous_take(
    data: bytes, signals: Sequence[Mapping[str, Any]], synthetic: bool,
) -> Mapping[str, SignalTraces]:
    """Strictly parse one payload. `signals` are the protocol signals scored for the take's task."""
    try:
        value = load_json_bytes(data, "payload")
    except ProtocolError as error:
        raise DatasetError(str(error)) from error
    obj = _exact(value, "payload", ("schema_version", "synthetic", "reference_clock_id", "estimate_clock_id",
                                    "signals"))
    if obj["schema_version"] != CONTINUOUS_TAKE_SCHEMA:
        raise DatasetError(f"payload.schema_version: expected {CONTINUOUS_TAKE_SCHEMA!r}")
    if obj["synthetic"] is not synthetic:
        raise DatasetError("payload.synthetic: does not match the manifest data class")
    for key in ("reference_clock_id", "estimate_clock_id"):
        if not isinstance(obj[key], str) or not obj[key]:
            raise DatasetError(f"payload.{key}: expected a non-empty string")
    if obj["reference_clock_id"] != obj["estimate_clock_id"]:
        raise DatasetError("payload: reference and estimates use different clocks; alignment is never fitted")
    traces = _exact(obj["signals"], "payload.signals", tuple(signal["id"] for signal in signals))
    parsed = {}
    for signal in signals:
        path = f"payload.signals.{signal['id']}"
        item = _exact(traces[signal["id"]], path, ("reference", "systems"))
        truth = SYNTHETIC_TRUTH if synthetic else signal["truth_source"]
        annotators = 0 if synthetic else signal["annotators_required"]
        reference = _reference(item["reference"], f"{path}.reference", signal["unit"], truth, annotators)
        systems = _exact(item["systems"], f"{path}.systems", SYSTEMS)
        parsed[signal["id"]] = SignalTraces(
            reference,
            {system: _estimate(systems[system], f"{path}.systems.{system}", signal["unit"]) for system in SYSTEMS},
        )
    return parsed
