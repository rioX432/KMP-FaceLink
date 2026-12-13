"""Converter from the existing Android performance aggregate into the QA-06 report schema (#1039).

`AndroidPerformanceBenchmark` (kmp-facelink-capture, androidMain) writes one aggregate-only
`PerformanceRunManifest` JSON (schema 2) per stored-take replay, plus a `<runId>.sha256` sidecar. It
replays stored pixels synchronously in IMAGE mode as fast as possible, so it is an
`offline_unpaced_replay` lane with no camera, consumer, render or display stage and no per-frame
timestamps. This converter does not replace that benchmark; it maps its aggregate into a
`facelink-performance-report/1` with `origin: imported_android_performance_run_v2` so both kinds of
result sit side by side without being confused:

* Boundaries map to stage intervals on the same `android_elapsed_realtime_ns` clock:
  ESTIMATOR_CALL_ONLY -> submit_to_inference_complete, SDK_PROCESS_TO_OUTPUT_READY ->
  inference_complete_to_postprocess_emit, ESTIMATOR_TO_SDK_OUTPUT_READY -> submit_to_postprocess_emit
  (summed per invocation by the benchmark, never from percentiles), RAW_OUTPUT_MATERIALIZATION ->
  raw_output_materialization. Only the STEADY phase is reported; WARMUP and COOLDOWN are excluded.
* Capture, consumer, render and display intervals and rates are `not_recorded_by_source`.
* Identity fields the source does not record (preprocessing_id, candidate_id, device_profile) are
  null and listed in `unbound_identity_fields`, so a qualification assembler sees them as missing.
* Imported reports are refused by `performance_compare`; they cannot certify anything.

The converter re-checks only the invariants it relies on; the Kotlin `PerformanceRunValidator`
owns the full schema-2 validation.
"""

from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import re
import sys
from pathlib import Path
from typing import Any, Mapping, Sequence

if not __package__:  # Executed as a file; make the repository root importable.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_evaluation.performance_analysis import (  # noqa: E402
    EVIDENCE_LABELS,
    INTERVALS,
    NOT_RUN_ALWAYS,
    REPORT_SCHEMA,
    analyzer_sha256,
    report_bytes,
    write_atomic,
)
from tools.facelink_evaluation.performance_trace import THERMAL_SCALES  # noqa: E402
from tools.facelink_evaluation.protocol import ProtocolError, load_json_bytes  # noqa: E402

ORIGIN = "imported_android_performance_run_v2"
SOURCE_SCHEMA_VERSION = 2
SOURCE_CLOCK = "ANDROID_ELAPSED_REALTIME_NANOS"
CLOCK = "android_elapsed_realtime_ns"
PHASES = ("WARMUP", "STEADY", "COOLDOWN")
SOURCE_KEYS = frozenset((
    "schemaVersion", "runId", "startedAtIso", "evidence", "outputLayer", "clock", "conditionFingerprint",
    "sourceTakeManifestSha256", "sourceFrameManifestSha256", "exactStoredPixelReplay", "replayTimestampPolicy",
    "replayProtocol", "expandedReplayTimelineSha256", "retainsSourceFrames", "inputArtifactsRetainedLocally",
    "device", "condition", "phases", "processedOutput", "abortedReason",
))
BOUNDARY_INTERVALS = {
    "ESTIMATOR_CALL_ONLY": "submit_to_inference_complete",
    "SDK_PROCESS_TO_OUTPUT_READY": "inference_complete_to_postprocess_emit",
    "ESTIMATOR_TO_SDK_OUTPUT_READY": "submit_to_postprocess_emit",
    "RAW_OUTPUT_MATERIALIZATION": "raw_output_materialization",
}
AVAILABLE = "io.github.kmpfacelink.capture.TelemetryValue.Available"
UNBOUND_IDENTITY = ("preprocessing_id", "candidate_id", "device_profile")
ANDROID_THERMAL = "android_power_manager_thermal_status"
_SHA256 = re.compile(r"^[0-9a-f]{64}$")
_GIT_SHA = re.compile(r"^[0-9a-f]{40}$")
_SIDECAR = re.compile(r"^([0-9a-f]{64})  (\S+)\n?$")
NO_TIMESTAMPS = "aggregate source has no per-frame timestamps"


class ImportRefused(ProtocolError):
    """The source aggregate is not a usable schema-2 Android performance run."""


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise ImportRefused(f"android performance run: {message}")


def _telemetry(value: Any) -> Any:
    return value.get("value") if isinstance(value, dict) and value.get("type") == AVAILABLE else None


def _check(source: Any) -> Mapping[str, Any]:
    _require(isinstance(source, dict), "expected an object")
    _require(set(source) == SOURCE_KEYS, f"unexpected key set {sorted(set(source) ^ SOURCE_KEYS)}")
    _require(source["schemaVersion"] == SOURCE_SCHEMA_VERSION, f"unsupported schemaVersion {source['schemaVersion']!r}")
    _require(source["clock"] == SOURCE_CLOCK, "clock domain is not ANDROID_ELAPSED_REALTIME_NANOS")
    _require(source["abortedReason"] is None, "aborted run")
    _require([phase.get("phase") for phase in source["phases"]] == list(PHASES), "phase order")
    for phase in source["phases"]:
        calls = phase["inferenceCalls"]
        _require(phase["faceOutputs"] + phase["noFaceOutputs"] + phase["processingFailures"] == calls,
                 f"{phase['phase']} inference accounting")
        expected = 0 if phase["phase"] == "COOLDOWN" else calls
        for boundary, summary in phase["latencies"].items():
            _require(boundary in BOUNDARY_INTERVALS, f"unknown latency boundary {boundary!r}")
            _require(summary["sampleCount"] == expected, f"{phase['phase']} sample count for {boundary}")
    condition = source["condition"]
    _require(condition["runningMode"] == "IMAGE", "only the IMAGE replay lane is defined")
    _require(_GIT_SHA.match(condition["provenance"]["gitSha"]) is not None, "provenance gitSha")
    for value in (source["evidence"]["binarySha256"], condition["modelSha256"], source["conditionFingerprint"]):
        _require(isinstance(value, str) and _SHA256.match(value) is not None, "hash field is not a lowercase SHA-256")
    return source


def verify_sidecar(data: bytes, sidecar: str, file_name: str) -> None:
    match = _SIDECAR.match(sidecar)
    _require(match is not None, "sidecar is not '<sha256>  <name>'")
    _require(match.group(2) == file_name, "sidecar names a different file")
    _require(match.group(1) == hashlib.sha256(data).hexdigest(), "sidecar SHA-256 does not match the run file")


def _interval(summary: Mapping[str, Any]) -> dict[str, Any]:
    return {
        "status": "measured", "clock": CLOCK, "incomparable_pairs": 0, "negative_pairs": 0,
        "max_uncertainty_ms": None, "count": summary["sampleCount"], "p50_ms": summary["p50Ms"],
        "p95_ms": summary["p95Ms"], "p99_ms": summary["p99Ms"], "max_ms": summary["maxMs"],
    }


def _thermal(phases: Sequence[Mapping[str, Any]]) -> dict[str, Any] | None:
    scale = THERMAL_SCALES[ANDROID_THERMAL]
    levels = [_telemetry(phase["thermalStatus"]) for phase in phases]
    if any(level not in scale for level in levels):
        return None
    peak = max(scale.index(level) for level in levels)
    return {
        "scale": ANDROID_THERMAL, "initial": levels[0], "peak": scale[peak], "last": levels[-1],
        "escalated": peak > scale.index(levels[0]), "first_escalation_after_ms": None,
        "resolution": "one reading per phase",
    }


def convert(data: bytes, data_class: str, analysis_date: _dt.date,
            python_version: Sequence[int] = tuple(sys.version_info[:3])) -> dict[str, Any]:
    _require(data_class in EVIDENCE_LABELS, f"data class {data_class!r} is not one of {sorted(EVIDENCE_LABELS)}")
    try:
        source = _check(load_json_bytes(data, "android performance run"))
    except (KeyError, TypeError, AttributeError) as error:
        raise ImportRefused(f"android performance run: missing or invalid field {error}") from error
    steady = source["phases"][1]
    condition, device, protocol = source["condition"], source["device"], source["replayProtocol"]
    intervals: dict[str, Any] = {name: {"status": "not_recorded_by_source"} for name, _, _ in INTERVALS}
    for boundary, summary in steady["latencies"].items():
        intervals[BOUNDARY_INTERVALS[boundary]] = _interval(summary)
    calls = steady["inferenceCalls"]
    duration_ms = steady["endElapsedMs"] - steady["startElapsedMs"]
    conditions = []
    if steady["processingFailures"]:
        conditions.append({"condition": "processing_failure", "count": steady["processingFailures"]})
    if condition["delegate"] != protocol["expectedResolvedDelegate"]:
        conditions.append({"condition": "delegate_fallback", "count": 1})
    return {
        "schema_version": REPORT_SCHEMA,
        "origin": ORIGIN,
        "evidence_label": EVIDENCE_LABELS[data_class],
        "claim": "Imported offline unpaced IMAGE replay aggregate. Not live, not camera-to-display, not a qualification.",
        "analysis_date": analysis_date.isoformat(),
        "identity": {
            "sdk_source_commit": condition["provenance"]["gitSha"], "artifact_sha256": source["evidence"]["binarySha256"],
            "model_sha256": condition["modelSha256"], "configuration_sha256": source["conditionFingerprint"],
            **{key: None for key in UNBOUND_IDENTITY},
        },
        "unbound_identity_fields": list(UNBOUND_IDENTITY),
        "run": {
            "run_id": source["runId"], "data_class": data_class, "lane": "offline_unpaced_replay", "transport": "none",
            "source_sha256": hashlib.sha256(data).hexdigest(), "source_dirty": condition["provenance"]["dirty"],
            "warmup_repetitions": protocol["warmupRepetitions"], "steady_repetitions": protocol["steadyRepetitions"],
            "replay_source_manifest_sha256": source["sourceTakeManifestSha256"],
        },
        "device": {
            "platform": "android", "manufacturer": device["manufacturer"], "model": device["model"],
            "os_version": device["androidRelease"], "android_api": device["androidApi"], "soc": None,
            "build_fingerprint_sha256": device["buildFingerprintSha256"],
        },
        "runtime": {"name": "mediapipe-tasks-vision", "version": condition["mediapipeVersion"], "precision": None,
                    "running_mode": condition["runningMode"]},
        "capture": {"camera_mode": "stored_frames", "resolution": condition["nativeResolution"],
                    "target_rate_hz": None, "mirrored": condition["mirrored"]},
        "delegate": {
            "requested": protocol["requestedDelegate"], "expected_resolved": protocol["expectedResolvedDelegate"],
            "observed_resolved": {condition["delegate"]: calls},
        },
        "counts": {
            "steady_inference_calls": calls, "face_outputs": steady["faceOutputs"], "untracked": steady["noFaceOutputs"],
            "failed": steady["processingFailures"],
            "untracked_fraction": steady["noFaceOutputs"] / calls if calls else None,
            "failed_fraction": steady["processingFailures"] / calls if calls else None,
        },
        "rates": {
            "offline_unpaced_calls_per_second": calls * 1000 / duration_ms if duration_ms > 0 else None,
            **{name: None for name in ("capture_rate_hz", "callback_result_rate_hz", "render_submit_rate_hz",
                                       "display_present_rate_hz")},
            "unavailable_reason": NO_TIMESTAMPS,
        },
        "intervals": intervals,
        "sustained": {
            "steady_duration_ms": duration_ms, "thermal": _thermal(source["phases"]),
            "battery_fraction_by_phase": [_telemetry(phase["batteryLevelFraction"]) for phase in source["phases"]],
        },
        "integrity_faults": [],
        "detected_conditions": conditions,
        "not_measured": list(NOT_RUN_ALWAYS) + [
            "capture, consumer, render and display stages: not recorded by the offline replay",
            "memory: not recorded by the offline replay",
        ],
        "analyzer": {
            "sha256": analyzer_sha256(), "importer_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
            "python": ".".join(str(p) for p in python_version),
        },
        "verdict": {
            "integrity_ok": True, "conditions_detected": bool(conditions), "qualification": "NOT_QUALIFIED",
            "reason": "imported offline aggregate; cannot qualify live performance",
        },
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--android-run", type=Path, required=True)
    parser.add_argument("--sidecar", type=Path, help="the <runId>.sha256 file written next to the run")
    parser.add_argument("--data-class", choices=sorted(EVIDENCE_LABELS), required=True)
    parser.add_argument("--report-out", type=Path, required=True)
    parser.add_argument("--analysis-date", help="YYYY-MM-DD (default: today, UTC)")
    args = parser.parse_args(argv)
    try:
        today = (_dt.date.fromisoformat(args.analysis_date) if args.analysis_date
                 else _dt.datetime.now(_dt.timezone.utc).date())
    except ValueError:
        print("--analysis-date: expected YYYY-MM-DD", file=sys.stderr)
        return 2
    if args.report_out.resolve() == args.android_run.resolve():
        print("refused: --report-out must not overwrite the input", file=sys.stderr)
        return 1
    try:
        data = args.android_run.read_bytes()
        if args.sidecar:
            verify_sidecar(data, args.sidecar.read_text(encoding="utf-8"), args.android_run.name)
        report = convert(data, args.data_class, today)
    except ProtocolError as error:
        print(f"refused: {error}", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"cannot read input: {error}", file=sys.stderr)
        return 2
    try:
        write_atomic(args.report_out, report_bytes(report))
    except OSError as error:
        print(f"cannot write report: {error}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
