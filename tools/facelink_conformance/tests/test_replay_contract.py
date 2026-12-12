"""Malformed-input, version, key, range and overflow controls for the replay contract (R01, R07)."""

import copy
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from tools.facelink_conformance import replay_contract
from tools.facelink_conformance.replay_contract import ReplayContractError, parse_replay_bytes

TOOLS = Path(__file__).resolve().parents[1]
CONFORMANCE = TOOLS.parents[1] / "kmp-facelink-cbridge" / "conformance"

PARAMS = {"min_cutoff_hz": 1.0, "beta": 0.0, "d_cutoff_hz": 1.0, "prediction_ms": 0.0}
CONTEXT = {
    "source_session_id": "s", "epoch_id": "1", "source_processing_revision": "0", "source_configuration_id": "c",
}


def header(**processing):
    base = {
        "configuration_id": "cfg",
        "mode": "SELECTED",
        "temporal": {
            "algorithm": "TIMESTAMP_CATEGORY_V1",
            "one_euro": dict(PARAMS),
            "categories": {name: dict(PARAMS) for name in replay_contract.CATEGORIES},
            "reset_gap_ms": "250",
        },
        "selection_routes": {},
        "calibration": None,
    }
    base.update(processing)
    return {
        "kind": "header", "schema_version": "facelink-observation-replay/1", "fixture_id": "f", "run_id": "r",
        "synthetic": True, "input_kind": "COEFFICIENT_ONLY_SYNTHETIC", "source_clock_id": "clk", "processing": base,
    }


def frame(sequence, timestamp="0", tracking=True, shapes=None, context=None):
    return {
        "kind": "frame", "observation_sequence": str(sequence), "context": context or dict(CONTEXT),
        "timestamp_ms": timestamp, "is_tracking": tracking, "blend_shapes": {"jawOpen": 0.5} if shapes is None else shapes,
    }


def calibration(targets=("eyeBlinkLeft",)):
    take = [{"timestamp_ms": "0", "values": {"eyeBlinkLeft": 0.1}}]
    return {
        "profile_tag": "p", "binding": dict(CONTEXT), "enrollment_binding": "e", "preprocessing_id": "pp",
        "expires_at_ms": "1000", "neutral_take": take, "activation_takes": {name: take for name in targets},
    }


def encode(records):
    return ("\n".join(json.dumps(record) for record in records) + "\n").encode()


def mutated(path, value=None, delete=False):
    """Return a valid two-record document with one value replaced or removed at a dotted path."""
    records = [header(), frame(1)]
    index = 0 if path.startswith("header.") else 1
    parts = path.split(".")[1:]
    target = records[index]
    for part in parts[:-1]:
        target = target[part]
    if delete:
        del target[parts[-1]]
    else:
        target[parts[-1]] = value
    return encode(records)


class ValidInputTest(unittest.TestCase):
    def test_valid_document_keeps_rows_in_order(self):
        records = [header(), frame(1, "100"), frame(2, "100"), frame(3, "50", tracking=False, shapes={})]
        parsed = parse_replay_bytes(encode(records))
        self.assertEqual([f["timestamp_ms"] for f in parsed.frames], ["100", "100", "50"])

    def test_source_transitions_reach_the_processor(self):
        other = dict(CONTEXT, source_session_id="other", epoch_id="9", source_processing_revision="4")
        records = [header(), frame(1, "10"), frame(2, "10"), frame(3, "5"), frame(4, "20", context=other)]
        self.assertEqual(len(parse_replay_bytes(encode(records)).frames), 4)

    def test_no_face_with_values_is_well_formed_input(self):
        records = [header(), frame(1, tracking=False, shapes={"jawOpen": 0.2})]
        self.assertFalse(parse_replay_bytes(encode(records)).frames[0]["is_tracking"])

    def test_calibration_and_routes(self):
        route = {"producer_id": "p", "mode": "REPLACE", "alternative_weight": 1.0}
        head = header(calibration=calibration(), selection_routes={"eyeBlinkLeft": route})
        parse_replay_bytes(encode([head, frame(1)]))

    def test_channel_list_matches_the_shipped_schema_and_live_link_golden(self):
        schema = json.loads((CONFORMANCE / "experimental" / "schema" / "observation_replay.schema.json").read_text())
        enum = schema["$defs"]["shapes"]["propertyNames"]["enum"]
        golden = json.loads((CONFORMANCE / "live_link_conformance.json").read_text())["blendShapeChannelOrder"]
        self.assertEqual(list(replay_contract.CHANNELS), enum)
        self.assertEqual(list(replay_contract.CHANNELS), golden)


class ShippedFixtureTest(unittest.TestCase):
    def test_every_shipped_input_is_valid_and_synthetic(self):
        inputs = sorted((CONFORMANCE / "experimental" / "inputs").glob("*.jsonl"))
        self.assertGreaterEqual(len(inputs), 4)
        for path in inputs:
            with self.subTest(path.name):
                parsed = parse_replay_bytes(path.read_bytes())
                self.assertTrue(parsed.header["synthetic"])

    def test_manifest_hashes_match_the_files(self):
        root = CONFORMANCE / "experimental"
        manifest = json.loads((root / "manifest.json").read_text())
        self.assertTrue(manifest["files"])
        for relative, digest in manifest["files"].items():
            with self.subTest(relative):
                self.assertEqual(hashlib.sha256((root / relative).read_bytes()).hexdigest(), digest)


class MalformedInputTest(unittest.TestCase):
    def assertRejected(self, data, fragment, line=None):
        with self.assertRaises(ReplayContractError) as caught:
            parse_replay_bytes(data)
        self.assertIn(fragment, str(caught.exception))
        if line is not None:
            self.assertEqual(caught.exception.line, line)

    def test_duplicate_keys_at_every_depth(self):
        base = json.dumps(header())
        frame_text = json.dumps(frame(1))
        self.assertRejected(
            (base + '\n{"kind":"frame","kind":"frame"}\n').encode(), "duplicate object key", line=2
        )
        doubled = frame_text.replace('"jawOpen": 0.5', '"jawOpen": 0.5, "jawOpen": 0.6')
        self.assertRejected((base + "\n" + doubled + "\n").encode(), "duplicate object key 'jawOpen'", line=2)

    def test_non_finite_tokens_and_overflow(self):
        for token in ("NaN", "Infinity", "-Infinity", "1e999"):
            text = json.dumps(frame(1)).replace("0.5", token)
            self.assertRejected((json.dumps(header()) + "\n" + text + "\n").encode(), "", line=2)

    def test_unknown_schema_version_key_and_channel(self):
        self.assertRejected(mutated("header.schema_version", "facelink-observation-replay/2"), "schema_version", 1)
        self.assertRejected(mutated("frame.extra", 1), "unknown key 'extra'", 2)
        self.assertRejected(mutated("frame.blend_shapes", {"jawOpenn": 0.1}), "unknown channel", 2)
        self.assertRejected(mutated("header.processing.extra", 1), "unknown key", 1)
        self.assertRejected(mutated("frame.timestamp_ms", delete=True), "missing key", 2)

    def test_value_domain(self):
        self.assertRejected(mutated("frame.blend_shapes", {"jawOpen": 1.0001}), "above", 2)
        self.assertRejected(mutated("frame.blend_shapes", {"jawOpen": -0.1}), "below", 2)
        self.assertRejected(mutated("frame.blend_shapes", {"jawOpen": True}), "expected a number", 2)
        self.assertRejected(mutated("frame.blend_shapes", {"jawOpen": "0.5"}), "expected a number", 2)
        self.assertRejected(mutated("frame.is_tracking", 1), "boolean", 2)

    def test_integer_strings_and_bounds(self):
        for bad in ("-1", "01", "1.5", "", "0x1", " 1", 5, True, "9" * 21):
            self.assertRejected(mutated("frame.timestamp_ms", bad), "timestamp_ms", 2)
        self.assertRejected(mutated("frame.timestamp_ms", str(2**63)), "exceeds", 2)
        self.assertRejected(mutated("frame.context.epoch_id", str(2**64)), "exceeds", 2)
        parse_replay_bytes(mutated("frame.timestamp_ms", str(2**63 - 1)))
        parse_replay_bytes(mutated("frame.context.epoch_id", str(2**64 - 1)))

    def test_sequence_must_be_contiguous_from_one(self):
        self.assertRejected(encode([header(), frame(2)]), "expected 1, found 2", 2)
        self.assertRejected(encode([header(), frame(1), frame(1)]), "expected 2, found 1", 3)
        self.assertRejected(encode([header(), frame(1), frame(3)]), "expected 2, found 3", 3)

    def test_record_layout(self):
        self.assertRejected(encode([frame(1)]), "header", 1)
        self.assertRejected(encode([header(), header()]), "frame", 2)
        self.assertRejected(encode([header()]), "at least one frame")
        self.assertRejected(b"", "empty")
        self.assertRejected(encode([header()]) + b"\n" + encode([frame(1)]), "blank line", 2)
        self.assertRejected(b"\xff\xfe", "UTF-8")
        self.assertRejected(encode([header(), frame(1)])[:-30], "", 2)

    def test_header_configuration_rules(self):
        self.assertRejected(mutated("header.processing.mode", "FAST"), "mode", 1)
        self.assertRejected(mutated("header.processing.temporal.algorithm", "KALMAN"), "algorithm", 1)
        self.assertRejected(mutated("header.synthetic", False), "synthetic", 1)
        self.assertRejected(mutated("header.input_kind", "LANDMARKS"), "input_kind", 1)
        for gap in ("0", "-5"):
            self.assertRejected(
                encode([header(temporal=dict(header()["processing"]["temporal"], reset_gap_ms=gap)), frame(1)]),
                "reset_gap_ms", 1,
            )

    def test_timestamp_algorithm_requires_zero_prediction(self):
        temporal = header()["processing"]["temporal"]
        temporal["categories"]["eye"]["prediction_ms"] = 5.0
        self.assertRejected(encode([header(temporal=temporal), frame(1)]), "prediction_ms 0", 1)
        temporal["algorithm"] = "LEGACY_CATEGORY_AWARE"
        parse_replay_bytes(encode([header(temporal=temporal), frame(1)]))

    def test_filter_parameter_domains(self):
        for key, bad in (("min_cutoff_hz", 0.0), ("d_cutoff_hz", 0.0), ("beta", -1.0), ("prediction_ms", -1.0)):
            temporal = header()["processing"]["temporal"]
            temporal["one_euro"][key] = bad
            self.assertRejected(encode([header(temporal=temporal), frame(1)]), key, 1)

    def test_baseline_rules(self):
        none = dict(header()["processing"]["temporal"], algorithm="NONE")
        parse_replay_bytes(encode([header(mode="BASELINE", temporal=none), frame(1)]))
        self.assertRejected(encode([header(mode="BASELINE"), frame(1)]), "BASELINE", 1)
        self.assertRejected(
            encode([header(mode="BASELINE", temporal=none, calibration=calibration()), frame(1)]), "BASELINE", 1
        )

    def test_routes_need_a_fittable_calibration(self):
        route = {"producer_id": "p", "mode": "REPLACE", "alternative_weight": 1.0}
        self.assertRejected(
            encode([header(selection_routes={"eyeBlinkLeft": route}), frame(1)]), "require a calibration", 1
        )
        head = header(calibration=calibration(("eyeBlinkRight",)), selection_routes={"eyeBlinkLeft": route})
        self.assertRejected(encode([head, frame(1)]), "no activation take", 1)
        bad = dict(route, mode="MEAN")
        head = header(calibration=calibration(), selection_routes={"eyeBlinkLeft": bad})
        self.assertRejected(encode([head, frame(1)]), "mode", 1)

    def test_calibration_shape(self):
        for key in ("neutral_take", "activation_takes"):
            broken = calibration()
            broken[key] = [] if key == "neutral_take" else {}
            self.assertRejected(encode([header(calibration=broken), frame(1)]), key, 1)
        broken = calibration()
        broken["activation_takes"]["jawOpen"] = []
        self.assertRejected(encode([header(calibration=broken), frame(1)]), "non-empty", 1)
        broken = calibration()
        broken["expires_at_ms"] = str(2**63)
        self.assertRejected(encode([header(calibration=broken), frame(1)]), "exceeds", 1)


class CommandLineTest(unittest.TestCase):
    def run_cli(self, data):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "in.jsonl"
            source.write_bytes(data)
            done = subprocess.run(
                [sys.executable, str(TOOLS / "validate_replay_input.py"), str(source),
                 "--canonical-out", str(root / "c.jsonl"), "--receipt-out", str(root / "r.json")],
                capture_output=True, text=True, check=False,
            )
            files = sorted(path.name for path in root.iterdir())
            receipt = json.loads((root / "r.json").read_text()) if (root / "r.json").exists() else None
            canonical = (root / "c.jsonl").read_bytes() if (root / "c.jsonl").exists() else None
            return done, files, receipt, canonical

    def test_invalid_input_exits_nonzero_and_writes_nothing(self):
        done, files, _, _ = self.run_cli(mutated("frame.blend_shapes", {"nope": 0.1}))
        self.assertEqual(done.returncode, 1)
        self.assertIn("line 2", done.stderr)
        self.assertEqual(files, ["in.jsonl"])

    def test_valid_input_snapshot_and_original_hash(self):
        original = encode([header(), frame(1, "100"), frame(2, "100")])
        done, files, receipt, canonical = self.run_cli(original)
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(files, ["c.jsonl", "in.jsonl", "r.json"])
        self.assertEqual(receipt["original_input_sha256"], hashlib.sha256(original).hexdigest())
        self.assertEqual(receipt["canonical_input_sha256"], hashlib.sha256(canonical).hexdigest())
        self.assertEqual(receipt["frame_count"], 2)
        self.assertEqual(len(canonical.splitlines()), 3)
        reparsed = parse_replay_bytes(canonical)
        self.assertEqual([f["timestamp_ms"] for f in reparsed.frames], ["100", "100"])


if __name__ == "__main__":
    unittest.main()


ESTIMATOR = {
    "family": "MEDIAPIPE", "model_sha256": "64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff",
    "mirrored_before_inference": False, "input_width": "640", "input_height": "480",
}


def landmark_header(with_calibration=True):
    head = header()
    head["input_kind"] = "LANDMARK_SYNTHETIC"
    head["estimator"] = dict(ESTIMATOR)
    if with_calibration:
        cal = calibration()
        cal["source"] = "MEDIAPIPE_APERTURE"
        for sample in [*cal["neutral_take"], *cal["activation_takes"]["eyeBlinkLeft"]]:
            sample["landmarks"] = [[0.5, 0.5]]
        head["processing"]["calibration"] = cal
    return head


def landmark_frame(sequence, **extra):
    record = frame(sequence)
    record.update({"landmarks": [[0.25, 0.75], [1.5, -0.5]], "source_image_width": "640", "source_image_height": "480"})
    record.update(extra)
    return record


class LandmarkInputTest(unittest.TestCase):
    def test_landmark_document_is_valid(self):
        parsed = parse_replay_bytes(encode([landmark_header(), landmark_frame(1)]))
        self.assertEqual(parsed.frames[0]["landmarks"], [[0.25, 0.75], [1.5, -0.5]])
        unknown = landmark_header(with_calibration=False)
        unknown["estimator"].update(model_sha256=None, mirrored_before_inference=None)
        parse_replay_bytes(encode([unknown, landmark_frame(1)]))

    def test_each_kind_requires_exactly_its_own_keys(self):
        with self.assertRaises(ReplayContractError):
            parse_replay_bytes(encode([landmark_header(), frame(1)]))
        with self.assertRaises(ReplayContractError):
            parse_replay_bytes(encode([header(), landmark_frame(1)]))
        coefficient_with_estimator = header()
        coefficient_with_estimator["estimator"] = dict(ESTIMATOR)
        with self.assertRaises(ReplayContractError):
            parse_replay_bytes(encode([coefficient_with_estimator, frame(1)]))
        missing_source = landmark_header()
        del missing_source["processing"]["calibration"]["source"]
        with self.assertRaises(ReplayContractError):
            parse_replay_bytes(encode([missing_source, landmark_frame(1)]))
        missing_points = landmark_header()
        del missing_points["processing"]["calibration"]["neutral_take"][0]["landmarks"]
        with self.assertRaises(ReplayContractError):
            parse_replay_bytes(encode([missing_points, landmark_frame(1)]))

    def test_estimator_and_landmark_domains(self):
        bad_estimators = [
            {"family": "ARKIT"}, {"model_sha256": "ABC"}, {"model_sha256": "A" * 64}, {"mirrored_before_inference": 0},
            {"input_width": "0"}, {"input_height": str(2**31)}, {"input_width": 640},
        ]
        for change in bad_estimators:
            head = landmark_header()
            head["estimator"].update(change)
            with self.subTest(change), self.assertRaises(ReplayContractError):
                parse_replay_bytes(encode([head, landmark_frame(1)]))
        bad_frames = [
            {"landmarks": [[0.5]]}, {"landmarks": [[0.5, 0.5, 0.5]]}, {"landmarks": [[1000.5, 0.0]]},
            {"landmarks": [[0.5, 0.5]] * 1001}, {"landmarks": [["0.5", 0.5]]}, {"source_image_width": "0"},
            {"source_image_height": "-1"},
        ]
        for change in bad_frames:
            with self.subTest(change), self.assertRaises(ReplayContractError):
                parse_replay_bytes(encode([landmark_header(), landmark_frame(1, **change)]))
        bad_source = landmark_header()
        bad_source["processing"]["calibration"]["source"] = "LANDMARKS"
        with self.assertRaises(ReplayContractError):
            parse_replay_bytes(encode([bad_source, landmark_frame(1)]))
