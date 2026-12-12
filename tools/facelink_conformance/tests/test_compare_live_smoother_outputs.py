"""Intentional-mismatch controls for the live-smoother output comparator."""

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from tools.facelink_conformance.compare_live_smoother_outputs import OutputFormatError, compare_outputs

TOOLS = Path(__file__).resolve().parents[1]
SHA = "a" * 40
INPUT_SHA = "b" * 64


def header(implementation="kotlin", **overrides):
    base = {
        "kind": "header", "schema_version": "facelink-live-smoother-output/1", "fixture_id": "f", "run_id": "r",
        "implementation": implementation, "implementation_source_sha": SHA, "input_sha256": INPUT_SHA,
        "smoother_id": "kotlin-live-kalman",
    }
    base.update(overrides)
    return base


def frame(sequence, timestamp, values):
    return {"kind": "frame", "sequence": str(sequence), "timestamp_ms": str(timestamp), "smoothed": dict(values)}


def reset(sequence):
    return {"kind": "reset", "sequence": str(sequence)}


def records():
    return [frame(1, 0, {"jawOpen": 0.5, "eyeBlinkLeft": 0.0}), reset(2), frame(3, 33, {"jawOpen": 0.25})]


class LiveComparatorTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def write(self, name, head, rows):
        path = self.root / name
        path.write_text("\n".join(json.dumps(row) for row in [head, *rows]) + "\n")
        return path

    def compare(self, candidate_rows, candidate_header=None):
        reference = self.write("ref.jsonl", header(), records())
        candidate = self.write("cand.jsonl", candidate_header or header("rust"), candidate_rows)
        return compare_outputs(reference, candidate)

    def test_identical_outputs_pass(self):
        report = self.compare(records())
        self.assertTrue(report.passed)
        self.assertEqual(report.compared_record_count, 3)
        self.assertEqual(report.max_abs_coefficient_difference, 0.0)

    def test_values_use_the_frozen_tolerance(self):
        rows = records()
        rows[2]["smoothed"]["jawOpen"] = 0.25 + 1.5e-6
        self.assertTrue(self.compare(rows).passed)
        rows[2]["smoothed"]["jawOpen"] = 0.25 + 6e-6
        report = self.compare(rows)
        self.assertFalse(report.passed)
        self.assertEqual(report.mismatched_records[0]["sequence"], "3")

    def test_channel_set_kind_timestamp_and_length_are_exact(self):
        missing_zero = records()
        del missing_zero[0]["smoothed"]["eyeBlinkLeft"]
        self.assertFalse(self.compare(missing_zero).passed)
        reset_moved = [records()[0], frame(2, 16, {}), frame(3, 33, {"jawOpen": 0.25})]
        self.assertFalse(self.compare(reset_moved).passed)
        shifted = records()
        shifted[2]["timestamp_ms"] = "34"
        self.assertFalse(self.compare(shifted).passed)
        self.assertFalse(self.compare(records()[:2] + [frame(3, 33, {"jawOpen": 0.25}), reset(4)]).passed)

    def test_header_identity_must_agree(self):
        for key, value in (("smoother_id", "kotlin-live-ema"), ("input_sha256", "c" * 64), ("fixture_id", "g")):
            report = self.compare(records(), header("rust", **{key: value}))
            self.assertFalse(report.passed)
            self.assertEqual(report.header_mismatches, [key])
        self.assertTrue(self.compare(records(), header("rust", implementation_source_sha="d" * 40)).passed)

    def test_schema_violations_are_format_errors(self):
        for bad in (
            [frame(2, 0, {"jawOpen": 0.5})],
            [frame(1, 0, {"jawClosed": 0.5})],
            [frame(1, 0, {"jawOpen": 1.1})],
            [{**frame(1, 0, {}), "extra": 1}],
            [reset(1)],
        ):
            with self.assertRaises(OutputFormatError):
                self.compare(bad)
        with self.assertRaises(OutputFormatError):
            self.compare(records(), header("rust", smoother_id="python-live"))

    def test_script_exit_codes(self):
        reference = self.write("ref.jsonl", header(), records())
        same = self.write("same.jsonl", header("rust"), records())
        broken = self.write("broken.jsonl", header("rust", schema_version="facelink-observation-output/1"), records())
        report = self.root / "report.json"
        script = str(TOOLS / "compare_live_smoother_outputs.py")

        def run(candidate, *extra):
            return subprocess.run(
                [sys.executable, script, str(reference), str(candidate), *extra], capture_output=True, check=False
            ).returncode

        self.assertEqual(run(same, "--report-out", str(report)), 0)
        self.assertTrue(json.loads(report.read_text())["passed"])
        self.assertEqual(run(broken), 2)


if __name__ == "__main__":
    unittest.main()
