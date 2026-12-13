"""`procedural-numeric/1`: a tiny, deterministic RGB-D sequence of geometric primitives.

This backend exists to exercise the fixture schema and validator in CI. It renders no face and uses
no third-party asset: the "head" is a sphere with named points on its surface whose positions are
driven by four rig controls (two lid closures, jaw opening and a head yaw), in front of a flat
backdrop, with an optional flat occluder card. RGB is a plain shading of those primitives.

Determinism: only IEEE-754 arithmetic, `math.sqrt` and Python's round-half-even are used, so the
same recipe produces the same bytes on every platform. Unsupported recipe options (noise, blur,
exposure, compression, generative alteration) are refused rather than silently ignored.
"""

from __future__ import annotations

import hashlib
import json
from math import sqrt
from pathlib import Path
from typing import Any, Mapping, Sequence

from tools.facelink_evaluation.protocol import canonical_sha256
from tools.facelink_synthetic import geometry
from tools.facelink_synthetic.recipe import PROCEDURAL_BACKEND, frame_count, interpolate, keyframes
from tools.facelink_synthetic.sequence_contract import (
    BYTES_PER_PIXEL,
    CAMERA_AXES,
    CLAIM_BOUNDARY,
    DEPTH_BYTES_PER_PIXEL,
    DEPTH_ENCODING,
    DEPTH_INVALID_VALUE,
    DEPTH_VALUE,
    HEAD_AXES,
    LABEL_SEMANTICS,
    LENGTH_UNIT,
    NANOS_PER_MILLI,
    PAYLOAD_FILES,
    PHASE_CODES,
    PIXEL_FORMAT,
    PIXEL_ORIGIN,
    RIG_CONTROL_SEMANTICS,
    SCHEMA_VERSION,
    SEGMENTATION_CLASSES,
    SEGMENTATION_ENCODING,
    capture_timestamp_ns,
    derive_events,
    fail,
    number,
    obj,
    phase_by_frame,
    vector,
)

PACKAGE = Path(__file__).resolve().parent
SOURCE_FILES = ("geometry.py", "procedural_backend.py", "recipe.py", "sequence_contract.py")
RENDERER_NAME = "facelink-procedural-raycaster"
RENDERER_VERSION = "1"
CONTROLS = ("rig.head_yaw", "rig.jaw_open", "rig.lid_close_left", "rig.lid_close_right")
POINT_DECIMALS = 6
PIXEL_DECIMALS = 4
QUATERNION_DECIMALS = 9
UINT16_MAX = 65535
MAX_HEAD_YAW = 0.5
SCENE_KEYS = ("head_center_m", "head_radius_m", "backdrop_z_m", "dropout_cos", "occluder")
OCCLUDER_KEYS = ("z_m", "y_m", "half_width_m", "half_height_m", "x_keys")

# Rig layout on the unit sphere, head frame (+X subject's left, +Y down, face towards -Z).
EYE_Y = -0.25
EYE_X = 0.30
EYE_CORNER_OFFSET = 0.15
LID_HALF_OPENING = 0.06
NOSE_TIP = (0.0, 0.05)
MOUTH_Y = 0.42
MOUTH_CORNER_X = 0.25
MOUTH_CORNER_Y = 0.45
JAW_TRAVEL = 0.25
# Measured events: eye closure is relative to the NEUTRAL-phase median aperture; mouth opening is
# relative to a fixed 2 cm lip aperture. Both use the 0.5 activation threshold of the shared extractor.
EVENT_THRESHOLD = 0.5
MOUTH_OPEN_REFERENCE_M = 0.02

# Flat shading colours (RGBA) for the non-subject classes; the subject is shaded by incidence.
BACKGROUND_RGBA = (32, 36, 44, 255)
OCCLUDER_RGBA = (70, 120, 70, 255)
SUBJECT_BASE = 60
SUBJECT_GAIN = 180
SUBJECT_CHANNEL_SCALE = (1.0, 0.9, 0.8)
OPAQUE = 255

POINTS = (
    ("eye_inner_left", "left", True), ("eye_outer_left", "left", True), ("lid_upper_left", "left", False),
    ("lid_lower_left", "left", True), ("eye_inner_right", "right", True), ("eye_outer_right", "right", True),
    ("lid_upper_right", "right", False), ("lid_lower_right", "right", True), ("nose_tip", "center", True),
    ("mouth_corner_left", "left", True), ("mouth_corner_right", "right", True), ("lip_upper", "center", True),
    ("lip_lower", "center", False),
)
MEASURES = (
    ("eyelid_aperture_left_m", ("lid_upper_left", "lid_lower_left")),
    ("eyelid_aperture_right_m", ("lid_upper_right", "lid_lower_right")),
    ("lip_aperture_m", ("lip_upper", "lip_lower")),
)
DERIVATION = (
    {"name": "eye_closure_left", "measure": "eyelid_aperture_left_m", "mode": "closure_relative_to_baseline",
     "threshold": EVENT_THRESHOLD, "baseline_phase": "NEUTRAL", "reference_m": None},
    {"name": "eye_closure_right", "measure": "eyelid_aperture_right_m", "mode": "closure_relative_to_baseline",
     "threshold": EVENT_THRESHOLD, "baseline_phase": "NEUTRAL", "reference_m": None},
    {"name": "mouth_open", "measure": "lip_aperture_m", "mode": "opening_relative_to_reference",
     "threshold": EVENT_THRESHOLD, "baseline_phase": None, "reference_m": MOUTH_OPEN_REFERENCE_M},
)


def source_sha256() -> str:
    digest = hashlib.sha256()
    for name in SOURCE_FILES:
        digest.update(name.encode("utf-8") + b"\0" + (PACKAGE / name).read_bytes())
    return digest.hexdigest()


def _scene(recipe: Mapping[str, Any], frames: int) -> dict[str, Any]:
    scene = obj(recipe["scene"], "recipe.scene", SCENE_KEYS)
    result = {
        "center": vector(scene["head_center_m"], "recipe.scene.head_center_m", 3),
        "radius": number(scene["head_radius_m"], "recipe.scene.head_radius_m", 0.01, 0.5),
        "backdrop": number(scene["backdrop_z_m"], "recipe.scene.backdrop_z_m", 0.1, 60.0),
        "dropout_cos": number(scene["dropout_cos"], "recipe.scene.dropout_cos", 0.0, 1.0),
        "occluder": None,
    }
    if result["center"][2] - result["radius"] <= 0 or result["center"][2] + result["radius"] >= result["backdrop"]:
        raise fail("recipe", "recipe.scene: the head must sit between the camera and the backdrop")
    if scene["occluder"] is not None:
        occluder = obj(scene["occluder"], "recipe.scene.occluder", OCCLUDER_KEYS)
        result["occluder"] = {
            "z": number(occluder["z_m"], "recipe.scene.occluder.z_m", 0.01, result["backdrop"]),
            "y": number(occluder["y_m"], "recipe.scene.occluder.y_m"),
            "half_width": number(occluder["half_width_m"], "recipe.scene.occluder.half_width_m", 0.0),
            "half_height": number(occluder["half_height_m"], "recipe.scene.occluder.half_height_m", 0.0),
            "x_keys": keyframes(occluder["x_keys"], "recipe.scene.occluder.x_keys", frames, -10.0, 10.0),
        }
    return result


def _script(recipe: Mapping[str, Any], frames: int) -> dict[str, tuple[tuple[int, float], ...]]:
    script = obj(recipe["script"], "recipe.script", CONTROLS)
    return {
        name: keyframes(script[name], f"recipe.script.{name}", frames,
                        -MAX_HEAD_YAW if name == "rig.head_yaw" else 0.0,
                        MAX_HEAD_YAW if name == "rig.head_yaw" else 1.0)
        for name in CONTROLS
    }


def _check_supported(recipe: Mapping[str, Any]) -> None:
    degradations = recipe["degradations"]
    for key in ("exposure_ev", "rgb_noise_sigma", "depth_noise_sigma_m", "motion_blur_shutter_fraction"):
        if number(degradations[key], f"recipe.degradations.{key}") != 0:
            raise fail("unsupported", f"recipe.degradations.{key}: {PROCEDURAL_BACKEND} renders without it")
    if recipe["asset_manifest"] is not None:
        raise fail("unsupported", f"recipe.asset_manifest: {PROCEDURAL_BACKEND} uses no assets")
    crop, camera = recipe["image"]["crop"], recipe["camera"]
    if crop["width"] < 1 or crop["height"] < 1 or crop["x"] + crop["width"] > camera["render_width"] or (
        crop["y"] + crop["height"] > camera["render_height"]
    ):
        raise fail("recipe", "recipe.image.crop: the crop rectangle must lie inside the render")


def estimated_bytes(recipe: Mapping[str, Any]) -> int:
    crop = recipe["image"]["crop"]
    per_frame_pixels = crop["width"] * crop["height"] * (BYTES_PER_PIXEL + DEPTH_BYTES_PER_PIXEL + 1)
    return frame_count(recipe) * per_frame_pixels


def _surface(radius: float, x: float, y: float) -> geometry.Vector:
    return (radius * x, radius * y, -radius * sqrt(1.0 - x * x - y * y))


def _rig_points(radius: float, controls: Mapping[str, float]) -> dict[str, geometry.Vector]:
    """Head-frame point positions for one frame's control values."""
    points = {}
    for side, sign in (("left", 1.0), ("right", -1.0)):
        close = controls[f"rig.lid_close_{side}"]
        points[f"eye_inner_{side}"] = _surface(radius, sign * (EYE_X - EYE_CORNER_OFFSET), EYE_Y)
        points[f"eye_outer_{side}"] = _surface(radius, sign * (EYE_X + EYE_CORNER_OFFSET), EYE_Y)
        upper_y = EYE_Y - LID_HALF_OPENING + close * 2 * LID_HALF_OPENING
        points[f"lid_upper_{side}"] = _surface(radius, sign * EYE_X, upper_y)
        points[f"lid_lower_{side}"] = _surface(radius, sign * EYE_X, EYE_Y + LID_HALF_OPENING)
        points[f"mouth_corner_{side}"] = _surface(radius, sign * MOUTH_CORNER_X, MOUTH_CORNER_Y)
    points["nose_tip"] = _surface(radius, *NOSE_TIP)
    points["lip_upper"] = _surface(radius, 0.0, MOUTH_Y)
    points["lip_lower"] = _surface(radius, 0.0, MOUTH_Y + controls["rig.jaw_open"] * JAW_TRAVEL)
    return points


def _occluder_at(scene: Mapping[str, Any], frame: int) -> dict[str, float] | None:
    occluder = scene["occluder"]
    if occluder is None:
        return None
    return {"x": interpolate(occluder["x_keys"], frame), "y": occluder["y"], "z": occluder["z"],
            "half_width": occluder["half_width"], "half_height": occluder["half_height"]}


def _blocks(occluder: Mapping[str, float] | None, direction: Sequence[float], max_z: float) -> bool:
    """Whether the occluder card covers the camera ray `direction` (z component 1) before `max_z`."""
    if occluder is None or occluder["z"] >= max_z:
        return False
    x, y = direction[0] * occluder["z"], direction[1] * occluder["z"]
    return abs(x - occluder["x"]) <= occluder["half_width"] and abs(y - occluder["y"]) <= occluder["half_height"]


def _visibility(point: Sequence[float], center: Sequence[float], occluder: Mapping[str, float] | None,
                window: geometry.ImageWindow, image_px: Sequence[float]) -> str:
    if not geometry.inside(window, image_px[0], image_px[1]):
        return "out_of_frame"
    if geometry.dot(geometry.sub(point, center), point) >= 0:
        return "occluded"  # Back-facing on the sphere: the near surface hides it.
    if _blocks(occluder, (point[0] / point[2], point[1] / point[2], 1.0), point[2]):
        return "occluded"
    return "visible"


def _sphere_hit(direction: Sequence[float], center: Sequence[float], radius: float) -> tuple[float, float] | None:
    """(depth, incidence cosine) of the near sphere intersection along a z=1 ray, or None."""
    a = geometry.dot(direction, direction)
    b = geometry.dot(direction, center)
    discriminant = b * b - a * (geometry.dot(center, center) - radius * radius)
    if discriminant < 0:
        return None
    t = (b - sqrt(discriminant)) / a
    if t <= 0:
        return None
    normal = geometry.scale(geometry.sub(geometry.scale(direction, t), center), 1.0 / radius)
    return t, -geometry.dot(normal, direction) / sqrt(a)


def _shade(cosine: float) -> tuple[int, int, int, int]:
    level = SUBJECT_BASE + SUBJECT_GAIN * cosine
    red, green, blue = (round(level * factor) for factor in SUBJECT_CHANNEL_SCALE)
    return (red, green, blue, OPAQUE)


def _rasterize(scene: Mapping[str, Any], occluder: Mapping[str, float] | None, intrinsics: geometry.Intrinsics,
               window: geometry.ImageWindow, unit_m: float) -> tuple[bytes, bytes, bytes]:
    rgb, depth, segmentation = bytearray(), bytearray(), bytearray()
    for row in range(window.height):
        for column in range(window.width):
            direction = geometry.pixel_ray(intrinsics, window, column, row)
            hit = _sphere_hit(direction, scene["center"], scene["radius"])
            if _blocks(occluder, direction, hit[0] if hit else scene["backdrop"]):
                z, segment, colour = occluder["z"], SEGMENTATION_CLASSES["occluder"], OCCLUDER_RGBA
            elif hit is not None:
                z, segment, colour = hit[0], SEGMENTATION_CLASSES["subject"], _shade(hit[1])
                if hit[1] < scene["dropout_cos"]:
                    z = None  # Grazing incidence: simulated sensor dropout, no valid depth sample.
            else:
                z, segment, colour = scene["backdrop"], SEGMENTATION_CLASSES["background"], BACKGROUND_RGBA
            raw = DEPTH_INVALID_VALUE if z is None else round(z / unit_m)
            if z is not None and not 1 <= raw <= UINT16_MAX:
                raise fail("recipe", f"depth {z} m does not fit uint16 at {unit_m} m per step")
            rgb.extend(colour)
            depth.extend(raw.to_bytes(DEPTH_BYTES_PER_PIXEL, "little"))
            segmentation.append(segment)
    return bytes(rgb), bytes(depth), bytes(segmentation)


def _round_vector(values: Sequence[float], decimals: int) -> list[float]:
    return [round(value, decimals) + 0.0 for value in values]  # + 0.0 folds -0.0 into 0.0


def _label(frame: int, timeline: Mapping[str, Any], phase: str, scene: Mapping[str, Any],
           controls: Mapping[str, float], occluder: Mapping[str, float] | None, intrinsics: geometry.Intrinsics,
           window: geometry.ImageWindow) -> dict[str, Any]:
    rotation = _round_vector(geometry.normalize_quaternion((1.0, 0.0, controls["rig.head_yaw"], 0.0)),
                             QUATERNION_DECIMALS)
    translation = list(scene["center"])
    matrix = geometry.quaternion_matrix(rotation)
    points = {}
    for name, local in _rig_points(scene["radius"], controls).items():
        camera_m = _round_vector(geometry.add(geometry.rotate(matrix, local), translation), POINT_DECIMALS)
        image_px = _round_vector(geometry.project_stored(intrinsics, window, camera_m), PIXEL_DECIMALS)
        points[name] = {"camera_m": camera_m, "image_px": image_px,
                        "visibility": _visibility(camera_m, translation, occluder, window, image_px)}
    measures = {
        name: round(geometry.distance(points[a]["camera_m"], points[b]["camera_m"]), POINT_DECIMALS)
        for name, (a, b) in MEASURES
    }
    capture_ns = capture_timestamp_ns(timeline, frame)
    return {
        "frame_index": frame, "capture_timestamp_ns": capture_ns,
        "inference_timestamp_ms": capture_ns // NANOS_PER_MILLI,
        "phase_code": PHASE_CODES[phase], "head_pose": {"rotation_wxyz": rotation, "translation_m": translation},
        "points": points, "measures": measures,
    }


def _jsonl(records: Sequence[Mapping[str, Any]]) -> bytes:
    return "".join(json.dumps(record, sort_keys=True, separators=(",", ":")) + "\n" for record in records).encode()


def _check_expected_events(recipe: Mapping[str, Any], timeline: Mapping[str, Any],
                           events: Sequence[tuple[str, int, int]]) -> None:
    """The requested motion must appear in the measured geometry: one derived event per request,
    overlapping the requested frames, and no derived event that was not requested."""
    expected = recipe["expected_events"]
    unmatched = list(events)
    for request in expected:
        start = capture_timestamp_ns(timeline, request["first_frame"]) // NANOS_PER_MILLI
        end = capture_timestamp_ns(timeline, request["last_frame"] + 1) // NANOS_PER_MILLI
        match = next((e for e in unmatched if e[0] == request["name"] and e[1] < end and e[2] > start), None)
        if match is None:
            raise fail("motion", f"requested {request['name']} at frames {request['first_frame']}-"
                                 f"{request['last_frame']} does not appear in the measured geometry")
        unmatched.remove(match)
    if unmatched:
        raise fail("motion", f"measured geometry shows unrequested events {unmatched}")


def _manifest_shell(recipe: Mapping[str, Any], timeline: Mapping[str, Any]) -> dict[str, Any]:
    camera, image = recipe["camera"], recipe["image"]
    return {
        "schema_version": SCHEMA_VERSION, "fixture_id": recipe["fixture_id"], "synthetic": True,
        "claim_boundary": CLAIM_BOUNDARY, "recipe_sha256": canonical_sha256(recipe),
        "generator": {
            "backend": PROCEDURAL_BACKEND,
            "renderer": {"name": RENDERER_NAME, "version": RENDERER_VERSION, "binary_sha256": None},
            "generator_source_sha256": source_sha256(), "bit_identical_rerender": True,
        },
        "assets": {"kind": "procedural_primitives", "asset_manifest_sha256": None, "items": []},
        "rights": {
            "data_class": "synthetic", "human_likeness": "none", "identifiable_person": False, "derived_from": [],
            "rights_approval_ref": "not-required:procedural-primitives-generated-in-repository",
            "generative_alteration": False,
        },
        "identity": dict(recipe["identity"]), "timeline": timeline,
        "coordinate_system": {"camera": CAMERA_AXES, "head": HEAD_AXES, "length_unit": LENGTH_UNIT,
                              "pixel_origin": PIXEL_ORIGIN},
        "camera": {**camera, "distortion": "none"},
        "image": {"crop": dict(image["crop"]), "mirrored": image["mirrored"], "pixel_format": PIXEL_FORMAT,
                  "bytes_per_pixel": BYTES_PER_PIXEL},
        "depth": {"registered_to": "rgb", "encoding": DEPTH_ENCODING, "value": DEPTH_VALUE,
                  "depth_unit_m": recipe["depth"]["depth_unit_m"], "invalid_value": DEPTH_INVALID_VALUE},
        "segmentation": {"encoding": SEGMENTATION_ENCODING, "classes": dict(SEGMENTATION_CLASSES)},
        "extrinsics": {"world_from_camera": [list(row) for row in geometry.IDENTITY_4X4],
                       "rgb_from_depth": [list(row) for row in geometry.IDENTITY_4X4]},
        "degradations": dict(recipe["degradations"]),
        "labels": {"semantics": LABEL_SEMANTICS,
                   "points": [{"name": n, "side": s, "rigid": r} for n, s, r in POINTS],
                   "measures": [{"name": n, "kind": "distance", "points": list(p)} for n, p in MEASURES]},
        "rig_controls": {"semantics": RIG_CONTROL_SEMANTICS, "names": list(CONTROLS)},
        "reconstruction": {
            "command": "python3 -m tools.facelink_synthetic.generate --recipe <recipe.json> --output <new-dir>",
            "notes": "procedural-numeric/1 uses only IEEE-754 arithmetic and sqrt; a rerun of the same recipe "
                     "and generator source reproduces identical bytes on any platform.",
        },
    }


def generate(recipe: Mapping[str, Any]) -> dict[str, bytes]:
    """Return {file name: bytes} for the fixture folder. The recipe must already pass validate_recipe."""
    _check_supported(recipe)
    frames = frame_count(recipe)
    scene, script = _scene(recipe, frames), _script(recipe, frames)
    timeline = {**{key: recipe["timeline"][key] for key in ("fps_numerator", "fps_denominator", "start_timestamp_ns")},
                "frame_count": frames, "phase_codes": dict(PHASE_CODES), "phases": []}
    first = 0
    for phase in recipe["timeline"]["phases"]:
        timeline["phases"].append({"phase": phase["phase"], "first_frame": first, "frame_count": phase["frame_count"]})
        first += phase["frame_count"]
    camera, crop = recipe["camera"], recipe["image"]["crop"]
    intrinsics = geometry.Intrinsics(camera["fx"], camera["fy"], camera["cx"], camera["cy"])
    window = geometry.ImageWindow(crop["x"], crop["y"], crop["width"], crop["height"], recipe["image"]["mirrored"])
    rgb, depth, segmentation, labels, rigs = bytearray(), bytearray(), bytearray(), [], []
    for frame, phase in enumerate(phase_by_frame(timeline)):
        controls = {name: interpolate(keys, frame) for name, keys in script.items()}
        occluder = _occluder_at(scene, frame)
        labels.append(_label(frame, timeline, phase, scene, controls, occluder, intrinsics, window))
        rounded = {name: round(value, POINT_DECIMALS) + 0.0 for name, value in controls.items()}
        rigs.append({"frame_index": frame, "controls": rounded})
        frame_rgb, frame_depth, frame_segmentation = _rasterize(
            scene, occluder, intrinsics, window, recipe["depth"]["depth_unit_m"])
        rgb += frame_rgb
        depth += frame_depth
        segmentation += frame_segmentation
    manifest = _manifest_shell(recipe, timeline)
    manifest["reference_events"] = {"derivation": [dict(rule) for rule in DERIVATION], "events": [], "censored": {}}
    derived = derive_events(manifest, labels)
    _check_expected_events(recipe, timeline, derived.events)
    manifest["reference_events"]["events"] = [
        {"name": name, "onset_ms": onset, "offset_ms": offset} for name, onset, offset in derived.events
    ]
    manifest["reference_events"]["censored"] = dict(derived.censored)
    files = {
        PAYLOAD_FILES["rgb"]: bytes(rgb), PAYLOAD_FILES["depth"]: bytes(depth),
        PAYLOAD_FILES["segmentation"]: bytes(segmentation), PAYLOAD_FILES["labels"]: _jsonl(labels),
        PAYLOAD_FILES["rig_controls"]: _jsonl(rigs),
    }
    manifest["payloads"] = {
        name: {"path": path, "bytes": len(files[path]), "sha256": hashlib.sha256(files[path]).hexdigest()}
        for name, path in PAYLOAD_FILES.items()
    }
    files["manifest.json"] = (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode("utf-8")
    return files
