"""Aggregate-only analyzer for one performance run manifest and its trace (QA-06 / #1039).

Rules the analyzer enforces by construction:

* A latency is `end - start` of one frame, computed only when both stamps resolve to the same
  canonical clock domain and epoch (`performance_trace.interval_ns`). Incomparable pairs are counted,
  never subtracted. End-to-end intervals are measured per frame from their own endpoints; per-stage
  percentiles are never summed into an end-to-end percentile.
* Callback/result rate, render-submit rate and display-present rate are separate fields. A display
  rate exists only for `render_present` events whose source observes an actual present.
* Warm-up frames (`warmup_frames` in the manifest) are excluded from steady-state latency, rate and
  denominator fields; they stay visible in `counts.excluded_warmup_frames`.
* Faults are detected, not inferred away: queue stall or depth overflow, sequence gaps and drops,
  stale clock epochs or regressions, stale (out-of-order) deliveries, delegate fallback, resource
  errors, unaccounted frames, missing or contradicting counters and missing telemetry. A missing
  counter is a fault, so an absent counter can never make a run look clean.
* The report is aggregate-only: counts, percentiles, slopes and at most `TREND_WINDOWS` windowed
  medians. It contains no per-frame values and no face data. The analyzer never qualifies a run;
  `performance_compare` applies owner-approved limits.

Exit status: 0 report written, 1 refused input, 2 usage or I/O error.
"""

from __future__ import annotations

import argparse
import bisect
import datetime as _dt
import hashlib
import json
import os
import statistics
import sys
import tempfile
from collections import Counter
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence

if not __package__:  # Executed as a file; make the repository root importable.
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_evaluation.protocol import ProtocolError, canonical_sha256, load_json_bytes  # noqa: E402
from tools.facelink_evaluation.performance_trace import (  # noqa: E402
    COUNTERS,
    DELIVERED_REQUIRED_STAGES,
    IDENTITY_FIELDS,
    THERMAL_SCALES,
    IncomparableClocks,
    Stamp,
    Trace,
    interval_ns,
    parse_trace,
    validate_run_manifest,
)

REPORT_SCHEMA = "facelink-performance-report/1"
REPO_ROOT = Path(__file__).resolve().parents[2]
ANALYZER_SOURCES = (
    "tools/facelink_conformance/replay_contract.py",
    "tools/facelink_evaluation/protocol.py",
    "tools/facelink_evaluation/performance_trace.py",
    "tools/facelink_evaluation/performance_analysis.py",
)
NS_PER_MS = 1_000_000
NS_PER_S = 1_000_000_000
NS_PER_MIN = 60 * NS_PER_S
TREND_WINDOWS = 12
MIN_POINTS_FOR_SLOPE = 2
DETECTED_CONDITIONS = frozenset((
    "frame_drop", "processing_failure", "queue_stall", "queue_depth_exceeded", "delegate_fallback",
    "resource_error", "stale_delivery",
))
EVIDENCE_LABELS = {"synthetic": "SYNTHETIC_DRY_RUN", "device_measurement": "DEVICE_MEASUREMENT"}
# (name, start stage, end stage). End-to-end pairs are measured per frame, never summed.
INTERVALS = (
    ("capture_to_submit", "capture", "submit"),
    ("submit_to_inference_complete", "submit", "inference_complete"),
    ("inference_complete_to_postprocess_emit", "inference_complete", "postprocess_emit"),
    ("postprocess_emit_to_consumer_receipt", "postprocess_emit", "consumer_receipt"),
    ("consumer_receipt_to_pose_evaluation", "consumer_receipt", "pose_evaluation"),
    ("pose_evaluation_to_render_submit", "pose_evaluation", "render_submit"),
    ("consumer_receipt_to_render_submit", "consumer_receipt", "render_submit"),
    ("render_submit_to_render_present", "render_submit", "render_present"),
    ("input_age_at_consumer_receipt", "capture", "consumer_receipt"),
    ("capture_to_render_present", "capture", "render_present"),
    ("external_camera_to_display", "external_stimulus", "external_display"),
)
RECOVERY_TRIGGERS = {
    "start_requested": "startup",
    "foreground": "resume",
    "interruption_end": "recovery",
    "recovery_begin": "recovery",
    "resource_error": "recovery",
    "hotplug_added": "recovery",
}
SCENARIO_KINDS = (
    "background", "foreground", "interruption_begin", "interruption_end", "permission_denied",
    "permission_revoked", "rotation", "hotplug_removed", "hotplug_added", "concurrent_load_begin",
    "concurrent_load_end", "stop_requested",
)
NOT_RUN_ALWAYS = (
    "energy_measurement: no power/energy method is implemented in this analyzer",
    "event_lag_and_peak_preservation: quality metrics belong to tools/facelink_evaluation/evaluate_events.py",
)
CLAIM = (
    "Aggregate measurements of one run under its manifest. Not a qualification: acceptance needs "
    "owner-approved limits and a paired same-device comparison (performance_compare)."
)


class PerformanceAnalysisError(ValueError):
    """Refused input."""


def analyzer_sha256(root: Path = REPO_ROOT) -> str:
    digest = hashlib.sha256()
    for relative in ANALYZER_SOURCES:
        file_digest = hashlib.sha256((root / relative).read_bytes()).hexdigest()
        digest.update(f"{relative}\0{file_digest}\n".encode("utf-8"))
    return digest.hexdigest()


def nearest_rank(values: Sequence[float], numerator: int, denominator: int = 100) -> float:
    """Same rank rule as the Kotlin `PerformanceLatencyAggregator`: index ceil((n - 1) * p)."""
    if not values:
        raise ValueError("nearest_rank: no values")
    ordered = sorted(values)
    return ordered[((len(ordered) - 1) * numerator + denominator - 1) // denominator]


def latency_summary(durations_ns: Sequence[int]) -> dict[str, Any]:
    if not durations_ns:
        return {"count": 0, "p50_ms": None, "p95_ms": None, "p99_ms": None, "max_ms": None}
    to_ms = [value / NS_PER_MS for value in durations_ns]
    return {
        "count": len(to_ms),
        "p50_ms": nearest_rank(to_ms, 50), "p95_ms": nearest_rank(to_ms, 95), "p99_ms": nearest_rank(to_ms, 99),
        "max_ms": max(to_ms),
    }


def ols_slope(points: Sequence[tuple[float, float]]) -> float | None:
    if len(points) < MIN_POINTS_FOR_SLOPE:
        return None
    mean_x = statistics.fmean(x for x, _ in points)
    mean_y = statistics.fmean(y for _, y in points)
    spread = sum((x - mean_x) ** 2 for x, _ in points)
    if spread == 0:
        return None
    return sum((x - mean_x) * (y - mean_y) for x, y in points) / spread


class _Faults:
    """Integrity faults make the measurement untrustworthy; detected conditions are pipeline behaviour
    (drops, stalls, fallbacks, errors) that acceptance limits must explicitly tolerate or reject."""

    def __init__(self) -> None:
        self._counts: Counter[str] = Counter()

    def add(self, name: str, count: int = 1) -> None:
        if count > 0:
            self._counts[name] += count

    def integrity(self) -> list[dict[str, Any]]:
        return [{"fault": name, "count": count} for name, count in sorted(self._counts.items())
                if name not in DETECTED_CONDITIONS]

    def conditions(self) -> list[dict[str, Any]]:
        return [{"condition": name, "count": count} for name, count in sorted(self._counts.items())
                if name in DETECTED_CONDITIONS]


def _single_segment(stamps: Iterable[Stamp]) -> tuple[str, int] | None:
    keys = {(stamp.clock, stamp.epoch) for stamp in stamps}
    return next(iter(keys)) if len(keys) == 1 else None


def _rate_hz(stamps: Sequence[Stamp]) -> tuple[float | None, str | None]:
    if len(stamps) < MIN_POINTS_FOR_SLOPE:
        return None, "fewer_than_two_events"
    if _single_segment(stamps) is None:
        return None, "events_span_multiple_clock_domains_or_epochs"
    times = sorted(stamp.t_ns for stamp in stamps)
    span = times[-1] - times[0]
    if span <= 0:
        return None, "zero_time_span"
    return (len(times) - 1) * NS_PER_S / span, None


# ---------------------------------------------------------------------------------------------
# Frame accounting


def _frames(manifest: Mapping[str, Any], trace: Trace, faults: _Faults) -> dict[str, Any]:
    captured = sorted(seq for seq, stages in trace.stages.items() if "capture" in stages)
    known = set(trace.stages) | set(trace.outcomes)
    faults.add("event_without_capture", len(known - set(captured)))
    if captured:
        faults.add("sequence_gap", captured[-1] + 1 - len(captured))
    warmup = manifest["warmup_frames"]
    steady = [seq for seq in captured if seq >= warmup]
    outcomes = Counter()
    unaccounted = 0
    for seq in steady:
        outcome = trace.outcomes.get(seq)
        if outcome is None:
            unaccounted += 1
            continue
        outcomes[outcome.outcome] += 1
    for seq in captured:
        outcome = trace.outcomes.get(seq)
        stages = trace.stages[seq]
        if outcome is not None and outcome.outcome == "delivered":
            faults.add("missing_stage_event", sum(1 for stage in DELIVERED_REQUIRED_STAGES if stage not in stages))
        elif "consumer_receipt" in stages:
            faults.add("outcome_contradiction")
    faults.add("unaccounted_frames", unaccounted + sum(1 for seq in captured if seq < warmup and seq not in trace.outcomes))
    dropped = outcomes["dropped_before_submit"] + outcomes["dropped_in_queue"]
    faults.add("frame_drop", dropped + outcomes["superseded"])
    faults.add("processing_failure", outcomes["failed"])
    total = len(steady)
    counts = {
        "captured_frames": len(captured),
        "excluded_warmup_frames": len(captured) - total,
        "steady_captured_frames": total,
        "delivered": outcomes["delivered"],
        "dropped_before_submit": outcomes["dropped_before_submit"],
        "dropped_in_queue": outcomes["dropped_in_queue"],
        "superseded": outcomes["superseded"],
        "untracked": outcomes["untracked"],
        "failed": outcomes["failed"],
        "unaccounted": unaccounted,
    }
    for name in ("delivered", "untracked", "failed", "unaccounted"):
        counts[f"{name}_fraction"] = counts[name] / total if total else None
    counts["dropped_fraction"] = (dropped + outcomes["superseded"]) / total if total else None
    return {"captured": captured, "steady": steady, "counts": counts}


def _clock_checks(trace: Trace, captured: Sequence[int], faults: _Faults) -> None:
    last: dict[str, tuple[int, int]] = {}
    for seq in captured:
        stamp = trace.stages[seq]["capture"].stamp
        previous = last.get(stamp.clock)
        if previous is not None:
            if stamp.epoch < previous[0]:
                faults.add("stale_clock_epoch")
            elif stamp.epoch == previous[0] and stamp.t_ns <= previous[1]:
                faults.add("clock_regression")
        last[stamp.clock] = (stamp.epoch, stamp.t_ns)
        for event in trace.stages[seq].values():
            if event.stamp.clock == stamp.clock and event.stamp.epoch != stamp.epoch:
                faults.add("stale_clock_epoch")


def _stale_deliveries(trace: Trace, faults: _Faults) -> int:
    receipts = [(stages["consumer_receipt"].stamp, seq) for seq, stages in trace.stages.items()
                if "consumer_receipt" in stages]
    if not receipts:
        return 0
    if _single_segment(stamp for stamp, _ in receipts) is None:
        faults.add("stale_delivery_not_evaluable")
        return 0
    stale = 0
    newest = -1
    for _, seq in sorted(receipts, key=lambda item: (item[0].t_ns, item[1])):
        if seq < newest:
            stale += 1
        newest = max(newest, seq)
    faults.add("stale_delivery", stale)
    return stale


def _queue_checks(manifest: Mapping[str, Any], trace: Trace, steady: Sequence[int], faults: _Faults) -> dict[str, Any]:
    detection = manifest["detection"]
    sweep = []
    for seq, stages in trace.stages.items():
        if "submit" in stages and "inference_complete" in stages:
            try:
                interval_ns(stages["submit"].stamp, stages["inference_complete"].stamp)
            except IncomparableClocks:
                continue
            submit, done = stages["submit"].stamp, stages["inference_complete"].stamp
            sweep += [((submit.clock, submit.epoch, submit.t_ns, 1), 1), ((done.clock, done.epoch, done.t_ns, 0), -1)]
    depth = peak = 0
    for _, change in sorted(sweep):
        depth += change
        peak = max(peak, depth)
    if peak > detection["max_in_flight"]:
        faults.add("queue_depth_exceeded")
    threshold_ns = detection["queue_stall_threshold_ms"] * NS_PER_MS
    emits: dict[tuple[str, int], list[int]] = {}
    for stages in trace.stages.values():
        if "postprocess_emit" in stages:
            stamp = stages["postprocess_emit"].stamp
            emits.setdefault((stamp.clock, stamp.epoch), []).append(stamp.t_ns)
    for times in emits.values():
        times.sort()
    captures = [trace.stages[seq]["capture"].stamp for seq in steady]
    last_capture = {key: max(s.t_ns for s in captures if (s.clock, s.epoch) == key)
                    for key in {(s.clock, s.epoch) for s in captures}}
    stalls = not_evaluable = 0
    worst_ns = 0
    for capture in captures:
        times = emits.get((capture.clock, capture.epoch))
        if times is None:
            not_evaluable += 1
            continue
        index = bisect.bisect_left(times, capture.t_ns)
        horizon = times[index] if index < len(times) else last_capture[(capture.clock, capture.epoch)]
        wait = horizon - capture.t_ns
        if wait > threshold_ns:
            stalls += 1
            worst_ns = max(worst_ns, wait)
    faults.add("queue_stall", stalls)
    faults.add("queue_stall_not_evaluable", not_evaluable)
    return {
        "peak_in_flight": peak,
        "max_in_flight_declared": detection["max_in_flight"],
        "queue_stall_threshold_ms": detection["queue_stall_threshold_ms"],
        "stalled_captures": stalls,
        "worst_capture_to_next_output_ms": worst_ns / NS_PER_MS if stalls else None,
    }


def _counters(trace: Trace, captured: Sequence[int], faults: _Faults) -> dict[str, Any]:
    if trace.counters is None:
        faults.add("missing_footer")
        for name in COUNTERS:
            faults.add(f"missing_counter:{name}")
        return {name: None for name in COUNTERS}
    derived = {
        "captured_frames": len(captured),
        "submitted_frames": sum(1 for stages in trace.stages.values() if "submit" in stages),
        "inference_completions": sum(1 for stages in trace.stages.values() if "inference_complete" in stages),
        "emitted_outputs": sum(1 for stages in trace.stages.values() if "postprocess_emit" in stages),
        "consumer_receipts": sum(1 for stages in trace.stages.values() if "consumer_receipt" in stages),
    }
    reported = {}
    for name in COUNTERS:
        value = trace.counters.get(name)
        reported[name] = value
        if value is None:
            faults.add(f"missing_counter:{name}")
        elif name in derived and value != derived[name]:
            faults.add(f"counter_mismatch:{name}")
    platform_dropped = trace.counters.get("platform_dropped_frames")
    if platform_dropped:
        faults.add("frame_drop", platform_dropped)
    return reported


def _delegate(manifest: Mapping[str, Any], trace: Trace, faults: _Faults) -> dict[str, Any]:
    expected = manifest["delegate"]["expected_resolved"]
    observed = Counter(item.resolved_delegate for item in trace.outcomes.values() if item.resolved_delegate)
    mismatched = sum(count for name, count in observed.items() if name != expected)
    events = sum(1 for event in trace.lifecycle if event.kind == "delegate_fallback")
    faults.add("delegate_fallback", mismatched + events)
    return {
        "requested": manifest["delegate"]["requested"],
        "expected_resolved": expected,
        "fallback_policy": manifest["delegate"]["fallback_policy"],
        "observed_resolved": dict(sorted(observed.items())),
        "fallback_events": events,
    }


# ---------------------------------------------------------------------------------------------
# Latency, rates and lifecycle


def _intervals(trace: Trace, steady: Sequence[int], faults: _Faults) -> dict[str, Any]:
    delivered = [seq for seq in steady if seq in trace.outcomes and trace.outcomes[seq].outcome == "delivered"]
    result = {}
    for name, start, end in INTERVALS:
        durations, uncertainties, clocks = [], [], set()
        incomparable = negative = 0
        for seq in delivered:
            stages = trace.stages[seq]
            if start not in stages or end not in stages:
                continue
            first, second = stages[start].stamp, stages[end].stamp
            try:
                value = interval_ns(first, second)
            except IncomparableClocks:
                incomparable += 1
                continue
            if value < 0:
                negative += 1
                continue
            durations.append(value)
            uncertainties.append(first.uncertainty_ns + second.uncertainty_ns)
            clocks.add(first.clock)
        faults.add("clock_regression", negative)
        if durations:
            status = "measured"
        elif incomparable:
            status = "incomparable_clock_domains"
        else:
            status = "no_events"
        result[name] = {
            "status": status, "clock": sorted(clocks)[0] if len(clocks) == 1 else None,
            "incomparable_pairs": incomparable, "negative_pairs": negative,
            "max_uncertainty_ms": max(uncertainties) / NS_PER_MS if uncertainties else None,
            **latency_summary(durations),
        }
    return result


def _rates(trace: Trace, steady: Sequence[int]) -> dict[str, Any]:
    def stamps(stage: str, delivered_only: bool) -> list[Stamp]:
        out = []
        for seq in steady:
            outcome = trace.outcomes.get(seq)
            if delivered_only and (outcome is None or outcome.outcome != "delivered"):
                continue
            if stage in trace.stages[seq]:
                out.append(trace.stages[seq][stage].stamp)
        return out

    rates: dict[str, Any] = {}
    for name, stage, delivered_only in (
        ("capture_rate_hz", "capture", False),
        ("callback_result_rate_hz", "consumer_receipt", True),
        ("render_submit_rate_hz", "render_submit", True),
        ("display_present_rate_hz", "render_present", True),
    ):
        value, reason = _rate_hz(stamps(stage, delivered_only))
        rates[name] = value
        rates[f"{name.removesuffix('_hz')}_unavailable_reason"] = reason
    return rates


def _lifecycle(trace: Trace) -> dict[str, Any]:
    receipts: dict[tuple[str, int], list[int]] = {}
    for stages in trace.stages.values():
        if "consumer_receipt" in stages:
            stamp = stages["consumer_receipt"].stamp
            receipts.setdefault((stamp.clock, stamp.epoch), []).append(stamp.t_ns)
    for times in receipts.values():
        times.sort()
    groups: dict[str, dict[str, Any]] = {
        name: {"count": 0, "unresolved": 0, "not_comparable": 0, "durations": []}
        for name in ("startup", "resume", "recovery")
    }
    for event in trace.lifecycle:
        group = RECOVERY_TRIGGERS.get(event.kind)
        if group is None:
            continue
        entry = groups[group]
        entry["count"] += 1
        times = receipts.get((event.stamp.clock, event.stamp.epoch))
        if times is None:
            entry["not_comparable" if receipts else "unresolved"] += 1
            continue
        index = bisect.bisect_left(times, event.stamp.t_ns)
        if index == len(times):
            entry["unresolved"] += 1
        else:
            entry["durations"].append(times[index] - event.stamp.t_ns)
    out = {}
    for name, entry in groups.items():
        summary = latency_summary(entry.pop("durations"))
        out[name] = {**entry, "resolved": summary["count"], "p50_ms": summary["p50_ms"], "max_ms": summary["max_ms"]}
    out["scenario_events"] = dict(sorted(Counter(
        event.kind for event in trace.lifecycle if event.kind in SCENARIO_KINDS).items()))
    return out


def _resources(manifest: Mapping[str, Any], trace: Trace, faults: _Faults) -> None:
    required = manifest["telemetry"]["required_resource_fields"]
    if required and not trace.resources:
        faults.add("missing_resource_samples")
    for sample in trace.resources:
        for name in required:
            if sample.fields.get(name) is None:
                faults.add(f"missing_resource_field:{name}")
    errors = sum(1 for event in trace.lifecycle if event.kind in ("resource_error", "model_invalid"))
    faults.add("resource_error", errors)


def _windows(points: Sequence[tuple[int, float]]) -> list[float]:
    """Medians of up to TREND_WINDOWS equal time windows (empty windows are skipped)."""
    start, end = points[0][0], points[-1][0]
    span = max(end - start, 1)
    buckets: list[list[float]] = [[] for _ in range(TREND_WINDOWS)]
    for t_ns, value in points:
        buckets[min((t_ns - start) * TREND_WINDOWS // span, TREND_WINDOWS - 1)].append(value)
    return [statistics.median(bucket) for bucket in buckets if bucket]


def _sustained(manifest: Mapping[str, Any], trace: Trace, steady: Sequence[int]) -> dict[str, Any]:
    segment = _single_segment(sample.stamp for sample in trace.resources)
    captures = [trace.stages[seq]["capture"].stamp for seq in steady]
    capture_segment = _single_segment(captures)
    duration_ms = None
    if capture_segment is not None and len(captures) >= MIN_POINTS_FOR_SLOPE:
        duration_ms = (max(s.t_ns for s in captures) - min(s.t_ns for s in captures)) / NS_PER_MS
    out: dict[str, Any] = {"steady_duration_ms": duration_ms, "memory": {}, "thermal": None, "thermal_headroom": None}
    if segment is None:
        out["unavailable_reason"] = "no_resource_samples" if not trace.resources else "multiple_clock_segments"
        return out
    samples = sorted(trace.resources, key=lambda sample: sample.stamp.t_ns)
    if capture_segment == segment and captures:
        steady_start = min(s.t_ns for s in captures)
        samples = [sample for sample in samples if sample.stamp.t_ns >= steady_start] or samples
    for name in ("pss_kib", "rss_kib"):
        points = [(s.stamp.t_ns, float(s.fields[name])) for s in samples if s.fields.get(name) is not None]
        if not points:
            continue
        slope = ols_slope([(t / NS_PER_MIN, value) for t, value in points])
        out["memory"][name] = {
            "count": len(points), "first": points[0][1], "last": points[-1][1],
            "max": max(value for _, value in points), "slope_per_min": slope, "window_medians": _windows(points),
        }
    out["thermal"] = _thermal(manifest, samples)
    headroom = [float(s.fields["thermal_headroom"]) for s in samples if s.fields.get("thermal_headroom") is not None]
    out["thermal_headroom"] = {"max": max(headroom), "last": headroom[-1]} if headroom else None
    return out


def _thermal(manifest: Mapping[str, Any], samples: Sequence[Any]) -> dict[str, Any] | None:
    environment = manifest["environment"]
    scale = THERMAL_SCALES[environment["thermal_scale"]]
    levels = [(s.stamp.t_ns, s.fields["thermal_level"]) for s in samples if s.fields.get("thermal_level") is not None]
    if not scale or not levels:
        return None
    initial = environment["initial_thermal_level"]
    ordinals = [(t, scale.index(level)) for t, level in levels]
    peak = max(ordinal for _, ordinal in ordinals)
    escalation = next((t for t, ordinal in ordinals if ordinal > scale.index(initial)), None)
    return {
        "scale": environment["thermal_scale"], "initial": initial, "peak": scale[peak], "last": levels[-1][1],
        "escalated": escalation is not None,
        "first_escalation_after_ms": (escalation - levels[0][0]) / NS_PER_MS if escalation is not None else None,
    }


def _result_rate_windows(trace: Trace, steady: Sequence[int]) -> dict[str, Any] | None:
    stamps = [trace.stages[seq]["consumer_receipt"].stamp for seq in steady
              if seq in trace.outcomes and trace.outcomes[seq].outcome == "delivered"
              and "consumer_receipt" in trace.stages[seq]]
    if len(stamps) < MIN_POINTS_FOR_SLOPE or _single_segment(stamps) is None:
        return None
    times = sorted(stamp.t_ns for stamp in stamps)
    start, span = times[0], max(times[-1] - times[0], 1)
    counts = [0] * TREND_WINDOWS
    for t_ns in times:
        counts[min((t_ns - start) * TREND_WINDOWS // span, TREND_WINDOWS - 1)] += 1
    window_s = span / TREND_WINDOWS / NS_PER_S
    rates = [count / window_s for count in counts]
    return {
        "window_rates_hz": rates,
        "last_to_first_ratio": rates[-1] / rates[0] if rates[0] > 0 else None,
    }


# ---------------------------------------------------------------------------------------------
# Report


def analyze(manifest_bytes: bytes, trace_bytes: bytes, analysis_date: _dt.date,
            python_version: Sequence[int] = tuple(sys.version_info[:3])) -> dict[str, Any]:
    try:
        manifest = validate_run_manifest(load_json_bytes(manifest_bytes, "manifest"))
        trace = parse_trace(trace_bytes, manifest)
    except ProtocolError as error:
        raise PerformanceAnalysisError(str(error)) from error
    faults = _Faults()
    frames = _frames(manifest, trace, faults)
    _clock_checks(trace, frames["captured"], faults)
    stale = _stale_deliveries(trace, faults)
    queue = _queue_checks(manifest, trace, frames["steady"], faults)
    counters = _counters(trace, frames["captured"], faults)
    delegate = _delegate(manifest, trace, faults)
    _resources(manifest, trace, faults)
    intervals = _intervals(trace, frames["steady"], faults)
    rates = _rates(trace, frames["steady"])
    sustained = _sustained(manifest, trace, frames["steady"])
    sustained["result_rate_trend"] = _result_rate_windows(trace, frames["steady"])
    not_measured = list(NOT_RUN_ALWAYS)
    if rates["display_present_rate_hz"] is None:
        not_measured.append("display_present_rate: no comparable render_present events from a present source")
    if intervals["external_camera_to_display"]["status"] != "measured":
        not_measured.append("external_camera_to_display: no external measurement in this trace")
    integrity, conditions = faults.integrity(), faults.conditions()
    device = manifest["device"]
    return {
        "schema_version": REPORT_SCHEMA,
        "origin": "trace",
        "evidence_label": EVIDENCE_LABELS[manifest["data_class"]],
        "claim": CLAIM,
        "analysis_date": analysis_date.isoformat(),
        "identity": {key: manifest["identity"][key] for key in IDENTITY_FIELDS},
        "run": {
            "run_id": manifest["run_id"], "data_class": manifest["data_class"], "lane": manifest["lane"],
            "transport": manifest["transport"], "manifest_sha256": canonical_sha256(manifest),
            "trace_sha256": trace.sha256, "warmup_frames": manifest["warmup_frames"],
            "replay_source_manifest_sha256": (manifest["replay"] or {}).get("source_manifest_sha256"),
        },
        "device": {key: device[key] for key in ("platform", "manufacturer", "model", "os_version", "soc",
                                                "build_fingerprint_sha256")},
        "runtime": dict(manifest["runtime"]),
        "capture": dict(manifest["capture"]),
        "environment": dict(manifest["environment"]),
        "workload": dict(manifest["workload"]),
        "delegate": delegate,
        "counts": {**frames["counts"], "stale_deliveries": stale},
        "platform_counters": counters,
        "queue": queue,
        "rates": rates,
        "intervals": intervals,
        "lifecycle": _lifecycle(trace),
        "sustained": sustained,
        "integrity_faults": integrity,
        "detected_conditions": conditions,
        "not_measured": not_measured,
        "analyzer": {"sha256": analyzer_sha256(), "python": ".".join(str(p) for p in python_version)},
        "verdict": {
            "integrity_ok": not integrity,
            "conditions_detected": bool(conditions),
            "qualification": "NOT_QUALIFIED",
            "reason": "the analyzer never qualifies; apply owner-approved limits with performance_compare",
        },
    }


def write_atomic(path: Path, data: bytes) -> None:
    descriptor, temporary = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with os.fdopen(descriptor, "wb") as handle:
            handle.write(data)
        os.replace(temporary, path)
    except BaseException:
        os.unlink(temporary)
        raise


def report_bytes(report: Mapping[str, Any]) -> bytes:
    return (json.dumps(report, indent=2, sort_keys=True, allow_nan=False) + "\n").encode("utf-8")


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--trace", type=Path, required=True)
    parser.add_argument("--report-out", type=Path, required=True)
    parser.add_argument("--analysis-date", help="YYYY-MM-DD (default: today, UTC)")
    args = parser.parse_args(argv)
    try:
        today = (_dt.date.fromisoformat(args.analysis_date) if args.analysis_date
                 else _dt.datetime.now(_dt.timezone.utc).date())
    except ValueError:
        print("--analysis-date: expected YYYY-MM-DD", file=sys.stderr)
        return 2
    if args.report_out.resolve() in (args.manifest.resolve(), args.trace.resolve()):
        print("refused: --report-out must not overwrite an input", file=sys.stderr)
        return 1
    try:
        report = analyze(args.manifest.read_bytes(), args.trace.read_bytes(), today)
    except PerformanceAnalysisError as error:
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
