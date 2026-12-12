"""Intentional-mismatch controls for the strict core-output comparator (R02, R05, R07)."""

import copy
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from tools.facelink_conformance.compare_core_outputs import (
    OutputFormatError,
    compare_outputs,
    within_tolerance,
)

TOOLS = Path(__file__).resolve().parents[1]
SHA = "a" * 40
INPUT_SHA = "b" * 64
CONTEXT = {"source_session_id": "s", "epoch_id": "1", "source_processing_revision": "0", "source_configuration_id": "c"}


def header(implementation="kotlin", **overrides):
    base = {
        "kind": "header", "schema_version": "facelink-observation-output/1", "fixture_id": "f", "run_id": "r",
        "implementation": implementation, "implementation_source_sha": SHA, "input_sha256": INPUT_SHA,
        "supported_subset": "COEFFICIENT_ESTIMATOR_CALIBRATION_TEMPORAL_V1",
    }
    base.update(overrides)
    return base


def receipt(**overrides):
    base = {
        "configuration_id": "cfg", "mode": "SELECTED", "temporal_algorithm_id": "none/v1", "profile_tag": None,
        "source_processing_revision": "0", "dynamics_reset": False, "processing_duration_ns": None,
        "timing_status": "NOT_MEASURED",
    }
    base.update(overrides)
    return base


def accepted(sequence, timestamp, values):
    return {
        "kind": "frame", "observation_sequence": str(sequence), "input_context": dict(CONTEXT),
        "timestamp_ms": str(timestamp), "status": "ACCEPTED", "rejection": None, "estimator": dict(values),
        "alternatives": [], "selected": dict(values), "selection_provenance": [
            {"target": name, "source": "ESTIMATOR", "producer_id": None, "mode": None, "reason": None}
            for name in sorted(values)
        ],
        "trial": dict(values), "published": dict(values), "processing": receipt(),
    }


def rejected(sequence, timestamp, reason, values=None):
    frame = accepted(sequence, timestamp, values or {})
    frame.update(
        status="REJECTED_INPUT", rejection=reason, alternatives=None, selected=None, selection_provenance=None,
        trial=None, published=None,
    )
    return frame


def no_face(sequence, timestamp):
    frame = accepted(sequence, timestamp, {})
    frame.update(status="NO_FACE", alternatives=None, selected=None, selection_provenance=None)
    return frame


def baseline_frames():
    return [
        accepted(1, 0, {"eyeBlinkLeft": 0.25, "jawOpen": 0.0}),
        rejected(2, 0, "DUPLICATE_INPUT"),
        no_face(3, 40),
        accepted(4, 80, {"eyeBlinkLeft": 0.5}),
    ]


class ComparatorTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def write(self, name, head, frames):
        path = self.root / name
        path.write_text("\n".join(json.dumps(r) for r in [head, *frames]) + "\n")
        return path

    def compare(self, candidate_frames, candidate_header=None, reference_frames=None):
        ref = self.write("ref.jsonl", header(), reference_frames or baseline_frames())
        cand = self.write("cand.jsonl", candidate_header or header("rust"), candidate_frames)
        return compare_outputs(ref, cand)

    def test_identical_outputs_pass_and_counts_include_rejections(self):
        report = self.compare(baseline_frames())
        self.assertTrue(report.passed)
        self.assertEqual((report.compared_frame_count, report.rejected_frame_count), (4, 1))
        self.assertEqual(report.max_abs_coefficient_difference, 0.0)
        self.assertEqual((report.reference_implementation, report.candidate_implementation), ("kotlin", "rust"))

    def test_landmark_subset_is_accepted_only_when_both_sides_declare_it(self):
        landmark = "LANDMARK_APERTURE_CALIBRATION_TEMPORAL_V1"
        ref = self.write("ref.jsonl", header(supported_subset=landmark), baseline_frames())
        same = self.write("same.jsonl", header("rust", supported_subset=landmark), baseline_frames())
        self.assertTrue(compare_outputs(ref, same).passed)
        other = self.write("other.jsonl", header("rust"), baseline_frames())
        report = compare_outputs(ref, other)
        self.assertFalse(report.passed)
        self.assertEqual(report.header_mismatches, ["supported_subset"])

    def test_tolerance_boundary_is_the_frozen_formula(self):
        self.assertTrue(within_tolerance(0.0, 2e-6))
        self.assertFalse(within_tolerance(0.0, 2.1e-6))
        self.assertTrue(within_tolerance(1.0, 1.0 + 1.2e-5))
        self.assertFalse(within_tolerance(1.0, 1.0 + 1.3e-5))
        frames = baseline_frames()
        frames[0]["published"]["eyeBlinkLeft"] = 0.25 + 1.5e-6
        self.assertTrue(self.compare(frames).passed)
        frames[0]["published"]["eyeBlinkLeft"] = 0.25 + 6e-6
        report = self.compare(frames)
        self.assertFalse(report.passed)
        self.assertEqual(report.mismatched_records[0]["observation_sequence"], "1")

    def test_missing_extra_and_duplicate_rows_fail(self):
        frames = baseline_frames()
        report = self.compare(frames[:3])
        self.assertEqual((report.passed, report.missing_sequences), (False, ["4"]))
        extra = frames + [accepted(5, 90, {"jawOpen": 0.1})]
        report = self.compare(extra)
        self.assertEqual((report.passed, report.extra_sequences), (False, ["5"]))
        duplicated = frames + [copy.deepcopy(frames[3])]
        report = self.compare(duplicated)
        self.assertEqual((report.passed, report.duplicate_sequences), (False, ["4"]))
        swapped = [frames[1], frames[0], frames[2], frames[3]]
        self.assertTrue(self.compare(swapped).passed, "rows are joined by sequence, not position")

    def test_missing_zero_valued_channel_is_a_mismatch(self):
        frames = baseline_frames()
        for plane in ("estimator", "selected", "trial", "published"):
            del frames[0][plane]["jawOpen"]
        report = self.compare(frames)
        self.assertFalse(report.passed)
        self.assertIn("key set differs", report.mismatched_records[0]["first_problem"])

    def test_swapped_eyes_fail_even_with_equal_numbers(self):
        reference = baseline_frames()
        reference[0]["estimator"] = {"eyeBlinkLeft": 0.25, "eyeBlinkRight": 0.75}
        reference[0]["selected"] = dict(reference[0]["estimator"])
        reference[0]["trial"] = dict(reference[0]["estimator"])
        reference[0]["published"] = dict(reference[0]["estimator"])
        swapped = copy.deepcopy(reference)
        for plane in ("estimator", "selected", "trial", "published"):
            swapped[0][plane] = {"eyeBlinkLeft": 0.75, "eyeBlinkRight": 0.25}
        self.assertFalse(self.compare(swapped, reference_frames=reference).passed)

    def test_identity_status_and_reset_fields_are_exact(self):
        mutations = {
            "epoch": lambda f: f["input_context"].__setitem__("epoch_id", "2"),
            "session": lambda f: f["input_context"].__setitem__("source_session_id", "t"),
            "timestamp": lambda f: f.__setitem__("timestamp_ms", "1"),
            "status": lambda f: f.update(status="NO_FACE"),
            "rejection": lambda f: f.__setitem__("rejection", "OUT_OF_ORDER_INPUT"),
            "reset": lambda f: f["processing"].__setitem__("dynamics_reset", True),
            "algorithm": lambda f: f["processing"].__setitem__("temporal_algorithm_id", "timestamp-category-one-euro/v1"),
            "mode": lambda f: f["processing"].__setitem__("mode", "SHADOW"),
            "profile": lambda f: f["processing"].__setitem__("profile_tag", "p"),
            "revision": lambda f: f["processing"].__setitem__("source_processing_revision", "1"),
            "provenance": lambda f: f["selection_provenance"][0].__setitem__("source", "ABSENT"),
        }
        for name, mutate in mutations.items():
            with self.subTest(name):
                frames = baseline_frames()
                mutate(frames[1] if name == "rejection" else frames[0])
                try:
                    self.assertFalse(self.compare(frames).passed)
                except OutputFormatError:
                    pass  # A mutation that breaks status semantics is rejected as a file, which also fails.

    def test_alternatives_are_compared_with_metadata_exact_and_value_tolerant(self):
        alternative = {
            "producer_id": "p", "implementation_revision": "1", "semantic_id": "s",
            "semantic_intent": "CANONICAL_ALTERNATIVE_CANDIDATE", "proposed_target": "eyeBlinkLeft", "value": 0.5,
            "readiness": "READY", "reason": None,
        }
        reference = baseline_frames()
        reference[0]["alternatives"] = [alternative]
        same = copy.deepcopy(reference)
        same[0]["alternatives"][0]["value"] = 0.5 + 1e-7
        self.assertTrue(self.compare(same, reference_frames=reference).passed)
        for key, value in (("readiness", "NOT_READY"), ("reason", "x"), ("value", 0.6), ("value", None)):
            changed = copy.deepcopy(reference)
            changed[0]["alternatives"][0][key] = value
            with self.subTest(key=key, value=value):
                self.assertFalse(self.compare(changed, reference_frames=reference).passed)

    def test_timing_is_excluded_from_parity(self):
        frames = baseline_frames()
        frames[0]["processing"].update(processing_duration_ns="1234", timing_status="MEASURED")
        self.assertTrue(self.compare(frames).passed)

    def test_header_identity_must_agree(self):
        for key, value in (("fixture_id", "g"), ("run_id", "q"), ("input_sha256", "c" * 64)):
            report = self.compare(baseline_frames(), candidate_header=header("rust", **{key: value}))
            self.assertEqual((report.passed, report.header_mismatches), (False, [key]))
        different_sha = header("rust", implementation_source_sha="c" * 40)
        self.assertTrue(self.compare(baseline_frames(), candidate_header=different_sha).passed)

    def test_report_is_bounded(self):
        many = [accepted(i, i, {"jawOpen": 0.1}) for i in range(1, 60)]
        broken = copy.deepcopy(many)
        for frame in broken:
            frame["published"]["jawOpen"] = 0.9
        report = self.compare(broken, reference_frames=many)
        self.assertEqual(report.mismatched_record_count, 59)
        self.assertEqual(len(report.mismatched_records), 20)


class OutputFileValidationTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def load(self, head, frames, raw=None):
        path = self.root / "f.jsonl"
        path.write_text(raw if raw is not None else "\n".join(json.dumps(r) for r in [head, *frames]) + "\n")
        return compare_outputs(path, path)

    def test_two_empty_results_do_not_pass(self):
        with self.assertRaises(OutputFormatError):
            self.load(header(), [])

    def test_malformed_files_are_rejected(self):
        valid = baseline_frames()
        cases = {
            "duplicate key": '{"kind":"header","kind":"header"}\n',
            "nan": json.dumps(header()) + "\n" + json.dumps(valid[0]).replace("0.25", "NaN") + "\n",
            "unknown channel": json.dumps(header()) + "\n" + json.dumps(valid[0]).replace("jawOpen", "jawOpenn") + "\n",
            "bad subset": json.dumps(header(supported_subset="LANDMARKS")) + "\n" + json.dumps(valid[0]) + "\n",
            "bad sha": json.dumps(header(input_sha256="xyz")) + "\n" + json.dumps(valid[0]) + "\n",
        }
        for name, raw in cases.items():
            with self.subTest(name), self.assertRaises(OutputFormatError):
                self.load(None, None, raw=raw)

    def test_status_semantics_are_enforced(self):
        bad_accepted = accepted(1, 0, {})
        bad_accepted["selected"] = None
        bad_rejected = rejected(1, 0, "DUPLICATE_INPUT")
        bad_rejected["rejection"] = None
        bad_no_face = no_face(1, 0)
        bad_no_face["published"] = {"jawOpen": 0.1}
        measured = accepted(1, 0, {})
        measured["processing"]["timing_status"] = "MEASURED"
        for frame in (bad_accepted, bad_rejected, bad_no_face, measured):
            with self.subTest(status=frame["status"]), self.assertRaises(OutputFormatError):
                self.load(header(), [frame])


class CommandLineTest(unittest.TestCase):
    def run_cli(self, reference_frames, candidate_frames):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name, frames in (("a.jsonl", reference_frames), ("b.jsonl", candidate_frames)):
                (root / name).write_text("\n".join(json.dumps(r) for r in [header(), *frames]) + "\n")
            done = subprocess.run(
                [sys.executable, str(TOOLS / "compare_core_outputs.py"), str(root / "a.jsonl"), str(root / "b.jsonl"),
                 "--report-out", str(root / "report.json")],
                capture_output=True, text=True, check=False,
            )
            report = json.loads((root / "report.json").read_text()) if (root / "report.json").exists() else None
            return done, report

    def test_exit_status_follows_the_verdict(self):
        done, report = self.run_cli(baseline_frames(), baseline_frames())
        self.assertEqual((done.returncode, report["passed"]), (0, True))
        broken = baseline_frames()
        broken[3]["published"]["eyeBlinkLeft"] = 0.9
        done, report = self.run_cli(baseline_frames(), broken)
        self.assertEqual((done.returncode, report["passed"]), (1, False))
        self.assertIn("mismatch #4", done.stderr)
        done, report = self.run_cli(baseline_frames(), [])
        self.assertEqual((done.returncode, report), (2, None))


if __name__ == "__main__":
    unittest.main()
