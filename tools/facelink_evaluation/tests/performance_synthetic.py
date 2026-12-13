"""Constructed synthetic performance runs for the QA-06 tests. No device, camera or face data.

`SyntheticRun` builds a run manifest and trace records with fixed, hand-checkable timing: frames at
a constant period, constant stage offsets and linear memory growth. Tests mutate the records to
inject one fault at a time, then encode them with `encode()`.
"""

from __future__ import annotations

import copy
import json
from dataclasses import dataclass, field
from typing import Any

from tools.facelink_evaluation.protocol import canonical_sha256

CLOCK = "android_elapsed_realtime_ns"
BASE_NS = 5_000_000_000
MS = 1_000_000
# Stage offsets from capture, in ms: submit, inference complete, postprocess emit, consumer receipt,
# render submit, render present.
OFFSETS_MS = {
    "submit": 2, "inference_complete": 12, "postprocess_emit": 14, "consumer_receipt": 15,
    "render_submit": 18, "render_present": 30,
}
UNCERTAINTY_NS = 50_000


def manifest(lane: str = "live_camera", candidate: str = "baseline", artifact: str = "1" * 64,
             warmup: int = 5, stall_ms: int = 100, max_in_flight: int = 1,
             required_fields: tuple[str, ...] = ("pss_kib", "thermal_level")) -> dict[str, Any]:
    replay = None if lane == "live_camera" else {
        "source_manifest_sha256": "9" * 64, "pacing_rate_hz": 30 if lane == "paced_replay" else None,
    }
    return {
        "schema_version": "facelink-performance-run-manifest/1",
        "run_id": f"synthetic-{candidate}",
        "data_class": "synthetic",
        "lane": lane,
        "transport": "streaming_like",
        "identity": {
            "sdk_source_commit": "0" * 40, "artifact_sha256": artifact, "model_sha256": "2" * 64,
            "configuration_sha256": "3" * 64, "preprocessing_id": "synthetic-preprocessing",
            "candidate_id": candidate, "device_profile": "synthetic-device-profile",
        },
        "device": {
            "platform": "android", "manufacturer": "synthetic", "model": "synthetic-model", "os_version": "15",
            "soc": "synthetic-soc", "build_fingerprint_sha256": "4" * 64,
        },
        "runtime": {"name": "synthetic-runtime", "version": "1", "precision": "fp32", "running_mode": "LIVE_STREAM"},
        "capture": {
            "camera_mode": "front_rgb" if lane == "live_camera" else "stored_frames", "resolution": "480x640",
            "target_rate_hz": 30, "mirrored": True,
        },
        "delegate": {"requested": "CPU", "expected_resolved": "CPU", "fallback_policy": "fail"},
        "environment": {
            "thermal_scale": "android_power_manager_thermal_status", "initial_thermal_level": "0",
            "battery_fraction_start": 0.8, "charging": False, "ambient": None, "brightness": None, "network": None,
        },
        "workload": {
            "description": "synthetic generic renderer workload", "actors": 1, "renderer": "generic_representative",
            "scene_resolution": "1080x1920", "effects": [], "encoder": "streaming_like_encoder",
        },
        "clock_domains": [
            {"id": CLOCK, "source": "SystemClock.elapsedRealtimeNanos", "monotonic": True,
             "equivalent_to": None, "equivalence_basis": None},
        ],
        "replay": replay,
        "detection": {"queue_stall_threshold_ms": stall_ms, "max_in_flight": max_in_flight},
        "telemetry": {"required_resource_fields": list(required_fields)},
        "warmup_frames": warmup,
    }


@dataclass
class SyntheticRun:
    frames: int = 60
    period_ms: int = 33
    lane: str = "live_camera"
    candidate: str = "baseline"
    latency_shift_ms: int = 0
    memory_slope_kib_per_sample: int = 0
    manifest_overrides: dict[str, Any] = field(default_factory=dict)

    def build(self) -> tuple[dict[str, Any], list[dict[str, Any]]]:
        run_manifest = manifest(lane=self.lane, candidate=self.candidate, **self.manifest_overrides)
        source = "camera" if self.lane == "live_camera" else "stored_frame"
        records: list[dict[str, Any]] = [lifecycle("start_requested", BASE_NS - 100 * MS)]
        for seq in range(self.frames):
            capture = BASE_NS + seq * self.period_ms * MS
            records.append({**stage(seq, "capture", capture), "source": source})
            for name, offset in OFFSETS_MS.items():
                shift = self.latency_shift_ms if name != "submit" else 0
                record = stage(seq, name, capture + (offset + shift) * MS)
                if name == "render_present":
                    record["present_source"] = "presentation_feedback"
                records.append(record)
            records.append({"record": "outcome", "seq": seq, "outcome": "delivered", "resolved_delegate": "CPU"})
            if seq % 10 == 0:
                records.append(resource(capture, 100_000 + seq // 10 * self.memory_slope_kib_per_sample, "0"))
        records.append(footer(records))
        return run_manifest, records


def stage(seq: int, name: str, t_ns: int, clock: str = CLOCK, epoch: int = 0) -> dict[str, Any]:
    return {"record": "stage", "seq": seq, "stage": name, "clock": clock, "epoch": epoch, "t_ns": t_ns,
            "uncertainty_ns": UNCERTAINTY_NS}


def lifecycle(kind: str, t_ns: int, detail: str | None = None) -> dict[str, Any]:
    return {"record": "lifecycle", "kind": kind, "clock": CLOCK, "epoch": 0, "t_ns": t_ns, "detail": detail}


def resource(t_ns: int, pss_kib: float, thermal: str | None) -> dict[str, Any]:
    return {"record": "resource", "clock": CLOCK, "epoch": 0, "t_ns": t_ns,
            "fields": {"pss_kib": pss_kib, "thermal_level": thermal, "charging": False}}


def footer(records: list[dict[str, Any]]) -> dict[str, Any]:
    def count(name: str) -> int:
        return sum(1 for r in records if r.get("record") == "stage" and r["stage"] == name)

    return {"record": "footer", "counters": {
        "captured_frames": count("capture"), "submitted_frames": count("submit"),
        "inference_completions": count("inference_complete"), "emitted_outputs": count("postprocess_emit"),
        "consumer_receipts": count("consumer_receipt"), "platform_dropped_frames": 0,
    }}


def refresh_footer(records: list[dict[str, Any]]) -> list[dict[str, Any]]:
    body = [r for r in records if r.get("record") != "footer"]
    return body + [footer(body)]


def encode(run_manifest: dict[str, Any], records: list[dict[str, Any]],
           header_overrides: dict[str, Any] | None = None) -> tuple[bytes, bytes]:
    header = {
        "record": "header", "schema_version": "facelink-performance-trace/1", "run_id": run_manifest["run_id"],
        "run_manifest_sha256": canonical_sha256(run_manifest),
        "artifact_sha256": run_manifest["identity"]["artifact_sha256"],
        "model_sha256": run_manifest["identity"]["model_sha256"], "lane": run_manifest["lane"],
        **(header_overrides or {}),
    }
    lines = [json.dumps(item, sort_keys=True) for item in [header, *records]]
    return json.dumps(run_manifest).encode("utf-8"), ("\n".join(lines) + "\n").encode("utf-8")


def without(records: list[dict[str, Any]], predicate) -> list[dict[str, Any]]:
    return [copy.deepcopy(r) for r in records if not predicate(r)]
