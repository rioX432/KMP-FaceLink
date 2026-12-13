"""Constructed synthetic dataset /2 with known continuous truth and injectable candidate failures.

Nothing here is a recording. Truth is a closed-form trajectory per signal and task (simulator
geometry, labelled `synthetic_simulator_geometry`); the baseline and candidate estimates are that
truth delayed by their latency, plus a known per-participant bias and bounded deterministic noise.
The candidate is constructed to be better than the baseline, and `failure` replaces it with one of
the injected failure modes the evaluator must catch:

* `stale`: from mid-take on, the candidate repeats its last frame (old source timestamp);
* `left_right_swap`: the candidate's left and right eye signals are exchanged;
* `wink_leak`: during a wink the candidate also closes the other eye;
* `peak_attenuation`: candidate excursions from rest are scaled down;
* `missing`: the candidate drops a large share of samples;
* `delay`: the candidate's latency grows (not stale, but late).

Run as a module to write a dry-run dataset for the draft v2 protocol (never committed):

    python3 -m tools.facelink_evaluation.examples.build_synthetic_continuous_dataset build/synthetic-continuous
"""

from __future__ import annotations

import hashlib
import json
import random
import sys
from math import pi, sin
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from tools.facelink_evaluation.protocol import SYNTHETIC_TRUTH, canonical_sha256

PACKAGE = Path(__file__).resolve().parents[1]
DRAFT_V2 = PACKAGE / "protocols" / "face-quality-protocol-v2.json"
FAILURES = ("stale", "left_right_swap", "wink_leak", "peak_attenuation", "missing", "delay")
TAKE_MS = 2000
STEP_MS = 20
OCCLUSION_MS = (800, 1100)
EYE_OPEN_MM = 10.0
EYE_CLOSED_MM = 0.5
CLOSURES_MS = ((600, 760), (1300, 1460))
RAMP_MS = 40
REFERENCE_UNCERTAINTY = {"millimeter": 0.1, "degree": 0.5, "annotated_intensity_fraction": 0.05}
LATENCY_MS = {"baseline": 30, "candidate": 30}
DELAYED_LATENCY_MS = 150
BIAS = {"baseline": 0.6, "candidate": 0.1}
NOISE = {"baseline": 0.3, "candidate": 0.1}
ATTENUATION_SCALE = 0.4
MISSING_SHARE = 0.4
BASELINE_RECOVERY_MS = 100
CONDITIONS = {"lighting": ("bright", "dim"), "eyewear": ("none", "glasses")}
SYNTHETIC_AUTHORIZATION = {
    "authorization_ref": "synthetic:no-human-subjects",
    "consent_ref": "synthetic:no-human-subjects",
    "consent_version": "synthetic-no-human-subjects-v1",
    "access_scope": "synthetic evaluator mechanics only",
    "retention_until": "2027-12-01",
    "execution": "local_only",
}


def _trapezoid(t: float, start: float, end: float, low: float, high: float) -> float:
    if t <= start or t >= end:
        return high
    if t < start + RAMP_MS:
        return high - (high - low) * (t - start) / RAMP_MS
    if t > end - RAMP_MS:
        return low + (high - low) * (t - (end - RAMP_MS)) / RAMP_MS
    return low


def _eye(side: str, task: str, t: float) -> float:
    closes = task == "blink" or task == f"wink_{side}"
    if not closes:
        return EYE_OPEN_MM
    return min(_trapezoid(t, start, end, EYE_CLOSED_MM, EYE_OPEN_MM) for start, end in CLOSURES_MS)


def truth(signal: Mapping[str, Any], task: str, t: float) -> float:
    """Closed-form simulator truth of one signal for one task at time t (ms)."""
    quantity = signal["quantity"]
    if quantity == "eye_aperture":
        return _eye(signal["side"], task, t)
    if quantity == "lip_aperture":
        if task == "speaking":
            return 2.0 + 8.0 * max(0.0, sin(2 * pi * t / 500))
        return _trapezoid(t, 700, 1300, 2.0 + 15.0, 2.0) if task == "jaw_motion" else 2.0
    if quantity == "head_yaw":
        return 30.0 * max(0.0, sin(pi * (t - 500) / 1000)) if task == "head_turn" and 500 < t < 1500 else 0.0
    if quantity == "expression_intensity":
        return 0.8 - _trapezoid(t, 600, 1400, 0.0, 0.8) if task == "cheek_puff" else 0.0
    return 0.0


def _system_value(signal: Mapping[str, Any], task: str, t: float, system: str, failure: str | None,
                  rng: random.Random, bias: float) -> float:
    """The value a system reports for the frame captured at time t."""
    source_signal = signal
    if system == "candidate" and failure == "left_right_swap" and signal["quantity"] == "eye_aperture":
        source_signal = dict(signal, side="right" if signal["side"] == "left" else "left")
    value = truth(source_signal, task, t)
    if system == "candidate" and failure == "wink_leak" and task.startswith("wink_") \
            and signal["quantity"] == "eye_aperture":
        value = min(_eye("left", task, t), _eye("right", task, t))
    if system == "candidate" and failure == "peak_attenuation":
        rest = truth(signal, "neutral", t)
        value = rest + ATTENUATION_SCALE * (value - rest)
    scale = REFERENCE_UNCERTAINTY[signal["unit"]] / REFERENCE_UNCERTAINTY["millimeter"]
    return value + scale * (bias + rng.uniform(-NOISE[system], NOISE[system]))


def _estimate(signal: Mapping[str, Any], task: str, system: str, failure: str | None,
              rng: random.Random, bias: float) -> list[list[Any]]:
    latency = DELAYED_LATENCY_MS if system == "candidate" and failure == "delay" else LATENCY_MS[system]
    samples: list[list[Any]] = []
    held: list[Any] | None = None
    recovery_end = OCCLUSION_MS[1] + (BASELINE_RECOVERY_MS if system == "baseline" else 0)
    for t in range(0, TAKE_MS, STEP_MS):
        source = t - latency
        if source < 0:
            samples.append([t, None, "not_ready", None])
            continue
        if task == "occlusion_recovery" and OCCLUSION_MS[0] <= source < recovery_end:
            samples.append([t, None, "no_face", None])
            continue
        if system == "candidate" and failure == "missing" and rng.random() < MISSING_SHARE:
            samples.append([t, None, "missing", None])
            continue
        if system == "candidate" and failure == "stale" and t >= TAKE_MS // 2 and held is not None:
            samples.append([t, held[1], "observed", held[3]])
            continue
        sample = [t, round(_system_value(signal, task, source, system, failure, rng, bias), 6), "observed", source]
        held = sample
        samples.append(sample)
    return samples


def _reference(signal: Mapping[str, Any], task: str) -> list[list[Any]]:
    uncertainty = REFERENCE_UNCERTAINTY[signal["unit"]]
    samples = []
    for t in range(0, TAKE_MS, STEP_MS):
        if task == "occlusion_recovery" and OCCLUSION_MS[0] <= t < OCCLUSION_MS[1]:
            samples.append([t, None, "occluded", None])
        else:
            samples.append([t, round(truth(signal, task, t), 6), "valid", uncertainty])
    return samples


def take_payload(signals: Sequence[Mapping[str, Any]], task: str, participant: int, take_index: int,
                 failure: str | None, seed: int) -> dict[str, Any]:
    payload_signals = {}
    for signal in signals:
        systems = {}
        for system in ("candidate", "baseline"):
            rng = random.Random(f"{seed}:{participant}:{take_index}:{signal['id']}:{system}")
            bias = BIAS[system] * (1.0 + 0.1 * (participant % 3))
            systems[system] = {"unit": signal["unit"],
                               "samples": _estimate(signal, task, system, failure, rng, bias)}
        payload_signals[signal["id"]] = {
            "reference": {"unit": signal["unit"], "truth_source": SYNTHETIC_TRUTH, "annotators": 0,
                          "samples": _reference(signal, task)},
            "systems": systems,
        }
    return {"schema_version": "facelink-evaluation-continuous-take/1", "synthetic": True,
            "reference_clock_id": "synthetic-clock", "estimate_clock_id": "synthetic-clock",
            "signals": payload_signals}


def _identity(protocol: Mapping[str, Any], name: str) -> dict[str, str]:
    return {field: f"synthetic-{name}-{field}" for field in protocol["identity_fields"]}


def build(
    protocol: Mapping[str, Any], *, participants: int = 24, modalities: Sequence[str] = ("rgb",),
    partition: str = "locked_qualification", tasks: Sequence[str] = ("blink", "wink_left", "wink_right",
                                                                     "occlusion_recovery"),
    failure: str | None = None, seed: int = 20261213, enrollment: bool = True,
    session_hook: Callable[[dict[str, Any]], None] | None = None,
) -> dict[str, bytes]:
    """Return {relative path: bytes} for a manifest and its payloads (written by `write`)."""
    if failure is not None and failure not in FAILURES:
        raise ValueError(f"unknown failure {failure!r}")
    files: dict[str, bytes] = {}
    sessions, takes, labels = [], [], []
    condition_keys = protocol["strata"]["condition_keys"]
    for modality in modalities:
        for index in range(participants):
            participant = f"P-{modality}-{index:03d}"
            labels_for = {key: CONDITIONS[key][(index >> position) % 2] for position, key in enumerate(condition_keys)}
            session = {"session_key": f"S-{participant}", "participant_key": participant,
                       "device_key": f"D-{participant}", "partition": partition, "sensor_modality": modality,
                       "conditions": labels_for}
            if session_hook:
                session_hook(session)
            sessions.append(session)
            plan = [(session["session_key"], task, "evaluation") for task in tasks]
            plan.append((session["session_key"], "neutral", "calibration"))
            if enrollment:
                enrollment_session = dict(session, session_key=f"S-{participant}-enrollment")
                sessions.append(enrollment_session)
                plan.append((enrollment_session["session_key"], "neutral", "enrollment"))
            for session_key, task, role in plan:
                take_index = len(takes)
                signals = [signal for signal in protocol["signals"] if task in signal["tasks"]]
                payload = take_payload(signals, task, index, take_index, failure, seed)
                data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
                name = f"payloads/{participant}-{take_index:04d}-{task}.json"
                files[name] = data
                labels.append({name: [payload["signals"][s["id"]]["reference"] for s in signals]})
                takes.append({"take_key": f"T-{participant}-{take_index:04d}", "session_key": session_key,
                              "task_id": task, "role": role, "payload": name,
                              "payload_sha256": hashlib.sha256(data).hexdigest()})
    manifest = {
        "schema_version": "facelink-evaluation-dataset/2", "dataset_id": "synthetic-continuous-dry-run",
        "data_class": "synthetic", "purpose": "independent_quality_evaluation",
        "protocol_sha256": canonical_sha256(protocol), "label_set_sha256": canonical_sha256(labels),
        "authorization": dict(SYNTHETIC_AUTHORIZATION),
        "systems": {"candidate": _identity(protocol, "candidate"), "baseline": _identity(protocol, "baseline")},
        "sessions": sessions, "takes": takes,
    }
    files["manifest.json"] = (json.dumps(manifest, indent=2) + "\n").encode("utf-8")
    return files


def write(folder: Path, files: Mapping[str, bytes]) -> Path:
    for relative, data in files.items():
        target = folder / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    return folder / "manifest.json"


def main(argv: Sequence[str] | None = None) -> int:
    args = list(sys.argv[1:] if argv is None else argv)
    if len(args) not in (1, 2) or (len(args) == 2 and args[1] not in FAILURES):
        print(f"usage: build_synthetic_continuous_dataset OUTPUT_DIR [{'|'.join(FAILURES)}]", file=sys.stderr)
        return 2
    protocol = json.loads(DRAFT_V2.read_text())
    files = build(protocol, partition="dev", failure=args[1] if len(args) == 2 else None)
    print(write(Path(args[0]), files))
    return 0


if __name__ == "__main__":
    sys.exit(main())
