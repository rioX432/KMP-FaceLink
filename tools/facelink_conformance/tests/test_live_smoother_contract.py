"""Key, range, sequence and dispatch controls for the live-smoother replay contract."""

import copy
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from tools.facelink_conformance.live_smoother_contract import (
    SMOOTHER_IDS,
    declares_live_smoother,
    parse_live_smoother_bytes,
)
from tools.facelink_conformance.replay_contract import CATEGORIES, ReplayContractError
from tools.facelink_conformance.validate_replay_input import parse_input_bytes

TOOLS = Path(__file__).resolve().parents[1]
PARITY = TOOLS.parents[1] / "rust" / "crates" / "facelink-replay" / "tests" / "parity"
PARAMS = {"min_cutoff_hz": 1.0, "beta": 0.0, "d_cutoff_hz": 1.0, "prediction_ms": 0.0}
SMOOTHINGS = {
    "EMA": {"type": "EMA", "alpha": 0.5},
    "ONE_EURO": {"type": "ONE_EURO", **PARAMS},
    "CATEGORY_AWARE": {"type": "CATEGORY_AWARE", "categories": {name: dict(PARAMS) for name in CATEGORIES}},
    "KALMAN": {"type": "KALMAN", "process_noise": 0.001, "measurement_noise": 0.1, "prediction_frames": "0"},
}


def header(smoothing=None, **overrides):
    base = {
        "kind": "header", "schema_version": "facelink-live-smoother-replay/1", "fixture_id": "f", "run_id": "r",
        "synthetic": True, "smoothing": copy.deepcopy(smoothing or SMOOTHINGS["KALMAN"]),
    }
    base.update(overrides)
    return base


def frame(sequence, timestamp=0, shapes=None):
    return {
        "kind": "frame", "sequence": str(sequence), "timestamp_ms": str(timestamp),
        "blend_shapes": {"jawOpen": 0.5} if shapes is None else shapes,
    }


def reset(sequence):
    return {"kind": "reset", "sequence": str(sequence)}


def encode(rows):
    return ("\n".join(json.dumps(row) for row in rows) + "\n").encode("utf-8")


class LiveSmootherContractTest(unittest.TestCase):
    def assert_rejected(self, rows):
        with self.assertRaises(ReplayContractError):
            parse_live_smoother_bytes(encode(rows))

    def test_every_smoother_type_with_resets_and_clock_regressions_is_accepted(self):
        for smoothing in SMOOTHINGS.values():
            replay = parse_live_smoother_bytes(
                encode([header(smoothing), frame(1, 100), reset(2), reset(3), frame(4, 50, {}), frame(5, 50)])
            )
            self.assertEqual(len(replay.frames), 5)
        self.assertEqual(set(SMOOTHER_IDS), set(SMOOTHINGS))

    def test_key_sets_are_exact_per_type(self):
        for smoothing in SMOOTHINGS.values():
            self.assert_rejected([header({**smoothing, "extra": 1}), frame(1)])
        missing = dict(SMOOTHINGS["KALMAN"])
        del missing["prediction_frames"]
        self.assert_rejected([header(missing), frame(1)])
        self.assert_rejected([header({"type": "EMA", **PARAMS}), frame(1)])
        self.assert_rejected([header({"alpha": 0.5}), frame(1)])
        self.assert_rejected([header(source_clock_id="c"), frame(1)])
        self.assert_rejected([header(), {**frame(1), "is_tracking": True}])
        self.assert_rejected([header(), {**reset(1), "timestamp_ms": "0"}, frame(2)])

    def test_unsupported_types_and_kinds_are_rejected(self):
        self.assert_rejected([header({"type": "NEURO_PREDICTIVE", "window_size": "8"}), frame(1)])
        self.assert_rejected([header({"type": "NONE"}), frame(1)])
        self.assert_rejected([header(), {"kind": "skip", "sequence": "1"}, frame(2)])
        self.assert_rejected([header(schema_version="facelink-live-smoother-replay/2"), frame(1)])
        self.assert_rejected([header(synthetic=False), frame(1)])

    def test_parameter_ranges_follow_the_kotlin_constructors(self):
        self.assert_rejected([header({"type": "EMA", "alpha": 1.01}), frame(1)])
        self.assert_rejected([header({"type": "EMA", "alpha": -0.01}), frame(1)])
        for key in ("process_noise", "measurement_noise"):
            self.assert_rejected([header({**SMOOTHINGS["KALMAN"], key: 0.0}), frame(1)])
        for frames in ("-1", "2147483648", "01", 3):
            self.assert_rejected([header({**SMOOTHINGS["KALMAN"], "prediction_frames": frames}), frame(1)])
        self.assert_rejected([header({**SMOOTHINGS["ONE_EURO"], "min_cutoff_hz": 0.0}), frame(1)])
        self.assert_rejected([header({**SMOOTHINGS["ONE_EURO"], "prediction_ms": -1.0}), frame(1)])

    def test_sequences_are_contiguous_from_one_and_a_frame_is_required(self):
        self.assert_rejected([header(), frame(2)])
        self.assert_rejected([header(), frame(1), frame(3)])
        self.assert_rejected([header(), reset(1)])
        self.assert_rejected([header()])

    def test_frame_values_use_the_observation_channel_rules(self):
        self.assert_rejected([header(), frame(1, shapes={"jawClosed": 0.5})])
        self.assert_rejected([header(), frame(1, shapes={"jawOpen": 1.5})])
        self.assert_rejected([header(), frame(1, timestamp="-1")])
        with self.assertRaises(ReplayContractError):
            parse_live_smoother_bytes(encode([header(), frame(1)]).replace(b'"jawOpen": 0.5', b'"jawOpen": 0.5, "jawOpen": 0.6'))

    def test_dispatch_uses_the_declared_schema(self):
        live = encode([header(), frame(1)])
        self.assertTrue(declares_live_smoother(live))
        self.assertEqual(parse_input_bytes(live).header["schema_version"], "facelink-live-smoother-replay/1")
        observation = b'{"kind":"header","schema_version":"facelink-observation-replay/1"}\n'
        self.assertFalse(declares_live_smoother(observation))
        with self.assertRaisesRegex(ReplayContractError, "missing key"):
            parse_input_bytes(observation)
        self.assertFalse(declares_live_smoother(b"\xff\n"))
        self.assertFalse(declares_live_smoother(b"not json\n"))

    def test_committed_live_inputs_validate(self):
        inputs = sorted(PARITY.glob("live_*.input.jsonl"))
        self.assertTrue(inputs)
        for path in inputs:
            replay = parse_live_smoother_bytes(path.read_bytes())
            kinds = {record["kind"] for record in replay.frames}
            self.assertEqual(kinds, {"frame", "reset"}, path.name)

    def test_validator_script_writes_a_canonical_snapshot_for_live_input(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "in.jsonl"
            source.write_bytes(encode([header(), frame(1), reset(2)]))
            result = subprocess.run(
                [
                    sys.executable, str(TOOLS / "validate_replay_input.py"), str(source),
                    "--canonical-out", str(root / "canonical.jsonl"), "--receipt-out", str(root / "receipt.json"),
                ],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            receipt = json.loads((root / "receipt.json").read_text())
            self.assertEqual(receipt["frame_count"], 2)


if __name__ == "__main__":
    unittest.main()
