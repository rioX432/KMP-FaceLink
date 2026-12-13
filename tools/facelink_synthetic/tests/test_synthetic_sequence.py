"""Generator, validator and mutation controls for facelink-synthetic-rgbd-sequence/1 (#1035).

Every mutation re-binds the payload hash after editing, so the semantic check under test, not the
hash check, is what has to catch it. Each test asserts the specific check that fails.
"""

from __future__ import annotations

import contextlib
import copy
import hashlib
import io
import json
import shutil
import tempfile
import unittest
from pathlib import Path
from typing import Any, Callable

from tools.facelink_synthetic import generate, geometry, procedural_backend
from tools.facelink_synthetic.recipe import validate_recipe
from tools.facelink_synthetic.sequence_contract import SyntheticFixtureError
from tools.facelink_synthetic.validate_sequence import validate_fixture

PACKAGE = Path(__file__).resolve().parents[1]
RECIPE_PATH = PACKAGE / "recipes" / "procedural-smoke-v1.json"
COMMITTED_MANIFEST = PACKAGE / "fixtures" / "procedural-smoke-v1.manifest.json"
BLINK_FRAME = 16
WINK_FRAME = 22
JAW_FRAME = 29
YAW_FRAME = 37
OCCLUDED_FRAME = 44


def load_recipe() -> dict[str, Any]:
    return json.loads(RECIPE_PATH.read_text())


def run_cli(*args: str) -> tuple[int, dict[str, Any]]:
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        code = generate.main(list(args))
    return code, json.loads(out.getvalue())


class FixtureCase(unittest.TestCase):
    """Generates the smoke fixture once; each test mutates a private copy."""

    @classmethod
    def setUpClass(cls) -> None:
        cls._root = Path(tempfile.mkdtemp())
        cls.pristine = cls._root / "pristine"
        generate.write_fixture(RECIPE_PATH, cls.pristine)

    @classmethod
    def tearDownClass(cls) -> None:
        shutil.rmtree(cls._root, ignore_errors=True)

    def setUp(self) -> None:
        self.fixture = Path(tempfile.mkdtemp(dir=self._root)) / "fixture"
        shutil.copytree(self.pristine, self.fixture)

    # -- mutation helpers ------------------------------------------------------------------

    def manifest(self) -> dict[str, Any]:
        return json.loads((self.fixture / "manifest.json").read_text())

    def write_manifest(self, manifest: dict[str, Any]) -> None:
        (self.fixture / "manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")

    def edit_manifest(self, edit: Callable[[dict[str, Any]], None]) -> None:
        manifest = self.manifest()
        edit(manifest)
        self.write_manifest(manifest)

    def rebind(self, name: str, data: bytes) -> None:
        """Replace a payload and update its manifest size and hash, as a careful forger would."""
        manifest = self.manifest()
        entry = manifest["payloads"][name]
        (self.fixture / entry["path"]).write_bytes(data)
        entry["bytes"] = len(data)
        entry["sha256"] = hashlib.sha256(data).hexdigest()
        self.write_manifest(manifest)

    def edit_records(self, name: str, edit: Callable[[list[dict[str, Any]]], None]) -> None:
        path = self.fixture / self.manifest()["payloads"][name]["path"]
        records = [json.loads(line) for line in path.read_text().splitlines()]
        edit(records)
        text = "".join(json.dumps(record, sort_keys=True, separators=(",", ":")) + "\n" for record in records)
        self.rebind(name, text.encode("utf-8"))

    def edit_labels(self, edit: Callable[[list[dict[str, Any]]], None]) -> None:
        self.edit_records("labels", edit)

    def assert_check_fails(self, check: str, recipe: dict[str, Any] | None = None) -> None:
        with self.assertRaises(SyntheticFixtureError) as caught:
            validate_fixture(self.fixture, recipe)
        self.assertEqual(check, caught.exception.check, str(caught.exception))


class GeneratedFixtureTest(FixtureCase):

    def test_generated_fixture_passes_with_full_coverage(self) -> None:
        report = validate_fixture(self.fixture, load_recipe())
        self.assertEqual(48, report.frame_count)
        self.assertEqual(48 * len(procedural_backend.POINTS), report.point_samples)
        self.assertEqual(0, report.visible_depth_unverifiable)
        self.assertEqual(12, report.occluded_verified)  # four right-eye points over frames 43-45
        self.assertEqual(4, report.events)
        self.assertEqual(0, report.censored_events)

    def test_rerun_is_byte_identical_and_matches_committed_manifest(self) -> None:
        files = generate.build_files(load_recipe(), RECIPE_PATH.parent)
        for name, data in files.items():
            self.assertEqual((self.pristine / name).read_bytes(), data, name)
        self.assertEqual(
            COMMITTED_MANIFEST.read_bytes(), files["manifest.json"],
            "regenerate with: python3 -m tools.facelink_synthetic.generate --recipe "
            "tools/facelink_synthetic/recipes/procedural-smoke-v1.json --output <new-dir> and copy manifest.json",
        )

    def test_events_follow_measured_geometry_not_rig_controls(self) -> None:
        events = [(e["name"], e["onset_ms"], e["offset_ms"]) for e in self.manifest()["reference_events"]["events"]]
        self.assertEqual(
            [("eye_closure_left", 500, 600), ("eye_closure_left", 700, 800), ("eye_closure_right", 500, 600),
             ("mouth_open", 900, 1066)],
            events,
        )

    def test_rig_controls_are_stored_apart_from_measured_labels(self) -> None:
        label = json.loads((self.fixture / "labels.jsonl").read_text().splitlines()[WINK_FRAME])
        rig = json.loads((self.fixture / "rig_controls.jsonl").read_text().splitlines()[WINK_FRAME])
        self.assertNotIn("controls", label)
        self.assertEqual({"frame_index", "controls"}, set(rig))
        self.assertEqual(1.0, rig["controls"]["rig.lid_close_left"])
        self.assertEqual("rig_control_metadata_not_arkit_ground_truth", self.manifest()["rig_controls"]["semantics"])


class MutationTest(FixtureCase):

    def test_altered_payload_byte_fails_hash(self) -> None:
        path = self.fixture / "depth.u16le"
        data = bytearray(path.read_bytes())
        data[100] ^= 1
        path.write_bytes(bytes(data))
        self.assert_check_fails("hash")

    def test_labels_edited_without_rebinding_fail_hash(self) -> None:
        path = self.fixture / "labels.jsonl"
        path.write_bytes(path.read_bytes().replace(b'"visibility":"occluded"', b'"visibility":"visible"', 1))
        self.assert_check_fails("hash")

    def test_other_recipe_fails_recipe_binding(self) -> None:
        recipe = load_recipe()
        recipe["identity"]["seed"] += 1
        self.assert_check_fails("hash", recipe)

    def test_left_right_point_swap_fails_side(self) -> None:
        def swap(records: list[dict[str, Any]]) -> None:
            points = records[WINK_FRAME]["points"]
            for name in [n for n in points if n.endswith("_left")]:
                twin = name.removesuffix("_left") + "_right"
                points[name], points[twin] = points[twin], points[name]
        self.edit_labels(swap)
        self.assert_check_fails("side")

    def test_left_right_measure_swap_fails_measures(self) -> None:
        def swap(records: list[dict[str, Any]]) -> None:
            measures = records[WINK_FRAME]["measures"]
            measures["eyelid_aperture_left_m"], measures["eyelid_aperture_right_m"] = (
                measures["eyelid_aperture_right_m"], measures["eyelid_aperture_left_m"])
        self.edit_labels(swap)
        self.assert_check_fails("measures")

    def test_left_right_event_swap_fails_events(self) -> None:
        def swap(manifest: dict[str, Any]) -> None:
            for event in manifest["reference_events"]["events"]:
                if event["onset_ms"] == 700:
                    event["name"] = "eye_closure_right"
        self.edit_manifest(swap)
        self.assert_check_fails("events")

    def test_mirrored_flag_flip_fails_projection(self) -> None:
        self.edit_manifest(lambda manifest: manifest["image"].__setitem__("mirrored", True))
        self.assert_check_fails("projection")

    def test_wrong_depth_unit_fails_depth_registration(self) -> None:
        self.edit_manifest(lambda manifest: manifest["depth"].__setitem__("depth_unit_m", 0.0001))
        self.assert_check_fails("depth_registration")

    def test_points_written_in_millimetres_fail_units(self) -> None:
        def millimetres(records: list[dict[str, Any]]) -> None:
            for point in records[0]["points"].values():
                point["camera_m"] = [value * 1000 for value in point["camera_m"]]
        self.edit_labels(millimetres)
        self.assert_check_fails("units")

    def test_declared_millimetre_length_unit_fails_units(self) -> None:
        self.edit_manifest(lambda manifest: manifest["coordinate_system"].__setitem__("length_unit", "millimeter"))
        self.assert_check_fails("units")

    def test_unsupported_axis_convention_fails_axes(self) -> None:
        self.edit_manifest(lambda manifest: manifest["coordinate_system"].__setitem__("camera", "x_right_y_up_z_back"))
        self.assert_check_fails("axes")

    def test_changed_fps_fails_time(self) -> None:
        self.edit_manifest(lambda manifest: manifest["timeline"].__setitem__("fps_numerator", 25))
        self.assert_check_fails("time")

    def test_shifted_frame_timestamp_fails_time(self) -> None:
        def shift(records: list[dict[str, Any]]) -> None:
            records[BLINK_FRAME]["capture_timestamp_ns"] += 1_000_000
            records[BLINK_FRAME]["inference_timestamp_ms"] += 1
        self.edit_labels(shift)
        self.assert_check_fails("time")

    def test_wrong_phase_code_fails_time(self) -> None:
        self.edit_labels(lambda records: records[0].__setitem__("phase_code", 2))
        self.assert_check_fails("time")

    def test_shifted_event_interval_fails_events(self) -> None:
        def shift(manifest: dict[str, Any]) -> None:
            manifest["reference_events"]["events"][0]["onset_ms"] += 33
        self.edit_manifest(shift)
        self.assert_check_fails("events")

    def test_truncated_rgb_fails_frame_count(self) -> None:
        self.rebind("rgb", (self.fixture / "rgb.rgba").read_bytes()[:-4])
        self.assert_check_fails("time")

    def test_occluded_point_labelled_visible_fails_visibility(self) -> None:
        def reveal(records: list[dict[str, Any]]) -> None:
            point = records[OCCLUDED_FRAME]["points"]["lid_upper_right"]
            self.assertEqual("occluded", point["visibility"])
            point["visibility"] = "visible"
        self.edit_labels(reveal)
        self.assert_check_fails("visibility")

    def test_visible_point_labelled_occluded_fails_visibility(self) -> None:
        self.edit_labels(
            lambda records: records[BLINK_FRAME]["points"]["nose_tip"].__setitem__("visibility", "occluded"))
        self.assert_check_fails("visibility")

    def test_visible_point_labelled_out_of_frame_fails_visibility(self) -> None:
        self.edit_labels(
            lambda records: records[BLINK_FRAME]["points"]["nose_tip"].__setitem__("visibility", "out_of_frame"))
        self.assert_check_fails("visibility")

    def test_point_moved_off_the_surface_fails_depth_registration(self) -> None:
        def push(records: list[dict[str, Any]]) -> None:
            point = records[BLINK_FRAME]["points"]["nose_tip"]
            point["camera_m"] = [value * 1.05 for value in point["camera_m"]]  # same projection, 2 cm deeper
        self.edit_labels(push)
        self.assert_check_fails("depth_registration")

    def test_shifted_image_point_fails_projection(self) -> None:
        self.edit_labels(lambda records: records[BLINK_FRAME]["points"]["nose_tip"]["image_px"].__setitem__(0, 33.0))
        self.assert_check_fails("projection")

    def test_head_pose_from_another_frame_fails_side(self) -> None:
        # Unrotated pose on the 28-degree yaw frame puts the left inner eye corner across the midline.
        self.edit_labels(lambda records: records[YAW_FRAME]["head_pose"].__setitem__("rotation_wxyz", [1.0, 0, 0, 0]))
        self.assert_check_fails("side")

    def test_slightly_wrong_head_pose_fails_rigidity(self) -> None:
        # About 22 instead of 28 degrees of yaw: every point stays on its side, but rigid points move.
        self.edit_labels(lambda records: records[YAW_FRAME]["head_pose"].__setitem__(
            "rotation_wxyz", [0.980580676, 0.0, 0.196116135, 0.0]))
        self.assert_check_fails("rigidity")

    def test_reopened_eyelid_geometry_fails_events(self) -> None:
        def reopen(records: list[dict[str, Any]]) -> None:
            neutral = records[10]
            for frame in (21, 22, 23):  # undo the wink in the measured geometry only
                for name in ("lid_upper_left", "lid_lower_left"):
                    records[frame]["points"][name] = copy.deepcopy(neutral["points"][name])
                records[frame]["measures"]["eyelid_aperture_left_m"] = neutral["measures"]["eyelid_aperture_left_m"]
        self.edit_labels(reopen)
        self.assert_check_fails("events")

    def test_unregistered_depth_fails_extrinsics(self) -> None:
        self.edit_manifest(lambda manifest: manifest["extrinsics"]["rgb_from_depth"][0].__setitem__(3, 0.01))
        self.assert_check_fails("extrinsics")

    def test_arkit_rig_control_name_fails_separation(self) -> None:
        def rename(manifest: dict[str, Any]) -> None:
            manifest["rig_controls"]["names"] = [
                "rig.jawOpen" if name == "rig.jaw_open" else name for name in manifest["rig_controls"]["names"]]
        self.edit_manifest(rename)
        self.assert_check_fails("separation")

    def test_arkit_measure_name_fails_separation(self) -> None:
        self.edit_manifest(lambda manifest: manifest["labels"]["measures"][0].__setitem__("name", "eyeBlinkLeft"))
        self.assert_check_fails("separation")

    def test_arkit_event_name_fails_separation(self) -> None:
        self.edit_manifest(
            lambda manifest: manifest["reference_events"]["derivation"][2].__setitem__("name", "jawOpen"))
        self.assert_check_fails("separation")

    def test_arkit_point_name_fails_separation(self) -> None:
        point = {"name": "cheekPuff", "side": "center", "rigid": True}
        self.edit_manifest(lambda manifest: manifest["labels"]["points"].append(point))
        self.assert_check_fails("separation")

    def test_blend_shape_block_in_labels_fails_schema(self) -> None:
        self.edit_labels(lambda records: records[0].__setitem__("blend_shapes", {"eyeBlinkLeft": 0.0}))
        self.assert_check_fails("schema")

    def test_mouth_interior_label_fails_schema(self) -> None:
        point = {"name": "teeth_upper", "side": "center", "rigid": True}
        self.edit_manifest(lambda manifest: manifest["labels"]["points"].append(point))
        self.assert_check_fails("schema")

    def test_human_likeness_without_assets_fails_rights(self) -> None:
        self.edit_manifest(lambda manifest: manifest["rights"].__setitem__("human_likeness", "synthetic_rig"))
        self.assert_check_fails("rights")

    def test_generative_alteration_fails_schema(self) -> None:
        self.edit_manifest(lambda manifest: manifest["rights"].__setitem__("generative_alteration", True))
        self.assert_check_fails("schema")

    def test_depth_noise_fails_units(self) -> None:
        self.edit_manifest(lambda manifest: manifest["degradations"].__setitem__("depth_noise_sigma_m", 0.001))
        self.assert_check_fails("units")

    def test_unknown_manifest_key_fails_schema(self) -> None:
        self.edit_manifest(lambda manifest: manifest.__setitem__("arkit_ground_truth", True))
        self.assert_check_fails("schema")


class GeometryTest(unittest.TestCase):

    def test_principal_ray_projects_to_principal_point_after_crop(self) -> None:
        intrinsics = geometry.Intrinsics(64.0, 64.0, 36.0, 26.0)
        window = geometry.ImageWindow(4, 2, 64, 48, False)
        self.assertEqual((32.0, 24.0), geometry.project_stored(intrinsics, window, (0.0, 0.0, 0.5)))

    def test_mirror_flips_about_the_stored_width(self) -> None:
        intrinsics = geometry.Intrinsics(100.0, 100.0, 50.0, 50.0)
        plain = geometry.ImageWindow(0, 0, 100, 100, False)
        mirrored = geometry.ImageWindow(0, 0, 100, 100, True)
        self.assertEqual((60.0, 50.0), geometry.project_stored(intrinsics, plain, (0.1, 0.0, 1.0)))
        self.assertEqual((40.0, 50.0), geometry.project_stored(intrinsics, mirrored, (0.1, 0.0, 1.0)))

    def test_pixel_ray_passes_through_the_pixel_centre(self) -> None:
        intrinsics = geometry.Intrinsics(100.0, 100.0, 50.0, 50.0)
        window = geometry.ImageWindow(10, 0, 80, 100, True)
        ray = geometry.pixel_ray(intrinsics, window, 3, 7)
        self.assertEqual((3.5, 7.5), geometry.project_stored(intrinsics, window, ray))

    def test_quarter_turn_about_down_axis_maps_forward_to_right(self) -> None:
        half = 0.5 ** 0.5
        rotated = geometry.rotate(geometry.quaternion_matrix((half, 0.0, half, 0.0)), (0.0, 0.0, 1.0))
        for actual, expected in zip(rotated, (1.0, 0.0, 0.0)):
            self.assertAlmostEqual(expected, actual, places=12)

    def test_camera_to_head_inverts_head_to_camera(self) -> None:
        rotation, translation, point = (0.9, 0.1, 0.3, -0.2), (0.01, -0.02, 0.5), (0.03, 0.04, -0.05)
        camera = geometry.head_to_camera(rotation, translation, point)
        for actual, expected in zip(geometry.camera_to_head(rotation, translation, camera), point):
            self.assertAlmostEqual(expected, actual, places=12)

    def test_rigid_matrix_rejects_reflection_and_scale(self) -> None:
        self.assertTrue(geometry.is_rigid_matrix(geometry.IDENTITY_4X4, 1e-9))
        reflection = [list(row) for row in geometry.IDENTITY_4X4]
        reflection[0][0] = -1.0
        self.assertFalse(geometry.is_rigid_matrix(reflection, 1e-9))
        scaled = [list(row) for row in geometry.IDENTITY_4X4]
        scaled[1][1] = 1.001
        self.assertFalse(geometry.is_rigid_matrix(scaled, 1e-9))


class GeneratorTest(unittest.TestCase):

    def setUp(self) -> None:
        self.root = Path(tempfile.mkdtemp())

    def tearDown(self) -> None:
        shutil.rmtree(self.root, ignore_errors=True)

    def write_recipe(self, recipe: dict[str, Any], name: str = "recipe.json") -> Path:
        path = self.root / name
        path.write_text(json.dumps(recipe))
        return path

    def test_cli_generates_validates_and_matches_committed_manifest(self) -> None:
        output = self.root / "out"
        code, result = run_cli("--recipe", str(RECIPE_PATH), "--output", str(output),
                               "--expect-manifest", str(COMMITTED_MANIFEST))
        self.assertEqual((generate.EXIT_PASS, "PASS"), (code, result["status"]))
        self.assertEqual(COMMITTED_MANIFEST.read_bytes(), (output / "manifest.json").read_bytes())

    def test_mirrored_cropped_variant_validates(self) -> None:
        recipe = load_recipe()
        recipe["image"]["mirrored"] = True
        output = self.root / "mirrored"
        generate.write_fixture(self.write_recipe(recipe), output)
        manifest = json.loads((output / "manifest.json").read_text())
        self.assertTrue(manifest["image"]["mirrored"])
        label = json.loads((output / "labels.jsonl").read_text().splitlines()[10])
        self.assertLess(label["points"]["lid_upper_left"]["image_px"][0], 32.0)  # subject's left on image left

    def test_crop_that_cuts_off_the_right_eye_labels_it_out_of_frame(self) -> None:
        recipe = load_recipe()
        recipe["image"]["crop"] = {"x": 34, "y": 2, "width": 38, "height": 48}
        recipe["expected_events"] = [e for e in recipe["expected_events"] if e["name"] != "eye_closure_right"]
        output = self.root / "cropped"
        generate.write_fixture(self.write_recipe(recipe), output)
        report = validate_fixture(output, recipe)
        self.assertGreater(report.out_of_frame, 0)
        self.assertEqual(3, report.events)  # the right-eye blink is unobservable, so it is not an event
        label = json.loads((output / "labels.jsonl").read_text().splitlines()[10])
        self.assertEqual("out_of_frame", label["points"]["lid_upper_right"]["visibility"])

    def test_requested_motion_missing_from_geometry_fails(self) -> None:
        recipe = load_recipe()
        recipe["script"]["rig.lid_close_left"] = [[0, 0.0], [14, 0.0], [15, 1.0], [17, 1.0], [18, 0.0]]  # no wink
        output = self.root / "out"
        code, result = run_cli("--recipe", str(self.write_recipe(recipe)), "--output", str(output))
        self.assertEqual((generate.EXIT_FAIL, "motion"), (code, result["check"]))
        self.assertFalse(output.exists())

    def test_unsupported_degradation_is_refused_not_ignored(self) -> None:
        recipe = load_recipe()
        recipe["degradations"]["motion_blur_shutter_fraction"] = 0.5
        code, result = run_cli("--recipe", str(self.write_recipe(recipe)), "--output", str(self.root / "out"))
        self.assertEqual((generate.EXIT_INVALID, "unsupported"), (code, result["check"]))

    def test_storage_bound_is_enforced_before_rendering(self) -> None:
        recipe = load_recipe()
        recipe["storage"]["max_total_bytes"] = 1000
        output = self.root / "out"
        code, result = run_cli("--recipe", str(self.write_recipe(recipe)), "--output", str(output))
        self.assertEqual((generate.EXIT_INVALID, "storage"), (code, result["check"]))
        self.assertFalse(output.exists())

    def test_existing_output_is_never_overwritten(self) -> None:
        output = self.root / "out"
        output.mkdir()
        (output / "keep.txt").write_text("keep")
        code, result = run_cli("--recipe", str(RECIPE_PATH), "--output", str(output))
        self.assertEqual((generate.EXIT_INVALID, "storage"), (code, result["check"]))
        self.assertEqual("keep", (output / "keep.txt").read_text())

    def test_recipe_rejects_unknown_keys(self) -> None:
        recipe = load_recipe()
        recipe["arkit_targets"] = {}
        with self.assertRaises(SyntheticFixtureError):
            validate_recipe(recipe)


class BlenderBackendTest(unittest.TestCase):

    def setUp(self) -> None:
        self.root = Path(tempfile.mkdtemp())
        self.recipe = load_recipe()
        self.recipe["backend"] = "blender-rig/1"

    def tearDown(self) -> None:
        shutil.rmtree(self.root, ignore_errors=True)

    def run_blocked(self) -> str:
        path = self.root / "recipe.json"
        path.write_text(json.dumps(self.recipe))
        output = self.root / "out"
        code, result = run_cli("--recipe", str(path), "--output", str(output))
        self.assertEqual((generate.EXIT_BLOCKED, "BLOCKED"), (code, result["status"]))
        self.assertFalse(output.exists())
        return result["reason"]

    def asset_manifest(self, **overrides: Any) -> None:
        asset = {
            "asset_id": "example-rig", "kind": "rig", "source_url": "https://example.invalid/rig",
            "sha256": "0" * 64, "license_id": "LicenseRef-example", "license_verified_by": "reviewer-role",
            "rights_approval_ref": "approval-record", "identifiable_person": False, "approved_for_product_qa": True,
        }
        asset.update(overrides)
        (self.root / "assets.json").write_text(json.dumps(
            {"schema_version": "facelink-synthetic-asset-manifest/1", "assets": [asset]}))
        self.recipe["asset_manifest"] = "assets.json"

    def test_without_asset_manifest_is_blocked(self) -> None:
        self.assertIn("rights-approved asset manifest", self.run_blocked())

    def test_unapproved_asset_is_blocked(self) -> None:
        self.asset_manifest(approved_for_product_qa=False)
        self.assertIn("not approved for product QA", self.run_blocked())

    def test_identifiable_person_asset_is_blocked(self) -> None:
        self.asset_manifest(identifiable_person=True)
        self.assertIn("identifiable person", self.run_blocked())

    def test_approved_manifest_is_still_blocked_because_no_renderer_exists(self) -> None:
        self.asset_manifest()
        self.assertIn("not implemented", self.run_blocked())


if __name__ == "__main__":
    unittest.main()
