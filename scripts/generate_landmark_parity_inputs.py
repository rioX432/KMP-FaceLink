#!/usr/bin/env python3
"""Write the LANDMARK_SYNTHETIC replay inputs used for Kotlin/Rust aperture parity.

The inputs are deterministic, so rerunning this script reproduces the committed files byte for byte. Each frame and
fit sample carries 478 landmarks (the verified Face Landmarker topology). Every point gets a fixed pseudo-random
position, then the eyelid and inner-lip points the aperture reader uses are placed so that the aperture equals the
intended pixel ratio. Coordinates are rounded to 6 decimals, so both implementations parse identical tokens.

Outputs, all under rust/crates/facelink-replay/tests/parity/:

- aperture_calibration.input.jsonl: verified model, MEDIAPIPE_APERTURE calibration with routes on all three aperture
  channels, and frames that reach READY, count mismatch, out-of-image, sub-pixel width, the evaluation window edges,
  no-face, malformed no-face and INVALID_GEOMETRY.
- aperture_estimator_source.input.jsonl: unknown model hash and mirroring with ESTIMATOR calibration, so the
  MediaPipe-epoch path runs without the aperture contract.
- aperture_unverified_model.reject.input.jsonl and aperture_mirrored.reject.input.jsonl: MEDIAPIPE_APERTURE
  calibration that the model contract refuses, which both implementations must reject with no output.

The Kotlin references (`*.kotlin.jsonl`) are written by the Kotlin `experimentalReplay` task, never by this script.
"""

from __future__ import annotations

import json
import random
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "rust/crates/facelink-replay/tests/parity"
VERIFIED_HASH = "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff"
LANDMARK_COUNT = 478
WIDTH, HEIGHT = 640, 480
DECIMALS = 6

LIP_CORNERS = (61, 291)
LIP_GAP = (13, 14)
LEFT_EYE_CORNERS = (263, 362)
LEFT_EYE_GAPS = ((387, 373), (385, 380))
RIGHT_EYE_CORNERS = (33, 133)
RIGHT_EYE_GAPS = ((160, 144), (158, 153))

CONTEXT = {
    "source_session_id": "landmark-session",
    "epoch_id": "1",
    "source_processing_revision": "0",
    "source_configuration_id": "landmark-cfg",
}
EYE_PARAMS = {"min_cutoff_hz": 1.1, "beta": 0.05, "d_cutoff_hz": 1.1, "prediction_ms": 0.0}


def r(value: float) -> float:
    return round(value, DECIMALS)


def base_face(seed: int) -> list[list[float]]:
    rng = random.Random(seed)
    # Background points only fill the topology; 3 decimals keep the files small.
    return [[round(rng.uniform(0.3, 0.7), 3), round(rng.uniform(0.3, 0.7), 3)] for _ in range(LANDMARK_COUNT)]


def place_horizontal(points, corners, centre_x, centre_y, width_px):
    half = width_px / WIDTH / 2
    points[corners[0]] = [r(centre_x - half), r(centre_y)]
    points[corners[1]] = [r(centre_x + half), r(centre_y)]


def place_vertical(points, pair, centre_x, centre_y, gap_px):
    half = gap_px / HEIGHT / 2
    points[pair[0]] = [r(centre_x), r(centre_y - half)]
    points[pair[1]] = [r(centre_x), r(centre_y + half)]


def face(seed: int, lip_gap: float, left_gap: float, right_gap: float, lip_width: float = 64.0):
    """Landmarks whose apertures are lip_gap/lip_width and -(gap)/30 px for each eye."""
    points = base_face(seed)
    place_horizontal(points, LIP_CORNERS, 0.5, 0.65, lip_width)
    place_vertical(points, LIP_GAP, 0.5, 0.65, lip_gap)
    place_horizontal(points, LEFT_EYE_CORNERS, 0.6, 0.42, 30.0)
    place_vertical(points, LEFT_EYE_GAPS[0], 0.595, 0.42, left_gap)
    place_vertical(points, LEFT_EYE_GAPS[1], 0.605, 0.42, left_gap * 0.9)
    place_horizontal(points, RIGHT_EYE_CORNERS, 0.4, 0.42, 30.0)
    place_vertical(points, RIGHT_EYE_GAPS[0], 0.395, 0.42, right_gap)
    place_vertical(points, RIGHT_EYE_GAPS[1], 0.405, 0.42, right_gap * 1.1)
    return points


def shapes(jaw: float, left: float, right: float) -> dict[str, float]:
    return {"jawOpen": r(jaw), "eyeBlinkLeft": r(left), "eyeBlinkRight": r(right)}


def sample(timestamp: int, seed: int, lip: float, left: float, right: float):
    return {
        "timestamp_ms": str(timestamp),
        "values": shapes(lip / 80, 1 - left / 12, 1 - right / 12),
        "landmarks": face(seed, lip, left, right),
    }


def calibration(source: str) -> dict:
    neutral = [sample(10 + i, 100 + i, 4.0 + 0.3 * i, 10.0 + 0.2 * i, 9.5 + 0.1 * i) for i in range(6)]
    jaw = [sample(40 + i, 200 + i, 30.0 + 1.5 * i, 10.0, 9.5) for i in range(6)]
    left = [sample(60 + i, 300 + i, 4.0, 1.5 + 0.2 * i, 9.5) for i in range(6)]
    right = [sample(80 + i, 400 + i, 4.0, 10.0, 1.2 + 0.25 * i) for i in range(6)]
    return {
        "profile_tag": "landmark-profile",
        "binding": CONTEXT,
        "enrollment_binding": "landmark-enrollment",
        "preprocessing_id": "landmark-preprocessing",
        "expires_at_ms": "2000",
        "source": source,
        "neutral_take": neutral,
        "activation_takes": {"jawOpen": jaw, "eyeBlinkLeft": left, "eyeBlinkRight": right},
    }


def header(fixture_id: str, estimator: dict, processing: dict) -> dict:
    return {
        "kind": "header",
        "schema_version": "facelink-observation-replay/1",
        "fixture_id": fixture_id,
        "run_id": f"{fixture_id}-run",
        "synthetic": True,
        "input_kind": "LANDMARK_SYNTHETIC",
        "source_clock_id": "fixture-monotonic-ms",
        "estimator": estimator,
        "processing": processing,
    }


def estimator(model_sha256, mirrored) -> dict:
    return {
        "family": "MEDIAPIPE",
        "model_sha256": model_sha256,
        "mirrored_before_inference": mirrored,
        "input_width": str(WIDTH),
        "input_height": str(HEIGHT),
    }


def processing(mode: str, algorithm: str, routes: dict, source: str) -> dict:
    return {
        "configuration_id": f"landmark-{source.lower()}-config",
        "mode": mode,
        "temporal": {
            "algorithm": algorithm,
            "one_euro": EYE_PARAMS,
            "categories": {name: EYE_PARAMS for name in ("mouth", "eye", "brow", "cheek", "jaw", "other")},
            "reset_gap_ms": "250",
        },
        "selection_routes": routes,
        "calibration": calibration(source),
    }


def frame(sequence, timestamp, *, tracking=True, landmarks=None, values=None, width=WIDTH, height=HEIGHT):
    return {
        "kind": "frame",
        "observation_sequence": str(sequence),
        "context": CONTEXT,
        "timestamp_ms": str(timestamp),
        "is_tracking": tracking,
        "blend_shapes": values if values is not None else {},
        "landmarks": landmarks if landmarks is not None else [],
        "source_image_width": str(width),
        "source_image_height": str(height),
    }


def tracked(sequence, timestamp, seed, lip, left, right, **overrides):
    points = overrides.pop("landmarks", None) or face(seed, lip, left, right)
    return frame(
        sequence,
        timestamp,
        landmarks=points,
        values=shapes(lip / 80, 1 - left / 12, 1 - right / 12),
        **overrides,
    )


def aperture_frames() -> list[dict]:
    rows = []

    def add(builder, *args, **kwargs):
        rows.append(builder(len(rows) + 1, *args, **kwargs))

    # The last enrollment sample is at 85, so 85 itself is outside evaluation.
    add(tracked, 85, 1, 5.0, 10.0, 9.0)
    for step in range(8):
        add(tracked, 100 + 33 * step, 10 + step, 5.0 + 4.0 * step, 10.0 - 1.1 * step, 9.0 - 0.9 * step)
    short = face(30, 20.0, 5.0, 5.0)[:-1]
    add(tracked, 400, 30, 20.0, 5.0, 5.0, landmarks=short)
    outside = face(31, 20.0, 5.0, 5.0)
    outside[LIP_GAP[0]] = [1.2, outside[LIP_GAP[0]][1]]
    outside[RIGHT_EYE_GAPS[1][1]] = [outside[RIGHT_EYE_GAPS[1][1]][0], -0.1]
    add(tracked, 433, 31, 20.0, 5.0, 5.0, landmarks=outside)
    narrow = face(32, 20.0, 5.0, 5.0, lip_width=0.5)
    add(tracked, 466, 32, 20.0, 5.0, 5.0, landmarks=narrow)
    add(frame, 500, tracking=False)
    add(frame, 533, tracking=False, landmarks=face(33, 10.0, 10.0, 10.0))
    add(tracked, 566, 34, 12.0, 8.0, 7.0)
    add(tracked, 600, 35, 12.0, 8.0, 7.0, width=320)
    add(tracked, 633, 36, 16.0, 6.0, 6.5)
    add(tracked, 2000, 37, 16.0, 6.0, 6.5)
    return rows


def write(name: str, rows: list[dict]) -> None:
    text = "".join(json.dumps(row, separators=(",", ":")) + "\n" for row in rows)
    (OUT / name).write_text(text, encoding="utf-8")


def main() -> None:
    routes = {
        "jawOpen": {
            "producer_id": "personal-calibration:mediapipe-aperture:jawOpen",
            "mode": "REPLACE",
            "alternative_weight": 1.0,
        },
        "eyeBlinkLeft": {
            "producer_id": "personal-calibration:mediapipe-aperture:eyeBlinkLeft",
            "mode": "MAX_WITH_ESTIMATOR",
            "alternative_weight": 1.0,
        },
        "eyeBlinkRight": {
            "producer_id": "personal-calibration:mediapipe-aperture:eyeBlinkRight",
            "mode": "WEIGHTED_WITH_ESTIMATOR",
            "alternative_weight": 0.6,
        },
    }
    verified = estimator(VERIFIED_HASH, False)
    aperture = processing("SELECTED", "TIMESTAMP_CATEGORY_V1", routes, "MEDIAPIPE_APERTURE")
    write(
        "aperture_calibration.input.jsonl",
        [header("aperture-calibration", verified, aperture), *aperture_frames()],
    )
    estimator_routes = {
        "jawOpen": {
            "producer_id": "personal-calibration:estimator-neutral:jawOpen",
            "mode": "REPLACE",
            "alternative_weight": 1.0,
        }
    }
    estimator_source = processing("SHADOW", "NONE", estimator_routes, "ESTIMATOR")
    write(
        "aperture_estimator_source.input.jsonl",
        [header("aperture-estimator-source", estimator(None, None), estimator_source), *aperture_frames()],
    )
    for name, model in (
        ("aperture_unverified_model", estimator("0" * 64, False)),
        ("aperture_mirrored", estimator(VERIFIED_HASH, True)),
    ):
        rows = [header(name.replace("_", "-"), model, aperture), *aperture_frames()[:3]]
        write(f"{name}.reject.input.jsonl", rows)


if __name__ == "__main__":
    main()
