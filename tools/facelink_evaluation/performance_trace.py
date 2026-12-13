"""Versioned performance run manifest and per-frame stage trace (QA-06 / #1039).

Two documents are validated here with the standard library only:

* `facelink-performance-run-manifest/1`: one JSON object that pins what was measured (identity of
  the exact artifact, model, configuration and device, runtime/precision/resolution/camera mode,
  delegate request and fallback policy, initial thermal/battery/charging state, workload, live vs
  replay lane, streaming-like vs real RTC transport, declared clock domains and the explicit
  detection parameters used by the analyzer).
* `facelink-performance-trace/1`: JSON Lines. A header bound to the manifest's canonical digest and
  to the artifact/model hashes, then per-frame stage events, per-frame outcomes, resource samples,
  lifecycle events and a footer with platform counters.

Every timestamp carries its clock domain, a clock epoch and an uncertainty. Clock domains are
declared in the manifest; two timestamps are comparable only when they resolve to the same
canonical domain and the same epoch (`interval_ns`). A domain may be declared equivalent to another
only with a written `equivalence_basis`; the analyzer never infers an equivalence.

The trace never carries face data: no landmarks, blend shapes, transforms, pixels or images. Every
record type has a closed key set, so a writer cannot smuggle per-frame payloads into it.

Structural problems (unknown keys, undeclared clocks, header/manifest mismatch, lane mislabels)
raise `ProtocolError` (`PerformanceTraceError` for the trace-specific checks); runtime phenomena
(drops, stalls, fallbacks) are not errors here and are detected by `performance_analysis`.
"""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass, field
from math import isfinite
from typing import Any, Mapping

from tools.facelink_conformance.replay_contract import ReplayContractError, loads_strict
from tools.facelink_evaluation.protocol import (
    ProtocolError,
    _choice,
    _constant,
    _integer,
    _list,
    _object,
    _pattern,
    _sha256,
    _string,
    canonical_sha256,
)

RUN_MANIFEST_SCHEMA = "facelink-performance-run-manifest/1"
TRACE_SCHEMA = "facelink-performance-trace/1"

DATA_CLASSES = ("synthetic", "device_measurement")
LANES = ("live_camera", "paced_replay", "offline_unpaced_replay")
REPLAY_LANES = frozenset(("paced_replay", "offline_unpaced_replay"))
TRANSPORTS = ("none", "streaming_like", "real_rtc")
ENCODERS = ("none", "streaming_like_encoder", "real_rtc")
# A transport label must agree with the encoder that actually ran, so a streaming-like encoder can
# never be reported as real RTC (or the reverse).
TRANSPORT_ENCODER = {"none": "none", "streaming_like": "streaming_like_encoder", "real_rtc": "real_rtc"}
RENDERERS = ("none", "generic_representative", "measured_consuming_host")
PLATFORMS = ("android", "ios", "macos", "windows", "linux", "browser")
PRECISIONS = ("fp32", "fp16", "int8", "mixed")
FALLBACK_POLICIES = ("fail", "allow_and_record")
STORED_FRAMES_CAMERA_MODE = "stored_frames"
MAX_ACTORS = 2

# Ordered thermal scales. Android: PowerManager.getCurrentThermalStatus() returns
# THERMAL_STATUS_NONE (0) .. THERMAL_STATUS_SHUTDOWN (6), recorded here as the decimal integer
# string. iOS/macOS: ProcessInfo.ThermalState nominal, fair, serious, critical.
THERMAL_SCALES: Mapping[str, tuple[str, ...]] = {
    "android_power_manager_thermal_status": ("0", "1", "2", "3", "4", "5", "6"),
    "apple_process_info_thermal_state": ("nominal", "fair", "serious", "critical"),
    "unavailable": (),
}

STAGES = (
    "capture", "submit", "inference_complete", "postprocess_emit", "consumer_receipt", "pose_evaluation",
    "render_submit", "render_present", "external_stimulus", "external_display",
)
# A delivered frame must carry every one of these stages.
DELIVERED_REQUIRED_STAGES = ("capture", "submit", "inference_complete", "postprocess_emit", "consumer_receipt")
CAPTURE_SOURCES = ("camera", "stored_frame")
# Only these sources observe an actual display present; a render submission is not one of them.
PRESENT_SOURCES = ("presentation_feedback", "frame_metrics", "external_capture")
OUTCOMES = ("delivered", "dropped_before_submit", "dropped_in_queue", "superseded", "untracked", "failed")
LIFECYCLE_KINDS = (
    "start_requested", "stop_requested", "background", "foreground", "interruption_begin", "interruption_end",
    "permission_denied", "permission_revoked", "rotation", "delegate_fallback", "resource_error",
    "model_invalid", "recovery_begin", "hotplug_removed", "hotplug_added", "concurrent_load_begin",
    "concurrent_load_end",
)
NUMERIC_RESOURCE_FIELDS = ("pss_kib", "rss_kib", "cpu_percent", "gpu_percent", "thermal_headroom", "battery_fraction")
RESOURCE_FIELDS = NUMERIC_RESOURCE_FIELDS + ("thermal_level", "charging")
COUNTERS = (
    "captured_frames", "submitted_frames", "inference_completions", "emitted_outputs", "consumer_receipts",
    "platform_dropped_frames",
)
IDENTITY_FIELDS = (
    "sdk_source_commit", "artifact_sha256", "model_sha256", "configuration_sha256", "preprocessing_id",
    "candidate_id", "device_profile",
)
UNKNOWN_VALUES = frozenset(("", "unknown", "n/a", "none"))

_GIT_SHA = re.compile(r"^[0-9a-f]{40}$")
_RUN_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")
_CLOCK_ID = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
_RESOLUTION = re.compile(r"^[1-9][0-9]{0,4}x[1-9][0-9]{0,4}$")
_DETAIL = re.compile(r"^[a-z][a-z0-9_]{0,63}$")

MANIFEST_KEYS = (
    "schema_version", "run_id", "data_class", "lane", "transport", "identity", "device", "runtime", "capture",
    "delegate", "environment", "workload", "clock_domains", "replay", "detection", "telemetry", "warmup_frames",
)
DEVICE_KEYS = ("platform", "manufacturer", "model", "os_version", "soc", "build_fingerprint_sha256")
RUNTIME_KEYS = ("name", "version", "precision", "running_mode")
CAPTURE_KEYS = ("camera_mode", "resolution", "target_rate_hz", "mirrored")
DELEGATE_KEYS = ("requested", "expected_resolved", "fallback_policy")
ENVIRONMENT_KEYS = (
    "thermal_scale", "initial_thermal_level", "battery_fraction_start", "charging", "ambient", "brightness",
    "network",
)
WORKLOAD_KEYS = ("description", "actors", "renderer", "scene_resolution", "effects", "encoder")
CLOCK_KEYS = ("id", "source", "monotonic", "equivalent_to", "equivalence_basis")
REPLAY_KEYS = ("source_manifest_sha256", "pacing_rate_hz")
DETECTION_KEYS = ("queue_stall_threshold_ms", "max_in_flight")
TELEMETRY_KEYS = ("required_resource_fields",)

HEADER_KEYS = ("record", "schema_version", "run_id", "run_manifest_sha256", "artifact_sha256", "model_sha256", "lane")
STAGE_KEYS = ("record", "seq", "stage", "clock", "epoch", "t_ns", "uncertainty_ns")
OUTCOME_KEYS = ("record", "seq", "outcome", "resolved_delegate")
RESOURCE_KEYS = ("record", "clock", "epoch", "t_ns", "fields")
LIFECYCLE_KEYS = ("record", "kind", "clock", "epoch", "t_ns", "detail")
FOOTER_KEYS = ("record", "counters")


class PerformanceTraceError(ProtocolError):
    """A structural violation of the run manifest or trace, with a JSON path or line number."""


class IncomparableClocks(PerformanceTraceError):
    """Two timestamps from different canonical clock domains or epochs were about to be subtracted."""


@dataclass(frozen=True)
class Stamp:
    """One timestamp in its canonical clock domain and epoch."""

    clock: str
    epoch: int
    t_ns: int
    uncertainty_ns: int


@dataclass(frozen=True)
class StageEvent:
    stamp: Stamp
    source: str | None = None
    present_source: str | None = None


@dataclass(frozen=True)
class Outcome:
    outcome: str
    resolved_delegate: str | None


@dataclass(frozen=True)
class ResourceSample:
    stamp: Stamp
    fields: Mapping[str, Any]


@dataclass(frozen=True)
class LifecycleEvent:
    kind: str
    stamp: Stamp
    detail: str | None


@dataclass
class Trace:
    """A parsed trace. `stages[seq][stage]` holds at most one event per frame and stage."""

    header: Mapping[str, Any]
    stages: dict[int, dict[str, StageEvent]] = field(default_factory=dict)
    outcomes: dict[int, Outcome] = field(default_factory=dict)
    resources: list[ResourceSample] = field(default_factory=list)
    lifecycle: list[LifecycleEvent] = field(default_factory=list)
    counters: Mapping[str, int | None] | None = None
    sha256: str = ""


def interval_ns(start: Stamp, end: Stamp) -> int:
    """`end - start`, only when both resolve to one canonical clock domain and one epoch."""
    if start.clock != end.clock:
        raise IncomparableClocks(f"clock domains {start.clock!r} and {end.clock!r} are not comparable")
    if start.epoch != end.epoch:
        raise IncomparableClocks(f"clock {start.clock!r} epochs {start.epoch} and {end.epoch} are not comparable")
    return end.t_ns - start.t_ns


# ---------------------------------------------------------------------------------------------
# Primitive checks not covered by the protocol validator


def _known(value: Any, path: str) -> str:
    text = _string(value, path)
    if text.strip().lower() in UNKNOWN_VALUES:
        raise PerformanceTraceError(f"{path}: must name an actual value, not {text!r}")
    return text


def _optional_string(value: Any, path: str) -> str | None:
    return None if value is None else _string(value, path)


def _boolean(value: Any, path: str, nullable: bool = False) -> bool | None:
    if value is None and nullable:
        return None
    if type(value) is not bool:
        raise PerformanceTraceError(f"{path}: expected a boolean")
    return value


def _number(value: Any, path: str, low: float, high: float | None = None, nullable: bool = False) -> float | None:
    if value is None and nullable:
        return None
    if type(value) not in (int, float) or not isfinite(value):
        raise PerformanceTraceError(f"{path}: expected a finite number")
    if value < low or (high is not None and value > high):
        raise PerformanceTraceError(f"{path}: {value} is outside the allowed range")
    return float(value)


def _positive_or_null(value: Any, path: str) -> float | None:
    number = _number(value, path, 0.0, nullable=True)
    if number is not None and number <= 0:
        raise PerformanceTraceError(f"{path}: must be positive")
    return number


# ---------------------------------------------------------------------------------------------
# Run manifest


def _identity(value: Any) -> Mapping[str, Any]:
    obj = _object(value, "manifest.identity", IDENTITY_FIELDS)
    _pattern(obj["sdk_source_commit"], "manifest.identity.sdk_source_commit", _GIT_SHA, "a 40-digit git SHA")
    for key in ("artifact_sha256", "model_sha256", "configuration_sha256"):
        _sha256(obj[key], f"manifest.identity.{key}")
    for key in ("preprocessing_id", "candidate_id", "device_profile"):
        _known(obj[key], f"manifest.identity.{key}")
    return obj


def _device(value: Any) -> None:
    obj = _object(value, "manifest.device", DEVICE_KEYS)
    _choice(obj["platform"], "manifest.device.platform", PLATFORMS)
    for key in ("manufacturer", "model", "os_version", "soc"):
        _known(obj[key], f"manifest.device.{key}")
    _sha256(obj["build_fingerprint_sha256"], "manifest.device.build_fingerprint_sha256")


def _runtime(value: Any) -> None:
    obj = _object(value, "manifest.runtime", RUNTIME_KEYS)
    for key in ("name", "version", "running_mode"):
        _known(obj[key], f"manifest.runtime.{key}")
    _choice(obj["precision"], "manifest.runtime.precision", PRECISIONS)


def _capture(value: Any, lane: str) -> None:
    obj = _object(value, "manifest.capture", CAPTURE_KEYS)
    mode = _known(obj["camera_mode"], "manifest.capture.camera_mode")
    if (lane in REPLAY_LANES) != (mode == STORED_FRAMES_CAMERA_MODE):
        raise PerformanceTraceError(
            f"manifest.capture.camera_mode: {mode!r} contradicts lane {lane!r} (replay lanes use stored_frames)"
        )
    _pattern(obj["resolution"], "manifest.capture.resolution", _RESOLUTION, "WIDTHxHEIGHT")
    _positive_or_null(obj["target_rate_hz"], "manifest.capture.target_rate_hz")
    _boolean(obj["mirrored"], "manifest.capture.mirrored")


def _delegate(value: Any) -> None:
    obj = _object(value, "manifest.delegate", DELEGATE_KEYS)
    _known(obj["requested"], "manifest.delegate.requested")
    _known(obj["expected_resolved"], "manifest.delegate.expected_resolved")
    _choice(obj["fallback_policy"], "manifest.delegate.fallback_policy", FALLBACK_POLICIES)


def _environment(value: Any) -> None:
    obj = _object(value, "manifest.environment", ENVIRONMENT_KEYS)
    scale = _choice(obj["thermal_scale"], "manifest.environment.thermal_scale", tuple(THERMAL_SCALES))
    initial = obj["initial_thermal_level"]
    if scale == "unavailable":
        if initial is not None:
            raise PerformanceTraceError("manifest.environment.initial_thermal_level: must be null without a scale")
    else:
        _choice(initial, "manifest.environment.initial_thermal_level", THERMAL_SCALES[scale])
    _number(obj["battery_fraction_start"], "manifest.environment.battery_fraction_start", 0.0, 1.0, nullable=True)
    _boolean(obj["charging"], "manifest.environment.charging", nullable=True)
    for key in ("ambient", "brightness", "network"):
        _optional_string(obj[key], f"manifest.environment.{key}")


def _workload(value: Any, transport: str) -> None:
    obj = _object(value, "manifest.workload", WORKLOAD_KEYS)
    _string(obj["description"], "manifest.workload.description")
    _integer(obj["actors"], "manifest.workload.actors", 1, MAX_ACTORS)
    _choice(obj["renderer"], "manifest.workload.renderer", RENDERERS)
    if obj["scene_resolution"] is not None:
        _pattern(obj["scene_resolution"], "manifest.workload.scene_resolution", _RESOLUTION, "WIDTHxHEIGHT")
    effects = _list(obj["effects"], "manifest.workload.effects", allow_empty=True)
    for index, effect in enumerate(effects):
        _string(effect, f"manifest.workload.effects[{index}]")
    encoder = _choice(obj["encoder"], "manifest.workload.encoder", ENCODERS)
    if TRANSPORT_ENCODER[transport] != encoder:
        raise PerformanceTraceError(
            f"manifest.transport: {transport!r} contradicts workload encoder {encoder!r}; streaming-like and "
            "real RTC are never interchangeable labels"
        )


def _clock_domains(value: Any) -> dict[str, str]:
    """Returns declared id -> canonical id. Equivalence chains are refused."""
    domains = _list(value, "manifest.clock_domains")
    declared: dict[str, Mapping[str, Any]] = {}
    for index, item in enumerate(domains):
        path = f"manifest.clock_domains[{index}]"
        obj = _object(item, path, CLOCK_KEYS)
        clock_id = _pattern(obj["id"], f"{path}.id", _CLOCK_ID, "a lowercase clock identifier")
        if clock_id in declared:
            raise PerformanceTraceError(f"{path}.id: duplicate clock domain {clock_id!r}")
        _string(obj["source"], f"{path}.source")
        _boolean(obj["monotonic"], f"{path}.monotonic")
        if (obj["equivalent_to"] is None) != (obj["equivalence_basis"] is None):
            raise PerformanceTraceError(f"{path}: equivalent_to and equivalence_basis are set together or not at all")
        if obj["equivalence_basis"] is not None:
            _string(obj["equivalence_basis"], f"{path}.equivalence_basis")
        declared[clock_id] = obj
    canonical: dict[str, str] = {}
    for clock_id, obj in declared.items():
        target = obj["equivalent_to"]
        if target is None:
            canonical[clock_id] = clock_id
            continue
        if target not in declared or target == clock_id:
            raise PerformanceTraceError(f"manifest.clock_domains: {clock_id!r} is equivalent to an undeclared domain")
        if declared[target]["equivalent_to"] is not None:
            raise PerformanceTraceError(f"manifest.clock_domains: {clock_id!r} forms an equivalence chain")
        canonical[clock_id] = target
    return canonical


def _replay(value: Any, lane: str) -> None:
    if lane == "live_camera":
        if value is not None:
            raise PerformanceTraceError("manifest.replay: a live_camera run has no replay source")
        return
    obj = _object(value, "manifest.replay", REPLAY_KEYS)
    _sha256(obj["source_manifest_sha256"], "manifest.replay.source_manifest_sha256")
    pacing = _positive_or_null(obj["pacing_rate_hz"], "manifest.replay.pacing_rate_hz")
    if (lane == "paced_replay") != (pacing is not None):
        raise PerformanceTraceError("manifest.replay.pacing_rate_hz: required for paced_replay, null otherwise")


def validate_run_manifest(value: Any) -> Mapping[str, Any]:
    obj = _object(value, "manifest", MANIFEST_KEYS)
    _constant(obj["schema_version"], "manifest.schema_version", RUN_MANIFEST_SCHEMA)
    _pattern(obj["run_id"], "manifest.run_id", _RUN_ID, "a run identifier")
    _choice(obj["data_class"], "manifest.data_class", DATA_CLASSES)
    lane = _choice(obj["lane"], "manifest.lane", LANES)
    transport = _choice(obj["transport"], "manifest.transport", TRANSPORTS)
    _identity(obj["identity"])
    _device(obj["device"])
    _runtime(obj["runtime"])
    _capture(obj["capture"], lane)
    _delegate(obj["delegate"])
    _environment(obj["environment"])
    _workload(obj["workload"], transport)
    _clock_domains(obj["clock_domains"])
    _replay(obj["replay"], lane)
    detection = _object(obj["detection"], "manifest.detection", DETECTION_KEYS)
    _integer(detection["queue_stall_threshold_ms"], "manifest.detection.queue_stall_threshold_ms", 1)
    _integer(detection["max_in_flight"], "manifest.detection.max_in_flight", 1)
    telemetry = _object(obj["telemetry"], "manifest.telemetry", TELEMETRY_KEYS)
    required = _list(telemetry["required_resource_fields"], "manifest.telemetry.required_resource_fields", True)
    for index, name in enumerate(required):
        _choice(name, f"manifest.telemetry.required_resource_fields[{index}]", RESOURCE_FIELDS)
    if len(set(required)) != len(required):
        raise PerformanceTraceError("manifest.telemetry.required_resource_fields: duplicate entries")
    _integer(obj["warmup_frames"], "manifest.warmup_frames", 0)
    return obj


def canonical_clocks(manifest: Mapping[str, Any]) -> dict[str, str]:
    return _clock_domains(manifest["clock_domains"])


# ---------------------------------------------------------------------------------------------
# Trace


def _stamp(obj: Mapping[str, Any], path: str, clocks: Mapping[str, str], with_uncertainty: bool) -> Stamp:
    raw = obj["clock"]
    if not isinstance(raw, str) or raw not in clocks:
        raise PerformanceTraceError(f"{path}.clock: {raw!r} is not a clock domain declared in the manifest")
    epoch = _integer(obj["epoch"], f"{path}.epoch", 0)
    t_ns = _integer(obj["t_ns"], f"{path}.t_ns", 0)
    uncertainty = _integer(obj["uncertainty_ns"], f"{path}.uncertainty_ns", 0) if with_uncertainty else 0
    return Stamp(clocks[raw], epoch, t_ns, uncertainty)


def _header(value: Any, manifest: Mapping[str, Any]) -> Mapping[str, Any]:
    obj = _object(value, "trace line 1", HEADER_KEYS)
    _constant(obj["record"], "trace line 1.record", "header")
    _constant(obj["schema_version"], "trace line 1.schema_version", TRACE_SCHEMA)
    identity = manifest["identity"]
    if obj["run_id"] != manifest["run_id"]:
        raise PerformanceTraceError("trace header run_id does not match the run manifest")
    if obj["run_manifest_sha256"] != canonical_sha256(manifest):
        raise PerformanceTraceError("trace header run_manifest_sha256 does not match the run manifest's canonical digest")
    for key in ("artifact_sha256", "model_sha256"):
        if obj[key] != identity[key]:
            raise PerformanceTraceError(f"trace header {key} does not match the run manifest identity")
    if obj["lane"] != manifest["lane"]:
        raise PerformanceTraceError(
            f"trace header lane {obj['lane']!r} does not match manifest lane {manifest['lane']!r}"
        )
    return obj


def _stage_record(obj: Any, path: str, trace: Trace, clocks: Mapping[str, str], lane: str) -> None:
    if not isinstance(obj, dict):
        raise PerformanceTraceError(f"{path}: expected an object")
    stage = _choice(obj.get("stage"), f"{path}.stage", STAGES)
    extra = {"capture": ("source",), "render_present": ("present_source",)}.get(stage, ())
    _object(obj, path, STAGE_KEYS + extra)
    seq = _integer(obj["seq"], f"{path}.seq", 0)
    stamp = _stamp(obj, path, clocks, with_uncertainty=True)
    source = present = None
    if stage == "capture":
        source = _choice(obj["source"], f"{path}.source", CAPTURE_SOURCES)
        wanted = "camera" if lane == "live_camera" else "stored_frame"
        if source != wanted:
            raise PerformanceTraceError(
                f"{path}.source: {source!r} capture in a {lane!r} run; live and replay lanes are never relabelled"
            )
    if stage == "render_present":
        present = _choice(obj["present_source"], f"{path}.present_source", PRESENT_SOURCES)
    frame = trace.stages.setdefault(seq, {})
    if stage in frame:
        raise PerformanceTraceError(f"{path}: duplicate {stage!r} event for frame {seq}")
    frame[stage] = StageEvent(stamp, source, present)


def _outcome_record(obj: Any, path: str, trace: Trace) -> None:
    _object(obj, path, OUTCOME_KEYS)
    seq = _integer(obj["seq"], f"{path}.seq", 0)
    outcome = _choice(obj["outcome"], f"{path}.outcome", OUTCOMES)
    delegate = _optional_string(obj["resolved_delegate"], f"{path}.resolved_delegate")
    if seq in trace.outcomes:
        raise PerformanceTraceError(f"{path}: duplicate outcome for frame {seq}")
    trace.outcomes[seq] = Outcome(outcome, delegate)


def _resource_record(obj: Any, path: str, trace: Trace, clocks: Mapping[str, str], scale: tuple[str, ...]) -> None:
    _object(obj, path, RESOURCE_KEYS)
    stamp = _stamp(obj, path, clocks, with_uncertainty=False)
    fields = obj["fields"]
    if not isinstance(fields, dict):
        raise PerformanceTraceError(f"{path}.fields: expected an object")
    for name, value in fields.items():
        item = f"{path}.fields.{name}"
        _choice(name, item, RESOURCE_FIELDS)
        if value is None:
            continue
        if name == "thermal_level":
            _choice(value, item, scale)
        elif name == "charging":
            _boolean(value, item)
        elif name == "battery_fraction":
            _number(value, item, 0.0, 1.0)
        else:
            _number(value, item, 0.0)
    trace.resources.append(ResourceSample(stamp, dict(fields)))


def _lifecycle_record(obj: Any, path: str, trace: Trace, clocks: Mapping[str, str]) -> None:
    _object(obj, path, LIFECYCLE_KEYS)
    kind = _choice(obj["kind"], f"{path}.kind", LIFECYCLE_KINDS)
    stamp = _stamp(obj, path, clocks, with_uncertainty=False)
    detail = obj["detail"]
    if detail is not None:
        _pattern(detail, f"{path}.detail", _DETAIL, "a short lowercase identifier (no free text)")
    trace.lifecycle.append(LifecycleEvent(kind, stamp, detail))


def _footer_record(obj: Any, path: str) -> dict[str, int | None]:
    _object(obj, path, FOOTER_KEYS)
    counters = obj["counters"]
    if not isinstance(counters, dict):
        raise PerformanceTraceError(f"{path}.counters: expected an object")
    parsed: dict[str, int | None] = {}
    for name, value in counters.items():
        _choice(name, f"{path}.counters.{name}", COUNTERS)
        parsed[name] = None if value is None else _integer(value, f"{path}.counters.{name}", 0)
    return parsed


def parse_trace(data: bytes, manifest: Mapping[str, Any]) -> Trace:
    """Parses a JSONL trace against an already validated run manifest."""
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as error:
        raise PerformanceTraceError("trace: not valid UTF-8") from error
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    if not lines:
        raise PerformanceTraceError("trace: empty")
    clocks = canonical_clocks(manifest)
    scale = THERMAL_SCALES[manifest["environment"]["thermal_scale"]]
    records = []
    for number, line in enumerate(lines, start=1):
        try:
            records.append(loads_strict(line))
        except ReplayContractError as error:
            raise PerformanceTraceError(f"trace line {number}: {error.reason}") from error
    trace = Trace(header=_header(records[0], manifest), sha256=hashlib.sha256(data).hexdigest())
    for number, obj in enumerate(records[1:], start=2):
        path = f"trace line {number}"
        if trace.counters is not None:
            raise PerformanceTraceError(f"{path}: record after the footer")
        kind = obj.get("record") if isinstance(obj, dict) else None
        if kind == "stage":
            _stage_record(obj, path, trace, clocks, manifest["lane"])
        elif kind == "outcome":
            _outcome_record(obj, path, trace)
        elif kind == "resource":
            _resource_record(obj, path, trace, clocks, scale)
        elif kind == "lifecycle":
            _lifecycle_record(obj, path, trace, clocks)
        elif kind == "footer":
            trace.counters = _footer_record(obj, path)
        else:
            raise PerformanceTraceError(f"{path}.record: {kind!r} is not a trace record type")
    return trace
