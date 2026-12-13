"""Strict validator for the face-quality evaluation protocol, its freeze record and dataset manifests.

Three documents are validated here, all with the standard library only:

* `facelink-evaluation-protocol/1`: the preregistered protocol (tasks, events, scores, missing-data
  policy, statistics, split rules, authorization requirements and evaluator identity).
* `facelink-evaluation-protocol-approval/1`: a separate owner freeze record bound to the protocol's
  canonical SHA-256 digest. Nothing in this package writes such a record.
* `facelink-evaluation-dataset/1`: a dataset manifest with authorization, identity, split and take
  references. Validating a manifest never opens a payload.

Every object rejects unknown and missing keys, duplicate JSON keys and non-finite numbers, so schema
drift fails instead of being ignored. The JSON Schema copies under `schemas/` describe the same
documents for external tooling; this module is the authoritative validator.
"""

from __future__ import annotations

import datetime as _dt
import hashlib
import json
import re
from dataclasses import dataclass
from math import isfinite
from typing import Any, Mapping, Sequence

from tools.facelink_conformance.replay_contract import ReplayContractError, loads_strict

PROTOCOL_SCHEMA = "facelink-evaluation-protocol/1"
APPROVAL_SCHEMA = "facelink-evaluation-protocol-approval/1"
DATASET_SCHEMA = "facelink-evaluation-dataset/1"

STATUSES = ("draft", "frozen")
DATA_CLASSES = ("synthetic", "authorized_private")
PURPOSES = ("independent_quality_evaluation", "same_recording_parity")
REFERENCE_SOURCES = ("synthetic_construction", "independent_human_annotation", "arkit_comparator")
SPLITS = ("pilot", "evaluation")
SPLIT_UNITS = ("participant", "session", "device")
REQUIRED_DISJOINT_UNITS = frozenset(("participant", "session"))
TAKE_ROLES = ("evaluation", "calibration")
EXECUTION_MODES = ("local_only",)
BREAKDOWNS = ("task",)
BASE_IDENTITY_FIELDS = frozenset(("sdk_source_commit", "model_sha256", "configuration_sha256", "preprocessing_id"))
CI_METHOD = "participant_cluster_percentile_bootstrap"
QUANTILE_METHOD = "hyndman_fan_type7"
APPROVER_ROLE = "repository_owner"
APPROVAL_DECISION = "FREEZE_APPROVED"
SYNTHETIC_REF_PREFIX = "synthetic:"
MINIMUM_REPLICATES = 1000
MINIMUM_CLUSTERS_FLOOR = 2
MAX_TOLERANCE_MS = 10_000

# The closed table of scores the evaluator implements. A protocol score must restate the unit,
# numerator and denominator exactly, so a score can never be published without its denominator.
RATIO_AGGREGATIONS = ("pooled_ratio", "participant_mean")
ERROR_AGGREGATIONS = ("pooled_median_absolute", "participant_mean_of_median_absolute")
METRICS: Mapping[str, Mapping[str, Any]] = {
    "event_recall": {
        "unit": "fraction", "numerator": "matched_reference_events",
        "denominator": "scored_reference_events", "aggregations": RATIO_AGGREGATIONS,
    },
    "false_activations_per_hour": {
        "unit": "activations_per_hour", "numerator": "false_activations",
        "denominator": "negative_exposure_hours", "aggregations": RATIO_AGGREGATIONS,
    },
    "onset_error_ms": {
        "unit": "milliseconds", "numerator": "absolute_onset_error_ms",
        "denominator": "matched_event_pairs", "aggregations": ERROR_AGGREGATIONS,
    },
    "offset_error_ms": {
        "unit": "milliseconds", "numerator": "absolute_offset_error_ms",
        "denominator": "matched_event_pairs", "aggregations": ERROR_AGGREGATIONS,
    },
    "availability": {
        "unit": "fraction", "numerator": "estimate_available_ms",
        "denominator": "reference_eligible_ms", "aggregations": RATIO_AGGREGATIONS,
    },
}

MISSING_POLICY_CHOICES: Mapping[str, tuple[str, ...]] = {
    "estimate_unavailable_during_reference_event": ("count_as_miss", "exclude_and_count"),
    "negative_exposure": ("estimate_observed", "reference_eligible"),
    "reference_unobservable": ("exclude_and_report",),
    "not_ready": ("unavailable_reported_separately",),
    "censored_reference_events": ("exclude_and_report",),
}

_SHA256 = re.compile(r"^[0-9a-f]{64}$")
_IDENTIFIER = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
_KEY = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
_PYTHON_VERSION = re.compile(r"^3\.(0|[1-9][0-9]?)$")
_DATE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")


class ProtocolError(ValueError):
    """A protocol, approval or manifest violation, with a JSON path in the message."""


@dataclass(frozen=True)
class FreezeState:
    status: str
    protocol_sha256: str
    approval_sha256: str | None


def canonical_bytes(document: Any) -> bytes:
    """Key-sorted compact UTF-8 JSON. Floats use Python's shortest round-trip repr, which is not
    RFC 8785 (JCS) for every value; keep protocol numbers to integers and short decimals."""
    return json.dumps(
        document, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False,
    ).encode("utf-8")


def canonical_sha256(document: Any) -> str:
    return hashlib.sha256(canonical_bytes(document)).hexdigest()


def load_json_bytes(data: bytes, what: str) -> Any:
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as error:
        raise ProtocolError(f"{what}: not valid UTF-8") from error
    try:
        return loads_strict(text)
    except ReplayContractError as error:
        raise ProtocolError(f"{what}: {error.reason}") from error


# ---------------------------------------------------------------------------------------------
# Primitive checks


def _object(value: Any, path: str, keys: Sequence[str]) -> Mapping[str, Any]:
    if not isinstance(value, dict):
        raise ProtocolError(f"{path}: expected an object")
    missing = [key for key in keys if key not in value]
    if missing:
        raise ProtocolError(f"{path}: missing key {missing[0]!r}")
    unknown = [key for key in value if key not in keys]
    if unknown:
        raise ProtocolError(f"{path}: unknown key {unknown[0]!r}")
    return value


def _string(value: Any, path: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ProtocolError(f"{path}: expected a non-empty string")
    return value


def _pattern(value: Any, path: str, pattern: re.Pattern[str], what: str) -> str:
    if not isinstance(value, str) or not pattern.match(value):
        raise ProtocolError(f"{path}: expected {what}")
    return value


def _sha256(value: Any, path: str) -> str:
    return _pattern(value, path, _SHA256, "64 lowercase hex digits")


def _choice(value: Any, path: str, allowed: Sequence[str]) -> str:
    if not isinstance(value, str) or value not in allowed:
        raise ProtocolError(f"{path}: {value!r} is not one of {list(allowed)}")
    return value


def _constant(value: Any, path: str, expected: Any) -> None:
    if type(value) is not type(expected) or value != expected:
        raise ProtocolError(f"{path}: must be {json.dumps(expected)}")


def _integer(value: Any, path: str, low: int, high: int | None = None) -> int:
    if type(value) is not int:
        raise ProtocolError(f"{path}: expected an integer")
    if value < low or (high is not None and value > high):
        raise ProtocolError(f"{path}: {value} is outside the allowed range")
    return value


def _fraction(value: Any, path: str, low_exclusive: bool, high_exclusive: bool) -> float:
    if type(value) not in (int, float) or not isfinite(value):
        raise ProtocolError(f"{path}: expected a finite number")
    if value < 0 or value > 1 or (low_exclusive and value == 0) or (high_exclusive and value == 1):
        raise ProtocolError(f"{path}: {value} is outside the allowed range")
    return float(value)


def _list(value: Any, path: str, allow_empty: bool = False) -> list[Any]:
    if not isinstance(value, list) or (not allow_empty and not value):
        raise ProtocolError(f"{path}: expected a {'' if allow_empty else 'non-empty '}array")
    return value


def _unique_strings(value: Any, path: str, allow_empty: bool = False) -> list[str]:
    items = [_string(item, f"{path}[{index}]") for index, item in enumerate(_list(value, path, allow_empty))]
    if len(set(items)) != len(items):
        raise ProtocolError(f"{path}: duplicate entries")
    return items


def _date(value: Any, path: str) -> _dt.date:
    _pattern(value, path, _DATE, "a YYYY-MM-DD date")
    try:
        return _dt.date.fromisoformat(value)
    except ValueError as error:
        raise ProtocolError(f"{path}: {value!r} is not a calendar date") from error


# ---------------------------------------------------------------------------------------------
# Protocol


def _tasks(value: Any) -> frozenset[str]:
    ids = []
    for index, task in enumerate(_list(value, "tasks")):
        obj = _object(task, f"tasks[{index}]", ("id", "description"))
        ids.append(_pattern(obj["id"], f"tasks[{index}].id", _IDENTIFIER, "a lowercase identifier"))
        _string(obj["description"], f"tasks[{index}].description")
    if len(set(ids)) != len(ids):
        raise ProtocolError("tasks: duplicate task id")
    return frozenset(ids)


def _events(value: Any, tasks: frozenset[str]) -> frozenset[str]:
    keys = (
        "id", "description", "channel", "activation_threshold", "match_tolerance_ms",
        "positive_tasks", "negative_tasks",
    )
    ids = []
    for index, event in enumerate(_list(value, "events")):
        path = f"events[{index}]"
        obj = _object(event, path, keys)
        ids.append(_pattern(obj["id"], f"{path}.id", _IDENTIFIER, "a lowercase identifier"))
        _string(obj["description"], f"{path}.description")
        _pattern(obj["channel"], f"{path}.channel", _KEY, "a channel label")
        _fraction(obj["activation_threshold"], f"{path}.activation_threshold", True, False)
        _integer(obj["match_tolerance_ms"], f"{path}.match_tolerance_ms", 0, MAX_TOLERANCE_MS)
        positive = _unique_strings(obj["positive_tasks"], f"{path}.positive_tasks")
        negative = _unique_strings(obj["negative_tasks"], f"{path}.negative_tasks", allow_empty=True)
        for name in positive + negative:
            if name not in tasks:
                raise ProtocolError(f"{path}: unknown task {name!r}")
        if set(positive) & set(negative):
            raise ProtocolError(f"{path}: a task cannot be both positive and negative")
    if len(set(ids)) != len(ids):
        raise ProtocolError("events: duplicate event id")
    return frozenset(ids)


def _scores(value: Any, events: frozenset[str]) -> frozenset[str]:
    keys = (
        "id", "event", "metric", "unit", "numerator", "denominator", "aggregation",
        "confidence_interval", "breakdown",
    )
    ids = []
    covered: set[tuple[str, str]] = set()
    for index, score in enumerate(_list(value, "scores")):
        path = f"scores[{index}]"
        obj = _object(score, path, keys)
        ids.append(_pattern(obj["id"], f"{path}.id", _IDENTIFIER, "a lowercase identifier"))
        if obj["event"] not in events:
            raise ProtocolError(f"{path}.event: unknown event {obj['event']!r}")
        metric = _choice(obj["metric"], f"{path}.metric", tuple(METRICS))
        definition = METRICS[metric]
        for field in ("unit", "numerator", "denominator"):
            if obj[field] is None:
                raise ProtocolError(f"{path}.{field}: every score needs an explicit {field}")
            _constant(obj[field], f"{path}.{field}", definition[field])
        _choice(obj["aggregation"], f"{path}.aggregation", definition["aggregations"])
        interval = _object(obj["confidence_interval"], f"{path}.confidence_interval", ("method",))
        _constant(interval["method"], f"{path}.confidence_interval.method", CI_METHOD)
        breakdown = _unique_strings(obj["breakdown"], f"{path}.breakdown", allow_empty=True)
        for name in breakdown:
            _choice(name, f"{path}.breakdown", BREAKDOWNS)
        pair = (obj["event"], metric)
        if pair in covered:
            raise ProtocolError(f"{path}: event {pair[0]!r} already has a {metric!r} score")
        covered.add(pair)
    if len(set(ids)) != len(ids):
        raise ProtocolError("scores: duplicate score id")
    return frozenset(ids)


def _missing_data(value: Any) -> None:
    obj = _object(value, "missing_data", tuple(MISSING_POLICY_CHOICES))
    for key, allowed in MISSING_POLICY_CHOICES.items():
        _choice(obj[key], f"missing_data.{key}", allowed)


def _statistics(value: Any) -> None:
    keys = (
        "cluster_unit", "interval", "quantile_method", "replicates", "seed", "confidence_level",
        "minimum_independent_participants",
    )
    obj = _object(value, "statistics", keys)
    _constant(obj["cluster_unit"], "statistics.cluster_unit", "participant")
    _constant(obj["interval"], "statistics.interval", "percentile")
    _constant(obj["quantile_method"], "statistics.quantile_method", QUANTILE_METHOD)
    _integer(obj["replicates"], "statistics.replicates", MINIMUM_REPLICATES, 1_000_000)
    _integer(obj["seed"], "statistics.seed", 0, 2**63 - 1)
    _fraction(obj["confidence_level"], "statistics.confidence_level", True, True)
    _integer(obj["minimum_independent_participants"], "statistics.minimum_independent_participants",
             MINIMUM_CLUSTERS_FLOOR)


def _splits(value: Any) -> None:
    keys = (
        "disjoint_units", "scored_split", "calibration_takes_scored", "frame_level_random_split",
        "pilot_use",
    )
    obj = _object(value, "splits", keys)
    units = _unique_strings(obj["disjoint_units"], "splits.disjoint_units")
    for unit in units:
        _choice(unit, "splits.disjoint_units", SPLIT_UNITS)
    if not REQUIRED_DISJOINT_UNITS <= set(units):
        raise ProtocolError("splits.disjoint_units: participant and session separation are required")
    _constant(obj["scored_split"], "splits.scored_split", "evaluation")
    _constant(obj["calibration_takes_scored"], "splits.calibration_takes_scored", False)
    _constant(obj["frame_level_random_split"], "splits.frame_level_random_split", False)
    _string(obj["pilot_use"], "splits.pilot_use")


def _authorization(value: Any) -> None:
    keys = (
        "consent_versions", "allowed_execution", "max_retention_days", "data_classes",
        "authorized_private_requires_frozen_protocol",
        "physical_participant_work_requires_separate_owner_authorization",
        "raw_biometrics_in_git_or_hosted_ci",
    )
    obj = _object(value, "authorization", keys)
    _unique_strings(obj["consent_versions"], "authorization.consent_versions")
    for mode in _unique_strings(obj["allowed_execution"], "authorization.allowed_execution"):
        _choice(mode, "authorization.allowed_execution", EXECUTION_MODES)
    _integer(obj["max_retention_days"], "authorization.max_retention_days", 1, 36_500)
    for data_class in _unique_strings(obj["data_classes"], "authorization.data_classes"):
        _choice(data_class, "authorization.data_classes", DATA_CLASSES)
    _constant(obj["authorized_private_requires_frozen_protocol"],
              "authorization.authorized_private_requires_frozen_protocol", True)
    _constant(obj["physical_participant_work_requires_separate_owner_authorization"],
              "authorization.physical_participant_work_requires_separate_owner_authorization", True)
    _constant(obj["raw_biometrics_in_git_or_hosted_ci"], "authorization.raw_biometrics_in_git_or_hosted_ci", False)


def _reference_policy(value: Any) -> None:
    obj = _object(value, "reference_policy", ("accepted_sources", "arkit_is_ground_truth"))
    for source in _unique_strings(obj["accepted_sources"], "reference_policy.accepted_sources"):
        _choice(source, "reference_policy.accepted_sources", REFERENCE_SOURCES)
    _constant(obj["arkit_is_ground_truth"], "reference_policy.arkit_is_ground_truth", False)


def _runtime(value: Any) -> None:
    obj = _object(value, "runtime", ("minimum_python", "third_party_dependencies"))
    _pattern(obj["minimum_python"], "runtime.minimum_python", _PYTHON_VERSION, "a '3.N' version")
    if _list(obj["third_party_dependencies"], "runtime.third_party_dependencies", allow_empty=True):
        raise ProtocolError("runtime.third_party_dependencies: the evaluator is standard-library only")


def _goals(value: Any, scores: frozenset[str]) -> None:
    for index, goal in enumerate(_list(value, "goals", allow_empty=True)):
        path = f"goals[{index}]"
        obj = _object(goal, path, ("score", "comparator", "value", "device_profile", "binding"))
        if obj["score"] not in scores:
            raise ProtocolError(f"{path}.score: unknown score {obj['score']!r}")
        _choice(obj["comparator"], f"{path}.comparator", (">=", "<="))
        if type(obj["value"]) not in (int, float) or not isfinite(obj["value"]):
            raise ProtocolError(f"{path}.value: expected a finite number")
        if obj["device_profile"] is not None:
            _string(obj["device_profile"], f"{path}.device_profile")
        _constant(obj["binding"], f"{path}.binding", False)


PROTOCOL_KEYS = (
    "schema_version", "protocol_id", "protocol_version", "status", "title", "tasks", "events", "scores",
    "missing_data", "statistics", "splits", "authorization", "reference_policy", "identity_fields",
    "runtime", "evaluator_sha256", "goals", "stop_criteria",
)


def validate_protocol(value: Any) -> Mapping[str, Any]:
    """Validate the protocol structure. Freeze state is checked by `resolve_freeze_state`."""
    obj = _object(value, "protocol", PROTOCOL_KEYS)
    _constant(obj["schema_version"], "schema_version", PROTOCOL_SCHEMA)
    _pattern(obj["protocol_id"], "protocol_id", _KEY, "a protocol identifier")
    _string(obj["protocol_version"], "protocol_version")
    status = _choice(obj["status"], "status", STATUSES)
    _string(obj["title"], "title")
    tasks = _tasks(obj["tasks"])
    events = _events(obj["events"], tasks)
    scores = _scores(obj["scores"], events)
    _missing_data(obj["missing_data"])
    _statistics(obj["statistics"])
    _splits(obj["splits"])
    _authorization(obj["authorization"])
    _reference_policy(obj["reference_policy"])
    identity = _unique_strings(obj["identity_fields"], "identity_fields")
    for index, name in enumerate(identity):
        _pattern(name, f"identity_fields[{index}]", _IDENTIFIER, "a lowercase identifier")
    if not BASE_IDENTITY_FIELDS <= set(identity):
        missing = sorted(BASE_IDENTITY_FIELDS - set(identity))
        raise ProtocolError(f"identity_fields: missing required field {missing[0]!r}")
    _runtime(obj["runtime"])
    if obj["evaluator_sha256"] is not None:
        _sha256(obj["evaluator_sha256"], "evaluator_sha256")
    elif status == "frozen":
        raise ProtocolError("evaluator_sha256: a frozen protocol must pin the exact evaluator identity")
    _goals(obj["goals"], scores)
    _unique_strings(obj["stop_criteria"], "stop_criteria")
    return obj


# ---------------------------------------------------------------------------------------------
# Freeze record


APPROVAL_KEYS = (
    "schema_version", "protocol_id", "protocol_version", "protocol_sha256", "decision", "approver_role",
    "approver", "approved_on",
)


def validate_approval(value: Any) -> Mapping[str, Any]:
    obj = _object(value, "approval", APPROVAL_KEYS)
    _constant(obj["schema_version"], "approval.schema_version", APPROVAL_SCHEMA)
    _pattern(obj["protocol_id"], "approval.protocol_id", _KEY, "a protocol identifier")
    _string(obj["protocol_version"], "approval.protocol_version")
    _sha256(obj["protocol_sha256"], "approval.protocol_sha256")
    _constant(obj["decision"], "approval.decision", APPROVAL_DECISION)
    _constant(obj["approver_role"], "approval.approver_role", APPROVER_ROLE)
    _string(obj["approver"], "approval.approver")
    _date(obj["approved_on"], "approval.approved_on")
    return obj


def resolve_freeze_state(
    protocol: Mapping[str, Any], approval: Mapping[str, Any] | None,
) -> FreezeState:
    """`frozen` holds only with a matching owner record; a record never upgrades a draft."""
    digest = canonical_sha256(protocol)
    if protocol["status"] == "draft":
        if approval is not None:
            raise ProtocolError("approval: a draft protocol cannot carry a freeze record")
        return FreezeState("draft", digest, None)
    if approval is None:
        raise ProtocolError("status: 'frozen' requires the separate owner approval record")
    validate_approval(approval)
    if approval["protocol_sha256"] != digest:
        raise ProtocolError("approval.protocol_sha256: does not match the protocol's canonical digest")
    if approval["protocol_id"] != protocol["protocol_id"]:
        raise ProtocolError("approval.protocol_id: does not match the protocol")
    if approval["protocol_version"] != protocol["protocol_version"]:
        raise ProtocolError("approval.protocol_version: does not match the protocol")
    return FreezeState("frozen", digest, canonical_sha256(approval))


# ---------------------------------------------------------------------------------------------
# Dataset manifest


DATASET_KEYS = (
    "schema_version", "dataset_id", "data_class", "purpose", "protocol_sha256", "reference_source",
    "authorization", "identity", "sessions", "takes",
)
MANIFEST_AUTHORIZATION_KEYS = (
    "authorization_ref", "consent_ref", "consent_version", "access_scope", "retention_until", "execution",
)


def _manifest_authorization(value: Any) -> Mapping[str, Any]:
    obj = _object(value, "manifest.authorization", MANIFEST_AUTHORIZATION_KEYS)
    for key in ("authorization_ref", "consent_ref", "consent_version", "access_scope"):
        if obj[key] is None:
            raise ProtocolError(f"manifest.authorization.{key}: an authorization/consent reference is required")
        _string(obj[key], f"manifest.authorization.{key}")
    _date(obj["retention_until"], "manifest.authorization.retention_until")
    _choice(obj["execution"], "manifest.authorization.execution", EXECUTION_MODES)
    return obj


def _relative_payload(value: Any, path: str) -> str:
    text = _string(value, path)
    parts = text.split("/")
    if text.startswith("/") or "\\" in text or any(part in ("", ".", "..") for part in parts):
        raise ProtocolError(f"{path}: payloads must be plain relative paths inside the manifest folder")
    return text


def validate_manifest(value: Any, protocol: Mapping[str, Any]) -> Mapping[str, Any]:
    """Validate manifest structure against the protocol without opening any payload."""
    obj = _object(value, "manifest", DATASET_KEYS)
    _constant(obj["schema_version"], "manifest.schema_version", DATASET_SCHEMA)
    _pattern(obj["dataset_id"], "manifest.dataset_id", _KEY, "a dataset identifier")
    _choice(obj["data_class"], "manifest.data_class", DATA_CLASSES)
    _choice(obj["purpose"], "manifest.purpose", PURPOSES)
    _sha256(obj["protocol_sha256"], "manifest.protocol_sha256")
    _choice(obj["reference_source"], "manifest.reference_source", REFERENCE_SOURCES)
    _manifest_authorization(obj["authorization"])
    identity = _object(obj["identity"], "manifest.identity", tuple(protocol["identity_fields"]))
    for key, item in identity.items():
        _string(item, f"manifest.identity.{key}")

    sessions = {}
    for index, session in enumerate(_list(obj["sessions"], "manifest.sessions")):
        path = f"manifest.sessions[{index}]"
        item = _object(session, path, ("session_key", "participant_key", "device_key", "split"))
        key = _pattern(item["session_key"], f"{path}.session_key", _KEY, "a pseudonymous key")
        _pattern(item["participant_key"], f"{path}.participant_key", _KEY, "a pseudonymous key")
        _pattern(item["device_key"], f"{path}.device_key", _KEY, "a pseudonymous key")
        _choice(item["split"], f"{path}.split", SPLITS)
        if key in sessions:
            raise ProtocolError(f"{path}.session_key: duplicate session {key!r}")
        sessions[key] = item

    tasks = {task["id"] for task in protocol["tasks"]}
    take_keys = set()
    for index, take in enumerate(_list(obj["takes"], "manifest.takes")):
        path = f"manifest.takes[{index}]"
        item = _object(take, path, ("take_key", "session_key", "task_id", "role", "payload", "payload_sha256"))
        key = _pattern(item["take_key"], f"{path}.take_key", _KEY, "a pseudonymous key")
        if key in take_keys:
            raise ProtocolError(f"{path}.take_key: duplicate take {key!r}")
        take_keys.add(key)
        if item["session_key"] not in sessions:
            raise ProtocolError(f"{path}.session_key: unknown session {item['session_key']!r}")
        if item["task_id"] not in tasks:
            raise ProtocolError(f"{path}.task_id: unknown task {item['task_id']!r}")
        _choice(item["role"], f"{path}.role", TAKE_ROLES)
        _relative_payload(item["payload"], f"{path}.payload")
        _sha256(item["payload_sha256"], f"{path}.payload_sha256")
    return obj


# ---------------------------------------------------------------------------------------------
# Authorization and split rules (metadata only; no payload is opened)


def check_authorization(
    protocol: Mapping[str, Any], freeze: FreezeState, manifest: Mapping[str, Any], today: _dt.date,
) -> None:
    """Fail closed on any authorization gap. Runs before any payload is opened."""
    policy = protocol["authorization"]
    auth = manifest["authorization"]
    if manifest["protocol_sha256"] != freeze.protocol_sha256:
        raise ProtocolError("manifest.protocol_sha256: the manifest is not bound to this protocol")
    if manifest["purpose"] != "independent_quality_evaluation":
        raise ProtocolError(
            "manifest.purpose: same-recording parity is a regression check, not quality evaluation; "
            "use tools/facelink_conformance/compare_core_outputs.py"
        )
    data_class = manifest["data_class"]
    if data_class not in policy["data_classes"]:
        raise ProtocolError(f"manifest.data_class: {data_class!r} is not permitted by the protocol")
    if manifest["reference_source"] not in protocol["reference_policy"]["accepted_sources"]:
        raise ProtocolError("manifest.reference_source: not accepted by the protocol")
    synthetic_refs = all(
        auth[key].startswith(SYNTHETIC_REF_PREFIX) for key in ("authorization_ref", "consent_ref")
    )
    if (data_class == "synthetic") != synthetic_refs:
        raise ProtocolError(
            "manifest.authorization: synthetic data must use 'synthetic:' references and private data must not"
        )
    if auth["consent_version"] not in policy["consent_versions"]:
        raise ProtocolError("manifest.authorization.consent_version: not a protocol consent version")
    if auth["execution"] not in policy["allowed_execution"]:
        raise ProtocolError("manifest.authorization.execution: not an allowed execution mode")
    retention = _dt.date.fromisoformat(auth["retention_until"])
    if retention < today:
        raise ProtocolError("manifest.authorization.retention_until: authorization has expired")
    if (retention - today).days > policy["max_retention_days"]:
        raise ProtocolError("manifest.authorization.retention_until: exceeds the protocol retention limit")
    if data_class == "authorized_private" and freeze.status != "frozen":
        raise ProtocolError("protocol: authorized private data can only be scored with a frozen protocol")


def check_splits(protocol: Mapping[str, Any], manifest: Mapping[str, Any]) -> None:
    """Reject participant/session/device leakage and reused recordings across splits."""
    disjoint = set(protocol["splits"]["disjoint_units"])
    seen: dict[tuple[str, str], str] = {}
    for session in manifest["sessions"]:
        for unit, key in (("participant", session["participant_key"]), ("device", session["device_key"])):
            if unit not in disjoint:
                continue
            previous = seen.setdefault((unit, key), session["split"])
            if previous != session["split"]:
                raise ProtocolError(f"split leakage: one {unit} appears in more than one split")
    digests = [take["payload_sha256"] for take in manifest["takes"]]
    if len(set(digests)) != len(digests):
        raise ProtocolError("split leakage: the same payload is referenced by more than one take")
    sessions = {session["session_key"]: session for session in manifest["sessions"]}
    if not any(
        take["role"] == "evaluation" and sessions[take["session_key"]]["split"] == protocol["splits"]["scored_split"]
        for take in manifest["takes"]
    ):
        raise ProtocolError("manifest.takes: no evaluation take in the scored split")
