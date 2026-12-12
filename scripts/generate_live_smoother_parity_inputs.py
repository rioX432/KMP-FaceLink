#!/usr/bin/env python3
"""Write the facelink-live-smoother-replay/1 inputs used for Kotlin/Rust live-smoother parity.

The inputs are deterministic, so rerunning this script reproduces the committed files byte for byte. Every fixture
replays the same operation timeline through a different `SmoothingConfig`, so each smoother sees:

- ~30 fps frames with timestamp jitter and coefficients that drift, jump and touch exactly 0 and 1;
- channels that drop out, return, and first appear mid-stream, and an empty frame;
- a repeated timestamp, a regressed timestamp, a 2 s gap and a 1 ms step;
- an explicit reset in the middle and a reset directly followed by another reset.

Coefficients are rounded to 4 decimals, so both implementations parse identical tokens.

Outputs, all under rust/crates/facelink-replay/tests/parity/:

- live_ema.input.jsonl: `SmoothingConfig.Ema(alpha = 0.35)`.
- live_kalman.input.jsonl: `SmoothingConfig.Kalman()` defaults (0.001, 0.1, no look-ahead).
- live_kalman_prediction.input.jsonl: Kalman with look-ahead, so projection and clamping run.
- live_one_euro_prediction.input.jsonl: One Euro with a prediction horizon.
- live_category_aware.input.jsonl: per-region One Euro whose nested prediction horizons must be ignored.

The Kotlin references (`*.kotlin.jsonl`) are written by the Kotlin `experimentalReplay` task, never by this script.
"""

from __future__ import annotations

import json
import random
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "rust/crates/facelink-replay/tests/parity"
SCHEMA_VERSION = "facelink-live-smoother-replay/1"
DECIMALS = 4
SEED = 1016
FRAME_MS = 33

# One channel per smoothing region, plus a second "other" channel that first appears mid-stream.
CHANNELS = ("jawOpen", "mouthSmileLeft", "eyeBlinkLeft", "browInnerUp", "cheekPuff", "noseSneerLeft")
LATE_CHANNEL = "tongueOut"


def one_euro(min_cutoff: float, beta: float, d_cutoff: float, prediction_ms: float) -> dict:
    return {"min_cutoff_hz": min_cutoff, "beta": beta, "d_cutoff_hz": d_cutoff, "prediction_ms": prediction_ms}


SMOOTHING = {
    "live_ema": {"type": "EMA", "alpha": 0.35},
    "live_kalman": {"type": "KALMAN", "process_noise": 0.001, "measurement_noise": 0.1, "prediction_frames": "0"},
    "live_kalman_prediction": {
        "type": "KALMAN", "process_noise": 0.02, "measurement_noise": 0.05, "prediction_frames": "3",
    },
    "live_one_euro_prediction": {"type": "ONE_EURO", **one_euro(1.7, 0.3, 1.1, 40.0)},
    "live_category_aware": {
        "type": "CATEGORY_AWARE",
        "categories": {
            "mouth": one_euro(3.0, 0.01, 1.0, 25.0),
            "eye": one_euro(2.0, 0.008, 1.2, 0.0),
            "brow": one_euro(1.0, 0.005, 0.9, 10.0),
            "cheek": one_euro(0.8, 0.5, 1.0, 0.0),
            "jaw": one_euro(1.5, 0.2, 1.3, 40.0),
            "other": one_euro(1.1, 0.007, 1.0, 5.0),
        },
    },
}


def timeline() -> list[dict]:
    """The shared operation list: frames and resets with contiguous sequences."""
    rng = random.Random(SEED)
    level = {name: rng.random() for name in CHANNELS + (LATE_CHANNEL,)}
    operations: list[dict] = []

    def frame(timestamp: int, present: tuple[str, ...]) -> None:
        values = {}
        for name in present:
            step = rng.uniform(-0.12, 0.12)
            if rng.random() < 0.08:
                step = rng.choice((-1.0, 1.0))  # a jump that saturates at 0 or 1
            level[name] = min(1.0, max(0.0, level[name] + step))
            values[name] = round(level[name], DECIMALS)
        operations.append(
            {"kind": "frame", "sequence": str(len(operations) + 1), "timestamp_ms": str(timestamp), "blend_shapes": values}
        )

    def reset() -> None:
        operations.append({"kind": "reset", "sequence": str(len(operations) + 1)})

    timestamp = 1000
    for index in range(24):
        present = tuple(name for name in CHANNELS if not (index % 7 == 3 and name in ("cheekPuff", "eyeBlinkLeft")))
        if index >= 12:
            present += (LATE_CHANNEL,)
        frame(timestamp, present)
        timestamp += FRAME_MS + rng.randint(-4, 4)
    last = int(operations[-1]["timestamp_ms"])
    frame(last - 10, CHANNELS)  # regressed timestamp
    frame(last - 10, CHANNELS)  # repeated timestamp
    frame(timestamp, CHANNELS)
    timestamp += FRAME_MS
    frame(timestamp, ())  # empty frame advances the clock
    timestamp += FRAME_MS
    frame(timestamp, CHANNELS[:3])
    timestamp += 2000  # long gap
    frame(timestamp, CHANNELS + (LATE_CHANNEL,))
    timestamp += 1  # 1 ms step
    frame(timestamp, CHANNELS + (LATE_CHANNEL,))
    reset()
    timestamp += FRAME_MS
    for _ in range(10):
        frame(timestamp, CHANNELS)
        timestamp += FRAME_MS + rng.randint(-4, 4)
    reset()
    reset()
    frame(timestamp - 500, CHANNELS[2:])  # after a reset an earlier timestamp is a first frame again
    for _ in range(8):
        timestamp += FRAME_MS
        frame(timestamp, CHANNELS + (LATE_CHANNEL,))
    return operations


def write(name: str, rows: list[dict]) -> None:
    text = "".join(json.dumps(row, separators=(",", ":")) + "\n" for row in rows)
    (OUT / name).write_text(text, encoding="utf-8")


def main() -> None:
    operations = timeline()
    for name, smoothing in SMOOTHING.items():
        header = {
            "kind": "header",
            "schema_version": SCHEMA_VERSION,
            "fixture_id": name.replace("_", "-"),
            "run_id": "live-smoother-run",
            "synthetic": True,
            "smoothing": smoothing,
        }
        write(f"{name}.input.jsonl", [header, *operations])


if __name__ == "__main__":
    main()
