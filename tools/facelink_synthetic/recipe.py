"""The `facelink-synthetic-recipe/1` generation recipe: everything a backend needs to rebuild a fixture.

The recipe is the deterministic input. Its canonical SHA-256 is stored in the generated manifest, so
a fixture can always be traced back to the exact recipe that produced it.
"""

from __future__ import annotations

from typing import Any, Mapping, Sequence

from tools.facelink_synthetic.sequence_contract import (
    COMPRESSION,
    DEPTH_UNITS_M,
    ID_PATTERN,
    MAX_FRAMES,
    MAX_SIDE,
    PHASE_CODES,
    SPLITS,
    array,
    boolean,
    choice,
    constant,
    fail,
    integer,
    number,
    obj,
    string,
)

RECIPE_SCHEMA = "facelink-synthetic-recipe/1"
PROCEDURAL_BACKEND = "procedural-numeric/1"
BLENDER_BACKEND = "blender-rig/1"
BACKENDS = (PROCEDURAL_BACKEND, BLENDER_BACKEND)
# Local generation is bounded; anything larger needs an explicit recipe change and review.
HARD_MAX_TOTAL_BYTES = 256 * 1024 * 1024
RECIPE_KEYS = (
    "schema_version", "fixture_id", "backend", "identity", "timeline", "camera", "image", "depth", "degradations",
    "scene", "script", "expected_events", "asset_manifest", "storage",
)


def keyframes(value: Any, path: str, frame_count: int, low: float, high: float) -> tuple[tuple[int, float], ...]:
    keys = array(value, path)
    result = []
    for index, key in enumerate(keys):
        if not isinstance(key, list) or len(key) != 2:
            raise fail("recipe", f"{path}[{index}]: expected a [frame, value] pair")
        frame = integer(key[0], f"{path}[{index}][0]", 0, frame_count - 1)
        if result and frame <= result[-1][0]:
            raise fail("recipe", f"{path}: keyframes must have strictly increasing frames")
        result.append((frame, number(key[1], f"{path}[{index}][1]", low, high)))
    return tuple(result)


def interpolate(keys: Sequence[tuple[int, float]], frame: int) -> float:
    """Piecewise-linear keyframe value, held constant before the first and after the last key."""
    if frame <= keys[0][0]:
        return keys[0][1]
    for (start, start_value), (end, end_value) in zip(keys, keys[1:]):
        if frame <= end:
            return start_value + (end_value - start_value) * (frame - start) / (end - start)
    return keys[-1][1]


def frame_count(recipe: Mapping[str, Any]) -> int:
    return sum(phase["frame_count"] for phase in recipe["timeline"]["phases"])


def _timeline(value: Any) -> int:
    item = obj(value, "recipe.timeline", ("fps_numerator", "fps_denominator", "start_timestamp_ns", "phases"))
    integer(item["fps_numerator"], "recipe.timeline.fps_numerator", 1, 1000)
    integer(item["fps_denominator"], "recipe.timeline.fps_denominator", 1, 1000)
    integer(item["start_timestamp_ns"], "recipe.timeline.start_timestamp_ns", 0, 2**62)
    total = 0
    for index, entry in enumerate(array(item["phases"], "recipe.timeline.phases")):
        phase = obj(entry, f"recipe.timeline.phases[{index}]", ("phase", "frame_count"))
        choice(phase["phase"], f"recipe.timeline.phases[{index}].phase", tuple(PHASE_CODES))
        total += integer(phase["frame_count"], f"recipe.timeline.phases[{index}].frame_count", 1)
    if not 1 <= total <= MAX_FRAMES:
        raise fail("recipe", "recipe.timeline.phases: frame total out of range")
    return total


def validate_recipe(value: Any) -> Mapping[str, Any]:
    """Validate the backend-independent part of a recipe. Backends validate `scene` and `script`."""
    item = obj(value, "recipe", RECIPE_KEYS)
    constant(item["schema_version"], "recipe.schema_version", RECIPE_SCHEMA)
    string(item["fixture_id"], "recipe.fixture_id", ID_PATTERN)
    choice(item["backend"], "recipe.backend", BACKENDS)
    identity = obj(item["identity"], "recipe.identity", ("identity_id", "scene_id", "seed", "split"))
    string(identity["identity_id"], "recipe.identity.identity_id", ID_PATTERN)
    string(identity["scene_id"], "recipe.identity.scene_id", ID_PATTERN)
    integer(identity["seed"], "recipe.identity.seed", 0, 2**63 - 1)
    choice(identity["split"], "recipe.identity.split", SPLITS)
    total = _timeline(item["timeline"])
    camera = obj(item["camera"], "recipe.camera", ("render_width", "render_height", "fx", "fy", "cx", "cy"))
    integer(camera["render_width"], "recipe.camera.render_width", 1, MAX_SIDE)
    integer(camera["render_height"], "recipe.camera.render_height", 1, MAX_SIDE)
    for key in ("fx", "fy", "cx", "cy"):
        number(camera[key], f"recipe.camera.{key}", 0.0)
    image = obj(item["image"], "recipe.image", ("crop", "mirrored"))
    crop = obj(image["crop"], "recipe.image.crop", ("x", "y", "width", "height"))
    for key in ("x", "y", "width", "height"):
        integer(crop[key], f"recipe.image.crop.{key}", 0, MAX_SIDE)
    boolean(image["mirrored"], "recipe.image.mirrored")
    depth = obj(item["depth"], "recipe.depth", ("depth_unit_m",))
    if type(depth["depth_unit_m"]) is not float or depth["depth_unit_m"] not in DEPTH_UNITS_M:
        raise fail("recipe", f"recipe.depth.depth_unit_m: must be one of {list(DEPTH_UNITS_M)}")
    degradations = obj(
        item["degradations"],
        "recipe.degradations",
        ("exposure_ev", "rgb_noise_sigma", "depth_noise_sigma_m", "motion_blur_shutter_fraction", "compression"),
    )
    choice(degradations["compression"], "recipe.degradations.compression", COMPRESSION)
    for index, entry in enumerate(array(item["expected_events"], "recipe.expected_events", allow_empty=True)):
        path = f"recipe.expected_events[{index}]"
        expected = obj(entry, path, ("name", "first_frame", "last_frame"))
        string(expected["name"], f"{path}.name")
        first = integer(expected["first_frame"], f"{path}.first_frame", 0, total - 1)
        integer(expected["last_frame"], f"{path}.last_frame", first, total - 1)
    if item["asset_manifest"] is not None:
        string(item["asset_manifest"], "recipe.asset_manifest")
    storage = obj(item["storage"], "recipe.storage", ("max_total_bytes",))
    integer(storage["max_total_bytes"], "recipe.storage.max_total_bytes", 1, HARD_MAX_TOTAL_BYTES)
    return item
