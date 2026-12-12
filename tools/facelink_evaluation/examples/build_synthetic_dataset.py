"""Regenerate the committed synthetic dry-run dataset for the draft face-quality protocol.

The traces are constructed square waves: no person, camera, model or recording is involved. The
manifest is bound to the canonical digest of `protocols/face-quality-protocol-v1.json`, so changing
the protocol requires rerunning this script (a unit test checks the committed bytes are current):

    python3 -m tools.facelink_evaluation.examples.build_synthetic_dataset
"""

from __future__ import annotations

import hashlib
import json
import random
import shutil
import sys
from pathlib import Path

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[3]))

from tools.facelink_evaluation.protocol import canonical_sha256, load_json_bytes  # noqa: E402

PACKAGE = Path(__file__).resolve().parents[1]
PROTOCOL = PACKAGE / "protocols" / "face-quality-protocol-v1.json"
OUTPUT = PACKAGE / "examples" / "synthetic_dataset"
SEED = 20261212
EVALUATION_PARTICIPANTS = 12
PILOT_PARTICIPANTS = 2
DURATION_MS = 3000
STEP_MS = 50
CLOCK_ID = "synthetic-monotonic-ms"
REFERENCE_LEVELS = (0.0, 1.0)
ESTIMATE_LEVELS = (0.1, 0.8)
PUFFS = ((500, 1300), (1800, 2500))
BLINKS = ((400, 550), (1200, 1350), (2200, 2350))
NEUTRAL_UNAVAILABLE = ((0, 300, "not_ready"), (1500, 2000, "missing"))
# Hand-placed deviations so the dry run exercises misses and false activations.
PUFF_MISS_PARTICIPANTS = (3, 7)
BLOWING_FALSE_ACTIVATION_PARTICIPANT = 5
NEUTRAL_FALSE_BLINK_PARTICIPANT = 2
RIGHT_BLINK_MISS_PARTICIPANT = 9


def _trace(events, levels, duration_ms, unavailable=()):
    low, high = levels
    samples = []
    for timestamp in range(0, duration_ms, STEP_MS):
        state = next((name for start, end, name in unavailable if start <= timestamp < end), "observed")
        if state != "observed":
            samples.append([timestamp, None, state])
            continue
        active = any(onset <= timestamp < offset for onset, offset in events)
        samples.append([timestamp, high if active else low, "observed"])
    return samples


def _shift(events, rng, choices):
    return tuple((onset + rng.choice(choices), offset + rng.choice(choices)) for onset, offset in events)


def _payload(channels, duration_ms):
    document = {
        "schema_version": "facelink-evaluation-take/1",
        "synthetic": True,
        "reference_clock_id": CLOCK_ID,
        "estimate_clock_id": CLOCK_ID,
        "reference_end_ms": duration_ms,
        "estimate_end_ms": duration_ms,
        "channels": channels,
    }
    return (json.dumps(document, separators=(",", ":"), sort_keys=True) + "\n").encode("utf-8")


def _pair(reference_events, estimate_events, duration_ms, unavailable=()):
    return {
        "reference": _trace(reference_events, REFERENCE_LEVELS, duration_ms),
        "estimate": _trace(estimate_events, ESTIMATE_LEVELS, duration_ms, unavailable),
    }


def _participant_payloads(index, rng, duration_ms):
    puffs = _shift(PUFFS, rng, (0, 50, 100))
    if index in PUFF_MISS_PARTICIPANTS:
        puffs = puffs[:1]
    blowing = ((1000, 1200),) if index == BLOWING_FALSE_ACTIVATION_PARTICIPANT else ()
    left = _shift(BLINKS, rng, (0, 50))
    right = _shift(BLINKS, rng, (0, 50))
    if index == RIGHT_BLINK_MISS_PARTICIPANT:
        right = (right[0], right[2])
    neutral_left = ((2500, 2600),) if index == NEUTRAL_FALSE_BLINK_PARTICIPANT else ()
    pair = lambda reference, estimate, unavailable=(): _pair(reference, estimate, duration_ms, unavailable)  # noqa: E731
    return {
        "cheek_puff": {"cheekPuff": pair(PUFFS, puffs)},
        "blowing": {"cheekPuff": pair((), blowing)},
        "blink": {"eyeBlinkLeft": pair(BLINKS, left), "eyeBlinkRight": pair(BLINKS, right)},
        "neutral": {
            "cheekPuff": pair((), (), NEUTRAL_UNAVAILABLE),
            "eyeBlinkLeft": pair((), neutral_left, NEUTRAL_UNAVAILABLE),
            "eyeBlinkRight": pair((), (), NEUTRAL_UNAVAILABLE),
        },
    }


def build() -> dict[str, bytes]:
    """Return {relative path: bytes} for the whole dataset folder."""
    protocol = load_json_bytes(PROTOCOL.read_bytes(), "protocol")
    rng = random.Random(SEED)
    files: dict[str, bytes] = {}
    sessions, takes = [], []

    def add(session_key, take_key, task_id, role, data):
        path = f"payloads/{take_key}.json"
        files[path] = data
        takes.append({
            "take_key": take_key, "session_key": session_key, "task_id": task_id, "role": role,
            "payload": path, "payload_sha256": hashlib.sha256(data).hexdigest(),
        })

    for index in range(EVALUATION_PARTICIPANTS):
        session = f"S-E{index:02d}"
        sessions.append({
            "session_key": session, "participant_key": f"P-E{index:02d}",
            "device_key": f"D-E{index % 3}", "split": "evaluation",
        })
        # Distinct take lengths keep every synthetic payload digest unique, as real recordings are.
        duration_ms = DURATION_MS + index * STEP_MS
        for task_id, channels in _participant_payloads(index, rng, duration_ms).items():
            add(session, f"T-E{index:02d}-{task_id}", task_id, "evaluation", _payload(channels, duration_ms))
        add(session, f"T-E{index:02d}-calibration", "cheek_puff", "calibration",
            _payload({"cheekPuff": _pair(PUFFS, (), duration_ms)}, duration_ms + 1))
    for index in range(PILOT_PARTICIPANTS):
        session = f"S-P{index:02d}"
        sessions.append({
            "session_key": session, "participant_key": f"P-P{index:02d}", "device_key": "D-P0", "split": "pilot",
        })
        duration_ms = DURATION_MS - (index + 1) * STEP_MS
        add(session, f"T-P{index:02d}-cheek_puff", "cheek_puff", "evaluation",
            _payload({"cheekPuff": _pair(PUFFS, _shift(PUFFS, rng, (0, 50)), duration_ms)}, duration_ms))

    manifest = {
        "schema_version": "facelink-evaluation-dataset/1",
        "dataset_id": "synthetic-square-wave-dry-run-v1",
        "data_class": "synthetic",
        "purpose": "independent_quality_evaluation",
        "protocol_sha256": canonical_sha256(protocol),
        "reference_source": "synthetic_construction",
        "authorization": {
            "authorization_ref": "synthetic:no-human-subjects",
            "consent_ref": "synthetic:no-consent-required",
            "consent_version": "synthetic-no-human-subjects-v1",
            "access_scope": "public synthetic fixture; contains no biometric data",
            "retention_until": "2027-12-11",
            "execution": "local_only",
        },
        "identity": {
            "sdk_source_commit": "synthetic-not-a-build",
            "model_sha256": "synthetic-no-model",
            "configuration_sha256": "synthetic-no-configuration",
            "preprocessing_id": "synthetic-none",
            "candidate_id": "synthetic-square-wave-estimator",
        },
        "sessions": sessions,
        "takes": takes,
    }
    files["manifest.json"] = (json.dumps(manifest, indent=2) + "\n").encode("utf-8")
    return files


def main() -> int:
    files = build()
    if OUTPUT.exists():
        shutil.rmtree(OUTPUT)
    for relative, data in files.items():
        target = OUTPUT / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    return 0


if __name__ == "__main__":
    sys.exit(main())
