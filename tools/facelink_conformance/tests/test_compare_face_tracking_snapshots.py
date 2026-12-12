"""Controls for the exact facelink-face-tracking-snapshot/1 comparator."""

import json
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from tools.facelink_conformance.compare_face_tracking_snapshots import (
    SCHEMA_VERSION,
    SnapshotFormatError,
    compare_files,
)

TOOLS = Path(__file__).resolve().parents[1]
REPO = TOOLS.parents[1]
KOTLIN_FIXTURE = REPO / "rust/crates/facelink-replay/tests/snapshot/face_tracking_snapshots.kotlin.jsonl"


def row(**overrides):
    base = {
        "schema_version": SCHEMA_VERSION,
        "blend_shapes": {"jawOpen": 0.25},
        "head_transform": {"pitch": 1.0, "transform_matrix": None},
        "timestamp_ms": "-5",
        "is_tracking": True,
        "faces": [],
    }
    base.update(overrides)
    return base


def next_f32_up(value):
    bits = struct.unpack("<I", struct.pack("<f", value))[0]
    return struct.unpack("<f", struct.pack("<I", bits + 1))[0]


class SnapshotComparatorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, name, lines):
        path = self.dir / name
        path.write_text("".join(line + "\n" for line in lines), encoding="utf-8")
        return path

    def rows(self, name, *rows):
        return self.write(name, [json.dumps(item) for item in rows])

    def test_same_value_spelled_differently_matches(self):
        version = f'"schema_version":"{SCHEMA_VERSION}"'
        reference = self.write("k.jsonl", ['{%s,"a":1.4E-45,"b":1.0,"c":3.4028235E38}' % version])
        candidate = self.write("r.jsonl", ['{"c":3.4028235e38,"b":1,"a":1e-45,%s}' % version])
        self.assertTrue(compare_files(reference, candidate).passed)

    def test_one_ulp_is_a_mismatch(self):
        report = compare_files(
            self.rows("k.jsonl", row()),
            self.rows("r.jsonl", row(blend_shapes={"jawOpen": next_f32_up(0.25)})),
        )
        self.assertFalse(report.passed)
        self.assertIn("row 1.blend_shapes.jawOpen", report.mismatches[0])

    def test_negative_zero_differs_from_zero(self):
        report = compare_files(
            self.rows("k.jsonl", row(blend_shapes={"jawOpen": 0.0})),
            self.rows("r.jsonl", row(blend_shapes={"jawOpen": -0.0})),
        )
        self.assertFalse(report.passed)

    def test_absent_channel_is_not_zero(self):
        report = compare_files(
            self.rows("k.jsonl", row(blend_shapes={"jawOpen": 0.25})),
            self.rows("r.jsonl", row(blend_shapes={"jawOpen": 0.25, "tongueOut": 0.0})),
        )
        self.assertEqual(["row 1.blend_shapes.tongueOut: not in reference"], report.mismatches)

    def test_null_is_not_an_empty_array(self):
        report = compare_files(
            self.rows("k.jsonl", row(landmarks=None)),
            self.rows("r.jsonl", row(landmarks=[])),
        )
        self.assertEqual(["row 1.landmarks: null versus array"], report.mismatches)

    def test_boolean_is_not_a_number_and_decimal_strings_are_exact(self):
        report = compare_files(
            self.rows("k.jsonl", row(is_tracking=True, timestamp_ms="-5")),
            self.rows("r.jsonl", row(is_tracking=1, timestamp_ms="-05")),
        )
        self.assertEqual(
            ["row 1.timestamp_ms: '-5' versus '-05'", "row 1.is_tracking: boolean versus number"],
            report.mismatches,
        )

    def test_missing_keys_array_lengths_and_row_counts_are_reported(self):
        trimmed = row()
        del trimmed["faces"]
        report = compare_files(
            self.rows("k.jsonl", row(), row()),
            self.rows("r.jsonl", trimmed),
        )
        self.assertIn("row count 2 versus 1", report.mismatches)
        self.assertIn("row 1.faces: missing from candidate", report.mismatches)
        report = compare_files(
            self.rows("k2.jsonl", row(faces=[{}])),
            self.rows("r2.jsonl", row(faces=[])),
        )
        self.assertEqual(["row 1.faces: length 1 versus 0"], report.mismatches)

    def test_invalid_files_are_refused(self):
        good = self.rows("good.jsonl", row())
        bad_inputs = {
            "duplicate": ['{"schema_version":"%s","a":1,"a":1}' % SCHEMA_VERSION],
            "nan": ['{"schema_version":"%s","a":NaN}' % SCHEMA_VERSION],
            "overflow": ['{"schema_version":"%s","a":1e39}' % SCHEMA_VERSION],
            "schema": ['{"schema_version":"facelink-face-tracking-snapshot/2"}'],
            "array": ["[]"],
            "empty": [],
        }
        for name, lines in bad_inputs.items():
            with self.subTest(name):
                with self.assertRaises(SnapshotFormatError):
                    compare_files(good, self.write(f"{name}.jsonl", lines))

    def test_committed_kotlin_fixture_matches_itself(self):
        self.assertTrue(compare_files(KOTLIN_FIXTURE, KOTLIN_FIXTURE).passed)

    def test_cli_exit_codes(self):
        script = TOOLS / "compare_face_tracking_snapshots.py"
        good = self.rows("good.jsonl", row())
        other = self.rows("other.jsonl", row(is_tracking=False))
        invalid = self.write("invalid.jsonl", ["{"])
        report = self.dir / "report.json"

        def run(*args):
            return subprocess.run([sys.executable, str(script), *map(str, args)], capture_output=True, text=True)

        self.assertEqual(0, run(good, good, "--report-out", report).returncode)
        self.assertTrue(json.loads(report.read_text(encoding="utf-8"))["passed"])
        self.assertEqual(1, run(good, other).returncode)
        self.assertEqual(2, run(good, invalid).returncode)


if __name__ == "__main__":
    unittest.main()
