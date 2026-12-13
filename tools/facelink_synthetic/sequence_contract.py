"""Strict schema for `facelink-synthetic-rgbd-sequence/1` fixtures.

A fixture is a folder with `manifest.json` plus hash-bound payload files:

* `rgb.rgba` - RGBA_8888 frames, row-major, top-left origin, no padding (the RawFrame pixel layout).
* `depth.u16le` - registered depth, little-endian uint16 per pixel, Z along the optical axis in
  `depth.depth_unit_m`, 0 = no valid sample (sensor dropout or no return).
* `segmentation.u8` - one class code per pixel (background, subject, occluder).
* `labels.jsonl` - measured simulated geometry per frame: semantic 3D points in the camera frame,
  their projections into the stored image, visibility, head pose and distance measures.
* `rig_controls.jsonl` - the generator's rig control values per frame. They are control metadata,
  not ARKit blend shape ground truth, and live in their own file so they cannot be mistaken for it.

Synthetic truth is valid for the simulated geometry only. It is not evidence of accuracy on real
people, of TrueDepth or any other sensor, or of ARKit coefficient values.

Every object rejects unknown and missing keys; JSON is parsed with duplicate keys and non-finite
numbers rejected (`loads_strict` from the shared replay contract).
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from math import isfinite
from statistics import median
from typing import Any, Mapping, Sequence

from tools.facelink_conformance.event_metrics import TimedSample, extract_events
from tools.facelink_conformance.replay_contract import CHANNEL_SET, ReplayContractError, loads_strict

SCHEMA_VERSION = "facelink-synthetic-rgbd-sequence/1"
CLAIM_BOUNDARY = "simulated_geometry_only_not_human_sensor_or_arkit_accuracy"
LABEL_SEMANTICS = "measured_simulated_geometry"
RIG_CONTROL_SEMANTICS = "rig_control_metadata_not_arkit_ground_truth"
CAMERA_AXES = "x_right_y_down_z_forward"
HEAD_AXES = "x_subject_left_y_down_z_into_head"
LENGTH_UNIT = "meter"
PIXEL_ORIGIN = "top_left_corner_pixel_centers_at_half"
PIXEL_FORMAT = "RGBA_8888"  # RawFrameFormat.PIXEL_FORMAT in kmp-facelink-capture
BYTES_PER_PIXEL = 4  # RawFrameFormat.BYTES_PER_PIXEL
DEPTH_ENCODING = "uint16_le"
DEPTH_BYTES_PER_PIXEL = 2
DEPTH_VALUE = "z_along_optical_axis"
DEPTH_INVALID_VALUE = 0
DEPTH_UNITS_M = (0.0001, 0.001)
SEGMENTATION_ENCODING = "uint8"
SEGMENTATION_CLASSES = {"background": 0, "subject": 1, "occluder": 2}
# The CapturePhase codes of kmp-facelink-capture (RawFrame.kt). Zero is never a phase.
PHASE_CODES = {"PRE_ROLL": 1, "NEUTRAL": 2, "ACTED": 3}
SIDES = ("left", "right", "center")
VISIBILITY = ("visible", "occluded", "out_of_frame")
MEASURE_KINDS = ("distance",)
EVENT_MODES = ("closure_relative_to_baseline", "opening_relative_to_reference")
SPLITS = ("development", "holdout")
HUMAN_LIKENESS = ("none", "synthetic_rig")
COMPRESSION = ("none",)
PAYLOAD_NAMES = ("rgb", "depth", "segmentation", "labels", "rig_controls")
PAYLOAD_FILES = {
    "rgb": "rgb.rgba",
    "depth": "depth.u16le",
    "segmentation": "segmentation.u8",
    "labels": "labels.jsonl",
    "rig_controls": "rig_controls.jsonl",
}
# Schema 1 has no geometry for the mouth interior, so no label may claim to describe it.
FORBIDDEN_POINT_TOKENS = ("teeth", "tooth", "tongue")
RIG_CONTROL_PREFIX = "rig."
MAX_SIDE = 4096
MAX_FRAMES = 100_000
MAX_POINTS = 512
NANOS_PER_SECOND = 1_000_000_000
NANOS_PER_MILLI = 1_000_000

_KEY = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
ID_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
_ID = ID_PATTERN
_SHA256 = re.compile(r"^[0-9a-f]{64}$")
_RIG_NAME = re.compile(r"^rig\.[a-z][a-z0-9_]{0,63}$")


class SyntheticFixtureError(ValueError):
    """A fixture violation. `check` names the failed check so callers and tests can tell them apart."""

    def __init__(self, check: str, message: str) -> None:
        super().__init__(f"[{check}] {message}")
        self.check = check
        self.reason = message


def fail(check: str, message: str) -> SyntheticFixtureError:
    return SyntheticFixtureError(check, message)


def load_json(data: bytes, what: str) -> Any:
    try:
        return loads_strict(data.decode("utf-8"))
    except UnicodeDecodeError as error:
        raise fail("schema", f"{what}: not valid UTF-8") from error
    except ReplayContractError as error:
        raise fail("schema", f"{what}: {error.reason}") from error


# ---------------------------------------------------------------------------------------------
# Primitive checks


def obj(value: Any, path: str, keys: Sequence[str]) -> Mapping[str, Any]:
    if not isinstance(value, dict):
        raise fail("schema", f"{path}: expected an object")
    missing = [key for key in keys if key not in value]
    if missing:
        raise fail("schema", f"{path}: missing key {missing[0]!r}")
    unknown = [key for key in value if key not in keys]
    if unknown:
        raise fail("schema", f"{path}: unknown key {unknown[0]!r}")
    return value


def constant(value: Any, path: str, expected: Any) -> None:
    if type(value) is not type(expected) or value != expected:
        raise fail("schema", f"{path}: must be {expected!r}")


def string(value: Any, path: str, pattern: re.Pattern[str] | None = None) -> str:
    if not isinstance(value, str) or not value.strip():
        raise fail("schema", f"{path}: expected a non-empty string")
    if pattern is not None and not pattern.match(value):
        raise fail("schema", f"{path}: {value[:40]!r} has an invalid format")
    return value


def label_name(value: Any, path: str, pattern: re.Pattern[str]) -> str:
    """A free-form label name: never an ARKit channel (checked first, for a clear error), then the pattern."""
    _check_not_arkit(string(value, path), path)
    return string(value, path, pattern)


def sha256(value: Any, path: str) -> str:
    return string(value, path, _SHA256)


def choice(value: Any, path: str, allowed: Sequence[str]) -> str:
    if not isinstance(value, str) or value not in allowed:
        raise fail("schema", f"{path}: {value!r} is not one of {list(allowed)}")
    return value


def integer(value: Any, path: str, low: int, high: int | None = None) -> int:
    if type(value) is not int:
        raise fail("schema", f"{path}: expected an integer")
    if value < low or (high is not None and value > high):
        raise fail("schema", f"{path}: {value} is outside [{low}, {high}]")
    return value


def number(value: Any, path: str, low: float | None = None, high: float | None = None) -> float:
    if type(value) not in (int, float) or not isfinite(value):
        raise fail("schema", f"{path}: expected a finite number")
    if (low is not None and value < low) or (high is not None and value > high):
        raise fail("schema", f"{path}: {value} is outside [{low}, {high}]")
    return float(value)


def boolean(value: Any, path: str) -> bool:
    if type(value) is not bool:
        raise fail("schema", f"{path}: expected a boolean")
    return value


def vector(value: Any, path: str, length: int) -> tuple[float, ...]:
    if not isinstance(value, list) or len(value) != length:
        raise fail("schema", f"{path}: expected {length} numbers")
    return tuple(number(item, f"{path}[{index}]") for index, item in enumerate(value))


def matrix4(value: Any, path: str) -> tuple[tuple[float, ...], ...]:
    if not isinstance(value, list) or len(value) != 4:
        raise fail("schema", f"{path}: expected a 4x4 row-major matrix")
    return tuple(vector(row, f"{path}[{index}]", 4) for index, row in enumerate(value))


def array(value: Any, path: str, allow_empty: bool = False) -> list[Any]:
    if not isinstance(value, list) or (not allow_empty and not value):
        raise fail("schema", f"{path}: expected a {'' if allow_empty else 'non-empty '}array")
    return value


# ---------------------------------------------------------------------------------------------
# Manifest sections


def _generator(value: Any) -> Mapping[str, Any]:
    item = obj(value, "generator", ("backend", "renderer", "generator_source_sha256", "bit_identical_rerender"))
    string(item["backend"], "generator.backend")
    renderer = obj(item["renderer"], "generator.renderer", ("name", "version", "binary_sha256"))
    string(renderer["name"], "generator.renderer.name")
    string(renderer["version"], "generator.renderer.version")
    if renderer["binary_sha256"] is not None:
        sha256(renderer["binary_sha256"], "generator.renderer.binary_sha256")
    sha256(item["generator_source_sha256"], "generator.generator_source_sha256")
    boolean(item["bit_identical_rerender"], "generator.bit_identical_rerender")
    return item


def _assets_and_rights(assets_value: Any, rights_value: Any) -> None:
    assets = obj(assets_value, "assets", ("kind", "asset_manifest_sha256", "items"))
    kind = choice(assets["kind"], "assets.kind", ("procedural_primitives", "rights_approved_rig"))
    items = array(assets["items"], "assets.items", allow_empty=True)
    for index, entry in enumerate(items):
        path = f"assets.items[{index}]"
        asset = obj(entry, path, ("asset_id", "sha256", "license_id", "rights_approval_ref"))
        string(asset["asset_id"], f"{path}.asset_id", _ID)
        sha256(asset["sha256"], f"{path}.sha256")
        string(asset["license_id"], f"{path}.license_id")
        string(asset["rights_approval_ref"], f"{path}.rights_approval_ref")
    rights = obj(
        rights_value,
        "rights",
        ("data_class", "human_likeness", "identifiable_person", "derived_from", "rights_approval_ref",
         "generative_alteration"),
    )
    constant(rights["data_class"], "rights.data_class", "synthetic")
    likeness = choice(rights["human_likeness"], "rights.human_likeness", HUMAN_LIKENESS)
    constant(rights["identifiable_person"], "rights.identifiable_person", False)
    # Generatively altered frames no longer correspond to the stored geometry labels.
    constant(rights["generative_alteration"], "rights.generative_alteration", False)
    for index, source in enumerate(array(rights["derived_from"], "rights.derived_from", allow_empty=True)):
        string(source, f"rights.derived_from[{index}]")
    string(rights["rights_approval_ref"], "rights.rights_approval_ref")
    if kind == "procedural_primitives":
        if items or assets["asset_manifest_sha256"] is not None or likeness != "none":
            raise fail("rights", "procedural primitives carry no assets, no asset manifest and no human likeness")
    else:
        sha256(assets["asset_manifest_sha256"], "assets.asset_manifest_sha256")
        if not items:
            raise fail("rights", "a rig-based fixture must list every rights-approved asset it was rendered from")


def _identity(value: Any) -> None:
    item = obj(value, "identity", ("identity_id", "scene_id", "seed", "split"))
    string(item["identity_id"], "identity.identity_id", _ID)
    string(item["scene_id"], "identity.scene_id", _ID)
    integer(item["seed"], "identity.seed", 0, 2**63 - 1)
    choice(item["split"], "identity.split", SPLITS)


def _timeline(value: Any) -> Mapping[str, Any]:
    item = obj(
        value,
        "timeline",
        ("fps_numerator", "fps_denominator", "start_timestamp_ns", "frame_count", "phase_codes", "phases"),
    )
    integer(item["fps_numerator"], "timeline.fps_numerator", 1, 1000)
    integer(item["fps_denominator"], "timeline.fps_denominator", 1, 1000)
    integer(item["start_timestamp_ns"], "timeline.start_timestamp_ns", 0, 2**62)
    frames = integer(item["frame_count"], "timeline.frame_count", 1, MAX_FRAMES)
    constant(item["phase_codes"], "timeline.phase_codes", PHASE_CODES)
    expected_first = 0
    for index, entry in enumerate(array(item["phases"], "timeline.phases")):
        path = f"timeline.phases[{index}]"
        phase = obj(entry, path, ("phase", "first_frame", "frame_count"))
        name = choice(phase["phase"], f"{path}.phase", tuple(PHASE_CODES))
        if index == 0 and name != "PRE_ROLL":
            raise fail("time", "timeline.phases: a sequence starts with PRE_ROLL so streaming state can be rebuilt")
        if index > 0 and name == "PRE_ROLL":
            raise fail("time", f"{path}: PRE_ROLL may only open the sequence")
        if integer(phase["first_frame"], f"{path}.first_frame", 0) != expected_first:
            raise fail("time", f"{path}.first_frame: phases must be contiguous from frame 0")
        expected_first += integer(phase["frame_count"], f"{path}.frame_count", 1)
    if expected_first != frames:
        raise fail("time", "timeline.phases: phase lengths must add up to frame_count")
    return item


def _camera_and_image(camera_value: Any, image_value: Any) -> None:
    camera = obj(camera_value, "camera", ("render_width", "render_height", "fx", "fy", "cx", "cy", "distortion"))
    width = integer(camera["render_width"], "camera.render_width", 1, MAX_SIDE)
    height = integer(camera["render_height"], "camera.render_height", 1, MAX_SIDE)
    number(camera["fx"], "camera.fx", 1e-6)
    number(camera["fy"], "camera.fy", 1e-6)
    number(camera["cx"], "camera.cx", 0.0, float(width))
    number(camera["cy"], "camera.cy", 0.0, float(height))
    constant(camera["distortion"], "camera.distortion", "none")
    image = obj(image_value, "image", ("crop", "mirrored", "pixel_format", "bytes_per_pixel"))
    crop = obj(image["crop"], "image.crop", ("x", "y", "width", "height"))
    x = integer(crop["x"], "image.crop.x", 0)
    y = integer(crop["y"], "image.crop.y", 0)
    if x + integer(crop["width"], "image.crop.width", 1) > width or (
        y + integer(crop["height"], "image.crop.height", 1) > height
    ):
        raise fail("schema", "image.crop: the crop rectangle must lie inside the render")
    boolean(image["mirrored"], "image.mirrored")
    constant(image["pixel_format"], "image.pixel_format", PIXEL_FORMAT)
    constant(image["bytes_per_pixel"], "image.bytes_per_pixel", BYTES_PER_PIXEL)


def _depth_and_segmentation(depth_value: Any, segmentation_value: Any) -> None:
    depth = obj(depth_value, "depth", ("registered_to", "encoding", "value", "depth_unit_m", "invalid_value"))
    constant(depth["registered_to"], "depth.registered_to", "rgb")
    constant(depth["encoding"], "depth.encoding", DEPTH_ENCODING)
    constant(depth["value"], "depth.value", DEPTH_VALUE)
    if type(depth["depth_unit_m"]) is not float or depth["depth_unit_m"] not in DEPTH_UNITS_M:
        raise fail("units", f"depth.depth_unit_m: must be one of {list(DEPTH_UNITS_M)}")
    constant(depth["invalid_value"], "depth.invalid_value", DEPTH_INVALID_VALUE)
    segmentation = obj(segmentation_value, "segmentation", ("encoding", "classes"))
    constant(segmentation["encoding"], "segmentation.encoding", SEGMENTATION_ENCODING)
    constant(segmentation["classes"], "segmentation.classes", SEGMENTATION_CLASSES)


def _degradations(value: Any) -> None:
    item = obj(
        value,
        "degradations",
        ("exposure_ev", "rgb_noise_sigma", "depth_noise_sigma_m", "motion_blur_shutter_fraction", "compression"),
    )
    number(item["exposure_ev"], "degradations.exposure_ev", -10.0, 10.0)
    number(item["rgb_noise_sigma"], "degradations.rgb_noise_sigma", 0.0, 255.0)
    number(item["depth_noise_sigma_m"], "degradations.depth_noise_sigma_m", 0.0, 1.0)
    number(item["motion_blur_shutter_fraction"], "degradations.motion_blur_shutter_fraction", 0.0, 1.0)
    choice(item["compression"], "degradations.compression", COMPRESSION)
    if item["depth_noise_sigma_m"] != 0:
        # The registration tolerance below assumes noise-free simulated depth.
        raise fail("units", "degradations.depth_noise_sigma_m: schema 1 validates noise-free depth only")


def _payloads(value: Any) -> Mapping[str, Any]:
    item = obj(value, "payloads", PAYLOAD_NAMES)
    for name in PAYLOAD_NAMES:
        payload = obj(item[name], f"payloads.{name}", ("path", "bytes", "sha256"))
        constant(payload["path"], f"payloads.{name}.path", PAYLOAD_FILES[name])
        integer(payload["bytes"], f"payloads.{name}.bytes", 0)
        sha256(payload["sha256"], f"payloads.{name}.sha256")
    return item


def _labels(value: Any) -> None:
    item = obj(value, "labels", ("semantics", "points", "measures"))
    constant(item["semantics"], "labels.semantics", LABEL_SEMANTICS)
    names = set()
    points = array(item["points"], "labels.points")
    if len(points) > MAX_POINTS:
        raise fail("schema", f"labels.points: at most {MAX_POINTS} points")
    for index, entry in enumerate(points):
        path = f"labels.points[{index}]"
        point = obj(entry, path, ("name", "side", "rigid"))
        name = label_name(point["name"], f"{path}.name", _KEY)
        side = choice(point["side"], f"{path}.side", SIDES)
        boolean(point["rigid"], f"{path}.rigid")
        _check_point_name(name, side, path)
        if name in names:
            raise fail("schema", f"{path}.name: duplicate point {name!r}")
        names.add(name)
    measures = set()
    for index, entry in enumerate(array(item["measures"], "labels.measures")):
        path = f"labels.measures[{index}]"
        measure = obj(entry, path, ("name", "kind", "points"))
        name = label_name(measure["name"], f"{path}.name", _KEY)
        choice(measure["kind"], f"{path}.kind", MEASURE_KINDS)
        pair = array(measure["points"], f"{path}.points")
        if len(pair) != 2 or not all(isinstance(point, str) and point in names for point in pair) or (
            pair[0] == pair[1]
        ):
            raise fail("schema", f"{path}.points: a distance needs two distinct declared points")
        if name in measures:
            raise fail("schema", f"{path}.name: duplicate measure {name!r}")
        measures.add(name)


def _check_point_name(name: str, side: str, path: str) -> None:
    if any(token in name for token in FORBIDDEN_POINT_TOKENS):
        raise fail("schema", f"{path}.name: schema 1 has no mouth-interior geometry; {name!r} cannot be labelled")
    suffix = "left" if name.endswith("_left") else "right" if name.endswith("_right") else "center"
    if suffix != side:
        raise fail("side", f"{path}: {name!r} is declared {side!r}")


def _check_not_arkit(name: str, path: str) -> None:
    if name in CHANNEL_SET or name.removeprefix(RIG_CONTROL_PREFIX) in CHANNEL_SET:
        raise fail("separation", f"{path}: {name!r} is an ARKit channel; synthetic fixtures carry no coefficient truth")


def _rig_controls(value: Any) -> None:
    item = obj(value, "rig_controls", ("semantics", "names"))
    constant(item["semantics"], "rig_controls.semantics", RIG_CONTROL_SEMANTICS)
    names = array(item["names"], "rig_controls.names", allow_empty=True)
    for index, name in enumerate(names):
        label_name(name, f"rig_controls.names[{index}]", _RIG_NAME)
    if len(set(names)) != len(names):
        raise fail("schema", "rig_controls.names: duplicate entries")


def _reference_events(value: Any, measures: Sequence[str]) -> None:
    item = obj(value, "reference_events", ("derivation", "events", "censored"))
    names = []
    for index, entry in enumerate(array(item["derivation"], "reference_events.derivation", allow_empty=True)):
        path = f"reference_events.derivation[{index}]"
        rule = obj(entry, path, ("name", "measure", "mode", "threshold", "baseline_phase", "reference_m"))
        names.append(label_name(rule["name"], f"{path}.name", _KEY))
        if rule["measure"] not in measures:
            raise fail("schema", f"{path}.measure: unknown measure {rule['measure']!r}")
        mode = choice(rule["mode"], f"{path}.mode", EVENT_MODES)
        number(rule["threshold"], f"{path}.threshold", 0.0, 1.0)
        if mode == "closure_relative_to_baseline":
            choice(rule["baseline_phase"], f"{path}.baseline_phase", ("NEUTRAL",))
            constant(rule["reference_m"], f"{path}.reference_m", None)
        else:
            constant(rule["baseline_phase"], f"{path}.baseline_phase", None)
            number(rule["reference_m"], f"{path}.reference_m", 1e-6, 1.0)
    if len(set(names)) != len(names):
        raise fail("schema", "reference_events.derivation: duplicate event names")
    for index, entry in enumerate(array(item["events"], "reference_events.events", allow_empty=True)):
        path = f"reference_events.events[{index}]"
        event = obj(entry, path, ("name", "onset_ms", "offset_ms"))
        if event["name"] not in names:
            raise fail("schema", f"{path}.name: no derivation rule for {event['name']!r}")
        if integer(event["onset_ms"], f"{path}.onset_ms", 0) >= integer(event["offset_ms"], f"{path}.offset_ms", 0):
            raise fail("time", f"{path}: onset must precede offset")
    censored = obj(item["censored"], "reference_events.censored", tuple(names))
    for name in names:
        integer(censored[name], f"reference_events.censored.{name}", 0)


MANIFEST_KEYS = (
    "schema_version", "fixture_id", "synthetic", "claim_boundary", "recipe_sha256", "generator", "assets", "rights",
    "identity", "timeline", "coordinate_system", "camera", "image", "depth", "segmentation", "extrinsics",
    "degradations", "payloads", "labels", "rig_controls", "reference_events", "reconstruction",
)


def validate_manifest(value: Any) -> Mapping[str, Any]:
    """Validate manifest structure without opening any payload."""
    item = obj(value, "manifest", MANIFEST_KEYS)
    constant(item["schema_version"], "manifest.schema_version", SCHEMA_VERSION)
    string(item["fixture_id"], "manifest.fixture_id", _ID)
    constant(item["synthetic"], "manifest.synthetic", True)
    constant(item["claim_boundary"], "manifest.claim_boundary", CLAIM_BOUNDARY)
    sha256(item["recipe_sha256"], "manifest.recipe_sha256")
    _generator(item["generator"])
    _assets_and_rights(item["assets"], item["rights"])
    _identity(item["identity"])
    _timeline(item["timeline"])
    axes = obj(item["coordinate_system"], "coordinate_system", ("camera", "head", "length_unit", "pixel_origin"))
    for key, expected in (("camera", CAMERA_AXES), ("head", HEAD_AXES), ("pixel_origin", PIXEL_ORIGIN)):
        if axes[key] != expected:
            raise fail("axes", f"coordinate_system.{key}: schema 1 supports only {expected!r}")
    if axes["length_unit"] != LENGTH_UNIT:
        raise fail("units", f"coordinate_system.length_unit: schema 1 stores geometry in {LENGTH_UNIT!r}")
    _camera_and_image(item["camera"], item["image"])
    _depth_and_segmentation(item["depth"], item["segmentation"])
    extrinsics = obj(item["extrinsics"], "extrinsics", ("world_from_camera", "rgb_from_depth"))
    matrix4(extrinsics["world_from_camera"], "extrinsics.world_from_camera")
    matrix4(extrinsics["rgb_from_depth"], "extrinsics.rgb_from_depth")
    _degradations(item["degradations"])
    _payloads(item["payloads"])
    _labels(item["labels"])
    _rig_controls(item["rig_controls"])
    _reference_events(item["reference_events"], [measure["name"] for measure in item["labels"]["measures"]])
    reconstruction = obj(item["reconstruction"], "reconstruction", ("command", "notes"))
    string(reconstruction["command"], "reconstruction.command")
    string(reconstruction["notes"], "reconstruction.notes")
    return item


# ---------------------------------------------------------------------------------------------
# Per-frame records


def validate_label_record(value: Any, manifest: Mapping[str, Any], path: str) -> Mapping[str, Any]:
    record = obj(
        value,
        path,
        ("frame_index", "capture_timestamp_ns", "inference_timestamp_ms", "phase_code", "head_pose", "points",
         "measures"),
    )
    integer(record["frame_index"], f"{path}.frame_index", 0)
    integer(record["capture_timestamp_ns"], f"{path}.capture_timestamp_ns", 0)
    integer(record["inference_timestamp_ms"], f"{path}.inference_timestamp_ms", 0)
    integer(record["phase_code"], f"{path}.phase_code", 1)
    pose = obj(record["head_pose"], f"{path}.head_pose", ("rotation_wxyz", "translation_m"))
    vector(pose["rotation_wxyz"], f"{path}.head_pose.rotation_wxyz", 4)
    vector(pose["translation_m"], f"{path}.head_pose.translation_m", 3)
    declared = tuple(point["name"] for point in manifest["labels"]["points"])
    points = obj(record["points"], f"{path}.points", declared)
    for name in declared:
        point = obj(points[name], f"{path}.points.{name}", ("camera_m", "image_px", "visibility"))
        vector(point["camera_m"], f"{path}.points.{name}.camera_m", 3)
        vector(point["image_px"], f"{path}.points.{name}.image_px", 2)
        choice(point["visibility"], f"{path}.points.{name}.visibility", VISIBILITY)
    measures = obj(record["measures"], f"{path}.measures", tuple(m["name"] for m in manifest["labels"]["measures"]))
    for name, measured in measures.items():
        number(measured, f"{path}.measures.{name}", 0.0)
    return record


def validate_rig_record(value: Any, manifest: Mapping[str, Any], path: str) -> Mapping[str, Any]:
    record = obj(value, path, ("frame_index", "controls"))
    integer(record["frame_index"], f"{path}.frame_index", 0)
    controls = obj(record["controls"], f"{path}.controls", tuple(manifest["rig_controls"]["names"]))
    for name, control in controls.items():
        number(control, f"{path}.controls.{name}")
    return record


def parse_jsonl(data: bytes, what: str) -> list[Any]:
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError as error:
        raise fail("schema", f"{what}: not valid UTF-8") from error
    if not text.endswith("\n"):
        raise fail("schema", f"{what}: every record must end with a newline")
    return [load_json(line.encode("utf-8"), f"{what} line {number_}") for number_, line in
            enumerate(text[:-1].split("\n"), start=1)]


# ---------------------------------------------------------------------------------------------
# Time and events, shared by the generator (which writes them) and the validator (which re-derives them)


def capture_timestamp_ns(timeline: Mapping[str, Any], frame_index: int) -> int:
    """Exact integer frame time: start + floor(index * 1e9 * denominator / numerator)."""
    period = NANOS_PER_SECOND * timeline["fps_denominator"]
    return timeline["start_timestamp_ns"] + (frame_index * period) // timeline["fps_numerator"]


def phase_by_frame(timeline: Mapping[str, Any]) -> list[str]:
    phases: list[str] = []
    for phase in timeline["phases"]:
        phases.extend([phase["phase"]] * phase["frame_count"])
    return phases


@dataclass(frozen=True)
class DerivedEvents:
    events: tuple[tuple[str, int, int], ...]
    censored: Mapping[str, int]


def _measure_points(manifest: Mapping[str, Any]) -> dict[str, tuple[str, str]]:
    return {measure["name"]: tuple(measure["points"]) for measure in manifest["labels"]["measures"]}


def _observable(record: Mapping[str, Any], points: Sequence[str]) -> bool:
    return all(record["points"][name]["visibility"] == "visible" for name in points)


def _activation_trace(rule: Mapping[str, Any], records: Sequence[Mapping[str, Any]], phases: Sequence[str],
                      points: Sequence[str]) -> list[TimedSample]:
    measure = rule["measure"]
    if rule["mode"] == "closure_relative_to_baseline":
        baseline_values = [
            record["measures"][measure] for record, phase in zip(records, phases)
            if phase == rule["baseline_phase"] and _observable(record, points)
        ]
        baseline = median(baseline_values) if baseline_values else None
        if baseline is not None and baseline <= 0:
            raise fail("events", f"{rule['name']}: the baseline {measure} must be positive")
    samples = []
    for record, phase in zip(records, phases):
        if phase == "PRE_ROLL":
            continue  # Pre-roll rebuilds streaming state and is never scored.
        value = record["measures"][measure]
        observable = _observable(record, points)
        if rule["mode"] != "closure_relative_to_baseline":
            activation = min(1.0, max(0.0, value / rule["reference_m"]))
        elif baseline is None:
            if observable:
                raise fail("events", f"{rule['name']}: no observable {rule['baseline_phase']} frame forms a baseline")
            activation = 0.0
        else:
            activation = min(1.0, max(0.0, 1.0 - value / baseline))
        samples.append(TimedSample(record["inference_timestamp_ms"], activation if observable else None, observable))
    return samples


def derive_events(manifest: Mapping[str, Any], records: Sequence[Mapping[str, Any]]) -> DerivedEvents:
    """Event intervals from measured geometry and visibility, using the shared event extractor."""
    phases = phase_by_frame(manifest["timeline"])
    measure_points = _measure_points(manifest)
    events: list[tuple[str, int, int]] = []
    censored: dict[str, int] = {}
    for rule in manifest["reference_events"]["derivation"]:
        points = measure_points[rule["measure"]]
        samples = _activation_trace(rule, records, phases, points)
        if not samples:
            raise fail("events", f"{rule['name']}: the sequence has no scored frame")
        extracted = extract_events(samples, samples[-1].timestamp_ms + 1, rule["threshold"])
        events.extend((rule["name"], event.onset_ms, event.offset_ms) for event in extracted.complete)
        censored[rule["name"]] = extracted.censored_count
    return DerivedEvents(tuple(events), censored)
