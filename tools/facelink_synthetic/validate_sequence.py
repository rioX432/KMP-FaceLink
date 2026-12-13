"""Validate a `facelink-synthetic-rgbd-sequence/1` fixture folder against its stored bytes.

Checks run in this order and the first failure stops validation, naming its check:

1. `schema` / `axes` / `units` / `rights` / `separation`: manifest structure (sequence_contract).
2. `hash`: every payload's size and SHA-256 match the manifest; optional recipe binding.
3. `time`: frame indices, exact frame timestamps from the declared FPS, phase codes, payload sizes.
4. `extrinsics`: depth is registered to RGB (identity), the world pose is a rigid transform.
5. `units`: every labelled point and head translation sits in the working range in metres.
6. `projection`: stored 2D points equal the projection of the 3D points through the intrinsics,
   crop and mirror.
7. `side`: points named left/right lie on that side of the head frame given the head pose.
8. `visibility` / `depth_registration`: visible points agree with the registered depth map and the
   subject segmentation; occluded points have a surface clearly in front of them.
9. `measures`: stored distances equal the distance between the stored points.
10. `rigidity`: points declared rigid keep their head-frame coordinates across frames.
11. `events`: the stored event intervals equal the ones re-derived from geometry and visibility.

Usage (from the repository root):

    python3 -m tools.facelink_synthetic.validate_sequence <fixture-dir> [--recipe <recipe.json>]
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.facelink_evaluation.protocol import canonical_sha256  # noqa: E402
from tools.facelink_synthetic import geometry  # noqa: E402
from tools.facelink_synthetic.sequence_contract import (  # noqa: E402
    BYTES_PER_PIXEL,
    DEPTH_BYTES_PER_PIXEL,
    DEPTH_INVALID_VALUE,
    NANOS_PER_MILLI,
    PHASE_CODES,
    SEGMENTATION_CLASSES,
    SyntheticFixtureError,
    capture_timestamp_ns,
    derive_events,
    fail,
    load_json,
    parse_jsonl,
    phase_by_frame,
    validate_label_record,
    validate_manifest,
    validate_rig_record,
)

# Stored projections are rounded to 1e-4 px from the stored (rounded) 3D points.
PROJECTION_TOLERANCE_PX = 1e-3
# Stored distances are rounded to 1e-6 m from the stored (rounded) 3D points.
MEASURE_TOLERANCE_M = 1e-6
# Stored points are rounded to 1e-6 m; rigid points may drift only by that rounding.
RIGIDITY_TOLERANCE_M = 1e-5
QUATERNION_NORM_TOLERANCE = 1e-6
RIGID_MATRIX_TOLERANCE = 1e-9
# Plausible camera-to-subject distances for a face-tracking camera, in metres. A value outside this
# range is far more likely a unit error (millimetres or centimetres written as metres) than a scene.
WORKING_RANGE_M = (0.1, 3.0)
# A sided point must be at least this far from the head's mid-sagittal plane to be judged.
SIDE_MARGIN_M = 0.002
# Depth registration: the point's Z must lie within the range spanned by the valid subject samples
# of the 2x2 pixel neighbourhood around its projection, widened by half a depth step for
# quantization plus this slack for surface curvature inside one pixel footprint.
DEPTH_CURVATURE_SLACK_M = 0.001
# An occluded point needs a surface at least this much closer to the camera at its pixel.
OCCLUSION_MARGIN_M = 0.01
# At most this fraction of visible point samples may be unverifiable (silhouette edge or dropout),
# so a fixture cannot pass by keeping its labelled points away from valid depth.
MAX_UNVERIFIABLE_VISIBLE_FRACTION = 0.1


@dataclass(frozen=True)
class ValidationReport:
    fixture_id: str
    frame_count: int
    point_samples: int
    visible_depth_verified: int
    visible_depth_unverifiable: int
    occluded_verified: int
    out_of_frame: int
    events: int
    censored_events: int


@dataclass(frozen=True)
class _Frames:
    width: int
    height: int
    depth: bytes
    segmentation: bytes
    unit_m: float

    def depth_m(self, frame: int, column: int, row: int) -> float | None:
        offset = ((frame * self.height + row) * self.width + column) * DEPTH_BYTES_PER_PIXEL
        raw = self.depth[offset] | (self.depth[offset + 1] << 8)
        return None if raw == DEPTH_INVALID_VALUE else raw * self.unit_m

    def segment(self, frame: int, column: int, row: int) -> int:
        return self.segmentation[(frame * self.height + row) * self.width + column]


def _read_payloads(directory: Path, manifest: Mapping[str, Any]) -> dict[str, bytes]:
    payloads = {}
    for name, entry in manifest["payloads"].items():
        path = directory / entry["path"]
        if not path.is_file():
            raise fail("hash", f"payloads.{name}: {entry['path']} is missing")
        data = path.read_bytes()
        if len(data) != entry["bytes"]:
            raise fail("hash", f"payloads.{name}: {len(data)} bytes on disk, manifest says {entry['bytes']}")
        if hashlib.sha256(data).hexdigest() != entry["sha256"]:
            raise fail("hash", f"payloads.{name}: SHA-256 does not match the manifest")
        payloads[name] = data
    return payloads


def _check_sizes(manifest: Mapping[str, Any], payloads: Mapping[str, bytes]) -> None:
    crop = manifest["image"]["crop"]
    pixels = crop["width"] * crop["height"] * manifest["timeline"]["frame_count"]
    expected = {"rgb": pixels * BYTES_PER_PIXEL, "depth": pixels * DEPTH_BYTES_PER_PIXEL, "segmentation": pixels}
    for name, size in expected.items():
        if len(payloads[name]) != size:
            raise fail("time", f"payloads.{name}: {len(payloads[name])} bytes do not hold frame_count frames")
    codes = set(SEGMENTATION_CLASSES.values())
    if any(code not in codes for code in set(payloads["segmentation"])):
        raise fail("schema", "payloads.segmentation: unknown class code")


def _check_time(manifest: Mapping[str, Any], labels: Sequence[Mapping[str, Any]], rigs: Sequence[Any]) -> None:
    timeline = manifest["timeline"]
    if len(labels) != timeline["frame_count"] or len(rigs) != timeline["frame_count"]:
        raise fail("time", "labels and rig controls must hold exactly frame_count records")
    phases = phase_by_frame(timeline)
    for index, (record, rig) in enumerate(zip(labels, rigs)):
        expected_ns = capture_timestamp_ns(timeline, index)
        if record["frame_index"] != index or rig["frame_index"] != index:
            raise fail("time", f"frame {index}: frame_index out of sequence")
        if record["capture_timestamp_ns"] != expected_ns:
            raise fail("time", f"frame {index}: capture_timestamp_ns {record['capture_timestamp_ns']} != {expected_ns}")
        if record["inference_timestamp_ms"] != expected_ns // NANOS_PER_MILLI:
            raise fail("time", f"frame {index}: inference_timestamp_ms is not capture time in milliseconds")
        if record["phase_code"] != PHASE_CODES[phases[index]]:
            raise fail("time", f"frame {index}: phase_code does not match the declared timeline")


def _check_extrinsics(manifest: Mapping[str, Any]) -> None:
    extrinsics = manifest["extrinsics"]
    if tuple(map(tuple, extrinsics["rgb_from_depth"])) != geometry.IDENTITY_4X4:
        raise fail("extrinsics", "rgb_from_depth: registered depth must use the identity transform")
    if not geometry.is_rigid_matrix(extrinsics["world_from_camera"], RIGID_MATRIX_TOLERANCE):
        raise fail("extrinsics", "world_from_camera: not a rigid right-handed transform")


def _camera(manifest: Mapping[str, Any]) -> tuple[geometry.Intrinsics, geometry.ImageWindow]:
    camera, image = manifest["camera"], manifest["image"]
    crop = image["crop"]
    return (
        geometry.Intrinsics(camera["fx"], camera["fy"], camera["cx"], camera["cy"]),
        geometry.ImageWindow(crop["x"], crop["y"], crop["width"], crop["height"], image["mirrored"]),
    )


def _check_units(index: int, record: Mapping[str, Any]) -> None:
    low, high = WORKING_RANGE_M
    pose = record["head_pose"]
    if abs(sum(component * component for component in pose["rotation_wxyz"]) - 1.0) > QUATERNION_NORM_TOLERANCE:
        raise fail("units", f"frame {index}: head_pose.rotation_wxyz is not a unit quaternion")
    if not low <= pose["translation_m"][2] <= high:
        raise fail("units", f"frame {index}: head translation Z {pose['translation_m'][2]} m is out of working range")
    for name, point in record["points"].items():
        if not low <= point["camera_m"][2] <= high:
            raise fail("units", f"frame {index}: {name} Z {point['camera_m'][2]} m is outside the working range")


def _check_projection(index: int, record: Mapping[str, Any], intrinsics: geometry.Intrinsics,
                      window: geometry.ImageWindow) -> None:
    for name, point in record["points"].items():
        u, v = geometry.project_stored(intrinsics, window, point["camera_m"])
        if abs(u - point["image_px"][0]) > PROJECTION_TOLERANCE_PX or (
            abs(v - point["image_px"][1]) > PROJECTION_TOLERANCE_PX
        ):
            raise fail("projection", f"frame {index}: {name} image_px does not match its 3D point projection")
        inside = geometry.inside(window, u, v)
        if inside == (point["visibility"] == "out_of_frame"):
            raise fail("visibility", f"frame {index}: {name} out_of_frame label disagrees with its projection")


def _check_sides(index: int, record: Mapping[str, Any], sides: Mapping[str, str]) -> None:
    pose = record["head_pose"]
    for name, point in record["points"].items():
        side = sides[name]
        if side == "center":
            continue
        x = geometry.camera_to_head(pose["rotation_wxyz"], pose["translation_m"], point["camera_m"])[0]
        expected_sign = 1.0 if side == "left" else -1.0  # Head +X points to the subject's left.
        if x * expected_sign < SIDE_MARGIN_M:
            raise fail("side", f"frame {index}: {name} lies on the subject's wrong side of the head")


def _neighbourhood(frames: _Frames, u: float, v: float) -> list[tuple[int, int]]:
    left, top = int(u - 0.5) if u >= 0.5 else -1, int(v - 0.5) if v >= 0.5 else -1
    cells = [(left + dx, top + dy) for dy in (0, 1) for dx in (0, 1)]
    return [(c, r) for c, r in cells if 0 <= c < frames.width and 0 <= r < frames.height]


def _subject_samples(frames: _Frames, frame: int, cells: Sequence[tuple[int, int]]) -> list[float]:
    return [
        depth for column, row in cells
        if frames.segment(frame, column, row) == SEGMENTATION_CLASSES["subject"]
        and (depth := frames.depth_m(frame, column, row)) is not None
    ]


def _check_visible(frames: _Frames, frame: int, name: str, point: Mapping[str, Any]) -> bool:
    """True when depth-verified; False at a silhouette edge or sensor dropout. Raises on contradiction.

    A pixel-centre ray and the exact point ray can straddle an occluder or silhouette edge, so a point
    whose own pixel is not a valid subject sample is judged unverifiable, not wrong, as long as a valid
    subject sample touches its 2x2 neighbourhood. With no subject sample anywhere around it, the label
    contradicts the image.
    """
    u, v = point["image_px"]
    cells = _neighbourhood(frames, u, v)
    samples = _subject_samples(frames, frame, cells)
    column, row = int(u), int(v)
    own_valid = frames.segment(frame, column, row) == SEGMENTATION_CLASSES["subject"] and (
        frames.depth_m(frame, column, row) is not None
    )
    if not own_valid:
        if not any(frames.segment(frame, c, r) == SEGMENTATION_CLASSES["subject"] for c, r in cells):
            raise fail("visibility", f"frame {frame}: visible {name} projects where no subject surface is imaged")
        return False
    slack = frames.unit_m / 2 + DEPTH_CURVATURE_SLACK_M
    z = point["camera_m"][2]
    if not min(samples) - slack <= z <= max(samples) + slack:
        raise fail("depth_registration", f"frame {frame}: visible {name} Z {z} m disagrees with registered depth")
    return True


def _check_occluded(frames: _Frames, frame: int, name: str, point: Mapping[str, Any]) -> None:
    u, v = point["image_px"]
    limit = point["camera_m"][2] - OCCLUSION_MARGIN_M
    in_front = [
        depth for column, row in _neighbourhood(frames, u, v)
        if (depth := frames.depth_m(frame, column, row)) is not None and depth < limit
    ]
    if not in_front:
        raise fail("visibility", f"frame {frame}: occluded {name} has no surface in front of it in the depth map")


def _check_visibility(frames: _Frames, frame: int, record: Mapping[str, Any], counts: dict[str, int]) -> None:
    for name, point in record["points"].items():
        visibility = point["visibility"]
        if visibility == "visible":
            counts["verified" if _check_visible(frames, frame, name, point) else "unverifiable"] += 1
        elif visibility == "occluded":
            _check_occluded(frames, frame, name, point)
            counts["occluded"] += 1
        else:
            counts["out_of_frame"] += 1


def _check_measures(index: int, record: Mapping[str, Any], measures: Sequence[Mapping[str, Any]]) -> None:
    for measure in measures:
        a, b = (record["points"][name]["camera_m"] for name in measure["points"])
        if abs(geometry.distance(a, b) - record["measures"][measure["name"]]) > MEASURE_TOLERANCE_M:
            raise fail("measures", f"frame {index}: {measure['name']} does not equal the distance of its points")


def _check_rigidity(labels: Sequence[Mapping[str, Any]], rigid: Sequence[str]) -> None:
    first: dict[str, tuple[float, float, float]] = {}
    for index, record in enumerate(labels):
        pose = record["head_pose"]
        for name in rigid:
            point = record["points"][name]["camera_m"]
            local = geometry.camera_to_head(pose["rotation_wxyz"], pose["translation_m"], point)
            reference = first.setdefault(name, local)
            if geometry.distance(local, reference) > RIGIDITY_TOLERANCE_M:
                raise fail("rigidity", f"frame {index}: rigid {name} moved in the head frame; inconsistent head pose")


def _check_events(manifest: Mapping[str, Any], labels: Sequence[Mapping[str, Any]]) -> tuple[int, int]:
    derived = derive_events(manifest, labels)
    stored = tuple((e["name"], e["onset_ms"], e["offset_ms"]) for e in manifest["reference_events"]["events"])
    if stored != derived.events:
        raise fail("events", f"stored events {list(stored)} != geometry-derived {list(derived.events)}")
    if dict(manifest["reference_events"]["censored"]) != dict(derived.censored):
        raise fail("events", "stored censored counts do not match the geometry-derived ones")
    return len(derived.events), sum(derived.censored.values())


def validate_fixture(directory: Path, recipe: Mapping[str, Any] | None = None) -> ValidationReport:
    manifest_path = directory / "manifest.json"
    if not manifest_path.is_file():
        raise fail("schema", f"{manifest_path.name} is missing")
    manifest = validate_manifest(load_json(manifest_path.read_bytes(), "manifest"))
    payloads = _read_payloads(directory, manifest)
    if recipe is not None and canonical_sha256(recipe) != manifest["recipe_sha256"]:
        raise fail("hash", "manifest.recipe_sha256 does not match the recipe")
    _check_sizes(manifest, payloads)
    labels = [validate_label_record(r, manifest, f"labels[{i}]") for i, r in
              enumerate(parse_jsonl(payloads["labels"], "labels"))]
    rigs = [validate_rig_record(r, manifest, f"rig_controls[{i}]") for i, r in
            enumerate(parse_jsonl(payloads["rig_controls"], "rig_controls"))]
    _check_time(manifest, labels, rigs)
    _check_extrinsics(manifest)
    intrinsics, window = _camera(manifest)
    frames = _Frames(window.width, window.height, payloads["depth"], payloads["segmentation"],
                     manifest["depth"]["depth_unit_m"])
    sides = {point["name"]: point["side"] for point in manifest["labels"]["points"]}
    counts = {"verified": 0, "unverifiable": 0, "occluded": 0, "out_of_frame": 0}
    for index, record in enumerate(labels):
        _check_units(index, record)
        _check_projection(index, record, intrinsics, window)
        _check_sides(index, record, sides)
        _check_visibility(frames, index, record, counts)
        _check_measures(index, record, manifest["labels"]["measures"])
    visible = counts["verified"] + counts["unverifiable"]
    if visible == 0 or counts["unverifiable"] > MAX_UNVERIFIABLE_VISIBLE_FRACTION * visible:
        raise fail("depth_registration", f"{counts['unverifiable']} of {visible} visible point samples lack depth")
    _check_rigidity(labels, [point["name"] for point in manifest["labels"]["points"] if point["rigid"]])
    events, censored = _check_events(manifest, labels)
    return ValidationReport(
        fixture_id=manifest["fixture_id"],
        frame_count=len(labels),
        point_samples=len(labels) * len(sides),
        visible_depth_verified=counts["verified"],
        visible_depth_unverifiable=counts["unverifiable"],
        occluded_verified=counts["occluded"],
        out_of_frame=counts["out_of_frame"],
        events=events,
        censored_events=censored,
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("fixture", type=Path)
    parser.add_argument("--recipe", type=Path, help="bind the fixture to this recipe's canonical digest")
    args = parser.parse_args(argv)
    try:
        recipe = load_json(args.recipe.read_bytes(), "recipe") if args.recipe else None
        report = validate_fixture(args.fixture, recipe)
    except SyntheticFixtureError as error:
        print(json.dumps({"status": "FAIL", "check": error.check, "reason": error.reason}))
        return 1
    print(json.dumps({"status": "PASS", **asdict(report)}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
