"""Deterministic synthetic face-like RGBA sequence for the same-input replay harness (#1034).

SYNTHETIC. These pixels are a procedurally drawn cartoon, not a person and not a capture. They exist so
every arm of the replay harness can be handed byte-identical decoded frames whose hash anyone can
recompute; they say nothing about accuracy on human faces.

Pixels use only integer arithmetic (ellipse and box membership), so the bytes are identical on every
machine and in every language that implements the same formulas. Layout matches the capture module's
`RawFrameFormat`: straight RGBA_8888, row-major, top-left origin, no padding.

The motion script is known semantic motion: per frame, how open each eye and the mouth are, in integer
pixels. It is recorded in the input manifest as the third lane, separately from pixels and observations.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable, Sequence

PIXEL_FORMAT = "RGBA_8888"
BYTES_PER_PIXEL = 4
GENERATOR_ID = "facelink-synthetic-cartoon-face/1"

WIDTH = 128
HEIGHT = 128
FRAME_INTERVAL_MS = 33
OPAQUE = 255
FIXTURE_ID = "synthetic-cartoon-face-v1"
SESSION_ID = "synthetic-session-1"
SOURCE_CLOCK_ID = "synthetic-monotonic-ms"
EPOCH_ID = "1"
# Frames the synthetic source drops before admission: they keep their place on the timeline but carry no pixels.
DROPPED_FRAME_IDS = frozenset({10})

BACKGROUND = (58, 66, 74)
SKIN = (222, 176, 146)
SKIN_SHADE = (196, 146, 118)
HAIR = (52, 36, 28)
EYE_WHITE = (240, 240, 236)
IRIS = (40, 30, 26)
LID = (170, 122, 98)
BROW = (60, 42, 32)
LIP = (150, 60, 62)
MOUTH_INSIDE = (70, 18, 22)

FACE_CENTER = (64, 70)
FACE_AXES = (38, 50)
HAIR_CENTER = (64, 44)
HAIR_AXES = (42, 30)
LEFT_EYE_CENTER = (50, 62)  # Image-left; anatomical right of the drawn face (it faces the viewer).
RIGHT_EYE_CENTER = (78, 62)
EYE_HALF_WIDTH = 9
EYE_MAX_HALF_HEIGHT = 5
IRIS_HALF_SIZE = 3
BROW_HALF_WIDTH = 10
BROW_OFFSET_Y = 10
BROW_HALF_HEIGHT = 2
NOSE_CENTER = (64, 78)
NOSE_AXES = (5, 7)
MOUTH_CENTER = (64, 98)
MOUTH_HALF_WIDTH = 14
MOUTH_MAX_HALF_HEIGHT = 9
LIP_THICKNESS = 2


@dataclass(frozen=True)
class MotionStep:
    """Known semantic motion for one frame, in pixels of half-height (0 = closed)."""

    phase: str
    eye_open_left: int
    eye_open_right: int
    mouth_open: int


# Pre-roll, neutral hold, a blink, a mouth opening and a single image-left wink. Small on purpose.
MOTION_SCRIPT: tuple[MotionStep, ...] = (
    MotionStep("PRE_ROLL", 5, 5, 1),
    MotionStep("PRE_ROLL", 5, 5, 1),
    MotionStep("NEUTRAL", 5, 5, 1),
    MotionStep("NEUTRAL", 5, 5, 1),
    MotionStep("ACTED", 2, 2, 1),
    MotionStep("ACTED", 0, 0, 1),
    MotionStep("ACTED", 0, 0, 1),
    MotionStep("ACTED", 3, 3, 1),
    MotionStep("ACTED", 5, 5, 4),
    MotionStep("ACTED", 5, 5, 8),
    MotionStep("ACTED", 5, 5, 9),
    MotionStep("ACTED", 5, 5, 5),
    MotionStep("ACTED", 0, 5, 1),
    MotionStep("ACTED", 0, 5, 1),
    MotionStep("NEUTRAL", 5, 5, 1),
    MotionStep("NEUTRAL", 5, 5, 1),
)


def _in_ellipse(x: int, y: int, center: tuple[int, int], axes: tuple[int, int]) -> bool:
    a, b = axes
    if a <= 0 or b <= 0:
        return False
    dx, dy = x - center[0], y - center[1]
    return dx * dx * b * b + dy * dy * a * a <= a * a * b * b


def _in_box(x: int, y: int, center: tuple[int, int], half_width: int, half_height: int) -> bool:
    return abs(x - center[0]) <= half_width and abs(y - center[1]) <= half_height


def _eye_color(x: int, y: int, center: tuple[int, int], open_half_height: int) -> tuple[int, int, int] | None:
    if not _in_ellipse(x, y, center, (EYE_HALF_WIDTH, EYE_MAX_HALF_HEIGHT)):
        return None
    if not _in_ellipse(x, y, center, (EYE_HALF_WIDTH, open_half_height)):
        return LID
    if _in_box(x, y, center, IRIS_HALF_SIZE, IRIS_HALF_SIZE):
        return IRIS
    return EYE_WHITE


def _mouth_color(x: int, y: int, open_half_height: int) -> tuple[int, int, int] | None:
    outer = (MOUTH_HALF_WIDTH, open_half_height + LIP_THICKNESS)
    if not _in_ellipse(x, y, MOUTH_CENTER, outer):
        return None
    if _in_ellipse(x, y, MOUTH_CENTER, (MOUTH_HALF_WIDTH - LIP_THICKNESS, open_half_height)):
        return MOUTH_INSIDE
    return LIP


def _feature_color(x: int, y: int, step: MotionStep) -> tuple[int, int, int] | None:
    for center, open_half in ((LEFT_EYE_CENTER, step.eye_open_left), (RIGHT_EYE_CENTER, step.eye_open_right)):
        color = _eye_color(x, y, center, open_half)
        if color is not None:
            return color
        brow_center = (center[0], center[1] - BROW_OFFSET_Y)
        if _in_box(x, y, brow_center, BROW_HALF_WIDTH, BROW_HALF_HEIGHT):
            return BROW
    mouth = _mouth_color(x, y, step.mouth_open)
    if mouth is not None:
        return mouth
    if _in_ellipse(x, y, NOSE_CENTER, NOSE_AXES):
        return SKIN_SHADE
    return None


def _pixel(x: int, y: int, step: MotionStep) -> tuple[int, int, int]:
    if _in_ellipse(x, y, FACE_CENTER, FACE_AXES):
        feature = _feature_color(x, y, step)
        if feature is not None:
            return feature
        return SKIN if x < FACE_CENTER[0] + FACE_AXES[0] // 2 else SKIN_SHADE
    if _in_ellipse(x, y, HAIR_CENTER, HAIR_AXES):
        return HAIR
    return BACKGROUND


def render_frame(step: MotionStep) -> bytes:
    """One RGBA_8888 frame for a motion step."""
    data = bytearray(WIDTH * HEIGHT * BYTES_PER_PIXEL)
    offset = 0
    for y in range(HEIGHT):
        for x in range(WIDTH):
            r, g, b = _pixel(x, y, step)
            data[offset:offset + BYTES_PER_PIXEL] = bytes((r, g, b, OPAQUE))
            offset += BYTES_PER_PIXEL
    return bytes(data)


def render_sequence(script: Iterable[MotionStep] = MOTION_SCRIPT) -> list[bytes]:
    return [render_frame(step) for step in script]


def frame_sha256(frame: bytes) -> str:
    return hashlib.sha256(frame).hexdigest()


def build_manifest(frames_sha256: str, rendered: Sequence[bytes]) -> dict[str, Any]:
    """The facelink-same-input-replay/1 manifest for MOTION_SCRIPT; `rendered` has one frame per step."""
    frames, motion = [], []
    for index, (step, pixels) in enumerate(zip(MOTION_SCRIPT, rendered)):
        dropped = index in DROPPED_FRAME_IDS
        frames.append({
            "frame_id": str(index),
            "epoch_id": EPOCH_ID,
            "phase": step.phase,
            "source_timestamp_ms": str(index * FRAME_INTERVAL_MS),
            "arrival": "DROPPED_AT_SOURCE" if dropped else "ADMITTED",
            "decoded_sha256": None if dropped else frame_sha256(pixels),
        })
        motion.append({
            "frame_id": str(index),
            "eye_open_left_px": step.eye_open_left,
            "eye_open_right_px": step.eye_open_right,
            "mouth_open_px": step.mouth_open,
        })
    return {
        "schema_version": "facelink-same-input-replay/1",
        "fixture_id": FIXTURE_ID,
        "synthetic": True,
        "human_data": False,
        "source": {"kind": "SYNTHETIC_GENERATOR", "generator_id": GENERATOR_ID},
        "session_id": SESSION_ID,
        "source_clock_id": SOURCE_CLOCK_ID,
        "camera": {
            "width": WIDTH, "height": HEIGHT, "pixel_format": PIXEL_FORMAT, "orientation_degrees": 0,
            "mirrored": False, "transform": "IDENTITY",
        },
        "frames_sha256": frames_sha256,
        "frames": frames,
        "semantic_motion": motion,
    }


def admitted_frames_bytes(rendered: Sequence[bytes]) -> bytes:
    """The decoded frames file: admitted frames only, in timeline order, concatenated."""
    return b"".join(pixels for index, pixels in enumerate(rendered) if index not in DROPPED_FRAME_IDS)


def manifest_text(manifest: dict[str, Any]) -> str:
    return json.dumps(manifest, indent=2) + "\n"


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--frames-out", type=Path, required=True, help="write the decoded RGBA frames file here")
    parser.add_argument("--manifest-out", type=Path, help="write the manifest here")
    parser.add_argument("--check", type=Path, help="fail unless this committed manifest matches the regenerated one")
    args = parser.parse_args(argv)
    rendered = render_sequence()
    frames = admitted_frames_bytes(rendered)
    manifest = manifest_text(build_manifest(hashlib.sha256(frames).hexdigest(), rendered))
    if args.check is not None and args.check.read_text(encoding="utf-8") != manifest:
        print(f"{args.check}: does not match the regenerated synthetic manifest", file=sys.stderr)
        return 1
    args.frames_out.write_bytes(frames)
    if args.manifest_out is not None:
        args.manifest_out.write_text(manifest, encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
